package gr.seemsfunny.activitybridge

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.work.WorkManager

// Battle reminder notifications were removed end-to-end. This one-time
// legacy cleanup cancels any reminder work/notification/channel left by
// an older version so an upgrade can never fire one again. Update
// notifications (AppUpdater) are separate and untouched.
object LegacyBattleReminderCleanup {
    fun run(context: Context) {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork("zelda-battle-reminder") }
        runCatching { NotificationManagerCompat.from(context).cancel(2805) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)
                    .deleteNotificationChannel("zelda_battle_reminders")
            }
        }
        runCatching {
            context.getSharedPreferences("zelda-battle-reminders", Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
        runCatching {
            context.getSharedPreferences("zelda-battle-notifications", Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
    }
}
