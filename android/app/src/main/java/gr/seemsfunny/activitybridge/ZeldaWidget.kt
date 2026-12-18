package gr.seemsfunny.activitybridge

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

// Home-screen widgets (small / medium / large): today's steps, daily goal,
// progress, chapter and area only. No PIN, heart rate, sleep or any other
// health data is shown or stored here. Tap opens Zelda Traveler directly.
// Battery: system periodic update every 30 minutes, plus refresh after the
// existing background sync and when the app resumes. No extra wakeups.
object ZeldaWidget {
    private const val PREFS = "activity-widget"
    private const val KEY_GOAL = "goal"
    private const val KEY_STEPS = "steps"
    private const val KEY_DATE = "date"
    private const val KEY_STATE = "state"
    private const val KEY_CHAPTER = "chapter"
    private const val KEY_AREA = "area"
    const val DEFAULT_GOAL = 10000L
    private const val STATE_OK = "ok"
    private const val STATE_NO_PERMISSION = "no_permission"
    private const val STATE_UNAVAILABLE = "unavailable"
    private const val STATE_ERROR = "error"

    enum class Size { SMALL, MEDIUM, LARGE }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun goal(context: Context): Long =
        prefs(context).getLong(KEY_GOAL, DEFAULT_GOAL).coerceIn(1000L, 50000L)

    // The Zelda web game can report its real adaptive daily goal, chapter and
    // area through the origin-scoped native bridge; until then the widget
    // uses DEFAULT_GOAL and hides chapter/area instead of guessing.
    fun saveGoal(context: Context, value: Long) {
        if (value !in 1000L..50000L) return
        prefs(context).edit().putLong(KEY_GOAL, value).apply()
        updateAll(context)
    }

    fun saveState(context: Context, goal: Long, chapter: String, area: String) {
        val editor = prefs(context).edit()
        if (goal in 1000L..50000L) editor.putLong(KEY_GOAL, goal)
        editor.putString(KEY_CHAPTER, chapter.take(40))
        editor.putString(KEY_AREA, area.take(60))
        editor.apply()
        updateAll(context)
    }

    fun isTransparent(context: Context, widgetId: Int): Boolean =
        prefs(context).getBoolean("transparent_$widgetId", false)

    fun setTransparent(context: Context, widgetId: Int, value: Boolean) {
        prefs(context).edit().putBoolean("transparent_$widgetId", value).apply()
    }

    fun clearWidget(context: Context, widgetId: Int) {
        prefs(context).edit().remove("transparent_$widgetId").apply()
    }

    private fun providers(): List<Pair<Class<out AppWidgetProvider>, Size>> = listOf(
        ZeldaWidgetSmallProvider::class.java to Size.SMALL,
        ZeldaWidgetMediumProvider::class.java to Size.MEDIUM,
        ZeldaWidgetLargeProvider::class.java to Size.LARGE
    )

    fun updateAll(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val targets = providers().flatMap { (cls, size) ->
            manager.getAppWidgetIds(ComponentName(context, cls)).map { it to size }
        }
        if (targets.isEmpty()) return
        CoroutineScope(Dispatchers.IO).launch {
            refresh(context)
            targets.forEach { (id, size) -> render(context, manager, id, size) }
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

    fun render(context: Context, manager: AppWidgetManager, widgetId: Int, size: Size) {
        val layout = when (size) {
            Size.SMALL -> R.layout.widget_zelda_small
            Size.MEDIUM -> R.layout.widget_zelda
            Size.LARGE -> R.layout.widget_zelda_large
        }
        val views = RemoteViews(context.packageName, layout)
        val transparent = isTransparent(context, widgetId)
        views.setInt(
            R.id.widget_root, "setBackgroundResource",
            if (transparent) R.drawable.widget_background_transparent
            else R.drawable.widget_background
        )
        // Parchment card: dark brown text. Transparent: white text; the
        // layouts carry a dark text shadow so it stays readable on any
        // wallpaper.
        val titleColor = if (transparent) Color.WHITE else Color.rgb(122, 82, 20)
        val mainColor = if (transparent) Color.WHITE else Color.rgb(59, 40, 18)
        val subColor = if (transparent) Color.rgb(240, 240, 240) else Color.rgb(101, 74, 38)
        views.setTextColor(R.id.widget_title, titleColor)
        views.setTextColor(R.id.widget_steps, mainColor)
        views.setTextColor(R.id.widget_goal, subColor)
        if (size != Size.SMALL) views.setTextColor(R.id.widget_chapter, subColor)
        if (size == Size.LARGE) views.setTextColor(R.id.widget_remaining, subColor)

        val today = LocalDate.now(ZoneId.of("Europe/Athens")).toString()
        val state = prefs(context).getString(KEY_STATE, STATE_ERROR) ?: STATE_ERROR
        val storedDate = prefs(context).getString(KEY_DATE, "") ?: ""
        val goal = goal(context)
        val chapter = prefs(context).getString(KEY_CHAPTER, "") ?: ""
        val area = prefs(context).getString(KEY_AREA, "") ?: ""
        val place = listOf(chapter, area).filter { it.isNotBlank() }.joinToString(" · ")
        if (size != Size.SMALL) {
            views.setTextViewText(
                R.id.widget_chapter,
                if (place.isBlank()) "Zelda Traveler" else place
            )
        }
        when {
            state == STATE_OK && storedDate == today -> {
                val steps = prefs(context).getLong(KEY_STEPS, 0L).coerceAtLeast(0L)
                val percent = if (goal > 0) ((steps * 100) / goal).coerceIn(0L, 100L) else 0L
                views.setTextViewText(R.id.widget_steps, format(steps) + " βήματα")
                views.setTextViewText(
                    R.id.widget_goal,
                    "Στόχος " + format(goal) + " · " + percent + "%"
                )
                views.setProgressBar(R.id.widget_progress, 100, percent.toInt(), false)
                if (size == Size.LARGE) {
                    val remaining = (goal - steps).coerceAtLeast(0L)
                    views.setTextViewText(
                        R.id.widget_remaining,
                        if (remaining == 0L) "Στόχος ημέρας ολοκληρώθηκε"
                        else "Μένουν " + format(remaining) + " βήματα"
                    )
                }
            }
            state == STATE_NO_PERMISSION -> {
                views.setTextViewText(R.id.widget_steps, "— βήματα")
                views.setTextViewText(
                    R.id.widget_goal,
                    "Χρειάζεται άδεια βημάτων στο Health Connect"
                )
                views.setProgressBar(R.id.widget_progress, 100, 0, false)
                if (size == Size.LARGE) {
                    views.setTextViewText(
                        R.id.widget_remaining,
                        "Πάτα για να ανοίξει το παιχνίδι"
                    )
                }
            }
            state == STATE_UNAVAILABLE -> {
                views.setTextViewText(R.id.widget_steps, "— βήματα")
                views.setTextViewText(R.id.widget_goal, "Health Connect μη διαθέσιμο")
                views.setProgressBar(R.id.widget_progress, 100, 0, false)
                if (size == Size.LARGE) {
                    views.setTextViewText(
                        R.id.widget_remaining,
                        "Πάτα για να ανοίξει το παιχνίδι"
                    )
                }
            }
            else -> {
                views.setTextViewText(R.id.widget_steps, "— βήματα")
                views.setTextViewText(R.id.widget_goal, "Στόχος " + format(goal))
                views.setProgressBar(R.id.widget_progress, 100, 0, false)
                if (size == Size.LARGE) {
                    views.setTextViewText(
                        R.id.widget_remaining,
                        "Πάτα για να ανοίξει το παιχνίδι"
                    )
                }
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

abstract class ZeldaWidgetProviderBase(private val size: ZeldaWidget.Size) :
    AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        // Render immediately with the last known values, then refresh steps
        // from Health Connect without blocking the launcher.
        appWidgetIds.forEach { ZeldaWidget.render(context, appWidgetManager, it, size) }
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ZeldaWidget.refresh(context)
                appWidgetIds.forEach {
                    ZeldaWidget.render(context, appWidgetManager, it, size)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        appWidgetIds.forEach { ZeldaWidget.clearWidget(context, it) }
    }
}

class ZeldaWidgetSmallProvider : ZeldaWidgetProviderBase(ZeldaWidget.Size.SMALL)
class ZeldaWidgetMediumProvider : ZeldaWidgetProviderBase(ZeldaWidget.Size.MEDIUM)
class ZeldaWidgetLargeProvider : ZeldaWidgetProviderBase(ZeldaWidget.Size.LARGE)

// Per-widget configuration: transparent background on/off, saved per widget id.
class ZeldaWidgetConfigActivity : ComponentActivity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(Activity.RESULT_CANCELED)
        widgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(Color.rgb(23, 18, 13))
        }
        root.addView(TextView(this).apply {
            text = "Zelda Traveler widget"
            textSize = 20f
            setTextColor(Color.rgb(243, 213, 138))
        })
        val transparentBox = CheckBox(this).apply {
            text = "Διάφανο φόντο"
            textSize = 16f
            setTextColor(Color.rgb(255, 247, 230))
            isChecked = ZeldaWidget.isTransparent(this@ZeldaWidgetConfigActivity, widgetId)
            minHeight = dp(56)
        }
        root.addView(transparentBox)
        root.addView(Button(this).apply {
            text = "Αποθήκευση"
            minHeight = dp(52)
            setOnClickListener {
                ZeldaWidget.setTransparent(
                    this@ZeldaWidgetConfigActivity, widgetId, transparentBox.isChecked
                )
                ZeldaWidget.updateAll(this@ZeldaWidgetConfigActivity)
                val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                setResult(Activity.RESULT_OK, result)
                finish()
            }
        })
        setContentView(root)
    }
}
