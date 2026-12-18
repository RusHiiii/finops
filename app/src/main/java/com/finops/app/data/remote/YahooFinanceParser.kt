package com.finops.app.data.remote

import com.finops.app.domain.model.AssetType
import com.finops.app.domain.model.CompanyInfo
import com.finops.app.domain.model.InstrumentQuote
import com.finops.app.domain.model.InstrumentStats
import com.finops.app.domain.model.PricePoint
import com.finops.app.domain.model.SearchResult
import com.finops.app.domain.model.YahooSymbols
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

/**
 * Décodage des réponses JSON de Yahoo Finance.
 * Attention aux unités : variations et rendement sont des fractions dans `quoteSummary`
 * (0.0358 = 3,58 %) mais des pourcentages dans `v7/quote` et `v8/chart`.
 */
internal object YahooFinanceParser {
    val SUMMARY_MODULES = listOf("price", "summaryDetail", "assetProfile")

    // --- v8/chart -----------------------------------------------------------------------------

    private fun chartResult(json: JsonElement?) = json.obj("chart").arr("result")?.firstOrNull()

    /** Cotation tirée du bloc `meta` d'un graphique (à demander avec `range=1d`). */
    fun chartQuote(json: JsonElement?): InstrumentQuote? {
        val meta = chartResult(json).obj("meta") ?: return null
        val price = meta.dbl("regularMarketPrice") ?: return null
        val previous = meta.dbl("previousClose") ?: meta.dbl("chartPreviousClose")
        val change = previous?.let { price - it }
        return InstrumentQuote(
            name = meta.str("longName") ?: meta.str("shortName") ?: meta.str("symbol").orEmpty(),
            type = typeOf(meta.str("instrumentType")),
            currency = meta.str("currency"),
            price = price,
            change = change,
            changePercent = change?.let { c -> previous.takeIf { it != 0.0 }?.let { c / it * 100 } },
            previousClose = previous,
        )
    }

    /** Points d'un graphique (clôtures nulles ignorées). */
    fun chartPoints(json: JsonElement?): List<PricePoint> {
        val result = chartResult(json) ?: return emptyList()
        val timestamps = result.arr("timestamp") ?: return emptyList()
        val closes = result.obj("indicators").arr("quote")?.firstOrNull().arr("close") ?: return emptyList()
        return timestamps.indices.mapNotNull { i ->
            val t = (timestamps[i] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val close = closes.getOrNull(i).num ?: return@mapNotNull null
            PricePoint(t * 1000, close)
        }
    }

    // --- v10/quoteSummary ---------------------------------------------------------------------

    private fun summary(json: JsonElement?) = json.obj("quoteSummary").arr("result")?.firstOrNull()

    /** Cotation (module `price`). */
    fun summaryQuote(json: JsonElement?): InstrumentQuote? {
        val p = summary(json).obj("price") ?: return null
        val price = p.raw("regularMarketPrice") ?: return null
        return InstrumentQuote(
            name = p.str("longName") ?: p.str("shortName") ?: p.str("symbol").orEmpty(),
            type = typeOf(p.str("quoteType")),
            currency = p.str("currency"),
            price = price,
            change = p.raw("regularMarketChange"),
            changePercent = p.raw("regularMarketChangePercent")?.times(100),
            previousClose = p.raw("regularMarketPreviousClose"),
            country = countryCode(summary(json).obj("assetProfile").str("country")),
        )
    }

    /** Caractéristiques (modules `summaryDetail` et `assetProfile`). */
    fun summaryStats(json: JsonElement?): InstrumentStats? {
        val result = summary(json) ?: return null
        val d = result.obj("summaryDetail")
        val profile = result.obj("assetProfile")
        val p = result.obj("price")
        return InstrumentStats(
            open = d.raw("open") ?: p.raw("regularMarketOpen"),
            dayHigh = d.raw("dayHigh") ?: p.raw("regularMarketDayHigh"),
            dayLow = d.raw("dayLow") ?: p.raw("regularMarketDayLow"),
            yearHigh = d.raw("fiftyTwoWeekHigh"),
            yearLow = d.raw("fiftyTwoWeekLow"),
            volume = d.raw("volume") ?: p.raw("regularMarketVolume"),
            marketCap = d.raw("marketCap") ?: p.raw("marketCap"),
            peRatio = d.raw("trailingPE"),
            dividendYieldPercent = d.raw("dividendYield")?.times(100),
            description = profile.str("longBusinessSummary")?.takeIf { it.isNotBlank() },
            displayName = p.str("longName")?.takeIf { it.isNotBlank() },
            company = profile?.let {
                CompanyInfo(
                    sector = it.str("sector"),
                    industry = it.str("industry"),
                    country = it.str("country"),
                    founded = null,
                    website = it.str("website"),
                )
            },
        )
    }

    // --- v1/search et v7/quote ----------------------------------------------------------------

    /** Résultat de recherche brut : symbole Yahoo, place convertie et nom ; cours et devise à compléter. */
    class Hit(val yahoo: String, val result: SearchResult)

    /** Actions et ETF des places gérées, dans l'ordre de pertinence Yahoo. */
    fun searchHits(json: JsonElement?): List<Hit> =
        json.arr("quotes").orEmpty().mapNotNull { q ->
            val type = typeOf(q.str("quoteType")) ?: return@mapNotNull null
            val yahoo = q.str("symbol") ?: return@mapNotNull null
            val symbol = YahooSymbols.fromYahoo(yahoo, q.str("exchange")) ?: return@mapNotNull null
            val name = q.str("longname") ?: q.str("shortname") ?: return@mapNotNull null
            Hit(yahoo, SearchResult(symbol, name, type, currency = null, price = null, changePercent = null))
        }.distinctBy { it.result.symbol }

    /** Cotations groupées (`v7/quote`) par symbole Yahoo ; variation en %. Pays non renseigné. */
    fun quotes(json: JsonElement?): Map<String, InstrumentQuote> =
        json.obj("quoteResponse").arr("result").orEmpty().mapNotNull { q ->
            val symbol = q.str("symbol") ?: return@mapNotNull null
            val price = q.dbl("regularMarketPrice") ?: return@mapNotNull null
            symbol to InstrumentQuote(
                name = q.str("longName") ?: q.str("shortName") ?: symbol,
                type = typeOf(q.str("quoteType")),
                currency = q.str("currency"),
                price = price,
                change = q.dbl("regularMarketChange"),
                changePercent = q.dbl("regularMarketChangePercent"),
                previousClose = q.dbl("regularMarketPreviousClose"),
            )
        }.toMap()

    // --- Conversions --------------------------------------------------------------------------

    private fun typeOf(type: String?): AssetType? = when (type) {
        "EQUITY" -> AssetType.STOCK
        "ETF" -> AssetType.ETF
        else -> null
    }

    /** Noms anglais de Yahoo absents (ou libellés autrement) des noms de pays Java / ICU. */
    private val COUNTRY_ALIASES = mapOf(
        "Hong Kong" to "HK", "Macau" to "MO", "Czech Republic" to "CZ", "Czechia" to "CZ",
        "South Korea" to "KR", "Korea" to "KR", "Taiwan" to "TW", "Russia" to "RU",
        "United States" to "US", "United Kingdom" to "GB", "Netherlands" to "NL",
    )

    private val COUNTRIES: Map<String, String> by lazy {
        Locale.getISOCountries().associateBy { Locale("", it).getDisplayCountry(Locale.ENGLISH).lowercase() }
    }

    /** Nom de pays anglais (« United States ») → code ISO (« US ») ; null si inconnu. */
    fun countryCode(name: String?): String? {
        val n = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return COUNTRY_ALIASES[n] ?: COUNTRIES[n.lowercase()]
    }

    // --- JSON ---------------------------------------------------------------------------------

    private fun JsonElement?.obj(key: String): JsonObject? = ((this as? JsonObject)?.get(key)) as? JsonObject
    private fun JsonElement?.arr(key: String): JsonArray? = ((this as? JsonObject)?.get(key)) as? JsonArray
    private fun JsonElement?.str(key: String): String? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonElement?.dbl(key: String): Double? = (this as? JsonObject)?.get(key).num

    /** Valeur `{"raw": x, "fmt": "…"}` de quoteSummary (un objet vide = absente). */
    private fun JsonElement?.raw(key: String): Double? = obj(key)?.get("raw").num

    private val JsonElement?.num: Double? get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
}
