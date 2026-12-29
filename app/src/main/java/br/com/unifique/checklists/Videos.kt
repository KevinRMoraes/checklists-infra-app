package br.com.unifique.checklists

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Vídeos gravados nos checklists (29/12/2026). O formato do envio tem de bater com app_entrada.py do gestao-infra.
 *
 * Cada vídeo é uma pasta com info.json, bruto.mp4 (como saiu da câmera) e video.mp4 (reduzido). Fica aqui, e não no rascunho,
 * porque o Android pode fechar a tela do app enquanto a câmera está aberta.
 *   gravando -> preparando -> pronto -> enviado        (ou "erro", se não deu para preparar)
 * Só sai do celular depois que o relatório dele foi gerado ("fila"), em partes cifradas para o PC do Kevin.
 */
class Videos(private val pasta: File) {

    companion object {
        const val MAXIMO_SEGUNDOS = 60
        const val MAXIMO_POR_RELATORIO = 5
        private const val TAMANHO_PARTE = 8 * 1024 * 1024
        private const val DIAS_PARADO = 45L
        private val ID = Regex("^[0-9a-f]{16}$")
        private val TRAVA = Any()
        private val ENVIANDO = Any()
    }

    private fun agora() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))
    private fun itens(): List<File> = pasta.listFiles()?.filter { File(it, "info.json").exists() } ?: emptyList()
    private fun ler(item: File) = JSONObject(File(item, "info.json").readText())
    private fun gravar(item: File, info: JSONObject) {
        val temporario = File(item, "info.tmp")
        temporario.writeText(info.toString())
        if (!temporario.renameTo(File(item, "info.json"))) throw IOException("não consegui guardar o vídeo")
    }
    private fun item(id: String): File? = if (ID.matches(id)) File(pasta, id).takeIf { File(it, "info.json").exists() } else null
    private fun mudar(id: String, acao: (JSONObject) -> Unit) = synchronized(TRAVA) {
        item(id)?.let { val i = ler(it); acao(i); gravar(it, i) }
        Unit
    }

    fun bruto(id: String) = File(File(pasta, id), "bruto.mp4")
    fun reduzido(id: String) = File(File(pasta, id), "video.mp4")
    /** O arquivo para assistir, ou null se já foi enviado (e apagado daqui). */
    fun arquivo(id: String): File? = item(id)?.let { listOf(reduzido(id), bruto(id)).firstOrNull { f -> f.length() > 0 } }

    /** Reserva o lugar de um vídeo antes de abrir a câmera. null = já tem o máximo neste relatório. */
    fun novo(login: String, rascunho: String, chave: String): String? = synchronized(TRAVA) {
        itens().filter { ler(it).getString("estado") == "gravando" }.forEach { it.deleteRecursively() }     // câmera que nunca voltou
        if (lista(login, rascunho).size >= MAXIMO_POR_RELATORIO) return null
        val id = ByteArray(8).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val item = File(pasta, id).apply { mkdirs() }
        gravar(item, JSONObject().put("id", id).put("login", login).put("rascunho", rascunho).put("chave", chave)
            .put("estado", "gravando").put("criado", agora()).put("segundos", 0).put("fila", false).put("enviadas", 0).put("partes", 0).put("erro", ""))
        return id
    }

    /** O vídeo que está sendo gravado agora (só pode haver um). */
    fun gravando(): String? = synchronized(TRAVA) { itens().firstOrNull { ler(it).getString("estado") == "gravando" }?.name }

    fun gravou(id: String, segundos: Int) = mudar(id) { it.put("estado", "preparando").put("segundos", segundos) }
    fun paraPreparar(): List<String> = synchronized(TRAVA) {
        itens().map(::ler).filter { it.getString("estado") == "preparando" }.sortedBy { it.getString("criado") }.map { it.getString("id") }
    }

    /** Conta as tentativas em disco: se reduzir derrubar o app, na próxima abertura vai o original em vez de cair de novo. */
    fun podeTentar(id: String): Boolean {
        var antes = 0
        mudar(id) { antes = if (it.has("tentativas")) it.getInt("tentativas") else 0; it.put("tentativas", antes + 1) }
        return antes < 2
    }

    /** `reduziu` = video.mp4 está pronto; false = segue com o original. */
    fun preparado(id: String, reduziu: Boolean) {
        if (reduziu) bruto(id).delete() else { reduzido(id).delete(); bruto(id).renameTo(reduzido(id)) }
        mudar(id) { it.put("estado", "pronto") }
    }
    fun naoDeu(id: String, motivo: String) = mudar(id) { it.put("estado", "erro").put("erro", motivo) }
    fun remover(id: String) = synchronized(TRAVA) { item(id)?.deleteRecursively(); Unit }

    /** O técnico tirou o vídeo do checklist. Se ele já faz parte de um relatório gerado, só sai da lista: continua indo para o PC. */
    fun soltar(id: String) = synchronized(TRAVA) {
        val i = item(id)?.let(::ler)
        if (i != null) { if (i.getBoolean("fila")) mudar(id) { it.put("rascunho", "") } else remover(id) }
    }

    fun lista(login: String, rascunho: String): List<JSONObject> = synchronized(TRAVA) {
        itens().map(::ler).filter { it.getString("login") == login && it.getString("rascunho") == rascunho && it.getString("estado") != "gravando" }
            .sortedBy { it.getString("criado") }
    }

    /** O relatório foi gerado com estes vídeos: podem sair. Ignora os que não existem ou deram erro. */
    fun porNaFila(login: String, pedidos: JSONArray): JSONArray = synchronized(TRAVA) {
        val aceitos = JSONArray()
        for (n in 0 until pedidos.length()) {
            val p = pedidos.getJSONObject(n)
            val item = item(p.getString("id")) ?: continue
            val i = ler(item)
            if (i.getString("login") != login || i.getString("estado") in listOf("erro", "gravando")) continue
            gravar(item, i.put("fila", true))
            aceitos.put(JSONObject().put("id", item.name).put("nome", p.getString("nome")).put("secao", p.getString("secao"))
                .put("pergunta", p.getString("pergunta")).put("segundos", i.getInt("segundos")))
        }
        return aceitos
    }

    private fun naFila(login: String) = synchronized(TRAVA) {
        itens().filter { val i = ler(it); i.getBoolean("fila") && i.getString("estado") == "pronto" && i.getString("login") == login }
            .sortedBy { ler(it).getString("criado") }
    }
    fun pendentes(login: String): Int = naFila(login).size

    /** Quantos destes vídeos já foram enviados. */
    fun enviados(ids: List<String>): Int = synchronized(TRAVA) { ids.count { id -> item(id)?.let { ler(it).getString("estado") == "enviado" } ?: false } }

    /** Vídeo de checklist abandonado e registro de vídeo já enviado: saem depois de um tempo. O que está na fila fica. */
    fun limpar() = synchronized(TRAVA) {
        val limite = LocalDateTime.now().minusDays(DIAS_PARADO).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))
        for (item in itens()) {
            val i = ler(item)
            val espera = i.getBoolean("fila") && i.getString("estado") == "pronto"
            if (!espera && i.getString("criado") < limite) item.deleteRecursively()
        }
    }

    // ---------- envio ----------
    /** Envia os vídeos na fila. Sem conexão ou `parar`: IOException, e continua da parte em que estava. */
    fun enviarTudo(login: String, chavePublica: String, caixa: Envio.Caixa, parar: () -> Boolean, assinar: (String) -> String) = synchronized(ENVIANDO) {
        while (true) {
            val item = naFila(login).firstOrNull() ?: break
            try {
                enviarUm(item, login, chavePublica, caixa, parar, assinar)
            } catch (e: Exception) {
                val msg = if (e is Envio.ErroCredencial) e.message ?: "envio recusado" else if (e is IOException) "a conexão caiu; continua de onde parou" else "erro ${e.javaClass.simpleName}"
                mudar(item.name) { it.put("erro", msg) }
                throw e
            }
        }
    }

    private fun enviarUm(item: File, login: String, chavePublica: String, caixa: Envio.Caixa, parar: () -> Boolean, assinar: (String) -> String) {
        val id = item.name
        val video = reduzido(id)
        val bytes = video.length()
        val total = ((bytes + TAMANHO_PARTE - 1) / TAMANHO_PARTE).toInt()
        if (total == 0) { remover(id); return }
        val info = synchronized(TRAVA) {
            val i = ler(item)
            // Uma chave por vídeo, sorteada uma vez: a mesma parte sai igual se o envio precisar continuar depois.
            // A chave trancada muda se o PC trocar a dele, mas as partes que já subiram continuam valendo.
            if (!i.has("chave_video")) i.put("chave_video", Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes)))
            gravar(item, i.put("partes", total))
            i
        }
        val chave = Base64.getDecoder().decode(info.getString("chave_video"))
        val nomeDe = { i: Int -> "$id.v%03d".format(i) }
        val puroDe = { i: Int -> minOf(TAMANHO_PARTE.toLong(), bytes - i.toLong() * TAMANHO_PARTE).toInt() }
        for (tentativa in 0..1) {
            val la = caixa.listar()
            if ("$id.vfim" in la) { concluir(id); return }
            val faltam = (0 until total).filter { la[nomeDe(it)] != puroDe(it) + 16L }
            if (faltam.isEmpty()) break
            if (tentativa == 1) throw IOException("uma parte não chegou inteira")
            var feitas = total - faltam.size
            for (i in faltam) {
                if (parar()) throw IOException("interrompido")
                val bloco = ByteArray(puroDe(i))
                RandomAccessFile(video, "r").use { it.seek(i.toLong() * TAMANHO_PARTE); it.readFully(bloco) }
                val cifra = Cipher.getInstance("AES/GCM/NoPadding").apply {
                    // o número da parte como IV: nunca repete com a mesma chave, porque cada chave é de um vídeo só
                    init(Cipher.ENCRYPT_MODE, SecretKeySpec(chave, "AES"), GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(8, i).array()))
                    updateAAD("checklists-infra|video|$id|$login|$i|$total".toByteArray(Charsets.UTF_8))
                }
                caixa.subir(nomeDe(i), cifra.doFinal(bloco))
                feitas++
                mudar(id) { it.put("enviadas", feitas).put("erro", "") }
            }
        }
        val trancada = Base64.getEncoder().encodeToString(Envio.trancarParaPc(chave, chavePublica))
        val fecho = JSONObject().put("login", login).put("partes", total).put("bytes", bytes.toString()).put("chave", trancada)
            .put("assinatura", assinar("checklists-infra|video|$id|$login|$total|$bytes|$trancada"))
        caixa.subir("$id.vfim", fecho.toString().toByteArray(Charsets.UTF_8))
        concluir(id)
    }

    private fun concluir(id: String) {
        mudar(id) { it.put("estado", "enviado").put("enviadas", it.getInt("partes")).put("erro", ""); it.remove("chave_video") }
        reduzido(id).delete(); bruto(id).delete()
    }
}
