package gr.seemsfunny.activitybridge

import android.os.Bundle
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
            text = "Η εφαρμογή διαβάζει μόνο τις μετρήσεις που επιτρέπεις στο Health Connect, μαζί με συνεδρίες ποδηλασίας και απόσταση όταν παρέχονται. Δεν διαβάζει διαδρομές GPS. Αποθηκεύει ιδιωτικό ιστορικό στη συσκευή και εξάγει κρυπτογραφημένο αντίγραφο στη θέση που επιλέγεις. Δεν έχει πρόσβαση στο διαδίκτυο. Μπορείς να ανακαλέσεις τις άδειες στις ρυθμίσεις Health Connect. Το αρχείο περιέχει προσωπικά δεδομένα."
            setPadding(32,32,32,32)
        })
    }
}
class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private var client: HealthConnectClient? = null
    private var pending: String? = null
    private val types = setOf(StepsRecord::class, HeartRateRecord::class, RestingHeartRateRecord::class, OxygenSaturationRecord::class, SleepSessionRecord::class, ActiveCaloriesBurnedRecord::class, ExerciseSessionRecord::class, DistanceRecord::class)
    private val permissions = types.map { HealthPermission.getReadPermission(it) }.toSet()
    private val requestPermissions = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        status.text = "Επιτράπηκαν " + granted.intersect(permissions).size + " από " + permissions.size + " τύπους μετρήσεων."
    }
    private val backgroundPermission = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
    private val requestBackground = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        if(backgroundPermission in granted) scheduleSync() else status.text = "Δεν δόθηκε άδεια αυτόματου συγχρονισμού."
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
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,80,32,32) }
        status = TextView(this).apply { text = "Έλεγχος Health Connect..." }
        root.addView(TextView(this).apply { text = "Δραστηριότητα • Health Connect"; textSize = 22f })
        root.addView(status)
        fun button(label: String, action: () -> Unit) { root.addView(Button(this).apply { text = label; setOnClickListener { action() } }) }
        button("Δικαιώματα ανάγνωσης") { if (client != null) requestPermissions.launch(permissions) else status.text = "Το Health Connect δεν είναι διαθέσιμο." }
        button("Συγχρονισμός τελευταίων 7 ημερών") { sync(7) }
        button("Συγχρονισμός τελευταίων 30 ημερών") { sync(30) }
        button("Αυτόματος βραδινός συγχρονισμός") { enableBackground() }
        button("Διακοπή αυτόματου συγχρονισμού") { PrivateStore.setEnabled(this,false);WorkManager.getInstance(this).cancelUniqueWork("activity-night-sync"); status.text="Ζητήθηκε διακοπή αυτόματου συγχρονισμού." }
        button("Προβολή μετρήσεων") { startActivity(android.content.Intent(this,DashboardActivity::class.java)) }
        button("Τοπικό ιστορικό") { showHistory() }
        button("Κρυπτογραφημένο αντίγραφο") { backup() }
        button("Διαγραφή ιστορικού") { AlertDialog.Builder(this).setMessage("Να διαγραφούν οι τοπικές μετρήσεις και να σταματήσει ο αυτόματος συγχρονισμός;").setNegativeButton("Άκυρο",null).setPositiveButton("Διαγραφή"){_,_->WorkManager.getInstance(this).cancelUniqueWork("activity-night-sync");lifecycleScope.launch { withContext(Dispatchers.IO){PrivateStore.clear(this@MainActivity)};status.text="Διαγράφηκε το ιστορικό και απενεργοποιήθηκε ο αυτόματος συγχρονισμός." }}.show() }
        setContentView(android.widget.ScrollView(this).apply{addView(root)})
        if (HealthConnectClient.getSdkStatus(this) == HealthConnectClient.SDK_AVAILABLE) {
            client = HealthConnectClient.getOrCreate(this)
            status.text = "Δώσε δικαιώματα και επίλεξε συγχρονισμό. Αποθηκεύονται ιδιωτικά μόνο μετρήσεις που υπάρχουν στο Health Connect."
        } else status.text = "Απαιτείται διαθέσιμο και ενημερωμένο Health Connect."
    }
    private var busy=false
    private fun sync(days: Long) {
        val hc=client?:return
        if(busy)return
        busy=true
        lifecycleScope.launch {
            try {
                status.text="Ανάγνωση μετρήσεων..."
                val generation=PrivateStore.generation(this@MainActivity)
                val result=withContext(Dispatchers.IO){PrivateStore.merge(this@MainActivity,HealthReader.collect(hc,days),generation)}
                status.text="Σύνολο ιστορικού: "+result.getJSONArray("records").length()+" εγγραφές."
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){status.text="Αποτυχία ανάγνωσης. Έλεγξε τις άδειες και την περίοδο."}
            finally{busy=false}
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
