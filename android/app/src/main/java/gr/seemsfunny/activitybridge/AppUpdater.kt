package gr.seemsfunny.activitybridge

import android.Manifest
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal object AppUpdater {
    const val ACTION_SHOW_UPDATE = "gr.seemsfunny.activitybridge.SHOW_UPDATE"
    private const val OWNER = "seemsfunny21"
    private const val REPO = "applications"
    private const val API = "https://api.github.com/repos/$OWNER/$REPO/releases/tags/latest"
    private const val METADATA_NAME = "activity-update.json"
    // Installed v2.2 builds accept only the activity.apk URL in update
    // metadata, so activity-update.json keeps pointing there; zelda.apk is
    // the identical signed file under the Ζelda name and is accepted here
    // for future metadata once old builds are gone.
    private const val APK_URL = "https://github.com/$OWNER/$REPO/releases/download/latest/activity.apk"
    private const val ZELDA_APK_URL = "https://github.com/$OWNER/$REPO/releases/download/latest/zelda.apk"
    private const val APK_NAME = "activity-update.apk"
    private const val PREFS = "activity_app_updater"
    private const val LAST_CHECK = "last_check_ms"
    private const val DISMISSED_VERSION = "dismissed_version"
    private const val DISMISSED_AT = "dismissed_at_ms"
    private const val NOTIFIED_VERSION = "notified_version"
    private const val PENDING = "pending_install"
    private const val PENDING_SHA256 = "pending_sha256"
    private const val PENDING_VERSION = "pending_version"
    private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    private const val DISMISS_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val MAX_DOWNLOAD_ATTEMPTS = 2
    private const val CHANNEL_ID = "activity_updates"
    private const val NOTIFICATION_ID = 2101
    private const val UNIQUE_WORK = "activity-update-check"

    private data class UpdateInfo(
        val versionCode: Long,
        val versionName: String,
        val apkUrl: String,
        val sha256: String
    )

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(1, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.HOURS)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    suspend fun check(
        activity: ComponentActivity,
        force: Boolean = false,
        onStatus: ((String) -> Unit)? = null
    ) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(LAST_CHECK, 0L) < CHECK_INTERVAL_MS) return
        if (force) withContext(Dispatchers.Main) { onStatus?.invoke("Έλεγχος για νέα έκδοση Activity...") }

        val result = withContext(Dispatchers.IO) {
            runCatching {
                val update = fetchUpdateInfo()
                prefs.edit().putLong(LAST_CHECK, now).apply()
                update
            }
        }
        val update = result.getOrNull()
        if (update == null) {
            if (force) withContext(Dispatchers.Main) {
                onStatus?.invoke("Δεν ήταν δυνατός ο έλεγχος αναβάθμισης. Δοκίμασε ξανά αργότερα.")
            }
            return
        }
        if (update.versionCode <= installedVersionCode(activity)) {
            if (force) withContext(Dispatchers.Main) {
                onStatus?.invoke("✓ Το Activity είναι ενημερωμένο (έκδοση ${installedVersionName(activity)}).")
            }
            return
        }
        if (!force &&
            prefs.getLong(DISMISSED_VERSION, 0L) == update.versionCode &&
            now - prefs.getLong(DISMISSED_AT, 0L) < DISMISS_INTERVAL_MS
        ) return

        withContext(Dispatchers.Main) {
            if (activity.isFinishing || activity.isDestroyed) return@withContext
            AlertDialog.Builder(activity)
                .setTitle("Αναβάθμιση Activity")
                .setMessage("Υπάρχει διαθέσιμη η έκδοση ${update.versionName}. Με ένα πάτημα θα γίνει λήψη, έλεγχος υπογραφής και εγκατάσταση πάνω στην υπάρχουσα εφαρμογή, κρατώντας τα δεδομένα.")
                .setNegativeButton("Αργότερα") { _, _ ->
                    prefs.edit()
                        .putLong(DISMISSED_VERSION, update.versionCode)
                        .putLong(DISMISSED_AT, System.currentTimeMillis())
                        .apply()
                }
                .setPositiveButton("Λήψη και εγκατάσταση") { _, _ ->
                    activity.lifecycleScope.launch { downloadAndInstall(activity, onStatus) }
                }
                .show()
        }
    }

    suspend fun checkAndNotify(context: Context): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val update = fetchUpdateInfo()
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit().putLong(LAST_CHECK, System.currentTimeMillis()).apply()
            if (update.versionCode <= installedVersionCode(context)) return@runCatching true
            if (prefs.getLong(NOTIFIED_VERSION, 0L) == update.versionCode) return@runCatching true
            if (showNotification(context, update)) {
                prefs.edit().putLong(NOTIFIED_VERSION, update.versionCode).apply()
            }
            true
        }.getOrDefault(false)
    }

    private fun showNotification(context: Context, update: UpdateInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Αναβαθμίσεις Activity", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Ειδοποίηση όταν υπάρχει νέα έκδοση Activity"
                }
            )
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_SHOW_UPDATE
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Νέα έκδοση Activity ${update.versionName}")
            .setContentText("Πάτα για λήψη και εγκατάσταση με ένα tap.")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        return runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    private fun installedVersionCode(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return versionCode(info)
    }

    private fun installedVersionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: installedVersionCode(context).toString()

    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()

    private fun fetchUpdateInfo(): UpdateInfo {
        val release = getJson(API)
        val assets = release.getJSONArray("assets")
        val metadataAsset = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.optString("name") == METADATA_NAME }
            ?: error("Δεν βρέθηκαν στοιχεία αναβάθμισης Activity.")
        val metadata = getJson(cacheBusted(metadataAsset.getString("browser_download_url")))
        val update = UpdateInfo(
            versionCode = metadata.optLong("versionCode", 0L),
            versionName = metadata.optString("versionName", ""),
            apkUrl = metadata.optString("apkUrl"),
            sha256 = metadata.optString("sha256").lowercase()
        )
        require(update.versionCode > 0L && update.versionName.isNotBlank()) { "Μη έγκυρη έκδοση αναβάθμισης." }
        require(update.apkUrl == APK_URL || update.apkUrl == ZELDA_APK_URL) { "Μη έγκυρη διεύθυνση αναβάθμισης." }
        require(update.sha256.matches(Regex("[a-f0-9]{64}"))) { "Μη έγκυρο SHA-256 αναβάθμισης." }
        return update
    }

    private fun cacheBusted(url: String): String =
        url + (if (url.contains("?")) "&" else "?") + "sf_cache=" + System.currentTimeMillis()

    private fun getJson(url: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        connection.setRequestProperty("Cache-Control", "no-cache, no-store")
        connection.setRequestProperty("Pragma", "no-cache")
        return try {
            if (connection.responseCode !in 200..299) error("GitHub HTTP ${connection.responseCode}")
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun apkFile(context: Context) =
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_NAME)

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun certificateDigests(info: PackageInfo): Set<String> {
        val certificates: List<ByteArray> = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners?.map { it.toByteArray() } ?: emptyList()
        } else {
            @Suppress("DEPRECATION") info.signatures?.map { it.toByteArray() } ?: emptyList()
        }
        return certificates.map { bytes ->
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun verifyArchive(context: Context, file: File, update: UpdateInfo) {
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        }
        val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, flags)
            ?: error("Το αρχείο αναβάθμισης δεν αναγνωρίστηκε ως APK.")
        val installed = context.packageManager.getPackageInfo(context.packageName, flags)
        require(archive.packageName == context.packageName) { "Το APK δεν είναι το Activity." }
        require(versionCode(archive) == update.versionCode && versionCode(archive) > versionCode(installed)) {
            "Η έκδοση του APK δεν συμφωνεί με τα στοιχεία αναβάθμισης."
        }
        val archiveCerts = certificateDigests(archive)
        val installedCerts = certificateDigests(installed)
        require(archiveCerts.isNotEmpty() && archiveCerts == installedCerts) {
            "Η υπογραφή του APK δεν είναι ίδια με την εγκατεστημένη εφαρμογή."
        }
    }

    private suspend fun downloadVerified(
        context: Context,
        manager: DownloadManager,
        update: UpdateInfo,
        attempt: Int
    ): File {
        val directory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: error("Δεν βρέθηκε φάκελος λήψης.")
        if (!directory.exists() && !directory.mkdirs()) error("Δεν δημιουργήθηκε φάκελος λήψης.")
        val tempName = "activity-update-$attempt-${System.currentTimeMillis()}.apk"
        val tempFile = File(directory, tempName)
        val request = DownloadManager.Request(Uri.parse(cacheBusted(update.apkUrl)))
            .setTitle("Activity – αναβάθμιση")
            .setDescription("Λήψη νέας έκδοσης")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, tempName)
            .setMimeType("application/vnd.android.package-archive")
            .addRequestHeader("Cache-Control", "no-cache")
        val id = manager.enqueue(request)
        try {
            var completed = false
            for (second in 0 until 600) {
                delay(1_000)
                var status = -1
                var reason = -1
                manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
                    if (cursor != null && cursor.moveToFirst()) {
                        status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    }
                }
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    completed = true
                    break
                }
                if (status == DownloadManager.STATUS_FAILED) error("Η λήψη απέτυχε (κωδικός $reason).")
            }
            if (!completed) error("Η λήψη καθυστέρησε.")
            if (!tempFile.isFile || tempFile.length() <= 0L) error("Το αρχείο αναβάθμισης είναι κενό.")
            if (!sha256(tempFile).equals(update.sha256, ignoreCase = true)) {
                error("Το SHA-256 του APK δεν συμφωνεί.")
            }
            verifyArchive(context, tempFile, update)
            return tempFile
        } catch (e: Exception) {
            manager.remove(id)
            tempFile.delete()
            throw e
        }
    }

    private suspend fun downloadAndInstall(
        activity: ComponentActivity,
        onStatus: ((String) -> Unit)?
    ) = withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        val manager = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        for (attempt in 1..MAX_DOWNLOAD_ATTEMPTS) {
            var downloaded: File? = null
            try {
                withContext(Dispatchers.Main) { onStatus?.invoke("Λήψη και επαλήθευση νέας έκδοσης Activity...") }
                val update = fetchUpdateInfo()
                if (update.versionCode <= installedVersionCode(activity)) {
                    withContext(Dispatchers.Main) { onStatus?.invoke("✓ Το Activity είναι ήδη ενημερωμένο.") }
                    return@withContext
                }
                downloaded = downloadVerified(activity, manager, update, attempt)
                val destination = apkFile(activity)
                if (destination.exists() && !destination.delete()) error("Δεν αντικαταστάθηκε το παλιό αρχείο.")
                if (!downloaded.renameTo(destination)) {
                    downloaded.copyTo(destination, overwrite = true)
                    downloaded.delete()
                }
                if (!sha256(destination).equals(update.sha256, ignoreCase = true)) {
                    destination.delete()
                    error("Απέτυχε ο τελικός έλεγχος SHA-256.")
                }
                verifyArchive(activity, destination, update)
                withContext(Dispatchers.Main) {
                    if (activity.isFinishing || activity.isDestroyed) return@withContext
                    if (!activity.packageManager.canRequestPackageInstalls()) {
                        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                            .putBoolean(PENDING, true)
                            .putString(PENDING_SHA256, update.sha256)
                            .putLong(PENDING_VERSION, update.versionCode)
                            .apply()
                        onStatus?.invoke("Δώσε άδεια εγκατάστασης στο Activity και γύρνα πίσω για να συνεχίσει.")
                        activity.startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                        )
                    } else {
                        onStatus?.invoke("✓ Επαληθεύτηκε. Άνοιγμα εγκατάστασης...")
                        launchInstaller(activity)
                    }
                }
                return@withContext
            } catch (e: CancellationException) {
                downloaded?.delete()
                throw e
            } catch (e: Exception) {
                lastError = e
                downloaded?.delete()
                apkFile(activity).delete()
                if (attempt < MAX_DOWNLOAD_ATTEMPTS) delay(1_500L * attempt)
            }
        }
        withContext(Dispatchers.Main) {
            if (!activity.isFinishing && !activity.isDestroyed) {
                AlertDialog.Builder(activity)
                    .setTitle("Δεν ολοκληρώθηκε η αναβάθμιση")
                    .setMessage("Δεν εγκαταστάθηκε μη επαληθευμένο αρχείο. ${lastError?.message ?: "Δοκίμασε ξανά αργότερα."}")
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    fun installPending(activity: ComponentActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PENDING, false)) return
        if (!activity.packageManager.canRequestPackageInstalls()) return
        val file = apkFile(activity)
        val expected = prefs.getString(PENDING_SHA256, null)
        val version = prefs.getLong(PENDING_VERSION, 0L)
        val valid = file.isFile && expected?.matches(Regex("[a-f0-9]{64}")) == true &&
            runCatching {
                sha256(file).equals(expected, ignoreCase = true) &&
                    run {
                        verifyArchive(activity, file, UpdateInfo(version, "", APK_URL, expected))
                        true
                    }
            }.getOrDefault(false)
        prefs.edit().remove(PENDING).remove(PENDING_SHA256).remove(PENDING_VERSION).apply()
        if (!valid) {
            file.delete()
            return
        }
        launchInstaller(activity)
    }

    private fun launchInstaller(context: Context) {
        val file = apkFile(context)
        if (!file.isFile) return
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        context.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}

internal class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (AppUpdater.checkAndNotify(applicationContext)) Result.success() else Result.retry()
}
