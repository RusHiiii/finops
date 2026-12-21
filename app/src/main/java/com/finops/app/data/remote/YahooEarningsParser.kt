package com.finops.app.data.remote

import com.finops.app.domain.model.EarningsTiming
import com.finops.app.domain.model.MarketDataException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Publication de résultats telle que renvoyée par Yahoo, rattachée au symbole Yahoo [ticker]. */
data class YahooEarningsRow(
    val ticker: String,
    val date: LocalDate,
    val timing: EarningsTiming,
    val epsEstimate: Double?,
    val eps: Double?,
    val surprisePercent: Double?,
)

/**
 * Calendrier des résultats de Yahoo (`v1/finance/visualization`, entité `earnings`) :
 * réponse en colonnes (`documents[0].columns`) et lignes (`documents[0].rows`, tableaux alignés sur les colonnes).
 * API non documentée : le décodage est tolérant (colonnes repérées par leur id, lignes objets acceptées).
 */
object YahooEarningsParser {
    /** Lignes au plus par requête. */
    const val PAGE_SIZE = 250

    private val FIELDS = listOf(
        "ticker", "eventtype", "startdatetime", "startdatetimetype",
        "epsestimate", "epsactual", "epssurprisepct", "gmtOffsetMilliSeconds",
    )

    /** Type d'événement « assemblée générale » (1 = conférence, 2 = résultats). */
    private const val EVENT_MEETING = "11"

    /** Corps de la requête : publications de [tickers] (symboles Yahoo) entre [from] et [to] inclus. */
    fun request(tickers: List<String>, from: LocalDate, to: LocalDate): String = buildJsonObject {
        put("offset", 0)
        put("size", PAGE_SIZE)
        put("sortField", "startdatetime")
        put("sortType", "ASC")
        put("entityIdType", "earnings")
        putJsonArray("includeFields") { FIELDS.forEach { add(it) } }
        putJsonObject("query") {
            put("operator", "and")
            putJsonArray("operands") {
                addJsonObject { op("gte", "startdatetime", from.toString()) }
                addJsonObject { op("lt", "startdatetime", to.plusDays(1).toString()) }
                addJsonObject {
                    put("operator", "or")
                    putJsonArray("operands") { tickers.forEach { t -> addJsonObject { op("eq", "ticker", t) } } }
                }
            }
        }
    }.toString()

    private fun kotlinx.serialization.json.JsonObjectBuilder.op(operator: String, field: String, value: String) {
        put("operator", operator)
        putJsonArray("operands") { add(field); add(value) }
    }

    fun parse(json: JsonElement?): List<YahooEarningsRow> {
        val finance = (json as? JsonObject)?.get("finance") as? JsonObject
            ?: throw MarketDataException("Format du calendrier des résultats inattendu")
        (finance["error"] as? JsonObject)?.let { err ->
            throw MarketDataException("Calendrier des résultats : ${(err["description"] as? JsonPrimitive)?.contentOrNull ?: "erreur Yahoo"}")
        }
        val document = ((finance["result"] as? JsonArray)?.firstOrNull() as? JsonObject)
            ?.let { (it["documents"] as? JsonArray)?.firstOrNull() as? JsonObject }
            ?: return emptyList()
        val columns = (document["columns"] as? JsonArray).orEmpty().map { c ->
            ((c as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.lowercase()
        }
        val rows = (document["rows"] as? JsonArray).orEmpty().mapNotNull { row ->
            val values: Map<String, JsonElement> = when (row) {
                is JsonArray -> columns.zip(row).mapNotNull { (k, v) -> k?.let { it to v } }.toMap()
                is JsonObject -> row.mapKeys { it.key.lowercase() }
                else -> return@mapNotNull null
            }
            row(values)
        }
        // Une ligne par société et par jour ; la plus complète (BPA publié) l'emporte.
        return rows.groupBy { it.ticker to it.date }.values.map { same -> same.maxBy { (if (it.eps != null) 2 else 0) + (if (it.epsEstimate != null) 1 else 0) } }
    }

    private fun row(v: Map<String, JsonElement>): YahooEarningsRow? {
        val ticker = v.text("ticker") ?: return null
        if (v.text("eventtype") == EVENT_MEETING) return null
        val instant = instant(v["startdatetime"]) ?: return null
        val offset = v.number("gmtoffsetmilliseconds")?.toLong() ?: 0L
        val eps = v.number("epsactual")
        val estimate = v.number("epsestimate")
        return YahooEarningsRow(
            ticker = ticker.uppercase(),
            // Jour local de la place (décalage fourni par Yahoo), à défaut jour UTC.
            date = instant.plusMillis(offset).atOffset(ZoneOffset.UTC).toLocalDate(),
            timing = when (v.text("startdatetimetype")?.uppercase()) {
                "BMO" -> EarningsTiming.BEFORE_OPEN
                "AMC" -> EarningsTiming.AFTER_CLOSE
                else -> EarningsTiming.UNKNOWN
            },
            epsEstimate = estimate,
            eps = eps,
            surprisePercent = v.number("epssurprisepct")
                ?: if (eps != null && estimate != null && estimate != 0.0) (eps - estimate) / kotlin.math.abs(estimate) * 100 else null,
        )
    }

    /** Date ISO (« 2026-10-30T20:00:00.000Z ») ou horodatage (s ou ms). */
    private fun instant(e: JsonElement?): Instant? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        if (!p.isString) return p.longOrNull?.let { if (it > 100_000_000_000L) Instant.ofEpochMilli(it) else Instant.ofEpochSecond(it) }
        val s = p.content.trim()
        return runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(s) }.getOrNull()
            ?: runCatching { LocalDate.parse(s.take(10)).atStartOfDay().toInstant(ZoneOffset.UTC) }.getOrNull()
    }

    private fun Map<String, JsonElement>.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.trim()?.takeIf { it.isNotEmpty() }

    /** Nombre, éventuellement transmis comme texte. */
    private fun Map<String, JsonElement>.number(key: String): Double? {
        val p = get(key) as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.doubleOrNull ?: p.content.toDoubleOrNull()
    }
}
