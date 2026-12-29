package br.com.unifique.checklists

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Esvazia a fila de relatórios (e as decisões do gestor) em segundo plano, mesmo com o app fechado. O Android liga quando a rede servir. */
class EnvioWorker(ctx: Context, parametros: WorkerParameters) : Worker(ctx, parametros) {

    override fun doWork(): Result = try {
        Acesso(applicationContext).run { enviarDecisoes(); enviarFila() }
        Limpeza.passagem(applicationContext)
        Result.success()
    } catch (e: IOException) {
        Result.retry()
    } catch (e: Exception) {
        Result.failure()            // fica na fila com o motivo; tenta de novo quando o app abrir ou em "Enviar agora"
    }

    companion object {
        /** agora = false: espera o Wi-Fi. agora = true: usa também os dados móveis. */
        fun agendar(ctx: Context, agora: Boolean) {
            val rede = if (agora) NetworkType.CONNECTED else NetworkType.UNMETERED
            val pedido = OneTimeWorkRequestBuilder<EnvioWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(rede).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                if (agora) "enviar_agora" else "enviar_wifi", ExistingWorkPolicy.REPLACE, pedido)
        }
    }
}

/** Vídeos: só no Wi-Fi, sempre. O Android interrompe trabalhos longos; continua da parte em que estava. */
class VideoWorker(ctx: Context, parametros: WorkerParameters) : Worker(ctx, parametros) {

    override fun doWork(): Result = try {
        Acesso(applicationContext).enviarVideos(parar = { isStopped })
        Result.success()
    } catch (e: IOException) {
        Result.retry()
    } catch (e: Exception) {
        Result.failure()
    }

    companion object {
        fun agendar(ctx: Context) {
            val pedido = OneTimeWorkRequestBuilder<VideoWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("enviar_videos", ExistingWorkPolicy.REPLACE, pedido)
        }
    }
}
