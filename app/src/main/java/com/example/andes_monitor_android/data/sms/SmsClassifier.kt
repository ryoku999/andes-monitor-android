package com.example.andes_monitor_android.data.sms

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale

internal fun readSmsCatalog(key: String, config: JSONObject): SmsCatalog? = runCatching {
    val version = config.getInt("version")
    val payload = config.getJSONObject("payload")
    check(version > 0 && config.getInt("schemaVersion") == 1 && payload.getInt("parserVersion") == 1 &&
        payload.getString("zone") == "America/Lima")
    val rules = payload.getJSONArray("rules")
    val prefixes = setOf("security system", "sistema de seguridad")
    val code = Regex("[A-Z][A-Z0-9_]{0,47}")
    rules.objects().forEach { rule ->
        val expression = rule.getString("expression")
        check(rule.getString("prefix") in prefixes && expression.startsWith("^") && code.matches(rule.getString("code")))
        Regex(expression)
    }
    payload.getJSONArray("senders").objects().forEach { sender ->
        sender.getString("e164")
        Instant.parse(sender.getString("validFrom"))
        if (!sender.isNull("validUntil")) Instant.parse(sender.getString("validUntil"))
        sender.getJSONArray("areas").objects().forEach { area ->
            for (field in listOf("id", "name", "code", "kind")) area.getString(field)
            val aliases = area.getJSONArray("aliases")
            repeat(aliases.length()) { aliases.getString(it) }
        }
    }
    SmsCatalog(key, version, payload.toString(), Instant.parse(config.getString("publishedAt")).toEpochMilli())
}.getOrNull()

private fun JSONArray.objects() = (0 until length()).asSequence().map { getJSONObject(it) }

internal data class SmsClassification(val eventType: String, val areaKind: String, val status: String)

internal object SmsClassifier {
    private val spaces = Regex("[\\s\\p{Z}]+")
    private val marks = Regex("\\p{M}+")
    private val dateStart = Regex("^(\\d{1,4}/\\d{1,2}/\\d{1,4})(?: (\\d{1,2}:\\d{1,2}))?(?: |$)")
    private val dateFormat: DateTimeFormatter = DateTimeFormatterBuilder()
        .appendPattern("MM/dd/").appendValueReduced(ChronoField.YEAR, 2, 2, 2000)
        .appendPattern(" HH:mm").toFormatter(Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    private val lima = ZoneId.of("America/Lima")

    fun classify(raw: String, sender: String, capturedAt: Instant, payload: JSONObject): SmsClassification? {
        val senders = payload.getJSONArray("senders").objects().filter {
            it.getString("e164") == sender && Instant.parse(it.getString("validFrom")) <= capturedAt &&
                (it.isNull("validUntil") || Instant.parse(it.getString("validUntil")) > capturedAt)
        }
        val allowed = senders.singleOrNull() ?: return null
        val text = fold(raw)
        val prefix = listOf("sistema de seguridad", "security system")
            .find { text == it || text.startsWith("$it ") } ?: return null
        var body = text.removePrefix(prefix).trim()
        var validTime = false
        dateStart.find(body)?.let { match ->
            body = body.substring(match.range.last + 1).trim()
            val date = match.groupValues[1] + " " + match.groupValues[2]
            val recorded = runCatching { LocalDateTime.parse(date, dateFormat).atZone(lima).toInstant() }.getOrNull()
            validTime = recorded != null && recorded <= capturedAt.plus(Duration.ofMinutes(5))
        }

        val matches = allowed.getJSONArray("areas").objects().flatMap { area ->
            val aliases = area.getJSONArray("aliases")
            val names = listOf(area.getString("name"), area.getString("code")) +
                List(aliases.length()) { aliases.getString(it) }
            names.map { fold(it) }.filter { it.isNotEmpty() && (body == it || body.startsWith("$it ")) }
                .map { it to area }
        }.sortedByDescending { it.first.length }
        val best = matches.firstOrNull()
        val area = best?.takeUnless { (alias, item) ->
            matches.any { (other, candidate) -> other.length == alias.length && candidate.getString("id") != item.getString("id") }
        }
        val search = if (area == null) body else body.removePrefix(area.first).trimStart(' ', ':', ';', ',', '–', '—', '-')
        val type = payload.getJSONArray("rules").objects().filter { it.getString("prefix") == prefix }.mapNotNull {
            val expression = it.getString("expression")
            val pattern = if (area == null) "(?<!\\S)" + expression.removePrefix("^") else expression
            Regex(pattern).find(search)?.let { match -> match.range.first to it.getString("code") }
        }.minByOrNull { it.first }?.second ?: "UNKNOWN"
        val status = when {
            type == "UNKNOWN" -> "UNRECOGNIZED"
            area == null || !validTime -> "PARTIAL"
            else -> "PARSED"
        }
        return SmsClassification(type, area?.second?.getString("kind") ?: "UNKNOWN", status)
    }

    private fun fold(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(marks, "").replace(spaces, " ").trim().lowercase(Locale.ROOT)

}
