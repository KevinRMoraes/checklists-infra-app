package br.com.unifique.checklists

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Leitura do repositório público checklists-infra-dados (tudo lá é criptografado; não precisa de token). */
object Nuvem {
    private const val BASE = "https://raw.githubusercontent.com/KevinRMoraes/checklists-infra-dados/main/"
    private const val TAMANHO_MAXIMO = 10 * 1024 * 1024

    /** Texto do arquivo, ou null se ele não existe. Sem internet ou resposta estranha: IOException. */
    fun baixar(caminho: String): String? {
        val con = (URL(BASE + caminho).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000; readTimeout = 15000
        }
        try {
            if (con.responseCode == 404) return null
            if (con.responseCode != 200) throw IOException("HTTP ${con.responseCode}")
            val saida = ByteArrayOutputStream()
            con.inputStream.use { entrada ->
                val bloco = ByteArray(16 * 1024)
                while (true) {
                    val n = entrada.read(bloco)
                    if (n < 0) break
                    saida.write(bloco, 0, n)
                    if (saida.size() > TAMANHO_MAXIMO) throw IOException("arquivo grande demais")
                }
            }
            return String(saida.toByteArray(), Charsets.UTF_8)
        } finally {
            con.disconnect()
        }
    }
}
