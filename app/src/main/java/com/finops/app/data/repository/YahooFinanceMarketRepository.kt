package com.finops.app.data.repository

import com.finops.app.data.remote.YahooFinanceApi
import com.finops.app.data.remote.YahooFinanceParser
import com.finops.app.domain.model.ChartRange
import com.finops.app.domain.model.InstrumentQuote
import com.finops.app.domain.model.InstrumentSnapshot
import com.finops.app.domain.model.MarketDataException
import com.finops.app.domain.model.PricePoint
import com.finops.app.domain.model.SearchResult
import com.finops.app.domain.model.Symbol
import com.finops.app.domain.model.YahooSymbols
import com.finops.app.domain.repository.MarketRepository
import com.finops.app.common.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Données de marché Yahoo Finance, avec cache mémoire des fiches et des historiques.
 * Des demandes simultanées identiques (graphique, performances et risques d'une même fiche…)
 * partagent un seul appel réseau. Les symboles restent au format de l'application (`TICKER:PLACE`) et sont convertis par [YahooSymbols].
 */
@Singleton
class YahooFinanceMarketRepository @Inject constructor(
    private val api: YahooFinanceApi,
    private val clock: Clock,
    @param:IoDispatcher io: CoroutineDispatcher,
) : MarketRepository {

    private companion object {
        /** Fiche (cours + caractéristiques) : courte durée, le cours bouge. */
        const val SNAPSHOT_TTL = 60_000L

        /** Symboles par requête `v7/quote`. */
        const val QUOTES_BATCH = 50
        val MAIN_EXCHANGES = listOf("EPA", "AMS", "ETR", "EBR", "BIT", "BME", "NASDAQ", "NYSE", "NYSEARCA")
    }

    private class Cached(val at: Long, val points: List<PricePoint>)

    private val historyCache = HashMap<Pair<Symbol, ChartRange>, Cached>()
    private val snapshotCache = HashMap<Symbol, Pair<Long, InstrumentSnapshot>>()
    private val cacheLock = Mutex()

    /**
     * Appels en cours par clé. Ils tournent dans [scope], indépendamment de l'appelant :
     * si l'écran qui a lancé l'appel est fermé, les autres demandeurs reçoivent quand même le résultat.
     */
    private val inFlight = HashMap<Any, Deferred<Any?>>()
    private val scope = CoroutineScope(SupervisorJob() + io)

    /** Exécute [fetch] une seule fois pour toutes les demandes simultanées de [key]. */
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> shared(key: Any, fetch: suspend () -> T): T {
        val deferred = cacheLock.withLock {
            inFlight.getOrPut(key) {
                scope.async {
                    try {
                        fetch()
                    } finally {
                        cacheLock.withLock { inFlight.remove(key) }
                    }
                }
            }
        }
        return deferred.await() as T
    }

    private fun yahoo(symbol: Symbol): String =
        YahooSymbols.toYahoo(symbol) ?: throw MarketDataException("Place ${symbol.exchange} non gérée pour $symbol")

    override suspend fun quote(symbol: Symbol): InstrumentQuote {
        val json = api.chart(yahoo(symbol), ChartRange.ONE_DAY.yahooRange, "1d")
        val quote = YahooFinanceParser.chartQuote(json) ?: throw MarketDataException("Cours introuvable pour $symbol")
        return quote.copy(country = YahooSymbols.listingCountry(symbol))
    }

    override suspend fun quotes(symbols: List<Symbol>): Map<Symbol, InstrumentQuote> {
        val byYahoo = symbols.distinct().mapNotNull { s -> YahooSymbols.toYahoo(s)?.let { it to s } }.toMap()
        return byYahoo.keys.chunked(QUOTES_BATCH).flatMap { chunk ->
            YahooFinanceParser.quotes(api.quotes(chunk)).mapNotNull { (yahoo, q) ->
                byYahoo[yahoo]?.let { s -> s to q.copy(country = YahooSymbols.listingCountry(s)) }
            }
        }.toMap()
    }

    override suspend fun snapshot(symbol: Symbol): InstrumentSnapshot? {
        val now = clock.millis()
        cacheLock.withLock { snapshotCache[symbol] }?.takeIf { now - it.first < SNAPSHOT_TTL }?.let { return it.second }
        val ySymbol = YahooSymbols.toYahoo(symbol) ?: return null
        return shared("snapshot" to symbol) {
            val json = api.quoteSummary(ySymbol, YahooFinanceParser.SUMMARY_MODULES) ?: return@shared null
            val parsed = YahooFinanceParser.summaryQuote(json) ?: return@shared null
            // Pays du siège pour une action ; à défaut (ETF…), pays de cotation.
            val quote = parsed.copy(country = parsed.country ?: YahooSymbols.listingCountry(symbol))
            InstrumentSnapshot(symbol, quote, YahooFinanceParser.summaryStats(json))
                .also { s -> cacheLock.withLock { snapshotCache[symbol] = now to s } }
        }
    }

    override suspend fun history(symbol: Symbol, range: ChartRange): List<PricePoint> {
        val key = symbol to range
        val now = clock.millis()
        cacheLock.withLock { historyCache[key] }?.takeIf { now - it.at < ttl(range) }?.let { return it.points }
        val ySymbol = yahoo(symbol)
        return shared(key) {
            val points = YahooFinanceParser.chartPoints(api.chart(ySymbol, range.yahooRange, range.yahooInterval))
            if (points.isNotEmpty()) cacheLock.withLock { historyCache[key] = Cached(now, points) }
            points
        }
    }

    override suspend fun search(query: String): List<SearchResult> {
        val hits = YahooFinanceParser.searchHits(
            api.search(query) ?: throw MarketDataException("Recherche indisponible : saisissez directement PLACE:TICKER (ex. EPA:CW8)"),
        )
        if (hits.isEmpty()) return emptyList()
        // La recherche ne donne ni devise ni cours : complétés en une requête groupée.
        val quotes = YahooFinanceParser.quotes(api.quotes(hits.map { it.yahoo }))
        return hits.map { hit ->
            val q = quotes[hit.yahoo]
            hit.result.copy(currency = q?.currency, price = q?.price, changePercent = q?.changePercent)
        }.sortedBy(::rank)
    }

    override suspend fun fxRate(from: String, to: String): Double {
        if (from == to) return 1.0
        return YahooFinanceParser.chartQuote(api.chart("$from$to=X", ChartRange.ONE_DAY.yahooRange, "1d"))?.price
            ?: throw MarketDataException("Taux introuvable pour $from/$to")
    }

    /**
     * Ordre d'affichage : devises gérées d'abord (EUR puis USD), places principales en tête,
     * sinon ordre de pertinence Yahoo (tri stable).
     */
    private fun rank(r: SearchResult): Int {
        val currency = when (r.currency) {
            "EUR" -> 0
            "USD" -> 1
            else -> 2
        }
        val exchange = MAIN_EXCHANGES.indexOf(r.symbol.exchange).let { if (it < 0) MAIN_EXCHANGES.size else it }
        return currency * 100 + exchange
    }

    /** Historiques intrajournaliers rafraîchis souvent, les autres moins. */
    private fun ttl(range: ChartRange): Long = when (range) {
        ChartRange.ONE_DAY, ChartRange.FIVE_DAYS -> 2 * 60_000L
        else -> 30 * 60_000L
    }
}
