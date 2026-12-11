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
            text = "Η εφαρμογή διαβάζει μόνο τις μετρήσεις που επιτρέπεις στο Health Connect. Με τον άμεσο συγχρονισμό στέλνει μόνο τα ημερήσια συγκεντρωτικά βήματα στις εφαρμογές που έχεις συνδέσει και εξουσιοδοτήσει. Δεν αποστέλλει καρδιακούς παλμούς, ύπνο ή διαδρομές GPS. Το ιδιωτικό ιστορικό παραμένει στη συσκευή. Κάθε εφαρμογή διαχειρίζεται ξεχωριστά τη δική της σύνδεση."
            setPadding(32,32,32,32)
        })
    }
}
class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private var client: HealthConnectClient? = null
    private var pending: String? = null
    private var pendingCloudSync = false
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
    private val stepsPermission = HealthPermission.getReadPermission(StepsRecord::class)
    private val requestCloudSteps = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        if (stepsPermission in granted) {
            when {
                pendingCloudSync -> {
                    pendingCloudSync = false
                    syncVoltesSteps()
                }
                else -> updateConnectedAppsStatus()
            }
        } else {
            pendingCloudSync = false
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
        root.addView(TextView(this).apply { text = "Δραστηριότητα"; textSize = 27f; setTextColor(Color.rgb(239,247,255)); typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD); letterSpacing = -0.02f }, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(4) })
        root.addView(TextView(this).apply { text = "HEALTH CONNECT  •  PRIVATE ACTIVITY"; textSize = 11f; letterSpacing = 0.12f; setTextColor(Color.rgb(91,190,231)) }, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(16) })

        fun openWebApp(url: String) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                status.text = "Δεν βρέθηκε εφαρμογή για το άνοιγμα του συνδέσμου."
            }
        }
        fun banner(title: String, subtitle: String, symbol: String, colors: IntArray, action: () -> Unit) {
            val shape = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(105, 190, 225, 255))
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(14), dp(12))
                background = shape
                elevation = dp(4).toFloat()
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
            }
            val glyph = TextView(this).apply {
                text = symbol
                textSize = 30f
                setTextColor(Color.WHITE)
                gravity = android.view.Gravity.CENTER
                typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            }
            card.addView(glyph, LinearLayout.LayoutParams(dp(54), dp(54)))
            val labels = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
            }
            labels.addView(TextView(this).apply {
                text = title
                textSize = 17f
                setTextColor(Color.WHITE)
                typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            })
            labels.addView(TextView(this).apply {
                text = subtitle
                textSize = 11f
                setTextColor(Color.rgb(229, 239, 249))
                setPadding(0, dp(3), 0, 0)
            })
            card.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(TextView(this).apply {
                text = "›"
                textSize = 30f
                setTextColor(Color.WHITE)
                gravity = android.view.Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(24), -2))
            root.addView(card, LinearLayout.LayoutParams(-1, dp(82)).apply { bottomMargin = dp(10) })
        }

        root.addView(TextView(this).apply {
            text = "ΓΡΗΓΟΡΗ ΠΡΟΣΒΑΣΗ"
            textSize = 11f
            letterSpacing = 0.10f
            setTextColor(Color.rgb(127,163,199))
        }, LinearLayout.LayoutParams(-1,-2).apply { leftMargin = dp(4); bottomMargin = dp(9) })

        banner("Ποδηλασία", "Voltes · διαδρομές και η παρέα μας", "🚴", intArrayOf(Color.rgb(17, 112, 82), Color.rgb(9, 65, 61))) {
            openWebApp("https://seemsfunny21.github.io/voltes/")
        }
        banner("Zelda Traveler", "A Link to the Past · η περιπέτειά σου", "⚔", intArrayOf(Color.rgb(126, 91, 28), Color.rgb(67, 48, 34))) {
            openWebApp("https://seemsfunny21.github.io/zeldatraveler/")
        }
        banner("Συγχρονισμός", "Health Connect → όλες οι συνδεδεμένες εφαρμογές", "↻", intArrayOf(Color.rgb(31, 91, 153), Color.rgb(21, 54, 105))) {
            syncVoltesSteps()
        }

        status = TextView(this).apply { text = "Έλεγχος Health Connect..."; textSize = 14f; setTextColor(Color.rgb(205,225,245)); setPadding(dp(15),dp(14),dp(15),dp(14)); background = panelBackground(); setLineSpacing(dp(3).toFloat(),1f) }
        root.addView(status, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(16) })
        root.addView(TextView(this).apply { text = "ΔΙΑΧΕΙΡΙΣΗ ΔΕΔΟΜΕΝΩΝ"; textSize = 11f; letterSpacing = 0.10f; setTextColor(Color.rgb(127,163,199)) }, LinearLayout.LayoutParams(-1,-2).apply { leftMargin = dp(4); bottomMargin = dp(8) })
        fun button(label: String, action: () -> Unit) {
            val b = Button(this).apply { text = label; textSize = 14f; isAllCaps = false; letterSpacing = 0.01f; setTextColor(Color.rgb(239,248,255)); background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.rgb(24,91,157),Color.rgb(17,119,133))).apply { cornerRadius = dp(15).toFloat(); setStroke(dp(1),Color.rgb(61,143,191)) }; elevation = dp(3).toFloat(); minimumHeight = dp(56); setPadding(dp(12),dp(10),dp(12),dp(10)); setOnClickListener { action() } }
            root.addView(b, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(10) })
        }
        button("Δικαιώματα Health Connect") { if (client != null) requestPermissions.launch(setOf(stepsPermission)) else status.text = "Το Health Connect δεν είναι διαθέσιμο." }
        button("Προβολή μετρήσεων") { startActivity(android.content.Intent(this,DashboardActivity::class.java)) }
        button("Τοπικό ιστορικό") { showHistory() }
        button("Κρυπτογραφημένο αντίγραφο") { backup() }
        button("Διαγραφή ιστορικού") { AlertDialog.Builder(this).setMessage("Να διαγραφούν οι τοπικές μετρήσεις;").setNegativeButton("Άκυρο",null).setPositiveButton("Διαγραφή"){_,_->WorkManager.getInstance(this).cancelUniqueWork("activity-night-sync");lifecycleScope.launch { withContext(Dispatchers.IO){PrivateStore.clear(this@MainActivity)};status.text="Διαγράφηκε το τοπικό ιστορικό." }}.show() }
        setContentView(android.widget.ScrollView(this).apply { isFillViewport = true; setBackgroundColor(Color.rgb(7,17,31)); clipToPadding = false; addView(root) })
        WorkManager.getInstance(this).cancelUniqueWork("activity-night-sync")
        PrivateStore.setEnabled(this, false)
        if (HealthConnectClient.getSdkStatus(this) == HealthConnectClient.SDK_AVAILABLE) {
            client = HealthConnectClient.getOrCreate(this)
            updateConnectedAppsStatus()
        } else status.text = "Απαιτείται διαθέσιμο και ενημερωμένο Health Connect."
        handleConnectIntent(intent)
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
        handleConnectIntent(intent)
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
                    status.text = "✓ Η σύνδεση καταχωρίστηκε. " + ActivityCloud.connectedDestinationCount(this@MainActivity) + " εφαρμογές είναι έτοιμες για άμεσο συγχρονισμό."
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
                status.text = "✓ Η σύνδεση καταχωρίστηκε. " + ActivityCloud.connectedDestinationCount(this@MainActivity) + " εφαρμογές είναι έτοιμες για άμεσο συγχρονισμό."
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
    private fun syncVoltesSteps() {
        val hc = client
        if (hc == null) { status.text = "Το Health Connect δεν είναι διαθέσιμο."; return }
        if (ActivityCloud.connectedDestinationCount(this) == 0) {
            updateConnectedAppsStatus()
            return
        }
        lifecycleScope.launch {
            try {
                val granted = hc.permissionController.getGrantedPermissions()
                if (stepsPermission !in granted) {
                    pendingCloudSync = true
                    status.text = "Χρειάζεται άδεια ανάγνωσης βημάτων. Άνοιγμα δικαιωμάτων Health Connect..."
                    requestCloudSteps.launch(setOf(stepsPermission))
                    return@launch
                }
                status.text = "Εντοπισμός συνδεδεμένων εφαρμογών και ανάγνωση βημάτων..."
                val result = withContext(Dispatchers.IO) {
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
