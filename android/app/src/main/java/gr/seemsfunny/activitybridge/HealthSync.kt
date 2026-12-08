package gr.seemsfunny.activitybridge

import android.content.Context
import android.util.AtomicFile
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatterBuilder
import java.io.File

object HealthReader {
    val types = setOf(StepsRecord::class, HeartRateRecord::class, RestingHeartRateRecord::class, OxygenSaturationRecord::class, SleepSessionRecord::class, ActiveCaloriesBurnedRecord::class, ExerciseSessionRecord::class, DistanceRecord::class)
    private val permissions = types.map { HealthPermission.getReadPermission(it) }.toSet()

    private suspend inline fun <reified T : Record> read(hc: HealthConnectClient, filter: TimeRangeFilter, consume: (T) -> Unit) {
        try {
            var token: String? = null
            do {
                val result = hc.readRecords(ReadRecordsRequest(T::class, timeRangeFilter = filter, pageToken = token))
                result.records.forEach(consume)
                val next = result.pageToken?.takeIf { it.isNotBlank() }
                if (next != null && next == token) error("Repeated page token")
                token = next
            } while (token != null)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Health Connect ${T::class.simpleName}: ${e.message ?: "invalid time range or record"}", e)
        }
    }

    // Zelda and the shared Activity step total must use the watch-originated
    // GloryFit records only. Summing Health Connect's aggregate across every
    // contributor can add the phone pedometer on top of the watch.
    suspend fun dailySteps(hc: HealthConnectClient, days: Long): JSONArray {
        require(days in 1..60)
        val granted = hc.permissionController.getGrantedPermissions()
        require(HealthPermission.getReadPermission(StepsRecord::class) in granted) {
            "Δεν έχει δοθεί άδεια ανάγνωσης βημάτων στο Health Connect."
        }

        // Keep the date boundary identical to Zelda's Europe/Athens campaign day.
        val zone = ZoneId.of("Europe/Athens")
        val now = ZonedDateTime.now(zone)
        val start = now.toLocalDate().minusDays(days - 1).atStartOfDay(zone).toInstant()
        val end = now.toInstant()
        val filter = TimeRangeFilter.between(start, end)
        val totals = sortedMapOf<java.time.LocalDate, Long>()
        val seen = HashSet<String>()

        read<StepsRecord>(hc, filter) { record ->
            val origin = record.metadata.dataOrigin.packageName
            if (origin.contains("gloryfit", ignoreCase = true) && seen.add(record.metadata.id)) {
                val date = record.startTime.atZone(zone).toLocalDate()
                totals[date] = (totals[date] ?: 0L) + record.count
            }
        }

        // Send explicit zeroes for days with no GloryFit records. This replaces
        // older all-source aggregates in Supabase instead of leaving stale phone totals.
        val rows = JSONArray()
        var date = now.toLocalDate().minusDays(days - 1)
        val lastDate = now.toLocalDate()
        while (!date.isAfter(lastDate)) {
            rows.put(JSONObject()
                .put("date", date.toString())
                .put("steps", (totals[date] ?: 0L).coerceIn(0L, 100000L)))
            date = date.plusDays(1)
        }
        return rows
    }

    suspend fun collect(hc: HealthConnectClient, days: Long): JSONArray {
        require(days in 1..60) { "Η περίοδος συγχρονισμού πρέπει να είναι 1–60 ημέρες." }
        val granted = hc.permissionController.getGrantedPermissions()
        require(granted.intersect(permissions).isNotEmpty())
        val end = Instant.now()
        val start = end.minusSeconds(Math.multiplyExact(days, 86400L))
        require(start.isBefore(end)) { "Invalid sync interval: start=$start end=$end" }
        val filter = TimeRangeFilter.between(start, end)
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

                // Import only explicitly classified biking sessions. Walking/running records are never
                // converted to cycling. No GPS route is requested or read.
                val rides = mutableListOf<ExerciseSessionRecord>()
                if (HealthPermission.getReadPermission(ExerciseSessionRecord::class) in granted) {
                    read<ExerciseSessionRecord>(hc, filter) { session ->
                        if (session.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_BIKING) rides.add(session)
                    }
                }
                if (rides.isNotEmpty()) {
                    val distances = mutableListOf<DistanceRecord>()
                    if (HealthPermission.getReadPermission(DistanceRecord::class) in granted) {
                        read<DistanceRecord>(hc, filter) { distances.add(it) }
                    }
                    rides.forEach { session ->
                        val packageName = session.metadata.dataOrigin.packageName
                        val meters = distances.asSequence()
                            .filter { it.metadata.dataOrigin.packageName == packageName && it.startTime >= session.startTime && it.endTime <= session.endTime }
                            .sumOf { it.distance.inMeters }
                        result.put(JSONObject()
                            .put("source", "Health Connect/" + packageName)
                            .put("type", "cycling_distance")
                            .put("start", formatter.format(session.startTime))
                            .put("end", formatter.format(session.endTime))
                            .put("value", meters / 1000.0)
                            .put("id", "ride:" + session.metadata.id))
                    }
                }

        require(result.length() <= 250000)
        return result
    }
}
object PrivateStore {
    private fun file(context: Context) = AtomicFile(File(context.filesDir, "activity-private-v1.json"))
    private fun key(r: JSONObject) = JSONArray().put(r.getString("source")).put(r.getString("type")).put(r.getString("id")).toString()
    private fun prefs(context: Context)=context.getSharedPreferences("activity-sync-control",Context.MODE_PRIVATE)
    @Synchronized fun generation(context:Context)=prefs(context).getLong("generation",0L)
    @Synchronized fun enabled(context:Context)=prefs(context).getBoolean("enabled",false)
    @Synchronized fun setEnabled(context:Context,value:Boolean){val p=prefs(context);check(p.edit().putBoolean("enabled",value).putLong("generation",generation(context)+1).commit())}
    @Synchronized fun snapshot(context: Context): JSONObject {
        val f=file(context)
        return if(f.baseFile.exists() || File(f.baseFile.path+".bak").exists()) JSONObject(f.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
        else JSONObject().put("version",1).put("records",JSONArray())
    }
    @Synchronized fun merge(context: Context, incoming: JSONArray, expectedGeneration:Long, background:Boolean=false): JSONObject {
        check(generation(context)==expectedGeneration && (!background || enabled(context))) {"Sync was cancelled or history cleared"}
        val records=snapshot(context).getJSONArray("records")
        val map=LinkedHashMap<String,JSONObject>()
        for (arr in listOf(records,incoming)) for (i in 0 until arr.length()) {
            val r=arr.getJSONObject(i);map[key(r)]=r
        }
        require(map.size <= 250000)
        val merged=JSONArray();map.values.forEach { merged.put(it) }
        val result=JSONObject().put("version",1).put("records",merged).put("lastSync",Instant.now().toString())
        val f=file(context)
        val stream=f.startWrite()
        try {stream.write(result.toString().toByteArray(Charsets.UTF_8));f.finishWrite(stream)}
        catch(e:Exception){f.failWrite(stream);throw e}
        return result
    }
    @Synchronized fun clear(context:Context){setEnabled(context,false);file(context).delete()}
}
class HealthSyncWorker(context: Context, params: WorkerParameters): CoroutineWorker(context,params) {
    override suspend fun doWork(): Result {
        return try {
            if(HealthConnectClient.getSdkStatus(applicationContext)!=HealthConnectClient.SDK_AVAILABLE) return Result.failure()
            if(!PrivateStore.enabled(applicationContext))return Result.success()
            val generation=PrivateStore.generation(applicationContext)
            val hc=HealthConnectClient.getOrCreate(applicationContext)
            if("android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND" !in hc.permissionController.getGrantedPermissions()) return Result.failure()
            // Cloud destinations are updated only by the user's explicit immediate-sync action.
            val rows=HealthReader.collect(hc,7)
            PrivateStore.merge(applicationContext,rows,generation,true)
            Result.success()
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(e:SecurityException){Result.failure()}
        catch(e:Exception){Result.retry()}
    }
}
