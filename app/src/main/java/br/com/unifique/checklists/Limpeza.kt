package br.com.unifique.checklists

import android.content.Context
import android.net.Uri
import java.io.File

/** Nada do relatório fica no celular do técnico depois do envio (29/12/2026). O rascunho, com as fotos, quem apaga é o menu.js. */
object Limpeza {
    /** Apaga o PDF que o app pôs em Downloads. false = não deu agora; tenta na próxima abertura. */
    fun apagarCopia(ctx: Context, copia: String): Boolean = try {
        ctx.contentResolver.delete(Uri.parse(copia), null, null)        // 0 = o técnico já tinha apagado
        true
    } catch (e: Exception) {
        false
    }

    /** Arquivos de passagem: a foto original da câmera (o checklist já guardou a versão dele), PDF compartilhado e APK baixado. */
    fun passagem(ctx: Context) {
        velhos(File(ctx.cacheDir, "fotos"), 3)
        velhos(File(ctx.cacheDir, "compartilhar"), 60)
        velhos(File(ctx.cacheDir, "gestor"), 1)              // já é apagado ao abrir; isto cobre o app morto bem no meio
        velhos(File(ctx.cacheDir, "atualizacao"), 24 * 60)
    }

    private fun velhos(pasta: File, minutos: Long) {
        val limite = System.currentTimeMillis() - minutos * 60_000
        pasta.listFiles()?.filter { it.lastModified() < limite }?.forEach { it.delete() }
    }
}
