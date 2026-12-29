package br.com.unifique.checklists

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File

/**
 * Reduz os vídeos para 720p (~4 Mbps) antes de enviar: 1 minuto de câmera passa fácil de 100 MB e cai para uns 30 MB.
 * Um de cada vez, com o app em uso. Interrompido no meio, recomeça na próxima abertura. Chamar sempre pela thread da tela.
 */
@OptIn(UnstableApi::class)
object Preparador {
    private const val LADO_MENOR = 720
    private const val BITS_POR_SEGUNDO = 4_000_000
    private const val ORIGINAL_ACEITO = 250L * 1024 * 1024       // não deu para reduzir: até aqui, vai o original
    private var trabalhando = false

    /** Segundos do vídeo, ou 0 se o arquivo não abre. */
    fun segundos(arquivo: File): Int = lerDados(arquivo)?.first ?: 0

    /** (segundos, largura, altura) como aparece na tela, já contando a rotação. */
    private fun lerDados(arquivo: File): Triple<Int, Int, Int>? {
        val leitor = MediaMetadataRetriever()
        return try {
            leitor.setDataSource(arquivo.path)
            fun n(campo: Int) = leitor.extractMetadata(campo)?.toIntOrNull() ?: 0
            val l = n(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val a = n(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val deitado = n(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 == 0
            val s = (n(MediaMetadataRetriever.METADATA_KEY_DURATION) + 500) / 1000
            if (l == 0 || a == 0) null else if (deitado) Triple(s, l, a) else Triple(s, a, l)
        } catch (e: Exception) {
            null
        } finally {
            try { leitor.release() } catch (e: Exception) { }
        }
    }

    fun continuar(ctx: Context, videos: Videos, aoTerminar: () -> Unit) {
        if (trabalhando) return
        val id = videos.paraPreparar().firstOrNull() ?: return
        trabalhando = true
        val fim = { reduziu: Boolean ->
            trabalhando = false
            when {
                reduziu -> videos.preparado(id, true)
                videos.bruto(id).length() in 1..ORIGINAL_ACEITO -> videos.preparado(id, false)
                else -> videos.naoDeu(id, "não consegui preparar o vídeo; grave de novo")
            }
            aoTerminar()
            continuar(ctx, videos, aoTerminar)
        }
        try {
            if (videos.podeTentar(id)) reduzir(ctx, videos.bruto(id), videos.reduzido(id), fim) else fim(false)
        } catch (e: Exception) {
            fim(false)
        }
    }

    private fun reduzir(ctx: Context, de: File, para: File, fim: (Boolean) -> Unit) {
        val (segundos, largura, altura) = lerDados(de) ?: return fim(false)
        val midia = MediaItem.Builder().setUri(Uri.fromFile(de)).apply {
            if (segundos > Videos.MAXIMO_SEGUNDOS + 1) setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder().setEndPositionMs(Videos.MAXIMO_SEGUNDOS * 1000L).build())
        }.build()
        val menor = minOf(largura, altura)
        val efeitos = if (menor <= LADO_MENOR) Effects.EMPTY
            else Effects(emptyList(), listOf(Presentation.createForHeight(altura * LADO_MENOR / menor / 2 * 2)))
        para.delete()
        Transformer.Builder(ctx.applicationContext)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(DefaultEncoderFactory.Builder(ctx.applicationContext)
                .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(BITS_POR_SEGUNDO).build()).build())
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) = fim(para.length() > 0)
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) = fim(false)
            })
            .build()
            .start(EditedMediaItem.Builder(midia).setEffects(efeitos).build(), para.path)
    }
}
