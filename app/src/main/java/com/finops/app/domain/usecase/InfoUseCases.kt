package com.finops.app.domain.usecase

import com.finops.app.domain.model.AssetType
import com.finops.app.domain.model.NewsArticle
import com.finops.app.domain.model.WatchedEarnings
import com.finops.app.domain.model.YahooSymbols
import com.finops.app.domain.repository.EarningsReminderScheduler
import com.finops.app.domain.repository.EarningsRepository
import com.finops.app.domain.repository.NewsRepository
import com.finops.app.domain.repository.SettingsRepository
import com.finops.app.domain.repository.WatchlistRepository
import com.finops.app.domain.repository.WeeklyRecapScheduler
import kotlinx.coroutines.flow.first
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import javax.inject.Inject

/** [trackedCount] = actions suivies dont la place est gérée (0 : rien à chercher). */
data class WatchlistEarnings(val trackedCount: Int, val events: List<WatchedEarnings>)

class GetMarketNewsUseCase @Inject constructor(private val repository: NewsRepository) {
    suspend operator fun invoke(): List<NewsArticle> = repository.marketNews()
}

/** Publications de résultats des actions de la watchlist entre deux dates, triées par date. */
class GetWatchlistEarningsUseCase @Inject constructor(
    private val watchlist: WatchlistRepository,
    private val earnings: EarningsRepository,
    private val clock: Clock,
) {
    /** Par défaut : de [PAST_DAYS] jours avant aujourd'hui (résultats publiés) à [AHEAD_DAYS] jours après. */
    suspend operator fun invoke(
        from: LocalDate = LocalDate.now(clock).minusDays(PAST_DAYS),
        to: LocalDate = LocalDate.now(clock).plusDays(AHEAD_DAYS),
        force: Boolean = false,
    ): WatchlistEarnings {
        val tracked = watchlist.getWatchlist()
            .filter { it.type != AssetType.ETF && YahooSymbols.toYahoo(it.symbol) != null }
            .associateBy { it.symbol }
        if (tracked.isEmpty()) return WatchlistEarnings(0, emptyList())
        val events = earnings.calendar(tracked.keys.toList(), from, to, force)
            .flatMap { (symbol, events) ->
                val item = tracked[symbol] ?: return@flatMap emptyList()
                events.map { WatchedEarnings(symbol, item.name, item.currency, it) }
            }
            .sortedWith(compareBy({ it.event.date }, { it.event.timing }, { it.name }))
        return WatchlistEarnings(tracked.size, events)
    }

    companion object {
        const val PAST_DAYS = 14L
        const val AHEAD_DAYS = 30L
    }
}

/** Publications du jour, pour le rappel du jour J (null le week-end). */
class GetTodayEarningsUseCase @Inject constructor(
    private val getWatchlistEarnings: GetWatchlistEarningsUseCase,
    private val clock: Clock,
) {
    suspend operator fun invoke(): Pair<LocalDate, List<WatchedEarnings>>? {
        val today = LocalDate.now(clock)
        if (today.dayOfWeek == DayOfWeek.SATURDAY || today.dayOfWeek == DayOfWeek.SUNDAY) return null
        return today to getWatchlistEarnings(today, today).events
    }
}

/** Active ou coupe le rappel des résultats (préférence + tâche de fond). */
class SetEarningsNotificationsUseCase @Inject constructor(
    private val settings: SettingsRepository,
    private val scheduler: EarningsReminderScheduler,
) {
    suspend operator fun invoke(enabled: Boolean) {
        settings.update { it.copy(notifyEarnings = enabled) }
        if (enabled) scheduler.schedule() else scheduler.cancel()
    }
}

/** Au démarrage : reprogramme les notifications activées (perdues après réinstallation, restauration…). */
class EnsureRemindersUseCase @Inject constructor(
    private val settings: SettingsRepository,
    private val earnings: EarningsReminderScheduler,
    private val weekly: WeeklyRecapScheduler,
) {
    suspend operator fun invoke() {
        val s = settings.observeSettings().first()
        if (s.notifyEarnings) earnings.ensureScheduled()
        if (s.notifyWeeklyRecap) weekly.ensureScheduled()
    }
}

/** Active ou coupe le récap hebdomadaire (préférence + tâche de fond). */
class SetWeeklyRecapNotificationsUseCase @Inject constructor(
    private val settings: SettingsRepository,
    private val scheduler: WeeklyRecapScheduler,
) {
    suspend operator fun invoke(enabled: Boolean) {
        settings.update { it.copy(notifyWeeklyRecap = enabled) }
        if (enabled) scheduler.schedule() else scheduler.cancel()
    }
}

class TestWeeklyRecapUseCase @Inject constructor(private val scheduler: WeeklyRecapScheduler) {
    suspend operator fun invoke(): String = scheduler.runNow()
}

/** Lance le rappel immédiatement et renvoie un compte-rendu lisible. */
class TestEarningsReminderUseCase @Inject constructor(private val scheduler: EarningsReminderScheduler) {
    suspend operator fun invoke(): String = scheduler.runNow()
}
