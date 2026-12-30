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
 * Avisos no celular do técnico (30/12/2026, pedido do Kevin): atividade nova ou que mudou de data, plantão, relatório aprovado ou recusado.
 *
 * A agenda vem do Integra pelo Gestão Infra, junto com os dados do técnico (trocas.agenda). Toda vez que os dados são baixados (ao abrir
 * o app, a cada 10 minutos com ele aberto e, com ele fechado, a cada 15 minutos pelo Android), compara as atividades com as que ele já
 * viu e mostra uma notificação para cada nova: o local, o dia e a hora e o serviço. Na primeira vez só guarda, sem avisar.
 */
object Avisos {
    private const val CANAL = "atividades"
    private const val MARCA = "@@APP_AGENDA@@"

    private data class Atividade(val id: String, val dia: String, val hora: String, val local: String, val servico: String)
    private data class Aviso(val chave: Int, val titulo: String, val texto: String, val detalhe: String = texto)

    private fun agenda(dados: JSONObject): JSONObject? {
        val texto = dados.optJSONObject("trocas")?.optJSONObject("agenda")?.optString(MARCA).orEmpty()
        return if (texto.isBlank()) null else try { JSONObject(texto) } catch (e: Exception) { null }
    }

    private fun atividades(agenda: JSONObject): List<Atividade> {
        val itens = agenda.optJSONArray("itens") ?: return emptyList()
        return (0 until itens.length()).map { itens.getJSONObject(it) }
            .filter { it.optString("situacao") != "concluida" }
            .map { Atividade(it.getString("id"), it.optString("dia"), it.optString("hora"), it.optString("local"), it.optString("servico")) }
    }

    private fun dm(iso: String) = iso.split("-").let { if (it.size == 3) "${it[2]}/${it[1]}" else iso }

    /**
     * Compara com o que ele já viu e avisa (30/12/2026, pedido do Kevin: toda mudança que o técnico precisa saber):
     *   atividade nova na agenda dele, atividade que mudou de dia ou de hora, dias de plantão novos ou tirados,
     *   relatório aprovado, recusado (com o motivo) ou que chegou com defeito.
     * Na primeira vez (ou outro técnico no mesmo celular) só guarda, sem avisar.
     */
    @Synchronized
    fun conferir(ctx: Context) {
        val dados = try { JSONObject(Acesso(ctx).dados() ?: return) } catch (e: Exception) { return }
        if (dados.has("pagina")) return                                    // login do gestor: sem agenda própria
        val ag = agenda(dados)
        val hoje = LocalDate.now().toString()
        val atv = ag?.let { atividades(it) } ?: emptyList()
        val plantao = ag?.optJSONObject("plantao")?.keys()?.asSequence()?.filter { it >= hoje }?.toSortedSet() ?: sortedSetOf()
        val retornos = dados.optJSONObject("retornos") ?: JSONObject()

        val arquivo = File(ctx.filesDir, "avisos_vistos.json")
        val dono = dados.optString("nome")
        val antes = try { JSONObject(arquivo.readText()) } catch (e: Exception) { null }?.takeIf { it.optString("dono") == dono && it.has("atv") }

        val agora = JSONObject().put("dono", dono)
            .put("atv", JSONObject().also { j -> atv.forEach { j.put(it.id, "${it.dia} ${it.hora}") } })
            .put("plantao", JSONArray(plantao.toList()))
            .put("ret", JSONObject().also { j -> retornos.keys().forEach { j.put(it, retornos.getJSONObject(it).optString("situacao")) } })
        if (antes != null) {
            val avisos = mutableListOf<Aviso>()
            val atvAntes = antes.getJSONObject("atv")
            for (a in atv.filter { it.dia >= hoje }) {
                val quando = dm(a.dia) + (if (a.hora.isNotBlank()) " às ${a.hora}" else "")
                val onde = a.local.ifBlank { a.servico }
                if (!atvAntes.has(a.id)) avisos += Aviso(a.id.hashCode(), "Nova atividade: $onde", "$quando · ${a.servico}", "$quando\n${a.servico}\n#${a.id}")
                else if (atvAntes.getString(a.id) != "${a.dia} ${a.hora}") avisos += Aviso(a.id.hashCode(), "Atividade mudou de data: $onde", "Agora: $quando · ${a.servico}", "Agora: $quando\n${a.servico}\n#${a.id}")
            }
            val pAntes = antes.optJSONArray("plantao")?.let { x -> (0 until x.length()).map { x.getString(it) }.filter { it >= hoje }.toSet() } ?: emptySet()
            val entrou = plantao.filter { it !in pAntes }
            val saiu = pAntes.filter { it !in plantao }.sorted()
            if (entrou.isNotEmpty()) avisos += Aviso(2, "Plantão: você foi escalado", entrou.joinToString(", ") { dm(it) })
            if (saiu.isNotEmpty()) avisos += Aviso(3, "Plantão: você saiu da escala", saiu.joinToString(", ") { dm(it) })
            val rAntes = antes.optJSONObject("ret") ?: JSONObject()
            for (id in retornos.keys()) {
                val r = retornos.getJSONObject(id)
                val sit = r.optString("situacao")
                if (rAntes.optString(id) == sit) continue
                when (sit) {
                    "aprovado" -> avisos += Aviso(id.hashCode(), "Relatório aprovado ✔", "O Kevin aprovou o seu relatório.")
                    "recusado" -> avisos += Aviso(id.hashCode(), "Relatório recusado", r.optString("motivo").ifBlank { "Abra o app para ver o motivo." })
                    "corrompido" -> avisos += Aviso(id.hashCode(), "Relatório chegou com defeito", "Gere o relatório de novo no app.")
                }
            }
            if (avisos.isNotEmpty()) mostrar(ctx, avisos)
        }
        arquivo.writeText(agora.toString())
    }

    private fun mostrar(ctx: Context, avisos: List<Aviso>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        criarCanal(ctx)
        val abrir = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val gerente = NotificationManagerCompat.from(ctx)
        for (a in avisos.take(6)) {
            val n = NotificationCompat.Builder(ctx, CANAL)
                .setSmallIcon(android.R.drawable.ic_menu_agenda)
                .setContentTitle(a.titulo)
                .setContentText(a.texto)
                .setStyle(NotificationCompat.BigTextStyle().bigText(a.detalhe))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(abrir)
                .setAutoCancel(true)
                .build()
            try { gerente.notify(a.chave, n) } catch (e: SecurityException) { return }
        }
        if (avisos.size > 6) {
            val resumo = NotificationCompat.Builder(ctx, CANAL).setSmallIcon(android.R.drawable.ic_menu_agenda)
                .setContentTitle("${avisos.size} novidades na sua agenda").setContentText("Abra o app para ver.")
                .setContentIntent(abrir).setAutoCancel(true).build()
            try { gerente.notify(1, resumo) } catch (e: SecurityException) { /* sem permissão */ }
        }
    }

    private fun criarCanal(ctx: Context) {
        val m = ctx.getSystemService(NotificationManager::class.java)
        if (m.getNotificationChannel(CANAL) == null)
            m.createNotificationChannel(NotificationChannel(CANAL, "Agenda, plantão e relatórios", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Atividade nova ou que mudou de data, plantão e resposta dos relatórios"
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
