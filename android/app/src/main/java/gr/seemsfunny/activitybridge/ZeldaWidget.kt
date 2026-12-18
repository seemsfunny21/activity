package gr.seemsfunny.activitybridge

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

// Home-screen widget: today's steps, daily goal and progress only.
// No PIN, heart rate, sleep or any other health data is shown or stored here.
// Tap opens Zelda Traveler directly in the native WebView.
object ZeldaWidget {
    private const val PREFS = "activity-widget"
    private const val KEY_GOAL = "goal"
    private const val KEY_STEPS = "steps"
    private const val KEY_DATE = "date"
    private const val KEY_STATE = "state"
    const val DEFAULT_GOAL = 10000L
    private const val STATE_OK = "ok"
    private const val STATE_NO_PERMISSION = "no_permission"
    private const val STATE_UNAVAILABLE = "unavailable"
    private const val STATE_ERROR = "error"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun goal(context: Context): Long =
        prefs(context).getLong(KEY_GOAL, DEFAULT_GOAL).coerceIn(1000L, 50000L)

    // The Zelda web game can report its real adaptive daily goal through the
    // origin-scoped native bridge; until then the widget uses DEFAULT_GOAL.
    fun saveGoal(context: Context, value: Long) {
        if (value !in 1000L..50000L) return
        prefs(context).edit().putLong(KEY_GOAL, value).apply()
        updateAll(context)
    }

    fun updateAll(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(
            ComponentName(context, ZeldaWidgetProvider::class.java)
        )
        if (ids.isEmpty()) return
        CoroutineScope(Dispatchers.IO).launch {
            refresh(context)
            ids.forEach { render(context, manager, it) }
        }
    }

    suspend fun refresh(context: Context) {
        val today = LocalDate.now(ZoneId.of("Europe/Athens")).toString()
        try {
            if (HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) {
                store(context, STATE_UNAVAILABLE, today, null)
                return
            }
            val hc = HealthConnectClient.getOrCreate(context)
            val granted = hc.permissionController.getGrantedPermissions()
            if (HealthPermission.getReadPermission(StepsRecord::class) !in granted) {
                store(context, STATE_NO_PERMISSION, today, null)
                return
            }
            val daily = HealthReader.dailySteps(hc, 1)
            val row = if (daily.length() > 0) daily.optJSONObject(daily.length() - 1) else null
            val steps = row?.optLong("steps")?.coerceIn(0L, 100000L) ?: 0L
            store(context, STATE_OK, today, steps)
        } catch (_: SecurityException) {
            store(context, STATE_NO_PERMISSION, today, null)
        } catch (_: Exception) {
            store(context, STATE_ERROR, today, null)
        }
    }

    private fun store(context: Context, state: String, date: String, steps: Long?) {
        val editor = prefs(context).edit()
            .putString(KEY_STATE, state)
            .putString(KEY_DATE, date)
        if (steps != null) editor.putLong(KEY_STEPS, steps)
        editor.apply()
    }

    private fun format(value: Long): String =
        String.format(Locale("el", "GR"), "%,d", value)

    fun render(context: Context, manager: AppWidgetManager, widgetId: Int) {
        val views = RemoteViews(context.packageName, R.layout.widget_zelda)
        val today = LocalDate.now(ZoneId.of("Europe/Athens")).toString()
        val state = prefs(context).getString(KEY_STATE, STATE_ERROR) ?: STATE_ERROR
        val storedDate = prefs(context).getString(KEY_DATE, "") ?: ""
        val goal = goal(context)
        when {
            state == STATE_OK && storedDate == today -> {
                val steps = prefs(context).getLong(KEY_STEPS, 0L).coerceAtLeast(0L)
                val percent = if (goal > 0) ((steps * 100) / goal).coerceIn(0L, 100L) else 0L
                views.setTextViewText(R.id.widget_steps, format(steps) + " βήματα")
                views.setTextViewText(
                    R.id.widget_goal,
                    "Στόχος ημέρας " + format(goal) + " · " + percent + "%"
                )
                views.setProgressBar(R.id.widget_progress, 100, percent.toInt(), false)
            }
            state == STATE_NO_PERMISSION -> {
                views.setTextViewText(R.id.widget_steps, "— βήματα")
                views.setTextViewText(
                    R.id.widget_goal,
                    "Χρειάζεται άδεια βημάτων στο Health Connect"
                )
                views.setProgressBar(R.id.widget_progress, 100, 0, false)
            }
            state == STATE_UNAVAILABLE -> {
                views.setTextViewText(R.id.widget_steps, "— βήματα")
                views.setTextViewText(R.id.widget_goal, "Health Connect μη διαθέσιμο")
                views.setProgressBar(R.id.widget_progress, 100, 0, false)
            }
            else -> {
                views.setTextViewText(R.id.widget_steps, "— βήματα")
                views.setTextViewText(
                    R.id.widget_goal,
                    "Στόχος ημέρας " + format(goal)
                )
                views.setProgressBar(R.id.widget_progress, 100, 0, false)
            }
        }
        val openZelda = Intent(context, WebAppActivity::class.java)
            .putExtra(WebAppActivity.EXTRA_APP, WebAppActivity.APP_ZELDA)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(
            context,
            widgetId,
            openZelda,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_root, pending)
        manager.updateAppWidget(widgetId, views)
    }
}

class ZeldaWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        // Render immediately with the last known values, then refresh steps
        // from Health Connect without blocking the launcher.
        appWidgetIds.forEach { ZeldaWidget.render(context, appWidgetManager, it) }
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ZeldaWidget.refresh(context)
                appWidgetIds.forEach { ZeldaWidget.render(context, appWidgetManager, it) }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
