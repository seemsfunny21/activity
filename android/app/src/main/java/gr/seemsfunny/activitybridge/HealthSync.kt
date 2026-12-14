package gr.seemsfunny.activitybridge

import android.content.Context
import android.util.AtomicFile
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.Duration
import java.time.ZoneId
import java.time.format.DateTimeFormatterBuilder
import java.io.File

object HealthReader {
    val types = setOf(StepsRecord::class, HeartRateRecord::class, RestingHeartRateRecord::class, OxygenSaturationRecord::class, SleepSessionRecord::class, ActiveCaloriesBurnedRecord::class, ExerciseSessionRecord::class, DistanceRecord::class)
    private val permissions = types.map { HealthPermission.getReadPermission(it) }.toSet()

    // Health Connect validates time ranges at millisecond precision. Normalize
    // both bounds before constructing a filter so sub-millisecond differences
    // cannot collapse into an equal start/end pair inside the SDK.
    private fun strictTimeRange(start: Instant, end: Instant, label: String): TimeRangeFilter {
        val startMillis = start.toEpochMilli()
        val endMillis = end.toEpochMilli()
        require(startMillis < endMillis) {
            "$label: startTime must be before endTime (start=$startMillis, end=$endMillis)"
        }
        return TimeRangeFilter.between(
            Instant.ofEpochMilli(startMillis),
            Instant.ofEpochMilli(endMillis)
        )
    }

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

    // Use Health Connect's aggregate for the combined, de-duplicated total.
    // GloryFit and the phone pedometer remain enabled sources; never filter by
    // package name because Health Connect already applies source priority.
    suspend fun dailySteps(hc: HealthConnectClient, days: Long): JSONArray {
        require(days in 1..60)
        val granted = hc.permissionController.getGrantedPermissions()
        require(HealthPermission.getReadPermission(StepsRecord::class) in granted) {
            "Δεν έχει δοθεί άδεια ανάγνωσης βημάτων στο Health Connect."
        }

        val zone = ZoneId.of("Europe/Athens")
        // Derive the local date and query endpoint from the same clock reading;
        // this also avoids a midnight rollover between two separate now() calls.
        val now = Instant.now().let { Instant.ofEpochMilli(it.toEpochMilli()) }
        val today = now.atZone(zone).toLocalDate()
        val startDate = today.minusDays(days - 1)
        val rows = JSONArray()
        var date = startDate
        while (!date.isAfter(today)) {
            val dayStart = date.atStartOfDay(zone).toInstant()
            val nextDayStart = date.plusDays(1).atStartOfDay(zone).toInstant()
            val dayEnd = if (nextDayStart.isAfter(now)) now else nextDayStart
            val total = if (dayStart.toEpochMilli() < dayEnd.toEpochMilli()) {
                try {
                    val aggregate = hc.aggregate(
                        AggregateRequest(
                            metrics = setOf(StepsRecord.COUNT_TOTAL),
                            timeRangeFilter = strictTimeRange(dayStart, dayEnd, "StepsRecord $date")
                        )
                    )
                    aggregate[StepsRecord.COUNT_TOTAL] ?: 0L
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException(
                        "Health Connect StepsRecord (" + date + "): " + (e.message ?: "invalid time range"),
                        e
                    )
                }
            } else 0L
            rows.put(
                JSONObject()
                    .put("date", date.toString())
                    .put("steps", total.coerceIn(0L, 100000L))
            )
            date = date.plusDays(1)
        }
        return rows
    }

    suspend fun collect(hc: HealthConnectClient, days: Long, dailyRows: JSONArray? = null): JSONArray {
        require(days in 1..60) { "Η περίοδος συγχρονισμού πρέπει να είναι 1–60 ημέρες." }
        val granted = hc.permissionController.getGrantedPermissions()
        require(granted.intersect(permissions).isNotEmpty())
        val end = Instant.now().let { Instant.ofEpochMilli(it.toEpochMilli()) }
        val start = Instant.ofEpochMilli(
            end.minusSeconds(Math.multiplyExact(days, 86400L)).toEpochMilli()
        )
        val filter = strictTimeRange(start, end, "Health Connect history")
                val result = JSONArray()
                val formatter = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
                fun add(record: Record, type: String, start: Instant, finish: Instant, value: Double, suffix: String = "") {
                    val source = "Health Connect/" + record.metadata.dataOrigin.packageName
                    result.put(JSONObject().put("source", source).put("type", type).put("start", formatter.format(start)).put("end", formatter.format(finish)).put("value", value).put("id", record.metadata.id + suffix))
                }
                if (HealthPermission.getReadPermission(HeartRateRecord::class) in granted) read<HeartRateRecord>(hc, filter) { r -> r.samples.forEachIndexed { index, s -> add(r,"heart_rate",s.time,s.time,s.beatsPerMinute.toDouble(),":"+index) } }
                if (HealthPermission.getReadPermission(RestingHeartRateRecord::class) in granted) read<RestingHeartRateRecord>(hc, filter) { add(it,"resting_heart_rate",it.time,it.time,it.beatsPerMinute.toDouble()) }
                if (HealthPermission.getReadPermission(OxygenSaturationRecord::class) in granted) read<OxygenSaturationRecord>(hc, filter) { add(it,"spo2",it.time,it.time,it.percentage.value) }
                if (HealthPermission.getReadPermission(SleepSessionRecord::class) in granted) read<SleepSessionRecord>(hc, filter) { add(it,"sleep",it.startTime,it.endTime,Duration.between(it.startTime,it.endTime).toMillis()/60000.0) }
                if (HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class) in granted) {
                    // Some Health Connect sources can return malformed zero-duration calorie records.
                    // Do not let one bad calorie record abort the entire Activity sync.
                    try {
                        read<ActiveCaloriesBurnedRecord>(hc, filter) {
                            if (it.startTime.isBefore(it.endTime)) {
                                add(it, "active_calories", it.startTime, it.endTime, it.energy.inKilocalories)
                            }
                        }
                    } catch (_: IllegalArgumentException) {
                        // Calories are optional; steps, heart rate, sleep and cycling data still sync.
                    }
                }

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

        val daily = dailyRows ?: dailySteps(hc, days)
        val zone = ZoneId.of("Europe/Athens")
        for (index in 0 until daily.length()) {
            val row = daily.optJSONObject(index) ?: continue
            val date = runCatching { java.time.LocalDate.parse(row.optString("date")) }.getOrNull() ?: continue
            val startOfDay = date.atStartOfDay(zone).toInstant()
            val endOfDay = date.plusDays(1).atStartOfDay(zone).toInstant()
            result.put(
                JSONObject()
                    .put("source", "Health Connect · Συγκεντρωτικό")
                    .put("type", "steps")
                    .put("start", formatter.format(startOfDay))
                    .put("end", formatter.format(endOfDay))
                    .put("value", row.optLong("steps").coerceAtLeast(0L).toDouble())
                    .put("id", "health-connect-aggregate:" + date)
            )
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
    // No-op for jobs persisted by older versions: background uploads are disabled.
    override suspend fun doWork(): Result = Result.success()
}
