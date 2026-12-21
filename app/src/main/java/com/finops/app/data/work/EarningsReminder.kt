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
import com.finops.app.domain.model.EarningsTiming
import com.finops.app.domain.model.WatchedEarnings
import com.finops.app.domain.repository.EarningsReminderScheduler
import com.finops.app.domain.repository.SettingsRepository
import com.finops.app.domain.usecase.GetTodayEarningsUseCase
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Rappel quotidien le jour J (9 h, avant l'ouverture américaine) via WorkManager : survit aux redémarrages. */
@Singleton
class WorkManagerEarningsReminderScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: Clock,
) : EarningsReminderScheduler {

    override fun schedule() = enqueue(ExistingPeriodicWorkPolicy.UPDATE)

    override fun ensureScheduled() = enqueue(ExistingPeriodicWorkPolicy.KEEP)

    private fun enqueue(policy: ExistingPeriodicWorkPolicy) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(LEGACY_WORK_NAME)
        val request = PeriodicWorkRequestBuilder<EarningsReminderWorker>(1, TimeUnit.DAYS)
            .setInitialDelay(WorkSupport.delayUntil(LocalDateTime.now(clock), REMINDER_TIME).toMinutes(), TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        wm.enqueueUniquePeriodicWork(WORK_NAME, policy, request)
    }

    override suspend fun runNow(): String = WorkSupport.runNow(context, EarningsReminderWorker::class.java, TEST_WORK_NAME)

    override fun cancel() {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(WORK_NAME)
        wm.cancelUniqueWork(LEGACY_WORK_NAME)
    }

    private companion object {
        const val WORK_NAME = "earnings-reminder-day"
        /** Ancien rappel de la veille (18 h), retiré. */
        const val LEGACY_WORK_NAME = "earnings-reminder"
        const val TEST_WORK_NAME = "earnings-reminder-test"
        val REMINDER_TIME: LocalTime = LocalTime.of(9, 0)
    }
}

/** Notifie les publications de résultats du jour (une seule fois par jour). */
@HiltWorker
class EarningsReminderWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val getTodayEarnings: GetTodayEarningsUseCase,
    private val settings: SettingsRepository,
    private val clock: Clock,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Test manuel : ignore le réglage, la limite quotidienne et les nouvelles tentatives.
        val force = inputData.getBoolean(WorkSupport.KEY_FORCE, false)
        if (!force && !settings.observeSettings().first().notifyEarnings) return Result.success()
        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = LocalDate.now(clock).toString()
        if (!force && prefs.getString(KEY_LAST_RUN, null) == today) return Result.success()

        val found = runSuspendCatching { getTodayEarnings() }.getOrElse { e ->
            return when {
                force -> report("Échec du calendrier des résultats : ${e.message ?: e.javaClass.simpleName}")
                runAttemptCount < MAX_RETRIES -> Result.retry()
                else -> Result.success()
            }
        } ?: return report("Week-end : pas de rappel.")
        val (day, events) = found

        val notified = when {
            events.isNotEmpty() -> EarningsNotifications.show(applicationContext, day, events)
            force -> EarningsNotifications.showTest(applicationContext, day)
            else -> true
        }
        if (!force) prefs.edit().putString(KEY_LAST_RUN, today).apply()
        return report(
            when {
                !notified -> "Notifications désactivées pour FinOps dans les réglages du téléphone."
                events.isEmpty() -> "OK : aucune publication de la watchlist aujourd'hui (notification de test envoyée)."
                else -> "OK : ${events.size} publication(s) aujourd'hui, notification envoyée."
            },
        )
    }

    private companion object {
        const val PREFS = "earnings_reminder"
        const val KEY_LAST_RUN = "last_run_day"
        const val MAX_RETRIES = 3
    }
}

object EarningsNotifications {
    private val CHANNEL = NotificationChannelSpec(
        "earnings", "Publications de résultats", "Rappel le jour des résultats des actions de la watchlist",
    )
    private const val NOTIFICATION_ID = 1002
    private val DAY = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.FRANCE)

    /** false si les notifications sont bloquées. */
    fun show(context: Context, day: LocalDate, events: List<WatchedEarnings>): Boolean {
        val lines = events.map { e ->
            val timing = when (e.event.timing) {
                EarningsTiming.BEFORE_OPEN -> " · avant ouverture"
                EarningsTiming.AFTER_CLOSE -> " · après clôture"
                EarningsTiming.UNKNOWN -> ""
            }
            "${e.name}$timing"
        }
        val what = if (events.size == 1) "résultats de ${events.first().name}" else "${events.size} publications de résultats"
        val dayText = DAY.format(day)
        return AppNotifications.post(context, CHANNEL, NOTIFICATION_ID, "Aujourd'hui : $what", "$dayText : ${lines.joinToString(", ")}", lines, dayText)
    }

    fun showTest(context: Context, day: LocalDate): Boolean =
        AppNotifications.post(context, CHANNEL, NOTIFICATION_ID, "Test du rappel des résultats", "Aucune publication de la watchlist ${DAY.format(day)}")
}
