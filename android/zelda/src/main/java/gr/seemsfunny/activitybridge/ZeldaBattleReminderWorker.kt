package gr.seemsfunny.activitybridge

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

// Pending-battle reminders: the web game reports how many battles are owed
// (bridge "setBattleReminderCount:N"); while any remain, a notification
// repeats every 5 minutes. Prefs/work/channel names match the previous
// zelda.apk so an upgrade keeps the pending state.
class ZeldaBattleReminderWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {
    override fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pending = prefs.getInt(KEY_PENDING, 0)
        val generation = prefs.getInt(KEY_GENERATION, 0)
        if (pending <= 0) return Result.success()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                applicationContext, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return Result.success()
        val manager = NotificationManagerCompat.from(applicationContext)
        if (!manager.areNotificationsEnabled()) return Result.success()
        createChannel(applicationContext)

        val openGame = Intent(applicationContext, WebAppActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(WebAppActivity.EXTRA_APP, WebAppActivity.APP_ZELDA)
            putExtra(WebAppActivity.EXTRA_TARGET, "battle")
        }
        val tap = PendingIntent.getActivity(
            applicationContext, NOTIFICATION_ID, openGame,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val body = if (pending == 1) {
            "Έχεις μία εκκρεμή μάχη στη Hyrule. Πάτησε για να συνεχίσεις."
        } else {
            "Έχεις $pending εκκρεμείς μάχες στη Hyrule. Πάτησε για να συνεχίσεις."
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Zelda Traveler")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            return Result.success()
        }
        scheduleNext(applicationContext, generation)
        return Result.success()
    }

    companion object {
        private const val PREFS = "zelda-battle-reminders"
        private const val KEY_PENDING = "pending_count"
        private const val KEY_GENERATION = "generation"
        private const val WORK_NAME = "zelda-battle-reminder"
        private const val CHANNEL_ID = "zelda_battle_reminders"
        private const val NOTIFICATION_ID = 2805
        private val lock = Any()

        fun update(context: Context, pendingCount: Int) {
            val safeCount = pendingCount.coerceIn(0, 200)
            synchronized(lock) {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val oldCount = prefs.getInt(KEY_PENDING, 0)
                val generation = prefs.getInt(KEY_GENERATION, 0)
                val changed = safeCount != oldCount
                prefs.edit()
                    .putInt(KEY_PENDING, safeCount)
                    .putInt(KEY_GENERATION, if (changed) generation + 1 else generation)
                    .apply()
                val work = WorkManager.getInstance(context)
                if (safeCount == 0) {
                    work.cancelUniqueWork(WORK_NAME)
                    NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
                } else {
                    work.enqueueUniqueWork(
                        WORK_NAME,
                        if (changed) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                        reminderRequest()
                    )
                }
            }
        }

        private fun scheduleNext(context: Context, generation: Int) {
            synchronized(lock) {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                if (prefs.getInt(KEY_GENERATION, 0) != generation ||
                    prefs.getInt(KEY_PENDING, 0) <= 0
                ) return
                WorkManager.getInstance(context).enqueueUniqueWork(
                    WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, reminderRequest()
                )
            }
        }

        private fun reminderRequest() =
            OneTimeWorkRequestBuilder<ZeldaBattleReminderWorker>()
                .setInitialDelay(5, TimeUnit.MINUTES)
                .addTag(WORK_NAME)
                .build()

        private fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID, "Μάχες Zelda", NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "Υπενθυμίσεις για εκκρεμείς μάχες στο Zelda Traveler" }
                context.getSystemService(NotificationManager::class.java)
                    .createNotificationChannel(channel)
            }
        }
    }
}
