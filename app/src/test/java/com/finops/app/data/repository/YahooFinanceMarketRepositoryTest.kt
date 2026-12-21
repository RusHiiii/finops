package com.finops.app.data.repository

import com.finops.app.data.remote.HttpClient
import com.finops.app.data.remote.HttpResponse
import com.finops.app.data.remote.YahooFinanceApi
import com.finops.app.domain.model.ChartRange
import com.finops.app.domain.model.MarketDataException
import com.finops.app.domain.model.Symbol
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class YahooFinanceMarketRepositoryTest {
    private fun fixture(name: String) = javaClass.classLoader!!.getResource("yahoo/$name")!!.readText()

    /** Serveur simulé : la première règle dont le fragment figure dans l'URL répond. */
    private class FakeHttp(val routes: MutableList<Pair<String, () -> HttpResponse>>, val latencyMs: Long = 0) : HttpClient {
        val calls = mutableListOf<String>()

        override suspend fun get(url: String, headers: Map<String, String>): HttpResponse {
            calls += url
            if (latencyMs > 0) delay(latencyMs)
            return routes.firstOrNull { it.first in url }?.second?.invoke() ?: HttpResponse(404, "")
        }

        override suspend fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>) = error("inattendu")

        override suspend fun postJson(url: String, json: String, headers: Map<String, String>) = error("inattendu")
    }

    /** Horloge réglable, pour la suspension après un 429. */
    private class MutableClock(var now: Long) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    private val clock = MutableClock(Instant.parse("2026-12-18T10:00:00Z").toEpochMilli())

    private fun repo(http: HttpClient, io: CoroutineDispatcher = Dispatchers.Unconfined) =
        YahooFinanceMarketRepository(YahooFinanceApi(http, clock), clock, io)

    @Test
    fun `crumb obtenu une seule fois pour plusieurs fiches`() = runTest {
        val http = FakeHttp(
            mutableListOf(
                "getcrumb" to { HttpResponse(200, "abc123") },
                "quoteSummary/MC.PA" to { HttpResponse(200, fixture("summary_mc.json")) },
                "quoteSummary/CW8.PA" to { HttpResponse(200, fixture("summary_cw8.json")) },
            ),
        )
        val repo = repo(http)
        val mc = repo.snapshot(Symbol("MC", "EPA"))!!
        repo.snapshot(Symbol("CW8", "EPA"))
        assertEquals(1, http.calls.count { "getcrumb" in it })
        assertEquals(1, http.calls.count { "fc.yahoo.com" in it })
        assertEquals(true, http.calls.last().endsWith("&crumb=abc123"))
        assertEquals(3.58, mc.stats?.dividendYieldPercent!!, 1e-9)
    }

    @Test
    fun `crumb expire - renouvele puis rejoue`() = runTest {
        var crumbs = 0
        var summaries = 0
        val http = FakeHttp(
            mutableListOf(
                "getcrumb" to { HttpResponse(200, "crumb${++crumbs}") },
                "quoteSummary" to { if (++summaries == 1) HttpResponse(401, "Invalid Crumb") else HttpResponse(200, fixture("summary_mc.json")) },
            ),
        )
        val s = repo(http).snapshot(Symbol("MC", "EPA"))
        assertEquals(365.5, s!!.quote.price, 1e-9)
        assertEquals(2, crumbs)
        assertEquals(true, http.calls.last().endsWith("&crumb=crumb2"))
    }

    @Test
    fun `fiche ETF - pays de cotation par defaut`() = runTest {
        val http = FakeHttp(
            mutableListOf(
                "getcrumb" to { HttpResponse(200, "c") },
                "quoteSummary/CW8.PA" to { HttpResponse(200, fixture("summary_cw8.json")) },
            ),
        )
        assertEquals("FR", repo(http).snapshot(Symbol("CW8", "EPA"))!!.quote.country)
    }

    @Test
    fun `symbole inconnu ou place non geree - pas de fiche`() = runTest {
        val http = FakeHttp(mutableListOf("getcrumb" to { HttpResponse(200, "c") }))
        val repo = repo(http)
        assertNull(repo.snapshot(Symbol("ZZZZ", "EPA")))
        assertNull(repo.snapshot(Symbol("EPA", "CW8")))
    }

    @Test
    fun `cours via le graphique, sans crumb`() = runTest {
        val http = FakeHttp(mutableListOf("chart/AAPL?" to { HttpResponse(200, fixture("chart_quote_aapl.json")) }))
        val q = repo(http).quote(Symbol("AAPL", "NASDAQ"))
        assertEquals(328.73, q.price, 1e-9)
        assertEquals("US", q.country)
        assertEquals(0, http.calls.count { "crumb" in it })
    }

    @Test
    fun `taux de change`() = runTest {
        val http = FakeHttp(mutableListOf("chart/USDEUR%3DX" to { HttpResponse(200, fixture("chart_quote_aapl.json")) }))
        assertEquals(328.73, repo(http).fxRate("USD", "EUR"), 1e-9)
    }

    @Test
    fun `recherche completee par les cotations groupees et triee`() = runTest {
        val http = FakeHttp(
            mutableListOf(
                "getcrumb" to { HttpResponse(200, "c") },
                "v1/finance/search" to { HttpResponse(200, fixture("search_lvmh.json")) },
                "v7/finance/quote" to { HttpResponse(200, fixture("quotes_lvmh.json")) },
            ),
        )
        val results = repo(http).search("LVMH")
        // EUR d'abord, EPA (place principale) en tête ; sans cotation : devise inconnue, en fin.
        assertEquals(Symbol("MC", "EPA"), results.first().symbol)
        assertEquals("EUR", results.first().currency)
        assertEquals(Symbol("MOH", "FRA"), results[1].symbol)
        assertNull(results.last().currency)
        assertEquals(1, http.calls.count { "v7/finance/quote" in it })
    }

    @Test
    fun `cours groupes en une requete, symboles convertis`() = runTest {
        val http = FakeHttp(
            mutableListOf(
                "getcrumb" to { HttpResponse(200, "c") },
                "v7/finance/quote" to { HttpResponse(200, fixture("quotes_lvmh.json")) },
            ),
        )
        val quotes = repo(http).quotes(listOf(Symbol("MC", "EPA"), Symbol("MOH", "FRA"), Symbol("ZZ", "EPA"), Symbol("X", "NSE")))
        assertEquals(setOf(Symbol("MC", "EPA"), Symbol("MOH", "FRA")), quotes.keys)
        assertEquals("FR", quotes[Symbol("MC", "EPA")]?.country)
        assertEquals(1, http.calls.count { "v7/finance/quote" in it })
        assertEquals(true, http.calls.single { "v7/finance/quote" in it }.contains("MC.PA%2CMOH.F%2CZZ.PA"))
    }

    @Test
    fun `429 - plus aucun appel pendant 5 min, sans nouvel essai`() = runTest {
        var status = 429
        val http = FakeHttp(mutableListOf("chart/" to { HttpResponse(status, fixture("chart_quote_aapl.json")) }))
        val repo = repo(http)
        val e = runCatching { repo.quote(Symbol("AAPL", "NASDAQ")) }.exceptionOrNull()
        assertEquals(true, e is MarketDataException && "5 min" in e.message!!)
        assertEquals(1, http.calls.size)

        status = 200
        clock.now += 4 * 60_000L
        assertEquals(true, runCatching { repo.quote(Symbol("AAPL", "NASDAQ")) }.exceptionOrNull() is MarketDataException)
        assertEquals(1, http.calls.size)

        clock.now += 60_000L
        assertEquals(328.73, repo.quote(Symbol("AAPL", "NASDAQ")).price, 1e-9)
        assertEquals(2, http.calls.size)
    }

    @Test
    fun `demandes simultanees identiques - un seul appel`() = runTest {
        val http = FakeHttp(mutableListOf("chart/AAPL" to { HttpResponse(200, fixture("chart_history_cw8.json")) }), latencyMs = 500)
        val repo = repo(http, StandardTestDispatcher(testScheduler))
        val results = List(3) { async { repo.history(Symbol("AAPL", "NASDAQ"), ChartRange.ONE_YEAR) } }.awaitAll()
        assertEquals(1, http.calls.size)
        assertEquals(setOf(16), results.map { it.size }.toSet())
        // Périodes différentes : appels distincts.
        repo.history(Symbol("AAPL", "NASDAQ"), ChartRange.FIVE_YEARS)
        assertEquals(2, http.calls.size)
    }

    @Test
    fun `fiches simultanees - un seul appel, erreur partagee puis nouvel essai`() = runTest {
        var status = 500
        val http = FakeHttp(
            mutableListOf(
                "getcrumb" to { HttpResponse(200, "c") },
                "quoteSummary" to { HttpResponse(status, fixture("summary_mc.json")) },
            ),
            latencyMs = 500,
        )
        val repo = repo(http, StandardTestDispatcher(testScheduler))
        val failures = List(2) { async { runCatching { repo.snapshot(Symbol("MC", "EPA")) } } }.awaitAll()
        assertEquals(true, failures.all { it.exceptionOrNull() is MarketDataException })
        assertEquals(1, http.calls.count { "quoteSummary" in it })
        // L'échec n'est pas mémorisé : la demande suivante rappelle Yahoo.
        status = 200
        assertEquals(365.5, repo.snapshot(Symbol("MC", "EPA"))!!.quote.price, 1e-9)
        assertEquals(2, http.calls.count { "quoteSummary" in it })
    }

    @Test
    fun `appelant annule - les autres recoivent le resultat`() = runTest {
        val http = FakeHttp(mutableListOf("chart/AAPL" to { HttpResponse(200, fixture("chart_history_cw8.json")) }), latencyMs = 500)
        val repo = repo(http, StandardTestDispatcher(testScheduler))
        val first = launch { repo.history(Symbol("AAPL", "NASDAQ"), ChartRange.ONE_MONTH) }
        val second = async { repo.history(Symbol("AAPL", "NASDAQ"), ChartRange.ONE_MONTH) }
        runCurrent()
        first.cancel()
        advanceUntilIdle()
        assertEquals(16, second.await().size)
        assertEquals(1, http.calls.size)
    }

    @Test
    fun `erreur serveur remontee en MarketDataException`() {
        val http = FakeHttp(mutableListOf("chart/" to { HttpResponse(500, "") }))
        assertThrows(MarketDataException::class.java) { kotlinx.coroutines.runBlocking { repo(http).quote(Symbol("AAPL", "NASDAQ")) } }
    }
}
