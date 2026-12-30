package br.com.unifique.checklists

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Aviso de atividade nova na agenda do técnico (30/12/2026, pedido do Kevin).
 *
 * A agenda vem do Integra pelo Gestão Infra, junto com os dados do técnico (trocas.agenda). Toda vez que os dados são baixados (ao abrir
 * o app, a cada 10 minutos com ele aberto e, com ele fechado, a cada 15 minutos pelo Android), compara as atividades com as que ele já
 * viu e mostra uma notificação para cada nova: o local, o dia e a hora e o serviço. Na primeira vez só guarda, sem avisar.
 */
object Avisos {
    private const val CANAL = "atividades"
    private const val MARCA = "@@APP_AGENDA@@"

    private data class Atividade(val id: String, val dia: String, val hora: String, val local: String, val servico: String)

    private fun atividades(dados: JSONObject): List<Atividade>? {
        val texto = dados.optJSONObject("trocas")?.optJSONObject("agenda")?.optString(MARCA).orEmpty()
        if (texto.isBlank()) return null
        val itens = JSONObject(texto).optJSONArray("itens") ?: return null
        return (0 until itens.length()).map { itens.getJSONObject(it) }
            .filter { it.optString("situacao") != "concluida" }
            .map { Atividade(it.getString("id"), it.optString("dia"), it.optString("hora"), it.optString("local"), it.optString("servico")) }
    }

    /** Compara com o que ele já viu e avisa o que é novo. Chamado depois de cada sincronização. */
    @Synchronized
    fun conferir(ctx: Context) {
        val dados = try { JSONObject(Acesso(ctx).dados() ?: return) } catch (e: Exception) { return }
        if (dados.has("pagina")) return                                    // login do gestor: sem agenda própria
        val lista = atividades(dados) ?: return
        val arquivo = File(ctx.filesDir, "avisos_vistos.json")
        val dono = dados.optString("nome")
        val antes = try { JSONObject(arquivo.readText()) } catch (e: Exception) { null }
        val vistos = if (antes != null && antes.optString("dono") == dono) antes.getJSONArray("ids").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } else null
        val hoje = LocalDate.now().toString()
        if (vistos != null) {
            val novas = lista.filter { it.id !in vistos && it.dia >= hoje }
            if (novas.isNotEmpty()) mostrar(ctx, novas)
        }
        val guardar = (lista.map { it.id } + (vistos ?: emptySet())).distinct().takeLast(500)
        arquivo.writeText(JSONObject().put("dono", dono).put("ids", JSONArray(guardar)).toString())
    }

    private fun mostrar(ctx: Context, novas: List<Atividade>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        criarCanal(ctx)
        val abrir = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val gerente = NotificationManagerCompat.from(ctx)
        for (a in novas.take(5)) {
            val quando = a.dia.split("-").let { if (it.size == 3) "${it[2]}/${it[1]}" else a.dia } + (if (a.hora.isNotBlank()) " às ${a.hora}" else "")
            val aviso = NotificationCompat.Builder(ctx, CANAL)
                .setSmallIcon(android.R.drawable.ic_menu_agenda)
                .setContentTitle("Nova atividade: ${a.local.ifBlank { a.servico }}")
                .setContentText("$quando · ${a.servico}")
                .setStyle(NotificationCompat.BigTextStyle().bigText("$quando\n${a.servico}\n#${a.id}"))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(abrir)
                .setAutoCancel(true)
                .build()
            try { gerente.notify(a.id.hashCode(), aviso) } catch (e: SecurityException) { return }
        }
        if (novas.size > 5) {
            val resumo = NotificationCompat.Builder(ctx, CANAL).setSmallIcon(android.R.drawable.ic_menu_agenda)
                .setContentTitle("${novas.size} atividades novas na sua agenda").setContentText("Abra o app para ver.")
                .setContentIntent(abrir).setAutoCancel(true).build()
            try { gerente.notify(1, resumo) } catch (e: SecurityException) { /* sem permissão */ }
        }
    }

    private fun criarCanal(ctx: Context) {
        val m = ctx.getSystemService(NotificationManager::class.java)
        if (m.getNotificationChannel(CANAL) == null)
            m.createNotificationChannel(NotificationChannel(CANAL, "Atividades novas", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Quando entra uma atividade nova na sua agenda do Integra"
            })
    }

    /** Liga a conferência com o app fechado (o Android não deixa menos de 15 minutos). */
    fun agendar(ctx: Context) {
        val pedido = PeriodicWorkRequestBuilder<AvisoWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("avisos_agenda", ExistingPeriodicWorkPolicy.KEEP, pedido)
    }
}

class AvisoWorker(ctx: Context, parametros: WorkerParameters) : Worker(ctx, parametros) {
    override fun doWork(): Result = try {
        Acesso(applicationContext).sincronizar()
        Avisos.conferir(applicationContext)
        Result.success()
    } catch (e: Exception) {
        Result.success()                                                   // tenta de novo daqui a 15 minutos
    }
}
