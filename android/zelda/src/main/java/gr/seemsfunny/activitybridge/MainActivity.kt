package gr.seemsfunny.activitybridge

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Deep-link handler only. Ζelda has no launcher/settings UI of its own —
// the Activity launcher is a separate program, and game settings live in
// the web game. This activity exists for the two established links:
//   seemsfunnyactivity://zelda-connect?code=...  (device pairing)
//   seemsfunnyactivity://steps?module=zelda      (sync steps now)
// Component name kept from the previous zelda.apk for link compatibility.
class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private var healthPromptActive = false
    private var pendingOpenGame = false
    private var openGameRunnable: Runnable? = null

    private val requestHealthPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        healthPromptActive = false
        if (ZeldaHealthPermissions.steps in granted) {
            BackgroundSync.schedule(this)
            syncThenOpenGame()
        } else {
            status.text = "Δεν δόθηκε άδεια βημάτων. Το παιχνίδι ανοίγει κανονικά· " +
                "μπορείς να δώσεις άδεια αργότερα από Ρυθμίσεις → Βήματα."
            openGameDelayed()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(48, 64, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = "Ζelda"
            textSize = 26f
            setTextColor(Color.rgb(226, 189, 112))
        })
        status = TextView(this).apply {
            text = "Συγχρονισμός βημάτων..."
            textSize = 16f
            setTextColor(Color.rgb(229, 237, 246))
            setPadding(0, 24, 0, 0)
        }
        root.addView(status)
        setContentView(root)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(incoming: Intent?) {
        if (incoming?.getBooleanExtra("gr.seemsfunny.activitybridge.EXTRA_SETTINGS", false) == true) {
            askPermissionsThenSync()
            return
        }
        val uri = incoming?.data
        if (uri == null || uri.scheme != "seemsfunnyactivity") {
            openGame()
            return
        }
        when (uri.host) {
            "zelda-connect" -> {
                val code = uri.getQueryParameter("code").orEmpty()
                incoming.data = null
                if (!code.matches(Regex("^[0-9a-f]{64}$"))) {
                    status.text = "Ο κωδικός σύνδεσης δεν είναι έγκυρος. " +
                        "Δημιούργησε νέο από τις ρυθμίσεις του λογαριασμού σου."
                    openGameDelayed()
                    return
                }
                status.text = "Καταχώριση ασφαλούς σύνδεσης..."
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            ZeldaCloud.exchangeDevicePairCode(this@MainActivity, code)
                        }
                        BackgroundSync.schedule(this@MainActivity)
                        status.text = "✓ Η σύνδεση καταχωρίστηκε. Συγχρονισμός βημάτων..."
                        askPermissionsThenSync()
                    } catch (e: Exception) {
                        status.text = e.message ?: "Η σύνδεση απέτυχε."
                        openGameDelayed()
                    }
                }
            }
            "steps" -> {
                incoming.data = null
                askPermissionsThenSync()
            }
            else -> openGame()
        }
    }

    private fun askPermissionsThenSync() {
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            status.text = "Το Health Connect δεν είναι διαθέσιμο. Το παιχνίδι ανοίγει κανονικά."
            openGameDelayed()
            return
        }
        lifecycleScope.launch {
            val granted = runCatching {
                HealthConnectClient.getOrCreate(this@MainActivity)
                    .permissionController.getGrantedPermissions()
            }.getOrDefault(emptySet())
            val missing = ZeldaHealthPermissions.all - granted
            if (missing.isEmpty()) {
                BackgroundSync.schedule(this@MainActivity)
                syncThenOpenGame()
            } else {
                status.text = "Χρειάζεται άδεια Health Connect. Άνοιγμα δικαιωμάτων..."
                healthPromptActive = true
                requestHealthPermissions.launch(missing)
            }
        }
    }

    private fun syncThenOpenGame() {
        lifecycleScope.launch {
            try {
                if (HealthConnectClient.getSdkStatus(this@MainActivity) ==
                    HealthConnectClient.SDK_AVAILABLE
                ) {
                    val client = HealthConnectClient.getOrCreate(this@MainActivity)
                    val saved = HealthSyncCoordinator.run {
                        withContext(Dispatchers.IO) {
                            val daily = HealthReader.dailySteps(client, 7)
                            val count = if (ZeldaCloud.hasDeviceToken(this@MainActivity)) {
                                ZeldaCloud.syncDailySteps(this@MainActivity, daily)
                            } else 0
                            val generation = PrivateStore.generation(this@MainActivity)
                            val incoming = HealthReader.collect(client, 7, daily)
                            PrivateStore.merge(this@MainActivity, incoming, generation)
                            count
                        }
                    }
                    BackgroundSync.schedule(this@MainActivity)
                    ZeldaWidget.updateAll(this@MainActivity)
                    status.text = if (saved > 0) {
                        "✓ Ο συγχρονισμός ολοκληρώθηκε. Ενημερώθηκαν $saved ημερήσια σύνολα βημάτων."
                    } else {
                        "✓ Τα βήματα διαβάστηκαν. Σύνδεσε τον λογαριασμό Zelda για αποστολή στο παιχνίδι."
                    }
                }
            } catch (e: Exception) {
                status.text = e.message ?: "Αποτυχία συγχρονισμού βημάτων. Το παιχνίδι ανοίγει κανονικά."
            }
            openGameDelayed()
        }
    }

    private fun openGameDelayed() {
        openGameRunnable?.let { status.removeCallbacks(it) }
        val runnable = Runnable {
            // Never raise the Chronicle over an external prompt screen
            // (allow-from-this-source / installer / Health): if this
            // activity is not in front, or a prompt decision is active,
            // wait until the player returns and decides.
            if (isFinishing || isDestroyed) return@Runnable
            if (healthPromptActive || AppUpdater.isGateActive() ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                pendingOpenGame = true
                return@Runnable
            }
            openGame()
        }
        openGameRunnable = runnable
        status.postDelayed(runnable, 900)
    }

    override fun onResume() {
        super.onResume()
        if (pendingOpenGame && !healthPromptActive && !AppUpdater.isGateActive()) {
            pendingOpenGame = false
            openGame()
        }
    }

    override fun onPause() {
        openGameRunnable?.let {
            status.removeCallbacks(it)
            if (!isFinishing) pendingOpenGame = true
        }
        openGameRunnable = null
        super.onPause()
    }

    private fun openGame() {
        if (healthPromptActive || AppUpdater.isGateActive()) {
            pendingOpenGame = true
            return
        }
        startActivity(
            Intent(this, WebAppActivity::class.java)
                .putExtra(WebAppActivity.EXTRA_APP, WebAppActivity.APP_ZELDA)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }
}

// Health Connect permissions rationale (also the VIEW_PERMISSION_USAGE
// target). Plain Greek, item by item, exactly what is read and what leaves
// the phone.
class PrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this).apply {
            setPadding(48, 48, 48, 48)
            textSize = 16f
            setTextColor(Color.rgb(229, 237, 246))
            text = """
                Η Ζelda διαβάζει από το Health Connect μόνο ό,τι επιτρέψεις:

                • Βήματα — η πρόοδος στο παιχνίδι.
                • Απόσταση, όροφοι, υψομετρική διαφορά — πόσο περπάτησες και ανέβηκες.
                • Ενεργές και συνολικές θερμίδες — η ενέργεια της ημέρας.
                • Άσκηση — είδος και διάρκεια προπόνησης, ποτέ διαδρομή GPS.
                • Ταχύτητα — ρυθμός περπατήματος/τρεξίματος.
                • Ύπνος — διάρκεια ύπνου.
                • Καρδιακοί παλμοί, παλμοί ηρεμίας, HRV, οξυγόνο (SpO2), αναπνοές, VO2 max — μετρήσεις του ρολογιού για ανάκαμψη και φυσική κατάσταση.
                • Ανάγνωση στο παρασκήνιο — για να συγχρονίζονται τα βήματα και τα widgets κάθε 6 ώρες χωρίς να ανοίγεις το παιχνίδι.

                Τι φεύγει από το κινητό: μόνο τα ημερήσια συγκεντρωτικά βήματα, και μόνο αν έχεις συνδέσει τον λογαριασμό Zelda σου. Ύπνος, παλμοί και όλες οι υπόλοιπες μετρήσεις μένουν κρυπτογραφημένες μέσα στη συσκευή και δεν αποστέλλονται πουθενά.

                Δεν ζητούνται: διαδρομές GPS, βάρος/σύσταση σώματος, πίεση, ζάχαρο, θερμοκρασία, διατροφή ή άλλα ιατρικά/ευαίσθητα δεδομένα. Η εφαρμογή δεν γράφει τίποτα στο Health Connect.

                Μπορείς να αλλάξεις ή να αφαιρέσεις κάθε άδεια οποτεδήποτε από το Health Connect ή από Ρυθμίσεις → Βήματα μέσα στο παιχνίδι. Χωρίς άδεια βημάτων το παιχνίδι ανοίγει κανονικά, απλώς τα βήματα δεν συγχρονίζονται αυτόματα.
            """.trimIndent()
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(text)
        })
    }
}
