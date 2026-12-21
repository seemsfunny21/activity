package gr.seemsfunny.activitybridge

import android.os.Bundle
import android.content.Intent
import android.net.Uri
import android.graphics.Color
import android.util.Log
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
import androidx.work.*
import android.app.AlertDialog
import android.widget.EditText
import android.text.InputType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder

class PrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "Η εφαρμογή διαβάζει μόνο τις μετρήσεις που επιτρέπεις στο Health Connect. Με τον άμεσο συγχρονισμό — και στη συνέχεια περιοδικά στο παρασκήνιο, αν δώσεις την αντίστοιχη άδεια Health Connect — στέλνει μόνο τα ημερήσια συγκεντρωτικά βήματα στις εφαρμογές που έχεις συνδέσει και εξουσιοδοτήσει. Δεν αποστέλλει καρδιακούς παλμούς, ύπνο ή διαδρομές GPS. Το ιδιωτικό ιστορικό παραμένει κρυπτογραφημένο στη συσκευή. Κάθε εφαρμογή διαχειρίζεται ξεχωριστά τη δική της σύνδεση."
            setPadding(32,32,32,32)
        })
    }
}
class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private var client: HealthConnectClient? = null
    private var pending: String? = null
    private var pendingCloudSync = false
    private var pendingRequestedSyncTarget: String? = null
    private var permissionCheckInProgress = false
    private var settingsPanel: LinearLayout? = null
    private val requestNotificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status.text = if (granted) "✓ Οι ειδοποιήσεις αναβάθμισης είναι ενεργές." else "Οι ειδοποιήσεις αναβάθμισης δεν ενεργοποιήθηκαν. Ο έλεγχος στο άνοιγμα και από τις ρυθμίσεις συνεχίζει κανονικά."
    }
    // Prevent rapid taps from starting overlapping foreground sync jobs.
    private var cloudSyncBusy = false
    private val types = setOf(StepsRecord::class, HeartRateRecord::class, RestingHeartRateRecord::class, OxygenSaturationRecord::class, SleepSessionRecord::class, ActiveCaloriesBurnedRecord::class, ExerciseSessionRecord::class, DistanceRecord::class)
    private val permissions = types.map { HealthPermission.getReadPermission(it) }.toSet()
    private val requestPermissions = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        status.text = if (stepsPermission in granted) {
            "✓ Η άδεια βημάτων είναι ενεργή. Επιτράπηκαν ${granted.intersect(permissions).size} από ${permissions.size} τύπους μετρήσεων."
        } else {
            "Δεν δόθηκε άδεια ανάγνωσης βημάτων. Μπορείς να την ενεργοποιήσεις από τα δικαιώματα Health Connect."
        }
        refreshPermissionStatus(false)
    }
    private val stepsPermission = HealthPermission.getReadPermission(StepsRecord::class)
    private val requestCloudSteps = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        if (stepsPermission in granted) {
            when {
                pendingRequestedSyncTarget != null -> {
                    val target = pendingRequestedSyncTarget!!
                    pendingRequestedSyncTarget = null
                    syncRequestedTarget(target, openApp = false)
                }
                pendingCloudSync -> {
                    pendingCloudSync = false
                    syncVoltesSteps()
                }
                else -> updateConnectedAppsStatus()
            }
        } else {
            pendingCloudSync = false
            pendingRequestedSyncTarget = null
            status.text = "Δεν δόθηκε άδεια ανάγνωσης βημάτων. Ο συγχρονισμός δεν ξεκίνησε."
        }
        refreshPermissionStatus(false)
    }
    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val data = pending
        pending = null
        if (uri == null || data == null) { status.text = "Δεν αποθηκεύτηκε αρχείο."; return@registerForActivityResult }
        lifecycleScope.launch {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(data.toByteArray(Charsets.UTF_8)) } ?: error("No output stream")
                }
                status.text = "Το κρυπτογραφημένο αρχείο αποθηκεύτηκε. Εισήγαγέ το στην ιδιωτική έκδοση Δραστηριότητα."
            } catch (e: Exception) { status.text = "Αποτυχία αποθήκευσης αρχείου." }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(7, 17, 31)
        window.navigationBarColor = Color.rgb(7, 17, 31)
        window.decorView.systemUiVisibility = 0
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        fun panelBackground() = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.rgb(20,45,75), Color.rgb(10,27,47))).apply { cornerRadius = dp(20).toFloat(); setStroke(dp(1), Color.rgb(48,91,135)) }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18),dp(22),dp(18),dp(28)); setBackgroundColor(Color.rgb(7,17,31)) }
        root.addView(TextView(this).apply { text = if (BuildConfig.DIRECT_ZELDA) "Ζelda" else "Αctivity"; textSize = 27f; setTextColor(Color.rgb(239,247,255)); typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD); letterSpacing = -0.02f }, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(4) })
        root.addView(TextView(this).apply { text = "HEALTH CONNECT  •  ΒΗΜΑΤΑ  •  ZELDA  •  ΠΟΔΗΛΑΣΙΑ"; textSize = 11f; letterSpacing = 0.12f; setTextColor(Color.rgb(91,190,231)) }, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(18) })
        fun banner(icon: String, title: String, subtitle: String, colors: IntArray, action: () -> Unit) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(19), dp(13), dp(15), dp(13))
                minimumHeight = dp(98)
                background = GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
                    cornerRadius = dp(21).toFloat()
                    setStroke(dp(1), Color.argb(100, 220, 240, 255))
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
                elevation = dp(5).toFloat()
            }
            val labels = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            labels.addView(TextView(this).apply {
                text = title
                textSize = 19f
                typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
            labels.addView(TextView(this).apply {
                text = subtitle
                textSize = 12f
                setTextColor(Color.rgb(235, 243, 250))
                setPadding(0, dp(4), 0, 0)
                maxLines = 2
            })
            item.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply {
                rightMargin = dp(10)
            })
            val iconBubble = TextView(this).apply {
                text = icon
                textSize = 34f
                gravity = android.view.Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(48, 255, 255, 255))
                    setStroke(dp(1), Color.argb(105, 255, 255, 255))
                }
            }
            item.addView(iconBubble, LinearLayout.LayoutParams(dp(62), dp(62)).apply {
                rightMargin = dp(7)
            })
            item.addView(TextView(this).apply {
                text = "›"
                textSize = 29f
                setTextColor(Color.argb(235, 255, 255, 255))
                gravity = android.view.Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(18), -2))
            root.addView(item, LinearLayout.LayoutParams(-1, dp(98)).apply {
                bottomMargin = dp(13)
            })
        }

        fun sectionLabel(label: String) {
            root.addView(TextView(this).apply {
                text = label
                textSize = 11f
                letterSpacing = 0.10f
                setTextColor(Color.rgb(127, 163, 199))
            }, LinearLayout.LayoutParams(-1, -2).apply {
                leftMargin = dp(4)
                topMargin = dp(5)
                bottomMargin = dp(9)
            })
        }

        val settingsContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
            setPadding(dp(12), dp(12), dp(12), dp(4))
            background = panelBackground()
        }

        settingsPanel = settingsContent
        fun settingButton(label: String, action: () -> Unit) {
            val b = Button(this).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                setTextColor(Color.rgb(225, 239, 251))
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.rgb(18, 43, 69), Color.rgb(15, 54, 72))
                ).apply {
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.rgb(43, 88, 121))
                }
                minimumHeight = dp(48)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener { action() }
            }
            settingsContent.addView(b, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        sectionLabel("ΕΦΑΡΜΟΓΕΣ")
        banner("🚴", "Ποδηλασία", "Η παρέα μας, οι διαδρομές μας",
            intArrayOf(Color.rgb(19, 88, 137), Color.rgb(12, 113, 120))) {
            syncRequestedTarget(WebAppActivity.APP_VOLTES)
        }
        banner("🗡", "Zelda Traveler", "Το ταξίδι συνεχίζεται εδώ",
            intArrayOf(Color.rgb(73, 52, 94), Color.rgb(117, 78, 42))) {
            syncRequestedTarget(WebAppActivity.APP_ZELDA)
        }
        banner("🏃", "Τρέξιμο", "Σύντομα εδώ",
            intArrayOf(Color.rgb(31, 48, 69), Color.rgb(24, 67, 76))) {
            status.text = "Το Τρέξιμο θα προστεθεί εδώ σύντομα."
        }
        banner("♥", "Υγεία", "Μετρήσεις Health Connect",
            intArrayOf(Color.rgb(31, 48, 69), Color.rgb(24, 67, 76))) {
            startActivity(android.content.Intent(this, DashboardActivity::class.java))
        }
        banner("↻", "Συγχρονισμός", "Ενημέρωση βημάτων σε όλες τις συνδεδεμένες εφαρμογές",
            intArrayOf(Color.rgb(20, 76, 105), Color.rgb(21, 105, 94))) {
            syncVoltesSteps()
        }

        status = TextView(this).apply {
            text = "Έλεγχος Health Connect..."
            textSize = 14f
            setTextColor(Color.rgb(205, 225, 245))
            setPadding(dp(15), dp(13), dp(15), dp(13))
            background = panelBackground()
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        root.addView(status, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(2)
            bottomMargin = dp(15)
        })

        sectionLabel("ΔΙΑΧΕΙΡΙΣΗ")
        banner("⚙", "Ρυθμίσεις", "Health Connect, μετρήσεις, ιστορικό και αντίγραφα",
            intArrayOf(Color.rgb(31, 48, 69), Color.rgb(24, 67, 76))) {
            settingsContent.visibility = if (settingsContent.visibility == android.view.View.VISIBLE)
                android.view.View.GONE else android.view.View.VISIBLE
        }
        settingButton("Ρυθμίσεις βημάτων · όλα τα δικαιώματα Health Connect") {
            if (client != null) requestPermissions.launch(permissions + "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND")
            else status.text = "Το Health Connect δεν είναι διαθέσιμο."
        }
        settingButton("Έλεγχος αναβάθμισης Activity") {
            lifecycleScope.launch { AppUpdater.check(this@MainActivity, force = true) { status.text = it } }
        }
        settingButton("Ειδοποιήσεις αναβάθμισης") {
            if (android.os.Build.VERSION.SDK_INT >= 33) requestNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            else status.text = "✓ Οι ειδοποιήσεις αναβάθμισης είναι διαθέσιμες."
        }
        settingButton("Προβολή μετρήσεων") {
            startActivity(android.content.Intent(this, DashboardActivity::class.java))
        }
        settingButton("Τοπικό ιστορικό") { showHistory() }
        settingButton("Κρυπτογραφημένο αντίγραφο") { backup() }
        settingButton("Διαγραφή ιστορικού") {
            AlertDialog.Builder(this)
                .setMessage("Να διαγραφούν οι τοπικές μετρήσεις;")
                .setNegativeButton("Άκυρο", null)
                .setPositiveButton("Διαγραφή") { _, _ ->
                    BackgroundSync.cancel(this)
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { PrivateStore.clear(this@MainActivity) }
                        status.text = "Διαγράφηκε το τοπικό ιστορικό."
                    }
                }.show()
        }
        root.addView(settingsContent, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = -dp(4)
            bottomMargin = dp(12)
        })
        setContentView(android.widget.ScrollView(this).apply { isFillViewport = true; setBackgroundColor(Color.rgb(7,17,31)); clipToPadding = false; addView(root) })
        BackgroundSync.scheduleIfEnabled(this)
        AppUpdater.schedule(this)
        if (HealthConnectClient.getSdkStatus(this) == HealthConnectClient.SDK_AVAILABLE) {
            client = HealthConnectClient.getOrCreate(this)
            updateConnectedAppsStatus()
        } else status.text = "Απαιτείται διαθέσιμο και ενημερωμένο Health Connect."
        handleIncomingIntent(intent)
        // Ζelda-only app: launcher opens Zelda directly and syncs steps the
        // same way the old Zelda banner did. The web "Ρυθμίσεις βημάτων"
        // bridge lands here with EXTRA_SETTINGS and opens the Health
        // Connect permission flow instead of the game.
        if (intent?.getBooleanExtra("gr.seemsfunny.activitybridge.EXTRA_SETTINGS", false) == true) {
            openStepSettings()
        } else if (BuildConfig.DIRECT_ZELDA && intent?.action == android.content.Intent.ACTION_MAIN) {
            // WebAppActivity owns the Zelda startup permission check and sync.
            // Avoid launching a competing permission request from MainActivity.
            openWebApp(WebAppActivity.APP_ZELDA)
        }
        if (intent?.action == AppUpdater.ACTION_SHOW_UPDATE) {
            intent.action = null
            lifecycleScope.launch { AppUpdater.check(this@MainActivity, force = true) { status.text = it } }
        } else {
            lifecycleScope.launch { AppUpdater.check(this@MainActivity) }
        }
    }

    // Web bridge entry ("Ρυθμίσεις βημάτων" in Zelda settings): expand the
    // native settings panel and, when step/background permission is missing,
    // open the Health Connect permission flow for exactly those two grants.
    // On grant, requestCloudSteps continues into a Zelda step sync, which
    // also (re)schedules the periodic background sync.
    private fun openStepSettings() {
        settingsPanel?.visibility = android.view.View.VISIBLE
        val hc = client
        if (hc == null) {
            status.text = "Απαιτείται διαθέσιμο και ενημερωμένο Health Connect."
            return
        }
        lifecycleScope.launch {
            try {
                val granted = hc.permissionController.getGrantedPermissions()
                val backgroundPermission = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
                if (stepsPermission in granted && backgroundPermission in granted) {
                    BackgroundSync.schedule(this@MainActivity)
                    status.text = "✓ Η άδεια βημάτων και ο παρασκηνιακός συγχρονισμός είναι ενεργά."
                } else {
                    status.text = "Χρειάζεται άδεια ανάγνωσης βημάτων και παρασκηνιακού συγχρονισμού. Άνοιγμα δικαιωμάτων Health Connect..."
                    pendingRequestedSyncTarget = WebAppActivity.APP_ZELDA
                    requestCloudSteps.launch(setOf(stepsPermission, backgroundPermission))
                }
            } catch (_: Exception) {
                status.text = "Δεν ήταν δυνατός ο έλεγχος δικαιωμάτων Health Connect. Πάτησε «Ρυθμίσεις βημάτων» παρακάτω."
            }
        }
    }

    private fun openWebApp(app: String) {
        startActivity(Intent(this, WebAppActivity::class.java).putExtra(WebAppActivity.EXTRA_APP, app))
    }

    private fun updateConnectedAppsStatus() {
        val count = ActivityCloud.connectedDestinationCount(this)
        status.text = if (count == 0) {
            "Δεν εντοπίστηκαν ακόμη συνδεδεμένες εφαρμογές. Άνοιξε τις εφαρμογές που θέλεις και ενεργοποίησε από εκεί τη σύνδεση με το Activity."
        } else {
            "Εντοπίστηκαν $count συνδεδεμένες εφαρμογές. Με τον άμεσο συγχρονισμό θα ενημερωθούν όλες."
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus(true)
        ZeldaWidget.updateAll(this)
        AppUpdater.installPending(this)
    }

    private fun refreshPermissionStatus(showStatus: Boolean) {
        val hc = client ?: return
        if (permissionCheckInProgress) return
        permissionCheckInProgress = true
        lifecycleScope.launch {
            try {
                val granted = hc.permissionController.getGrantedPermissions()
                val stepsOk = stepsPermission in granted
                if (showStatus && !isFinishing) {
                    if (!stepsOk) status.text = "⚠ Λείπει η άδεια βημάτων στο Health Connect. Πάτησε «Άμεσος συγχρονισμός» για να ζητηθεί ξανά."
                    else updateConnectedAppsStatus()
                }
            } catch (_: Exception) {
                if (showStatus && !isFinishing) status.text = "Δεν ήταν δυνατός ο έλεγχος δικαιωμάτων Health Connect."
            } finally {
                permissionCheckInProgress = false
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("gr.seemsfunny.activitybridge.EXTRA_SETTINGS", false)) {
            openStepSettings()
        } else if (intent.action == android.content.Intent.ACTION_MAIN) {
            openWebApp(WebAppActivity.APP_ZELDA)
        } else if (intent.action == AppUpdater.ACTION_SHOW_UPDATE) {
            intent.action = null
            lifecycleScope.launch { AppUpdater.check(this@MainActivity, force = true) { status.text = it } }
        } else handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        val uri = incoming?.data ?: return
        if (uri.scheme != "seemsfunnyactivity") return
        if (uri.host == "steps") {
            val target = uri.getQueryParameter("module")?.lowercase()
            incoming.data = null
            if (target == "zelda" || target == "voltes") {
                syncRequestedTarget(target)
            } else {
                status.text = "Το αίτημα συγχρονισμού δεν αναγνωρίζει την εφαρμογή προορισμού."
            }
            return
        }
        handleConnectIntent(incoming)
    }

    private fun handleConnectIntent(incoming: Intent?) {
        val uri = incoming?.data ?: return
        if (uri.scheme != "seemsfunnyactivity") return
        val code = uri.getQueryParameter("code")
        incoming.data = null
        if (uri.host == "zelda-connect") {
            if (code.isNullOrBlank() || !code.matches(Regex("^[0-9a-f]{64}$"))) {
                status.text = "Ο κωδικός σύνδεσης δεν είναι έγκυρος. Δημιούργησε νέο από τις ρυθμίσεις του λογαριασμού σου."; return
            }
            lifecycleScope.launch {
                try {
                    status.text = "Καταχώριση ασφαλούς σύνδεσης..."
                    withContext(Dispatchers.IO) { ActivityCloud.exchangeZeldaDevicePairCode(this@MainActivity, code) }
                    BackgroundSync.schedule(this@MainActivity)
                    status.text = "✓ Η σύνδεση καταχωρίστηκε. " + ActivityCloud.connectedDestinationCount(this@MainActivity) + " εφαρμογές είναι έτοιμες για άμεσο συγχρονισμό."
                    syncRequestedTarget("zelda")
                } catch (e: Exception) { status.text = e.message ?: "Η σύνδεση απέτυχε." }
            }
            return
        }
        if (uri.host != "connect") return
        if (code.isNullOrBlank()) { connectVoltes(); return }
        if (!code.matches(Regex("^[0-9a-f]{64}$"))) { status.text = "Ο σύνδεσμος σύνδεσης δεν είναι έγκυρος."; return }
        lifecycleScope.launch {
            try {
                status.text = "Καταχώριση ασφαλούς σύνδεσης..."
                withContext(Dispatchers.IO) { ActivityCloud.exchangePairCode(this@MainActivity, code) }
                BackgroundSync.schedule(this@MainActivity)
                status.text = "✓ Η σύνδεση καταχωρίστηκε. " + ActivityCloud.connectedDestinationCount(this@MainActivity) + " εφαρμογές είναι έτοιμες για άμεσο συγχρονισμό."
                syncRequestedTarget("voltes")
            } catch (e: Exception) { status.text = e.message ?: "Η σύνδεση απέτυχε. Άνοιξε ξανά τη σύνδεση από το προφίλ σου." }
        }
    }

    private fun connectVoltes() {
        if (ActivityCloud.hasToken(this)) {
            updateConnectedAppsStatus()
            return
        }
        status.text = "Άνοιξε την εφαρμογή που θέλεις να συνδέσεις και ενεργοποίησε από τις ρυθμίσεις της τη σύνδεση με το Activity."
    }
    private fun syncRequestedTarget(target: String, openApp: Boolean = true) {
        // Navigation must not depend on Health Connect, account pairing, or cloud
        // sync succeeding. Open the requested web app first; sync runs independently.
        if (openApp) openWebApp(target)
        if (cloudSyncBusy) {
            status.text = "Ο συγχρονισμός εκτελείται ήδη. Περίμενε να ολοκληρωθεί."
            return
        }
        val hc = client
        if (hc == null) {
            status.text = "Το Health Connect δεν είναι διαθέσιμο."
            return
        }
        val linked = if (target == "zelda") ActivityCloud.hasZeldaDeviceToken(this) else ActivityCloud.hasToken(this)
        if (!linked) {
            status.text = if (target == "zelda") {
                "Δεν έχει συνδεθεί ακόμη ο λογαριασμός Zelda με το Activity. Άνοιξε τις ρυθμίσεις λογαριασμού Zelda και επίλεξε «Σύνδεση Activity APK»."
            } else {
                "Δεν έχει συνδεθεί ακόμη ο λογαριασμός Ποδηλασίας με το Activity. Άνοιξε τις ρυθμίσεις προφίλ της Ποδηλασίας και επίλεξε «Σύνδεση Activity»."
            }
            return
        }
        cloudSyncBusy = true
        lifecycleScope.launch {
            try {
                val granted = hc.permissionController.getGrantedPermissions()
                if (stepsPermission !in granted) {
                    cloudSyncBusy = false
                    pendingRequestedSyncTarget = target
                    status.text = "Χρειάζεται άδεια ανάγνωσης βημάτων. Άνοιγμα δικαιωμάτων Health Connect..."
                    requestCloudSteps.launch(setOf(stepsPermission))
                    return@launch
                }
                status.text = if (target == "zelda") "Ανάγνωση βημάτων και συγχρονισμός Zelda..." else "Ανάγνωση βημάτων και συγχρονισμός Ποδηλασίας..."
                val saved = HealthSyncCoordinator.run {
                    withContext(Dispatchers.IO) {
                        if (target == "zelda") {
                            ActivityCloud.syncZeldaDailySteps(this@MainActivity, hc, 7)
                        } else {
                            ActivityCloud.syncDailySteps(this@MainActivity, hc, 7)
                        }
                    }
                }
                BackgroundSync.schedule(this@MainActivity)
                status.text = "✓ Ο συγχρονισμός " + (if (target == "zelda") "Zelda" else "Ποδηλασίας") + " ολοκληρώθηκε. Ενημερώθηκαν $saved ημερήσια σύνολα βημάτων."
            } catch (e: Exception) {
                status.text = e.message ?: "Αποτυχία συγχρονισμού βημάτων. Η εφαρμογή άνοιξε κανονικά."
            } finally {
                cloudSyncBusy = false
            }
        }
    }

    private fun syncVoltesSteps() {
        val hc = client
        if (hc == null) { status.text = "Το Health Connect δεν είναι διαθέσιμο."; return }
        if (cloudSyncBusy) {
            status.text = "Ο συγχρονισμός εκτελείται ήδη. Περίμενε να ολοκληρωθεί."
            return
        }
        if (ActivityCloud.connectedDestinationCount(this) == 0) {
            updateConnectedAppsStatus()
            return
        }
        cloudSyncBusy = true
        lifecycleScope.launch {
            try {
                val granted = hc.permissionController.getGrantedPermissions()
                if (stepsPermission !in granted) {
                    cloudSyncBusy = false
                    pendingCloudSync = true
                    status.text = "Χρειάζεται άδεια ανάγνωσης βημάτων. Άνοιγμα δικαιωμάτων Health Connect..."
                    requestCloudSteps.launch(setOf(stepsPermission))
                    return@launch
                }
                status.text = "Εντοπισμός συνδεδεμένων εφαρμογών και ανάγνωση βημάτων..."
                val result = HealthSyncCoordinator.run {
                    withContext(Dispatchers.IO) {
                        val daily = HealthReader.dailySteps(hc, 7)
                        val incoming = HealthReader.collect(hc, 7, daily)
                        val local = PrivateStore.merge(
                            this@MainActivity,
                            incoming,
                            PrivateStore.generation(this@MainActivity)
                        )
                        val cloud = ActivityCloud.syncConnectedDestinations(this@MainActivity, daily)
                        JSONObject()
                            .put("connected", cloud.optInt("connected"))
                            .put("successful", cloud.optInt("successful"))
                            .put("saved", cloud.optInt("saved"))
                            .put("localRecords", local.getJSONArray("records").length())
                            .put("newRecords", incoming.length())
                    }
                }
                BackgroundSync.schedule(this@MainActivity)
                val connected = result.optInt("connected")
                val successful = result.optInt("successful")
                val saved = result.optInt("saved")
                val localRecords = result.optInt("localRecords")
                status.text = if (successful == connected) {
                    "✓ Ο άμεσος συγχρονισμός ολοκληρώθηκε σε $successful από $connected εφαρμογές. Ενημερώθηκαν $saved ημερήσια σύνολα. Τοπικό ιστορικό: $localRecords μετρήσεις."
                } else {
                    "Ο συγχρονισμός ολοκληρώθηκε σε $successful από $connected εφαρμογές. Κάποιες συνδέσεις χρειάζονται έλεγχο. Το τοπικό ιστορικό ενημερώθηκε."
                }
            } catch (e: Exception) {
                status.text = e.message ?: "Αποτυχία άμεσου συγχρονισμού."
            } finally {
                cloudSyncBusy = false
            }
        }
    }

    private var busy=false
    private fun sync(days: Long) {
        val hc = client ?: run {
            status.text = "Το Health Connect δεν είναι διαθέσιμο."
            return
        }
        if (busy) return
        busy = true
        lifecycleScope.launch {
            var stage = "έλεγχος δικαιωμάτων"
            try {
                status.text = "Έλεγχος δικαιωμάτων Health Connect..."
                val granted = hc.permissionController.getGrantedPermissions()
                val missing = permissions - granted
                if (stepsPermission !in granted) {
                    throw SecurityException("Δεν έχει δοθεί άδεια ανάγνωσης βημάτων.")
                }

                val generation = PrivateStore.generation(this@MainActivity)
                stage = "ανάγνωση δεδομένων Health Connect"
                status.text = "Ανάγνωση μετρήσεων τελευταίων $days ημερών..."
                val incoming = withContext(Dispatchers.IO) {
                    HealthReader.collect(hc, days)
                }

                stage = "αποθήκευση τοπικού ιστορικού"
                status.text = "Αποθήκευση ${incoming.length()} εγγραφών..."
                val result = withContext(Dispatchers.IO) {
                    PrivateStore.merge(this@MainActivity, incoming, generation)
                }
                val total = result.getJSONArray("records").length()
                val permissionNote = if (missing.isEmpty()) "" else
                    "\\nΠροσοχή: λείπουν ${missing.size} άδειες για άλλες μετρήσεις."
                status.text = "✓ Ο συγχρονισμός ολοκληρώθηκε.\\nΝέες/εισαγόμενες εγγραφές: ${incoming.length()}\\nΣύνολο τοπικού ιστορικού: $total$permissionNote"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ActivityHealthSync", "Manual sync failed during $stage", e)
                val kind = e.javaClass.simpleName.ifBlank { "Exception" }
                val detail = (e.message ?: "Δεν δόθηκαν λεπτομέρειες από το Android.")
                    .replace(Regex("\\s+"), " ")
                    .take(180)
                status.text = "✕ Αποτυχία στο στάδιο: $stage\\n$kind: $detail\\nΔεν διαγράφηκαν υπάρχοντα δεδομένα."
            } finally {
                busy = false
            }
        }
    }
    private fun showHistory(){
        lifecycleScope.launch {
            try{val o=withContext(Dispatchers.IO){PrivateStore.snapshot(this@MainActivity)};val rows=o.getJSONArray("records");val counts=linkedMapOf<String,Int>();for(i in 0 until rows.length()){val type=rows.getJSONObject(i).getString("type");counts[type]=(counts[type]?:0)+1};status.text="Σύνολο: "+rows.length()+"\nΤελευταίος συγχρονισμός: "+o.optString("lastSync","—")+"\n"+counts.entries.joinToString("\n"){it.key+": "+it.value}}
            catch(e:Exception){status.text="Αδυναμία ανάγνωσης ιστορικού."}
        }
    }
    private fun backup(){
        if(busy||pending!=null)return
        val input=EditText(this).apply{inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD;hint="Τουλάχιστον 12 χαρακτήρες"}
        AlertDialog.Builder(this).setTitle("Συνθηματικό αντιγράφου").setMessage("Φύλαξε το συνθηματικό. Δεν μπορεί να ανακτηθεί.").setView(input).setNegativeButton("Άκυρο",null).setPositiveButton("Εξαγωγή"){_,_->
            val password=input.text.toString();input.text.clear()
            if(password.length<12){status.text="Χρειάζονται τουλάχιστον 12 χαρακτήρες.";return@setPositiveButton}
            busy=true
            lifecycleScope.launch{
                try{
                    pending=withContext(Dispatchers.IO){BackupCrypto.seal(PrivateStore.snapshot(this@MainActivity).toString(),password)}
                    saveFile.launch("activity-backup.activity")
                }catch(e:Exception){pending=null;status.text="Αποτυχία δημιουργίας αντιγράφου."}
                finally{busy=false}
            }
        }.show()
    }
}
