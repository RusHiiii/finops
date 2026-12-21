package com.finops.app.data.remote

import com.finops.app.domain.model.EarningsTiming
import com.finops.app.domain.model.MarketDataException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Fixture reconstituée d'après le format connu de l'API (non capturée) : à remplacer par une vraie réponse. */
class YahooEarningsParserTest {
    private fun fixture(name: String) = javaClass.classLoader!!.getResource("yahoo/$name")!!.readText()

    private val rows = YahooEarningsParser.parse(Json.parseToJsonElement(fixture("earnings_calendar.json")))
    private fun row(ticker: String) = rows.single { it.ticker == ticker }

    @Test
    fun `resultat publie - BPA, attendu, surprise et moment`() {
        val aapl = row("AAPL")
        assertEquals(LocalDate.of(2026, 10, 29), aapl.date)
        assertEquals(EarningsTiming.AFTER_CLOSE, aapl.timing)
        assertEquals(1.85, aapl.eps!!, 1e-9)
        assertEquals(1.77, aapl.epsEstimate!!, 1e-9)
        assertEquals(4.52, aapl.surprisePercent!!, 1e-9)
    }

    @Test
    fun `assemblee generale ignoree, place hors US gardee`() {
        val mc = row("MC.PA")
        assertEquals(LocalDate.of(2026, 10, 14), mc.date)
        assertEquals(EarningsTiming.UNKNOWN, mc.timing)
        assertNull(mc.eps)
    }

    @Test
    fun `une ligne par jour - la plus complete, surprise calculee si absente`() {
        val nvda = row("NVDA")
        assertEquals(1.3, nvda.eps!!, 1e-9)
        assertEquals(4.0, nvda.surprisePercent!!, 1e-9)
    }

    @Test
    fun `jour local de la place`() {
        // 21:00 UTC - 5 h = 16:00 à New York, le même jour.
        assertEquals(LocalDate.of(2027, 1, 27), row("MSFT").date)
        assertEquals(EarningsTiming.BEFORE_OPEN, row("JPM").timing)
    }

    @Test
    fun `erreur Yahoo remontee`() {
        val json = Json.parseToJsonElement("""{"finance":{"result":null,"error":{"code":"Bad Request","description":"Invalid query"}}}""")
        val e = assertThrows(MarketDataException::class.java) { YahooEarningsParser.parse(json) }
        assertTrue("Invalid query" in e.message!!)
    }

    @Test
    fun `requete - periode et tickers`() {
        val body = Json.parseToJsonElement(YahooEarningsParser.request(listOf("AAPL", "MC.PA"), LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31)))
        val text = body.toString()
        assertEquals("earnings", body.jsonObject["entityIdType"]!!.toString().trim('"'))
        assertTrue("\"2026-12-01\"" in text)
        assertTrue("\"2027-01-01\"" in text) // borne haute exclusive
        assertTrue("\"MC.PA\"" in text)
    }
}
