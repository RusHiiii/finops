package com.finops.app.data.remote

import com.finops.app.domain.model.AssetType
import com.finops.app.domain.model.Symbol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Réponses réelles enregistrées le 18/12/2026 (src/test/resources/yahoo). */
class YahooFinanceParserTest {
    private fun fixture(name: String): JsonElement =
        Json.parseToJsonElement(javaClass.classLoader!!.getResource("yahoo/$name")!!.readText())

    @Test
    fun `cotation depuis le graphique`() {
        val q = YahooFinanceParser.chartQuote(fixture("chart_quote_aapl.json"))!!
        assertEquals("Apple Inc.", q.name)
        assertEquals(AssetType.STOCK, q.type)
        assertEquals("USD", q.currency)
        assertEquals(328.73, q.price, 1e-9)
        assertEquals(326.57, q.previousClose!!, 1e-9)
        assertEquals(2.16, q.change!!, 1e-6)
        assertEquals(0.6614, q.changePercent!!, 1e-3)
    }

    @Test
    fun `historique sans cloture nulle, en millisecondes`() {
        val points = YahooFinanceParser.chartPoints(fixture("chart_history_cw8.json"))
        assertEquals(16, points.size)
        assertEquals(1_797_580_800_000L, points.first().epochMillis)
        assertTrue(points.all { it.price > 600 })
    }

    @Test
    fun `fiche action - unites converties en pourcentage`() {
        val json = fixture("summary_mc.json")
        val q = YahooFinanceParser.summaryQuote(json)!!
        assertEquals(365.5, q.price, 1e-9)
        assertEquals("EUR", q.currency)
        assertEquals(AssetType.STOCK, q.type)
        assertEquals(0.7026, q.changePercent!!, 1e-3)
        assertEquals("FR", q.country)

        val s = YahooFinanceParser.summaryStats(json)!!
        assertEquals(3.58, s.dividendYieldPercent!!, 1e-9)
        assertEquals(16.659, s.peRatio!!, 1e-3)
        assertEquals(179_325_321_216.0, s.marketCap!!, 1.0)
        assertEquals("Consumer Cyclical", s.company?.sector)
        assertTrue(s.description!!.startsWith("LVMH"))
    }

    @Test
    fun `fiche ETF - pas de profil d'entreprise`() {
        val json = fixture("summary_cw8.json")
        val q = YahooFinanceParser.summaryQuote(json)!!
        assertEquals(AssetType.ETF, q.type)
        assertNull(q.country)
        assertNull(YahooFinanceParser.summaryStats(json)!!.company?.sector)
    }

    @Test
    fun `recherche - places gerees seulement, OTC ecarte`() {
        val hits = YahooFinanceParser.searchHits(fixture("search_lvmh.json"))
        assertEquals(
            listOf(Symbol("MC", "EPA"), Symbol("MOH", "FRA"), Symbol("MOH", "ETR"), Symbol("LVMH", "TSE"), Symbol("MC", "VIE")),
            hits.map { it.result.symbol },
        )
        assertEquals("MC.PA", hits.first().yahoo)
        assertEquals(AssetType.ETF, hits.first { it.yahoo == "LVMH.TO" }.result.type)
    }

    @Test
    fun `cotations groupees`() {
        val quotes = YahooFinanceParser.quotes(fixture("quotes_lvmh.json"))
        val mc = quotes["MC.PA"]!!
        assertEquals("EUR", mc.currency)
        assertEquals(365.5, mc.price, 1e-9)
        assertEquals(AssetType.STOCK, mc.type)
        assertEquals(362.95, mc.previousClose!!, 1e-9)
        assertEquals(setOf("MC.PA", "MOH.F"), quotes.keys)
    }

    @Test
    fun `noms de pays vers ISO`() {
        assertEquals("US", YahooFinanceParser.countryCode("United States"))
        assertEquals("FR", YahooFinanceParser.countryCode("France"))
        assertEquals("CH", YahooFinanceParser.countryCode("Switzerland"))
        assertEquals("HK", YahooFinanceParser.countryCode("Hong Kong"))
        assertNull(YahooFinanceParser.countryCode("Atlantis"))
        assertNull(YahooFinanceParser.countryCode(null))
    }
}
