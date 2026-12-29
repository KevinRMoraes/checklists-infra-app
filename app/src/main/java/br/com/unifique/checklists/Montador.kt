package br.com.unifique.checklists

import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Base64

/**
 * Monta o documento de checklists do técnico (fase 2, item 3): motor (igual para todos) + trocas (dele).
 * As marcas e toda a regra vêm do Gestão Infra (app_motor.py); aqui só se troca marca por texto.
 */
object Montador {
    private const val PONTE = "<script src=\"https://appassets.androidplatform.net/app/ponte.js\"></script>"
    private const val MENU = "<script src=\"https://appassets.androidplatform.net/app/menu.js\"></script>"

    fun montar(motor: JSONObject, dados: JSONObject, agora: LocalDateTime): String {
        val nome = html(dados.getString("nome"))
        val trocas = dados.getJSONObject("trocas")
        val publicado = dados.optString("publicado_em")
        val dia = Regex("^(\\d{4})-(\\d{2})-(\\d{2})").find(publicado)
            ?.destructured?.let { (a, m, d) -> "$d/$m/$a" } ?: "data desconhecida"
        val sexta = agora.with(TemporalAdjusters.nextOrSame(DayOfWeek.FRIDAY))     // mesma regra do Gestão Infra
        val comuns = mapOf(
            "@@APP_AVISO@@" to "Pré-preenchido com os dados cadastrados de $nome em $dia — confira e corrija o que precisar antes de enviar.",
            "@@APP_GERADO@@" to agora.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")),
            "@@APP_VALIDO@@" to sexta.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
        )

        val prontos = JSONObject()
        val subdocs = motor.getJSONObject("subdocs")
        for (doc in subdocs.keys()) {
            var pagina = subdocs.getString(doc)
            val dele = trocas.getJSONObject(doc)
            for (marca in dele.keys()) pagina = pagina.replace(marca, dele.getString(marca))
            for ((marca, texto) in comuns) pagina = pagina.replace(marca, texto)
            check(!pagina.contains("@@APP_")) { "faltou preencher $doc" }          // melhor avisar do que abrir pela metade
            prontos.put(doc, pagina.replaceFirst("<head>", "<head>$PONTE"))
        }
        val b64 = Base64.getEncoder().encodeToString(prontos.toString().toByteArray(Charsets.UTF_8))
        return comMenu(motor.getString("casca")).replace("@@APP_NOME@@", nome).replace("@@APP_SUBDOCS@@", b64)
    }

    /** Página publicada pelo Gestão Infra (o menu do técnico ou a tela do gestor) com a ponte do app e o botão "Conta". */
    fun comMenu(pagina: String): String {
        val fim = pagina.lastIndexOf("</body>")
        check(fim > 0) { "página sem </body>" }
        return (pagina.substring(0, fim) + MENU + pagina.substring(fim)).replaceFirst("<head>", "<head>$PONTE")
    }

    private fun html(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
}
