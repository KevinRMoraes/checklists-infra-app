package br.com.unifique.checklists

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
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
 * entrar() e trocarSenha() demoram de propósito (600 mil iterações): chamar fora da thread da tela.
 */
class Acesso(private val ctx: Context) {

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

    private val registros: List<Registro> by lazy {
        val lista = JSONObject(ctx.assets.open("acessos.json").bufferedReader().use { it.readText() }).getJSONArray("acessos")
        (0 until lista.length()).map { i ->
            val a = lista.getJSONObject(i)
            Registro(a.getString("login"), a.getString("nome"), a.getString("emissao"), lerTrancada(a))
        }
    }

    /** {logado, login, nome} */
    @Synchronized
    fun sessao(): JSONObject {
        val r = try { registroDaSessao() } catch (e: Exception) { null }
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
        zerarErros()
    }

    /** Só vale se a emissão for a atual e o Keystore conseguir abrir a chave. */
    private fun registroDaSessao(): Registro? {
        val j = JSONObject(prefs.getString("sessao", null) ?: return null)
        val r = registros.firstOrNull { it.login == j.getString("login") && it.emissao == j.getString("emissao") } ?: return null
        val chave = chaveKeystore(false) ?: return null
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, chave, GCMParameterSpec(128, Base64.decode(j.getString("iv"), Base64.NO_WRAP)))
        }.doFinal(Base64.decode(j.getString("chave"), Base64.NO_WRAP))
        return r
    }
}
