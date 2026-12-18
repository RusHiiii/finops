package com.finops.app.domain.usecase

import com.finops.app.common.DefaultDispatcher
import com.finops.app.domain.calculator.Performance
import com.finops.app.domain.calculator.PerformanceCalculator
import com.finops.app.domain.calculator.PortfolioCalculator
import com.finops.app.domain.calculator.PortfolioHistoryCalculator
import com.finops.app.domain.model.ChartRange
import com.finops.app.domain.model.CurrencyCode
import com.finops.app.domain.model.InstrumentSnapshot
import com.finops.app.domain.model.Isin
import com.finops.app.domain.model.PricePoint
import com.finops.app.domain.model.SearchResult
import com.finops.app.domain.model.Symbol
import com.finops.app.domain.model.ValuePoint
import com.finops.app.domain.repository.MarketRepository
import com.finops.app.domain.repository.IsinRepository
import com.finops.app.domain.repository.PortfolioRepository
import com.finops.app.domain.repository.SettingsRepository
import com.finops.app.domain.repository.WatchlistRepository
import com.finops.app.common.runSuspendCatching
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Period
import javax.inject.Inject

/** [skipped] : cours déjà à jour, aucun appel réseau. */
data class RefreshResult(val failures: List<String>, val skipped: Boolean = false) {
    val isSuccess: Boolean get() = failures.isEmpty()
}

/**
 * Met à jour le cours des actifs détenus et des instruments suivis (une requête groupée),
 * ainsi que le taux USD/EUR. Ignoré si tous les cours datent de moins de [MIN_INTERVAL_MS],
 * pour ménager Yahoo Finance. Ne lève pas : les échecs sont listés.
 */
class RefreshQuotesUseCase @Inject constructor(
    private val portfolios: PortfolioRepository,
    private val watchlist: WatchlistRepository,
    private val market: MarketRepository,
    private val clock: Clock,
) {
    suspend operator fun invoke(): RefreshResult = coroutineScope {
        val now = clock.millis()
        val assets = portfolios.getAssets()
        val watched = watchlist.getWatchlist()
        if (isFresh(assets.map { it.lastPriceAt } + watched.map { it.lastPriceAt }, now)) return@coroutineScope RefreshResult(emptyList(), skipped = true)
        val symbols = (assets.map { it.symbol } + watched.map { it.symbol }).distinct()
        val quotes = async { runSuspendCatching { if (symbols.isEmpty()) emptyMap() else market.quotes(symbols) } }
        val fx = async { runSuspendCatching { market.fxRate(CurrencyCode.USD, CurrencyCode.EUR) } }
        val bySymbol = quotes.await().getOrDefault(emptyMap())
        val failures = symbols.filter { it !in bySymbol }.map { it.toString() }.toMutableList()
        for (a in assets) bySymbol[a.symbol]?.let { portfolios.updateQuote(a.id, it.price, it.previousClose, now) }
        for (w in watched) bySymbol[w.symbol]?.let { watchlist.updateQuote(w.symbol, it.price, it.previousClose, now) }
        fx.await().onSuccess { portfolios.updateUsdToEur(it, now) }.onFailure { failures += "USD/EUR" }
        RefreshResult(failures)
    }

    companion object {
        const val MIN_INTERVAL_MS = 5 * 60_000L

        /** Vrai si au moins un cours existe et qu'aucun (ou aucun manquant) n'a plus de [MIN_INTERVAL_MS]. */
        fun isFresh(lastPriceAt: List<Long?>, now: Long): Boolean =
            lastPriceAt.isNotEmpty() && lastPriceAt.all { it != null && now - it < MIN_INTERVAL_MS }
    }
}

class SearchInstrumentsUseCase @Inject constructor(
    private val market: MarketRepository,
    private val isins: IsinRepository,
    private val settings: SettingsRepository,
) {
    /**
     * Recherche par nom, ticker ou ISIN, limitée aux devises suivies (paramètres).
     * Moins de [MIN_QUERY_LENGTH] caractères : aucun résultat. `TICKER:PLACE` ou `PLACE:TICKER` est résolu directement.
     */
    suspend operator fun invoke(query: String): List<SearchResult> {
        val q = query.trim()
        if (q.length < MIN_QUERY_LENGTH) return emptyList()
        val allowed = settings.observeSettings().first().currencies.map { it.name }.toSet()
        Symbol.parse(q)?.let { parsed ->
            // Accepte TICKER:PLACE (CW8:EPA) et PLACE:TICKER (EPA:CW8), le format affiché par l'app.
            val snapshot = market.snapshot(parsed) ?: market.snapshot(Symbol(parsed.exchange, parsed.ticker)) ?: return emptyList()
            val quote = snapshot.quote
            return listOf(SearchResult(snapshot.symbol, quote.name, quote.type, quote.currency, quote.price, quote.changePercent))
                .filter { it.currency in allowed }
        }
        val results = market.search(q)
        // Recherche par ISIN : toutes les cotations trouvées sont celles de ce titre, on mémorise le lien.
        Isin.parse(q)?.let { isin -> results.forEach { isins.link(it.symbol, isin) } }
        return results.filter { it.currency in allowed }
    }

    companion object {
        const val MIN_QUERY_LENGTH = 2
    }
}

class GetInstrumentUseCase @Inject constructor(private val market: MarketRepository) {
    suspend operator fun invoke(symbol: Symbol): InstrumentSnapshot? = market.snapshot(symbol)
}

/** Taux de conversion d'une devise de cotation vers l'euro ; null si EUR, devise inconnue ou taux indisponible. */
class GetRateToEurUseCase @Inject constructor(
    private val market: MarketRepository,
    private val portfolios: PortfolioRepository,
) {
    suspend operator fun invoke(currency: String?): Double? {
        val code = currency?.uppercase() ?: return null
        if (code == "EUR") return null
        // Londres cote en pence (GBX) : 1 GBX = 0,01 GBP.
        val (iso, factor) = if (code == "GBX" || currency == "GBp") "GBP" to 0.01 else code to 1.0
        if (iso == "USD") portfolios.observeUsdToEur().first()?.let { return it }
        return runSuspendCatching { market.fxRate(iso, "EUR") * factor }.getOrNull()
    }
}

class GetPriceHistoryUseCase @Inject constructor(private val market: MarketRepository) {
    suspend operator fun invoke(symbol: Symbol, range: ChartRange): List<PricePoint> = market.history(symbol, range)
}

/**
 * Performance de l'instrument sur chaque période ; période absente si l'historique est indisponible.
 * 4 historiques au lieu de 8, tous partagés avec le reste de la fiche :
 * 1J (graphique par défaut), 1A quotidien (5J, 1M, 6M, YTD, 1A), 5A (risques) et MAX.
 */
class GetPerformancesUseCase @Inject constructor(private val market: MarketRepository) {
    suspend operator fun invoke(symbol: Symbol, previousClose: Double?): Map<ChartRange, Performance> = coroutineScope {
        fun load(range: ChartRange) = async { runSuspendCatching { market.history(symbol, range) }.getOrNull().orEmpty() }
        val day = load(ChartRange.ONE_DAY)
        val year = load(ChartRange.ONE_YEAR)
        val fiveYears = load(ChartRange.FIVE_YEARS)
        val max = load(ChartRange.MAX)
        val daily = year.await()
        mapOf(
            ChartRange.ONE_DAY to PerformanceCalculator.ofPrices(day.await(), previousClose),
            ChartRange.FIVE_DAYS to PerformanceCalculator.sessions(daily, 5),
            ChartRange.ONE_MONTH to PerformanceCalculator.since(daily, Period.ofMonths(1)),
            ChartRange.SIX_MONTHS to PerformanceCalculator.since(daily, Period.ofMonths(6)),
            ChartRange.YEAR_TO_DATE to PerformanceCalculator.yearToDate(daily),
            ChartRange.ONE_YEAR to PerformanceCalculator.since(daily, Period.ofYears(1)),
            ChartRange.FIVE_YEARS to PerformanceCalculator.ofPrices(fiveYears.await()),
            ChartRange.MAX to PerformanceCalculator.ofPrices(max.await()),
        ).mapNotNull { (range, perf) -> perf?.let { range to it } }.toMap()
    }
}

/** Courbe de valeur d'un portefeuille ([portfolioId] null = patrimoine complet) sur une période. */
class GetPortfolioHistoryUseCase @Inject constructor(
    private val portfolios: PortfolioRepository,
    private val market: MarketRepository,
    private val clock: Clock,
    @param:DefaultDispatcher private val dispatcher: CoroutineDispatcher,
) {
    suspend operator fun invoke(portfolioId: Long?, range: ChartRange): List<ValuePoint> = coroutineScope {
        val transactions = portfolios.observeTransactions().first()
            .filter { portfolioId == null || it.portfolioId == portfolioId }
        val heldIds = transactions.map { it.assetId }.toSet()
        val assets = portfolios.getAssets().filter { it.id in heldIds }
        val fx = portfolios.observeUsdToEur().first()
        val histories = assets.map { a ->
            async { a.id to runSuspendCatching { market.history(a.symbol, range) }.getOrDefault(emptyList()) }
        }.awaitAll().toMap()
        withContext(dispatcher) {
            PortfolioHistoryCalculator.compute(assets, transactions, histories, fx, clock.zone)
        }
    }
}

/** Performance des 7 derniers jours, au total et par portefeuille (montants en euros, hors apports). */
/**
 * Récap hebdomadaire. [total] / [PortfolioRecap.week] : performance des 7 derniers jours (hors apports) ;
 * [overall] / [PortfolioRecap.overall] : plus-value latente globale (valeur − coût d'achat des positions détenues,
 * comme sur l'accueil), null si un taux de change manque.
 */
data class WeeklyRecap(
    val total: Performance?,
    val totalValueEur: Double?,
    val overall: Performance?,
    val portfolios: List<PortfolioRecap>,
)

data class PortfolioRecap(val name: String, val week: Performance, val overall: Performance?)

class GetWeeklyRecapUseCase @Inject constructor(
    private val portfolios: PortfolioRepository,
    private val market: MarketRepository,
    private val clock: Clock,
    @param:DefaultDispatcher private val dispatcher: CoroutineDispatcher,
) {
    suspend operator fun invoke(): WeeklyRecap = coroutineScope {
        val list = portfolios.observePortfolios().first()
        val transactions = portfolios.observeTransactions().first()
        val heldIds = transactions.map { it.assetId }.toSet()
        val assets = portfolios.getAssets().filter { it.id in heldIds }
        val fx = portfolios.observeUsdToEur().first()
        val results = assets.map { a -> async { a.id to runSuspendCatching { market.history(a.symbol, ChartRange.ONE_MONTH) } } }.awaitAll()
        // Tout a échoué (réseau) : pas de récap plutôt qu'un récap faux.
        if (results.isNotEmpty() && results.all { it.second.isFailure }) throw results.first().second.exceptionOrNull()!!
        val histories = results.associate { (id, r) -> id to r.getOrDefault(emptyList()) }
        val cutoff = clock.millis() - WEEK_MS
        withContext(dispatcher) {
            fun perf(txs: List<com.finops.app.domain.model.Transaction>): Triple<Performance?, Double?, Performance?> {
                val ids = txs.map { it.assetId }.toSet()
                val held = assets.filter { it.id in ids }
                val points = PortfolioHistoryCalculator.compute(held, txs, histories, fx, clock.zone)
                // Départ : dernier point connu il y a 7 jours (clôture de la semaine précédente).
                val start = points.indexOfLast { it.epochMillis <= cutoff }.coerceAtLeast(0)
                val week = points.drop(start)
                val value = week.lastOrNull()?.valueEur
                // Coût d'achat des positions détenues (indépendant des cours) ; valeur tirée de l'historique, plus frais que les cours en base.
                val cost = PortfolioCalculator.summary(PortfolioCalculator.holdings(held, txs), fx)
                val overall = value?.takeIf { !cost.missingFx && cost.totalCostEur > 0 }
                    ?.let { PerformanceCalculator.between(cost.totalCostEur, it) }
                return Triple(PerformanceCalculator.ofPortfolio(week), value, overall)
            }
            val (total, value, overall) = perf(transactions)
            val byPortfolio = transactions.groupBy { it.portfolioId }
            WeeklyRecap(
                total = total,
                totalValueEur = value,
                overall = overall,
                portfolios = list.mapNotNull { p ->
                    val (week, _, pOverall) = perf(byPortfolio[p.id] ?: return@mapNotNull null)
                    week?.let { PortfolioRecap(p.name, it, pOverall) }
                },
            )
        }
    }

    private companion object {
        const val WEEK_MS = 7 * 24 * 60 * 60_000L
    }
}
