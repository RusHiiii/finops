package com.finops.app.data.repository

import com.finops.app.common.IoDispatcher
import com.finops.app.common.runSuspendCatching
import com.finops.app.data.local.EarningsCacheStorage
import com.finops.app.data.remote.YahooEarningsParser
import com.finops.app.data.remote.YahooFinanceApi
import com.finops.app.domain.model.EarningsEvent
import com.finops.app.domain.model.EarningsTiming
import com.finops.app.domain.model.Symbol
import com.finops.app.domain.model.YahooSymbols
import com.finops.app.domain.repository.EarningsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Clock
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Calendrier des résultats Yahoo Finance, en cache sur disque par société (survit aux redémarrages).
 *
 * - Une société est rechargée si son cache ne couvre pas la période demandée ou s'il a expiré :
 *   [FRESH_MS] en temps normal, [PENDING_MS] si une publication d'hier ou d'aujourd'hui attend encore son BPA.
 * - Actualisation manuelle ([force]) : rechargement si le cache a plus de [FORCE_MIN_MS], pour ne pas déclencher de 429.
 * - Toutes les sociétés à recharger partent en une requête groupée, sur une période large ([PAST_DAYS] / [AHEAD_DAYS])
 *   pour que les demandes suivantes (écran, rappel du jour) soient servies par le cache.
 * - Si Yahoo échoue (429, réseau…), le cache, même périmé, est servi ; l'erreur n'est levée que si aucune société n'est en cache.
 */
@Singleton
class YahooEarningsRepository @Inject constructor(
    private val api: YahooFinanceApi,
    private val storage: EarningsCacheStorage,
    private val clock: Clock,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : EarningsRepository {

    @Serializable
    private data class CachedEvent(
        val date: String,
        val timing: EarningsTiming,
        val epsEstimate: Double? = null,
        val eps: Double? = null,
        val surprisePercent: Double? = null,
    )

    /** Publications d'une société entre [from] et [to] (inclus), chargées à [fetchedAt]. */
    @Serializable
    private data class Entry(val fetchedAt: Long, val from: String, val to: String, val events: List<CachedEvent>)

    @Serializable
    private data class CacheFile(val version: Int = VERSION, val entries: Map<String, Entry> = emptyMap())

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()

    /** Cache par symbole Yahoo ; chargé du disque au premier appel. */
    private var cache: MutableMap<String, Entry>? = null

    override suspend fun calendar(symbols: List<Symbol>, from: LocalDate, to: LocalDate, force: Boolean): Map<Symbol, List<EarningsEvent>> =
        lock.withLock {
            val byYahoo = symbols.distinct().mapNotNull { s -> YahooSymbols.toYahoo(s)?.uppercase()?.let { it to s } }.toMap()
            val entries = loaded()
            val now = clock.millis()
            val today = LocalDate.now(clock)
            val stale = byYahoo.keys.filter { t ->
                entries[t]?.let { !it.covers(from, to) || it.expired(now, today) || (force && now - it.fetchedAt > FORCE_MIN_MS) } ?: true
            }

            if (stale.isNotEmpty()) {
                val fetchFrom = minOf(from, today.minusDays(PAST_DAYS))
                val fetchTo = maxOf(to, today.plusDays(AHEAD_DAYS))
                runSuspendCatching { fetch(stale, fetchFrom, fetchTo) }
                    .onSuccess { fetched ->
                        stale.forEach { t -> entries[t] = Entry(now, fetchFrom.toString(), fetchTo.toString(), fetched[t].orEmpty()) }
                        entries.values.removeAll { now - it.fetchedAt > KEEP_MS }
                        save(entries)
                    }
                    // Rien à montrer sans Yahoo : l'erreur remonte ; sinon le cache, même périmé, est servi.
                    .onFailure { e -> if (byYahoo.keys.none { it in entries }) throw e }
            }

            byYahoo.mapNotNull { (yahoo, symbol) ->
                val events = entries[yahoo]?.events.orEmpty()
                    .map { it.toDomain() }
                    .filter { !it.date.isBefore(from) && !it.date.isAfter(to) }
                events.takeIf { it.isNotEmpty() }?.let { symbol to it }
            }.toMap()
        }

    private suspend fun fetch(tickers: List<String>, from: LocalDate, to: LocalDate): Map<String, List<CachedEvent>> =
        tickers.chunked(BATCH).flatMap { chunk ->
            YahooEarningsParser.parse(api.visualization(YahooEarningsParser.request(chunk, from, to)))
        }.groupBy({ it.ticker }) { CachedEvent(it.date.toString(), it.timing, it.epsEstimate, it.eps, it.surprisePercent) }

    private fun Entry.covers(from: LocalDate, to: LocalDate) =
        !LocalDate.parse(this.from).isAfter(from) && !LocalDate.parse(this.to).isBefore(to)

    private fun Entry.expired(now: Long, today: LocalDate): Boolean {
        val pending = events.any { e ->
            val d = LocalDate.parse(e.date)
            e.eps == null && !d.isAfter(today) && !d.isBefore(today.minusDays(1))
        }
        return now - fetchedAt > if (pending) PENDING_MS else FRESH_MS
    }

    private fun CachedEvent.toDomain() = EarningsEvent(LocalDate.parse(date), timing, epsEstimate, eps, surprisePercent)

    private suspend fun loaded(): MutableMap<String, Entry> = cache ?: withContext(io) {
        storage.read()
            ?.let { text -> runCatching { json.decodeFromString<CacheFile>(text) }.getOrNull() }
            ?.takeIf { it.version == VERSION }
            ?.entries.orEmpty().toMutableMap()
    }.also { cache = it }

    /** Un cache illisible ou non écrit n'est pas une erreur : il sera reconstruit. */
    private suspend fun save(entries: Map<String, Entry>) = withContext(io) {
        runCatching { storage.write(json.encodeToString(CacheFile.serializer(), CacheFile(VERSION, entries))) }
    }

    private companion object {
        const val VERSION = 1
        const val FRESH_MS = 12 * 60 * 60_000L
        const val PENDING_MS = 60 * 60_000L
        const val FORCE_MIN_MS = 10 * 60_000L

        /** Sociétés plus demandées (retirées de la watchlist) : oubliées au bout de ce délai. */
        const val KEEP_MS = 30 * 24 * 60 * 60_000L
        const val PAST_DAYS = 30L
        const val AHEAD_DAYS = 90L

        /**
         * Sociétés par requête : sur ~4 mois, jusqu'à ~5 lignes chacune (résultats, conférence, assemblée…),
         * pour rester sous [YahooEarningsParser.PAGE_SIZE] (au-delà, Yahoo tronque sans le signaler).
         */
        const val BATCH = 20
    }
}
