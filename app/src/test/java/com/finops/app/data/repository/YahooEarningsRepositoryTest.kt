package com.finops.app.data.repository

import com.finops.app.data.local.EarningsCacheStorage
import com.finops.app.data.remote.HttpClient
import com.finops.app.data.remote.HttpResponse
import com.finops.app.data.remote.YahooFinanceApi
import com.finops.app.domain.model.MarketDataException
import com.finops.app.domain.model.Symbol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class YahooEarningsRepositoryTest {
    private fun fixture(name: String) = javaClass.classLoader!!.getResource("yahoo/$name")!!.readText()

    private class FakeHttp(var calendar: () -> HttpResponse) : HttpClient {
        val posts = mutableListOf<String>()
        override suspend fun get(url: String, headers: Map<String, String>) =
            if ("getcrumb" in url) HttpResponse(200, "abc") else HttpResponse(404, "")
        override suspend fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>) = error("inattendu")
        override suspend fun postJson(url: String, json: String, headers: Map<String, String>): HttpResponse {
            posts += json
            return calendar()
        }
    }

    private class MemoryStorage(var text: String? = null) : EarningsCacheStorage {
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }

    private class MutableClock(var now: Long) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    private val clock = MutableClock(Instant.parse("2026-11-01T10:00:00Z").toEpochMilli())
    private val today = LocalDate.of(2026, 11, 1)
    private val aapl = Symbol("AAPL", "NASDAQ")
    private val lvmh = Symbol("MC", "EPA")

    private fun repo(http: HttpClient, storage: EarningsCacheStorage) =
        YahooEarningsRepository(YahooFinanceApi(http, clock), storage, clock, Dispatchers.Unconfined)

    @Test
    fun `symboles convertis vers Yahoo et rattaches`() = runTest {
        val http = FakeHttp { HttpResponse(200, fixture("earnings_calendar.json")) }
        val result = repo(http, MemoryStorage()).calendar(listOf(aapl, lvmh), today.minusDays(30), today.plusDays(30))
        assertEquals(1.85, result[aapl]!!.single().eps!!, 1e-9)
        assertEquals(LocalDate.of(2026, 10, 14), result[lvmh]!!.single().date)
        assertTrue("\"MC.PA\"" in http.posts.single())
    }

    @Test
    fun `cache disque - pas de nouvel appel apres redemarrage`() = runTest {
        val storage = MemoryStorage()
        val http = FakeHttp { HttpResponse(200, fixture("earnings_calendar.json")) }
        repo(http, storage).calendar(listOf(aapl), today.minusDays(14), today.plusDays(30))
        // Nouvelle instance (redémarrage) : lit le fichier.
        val again = repo(http, storage).calendar(listOf(aapl), today, today.plusDays(30))
        assertEquals(1, http.posts.size)
        assertTrue(again.isEmpty()) // publication du 29/10 hors période demandée
    }

    @Test
    fun `cache perime servi si Yahoo limite (429)`() = runTest {
        val storage = MemoryStorage()
        val http = FakeHttp { HttpResponse(200, fixture("earnings_calendar.json")) }
        repo(http, storage).calendar(listOf(aapl), today.minusDays(14), today)
        clock.now += 24 * 60 * 60_000L
        http.calendar = { HttpResponse(429, "") }
        val stale = repo(http, storage).calendar(listOf(aapl), today.minusDays(14), today)
        assertEquals(2, http.posts.size)
        assertEquals(1.85, stale[aapl]!!.single().eps!!, 1e-9)
    }

    @Test
    fun `erreur si rien en cache`() = runTest {
        val http = FakeHttp { HttpResponse(429, "") }
        val e = runCatching { repo(http, MemoryStorage()).calendar(listOf(aapl), today, today) }.exceptionOrNull()
        assertTrue(e is MarketDataException)
    }

    @Test
    fun `societe ajoutee - seule elle est chargee`() = runTest {
        val storage = MemoryStorage()
        val http = FakeHttp { HttpResponse(200, fixture("earnings_calendar.json")) }
        val repo = repo(http, storage)
        repo.calendar(listOf(aapl), today, today.plusDays(30))
        repo.calendar(listOf(aapl, lvmh), today, today.plusDays(30))
        assertEquals(2, http.posts.size)
        assertTrue("\"AAPL\"" !in http.posts.last())
    }

    @Test
    fun `actualisation forcee - rechargement sauf cache de moins de 10 min`() = runTest {
        val http = FakeHttp { HttpResponse(200, fixture("earnings_calendar.json")) }
        val repo = repo(http, MemoryStorage())
        repo.calendar(listOf(aapl), today, today.plusDays(30))
        clock.now += 5 * 60_000L
        repo.calendar(listOf(aapl), today, today.plusDays(30), force = true)
        assertEquals(1, http.posts.size)
        clock.now += 6 * 60_000L
        repo.calendar(listOf(aapl), today, today.plusDays(30), force = true)
        assertEquals(2, http.posts.size)
    }
}
