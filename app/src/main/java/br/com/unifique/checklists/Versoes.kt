package br.com.unifique.checklists

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Última versão publicada do app (Releases do repositório público checklists-infra-app).
 *
 * Pergunta pelo endereço comum ".../releases/latest", que redireciona para ".../tag/v1.0.N". A API do GitHub só é usada
 * para o texto do que mudou: ela limita as consultas por hora por internet, e todos no Wi-Fi da empresa dividem o limite.
 */
object Versoes {
    private const val REPOSITORIO = "KevinRMoraes/checklists-infra-app"
    private val TAG = Regex("^v(\\d+\\.\\d+\\.(\\d+))$")

    data class Versao(val codigo: Long, val nome: String, val urlApk: String)

    /** "v1.0.13" -> versão com o endereço do APK (nome fixo, dado pelo "2. Gerar APK"); null se não for uma versão. */
    fun daEtiqueta(etiqueta: String): Versao? {
        val (nome, codigo) = TAG.find(etiqueta)?.destructured ?: return null
        return Versao(codigo.toLongOrNull() ?: return null, nome,
            "https://github.com/$REPOSITORIO/releases/download/v$nome/checklists-unifique-v$nome.apk")
    }

    /** Sem internet ou resposta estranha: IOException. */
    fun ultima(site: String = "https://github.com"): Versao {
        val con = (URL("$site/$REPOSITORIO/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 8000; instanceFollowRedirects = false; requestMethod = "HEAD"
        }
        try {
            if (con.responseCode !in 300..399) throw IOException("HTTP ${con.responseCode}")
            return daEtiqueta(con.getHeaderField("Location").orEmpty().substringAfterLast('/'))
                ?: throw IOException("versão não reconhecida")
        } finally {
            con.disconnect()
        }
    }

    /** O que mudou na versão, ou "" se não der para saber. */
    fun notas(nome: String, api: String = "https://api.github.com"): String = try {
        val con = (URL("$api/repos/$REPOSITORIO/releases/tags/v$nome").openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000; readTimeout = 5000
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            JSONObject(con.inputStream.bufferedReader().use { it.readText() }).optString("body").take(400)
        } finally {
            con.disconnect()
        }
    } catch (e: Exception) { "" }
}
