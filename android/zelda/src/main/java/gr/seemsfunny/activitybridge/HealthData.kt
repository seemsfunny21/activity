package gr.seemsfunny.activitybridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatterBuilder
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.reflect.KClass

// The complete, deliberately narrow Health Connect read set for Ζelda.
// Movement + sleep + watch vitals that a walking game (and a future health
// view) can actually use. Explicitly NOT requested: GPS exercise routes,
// weight/body composition, blood pressure, blood glucose, body temperature,
// nutrition, hydration, menstrual data, and any write permission.
object ZeldaHealthPermissions {
    const val BACKGROUND = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"

    val recordTypes: List<KClass<out Record>> = listOf(
        StepsRecord::class,                 // game progress
        DistanceRecord::class,              // walking distance
        FloorsClimbedRecord::class,         // stairs
        ElevationGainedRecord::class,       // hills / ascent
        ActiveCaloriesBurnedRecord::class,  // activity energy
        TotalCaloriesBurnedRecord::class,   // daily energy
        ExerciseSessionRecord::class,       // workout type + duration, no route
        SleepSessionRecord::class,          // sleep duration
        HeartRateRecord::class,             // watch heart rate
        RestingHeartRateRecord::class,      // recovery baseline
        HeartRateVariabilityRmssdRecord::class, // HRV recovery
        OxygenSaturationRecord::class,      // SpO2
        RespiratoryRateRecord::class,       // breathing rate (sleep)
        Vo2MaxRecord::class,                // fitness level
        SpeedRecord::class                  // walking/running pace
    )

    val readPermissions: Set<String> =
        recordTypes.map { HealthPermission.getReadPermission(it) }.toSet()

    // Everything asked on first opening (and again from Ρυθμίσεις → Βήματα).
    // Background read lets the 6-hour step sync and widgets refresh while
    // the game is closed; the player can leave it off in the same prompt.
    val all: Set<String> = readPermissions + BACKGROUND

    val steps: String = HealthPermission.getReadPermission(StepsRecord::class)
}

// Serialize foreground and periodic Health Connect reads/uploads so manual
// and background sync can never race and double-write the same aggregates.
object HealthSyncCoordinator {
    private val mutex = Mutex()
    suspend fun <T> run(block: suspend () -> T): T = mutex.withLock { block() }
}

object HealthReader {
    private val zone: ZoneId = ZoneId.of("Europe/Athens")

    // Health Connect validates ranges at millisecond precision. Clamp the
    // end to at least start+1ms instead of throwing: a collapsed range
    // (midnight rollover, device clock/timezone shift, a source record
    // ending exactly at the bound) must never abort the whole sync or
    // block the game behind a raw "startTime must be before endTime".
    private fun strictRange(start: Instant, end: Instant, label: String): TimeRangeFilter {
        val startMs = start.toEpochMilli()
        val endMs = maxOf(end.toEpochMilli(), startMs + 1)
        return TimeRangeFilter.between(Instant.ofEpochMilli(startMs), Instant.ofEpochMilli(endMs))
    }

    // One day's aggregate, isolated: if Health Connect rejects the range
    // or a malformed source record inside it, retry with the end clamped
    // 1ms earlier, then fall back to summing valid step records. A single
    // bad day returns what it can and never loses the other six days.
    private suspend fun aggregateSteps(hc: HealthConnectClient, start: Instant, end: Instant): Long {
        val startMs = start.toEpochMilli()
        val endMs = end.toEpochMilli()
        if (endMs <= startMs) return 0L
        for (candidateEndMs in listOf(endMs, endMs - 1).distinct()) {
            if (candidateEndMs <= startMs) continue
            val total = runCatching {
                hc.aggregate(
                    AggregateRequest(
                        metrics = setOf(StepsRecord.COUNT_TOTAL),
                        timeRangeFilter = strictRange(start, Instant.ofEpochMilli(candidateEndMs), "steps")
                    )
                )[StepsRecord.COUNT_TOTAL] ?: 0L
            }.getOrNull()
            if (total != null) return total
        }
        var sum = 0L
        runCatching {
            read<StepsRecord>(hc, strictRange(start, end, "steps fallback")) { record ->
                if (record.startTime.isBefore(record.endTime)) sum += record.count
            }
        }
        return sum
    }

    private suspend inline fun <reified T : Record> read(
        hc: HealthConnectClient,
        filter: TimeRangeFilter,
        consume: (T) -> Unit
    ) {
        var token: String? = null
        do {
            val result = hc.readRecords(
                ReadRecordsRequest(T::class, timeRangeFilter = filter, pageToken = token)
            )
            result.records.forEach(consume)
            val next = result.pageToken?.takeIf { it.isNotBlank() }
            if (next != null && next == token) error("Repeated page token")
            token = next
        } while (token != null)
    }

    // Daily step totals from Health Connect aggregation, so source priority
    // and overlap de-duplication (watch + phone) are applied by Health
    // Connect itself. Never filter by source package.
    suspend fun dailySteps(hc: HealthConnectClient, days: Long): JSONArray {
        require(days in 1..60)
        val granted = hc.permissionController.getGrantedPermissions()
        require(ZeldaHealthPermissions.steps in granted) {
            "Δεν έχει δοθεί άδεια ανάγνωσης βημάτων στο Health Connect."
        }
        val now = Instant.ofEpochMilli(Instant.now().toEpochMilli())
        val today = now.atZone(zone).toLocalDate()
        val rows = JSONArray()
        var date = today.minusDays(days - 1)
        while (!date.isAfter(today)) {
            val dayStart = date.atStartOfDay(zone).toInstant()
            val nextDayStart = date.plusDays(1).atStartOfDay(zone).toInstant()
            val dayEnd = if (nextDayStart.isAfter(now)) now else nextDayStart
            // End clamped to now and to the next Athens midnight; a day
            // whose range collapsed contributes 0 instead of throwing.
            val total = aggregateSteps(hc, dayStart, dayEnd)
            rows.put(JSONObject().put("date", date.toString()).put("steps", total.coerceIn(0L, 100000L)))
            date = date.plusDays(1)
        }
        return rows
    }

    // Local history records in the established {source,type,start,end,value,id}
    // shape, so the encrypted store from the previous zelda.apk keeps merging
    // without duplicates. Only granted types are read; a bad optional record
    // never aborts the whole collection. Nothing here is uploaded: the cloud
    // receives daily step totals only (see ZeldaCloud).
    suspend fun collect(hc: HealthConnectClient, days: Long, dailyRows: JSONArray? = null): JSONArray {
        require(days in 1..60) { "Η περίοδος συγχρονισμού πρέπει να είναι 1–60 ημέρες." }
        val granted = hc.permissionController.getGrantedPermissions()
        require(granted.intersect(ZeldaHealthPermissions.readPermissions).isNotEmpty())
        val end = Instant.ofEpochMilli(Instant.now().toEpochMilli())
        val start = Instant.ofEpochMilli(end.minusSeconds(Math.multiplyExact(days, 86400L)).toEpochMilli())
        val filter = strictRange(start, end, "Health Connect history")
        val result = JSONArray()
        val formatter = DateTimeFormatterBuilder().appendInstant(3).toFormatter()

        fun add(record: Record, type: String, from: Instant, until: Instant, value: Double, suffix: String = "") {
            if (result.length() >= 250000) return
            result.put(
                JSONObject()
                    .put("source", "Health Connect/" + record.metadata.dataOrigin.packageName)
                    .put("type", type)
                    .put("start", formatter.format(from))
                    .put("end", formatter.format(until))
                    .put("value", value)
                    .put("id", record.metadata.id + suffix)
            )
        }
        fun grantedFor(type: KClass<out Record>) =
            HealthPermission.getReadPermission(type) in granted

        if (grantedFor(HeartRateRecord::class)) runCatching { read<HeartRateRecord>(hc, filter) { r ->
            r.samples.forEachIndexed { index, s ->
                add(r, "heart_rate", s.time, s.time, s.beatsPerMinute.toDouble(), ":$index")
            }
        } }
        if (grantedFor(RestingHeartRateRecord::class)) runCatching { read<RestingHeartRateRecord>(hc, filter) {
            add(it, "resting_heart_rate", it.time, it.time, it.beatsPerMinute.toDouble())
        } }
        if (grantedFor(HeartRateVariabilityRmssdRecord::class)) runCatching { read<HeartRateVariabilityRmssdRecord>(hc, filter) {
            add(it, "hrv_rmssd_ms", it.time, it.time, it.heartRateVariabilityMillis)
        } }
        if (grantedFor(OxygenSaturationRecord::class)) runCatching { read<OxygenSaturationRecord>(hc, filter) {
            add(it, "spo2", it.time, it.time, it.percentage.value)
        } }
        if (grantedFor(RespiratoryRateRecord::class)) runCatching { read<RespiratoryRateRecord>(hc, filter) {
            add(it, "respiratory_rate", it.time, it.time, it.rate)
        } }
        if (grantedFor(Vo2MaxRecord::class)) runCatching { read<Vo2MaxRecord>(hc, filter) {
            add(it, "vo2_max", it.time, it.time, it.vo2MillilitersPerMinuteKilogram)
        } }
        if (grantedFor(SleepSessionRecord::class)) runCatching { read<SleepSessionRecord>(hc, filter) {
            if (it.startTime.isBefore(it.endTime)) {
                add(it, "sleep", it.startTime, it.endTime,
                    Duration.between(it.startTime, it.endTime).toMillis() / 60000.0)
            }
        } }
        if (grantedFor(DistanceRecord::class)) runCatching { read<DistanceRecord>(hc, filter) {
            if (it.startTime.isBefore(it.endTime)) {
                add(it, "distance_m", it.startTime, it.endTime, it.distance.inMeters)
            }
        } }
        if (grantedFor(FloorsClimbedRecord::class)) runCatching { read<FloorsClimbedRecord>(hc, filter) {
            if (it.startTime.isBefore(it.endTime)) {
                add(it, "floors_climbed", it.startTime, it.endTime, it.floors)
            }
        } }
        if (grantedFor(ElevationGainedRecord::class)) runCatching { read<ElevationGainedRecord>(hc, filter) {
            if (it.startTime.isBefore(it.endTime)) {
                add(it, "elevation_gained_m", it.startTime, it.endTime, it.elevation.inMeters)
            }
        } }
        // Some sources return malformed zero-duration calorie records; skip
        // those instead of losing the whole sync.
        if (grantedFor(ActiveCaloriesBurnedRecord::class)) {
            runCatching {
                read<ActiveCaloriesBurnedRecord>(hc, filter) {
                    if (it.startTime.isBefore(it.endTime)) {
                        add(it, "active_calories", it.startTime, it.endTime, it.energy.inKilocalories)
                    }
                }
            }
        }
        if (grantedFor(TotalCaloriesBurnedRecord::class)) {
            runCatching {
                read<TotalCaloriesBurnedRecord>(hc, filter) {
                    if (it.startTime.isBefore(it.endTime)) {
                        add(it, "total_calories", it.startTime, it.endTime, it.energy.inKilocalories)
                    }
                }
            }
        }
        if (grantedFor(ExerciseSessionRecord::class)) runCatching { read<ExerciseSessionRecord>(hc, filter) { session ->
            // Type + duration only. Exercise routes (GPS) are never requested.
            if (session.startTime.isBefore(session.endTime)) {
                val minutes = Duration.between(session.startTime, session.endTime).toMillis() / 60000.0
                if (result.length() < 250000) {
                    result.put(
                        JSONObject()
                            .put("source", "Health Connect/" + session.metadata.dataOrigin.packageName)
                            .put("type", "exercise")
                            .put("exerciseType", session.exerciseType)
                            .put("start", formatter.format(session.startTime))
                            .put("end", formatter.format(session.endTime))
                            .put("value", minutes)
                            .put("id", session.metadata.id)
                    )
                }
            }
        } }
        if (grantedFor(SpeedRecord::class)) runCatching { read<SpeedRecord>(hc, filter) { r ->
            r.samples.forEachIndexed { index, s ->
                add(r, "speed_mps", s.time, s.time, s.speed.inMetersPerSecond, ":$index")
            }
        } }

        val daily = dailyRows ?: if (ZeldaHealthPermissions.steps in granted) dailySteps(hc, days) else JSONArray()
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
                    .put("id", "health-connect-aggregate:$date")
            )
        }
        require(result.length() <= 250000)
        return result
    }

    // Compact summary for the web bridge ("getHealthSummary"): today's
    // movement, last sleep, and the latest watch vitals. Missing permission
    // or missing data simply omits the field; nothing is guessed.
    suspend fun summary(hc: HealthConnectClient): JSONObject {
        val granted = hc.permissionController.getGrantedPermissions()
        val now = Instant.ofEpochMilli(Instant.now().toEpochMilli())
        val today = now.atZone(zone).toLocalDate()
        val dayStart = today.atStartOfDay(zone).toInstant()
        val weekStart = Instant.ofEpochMilli(now.minusSeconds(7L * 86400L).toEpochMilli())
        val out = JSONObject()
            .put("date", today.toString())
            .put("grantedPermissions", JSONArray(granted.sorted()))
        fun grantedFor(type: KClass<out Record>) =
            HealthPermission.getReadPermission(type) in granted

        if (ZeldaHealthPermissions.steps in granted) {
            val daily = dailySteps(hc, 1)
            if (daily.length() > 0) out.put("stepsToday", daily.optJSONObject(0)?.optLong("steps") ?: 0L)
        }
        if (dayStart.toEpochMilli() < now.toEpochMilli()) {
            val todayFilter = strictRange(dayStart, now, "today")
            if (grantedFor(DistanceRecord::class)) {
                var meters = 0.0
                runCatching { read<DistanceRecord>(hc, todayFilter) { meters += it.distance.inMeters  } }
                out.put("distanceMetersToday", meters)
            }
            if (grantedFor(FloorsClimbedRecord::class)) {
                var floors = 0.0
                runCatching { read<FloorsClimbedRecord>(hc, todayFilter) { floors += it.floors  } }
                out.put("floorsClimbedToday", floors)
            }
            if (grantedFor(ElevationGainedRecord::class)) {
                var meters = 0.0
                runCatching { read<ElevationGainedRecord>(hc, todayFilter) { meters += it.elevation.inMeters  } }
                out.put("elevationGainedMetersToday", meters)
            }
            if (grantedFor(ActiveCaloriesBurnedRecord::class)) {
                var kcal = 0.0
                runCatching { read<ActiveCaloriesBurnedRecord>(hc, todayFilter) { kcal += it.energy.inKilocalories } }
                out.put("activeCaloriesToday", kcal)
            }
            if (grantedFor(TotalCaloriesBurnedRecord::class)) {
                var kcal = 0.0
                runCatching { read<TotalCaloriesBurnedRecord>(hc, todayFilter) { kcal += it.energy.inKilocalories } }
                out.put("totalCaloriesToday", kcal)
            }
        }
        val weekFilter = strictRange(weekStart, now, "week")
        if (grantedFor(SleepSessionRecord::class)) {
            var latest: SleepSessionRecord? = null
            runCatching { read<SleepSessionRecord>(hc, weekFilter) { session ->
                if (session.startTime.isBefore(session.endTime) &&
                    (latest == null || session.endTime.isAfter(latest!!.endTime))
                ) latest = session
            } }
            latest?.let {
                out.put("sleepLastMinutes", Duration.between(it.startTime, it.endTime).toMillis() / 60000.0)
                out.put("sleepLastEnd", it.endTime.toString())
            }
        }
        if (grantedFor(RestingHeartRateRecord::class)) {
            var latest: RestingHeartRateRecord? = null
            read<RestingHeartRateRecord>(hc, weekFilter) {
                if (latest == null || it.time.isAfter(latest!!.time)) latest = it
            }
            latest?.let { out.put("restingHeartRate", it.beatsPerMinute) }
        }
        if (grantedFor(HeartRateVariabilityRmssdRecord::class)) {
            var latest: HeartRateVariabilityRmssdRecord? = null
            read<HeartRateVariabilityRmssdRecord>(hc, weekFilter) {
                if (latest == null || it.time.isAfter(latest!!.time)) latest = it
            }
            latest?.let { out.put("hrvRmssdMs", it.heartRateVariabilityMillis) }
        }
        if (grantedFor(OxygenSaturationRecord::class)) {
            var latest: OxygenSaturationRecord? = null
            read<OxygenSaturationRecord>(hc, weekFilter) {
                if (latest == null || it.time.isAfter(latest!!.time)) latest = it
            }
            latest?.let { out.put("spo2", it.percentage.value) }
        }
        if (grantedFor(RespiratoryRateRecord::class)) {
            var latest: RespiratoryRateRecord? = null
            read<RespiratoryRateRecord>(hc, weekFilter) {
                if (latest == null || it.time.isAfter(latest!!.time)) latest = it
            }
            latest?.let { out.put("respiratoryRate", it.rate) }
        }
        if (grantedFor(Vo2MaxRecord::class)) {
            var latest: Vo2MaxRecord? = null
            read<Vo2MaxRecord>(hc, weekFilter) {
                if (latest == null || it.time.isAfter(latest!!.time)) latest = it
            }
            latest?.let { out.put("vo2Max", it.vo2MillilitersPerMinuteKilogram) }
        }
        return out
    }
}

// Encrypted local health history. File name, format, key alias and prefs are
// intentionally identical to the previous zelda.apk, so an in-place upgrade
// keeps the player's history readable; plaintext legacy files migrate in
// place and a decrypt failure never erases data.
object PrivateStore {
    private const val ENCRYPTED_PREFIX = "activity-encrypted-v1:"
    private const val KEY_ALIAS = "activity.private-history.v1"

    private fun file(context: Context) = AtomicFile(File(context.filesDir, "activity-private-v1.json"))
    private fun key(r: JSONObject) =
        JSONArray().put(r.getString("source")).put(r.getString("type")).put(r.getString("id")).toString()
    private fun prefs(context: Context) =
        context.getSharedPreferences("activity-sync-control", Context.MODE_PRIVATE)

    @Synchronized fun generation(context: Context) = prefs(context).getLong("generation", 0L)
    @Synchronized fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)
    @Synchronized fun setEnabled(context: Context, value: Boolean) {
        if (value && enabled(context)) return
        val p = prefs(context)
        check(p.edit().putBoolean("enabled", value).putLong("generation", generation(context) + 1).commit())
    }

    private fun encryptionKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return ENCRYPTED_PREFIX + Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(packed: String): String {
        val parts = packed.removePrefix(ENCRYPTED_PREFIX).split(":", limit = 2)
        require(parts.size == 2) { "Corrupt encrypted history" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, encryptionKey(),
            GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
        )
        return String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }

    private fun writeEncrypted(context: Context, value: JSONObject) {
        val f = file(context)
        val stream = f.startWrite()
        try {
            stream.write(encrypt(value.toString()).toByteArray(Charsets.UTF_8))
            f.finishWrite(stream)
        } catch (e: Exception) {
            f.failWrite(stream)
            throw e
        }
    }

    @Synchronized fun snapshot(context: Context): JSONObject {
        val f = file(context)
        if (!(f.baseFile.exists() || File(f.baseFile.path + ".bak").exists())) {
            return JSONObject().put("version", 1).put("records", JSONArray())
        }
        val raw = f.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
        if (raw.startsWith(ENCRYPTED_PREFIX)) return JSONObject(decrypt(raw))
        val parsed = JSONObject(raw)
        runCatching { writeEncrypted(context, parsed) }
        return parsed
    }

    @Synchronized fun merge(
        context: Context,
        incoming: JSONArray,
        expectedGeneration: Long,
        background: Boolean = false
    ): JSONObject {
        check(generation(context) == expectedGeneration && (!background || enabled(context))) {
            "Sync was cancelled or history cleared"
        }
        val records = snapshot(context).getJSONArray("records")
        val map = LinkedHashMap<String, JSONObject>()
        for (arr in listOf(records, incoming)) {
            for (i in 0 until arr.length()) {
                val r = arr.getJSONObject(i)
                map[key(r)] = r
            }
        }
        require(map.size <= 250000)
        val merged = JSONArray()
        map.values.forEach { merged.put(it) }
        val result = JSONObject().put("version", 1).put("records", merged)
            .put("lastSync", Instant.now().toString())
        writeEncrypted(context, result)
        return result
    }

    @Synchronized fun clear(context: Context) {
        setEnabled(context, false)
        file(context).delete()
    }
}

object BackgroundSync {
    // Same unique work names as the previous zelda.apk, so the upgrade
    // replaces the schedule instead of duplicating it.
    const val UNIQUE_NAME = "activity-background-sync"
    private const val LEGACY_UNIQUE_NAME = "activity-night-sync"

    fun schedule(context: Context) {
        PrivateStore.setEnabled(context, true)
        val request = PeriodicWorkRequestBuilder<HealthSyncWorker>(6, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        val manager = WorkManager.getInstance(context)
        manager.enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        manager.cancelUniqueWork(LEGACY_UNIQUE_NAME)
    }

    fun scheduleIfEnabled(context: Context) {
        if (PrivateStore.enabled(context)) schedule(context)
        else WorkManager.getInstance(context).cancelUniqueWork(LEGACY_UNIQUE_NAME)
    }

    fun cancel(context: Context) {
        val manager = WorkManager.getInstance(context)
        manager.cancelUniqueWork(UNIQUE_NAME)
        manager.cancelUniqueWork(LEGACY_UNIQUE_NAME)
    }
}

class HealthSyncWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = HealthSyncCoordinator.run {
        val context = applicationContext
        if (!PrivateStore.enabled(context)) return@run Result.success()
        if (!ZeldaCloud.hasDeviceToken(context)) return@run Result.success()
        if (HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) {
            return@run Result.success()
        }
        try {
            val hc = HealthConnectClient.getOrCreate(context)
            val granted = hc.permissionController.getGrantedPermissions()
            if (ZeldaHealthPermissions.steps !in granted) return@run Result.success()
            if (ZeldaHealthPermissions.BACKGROUND !in granted) return@run Result.success()
            val generation = PrivateStore.generation(context)
            val daily = HealthReader.dailySteps(hc, 7)
            val incoming = HealthReader.collect(hc, 7, daily)
            PrivateStore.merge(context, incoming, generation, background = true)
            ZeldaCloud.syncDailySteps(context, daily)
            ZeldaWidget.updateAll(context)
            Result.success()
        } catch (e: IOException) {
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        } catch (e: SecurityException) {
            ZeldaCloud.clearDeviceToken(context)
            // Missing background permission or expired pairing: needs the
            // player, retrying in the background cannot fix it.
            Result.success()
        } catch (e: IllegalStateException) {
            // No steps yet, or sync cancelled by clearing history.
            Result.success()
        } catch (e: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}
