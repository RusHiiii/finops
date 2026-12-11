package com.finops.app.data.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.finops.app.MainActivity
import com.finops.app.R
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

/** Canal de notification de l'app. */
class NotificationChannelSpec(val id: String, val name: String, val description: String)

object AppNotifications {
    /** false si les notifications sont bloquées (autorisation, app ou canal désactivés). */
    fun post(
        context: Context,
        channel: NotificationChannelSpec,
        id: Int,
        title: String,
        text: String,
        lines: List<String> = emptyList(),
        summary: String? = null,
    ): Boolean {
        val manager = NotificationManagerCompat.from(context)
        ensureChannel(context, channel)
        val channelBlocked = manager.getNotificationChannel(channel.id)?.importance == NotificationManager.IMPORTANCE_NONE
        if (!manager.areNotificationsEnabled() || channelBlocked) return false
        val intent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(title)
            .setContentText(text)
            .apply {
                if (lines.isNotEmpty()) setStyle(NotificationCompat.InboxStyle().setSummaryText(summary).also { s -> lines.forEach(s::addLine) })
            }
            .setContentIntent(intent)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(id, notification)
        } catch (e: SecurityException) {
            return false // autorisation retirée entre-temps
        }
        return true
    }

    private fun ensureChannel(context: Context, spec: NotificationChannelSpec) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(spec.id) == null) {
            manager.createNotificationChannel(
                NotificationChannel(spec.id, spec.name, NotificationManager.IMPORTANCE_DEFAULT).apply { description = spec.description }
            )
        }
    }
}

object WorkSupport {
    const val KEY_FORCE = "force"
    const val KEY_REPORT = "report"
    private const val TEST_TIMEOUT_MS = 60_000L

    fun report(text: String) = androidx.work.ListenableWorker.Result.success(workDataOf(KEY_REPORT to text))

    /** Délai jusqu'à la prochaine occurrence de [time] (le jour [day] si précisé). */
    fun delayUntil(now: LocalDateTime, time: LocalTime, day: DayOfWeek? = null): Duration {
        var next = now.toLocalDate().let { d -> day?.let { d.with(TemporalAdjusters.nextOrSame(it)) } ?: d }.atTime(time)
        if (!next.isAfter(now)) next = if (day != null) next.plusWeeks(1) else next.plusDays(1)
        return Duration.between(now, next)
    }

    /**
     * Exécute [worker] tout de suite en mode test (via WorkManager, pour tester aussi l'injection Hilt)
     * et renvoie son compte-rendu.
     */
    suspend fun runNow(context: Context, worker: Class<out CoroutineWorker>, name: String): String {
        val request = OneTimeWorkRequest.Builder(worker)
            .setInputData(workDataOf(KEY_FORCE to true))
            .build()
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
        val info = withTimeoutOrNull(TEST_TIMEOUT_MS) {
            wm.getWorkInfoByIdFlow(request.id).first { it?.state?.isFinished == true }
        } ?: return "Le test ne s'est pas exécuté en ${TEST_TIMEOUT_MS / 1000} s (tâche de fond bloquée par le téléphone ?)."
        return info.outputData.getString(KEY_REPORT) ?: "Le worker n'a pas pu démarrer (${info.state})."
    }
}
