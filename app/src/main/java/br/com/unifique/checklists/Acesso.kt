package br.com.unifique.checklists

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Login por técnico (fase 2, item 1 — 28/12/2026). Funciona sem internet e sem servidor.
 *
 *  - 1º uso: a senha padrão abre a chave de dados que está no acessos.json; o técnico escolhe uma senha e a chave
 *    é trancada de novo com ela, só neste celular. Fechar o app antes de escolher não vale: começa de novo.
 *  - Depois: só a senha pessoal abre. A padrão deixa de valer neste celular.
 *  - A sessão fica aberta até "Sair": a chave é guardada cifrada pelo Android Keystore.
 *  - Reset: acesso gerado de novo tem outra `emissao`; a senha pessoal e a sessão antigas deixam de valer.
 *
 * Sincronização (item 2): a lista de acessos e os dados de cada técnico vêm do repositório público
 * checklists-infra-dados, sempre criptografados. O que foi baixado fica guardado (ainda cifrado) para uso sem sinal.
 * O acessos.json de dentro do APK só vale enquanto o app nunca baixou o de fora.
 *
 * entrar() e trocarSenha() demoram de propósito (600 mil iterações): chamar fora da thread da tela.
 */
class Acesso(private val ctx: Context, private val baixar: (String) -> String? = Nuvem::baixar) {

    private class Registro(val login: String, val nome: String, val emissao: String, val trancada: Cofre.Trancada)
    private class Pendente(val registro: Registro, val senhaPadrao: String, val chaveDados: ByteArray)

    companion object {
        const val MINIMO_SENHA = 6
        private const val MAX_ERROS = 5
        private const val ESPERA_MS = 60_000L
        private const val ALIAS_SESSAO = "sessao_checklists"
    }

    private val prefs = ctx.getSharedPreferences("acesso", Context.MODE_PRIVATE)
    private var pendente: Pendente? = null      // entrou com a senha padrão e ainda não escolheu a sua

    private val arquivoAcessos = File(ctx.filesDir, "acessos.json")
    private var registros: List<Registro> = carregarRegistros()

    private fun carregarRegistros(): List<Registro> {
        val baixado = try { lerRegistros(arquivoAcessos.readText()) } catch (e: Exception) { null }
        return baixado ?: lerRegistros(ctx.assets.open("acessos.json").bufferedReader().use { it.readText() })
    }

    private fun lerRegistros(texto: String): List<Registro> {
        val j = JSONObject(texto)
        require(j.getInt("versao") == 1) { "versão desconhecida" }
        val lista = j.getJSONArray("acessos")
        return (0 until lista.length()).map { i ->
            val a = lista.getJSONObject(i)
            val login = a.getString("login")
            val emissao = a.getString("emissao")
            require(emissao.matches(Regex("[0-9a-f]{16}"))) { "emissão inválida" }      // vira nome de arquivo
            Registro(login, a.getString("nome").ifBlank { login }, emissao, lerTrancada(a))
        }.also { require(it.isNotEmpty()) { "lista vazia" } }
    }

    // ---------- sincronização ----------
    /** Baixa a lista de acessos. false = sem internet (ou lista ilegível): continua valendo a que já estava. */
    fun atualizarAcessos(): Boolean = try {
        val texto = baixar("acessos.json")          // a rede fica fora do synchronized: a tela não pode esperar por ela
        if (texto != null) receberAcessos(texto)
        true
    } catch (e: Exception) { false }

    @Synchronized
    private fun receberAcessos(texto: String) {
        val novos = lerRegistros(texto)             // inválido: lança erro e nada muda
        gravar(arquivoAcessos, texto)
        registros = novos
        paginaPronta = null
        val validos = novos.map { arquivoDados(it).name }
        ctx.filesDir.listFiles()?.filter { it.name.startsWith("dados_") && it.name !in validos }?.forEach { it.delete() }
        val gestores = novos.map { "gestor_${it.emissao}" }          // acesso bloqueado no PC: a lista de relatórios sai do celular
        ctx.filesDir.listFiles()?.filter { it.name.startsWith("gestor_") && it.name !in gestores }?.forEach { it.deleteRecursively() }
    }

    /** {situacao, mudou}: ok | sem_internet | sem_dados | erro_dados | sem_login. Chamar fora da thread da tela. */
    fun sincronizar(): JSONObject {
        fun r(s: String) = JSONObject().put("situacao", s)
        val online = atualizarAcessos()
        val (dono, chaveDono) = synchronized(this) { sessaoAberta() } ?: return r("sem_login")
        if (!online) return r("sem_internet")
        val texto = try { baixar("d/${dono.emissao}.json") } catch (e: Exception) { return r("sem_internet") }
            ?: return r("sem_dados")
        val motorNovo = try { baixarMotor(texto, dono, chaveDono) } catch (e: Exception) { return r("sem_internet") }
        return synchronized(this) {
            val (reg, chave) = sessaoAberta() ?: return r("sem_login")
            if (reg.emissao != dono.emissao) return r("sem_login")        // trocou de técnico no meio
            val novos = abrirDados(texto, reg, chave) ?: return r("erro_dados")   // não troca dado bom por ruim
            if (motorNovo != null && !guardarMotor(JSONObject(novos), motorNovo)) return r("erro_dados")
            val mudou = !arquivoDados(reg).exists() || arquivoDados(reg).readText() != texto
            if (mudou) {
                gravar(arquivoDados(reg), texto)
                paginaPronta = null
            }
            idMotor(JSONObject(novos))?.let { id ->                      // só depois de gravar os dados que usam o novo
                ctx.filesDir.listFiles()?.filter { it.name.startsWith("motor_") && it.name != "motor_$id.json" }?.forEach { it.delete() }
            }
            r("ok").put("mudou", mudou)
        }
    }

    // ---------- motor dos checklists ----------
    private var paginaPronta: Pair<String, String>? = null               // dia de montagem + documento

    private fun idMotor(dados: JSONObject): String? =
        if (dados.has("motor")) dados.getJSONObject("motor").getString("id").takeIf { it.matches(Regex("[0-9a-f]{16}")) } else null

    private fun arquivoMotor(id: String) = File(ctx.filesDir, "motor_$id.json")

    private fun abrirMotor(texto: String, dados: JSONObject): String? {
        val m = dados.getJSONObject("motor")
        val j = JSONObject(texto)
        if (j.getInt("versao") != 1) return null
        return Cofre.abrirDados(Base64.decode(m.getString("chave"), Base64.NO_WRAP), j.getString("iv"), j.getString("dados"),
            Cofre.contexto("motor", m.getString("id"), "1"))
    }

    private fun guardarMotor(dados: JSONObject, texto: String): Boolean {
        val id = idMotor(dados) ?: return false
        if (try { abrirMotor(texto, dados) } catch (e: Exception) { null } == null) return false
        gravar(arquivoMotor(id), texto)
        return true
    }

    /** Baixa o motor se os dados pedirem um que ainda não está no celular. null = não precisa. */
    private fun baixarMotor(textoDados: String, r: Registro, chave: ByteArray): String? {
        val id = idMotor(JSONObject(abrirDados(textoDados, r, chave) ?: return null)) ?: return null
        if (arquivoMotor(id).exists()) return null
        return baixar("m/$id.json") ?: throw IOException("motor ainda não chegou")
    }

    /** Documento de checklists do técnico logado, pronto para abrir. Erro se ainda não baixou. */
    @Synchronized
    fun meuChecklist(agora: LocalDateTime = LocalDateTime.now()): String {
        val dia = agora.toLocalDate().toString()
        val dados = JSONObject(dados() ?: throw IllegalStateException("sem dados"))
        if (dados.has("pagina")) return Montador.comMenu(dados.getString("pagina"))          // tela do gestor
        paginaPronta?.let { (d, pagina) -> if (d == dia) return pagina }
        val id = idMotor(dados) ?: throw IllegalStateException("sem checklist publicado")
        val motor = abrirMotor(arquivoMotor(id).readText(), dados) ?: throw IllegalStateException("checklist ilegível")
        return Montador.montar(JSONObject(motor), dados, agora).also { paginaPronta = dia to it }
    }

    // ---------- envio de relatórios (item 4) ----------
    private val fila by lazy { Envio(File(ctx.filesDir, "fila").apply { mkdirs() }) { Limpeza.apagarCopia(ctx, it) } }
    fun limparEnviados() = fila.limparEnviados()

    private fun credencial(): Envio.Credencial? {
        val d = JSONObject(dados() ?: return null)
        if (!d.has("envio")) return null
        val e = d.getJSONObject("envio")
        return Envio.Credencial(e.getString("repositorio"), e.getLong("release"), e.getString("token"), e.getString("chave_publica"))
    }

    /** O Gestão Infra já publicou para onde enviar? */
    fun podeEnviar(): Boolean = try { credencial() != null } catch (e: Exception) { false }

    /** Cifra e põe na fila. `copia`: onde está o PDF em Downloads, para o plano B. `pedidos`: vídeos do relatório.
     *  `rascunho`: marca que o menu.js usa para apagar o rascunho certo depois do envio. Devolve quantos vídeos vão. */
    fun enfileirar(pdf: ByteArray, nome: String, copia: String, pedidos: JSONArray = JSONArray(), rascunho: String = ""): Int {
        val login = sessaoAberta()?.first?.login ?: throw IllegalStateException("sem login")
        val publica = (credencial() ?: throw IllegalStateException("envio não configurado")).chavePublica
        val aceitos = videos.porNaFila(login, pedidos)
        fila.enfileirar(pdf, nome, copia, login, publica, aceitos, rascunho)
        return aceitos.length()
    }

    // ---------- vídeos (Videos.kt) ----------
    val videos by lazy { Videos(File(ctx.filesDir, "videos").apply { mkdirs() }) }

    /** null = sem login ou já tem o máximo neste relatório. */
    fun novoVideo(rascunho: String, chave: String): String? = sessaoAberta()?.let { videos.novo(it.first.login, rascunho, chave) }

    fun listaVideos(rascunho: String): String = (sessaoAberta()?.let { videos.lista(it.first.login, rascunho) } ?: emptyList())
        .joinToString(",", "[", "]") { it.remove("chave_video"); it.toString() }

    fun temVideoNaFila(): Boolean = try { sessaoAberta()?.let { videos.pendentes(it.first.login) > 0 } ?: false } catch (e: Exception) { false }

    fun enviarVideos(parar: () -> Boolean, caixa: (Envio.Credencial) -> Envio.Caixa = { CaixaGitHub(it) }) {
        val (r, chave) = sessaoAberta() ?: return
        if (videos.pendentes(r.login) == 0) return
        val c = credencial() ?: return
        videos.enviarTudo(r.login, c.chavePublica, caixa(c), parar) { assinar(chave, it) }
    }

    // ---------- gestor: aprovar pelo celular (Gestor.kt) ----------
    /** null = este login não é o do gestor. */
    private fun gestor(): Gestor? {
        val (r, chave) = sessaoAberta() ?: return null
        if (!JSONObject(dados() ?: return null).optBoolean("gestor")) return null
        return Gestor(File(ctx.filesDir, "gestor_${r.emissao}"), r.login, r.emissao, chave)
    }

    fun painelDoGestor(): String = gestor()?.paraTela() ?: "{\"painel\":null,\"decisoes\":[]}"

    /** ok | sem_internet | sem_envio (o PC ainda não publicou o endereço) | sem_painel | erro */
    fun atualizarPainel(caixa: (Envio.Credencial) -> Envio.Caixa = { CaixaGitHub(it) }): String = try {
        val g = gestor()
        val c = credencial()
        if (g == null || c == null) "sem_envio" else if (g.atualizar(caixa(c))) "ok" else "sem_painel"
    } catch (e: IOException) { "sem_internet" } catch (e: Exception) { "erro" }

    fun decidir(id: String, aprovar: Boolean, motivo: String, mesmo: Boolean, descartar: Boolean = false) =
        (gestor() ?: throw IllegalStateException("sem login de gestor")).decidir(id, aprovar, motivo, mesmo, descartar)

    fun reenviarDecisao(id: String) { gestor()?.reenviar(id) }
    fun comandar(tipo: String, dados: String): String = (gestor() ?: throw IllegalStateException("sem login de gestor")).comandar(tipo, dados)
    fun desistirComando(n: String) { gestor()?.desistir(n) }
    fun temDecisaoNaFila(): Boolean = gestor()?.temNaFila() ?: false

    fun enviarDecisoes(caixa: (Envio.Credencial) -> Envio.Caixa = { CaixaGitHub(it) }) {
        val g = gestor() ?: return
        if (g.temNaFila()) g.enviar(caixa(credencial() ?: return))
    }

    fun relatorioDoGestor(id: String, caixa: (Envio.Credencial) -> Envio.Caixa = { CaixaGitHub(it) }): ByteArray? {
        val g = gestor() ?: throw IllegalStateException("sem login de gestor")
        return g.relatorio(id, caixa(credencial() ?: throw IllegalStateException("sem endereço")))
    }

    private fun assinar(chave: ByteArray, texto: String) =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(chave, "HmacSHA256")); doFinal(texto.toByteArray(Charsets.UTF_8)) }
            .joinToString("") { "%02x".format(it) }

    fun temNaFila(): Boolean = try { sessaoAberta()?.let { fila.pendentes(it.first.login) > 0 } ?: false } catch (e: Exception) { false }

    /** Envia a fila do técnico logado. Relatório de outro login espera ele entrar de novo. */
    fun enviarFila(caixa: (Envio.Credencial) -> Envio.Caixa = { CaixaGitHub(it) }) {
        val (r, chave) = sessaoAberta() ?: return
        if (fila.pendentes(r.login) == 0) return
        val c = credencial() ?: return
        fila.enviarTudo(r.login, caixa(c)) { assinar(chave, it) }
    }

    /** Relatórios para a tela: a situação daqui (fila, enviado) mais a que o Gestão Infra devolveu. Lista JSON. */
    fun relatorios(): String {
        val login = sessaoAberta()?.first?.login ?: return "[]"
        val d = dados()?.let { JSONObject(it) }
        val retornos = if (d != null && d.has("retornos")) d.getJSONObject("retornos") else JSONObject()
        return fila.lista(login).joinToString(",", "[", "]") { i ->
            val id = i.getString("id")
            if (retornos.has(id)) {
                val r = retornos.getJSONObject(id)
                i.put("situacao", r.getString("situacao")).put("motivo", r.getString("motivo"))
            }
            if (i.has("videos")) {
                val v = i.getJSONArray("videos")
                val ids = (0 until v.length()).map { n -> v.getJSONObject(n).getString("id") }
                i.put("videos", ids.size).put("videos_enviados", videos.enviados(ids))
            }
            i.toString()
        }
    }

    /** O que a tela inicial precisa (sem as chaves e sem os textos dos checklists). */
    fun resumo(): String? {
        val d = JSONObject(dados() ?: return null)
        val id = idMotor(d)
        d.put("checklist", d.has("pagina") || id != null && arquivoMotor(id).exists())
        d.remove("pagina")
        d.remove("motor")
        d.remove("trocas")
        d.remove("envio")
        d.remove("retornos")
        return d.toString()
    }

    /** Dados do técnico logado, descriptografados, ou null se ainda não baixou. */
    @Synchronized
    fun dados(): String? {
        val (reg, chave) = sessaoAberta() ?: return null
        val arquivo = arquivoDados(reg)
        return if (arquivo.exists()) abrirDados(arquivo.readText(), reg, chave) else null
    }

    private fun abrirDados(texto: String, r: Registro, chave: ByteArray): String? = try {
        val j = JSONObject(texto)
        if (j.getInt("versao") != 1) null
        else Cofre.abrirDados(chave, j.getString("iv"), j.getString("dados"), Cofre.contexto("dados", r.login, r.emissao))
    } catch (e: Exception) { null }

    private fun arquivoDados(r: Registro) = File(ctx.filesDir, "dados_${r.emissao}.json")

    private fun gravar(destino: File, texto: String) {
        val temporario = File(destino.path + ".tmp")
        temporario.writeText(texto)
        if (!temporario.renameTo(destino)) throw IOException("não consegui gravar ${destino.name}")
    }

    /** {logado, login, nome} */
    @Synchronized
    fun sessao(): JSONObject {
        val r = sessaoAberta()?.first
        return JSONObject().put("logado", r != null).put("login", r?.login ?: "").put("nome", r?.nome ?: "")
    }

    /** {ok, trocar, erro}. trocar = true: senha padrão certa, falta escolher a pessoal. */
    @Synchronized
    fun entrar(loginDigitado: String, senha: String): JSONObject {
        pendente = null
        val espera = prefs.getLong("bloqueadoAte", 0) - System.currentTimeMillis()
        if (espera in 1..ESPERA_MS) return erro("Muitas tentativas erradas. Espere ${(espera + 999) / 1000} segundos.")

        val login = loginDigitado.trim().lowercase()
        val r = registros.firstOrNull { it.login == login } ?: return senhaErrada()
        val pessoal = senhaPessoal(r)
        if (pessoal != null) {
            val chave = Cofre.abrir(senha, pessoal, Cofre.contexto("pessoal", r.login, r.emissao)) ?: return senhaErrada()
            abrirSessao(r, chave)
            return JSONObject().put("ok", true).put("trocar", false)
        }
        val chave = Cofre.abrir(senha.trim(), r.trancada, Cofre.contexto("padrao", r.login, r.emissao)) ?: return senhaErrada()
        zerarErros()
        pendente = Pendente(r, senha.trim(), chave)
        return JSONObject().put("ok", true).put("trocar", true).put("nome", r.nome)
    }

    @Synchronized
    fun trocarSenha(nova: String, repetida: String): JSONObject {
        val p = pendente ?: return erro("Entre de novo com a senha padrão.")
        if (nova.length < MINIMO_SENHA) return erro("A senha precisa ter pelo menos $MINIMO_SENHA caracteres.")
        if (nova.isBlank()) return erro("A senha não pode ser só espaços.")
        if (nova != repetida) return erro("As duas senhas não são iguais.")
        if (nova.trim() == p.senhaPadrao) return erro("Escolha uma senha diferente da padrão.")

        val r = p.registro
        val t = Cofre.trancar(nova, p.chaveDados, Cofre.contexto("pessoal", r.login, r.emissao))
        val json = JSONObject().put("emissao", r.emissao).put("iteracoes", t.iteracoes)
            .put("sal", t.sal).put("iv", t.iv).put("chave", t.chave)
        if (!prefs.edit().putString("pessoal_${r.login}", json.toString()).commit()) return erro("Não consegui salvar a senha no celular.")
        abrirSessao(r, p.chaveDados)
        pendente = null
        return JSONObject().put("ok", true)
    }

    /** Fecha a sessão; a senha pessoal continua valendo para entrar de novo. */
    @Synchronized
    fun sair() {
        pendente = null
        paginaPronta = null
        prefs.edit().remove("sessao").commit()
    }

    // ---------- senha pessoal e tentativas ----------
    private fun lerTrancada(j: JSONObject) =
        Cofre.Trancada(j.getInt("iteracoes"), j.getString("sal"), j.getString("iv"), j.getString("chave"))

    private fun senhaPessoal(r: Registro): Cofre.Trancada? {
        val j = JSONObject(prefs.getString("pessoal_${r.login}", null) ?: return null)
        return if (j.getString("emissao") == r.emissao) lerTrancada(j) else null      // outra emissão = resetado
    }

    private fun erro(msg: String) = JSONObject().put("ok", false).put("erro", msg)

    private fun senhaErrada(): JSONObject {
        val erros = prefs.getInt("erros", 0) + 1
        if (erros >= MAX_ERROS) {
            prefs.edit().putInt("erros", 0).putLong("bloqueadoAte", System.currentTimeMillis() + ESPERA_MS).commit()
            return erro("Muitas tentativas erradas. Espere 1 minuto.")
        }
        prefs.edit().putInt("erros", erros).commit()
        return erro("Login ou senha incorretos.")
    }

    private fun zerarErros() { prefs.edit().remove("erros").remove("bloqueadoAte").commit() }

    // ---------- sessão (chave de dados cifrada pelo Keystore) ----------
    private fun chaveKeystore(criar: Boolean): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS_SESSAO, null) as? SecretKey)?.let { return it }
        if (!criar) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS_SESSAO, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
    }

    private fun abrirSessao(r: Registro, chaveDados: ByteArray) {
        val cifra = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, chaveKeystore(true)) }
        val dado = cifra.doFinal(chaveDados)
        val json = JSONObject().put("login", r.login).put("emissao", r.emissao)
            .put("iv", Base64.encodeToString(cifra.iv, Base64.NO_WRAP))
            .put("chave", Base64.encodeToString(dado, Base64.NO_WRAP))
        prefs.edit().putString("sessao", json.toString()).commit()
        paginaPronta = null
        zerarErros()
    }

    /** Só vale se a emissão for a atual e o Keystore conseguir abrir a chave. */
    private fun sessaoAberta(): Pair<Registro, ByteArray>? = try { lerSessao() } catch (e: Exception) { null }

    private fun lerSessao(): Pair<Registro, ByteArray>? {
        val j = JSONObject(prefs.getString("sessao", null) ?: return null)
        val r = registros.firstOrNull { it.login == j.getString("login") && it.emissao == j.getString("emissao") } ?: return null
        val chave = chaveKeystore(false) ?: return null
        val chaveDados = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, chave, GCMParameterSpec(128, Base64.decode(j.getString("iv"), Base64.NO_WRAP)))
        }.doFinal(Base64.decode(j.getString("chave"), Base64.NO_WRAP))
        return r to chaveDados
    }
}
