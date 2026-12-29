package br.com.unifique.checklists

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * PDF aberto na tela do gestor, página por página como imagem. O arquivo é apagado assim que abre: o Android segue lendo pelo
 * descritor, e o conteúdo some de vez no close().
 */
class Paginas private constructor(private val pdf: PdfRenderer) : Closeable {

    val total: Int = pdf.pageCount

    companion object {
        private const val LARGURA = 1240             // A4 a 150 pontos por polegada: dá para ler ampliado

        fun abrir(ctx: Context, dados: ByteArray): Paginas {
            val pasta = File(ctx.cacheDir, "gestor").apply { mkdirs() }
            val arquivo = File.createTempFile("relatorio", ".pdf", pasta)
            try {
                arquivo.writeBytes(dados)
                val descritor = ParcelFileDescriptor.open(arquivo, ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    return Paginas(PdfRenderer(descritor))              // a partir daqui, quem fecha o descritor é o PdfRenderer
                } catch (e: Throwable) {
                    descritor.close()
                    throw IllegalStateException("PDF ilegível", e)
                }
            } finally {
                arquivo.delete()
            }
        }
    }

    /** Página n (a partir de 0) em JPEG. O PdfRenderer só trabalha com uma página por vez. */
    @Synchronized
    fun imagem(n: Int): ByteArray {
        if (n !in 0 until total) throw IOException("página não existe")
        pdf.openPage(n).use { pagina ->
            val bmp = Bitmap.createBitmap(LARGURA, LARGURA * pagina.height / pagina.width, Bitmap.Config.ARGB_8888)
            try {
                bmp.eraseColor(Color.WHITE)          // o PDF não pinta o fundo
                pagina.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
            } finally {
                bmp.recycle()
            }
        }
    }

    @Synchronized
    override fun close() = pdf.close()
}
