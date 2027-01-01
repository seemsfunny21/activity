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
import androidx.lifecycle.Lifecycle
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

// Self-update for Ζelda only: checks the zeldatraveler "latest" release for
// zelda-update.json, downloads zelda.apk, and installs it only after
// SHA-256, package, version and signing-certificate verification against
// the installed app. Android still owns the final install confirmation.
// Prefs/channel/work names match the previous zelda.apk so no state resets.
internal object AppUpdater {
    const val ACTION_SHOW_UPDATE = "gr.seemsfunny.activitybridge.SHOW_UPDATE"
    private const val API =
        "https://api.github.com/repos/seemsfunny21/zeldatraveler/releases/tags/latest"
    private const val METADATA_NAME = "zelda-update.json"
    private const val APK_URL =
        "https://github.com/seemsfunny21/zeldatraveler/releases/download/latest/zelda.apk"
    private const val APK_NAME = "activity-update.apk"
    private const val PREFS = "activity_app_updater"
    private const val LAST_CHECK = "last_check_ms"
    private const val NOTIFIED_VERSION = "notified_version"
    private const val PENDING = "pending_install"
    private const val PENDING_SHA256 = "pending_sha256"
    private const val PENDING_VERSION = "pending_version"
    private const val MAX_DOWNLOAD_ATTEMPTS = 2
    // After the player dismisses the prompt (or cancels the installer),
    // returning to the app seconds later must not nag again at once; the
    // next real opening still prompts. In-memory only, so a cold start
    // always prompts when a newer version exists.
    private const val PROMPT_COOLDOWN_MS = 60_000L
    // Single prompt gate: exactly one update decision owns the screen at
    // a time. While it is active the host must not load/raise the
    // Chronicle, start Health/pairing/notification prompts, or bring
    // itself in front of the external "allow from this source" Settings
    // screen or the installer. Queued work runs only after the player
    // has decided (Αναβάθμιση through install, or Αργότερα).
    enum class GateState { IDLE, CHECKING, PROMPT, DOWNLOADING, EXTERNAL_PERMISSION, INSTALLER, ERROR_PROMPT }
    @Volatile private var gateState = GateState.IDLE
    private var activeDialog: AlertDialog? = null
    private val pendingResolved = mutableListOf<() -> Unit>()
    @Volatile private var externalPaused = false
    @Volatile private var lastPromptVersion = 0L
    @Volatile private var lastPromptAtMs = 0L

    fun isGateActive(): Boolean = gateState != GateState.IDLE
    fun isExternalActive(): Boolean =
        gateState == GateState.EXTERNAL_PERMISSION || gateState == GateState.INSTALLER

    private fun resolveGate() {
        gateState = GateState.IDLE
        externalPaused = false
        activeDialog = null
        val callbacks = pendingResolved.toList()
        pendingResolved.clear()
        callbacks.forEach { runCatching { it() } }
    }

    private fun queueResolved(onResolved: (() -> Unit)?) {
        if (onResolved != null) pendingResolved.add(onResolved)
    }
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
            UNIQUE_WORK, ExistingPeriodicWorkPolicy.KEEP, request
        )
    }

    // Check on EVERY opening (cold start and every return to the app):
    // no time throttle, so a release published minutes ago is offered at
    // once instead of being hidden by an earlier check. When a newer
    // version exists the player sees a prompt first; the verified
    // download starts only after they tap «Αναβάθμιση». Dismissing it
    // asks again on the next opening (60s cooldown only stops the
    // installer-return resume from nagging immediately).
    fun checkOnLaunch(
        activity: ComponentActivity,
        force: Boolean = false,
        onResolved: (() -> Unit)? = null
    ) {
        // A prompt/download/external screen already owns the decision:
        // queue behind it instead of stacking a second dialog or letting
        // a resume check race the player's tap.
        if (isGateActive()) {
            queueResolved(onResolved)
            return
        }
        gateState = GateState.CHECKING
        queueResolved(onResolved)
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        activity.lifecycleScope.launch {
            val update = withContext(Dispatchers.IO) {
                runCatching {
                    val info = fetchUpdateInfo()
                    prefs.edit().putLong(LAST_CHECK, System.currentTimeMillis()).apply()
                    info
                }.getOrNull()
            }
            if (update == null || update.versionCode <= installedVersionCode(activity) ||
                activity.isFinishing || activity.isDestroyed
            ) {
                resolveGate()
                return@launch
            }
            val now = System.currentTimeMillis()
            if (!force && lastPromptVersion == update.versionCode &&
                now - lastPromptAtMs < PROMPT_COOLDOWN_MS
            ) {
                resolveGate()
                return@launch
            }
            lastPromptVersion = update.versionCode
            lastPromptAtMs = now
            gateState = GateState.PROMPT
            activeDialog = AlertDialog.Builder(activity)
                .setTitle("Νέα έκδοση Ζelda ${update.versionName}")
                .setMessage(
                    "Υπάρχει νεότερη έκδοση της εφαρμογής Ζelda. " +
                        "Πάτα Αναβάθμιση για λήψη και εγκατάσταση, ή Αργότερα για να συνεχίσεις στο παιχνίδι."
                )
                .setCancelable(false)
                .setPositiveButton("Αναβάθμιση") { _, _ ->
                    activeDialog = null
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        gateState = GateState.DOWNLOADING
                        // Download/verify hidden behind the game; only the
                        // installer decision appears when it is ready.
                        activity.lifecycleScope.launch { downloadAndInstall(activity) }
                    } else {
                        resolveGate()
                    }
                }
                .setNegativeButton("Αργότερα") { _, _ -> resolveGate() }
                .show()
            activeDialog?.setCanceledOnTouchOutside(false)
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
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Αναβαθμίσεις Ζelda", NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = "Ειδοποίηση όταν υπάρχει νέα έκδοση Ζelda" }
            )
        }
        val intent = Intent(context, WebAppActivity::class.java).apply {
            action = ACTION_SHOW_UPDATE
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            context, NOTIFICATION_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Νέα έκδοση Ζelda ${update.versionName}")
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

    private fun installedVersionCode(context: Context): Long =
        versionCode(context.packageManager.getPackageInfo(context.packageName, 0))

    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()

    private fun fetchUpdateInfo(): UpdateInfo {
        val release = getJson(API)
        val assets = release.getJSONArray("assets")
        val metadataAsset = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.optString("name") == METADATA_NAME }
            ?: error("Δεν βρέθηκαν στοιχεία αναβάθμισης Ζelda.")
        val metadata = getJson(cacheBusted(metadataAsset.getString("browser_download_url")))
        val update = UpdateInfo(
            versionCode = metadata.optLong("versionCode", 0L),
            versionName = metadata.optString("versionName", ""),
            apkUrl = metadata.optString("apkUrl"),
            sha256 = metadata.optString("sha256").lowercase()
        )
        require(update.versionCode > 0L && update.versionName.isNotBlank()) { "Μη έγκυρη έκδοση αναβάθμισης." }
        require(update.apkUrl == APK_URL) { "Μη έγκυρη διεύθυνση αναβάθμισης." }
        require(update.sha256.matches(Regex("[a-f0-9]{64}"))) { "Μη έγκυρο SHA-256 αναβάθμισης." }
        return update
    }

    private fun cacheBusted(url: String): String =
        url + (if (url.contains("?")) "&" else "?") + "sf_cache=" + System.currentTimeMillis()

    private fun getJson(url: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 6_000
        connection.readTimeout = 8_000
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
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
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
        require(archive.packageName == context.packageName) { "Το APK δεν είναι η Ζelda." }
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
        val tempName = "zelda-update-$attempt-${System.currentTimeMillis()}.apk"
        val tempFile = File(directory, tempName)
        val request = DownloadManager.Request(Uri.parse(cacheBusted(update.apkUrl)))
            .setTitle("Ζelda – αναβάθμιση")
            .setDescription("Λήψη νέας έκδοσης Ζelda")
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

    private suspend fun downloadAndInstall(activity: ComponentActivity) =
        withContext(Dispatchers.IO) {
            var lastError: Exception? = null
            val manager = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            for (attempt in 1..MAX_DOWNLOAD_ATTEMPTS) {
                var downloaded: File? = null
                try {
                    val update = fetchUpdateInfo()
                    if (update.versionCode <= installedVersionCode(activity)) {
                        withContext(Dispatchers.Main) {
                            activeDialog?.dismiss()
                            resolveGate()
                        }
                        return@withContext
                    }
                    downloaded = downloadVerified(activity, manager, update, attempt)
                    val destination = apkFile(activity)
                    if (destination.exists() && !destination.delete()) {
                        error("Δεν αντικαταστάθηκε το παλιό αρχείο.")
                    }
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
                        activeDialog?.dismiss()
                        activeDialog = null
                        if (activity.isFinishing || activity.isDestroyed) {
                            resolveGate()
                            return@withContext
                        }
                        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                            .putBoolean(PENDING, true)
                            .putString(PENDING_SHA256, update.sha256)
                            .putLong(PENDING_VERSION, update.versionCode)
                            .apply()
                        if (!activity.packageManager.canRequestPackageInstalls()) {
                            // External "allow from this source" screen owns
                            // the decision now; the gate stays active until
                            // the player returns, so nothing may cover it.
                            gateState = GateState.EXTERNAL_PERMISSION
                            externalPaused = false
                            activity.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:${activity.packageName}")
                                )
                            )
                        } else {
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
                activeDialog?.dismiss()
                activeDialog = null
                if (!activity.isFinishing && !activity.isDestroyed) {
                    gateState = GateState.ERROR_PROMPT
                    activeDialog = AlertDialog.Builder(activity)
                        .setTitle("Δεν ολοκληρώθηκε η αναβάθμιση")
                        .setMessage(
                            "Δεν εγκαταστάθηκε μη επαληθευμένο αρχείο. " +
                                (lastError?.message ?: "Δοκίμασε ξανά αργότερα.")
                        )
                        .setCancelable(false)
                        .setPositiveButton("OK") { _, _ -> resolveGate() }
                        .show()
                    activeDialog?.setCanceledOnTouchOutside(false)
                } else {
                    resolveGate()
                }
            }
        }

    // Called on every host resume. Returns true when an external update
    // decision (install-permission Settings or installer) was pending and
    // this resume is the player's return from it, so the host must not
    // start another check/sync/prompt in the same resume.
    fun onHostPause() {
        if (isExternalActive()) externalPaused = true
    }

    fun onHostResume(activity: ComponentActivity): Boolean {
        when (gateState) {
            GateState.INSTALLER -> {
                if (!externalPaused) {
                    // Download finished while backgrounded and the
                    // installer launch was blocked: show it now instead
                    // of treating this resume as a cancelled install.
                    val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    if (prefs.getBoolean(PENDING, false)) installPending(activity)
                    else launchInstaller(activity)
                    return true
                }
                // Back from the installer (installed or cancelled): the
                // decision is finished, queued work may run now.
                clearPending(activity)
                resolveGate()
                return true
            }
            GateState.EXTERNAL_PERMISSION -> {
                if (activity.packageManager.canRequestPackageInstalls()) {
                    installPending(activity)
                } else {
                    showInstallPermissionPrompt(activity)
                }
                return true
            }
            GateState.CHECKING, GateState.PROMPT, GateState.DOWNLOADING,
            GateState.ERROR_PROMPT -> return true
            GateState.IDLE -> Unit
        }
        // Cold start after process death inside Settings/installer: a
        // verified pending APK still gets its decision, never silence.
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PENDING, false)) return false
        if (activity.packageManager.canRequestPackageInstalls()) {
            gateState = GateState.INSTALLER
            installPending(activity)
        } else {
            gateState = GateState.EXTERNAL_PERMISSION
            showInstallPermissionPrompt(activity)
        }
        return true
    }

    private fun clearPending(activity: ComponentActivity) {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(PENDING).remove(PENDING_SHA256).remove(PENDING_VERSION).apply()
    }

    private fun showInstallPermissionPrompt(activity: ComponentActivity) {
        if (activity.isFinishing || activity.isDestroyed) {
            resolveGate()
            return
        }
        // The player came back without allowing installs. Keep the
        // decision on screen instead of dropping into the Chronicle:
        // retry the exact Settings toggle, or explicitly postpone.
        gateState = GateState.PROMPT
        activeDialog?.dismiss()
        activeDialog = AlertDialog.Builder(activity)
            .setTitle("Άδεια εγκατάστασης Ζelda")
            .setMessage(
                "Για να εγκατασταθεί η αναβάθμιση, άνοιξε την άδεια και ενεργοποίησε " +
                    "το «Allow from this source» για τη Ζelda. Η οθόνη θα μείνει εκεί " +
                    "μέχρι να επιστρέψεις."
            )
            .setCancelable(false)
            .setPositiveButton("Άνοιγμα άδειας") { _, _ ->
                activeDialog = null
                gateState = GateState.EXTERNAL_PERMISSION
                externalPaused = false
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                )
            }
            .setNegativeButton("Αργότερα") { _, _ ->
                lastPromptAtMs = System.currentTimeMillis()
                resolveGate()
            }
            .show()
        activeDialog?.setCanceledOnTouchOutside(false)
    }

    fun installPending(activity: ComponentActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PENDING, false)) {
            if (isExternalActive()) resolveGate()
            return
        }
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
        if (!valid) {
            clearPending(activity)
            file.delete()
            if (isGateActive()) resolveGate()
            return
        }
        launchInstaller(activity)
    }

    private fun launchInstaller(context: Context) {
        val file = apkFile(context)
        if (!file.isFile) {
            if (isGateActive()) resolveGate()
            return
        }
        gateState = GateState.INSTALLER
        externalPaused = false
        // Background activity launches can be silently blocked. Keep the
        // verified pending APK and launch on the next host resume instead.
        if (context is ComponentActivity &&
            context.lifecycle.currentState != Lifecycle.State.RESUMED
        ) return
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        context.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}

internal class UpdateCheckWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (AppUpdater.checkAndNotify(applicationContext)) Result.success() else Result.retry()
}
