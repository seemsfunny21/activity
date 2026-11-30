package gr.seemsfunny.activitybridge

import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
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
            text = "Η εφαρμογή διαβάζει μόνο τις μετρήσεις που επιτρέπεις στο Health Connect. Εξάγει αρχείο JSON στη θέση που επιλέγεις. Δεν έχει πρόσβαση στο διαδίκτυο. Μπορείς να ανακαλέσεις τις άδειες στις ρυθμίσεις Health Connect. Το αρχείο περιέχει προσωπικά δεδομένα."
            setPadding(32,32,32,32)
        })
    }
}
class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private var client: HealthConnectClient? = null
    private var pending: String? = null
    private val types = setOf(StepsRecord::class, HeartRateRecord::class, RestingHeartRateRecord::class, OxygenSaturationRecord::class, SleepSessionRecord::class, ActiveCaloriesBurnedRecord::class)
    private val permissions = types.map { HealthPermission.getReadPermission(it) }.toSet()
    private val requestPermissions = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        status.text = "Επιτράπηκαν " + granted.intersect(permissions).size + " από " + permissions.size + " τύπους μετρήσεων."
    }
    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val data = pending
        pending = null
        if (uri == null || data == null) { status.text = "Δεν αποθηκεύτηκε αρχείο."; return@registerForActivityResult }
        lifecycleScope.launch {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(data.toByteArray(Charsets.UTF_8)) } ?: error("No output stream")
                }
                status.text = "Το αρχείο αποθηκεύτηκε. Εισήγαγέ το στη Δραστηριότητα."
            } catch (e: Exception) { status.text = "Αποτυχία αποθήκευσης αρχείου." }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,80,32,32) }
        status = TextView(this).apply { text = "Έλεγχος Health Connect..." }
        root.addView(TextView(this).apply { text = "Δραστηριότητα • Health Connect"; textSize = 22f })
        root.addView(status)
        fun button(label: String, action: () -> Unit) { root.addView(Button(this).apply { text = label; setOnClickListener { action() } }) }
        button("Δικαιώματα ανάγνωσης") { if (client != null) requestPermissions.launch(permissions) else status.text = "Το Health Connect δεν είναι διαθέσιμο." }
        button("Εξαγωγή τελευταίων 7 ημερών") { export(7) }
        button("Εξαγωγή τελευταίων 30 ημερών") { export(30) }
        setContentView(root)
        if (HealthConnectClient.getSdkStatus(this) == HealthConnectClient.SDK_AVAILABLE) {
            client = HealthConnectClient.getOrCreate(this)
            status.text = "Δώσε δικαιώματα και επίλεξε εξαγωγή. Αποθηκεύονται μόνο μετρήσεις που υπάρχουν στο Health Connect."
        } else status.text = "Απαιτείται διαθέσιμο και ενημερωμένο Health Connect."
    }
    private suspend inline fun <reified T : Record> read(hc: HealthConnectClient, filter: TimeRangeFilter, consume: (T) -> Unit) {
        var token: String? = null
        do {
            val result = hc.readRecords(ReadRecordsRequest(T::class, timeRangeFilter = filter, pageToken = token))
            result.records.forEach(consume)
            val next = result.pageToken?.takeIf { it.isNotBlank() }
            if (next != null && next == token) error("Repeated page token")
            token = next
        } while (token != null)
    }
    private var busy = false
    private fun export(days: Long) {
        val hc = client ?: return
        if (busy || pending != null) return
        busy = true
        lifecycleScope.launch {
            try {
                val granted = hc.permissionController.getGrantedPermissions()
                if (granted.intersect(permissions).isEmpty()) { status.text = "Χρειάζονται δικαιώματα ανάγνωσης."; return@launch }
                val end = Instant.now()
                val filter = TimeRangeFilter.between(end.minus(Duration.ofDays(days)), end)
                val result = JSONArray()
                val formatter = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
                fun add(record: Record, type: String, start: Instant, finish: Instant, value: Double, suffix: String = "") {
                    val source = "Health Connect/" + record.metadata.dataOrigin.packageName
                    result.put(JSONObject().put("source", source).put("type", type).put("start", formatter.format(start)).put("end", formatter.format(finish)).put("value", value).put("id", record.metadata.id + suffix))
                }
                if (HealthPermission.getReadPermission(StepsRecord::class) in granted) read<StepsRecord>(hc, filter) { add(it,"steps",it.startTime,it.endTime,it.count.toDouble()) }
                if (HealthPermission.getReadPermission(HeartRateRecord::class) in granted) read<HeartRateRecord>(hc, filter) { r -> r.samples.forEachIndexed { index, s -> add(r,"heart_rate",s.time,s.time,s.beatsPerMinute.toDouble(),":"+index) } }
                if (HealthPermission.getReadPermission(RestingHeartRateRecord::class) in granted) read<RestingHeartRateRecord>(hc, filter) { add(it,"resting_heart_rate",it.time,it.time,it.beatsPerMinute.toDouble()) }
                if (HealthPermission.getReadPermission(OxygenSaturationRecord::class) in granted) read<OxygenSaturationRecord>(hc, filter) { add(it,"spo2",it.time,it.time,it.percentage.value) }
                if (HealthPermission.getReadPermission(SleepSessionRecord::class) in granted) read<SleepSessionRecord>(hc, filter) { add(it,"sleep",it.startTime,it.endTime,Duration.between(it.startTime,it.endTime).toMillis()/60000.0) }
                if (HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class) in granted) read<ActiveCaloriesBurnedRecord>(hc, filter) { add(it,"active_calories",it.startTime,it.endTime,it.energy.inKilocalories) }
                if (result.length() > 250000) error("Too many records; select shorter range")
                if (result.length() == 0) { status.text = "Δεν βρέθηκαν διαθέσιμες μετρήσεις."; return@launch }
                pending = JSONObject().put("version",1).put("records",result).toString()
                status.text = "Επιλογή θέσης αποθήκευσης για " + result.length() + " εγγραφές."
                saveFile.launch("activity-health-connect.json")
            } catch (e: Exception) { pending = null; status.text = "Η ανάγνωση απέτυχε. Έλεγξε τις άδειες ή επίλεξε μικρότερη περίοδο." }
            finally { busy = false }
        }
    }
}
