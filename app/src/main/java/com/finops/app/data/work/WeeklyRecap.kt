package com.finops.app.data.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.finops.app.common.runSuspendCatching
import com.finops.app.data.work.WorkSupport.report
import com.finops.app.domain.calculator.Performance
import com.finops.app.domain.repository.PortfolioRepository
import com.finops.app.domain.repository.SettingsRepository
import com.finops.app.domain.repository.WeeklyRecapScheduler
import com.finops.app.domain.usecase.GetWeeklyRecapUseCase
import com.finops.app.domain.usecase.WeeklyRecap
import com.finops.app.ui.common.MoneyDisplay
import com.finops.app.ui.common.formatSignedPercent
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.IsoFields
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Récap chaque samedi à 10 h (semaine boursière close). */
@Singleton
class WorkManagerWeeklyRecapScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: Clock,
) : WeeklyRecapScheduler {

    override fun schedule() = enqueue(ExistingPeriodicWorkPolicy.UPDATE)

    override fun ensureScheduled() = enqueue(ExistingPeriodicWorkPolicy.KEEP)

    private fun enqueue(policy: ExistingPeriodicWorkPolicy) {
        val delay = WorkSupport.delayUntil(LocalDateTime.now(clock), RECAP_TIME, RECAP_DAY)
        val request = PeriodicWorkRequestBuilder<WeeklyRecapWorker>(7, TimeUnit.DAYS)
            .setInitialDelay(delay.toMinutes(), TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, policy, request)
    }

    override fun cancel() {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    override suspend fun runNow(): String = WorkSupport.runNow(context, WeeklyRecapWorker::class.java, TEST_WORK_NAME)

    private companion object {
        const val WORK_NAME = "weekly-recap"
        const val TEST_WORK_NAME = "weekly-recap-test"
        val RECAP_DAY: DayOfWeek = DayOfWeek.SATURDAY
        val RECAP_TIME: LocalTime = LocalTime.of(10, 0)
    }
}

/** Notifie la performance de la semaine écoulée (une seule fois par semaine). */
@HiltWorker
class WeeklyRecapWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val getWeeklyRecap: GetWeeklyRecapUseCase,
    private val settings: SettingsRepository,
    private val portfolios: PortfolioRepository,
    private val clock: Clock,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val force = inputData.getBoolean(WorkSupport.KEY_FORCE, false)
        val s = settings.observeSettings().first()
        if (!force && !s.notifyWeeklyRecap) return Result.success()
        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = LocalDate.now(clock)
        val week = "${today.get(IsoFields.WEEK_BASED_YEAR)}-W${today.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)}"
        if (!force && prefs.getString(KEY_LAST_WEEK, null) == week) return Result.success()

        val recap = runSuspendCatching { getWeeklyRecap() }.getOrElse { e ->
            return when {
                force -> report("Échec du calcul : ${e.message ?: e.javaClass.simpleName}")
                runAttemptCount < MAX_RETRIES -> Result.retry()
                else -> Result.success()
            }
        }
        val total = recap.total
        if (total == null) {
            if (!force) prefs.edit().putString(KEY_LAST_WEEK, week).apply()
            return report("Aucune position à récapituler.")
        }
        val money = MoneyDisplay(s.displayCurrency, portfolios.observeUsdToEur().first())
        val notified = WeeklyRecapNotifications.show(applicationContext, recap, total, money)
        if (!force) prefs.edit().putString(KEY_LAST_WEEK, week).apply()
        return report(
            if (notified) "OK : récap envoyé (${total.percent.formatSignedPercent()} sur 7 jours)."
            else "Notifications désactivées pour FinOps dans les réglages du téléphone.",
        )
    }

    private companion object {
        const val PREFS = "weekly_recap"
        const val KEY_LAST_WEEK = "last_week"
        const val MAX_RETRIES = 3
    }
}

object WeeklyRecapNotifications {
    private val CHANNEL = NotificationChannelSpec(
        "weekly_recap", "Récap hebdomadaire", "Performance de la semaine écoulée et plus-value globale de vos portefeuilles",
    )
    private const val NOTIFICATION_ID = 2001

    fun show(context: Context, recap: WeeklyRecap, total: Performance, money: MoneyDisplay): Boolean {
        fun line(p: Performance) = "${p.percent.formatSignedPercent()} (${money.formatSigned(p.absolute, "EUR")})"
        val value = recap.totalValueEur?.let { " · ${money.format(it, "EUR", 0)}" }.orEmpty()
        val overall = recap.overall?.let { " · global ${line(it)}" }.orEmpty()
        // Dépliée, l'en-tête est tronqué : la plus-value globale du patrimoine ouvre le détail.
        val lines = listOfNotNull(recap.overall?.let { "Global : ${line(it)}" }) + recap.portfolios.map { r ->
            "${r.name} : ${line(r.week)}" + r.overall?.let { " · global ${it.percent.formatSignedPercent()}" }.orEmpty()
        }
        return AppNotifications.post(
            context, CHANNEL, NOTIFICATION_ID,
            title = "Semaine : ${line(total)}",
            text = "Patrimoine$value$overall",
            lines = lines,
            summary = "Patrimoine$value",
        )
    }
}
