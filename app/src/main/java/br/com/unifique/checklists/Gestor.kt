package br.com.unifique.checklists

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

/**
 * Aprovar relatórios pelo celular (29/12/2026). Só funciona com o login do gestor; quem importa ou recusa é o Gestão Infra, no PC.
 * O formato tem de bater com app_gestor.py do gestao-infra. Tudo passa pelo repositório privado, lacrado com a chave deste login:
 *
 *   gestor-<número>.painel   o que espera aprovação (vale o de maior número)
 *   <id>.gestor              PDF do relatório
 *   <id>.decisao             o que foi decidido aqui
 *   <n>.comando              agendar, criar atividade ou editar o plantão no Integra (30/12/2026); o PC faz e responde no painel
 *
 * No celular ficam a última lista, ainda lacrada, e as decisões que o PC não aplicou. O PDF nunca é guardado.
 */
class Gestor(private val pasta: File, private val login: String, private val emissao: String, private val chave: ByteArray) {

    companion object {
        private val ID = Regex("[0-9a-f]{16}")
        private val PAINEL = Regex("gestor-(\\d{14,16})\\.painel")
        private val TIPO = Regex("[a-z_]{3,20}")                 // o PC confere o tipo: pedido novo não precisa de app novo
        private val TRAVA = Any()                    // tela e segundo plano usam os mesmos arquivos
        private val ENVIANDO = Any()
    }

    private val arquivoPainel = File(pasta, "painel.json")          // {nome, dados}
    private val arquivoDecisoes = File(pasta, "decisoes.json")      // {id: {id, aprovar, motivo, mesmo, n, estado, erro, enviado_em}}
    private val arquivoComandos = File(pasta, "comandos.json")      // {n: {n, tipo, dados, estado, erro, criado_em}}

    private fun contexto(anexo: String) = Cofre.contexto("gestor", login, emissao) + "|$anexo"

    private fun gravar(destino: File, texto: String) {
        pasta.mkdirs()
        val temporario = File(destino.path + ".tmp")
        temporario.writeText(texto)
        if (!temporario.renameTo(destino)) throw IOException("não consegui gravar ${destino.name}")
    }

    // ---------- lista ----------
    private fun guardado(): JSONObject? = try { JSONObject(arquivoPainel.readText()) } catch (e: Exception) { null }

    private fun abrirPainel(nome: String, dados: ByteArray): JSONObject? =
        Cofre.deslacrar(chave, dados, contexto(nome))?.let { JSONObject(String(it, Charsets.UTF_8)) }

    private fun painel(): JSONObject? = guardado()?.let { abrirPainel(it.getString("nome"), Base64.getDecoder().decode(it.getString("dados"))) }

    /** {painel, decisoes} para a página. */
    fun paraTela(): String = synchronized(TRAVA) {
        JSONObject().put("painel", painel() ?: JSONObject.NULL).put("decisoes", JSONArray(decisoes())).put("comandos", JSONArray(comandos())).toString()
    }

    /** Baixa a lista mais nova. false = não há nenhuma deste acesso na caixa. */
    fun atualizar(caixa: Envio.Caixa): Boolean {
        for (tentativa in 0..1) {                    // o PC pode trocar de lista entre o listar e o baixar
            val nomes = caixa.listar().keys.filter { it.matches(PAINEL) }.sortedByDescending { PAINEL.matchEntire(it)!!.groupValues[1].toLong() }
            for (nome in nomes) {
                if (guardado()?.optString("nome") == nome) return true
                val dados = caixa.baixar(nome) ?: continue
                val novo = abrirPainel(nome, dados) ?: continue
                synchronized(TRAVA) {
                    gravar(arquivoPainel, JSONObject().put("nome", nome).put("dados", Base64.getEncoder().encodeToString(dados)).toString())
                    soltarResolvidas(novo)
                }
                return true
            }
            if (nomes.isEmpty()) return false
        }
        return false
    }

    /** Decisão que o PC já aplicou (o relatório saiu da lista) ou devolveu (traz o mesmo `n`): não precisa mais dela aqui. */
    private fun soltarResolvidas(novo: JSONObject) {
        val lista = novo.getJSONArray("pendentes")
        val pendentes = (0 until lista.length()).map { lista.getJSONObject(it) }.associateBy { it.getString("id") }
        val ficam = decisoes().filter { d ->
            val r = pendentes[d.getString("id")] ?: return@filter false
            r.optJSONObject("volta")?.optString("n") != d.getString("n")
        }
        gravarDecisoes(ficam)
        // Comando que o PC já recebeu (aparece na lista dele, com a situação): sai daqui, a tela mostra a do PC.
        val recebidos = novo.optJSONArray("comandos")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("n") }.toSet() } ?: emptySet()
        gravarComandos(comandos().filter { it.getString("n") !in recebidos })
    }

    // ---------- comandos para o Integra (30/12/2026) ----------
    private fun comandos(): List<JSONObject> = try {
        val j = JSONObject(arquivoComandos.readText())
        j.keys().asSequence().map { j.getJSONObject(it) }.toList()
    } catch (e: Exception) { emptyList() }

    private fun gravarComandos(lista: List<JSONObject>) =
        gravar(arquivoComandos, JSONObject().also { j -> lista.forEach { j.put(it.getString("n"), it) } }.toString())

    /** Guarda o pedido; sai assim que houver internet. Devolve o número dele. */
    fun comandar(tipo: String, dados: String): String = synchronized(TRAVA) {
        require(tipo.matches(TIPO)) { "pedido desconhecido" }
        require(dados.length <= 8000) { "pedido grande demais" }
        val conteudo = JSONObject(dados)
        val n = ByteArray(8).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val novo = JSONObject().put("n", n).put("tipo", tipo).put("dados", conteudo).put("estado", "fila").put("erro", "").put("criado_em", System.currentTimeMillis())
        gravarComandos(comandos() + novo)
        n
    }

    /** O pedido não saiu e ainda não foi enviado: pode ser desistido aqui. */
    fun desistir(n: String) = synchronized(TRAVA) { gravarComandos(comandos().filter { !(it.getString("n") == n && it.getString("estado") == "fila") }) }

    /** O PDF, ou null se o relatório não espera mais aprovação. */
    fun relatorio(id: String, caixa: Envio.Caixa): ByteArray? {
        require(id.matches(ID)) { "relatório desconhecido" }
        val nome = "$id.gestor"
        if (nome !in caixa.listar()) return null
        val lacrado = caixa.baixar(nome) ?: return null
        return Cofre.deslacrar(chave, lacrado, contexto(nome)) ?: throw IllegalStateException("relatório ilegível")
    }

    // ---------- decisões ----------
    private fun decisoes(): List<JSONObject> = try {
        val j = JSONObject(arquivoDecisoes.readText())
        j.keys().asSequence().map { j.getJSONObject(it) }.toList()
    } catch (e: Exception) { emptyList() }

    private fun gravarDecisoes(lista: List<JSONObject>) =
        gravar(arquivoDecisoes, JSONObject().also { j -> lista.forEach { j.put(it.getString("id"), it) } }.toString())

    fun decidir(id: String, aprovar: Boolean, motivo: String, mesmo: Boolean, descartar: Boolean = false) = synchronized(TRAVA) {
        require(id.matches(ID)) { "relatório desconhecido" }
        require(aprovar || descartar || motivo.isNotBlank()) { "escreva o motivo" }
        val n = ByteArray(8).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val nova = JSONObject().put("id", id).put("aprovar", aprovar).put("motivo", motivo.trim().take(500)).put("mesmo", mesmo).put("descartar", descartar)
            .put("n", n).put("estado", "fila").put("erro", "").put("enviado_em", 0)
        gravarDecisoes(decisoes().filter { it.getString("id") != id } + nova)
    }

    /** O PC não respondeu: põe a mesma decisão na fila de novo. */
    fun reenviar(id: String) = synchronized(TRAVA) {
        gravarDecisoes(decisoes().onEach { if (it.getString("id") == id) it.put("estado", "fila").put("erro", "") })
    }

    fun temNaFila() = synchronized(TRAVA) { decisoes().any { it.getString("estado") == "fila" } || comandos().any { it.getString("estado") == "fila" } }

    /** Sem conexão: IOException (tentar depois). Token recusado: ErroCredencial. */
    fun enviar(caixa: Envio.Caixa): Unit = synchronized(ENVIANDO) {
        val fila = synchronized(TRAVA) { decisoes().filter { it.getString("estado") == "fila" } }
        val pedidos = synchronized(TRAVA) { comandos().filter { it.getString("estado") == "fila" } }
        if (fila.isEmpty() && pedidos.isEmpty()) return
        try {
            caixa.listar()                           // a mesma decisão pode já estar lá: subir() troca
            for (d in fila) {
                val nome = "${d.getString("id")}.decisao"
                val corpo = JSONObject().put("aprovar", d.getBoolean("aprovar")).put("motivo", d.getString("motivo"))
                    .put("mesmo", d.getBoolean("mesmo")).put("n", d.getString("n")).put("descartar", d.optBoolean("descartar"))
                caixa.subir(nome, Cofre.lacrar(chave, corpo.toString().toByteArray(Charsets.UTF_8), contexto(nome)))
                anotar(d) { it.put("estado", "enviado").put("erro", "").put("enviado_em", System.currentTimeMillis()) }
            }
            for (c in pedidos) {
                val nome = "${c.getString("n")}.comando"
                val corpo = JSONObject().put("tipo", c.getString("tipo")).put("dados", c.getJSONObject("dados")).put("n", c.getString("n"))
                caixa.subir(nome, Cofre.lacrar(chave, corpo.toString().toByteArray(Charsets.UTF_8), contexto(nome)))
                synchronized(TRAVA) { gravarComandos(comandos().onEach { if (it.getString("n") == c.getString("n")) it.put("estado", "enviado").put("erro", "") }) }
            }
        } catch (e: Exception) {
            val msg = if (e is IOException) "Sem internet: sai sozinha quando voltar." else e.message ?: "O envio foi recusado."
            fila.forEach { d -> anotar(d) { if (it.getString("estado") == "fila") it.put("erro", msg) } }
            synchronized(TRAVA) { gravarComandos(comandos().onEach { if (it.getString("estado") == "fila") it.put("erro", msg) }) }
            throw e
        }
    }

    private fun anotar(d: JSONObject, mudar: (JSONObject) -> Unit) = synchronized(TRAVA) {
        gravarDecisoes(decisoes().onEach { if (it.getString("n") == d.getString("n")) mudar(it) })
    }
}
