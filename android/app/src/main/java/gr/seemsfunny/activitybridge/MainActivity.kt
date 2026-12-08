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
import androidx.health.connect.client.HealthConnectFeatures
import androidx.work.*
import java.util.concurrent.TimeUnit
import java.time.ZonedDateTime
import java.time.ZoneId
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
import java.time.Duration
import java.time.format.DateTimeFormatterBuilder

class PrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "Η εφαρμογή διαβάζει μόνο τις μετρήσεις που επιτρέπεις στο Health Connect. Όταν συνδέσεις τον λογαριασμό σου στην Ποδηλασία, αποστέλλει με ασφαλή σύνδεση μόνο τα ημερήσια συγκεντρωτικά βήματα στην Ποδηλασία και, στο Zelda Traveler μόνο αφού συνδέσεις ξεχωριστά τον λογαριασμό παίκτη από τις Ρυθμίσεις του παιχνιδιού. Η Ποδηλασία δεν απαιτείται για το Zelda. Δεν αποστέλλει καρδιακούς παλμούς, ύπνο ή διαδρομές GPS. Το ιδιωτικό ιστορικό παραμένει στη συσκευή. Η σύνδεση και αποσύνδεση κάθε εφαρμογής διαχειρίζεται ξεχωριστά."
            setPadding(32,32,32,32)
        })
    }
}
class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private var client: HealthConnectClient? = null
    private var pending: String? = null
    private var pendingCloudSync = false
    private var pendingZeldaConnect = false
    private var permissionCheckInProgress = false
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
    private val backgroundPermission = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
    private val stepsPermission = HealthPermission.getReadPermission(StepsRecord::class)
    private val requestCloudSteps = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        if (stepsPermission in granted) {
            when {
                pendingZeldaConnect -> {
                    pendingZeldaConnect = false
                    connectZelda()
                }
                pendingCloudSync -> {
                    pendingCloudSync = false
                    syncVoltesSteps()
                }
                else -> {
                    enableCloudBackground()
                    autoSyncOnLaunch()
                }
            }
        } else {
            pendingCloudSync = false
            pendingZeldaConnect = false
            status.text = "Δεν δόθηκε άδεια ανάγνωσης βημάτων. Ο συγχρονισμός δεν ξεκίνησε."
        }
        refreshPermissionStatus(false)
    }
    private val requestBackground = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        if(backgroundPermission in granted) {
            scheduleSync()
            autoSyncOnLaunch()
        } else status.text = "Δεν δόθηκε άδεια αυτόματου συγχρονισμού."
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
        root.addView(TextView(this).apply { text = "Δραστηριότητα"; textSize = 27f; setTextColor(Color.rgb(239,247,255)); typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD); letterSpacing = -0.02f }, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(4) })
        root.addView(TextView(this).apply { text = "HEALTH CONNECT  •  PRIVATE ACTIVITY"; textSize = 11f; letterSpacing = 0.12f; setTextColor(Color.rgb(91,190,231)) }, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(18) })
        status = TextView(this).apply { text = "Έλεγχος Health Connect..."; textSize = 14f; setTextColor(Color.rgb(205,225,245)); setPadding(dp(15),dp(14),dp(15),dp(14)); background = panelBackground(); setLineSpacing(dp(3).toFloat(),1f) }
        root.addView(status, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(16) })
        root.addView(TextView(this).apply { text = "ΔΙΑΧΕΙΡΙΣΗ ΔΕΔΟΜΕΝΩΝ"; textSize = 11f; letterSpacing = 0.10f; setTextColor(Color.rgb(127,163,199)) }, LinearLayout.LayoutParams(-1,-2).apply { leftMargin = dp(4); bottomMargin = dp(8) })
        fun button(label: String, action: () -> Unit) {
            val b = Button(this).apply { text = label; textSize = 14f; isAllCaps = false; letterSpacing = 0.01f; setTextColor(Color.rgb(239,248,255)); background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.rgb(24,91,157),Color.rgb(17,119,133))).apply { cornerRadius = dp(15).toFloat(); setStroke(dp(1),Color.rgb(61,143,191)) }; elevation = dp(3).toFloat(); minimumHeight = dp(56); setPadding(dp(12),dp(10),dp(12),dp(10)); setOnClickListener { action() } }
            root.addView(b, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(10) })
        }
        button("Σύνδεση με την Ποδηλασία · βήματα") { connectVoltes() }
        button("Σύνδεση με Zelda Traveler") { connectZelda() }
        button("Άμεσος συγχρονισμός βημάτων") { syncVoltesSteps() }
        button("Αποσύνδεση από την Ποδηλασία") {
            lifecycleScope.launch {
                try { withContext(Dispatchers.IO) { ActivityCloud.logout(this@MainActivity) } }
                catch (_: Exception) { ActivityCloud.clearToken(this@MainActivity) }
                status.text = "Αποσυνδέθηκε ο λογαριασμός Ποδηλασίας."
            }
        }
        button("Δικαιώματα ανάγνωσης") { if (client != null) requestPermissions.launch(permissions) else status.text = "Το Health Connect δεν είναι διαθέσιμο." }
        button("Συγχρονισμός τελευταίων 7 ημερών") { sync(7) }
        button("Συγχρονισμός τελευταίων 30 ημερών") { sync(30) }
        button("Αυτόματος βραδινός συγχρονισμός") { enableBackground() }
        button("Διακοπή αυτόματου συγχρονισμού") { PrivateStore.setEnabled(this,false);WorkManager.getInstance(this).cancelUniqueWork("activity-night-sync"); status.text="Ζητήθηκε διακοπή αυτόματου συγχρονισμού." }
        button("Προβολή μετρήσεων") { startActivity(android.content.Intent(this,DashboardActivity::class.java)) }
        button("Τοπικό ιστορικό") { showHistory() }
        button("Κρυπτογραφημένο αντίγραφο") { backup() }
        button("Διαγραφή ιστορικού") { AlertDialog.Builder(this).setMessage("Να διαγραφούν οι τοπικές μετρήσεις και να σταματήσει ο αυτόματος συγχρονισμός;").setNegativeButton("Άκυρο",null).setPositiveButton("Διαγραφή"){_,_->WorkManager.getInstance(this).cancelUniqueWork("activity-night-sync");lifecycleScope.launch { withContext(Dispatchers.IO){PrivateStore.clear(this@MainActivity)};status.text="Διαγράφηκε το ιστορικό και απενεργοποιήθηκε ο αυτόματος συγχρονισμός." }}.show() }
        setContentView(android.widget.ScrollView(this).apply { isFillViewport = true; setBackgroundColor(Color.rgb(7,17,31)); clipToPadding = false; addView(root) })
        if (HealthConnectClient.getSdkStatus(this) == HealthConnectClient.SDK_AVAILABLE) {
            client = HealthConnectClient.getOrCreate(this)
            status.text = when {
                ActivityCloud.hasToken(this) && ActivityCloud.hasZeldaDeviceToken(this) -> "Συνδεδεμένα προφίλ Ποδηλασίας και Zelda. Τα βήματα συγχρονίζονται αυτόματα."
                ActivityCloud.hasZeldaDeviceToken(this) -> "Ο λογαριασμός Zelda είναι συνδεδεμένος. Έλεγξε τα δικαιώματα Health Connect."
                ActivityCloud.hasToken(this) -> "Ο λογαριασμός Ποδηλασίας είναι συνδεδεμένος. Το Zelda συνδέεται ανεξάρτητα από τις Ρυθμίσεις του παιχνιδιού."
                else -> "Για Zelda: άνοιξε τις Ρυθμίσεις του Zelda Traveler, συνδέσου και πάτησε «Σύνδεση Activity APK»."
            }
        } else status.text = "Απαιτείται διαθέσιμο και ενημερωμένο Health Connect."
        handleConnectIntent(intent)
        autoSyncOnLaunch()
    }

    private fun autoSyncOnLaunch() {
        val hc = client ?: return
        val hasVoltes = ActivityCloud.hasToken(this)
        val hasZelda = ActivityCloud.hasZeldaDeviceToken(this)
        if (!hasVoltes && !hasZelda) return
        lifecycleScope.launch {
            try {
                val granted = hc.permissionController.getGrantedPermissions()
                if (stepsPermission !in granted) {
                    status.text = "Υπάρχει συνδεδεμένος λογαριασμός. Χρειάζεται άδεια βημάτων στο Health Connect."
                    return@launch
                }
                status.text = "Αυτόματος συγχρονισμός προσωπικών βημάτων..."
                val saved = withContext(Dispatchers.IO) {
                    var total = 0
                    if (hasVoltes) total += ActivityCloud.syncDailySteps(this@MainActivity, hc, 7)
                    if (hasZelda) total += ActivityCloud.syncZeldaDailySteps(this@MainActivity, hc, 7)
                    total
                }
                if (backgroundPermission in granted && !PrivateStore.enabled(this@MainActivity)) scheduleSync()
                else status.text = "✓ Αυτόματος συγχρονισμός ολοκληρώθηκε. Ενημερώθηκαν $saved ημερήσια σύνολα στους συνδεδεμένους λογαριασμούς."
            } catch (e: Exception) { status.text = e.message ?: "Ο αυτόματος συγχρονισμός απέτυχε." }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus(true)
    }

    private fun refreshPermissionStatus(showStatus: Boolean) {
        val hc = client ?: return
        if (permissionCheckInProgress) return
        permissionCheckInProgress = true
        lifecycleScope.launch {
            try {
                val granted = hc.permissionController.getGrantedPermissions()
                val stepsOk = stepsPermission in granted
                val backgroundOk = backgroundPermission in granted
                if (showStatus && !isFinishing) {
                    status.text = when {
                        !stepsOk -> "⚠ Λείπει η άδεια βημάτων στο Health Connect. Πάτησε «Άμεσος συγχρονισμός βημάτων» για να ζητηθεί ξανά."
                        ActivityCloud.hasZeldaDeviceToken(this@MainActivity) && backgroundOk ->
                            "✓ Health Connect: άδεια βημάτων ενεργή. Ο προσωπικός λογαριασμός Zelda είναι συνδεδεμένος."
                        ActivityCloud.hasZeldaDeviceToken(this@MainActivity) ->
                            "✓ Ο λογαριασμός Zelda είναι συνδεδεμένος. Για αυτόματο βραδινό συγχρονισμό χρειάζεται άδεια παρασκηνίου."
                        ActivityCloud.hasToken(this@MainActivity) && backgroundOk ->
                            "✓ Health Connect: άδεια βημάτων ενεργή. Ο λογαριασμός Ποδηλασίας είναι συνδεδεμένος."
                        ActivityCloud.hasToken(this@MainActivity) ->
                            "✓ Η άδεια βημάτων είναι ενεργή. Για αυτόματο βραδινό συγχρονισμό χρειάζεται και άδεια παρασκηνίου."
                        else -> "✓ Η άδεια ανάγνωσης βημάτων είναι ενεργή στο Health Connect."
                    }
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
        handleConnectIntent(intent)
    }

    private fun handleConnectIntent(incoming: Intent?) {
        val uri = incoming?.data ?: return
        if (uri.scheme != "seemsfunnyactivity") return
        val code = uri.getQueryParameter("code")
        incoming.data = null
        if (uri.host == "zelda-connect") {
            if (code.isNullOrBlank() || !code.matches(Regex("^[0-9a-f]{64}$"))) {
                status.text = "Ο κωδικός σύνδεσης Zelda δεν είναι έγκυρος. Δημιούργησε νέο από τις Ρυθμίσεις Zelda."; return
            }
            lifecycleScope.launch {
                try {
                    status.text = "Σύνδεση Activity με τον προσωπικό λογαριασμό Zelda..."
                    val label = withContext(Dispatchers.IO) { ActivityCloud.exchangeZeldaDevicePairCode(this@MainActivity, code) }
                    status.text = "✓ Το Activity συνδέθηκε με τον λογαριασμό $label. Τα βήματα θα συγχρονίζονται αυτόματα."
                    enableCloudBackground(); autoSyncOnLaunch()
                } catch (e: Exception) { status.text = e.message ?: "Η σύνδεση με τον λογαριασμό Zelda απέτυχε." }
            }
            return
        }
        if (uri.host != "connect") return
        if (code.isNullOrBlank()) { connectVoltes(); return }
        if (!code.matches(Regex("^[0-9a-f]{64}$"))) { status.text = "Ο σύνδεσμος σύνδεσης Ποδηλασίας δεν είναι έγκυρος."; return }
        lifecycleScope.launch {
            try {
                status.text = "Ασφαλής σύνδεση με το προφίλ της Ποδηλασίας..."
                val member = withContext(Dispatchers.IO) { ActivityCloud.exchangePairCode(this@MainActivity, code) }
                status.text = "✓ Συνδέθηκε αυτόματα το προφίλ $member."
                enableCloudBackground(); autoSyncOnLaunch()
            } catch (e: Exception) { status.text = e.message ?: "Η σύνδεση απέτυχε. Άνοιξε ξανά τη σύνδεση από το προφίλ σου." }
        }
    }

    private fun connectVoltes() {
        if (ActivityCloud.hasToken(this)) {
            status.text = "Ο λογαριασμός της Ποδηλασίας είναι ήδη συνδεδεμένος."
            enableCloudBackground()
            return
        }
        status.text = "Για αυτόματη σύνδεση, επέστρεψε στην Ποδηλασία και πάτησε «Σύνδεση Activity με το προφίλ μου». Δεν χρειάζεται να πληκτρολογήσεις όνομα ή PIN εδώ."
    }
    private fun enableCloudBackground() {
        val hc = client
        if (hc == null) { status.text = "Το Health Connect δεν είναι διαθέσιμο."; return }
        if (hc.features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) != HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) {
            status.text = "Η συσκευή δεν υποστηρίζει αυτόματο συγχρονισμό Health Connect στο παρασκήνιο."
            return
        }
        lifecycleScope.launch {
            val granted = hc.permissionController.getGrantedPermissions()
            if (stepsPermission !in granted) {
                requestCloudSteps.launch(setOf(stepsPermission))
                return@launch
            }
            if (backgroundPermission in granted) scheduleSync()
            else requestBackground.launch(setOf(backgroundPermission))
        }
    }
    private fun connectZelda() {
        status.text = "Η σύνδεση Zelda γίνεται από το παιχνίδι: άνοιξε τις Ρυθμίσεις, συνδέσου με όνομα και PIN και πάτησε «Σύνδεση Activity APK»."
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://seemsfunny21.github.io/zeldatraveler/")))
    }

    private fun syncVoltesSteps() {
        val hc = client
        if (hc == null) { status.text = "Το Health Connect δεν είναι διαθέσιμο."; return }
        val hasVoltes = ActivityCloud.hasToken(this)
        val hasZelda = ActivityCloud.hasZeldaDeviceToken(this)
        if (!hasVoltes && !hasZelda) { status.text = "Δεν υπάρχει συνδεδεμένος προορισμός. Σύνδεσε Ποδηλασία ή Zelda από τις αντίστοιχες εφαρμογές."; return }
        lifecycleScope.launch {
            try {
                val granted = hc.permissionController.getGrantedPermissions()
                if (stepsPermission !in granted) {
                    pendingCloudSync = true
                    status.text = "Λείπει η άδεια βημάτων. Άνοιγμα δικαιωμάτων Health Connect..."
                    requestCloudSteps.launch(setOf(stepsPermission)); return@launch
                }
                status.text = "Συγχρονισμός προσωπικών βημάτων..."
                val saved = withContext(Dispatchers.IO) {
                    var total = 0
                    if (hasVoltes) total += ActivityCloud.syncDailySteps(this@MainActivity, hc, 7)
                    if (hasZelda) total += ActivityCloud.syncZeldaDailySteps(this@MainActivity, hc, 7)
                    total
                }
                status.text = "✓ Ενημερώθηκαν $saved ημερήσια σύνολα στους συνδεδεμένους λογαριασμούς."
            } catch (e: Exception) { status.text = e.message ?: "Αποτυχία συγχρονισμού βημάτων." }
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
    private fun enableBackground(){
        val hc=client?:return
        if(hc.features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)!=HealthConnectFeatures.FEATURE_STATUS_AVAILABLE){status.text="Η συσκευή δεν υποστηρίζει ανάγνωση στο παρασκήνιο.";return}
        lifecycleScope.launch {
            val granted=hc.permissionController.getGrantedPermissions()
            if(granted.intersect(permissions).isEmpty()){status.text="Δώσε πρώτα άδεια στις μετρήσεις.";return@launch}
            if(backgroundPermission in granted)scheduleSync() else requestBackground.launch(setOf(backgroundPermission))
        }
    }
    private fun scheduleSync(){
        val now=ZonedDateTime.now(ZoneId.of("Europe/Athens"))
        var next=now.toLocalDate().atTime(22,0).atZone(now.zone)
        if(!next.isAfter(now))next=next.plusDays(1)
        val delay=Duration.between(now,next).toMillis()
        val work=PeriodicWorkRequestBuilder<HealthSyncWorker>(24,TimeUnit.HOURS).setInitialDelay(delay,TimeUnit.MILLISECONDS).build()
        PrivateStore.setEnabled(this,true)
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("activity-night-sync",ExistingPeriodicWorkPolicy.UPDATE,work)
        status.text="Προγραμματίστηκε ημερήσιος συγχρονισμός περίπου στις 22:00. Η ακριβής ώρα εξαρτάται από το Android."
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
