package gr.seemsfunny.activitybridge

import gr.seemsfunny.zelda.R

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.os.Bundle
import android.view.View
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
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.hypot

// Home-screen widgets (carried over unchanged in appearance and
// behaviour from the previous zelda.apk; same provider class names,
// prefs and keys, so placed widgets survive the upgrade):
//  1x4 steps/goal, 2x4 steps + extra-step bonuses, 4x4 steps + fog map,
//  4x4 steps + map + active battle (or Chronicle excerpt when no battle).
// Only steps/goal/progress/chapter/area/map/battle/chronicle are shown.
// No PIN, token, heart rate, sleep or other sensitive data is stored here.
// Battery: hourly system update, refresh after existing background sync,
// when the app opens, and only on explicit tap of the small refresh button.
object ZeldaWidget {
    const val ACTION_REFRESH = "gr.seemsfunny.activitybridge.WIDGET_REFRESH"
    private const val PREFS = "activity-widget"
    private const val KEY_GOAL = "goal"
    private const val KEY_STEPS = "steps"
    private const val KEY_DATE = "date"
    private const val KEY_STATE = "state"
    private const val KEY_CHAPTER = "chapter"
    private const val KEY_AREA = "area"
    private const val KEY_PLAYER = "player"
    private const val KEY_BONUS_CLAIMED = "bonus_claimed"
    private const val KEY_MAP_WORLD = "map_world"
    private const val KEY_MAP_X = "map_x"
    private const val KEY_MAP_Y = "map_y"
    private const val KEY_VISITED = "visited"
    private const val KEY_BATTLE_ACTIVE = "battle_active"
    private const val KEY_BATTLE_ENEMY = "battle_enemy"
    private const val KEY_BATTLE_CHANCE = "battle_chance"
    private const val KEY_BATTLE_TARGET = "battle_target"
    private const val KEY_CHRONICLE_TITLE = "chronicle_title"
    private const val KEY_CHRONICLE_EXCERPT = "chronicle_excerpt"
    const val DEFAULT_GOAL = 10000L
    private const val STATE_OK = "ok"
    private const val STATE_NO_PERMISSION = "no_permission"
    private const val STATE_UNAVAILABLE = "unavailable"
    private const val STATE_ERROR = "error"
    private val BONUS_THRESHOLDS = listOf(500L, 1000L, 1500L, 2000L)

    enum class Size { SMALL, MEDIUM, LARGE, BATTLE }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun goal(context: Context): Long =
        prefs(context).getLong(KEY_GOAL, DEFAULT_GOAL).coerceIn(1000L, 50000L)

    fun saveGoal(context: Context, value: Long) {
        if (value !in 1000L..50000L) return
        prefs(context).edit().putLong(KEY_GOAL, value).apply()
        updateAll(context)
    }

    // Legacy bridge: saveWidgetState:<goal>:<chapter>:<area>
    fun saveState(context: Context, goal: Long, chapter: String, area: String) {
        val editor = prefs(context).edit()
        if (goal in 1000L..50000L) editor.putLong(KEY_GOAL, goal)
        editor.putString(KEY_CHAPTER, chapter.take(60))
        editor.putString(KEY_AREA, area.take(80))
        editor.apply()
        updateAll(context)
    }

    // Current bridge: saveWidgetState:{json}. Unknown/missing fields keep a
    // clean fallback instead of guessed map, battle or chronicle content.
    fun saveStateJson(context: Context, raw: String) {
        val json = try { JSONObject(raw) } catch (_: Exception) { return }
        val editor = prefs(context).edit()
        val player = json.optString("playerId").take(80)
        if (player.isNotBlank() && player != prefs(context).getString(KEY_PLAYER, "")) {
            // Account switch: never show the previous player's map/battle/story.
            listOf(
                KEY_CHAPTER, KEY_AREA, KEY_BONUS_CLAIMED, KEY_MAP_WORLD,
                KEY_VISITED, KEY_BATTLE_ENEMY, KEY_BATTLE_TARGET,
                KEY_CHRONICLE_TITLE, KEY_CHRONICLE_EXCERPT
            ).forEach { editor.remove(it) }
            editor.remove(KEY_MAP_X).remove(KEY_MAP_Y)
                .putBoolean(KEY_BATTLE_ACTIVE, false)
                .putInt(KEY_BATTLE_CHANCE, -1)
                .putString(KEY_PLAYER, player)
        }
        val goal = json.optLong("dailyGoalSteps", json.optLong("goal", 0L))
        if (goal in 1000L..50000L) editor.putLong(KEY_GOAL, goal)
        val chapterRaw = json.opt("chapter")
        val chapter = when (chapterRaw) {
            is Number -> "Κεφάλαιο " + chapterRaw.toInt().coerceIn(1, 14)
            else -> json.optString("chapter").take(60)
        }
        if (chapter.isNotBlank()) editor.putString(KEY_CHAPTER, chapter)
        val region = json.optString("region", json.optString("area")).take(80)
        if (region.isNotBlank()) editor.putString(KEY_AREA, region)
        val section = json.optString("section").take(40)
        if (section.isNotBlank() && chapter.isNotBlank()) {
            editor.putString(KEY_CHAPTER, "$chapter · $section")
        }
        json.optJSONArray("bonusClaimed")?.let { array ->
            val claimed = (0 until array.length())
                .map { array.optLong(it) }
                .filter { it in BONUS_THRESHOLDS }
                .distinct().sorted()
            editor.putString(KEY_BONUS_CLAIMED, claimed.joinToString(","))
        }
        val world = json.optString("mapWorld").lowercase(Locale.ROOT)
        if (world == "dark" || world == "light") editor.putString(KEY_MAP_WORLD, world)
        if (json.has("mapX") && json.has("mapY")) {
            editor.putFloat(KEY_MAP_X, json.optDouble("mapX", -1.0).toFloat().coerceIn(0f, 100f))
            editor.putFloat(KEY_MAP_Y, json.optDouble("mapY", -1.0).toFloat().coerceIn(0f, 100f))
        }
        json.optJSONArray("visited")?.let { array ->
            val visited = (0 until array.length())
                .map { array.optString(it).take(80) }
                .filter { it.isNotBlank() }.distinct().take(80)
            editor.putString(KEY_VISITED, visited.joinToString("\n"))
        }
        if (json.has("battleActive")) {
            editor.putBoolean(KEY_BATTLE_ACTIVE, json.optBoolean("battleActive", false))
        }
        if (json.has("battleEnemy")) {
            editor.putString(KEY_BATTLE_ENEMY, json.optString("battleEnemy").take(80))
        }
        if (json.has("battleChance")) {
            editor.putInt(KEY_BATTLE_CHANCE, json.optInt("battleChance", -1).coerceIn(-1, 100))
        }
        val battleTarget = json.optString("battleTarget").lowercase(Locale.ROOT)
        if (battleTarget in setOf("chronicle", "missions", "map")) {
            editor.putString(KEY_BATTLE_TARGET, battleTarget)
        }
        if (json.has("chronicleTitle")) {
            editor.putString(KEY_CHRONICLE_TITLE, json.optString("chronicleTitle").take(100))
        }
        if (json.has("chronicleExcerpt")) {
            editor.putString(KEY_CHRONICLE_EXCERPT, json.optString("chronicleExcerpt").take(240))
        }
        editor.apply()
        updateAll(context)
    }

    // Logout / account switch: remove every player-specific value so the
    // home screen never keeps the previous player's goal, map, battle or
    // Chronicle. Device steps/date/state and the per-widget transparent
    // option stay, so appearance and battery behaviour are unchanged.
    fun clearState(context: Context) {
        val editor = prefs(context).edit()
        listOf(
            KEY_PLAYER, KEY_GOAL, KEY_CHAPTER, KEY_AREA, KEY_BONUS_CLAIMED,
            KEY_MAP_WORLD, KEY_MAP_X, KEY_MAP_Y, KEY_VISITED,
            KEY_BATTLE_ACTIVE, KEY_BATTLE_ENEMY, KEY_BATTLE_CHANCE,
            KEY_BATTLE_TARGET, KEY_CHRONICLE_TITLE, KEY_CHRONICLE_EXCERPT
        ).forEach { editor.remove(it) }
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
        ZeldaWidgetLargeProvider::class.java to Size.LARGE,
        ZeldaWidgetBattleProvider::class.java to Size.BATTLE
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

    private fun areaPoint(area: String): Pair<Float, Float>? = when {
        area.contains("Link's House", true) -> 46f to 67f
        area.contains("Hyrule Castle", true) -> 51f to 49f
        area.contains("Sanctuary", true) -> 46f to 30f
        area.contains("Kakariko", true) -> 22f to 47f
        area.contains("Eastern", true) -> 77f to 51f
        area.contains("Desert", true) -> 17f to 77f
        area.contains("Death Mountain", true) -> 72f to 18f
        area.contains("Lost Woods", true) || area.contains("Skull Woods", true) -> 25f to 28f
        area.contains("Lake Hylia", true) || area.contains("Ice Palace", true) -> 77f to 80f
        area.contains("Palace of Darkness", true) -> 77f to 55f
        area.contains("Swamp", true) -> 43f to 77f
        area.contains("Village of Outcasts", true) || area.contains("Thieves", true) -> 20f to 53f
        area.contains("Misery Mire", true) -> 18f to 78f
        area.contains("Turtle Rock", true) -> 78f to 17f
        area.contains("Ganon", true) -> 53f to 12f
        area.contains("Pyramid", true) || area.contains("Dark World", true) -> 50f to 53f
        area.contains("Zora", true) -> 82f to 25f
        area.contains("Magic Shop", true) -> 62f to 38f
        area.contains("Haunted Grove", true) -> 28f to 62f
        area.contains("Graveyard", true) -> 58f to 32f
        else -> null
    }

    // Static fog-map image rendered once per widget update (hourly/manual),
    // never continuously. Visited/current points clear small fog circles;
    // everywhere else stays solid black, matching the in-game fog rule.
    private fun mapBitmap(context: Context, area: String): Bitmap {
        val width = 640
        val height = 460
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val dark = prefs(context).getString(KEY_MAP_WORLD, "") == "dark" ||
            listOf("Dark World", "Palace of Darkness", "Swamp Palace", "Skull Woods",
                "Village of Outcasts", "Ice Palace", "Misery Mire", "Turtle Rock",
                "Ganon", "Pyramid").any { area.contains(it, true) }
        canvas.drawColor(if (dark) Color.rgb(38, 30, 48) else Color.rgb(238, 220, 175))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        // Stylised terrain: mountains, forest, water and paths. This is a
        // widget summary, not a replacement for the real in-game ALttP map.
        paint.color = if (dark) Color.rgb(74, 58, 92) else Color.rgb(198, 169, 105)
        canvas.drawRect(0f, 0f, width.toFloat(), 105f, paint)
        paint.color = if (dark) Color.rgb(44, 82, 70) else Color.rgb(105, 145, 82)
        canvas.drawCircle(145f, 150f, 105f, paint)
        canvas.drawCircle(505f, 365f, 105f, paint)
        paint.color = if (dark) Color.rgb(48, 76, 112) else Color.rgb(92, 154, 168)
        canvas.drawOval(RectF(430f, 300f, 625f, 445f), paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 13f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = if (dark) Color.rgb(150, 122, 82) else Color.rgb(176, 132, 72)
        val path = Path().apply {
            moveTo(95f, 390f); cubicTo(210f, 300f, 250f, 285f, 325f, 230f)
            cubicTo(410f, 170f, 470f, 150f, 545f, 75f)
        }
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        paint.color = if (dark) Color.rgb(92, 74, 116) else Color.rgb(145, 116, 78)
        listOf(390f, 455f, 520f).forEach { x ->
            val mountain = Path().apply {
                moveTo(x, 105f); lineTo(x + 42f, 28f); lineTo(x + 84f, 105f); close()
            }
            canvas.drawPath(mountain, paint)
        }

        val visited = (prefs(context).getString(KEY_VISITED, "") ?: "")
            .lines().mapNotNull { areaPoint(it) }
        val storedX = prefs(context).getFloat(KEY_MAP_X, -1f)
        val storedY = prefs(context).getFloat(KEY_MAP_Y, -1f)
        val current = if (storedX in 0f..100f && storedY in 0f..100f) {
            storedX to storedY
        } else areaPoint(area)
        val clearPoints = (visited + listOfNotNull(current)).distinct()
        if (clearPoints.isEmpty()) {
            canvas.drawColor(Color.BLACK)
            paint.color = Color.rgb(243, 213, 138)
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 30f
            canvas.drawText("Ο χάρτης θα εμφανιστεί", width / 2f, height / 2f - 18f, paint)
            canvas.drawText("μετά το άνοιγμα του παιχνιδιού", width / 2f, height / 2f + 24f, paint)
            return bitmap
        }
        val fog = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val fogCanvas = Canvas(fog)
        fogCanvas.drawColor(Color.BLACK)
        val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        clearPoints.forEach { (x, y) ->
            fogCanvas.drawCircle(x / 100f * width, y / 100f * height, 58f, clearPaint)
        }
        canvas.drawBitmap(fog, 0f, 0f, null)
        fog.recycle()
        if (current != null) {
            val cx = current.first / 100f * width
            val cy = current.second / 100f * height
            paint.color = Color.rgb(31, 122, 114)
            canvas.drawCircle(cx, cy, 17f, paint)
            paint.color = Color.rgb(255, 215, 92)
            canvas.drawCircle(cx, cy, 10f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 4f
            paint.color = Color.WHITE
            canvas.drawCircle(cx, cy, 17f, paint)
        }
        return bitmap
    }

    fun render(context: Context, manager: AppWidgetManager, widgetId: Int, size: Size) {
        val layout = when (size) {
            Size.SMALL -> R.layout.widget_zelda_small
            Size.MEDIUM -> R.layout.widget_zelda
            Size.LARGE -> R.layout.widget_zelda_large
            Size.BATTLE -> R.layout.widget_zelda_battle
        }
        val views = RemoteViews(context.packageName, layout)
        val transparent = isTransparent(context, widgetId)
        views.setInt(
            R.id.widget_root, "setBackgroundResource",
            if (transparent) R.drawable.widget_background_transparent
            else R.drawable.widget_background
        )
        val titleColor = if (transparent) Color.WHITE else Color.rgb(122, 82, 20)
        val mainColor = if (transparent) Color.WHITE else Color.rgb(59, 40, 18)
        val subColor = if (transparent) Color.rgb(240, 240, 240) else Color.rgb(101, 74, 38)
        views.setTextColor(R.id.widget_title, titleColor)
        views.setTextColor(R.id.widget_refresh, titleColor)
        views.setTextColor(R.id.widget_steps, mainColor)
        views.setTextColor(R.id.widget_goal, subColor)
        if (size != Size.SMALL) {
            views.setTextColor(R.id.widget_chapter, subColor)
            views.setTextColor(R.id.widget_detail, subColor)
        }
        if (size == Size.BATTLE) views.setTextColor(R.id.widget_detail_title, titleColor)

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

        var steps: Long? = null
        when {
            state == STATE_OK && storedDate == today -> {
                steps = prefs(context).getLong(KEY_STEPS, 0L).coerceAtLeast(0L)
                val percent = if (goal > 0) ((steps * 100) / goal).coerceIn(0L, 100L) else 0L
                views.setTextViewText(R.id.widget_steps, format(steps) + " βήματα")
                views.setTextViewText(R.id.widget_goal, "Στόχος " + format(goal) + " · " + percent + "%")
                views.setProgressBar(R.id.widget_progress, 100, percent.toInt(), false)
            }
            state == STATE_NO_PERMISSION -> {
                views.setTextViewText(R.id.widget_steps, "— βήματα")
                views.setTextViewText(R.id.widget_goal, "Χρειάζεται άδεια βημάτων")
                views.setProgressBar(R.id.widget_progress, 100, 0, false)
            }
            state == STATE_UNAVAILABLE -> {
                views.setTextViewText(R.id.widget_steps, "— βήματα")
                views.setTextViewText(R.id.widget_goal, "Health Connect μη διαθέσιμο")
                views.setProgressBar(R.id.widget_progress, 100, 0, false)
            }
            else -> {
                views.setTextViewText(R.id.widget_steps, "— βήματα")
                views.setTextViewText(R.id.widget_goal, "Στόχος " + format(goal))
                views.setProgressBar(R.id.widget_progress, 100, 0, false)
            }
        }

        if (size == Size.MEDIUM) {
            val extra = if (steps == null) null else (steps - goal).coerceAtLeast(0L)
            val claimed = (prefs(context).getString(KEY_BONUS_CLAIMED, "") ?: "")
                .split(",").mapNotNull { it.toLongOrNull() }.toSet()
            val chipIds = listOf(
                R.id.widget_bonus_500, R.id.widget_bonus_1000,
                R.id.widget_bonus_1500, R.id.widget_bonus_2000
            )
            BONUS_THRESHOLDS.zip(chipIds).forEach { (threshold, id) ->
                val reached = extra != null && extra >= threshold
                val done = threshold in claimed
                views.setTextViewText(
                    id,
                    (if (done || reached) "✓ " else "○ ") + format(threshold)
                )
                views.setInt(
                    id, "setBackgroundResource",
                    if (done || reached) R.drawable.widget_bonus_done
                    else R.drawable.widget_bonus_locked
                )
                views.setTextColor(
                    id,
                    if (done || reached) Color.WHITE else subColor
                )
            }
            views.setTextViewText(
                R.id.widget_detail,
                when {
                    extra == null -> "Μπόνους έξτρα βημάτων · πάτα ↻ για ανανέωση"
                    extra == 0L -> "Μπόνους μετά τον στόχο: +500 έως +2.000"
                    else -> "Έξτρα βήματα σήμερα: " + format(extra)
                }
            )
        }

        if (size == Size.LARGE || size == Size.BATTLE) {
            views.setImageViewBitmap(R.id.widget_map, mapBitmap(context, area))
        }
        var target = when (size) {
            Size.LARGE -> "map"
            Size.BATTLE -> "chronicle"
            else -> ""
        }
        if (size == Size.LARGE) {
            views.setTextViewText(
                R.id.widget_detail,
                if (area.isBlank()) "Πάτα για χάρτη · η ομίχλη ανοίγει όπου πήγε ο Link"
                else "Τρέχουσα περιοχή: $area · πάτα για χάρτη"
            )
        }
        if (size == Size.BATTLE) {
            val battleActive = prefs(context).getBoolean(KEY_BATTLE_ACTIVE, false)
            val enemy = prefs(context).getString(KEY_BATTLE_ENEMY, "") ?: ""
            val chance = prefs(context).getInt(KEY_BATTLE_CHANCE, -1)
            if (battleActive) {
                target = prefs(context).getString(KEY_BATTLE_TARGET, "chronicle") ?: "chronicle"
                views.setTextViewText(
                    R.id.widget_detail_title,
                    "⚔ Επίθεση" + if (enemy.isNotBlank()) ": $enemy" else ""
                )
                views.setTextViewText(
                    R.id.widget_detail,
                    if (chance in 0..100) "Πιθανότητα νίκης $chance% · πάτα για μάχη"
                    else "Ενεργή μάχη · πάτα για να συνεχίσεις"
                )
            } else {
                val title = prefs(context).getString(KEY_CHRONICLE_TITLE, "") ?: ""
                val excerpt = prefs(context).getString(KEY_CHRONICLE_EXCERPT, "") ?: ""
                views.setTextViewText(
                    R.id.widget_detail_title,
                    if (title.isBlank()) "Χρονικό" else title
                )
                views.setTextViewText(
                    R.id.widget_detail,
                    if (excerpt.isBlank()) "Πάτα για να συνεχίσεις την ιστορία" else excerpt
                )
            }
        }

        val openZelda = Intent(context, WebAppActivity::class.java)
            .putExtra(WebAppActivity.EXTRA_APP, WebAppActivity.APP_ZELDA)
            .putExtra(WebAppActivity.EXTRA_TARGET, target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(
            context,
            widgetId * 10 + size.ordinal,
            openZelda,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_root, pending)

        val providerClass = when (size) {
            Size.SMALL -> ZeldaWidgetSmallProvider::class.java
            Size.MEDIUM -> ZeldaWidgetMediumProvider::class.java
            Size.LARGE -> ZeldaWidgetLargeProvider::class.java
            Size.BATTLE -> ZeldaWidgetBattleProvider::class.java
        }
        val refreshIntent = Intent(context, providerClass)
            .setAction(ACTION_REFRESH)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
        val refreshPending = PendingIntent.getBroadcast(
            context,
            widgetId * 10 + 9,
            refreshIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_refresh, refreshPending)
        manager.updateAppWidget(widgetId, views)
    }
}

abstract class ZeldaWidgetProviderBase(private val size: ZeldaWidget.Size) :
    AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ZeldaWidget.ACTION_REFRESH) {
            val manager = AppWidgetManager.getInstance(context)
            val widgetId = intent.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID
            )
            val ids = if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                intArrayOf(widgetId)
            } else {
                manager.getAppWidgetIds(ComponentName(context, javaClass))
            }
            ids.forEach { ZeldaWidget.render(context, manager, it, size) }
            val pendingResult = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    ZeldaWidget.refresh(context)
                    ids.forEach { ZeldaWidget.render(context, manager, it, size) }
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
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
class ZeldaWidgetBattleProvider : ZeldaWidgetProviderBase(ZeldaWidget.Size.BATTLE)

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
        root.addView(TextView(this).apply {
            text = "Ανανέωση κάθε 1 ώρα, μετά συγχρονισμό και με το κουμπί ↻."
            textSize = 14f
            setTextColor(Color.rgb(255, 247, 230))
            setPadding(0, dp(8), 0, dp(8))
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
