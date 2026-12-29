package br.com.unifique.checklists

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * Fila de relatórios (fase 2, item 4 — 28/12/2026). O formato tem de bater com app_entrada.py do gestao-infra.
 *
 *  - Ao gerar o PDF, ele é cifrado na hora para o PC do Kevin (nem este celular abre de novo) e entra na fila.
 *  - Vai em partes: se a conexão cair, continua da parte em que parou.
 *  - Antes de fechar o envio, confere no GitHub se cada parte chegou inteira. O PC confere o SHA-256 de novo.
 */
class Envio(private val pasta: File, private val apagarCopia: (String) -> Boolean) {

    /** Vem dentro dos dados criptografados do técnico. */
    class Credencial(val repositorio: String, val release: Long, val token: String, val chavePublica: String)

    class ErroCredencial(msg: String) : Exception(msg)

    interface Caixa {
        /** Nome -> tamanho do que já chegou inteiro. */
        fun listar(): Map<String, Long>
        fun subir(nome: String, dados: ByteArray)
        /** Conteúdo de um anexo já listado, ou null se ele saiu de lá. */
        fun baixar(nome: String): ByteArray?
    }

    companion object {
        private val MAGICA = "UNQR1\n".toByteArray()
        private const val TAMANHO_PARTE = 4 * 1024 * 1024
        private const val DIAS_HISTORICO = 45L
        private val TRAVA = Any()                    // tela e segundo plano usam a mesma fila
        private val ENVIANDO = Any()

        /** Tranca uma chave para só o PC do Kevin abrir (RSA-OAEP). */
        fun trancarParaPc(chave: ByteArray, chavePublica: String): ByteArray {
            val publica = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(chavePublica)))
            return Cipher.getInstance("RSA/ECB/OAEPPadding").run {
                init(Cipher.ENCRYPT_MODE, publica, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
                doFinal(chave)
            }
        }
    }

    private fun agora() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"))
    private fun itens(): List<File> = pasta.listFiles()?.filter { File(it, "info.json").exists() } ?: emptyList()
    private fun ler(item: File) = JSONObject(File(item, "info.json").readText())
    private fun gravar(item: File, info: JSONObject) {
        val temporario = File(item, "info.tmp")
        temporario.writeText(info.toString())
        if (!temporario.renameTo(File(item, "info.json"))) throw IOException("não consegui gravar a fila")
    }

    /** Põe o PDF na fila. O mesmo relatório gerado de novo antes de sair substitui o anterior. */
    fun enfileirar(pdf: ByteArray, nome: String, copia: String, login: String, chavePublica: String,
                   videos: JSONArray = JSONArray(), rascunho: String = ""): String = synchronized(TRAVA) {
        val sorteio = SecureRandom()
        val id = ByteArray(8).also(sorteio::nextBytes).joinToString("") { "%02x".format(it) }
        val chave = ByteArray(32).also(sorteio::nextBytes)
        val iv = ByteArray(12).also(sorteio::nextBytes)
        val trancada = trancarParaPc(chave, chavePublica)
        val meta = JSONObject().put("nome", nome).put("gerado_em", agora()).put("videos", videos).toString().toByteArray(Charsets.UTF_8)
        val cifra = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(chave, "AES"), GCMParameterSpec(128, iv))
            updateAAD("checklists-infra|relatorio|$id|$login".toByteArray(Charsets.UTF_8))
        }

        val item = File(pasta, id).apply { mkdirs() }
        try {
            File(item, "envelope.bin").outputStream().buffered().use { s ->
                s.write(MAGICA)
                s.write(byteArrayOf((trancada.size shr 8).toByte(), trancada.size.toByte()))
                s.write(trancada)
                s.write(iv)
                cifra.update(byteArrayOf((meta.size shr 24).toByte(), (meta.size shr 16).toByte(), (meta.size shr 8).toByte(), meta.size.toByte()))
                    ?.let { b -> s.write(b) }
                cifra.update(meta)?.let { b -> s.write(b) }
                s.write(cifra.doFinal(pdf))
            }
            gravar(item, JSONObject().put("id", id).put("nome", nome).put("login", login).put("copia", copia)
                .put("criado", agora()).put("situacao", "fila").put("enviadas", 0).put("partes", partes(item)).put("erro", "").put("videos", videos).put("rascunho", rascunho))
        } catch (e: Throwable) {
            item.deleteRecursively()
            throw e
        }
        for (outro in itens()) {
            if (outro.name == id) continue
            val i = ler(outro)
            if (i.getString("situacao") == "fila" && i.getInt("enviadas") == 0 && i.getString("nome") == nome && i.getString("login") == login) {
                if (i.getString("copia").isNotEmpty() && i.getString("copia") != copia) apagarCopia(i.getString("copia"))
                outro.deleteRecursively()
            }
        }
        return id
    }

    private fun partes(item: File) = ((File(item, "envelope.bin").length() + TAMANHO_PARTE - 1) / TAMANHO_PARTE).toInt()

    fun pendentes(login: String): Int = synchronized(TRAVA) {
        itens().count { val i = ler(it); i.getString("situacao") == "fila" && i.getString("login") == login }
    }

    /** Lista para a tela, do mais novo para o mais antigo; apaga o histórico velho. */
    fun lista(login: String): List<JSONObject> = synchronized(TRAVA) {
        val limite = LocalDateTime.now().minusDays(DIAS_HISTORICO).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"))
        itens().forEach { val i = ler(it); if (i.getString("situacao") == "enviado" && i.getString("criado") < limite) it.deleteRecursively() }
        itens().map(::ler).filter { it.getString("login") == login }.sortedByDescending { it.getString("criado") }
    }

    /**
     * Envia tudo o que está na fila deste técnico. Devolve quantos saíram.
     * Sem conexão: IOException (tentar depois). Token recusado: ErroCredencial (não adianta insistir).
     */
    fun enviarTudo(login: String, caixa: Caixa, assinar: (String) -> String): Int = synchronized(ENVIANDO) {
        var enviados = 0
        val fila = synchronized(TRAVA) { itens().filter { val i = ler(it); i.getString("situacao") == "fila" && i.getString("login") == login } }
        for (item in fila.sortedBy { ler(it).getString("criado") }) {
            try {
                enviarUm(item, login, caixa, assinar)
                enviados++
            } catch (e: Exception) {
                val msg = when (e) {
                    is ErroCredencial -> e.message ?: "envio recusado"
                    is IOException -> "a conexão caiu; continua de onde parou"
                    else -> "erro ${e.javaClass.simpleName}"
                }
                synchronized(TRAVA) { if (item.exists()) gravar(item, ler(item).put("erro", msg)) }
                throw e
            }
        }
        return enviados
    }

    private fun enviarUm(item: File, login: String, caixa: Caixa, assinar: (String) -> String) {
        val envelope = File(item, "envelope.bin")
        val id = item.name
        val total = partes(item)
        val nomeDe = { i: Int -> "$id.%03d".format(i) }
        val tamanhoDe = { i: Int -> minOf(TAMANHO_PARTE.toLong(), envelope.length() - i.toLong() * TAMANHO_PARTE) }

        // O GitHub é quem diz o que já chegou: cobre queda no meio, celular reiniciado e parte incompleta
        for (tentativa in 0..1) {
            val la = caixa.listar()
            if ("$id.fim" in la) { concluir(item); return }                       // caiu bem na resposta do fecho
            val faltam = (0 until total).filter { la[nomeDe(it)] != tamanhoDe(it) }
            if (faltam.isEmpty()) break
            if (tentativa == 1) throw IOException("uma parte não chegou inteira")
            var feitas = total - faltam.size
            for (i in faltam) {
                val bloco = ByteArray(tamanhoDe(i).toInt())
                RandomAccessFile(envelope, "r").use { it.seek(i.toLong() * TAMANHO_PARTE); it.readFully(bloco) }
                caixa.subir(nomeDe(i), bloco)
                feitas++
                synchronized(TRAVA) { gravar(item, ler(item).put("enviadas", feitas).put("erro", "")) }
            }
        }

        val resumo = MessageDigest.getInstance("SHA-256")
        envelope.inputStream().use { e ->
            val bloco = ByteArray(64 * 1024)
            while (true) { val n = e.read(bloco); if (n < 0) break; resumo.update(bloco, 0, n) }
        }
        val sha = resumo.digest().joinToString("") { "%02x".format(it) }
        val bytes = envelope.length()
        val fecho = JSONObject().put("login", login).put("partes", total).put("bytes", bytes.toString()).put("sha256", sha)
            .put("assinatura", assinar("checklists-infra|relatorio|$id|$login|$total|$bytes|$sha"))
        caixa.subir("$id.fim", fecho.toString().toByteArray(Charsets.UTF_8))
        concluir(item)
    }

    private fun concluir(item: File) = synchronized(TRAVA) {
        val i = ler(item)
        gravar(item, i.put("situacao", "enviado").put("enviadas", i.getInt("partes")).put("enviado_em", agora()).put("erro", ""))
        File(item, "envelope.bin").delete()
        limparEnviados()
    }

    /** O PDF em Downloads só serve enquanto o relatório não saiu. Pega também os enviados por versões até a 1.0.14. */
    fun limparEnviados() = synchronized(TRAVA) {
        for (item in itens()) {
            val i = ler(item)
            if (i.getString("situacao") == "enviado" && i.getString("copia").isNotEmpty() && apagarCopia(i.getString("copia")))
                gravar(item, i.put("copia", ""))
        }
    }
}

/** Anexos da Release "entrada" do repositório privado: somem de verdade depois que o Gestão Infra baixa. */
class CaixaGitHub(
    private val c: Envio.Credencial,
    private val api: String = "https://api.github.com",
    private val uploads: String = "https://uploads.github.com"
) : Envio.Caixa {
    private val ids = HashMap<String, Long>()

    private fun pedir(metodo: String, endereco: String, corpo: ByteArray? = null): Pair<Int, String> {
        val con = (URL(endereco).openConnection() as HttpURLConnection).apply {
            requestMethod = metodo
            connectTimeout = 15000; readTimeout = 120_000
            setRequestProperty("Authorization", "Bearer ${c.token}")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            if (corpo != null) {
                con.doOutput = true
                con.setRequestProperty("Content-Type", "application/octet-stream")
                con.setFixedLengthStreamingMode(corpo.size)
                con.outputStream.use { it.write(corpo) }
            }
            val codigo = con.responseCode
            val saida = ByteArrayOutputStream()
            (if (codigo < 400) con.inputStream else con.errorStream)?.use { it.copyTo(saida) }
            if (codigo == 401 || codigo == 403 || codigo == 404)
                throw Envio.ErroCredencial("o GitHub recusou o envio ($codigo). Avise o Kevin.")
            return codigo to String(saida.toByteArray(), Charsets.UTF_8)
        } finally {
            con.disconnect()
        }
    }

    override fun listar(): Map<String, Long> {
        ids.clear()
        val tamanhos = HashMap<String, Long>()
        var pagina = 1
        while (true) {
            val (codigo, texto) = pedir("GET", "$api/repos/${c.repositorio}/releases/${c.release}/assets?per_page=100&page=$pagina")
            if (codigo != 200) throw IOException("HTTP $codigo")
            val lista = JSONObject("{\"a\":$texto}").getJSONArray("a")
            for (i in 0 until lista.length()) {
                val a = lista.getJSONObject(i)
                ids[a.getString("name")] = a.getLong("id")
                if (a.getString("state") == "uploaded") tamanhos[a.getString("name")] = a.getLong("size")
            }
            if (lista.length() < 100) return tamanhos
            pagina++
        }
    }

    override fun baixar(nome: String): ByteArray? {
        var endereco = "$api/repos/${c.repositorio}/releases/assets/${ids[nome] ?: return null}"
        var comToken = true
        repeat(4) {
            val con = (URL(endereco).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 120_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/octet-stream")
                if (comToken) setRequestProperty("Authorization", "Bearer ${c.token}")
            }
            try {
                when (val codigo = con.responseCode) {
                    200 -> return con.inputStream.use { it.readBytes() }
                    301, 302, 303, 307, 308 -> {     // o arquivo fica em outro servidor: o token não vai junto
                        endereco = con.getHeaderField("Location") ?: throw IOException("sem endereço")
                        if (api.startsWith("https:") && !endereco.startsWith("https:")) throw IOException("endereço sem segurança")
                        comToken = false
                    }
                    404 -> return null
                    401, 403 -> throw Envio.ErroCredencial("o GitHub recusou o acesso ($codigo)")
                    else -> throw IOException("HTTP $codigo")
                }
            } finally {
                con.disconnect()
            }
        }
        throw IOException("endereços demais")
    }

    override fun subir(nome: String, dados: ByteArray) {
        ids.remove(nome)?.let { pedir("DELETE", "$api/repos/${c.repositorio}/releases/assets/$it") }   // sobra de envio interrompido
        val (codigo, texto) = pedir("POST", "$uploads/repos/${c.repositorio}/releases/${c.release}/assets?name=$nome", dados)
        if (codigo != 201) throw IOException("HTTP $codigo")
        // O celular apaga tudo depois do envio: a parte tem de ter chegado igual, não só com o mesmo tamanho
        val resumo = JSONObject(texto).optString("digest")
        val certo = "sha256:" + MessageDigest.getInstance("SHA-256").digest(dados).joinToString("") { "%02x".format(it) }
        if (resumo.startsWith("sha256:") && resumo != certo) {
            pedir("DELETE", "$api/repos/${c.repositorio}/releases/assets/${JSONObject(texto).getLong("id")}")
            throw IOException("uma parte chegou diferente")
        }
    }
}
