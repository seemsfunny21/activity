package gr.seemsfunny.activitybridge

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// Ζelda launcher activity: opens straight into Zelda Traveler.
// First opening (fresh install or first opening of this rebuilt version)
// asks for the Health Connect permissions BEFORE the game page loads, so
// nothing of the intro/login appears first. Grant or refusal alike, the
// game then opens; a refusal is never re-asked on launch — the player can
// grant later from Ρυθμίσεις → Βήματα inside the game.
class WebAppActivity : ComponentActivity() {
    companion object {
        const val EXTRA_APP = "gr.seemsfunny.activitybridge.EXTRA_APP"
        const val APP_ZELDA = "zelda"
        const val EXTRA_TARGET = "gr.seemsfunny.activitybridge.EXTRA_TARGET"
        private const val ZELDA_URL = "https://seemsfunny21.github.io/zeldatraveler/"
        private const val TRUSTED_ORIGIN = "https://seemsfunny21.github.io"
        private const val TRUSTED_HOST = "seemsfunny21.github.io"
        private const val TRUSTED_PATH = "/zeldatraveler/"
        private const val PERMISSION_PREFS = "zelda-health-permissions"
    }

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private var widgetTarget: String = ""
    private var pendingStartUrl: String? = null
    private var healthReplyProxy: JavaScriptReplyProxy? = null
    private var firstOpenRequestInFlight = false
    private var lastHealthSyncAt = 0L

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted && ::webView.isInitialized) {
                webView.evaluateJavascript("window.ZeldaWorldTravel?.syncNativeBattleReminders?.()", null)
            }
        }

    private val requestHealthPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        val wasFirstOpen = firstOpenRequestInFlight
        firstOpenRequestInFlight = false
        if (wasFirstOpen) {
            getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
                .edit().putBoolean("health_permission_asked", true).apply()
        }
        val reply = healthReplyProxy
        healthReplyProxy = null
        // The game loads only after the permission answer, granted or not.
        pendingStartUrl?.let { url ->
            pendingStartUrl = null
            if (::webView.isInitialized) webView.loadUrl(url)
        }
        if (ZeldaHealthPermissions.steps in granted) {
            BackgroundSync.schedule(this)
            reply?.postMessage("healthPermissionGranted")
            syncHealthNow()
        } else {
            reply?.postMessage("healthPermissionDenied")
        }
        AppUpdater.checkOnLaunch(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetTarget = intent?.getStringExtra(EXTRA_TARGET).orEmpty()
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.VISIBLE
            isClickable = false
            isFocusable = false
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, 3))

        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isFocusable = true
            isFocusableInTouchMode = true
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (!view.isFocused) view.requestFocus()
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
        }
        configureWebView()
        installBridge()
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        webView.requestFocus()
        setContentView(root)
        root.requestApplyInsets()

        BackgroundSync.scheduleIfEnabled(this)
        AppUpdater.schedule(this)
        startWithPermissionGate()
    }

    // First-open gate: ask once, before any page load. Later openings load
    // immediately whether the player granted or refused.
    private fun startWithPermissionGate() {
        val asked = getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
            .getBoolean("health_permission_asked", false)
        if (asked ||
            HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE
        ) {
            webView.loadUrl(ZELDA_URL)
            AppUpdater.checkOnLaunch(this)
            syncHealthNow()
            return
        }
        pendingStartUrl = ZELDA_URL
        lifecycleScope.launch {
            val granted = runCatching {
                HealthConnectClient.getOrCreate(this@WebAppActivity)
                    .permissionController.getGrantedPermissions()
            }.getOrDefault(emptySet())
            val missing = ZeldaHealthPermissions.all - granted
            if (missing.isEmpty()) {
                getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
                    .edit().putBoolean("health_permission_asked", true).apply()
                pendingStartUrl = null
                webView.loadUrl(ZELDA_URL)
                BackgroundSync.schedule(this@WebAppActivity)
                AppUpdater.checkOnLaunch(this@WebAppActivity)
                syncHealthNow()
            } else {
                firstOpenRequestInFlight = true
                requestHealthPermissions.launch(missing)
            }
        }
    }

    // Best-effort: upload daily step totals (only when paired) and refresh
    // the encrypted local history (sleep, vitals, distance...). Failure
    // never blocks or disturbs the game.
    private fun syncHealthNow(force: Boolean = false) {
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            notifyStepsSyncResult(false, "unavailable", 0); return
        }
        val now = System.currentTimeMillis()
        if (!force && now - lastHealthSyncAt < 20_000) return
        lastHealthSyncAt = now
        lifecycleScope.launch {
            try {
                val client = HealthConnectClient.getOrCreate(this@WebAppActivity)
                val granted = client.permissionController.getGrantedPermissions()
                if (ZeldaHealthPermissions.steps !in granted) {
                    notifyStepsSyncResult(false, "permission", 0); return@launch
                }
                if (!ZeldaCloud.hasDeviceToken(this@WebAppActivity)) {
                    notifyStepsSyncResult(false, "unpaired", 0); return@launch
                }
                var saved = 0
                HealthSyncCoordinator.run {
                    withContext(Dispatchers.IO) {
                        val daily = HealthReader.dailySteps(client, 7)
                        saved = ZeldaCloud.syncDailySteps(this@WebAppActivity, daily)
                        val generation = PrivateStore.generation(this@WebAppActivity)
                        val incoming = HealthReader.collect(client, 7, daily)
                        PrivateStore.merge(this@WebAppActivity, incoming, generation)
                    }
                }
                ZeldaWidget.updateAll(this@WebAppActivity)
                notifyStepsSyncResult(true, "ok", saved)
            } catch (e: SecurityException) {
                ZeldaCloud.clearDeviceToken(this@WebAppActivity)
                notifyStepsSyncResult(false, "pairing_expired", 0)
            } catch (_: Exception) {
                notifyStepsSyncResult(false, "error", 0)
            }
        }
    }

    private fun notifyStepsSyncResult(ok: Boolean, reason: String, saved: Int) {
        if (!::webView.isInitialized) return
        val payload = JSONObject().put("ok", ok).put("reason", reason).put("saved", saved)
        webView.post {
            webView.evaluateJavascript(
                "window.__ztNativeStepsSyncResult&&window.__ztNativeStepsSyncResult($payload)", null
            )
        }
    }

    private fun configureWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            // Games handle their own layout; browser zoom gestures can delay
            // or swallow taps, especially on rotated battle cards.
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = false
            // Logo and boss videos must start without an extra native tap.
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, false)
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                progress.visibility = View.GONE
                super.onPageFinished(view, url)
                openWidgetTarget(view)
                requestBattleNotificationsIfNeeded()
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) showLoadError(view)
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request.isForMainFrame && errorResponse.statusCode >= 400) showLoadError(view)
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: android.webkit.RenderProcessGoneDetail
            ): Boolean {
                progress.visibility = View.VISIBLE
                view.loadUrl(ZELDA_URL)
                return true
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val uri = request.url
                if (uri.scheme == "intent") {
                    runCatching {
                        val nativeIntent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                        val target = nativeIntent.data
                        if (nativeIntent.getPackage() != null &&
                            nativeIntent.getPackage() != packageName
                        ) return true
                        if (target?.scheme != "seemsfunnyactivity" ||
                            target.host !in setOf("zelda-connect", "steps")
                        ) return true
                        nativeIntent.setPackage(packageName)
                        nativeIntent.addFlags(
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                        startActivity(nativeIntent)
                    }
                    return true
                }
                if (uri.scheme == "seemsfunnyactivity") {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, uri)
                                .setPackage(packageName)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                    }
                    return true
                }
                // Only the game itself stays inside the app.
                if (uri.scheme == "https" && uri.host == TRUSTED_HOST &&
                    uri.path?.startsWith(TRUSTED_PATH) == true
                ) return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                return true
            }
        }
    }

    // Origin-scoped bridge: only the main Zelda page can talk to native.
    // Message names/replies are the established web contract, unchanged.
    private fun installBridge() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        WebViewCompat.addWebMessageListener(
            webView,
            "ZeldaNative",
            setOf(TRUSTED_ORIGIN)
        ) { _, message, sourceOrigin, isMainFrame, replyProxy ->
            if (!isMainFrame || sourceOrigin.host != TRUSTED_HOST) return@addWebMessageListener
            val data = message.data.orEmpty()
            when {
                // Silent status check (e.g. settings tick after reopen):
                // report the real Health Connect steps permission only.
                // Never shows a prompt and never starts a sync.
                data == "checkHealthPermission" -> {
                    if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
                        replyProxy.postMessage("healthPermissionDenied")
                    } else {
                        lifecycleScope.launch {
                            val granted = runCatching {
                                HealthConnectClient.getOrCreate(this@WebAppActivity)
                                    .permissionController.getGrantedPermissions()
                            }.getOrDefault(emptySet())
                            replyProxy.postMessage(
                                if (ZeldaHealthPermissions.steps in granted) {
                                    "healthPermissionGranted"
                                } else {
                                    "healthPermissionDenied"
                                }
                            )
                        }
                    }
                }
                // Ρυθμίσεις → Βήματα: ask for whatever is still missing.
                data == "openHealthConnectSettings" -> {
                    if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
                        replyProxy.postMessage("healthPermissionDenied")
                    } else {
                        healthReplyProxy = replyProxy
                        lifecycleScope.launch {
                            val granted = runCatching {
                                HealthConnectClient.getOrCreate(this@WebAppActivity)
                                    .permissionController.getGrantedPermissions()
                            }.getOrDefault(emptySet())
                            val missing = ZeldaHealthPermissions.all - granted
                            if (missing.isEmpty()) {
                                healthReplyProxy = null
                                BackgroundSync.schedule(this@WebAppActivity)
                                replyProxy.postMessage("healthPermissionGranted")
                                syncHealthNow()
                            } else {
                                requestHealthPermissions.launch(missing)
                            }
                        }
                    }
                }
                data == "syncStepsNow" -> {
                    // Web game resumed/became visible or saw stale totals:
                    // upload Health Connect steps now (throttled above).
                    syncHealthNow(force = true)
                    replyProxy.postMessage("stepsSyncRequested")
                }
                data == "getDeviceToken" ->
                    replyProxy.postMessage(ZeldaCloud.deviceTokenForWeb(this))
                data == "getSessionTokens" ->
                    replyProxy.postMessage(
                        JSONObject()
                            .put("deviceToken", ZeldaCloud.deviceTokenForWeb(this))
                            .put("playerToken", ZeldaCloud.playerTokenForWeb(this))
                            .toString()
                    )
                data == "getHealthSummary" -> {
                    if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
                        replyProxy.postMessage(JSONObject().put("available", false).toString())
                    } else {
                        lifecycleScope.launch {
                            val summary = runCatching {
                                withContext(Dispatchers.IO) {
                                    HealthReader.summary(
                                        HealthConnectClient.getOrCreate(this@WebAppActivity)
                                    )
                                }
                            }.getOrElse { JSONObject().put("available", false) }
                            replyProxy.postMessage(summary.put("available", true).toString())
                        }
                    }
                }
                data.startsWith("setBattleReminderCount:") -> {
                    val count = data.substringAfter("setBattleReminderCount:").toIntOrNull()
                    if (count != null) ZeldaBattleReminderWorker.update(this, count)
                    replyProxy.postMessage("battleRemindersUpdated")
                }
                data.startsWith("savePlayerToken:") -> {
                    try {
                        ZeldaCloud.savePlayerTokenFromWeb(
                            this, data.substringAfter("savePlayerToken:")
                        )
                        replyProxy.postMessage("playerTokenSaved")
                    } catch (_: Exception) {
                        replyProxy.postMessage("playerTokenSaveFailed")
                    }
                }
                data.startsWith("saveWidgetGoal:") -> {
                    val goal = data.substringAfter("saveWidgetGoal:").toLongOrNull()
                    if (goal != null) ZeldaWidget.saveGoal(this, goal)
                    replyProxy.postMessage("widgetGoalSaved")
                }
                data.startsWith("saveWidgetState:") -> {
                    val payload = data.removePrefix("saveWidgetState:")
                    if (payload.trimStart().startsWith("{")) {
                        ZeldaWidget.saveStateJson(this, payload)
                    } else {
                        val parts = payload.split(":", limit = 3)
                        fun decode(value: String?) = try {
                            java.net.URLDecoder.decode(value.orEmpty(), "UTF-8")
                        } catch (_: Exception) { "" }
                        ZeldaWidget.saveState(
                            this,
                            parts.getOrNull(0)?.toLongOrNull() ?: 0L,
                            decode(parts.getOrNull(1)),
                            decode(parts.getOrNull(2))
                        )
                    }
                    replyProxy.postMessage("widgetStateSaved")
                }
                data == "clearWidgetState" -> {
                    ZeldaWidget.clearState(this)
                    replyProxy.postMessage("widgetStateCleared")
                }
                data == "clearPlayerToken" -> {
                    ZeldaCloud.clearPlayerToken(this)
                    ZeldaBattleReminderWorker.update(this, 0)
                    // Logout also clears the previous player's widget.
                    ZeldaWidget.clearState(this)
                    replyProxy.postMessage("playerTokenCleared")
                }
            }
        }
    }

    private fun requestBattleNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        val prefs = getSharedPreferences("zelda-battle-notifications", MODE_PRIVATE)
        if (prefs.getBoolean("permission_asked", false)) return
        prefs.edit().putBoolean("permission_asked", true).apply()
        requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == AppUpdater.ACTION_SHOW_UPDATE) {
            AppUpdater.checkOnLaunch(this, force = true)
        }
        widgetTarget = intent.getStringExtra(EXTRA_TARGET).orEmpty()
        if (::webView.isInitialized) openWidgetTarget(webView)
    }

    private fun openWidgetTarget(view: WebView) {
        val target = widgetTarget
        if (target.isBlank()) return
        widgetTarget = ""
        val script = when (target) {
            "map" -> "document.querySelector('.nav-btn[data-tab=\"map\"]')?.click();"
            "missions" -> "document.querySelector('.nav-btn[data-tab=\"missions\"]')?.click();"
            "chronicle" -> "document.querySelector('.nav-btn[data-tab=\"chronicle\"]')?.click();"
            "battle" ->
                "document.querySelector('.nav-btn[data-tab=\"map\"]')?.click(); " +
                    "window.ZeldaWorldTravel?.openNextQueuedEncounter?.();"
            else -> return
        }
        view.postDelayed({ view.evaluateJavascript(script, null) }, 700)
        view.postDelayed({ view.evaluateJavascript(script, null) }, 2200)
    }

    override fun onPause() {
        if (::webView.isInitialized) webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        AppUpdater.installPending(this)
        // Every return to the app is an opening: offer a newer Ζelda
        // version here too, not only on cold start.
        AppUpdater.checkOnLaunch(this)
        // Returning to the game must sync steps, not only a cold start:
        // the background worker needs a separate permission grant.
        syncHealthNow()
        if (::webView.isInitialized) {
            webView.onResume()
            webView.requestFocus()
        }
    }

    private fun showLoadError(view: WebView) {
        progress.visibility = View.GONE
        val html = """
            <!doctype html><html lang="el"><meta name="viewport" content="width=device-width,initial-scale=1">
            <body style="margin:0;background:#07111f;color:#e5edf6;font:16px sans-serif;display:grid;min-height:100vh;place-items:center;text-align:center">
              <main style="padding:28px;max-width:420px">
                <h2 style="color:#e2bd70">Δεν φορτώθηκε η εφαρμογή</h2>
                <p>Ελέγξτε τη σύνδεση στο διαδίκτυο και δοκιμάστε ξανά.</p>
                <a href="$ZELDA_URL" style="display:inline-block;margin-top:12px;padding:13px 22px;border-radius:10px;background:#b58a43;color:#07111f;text-decoration:none;font-weight:bold">Επανάληψη φόρτωσης</a>
              </main>
            </body></html>
        """.trimIndent()
        view.loadDataWithBaseURL(ZELDA_URL, html, "text/html", "UTF-8", null)
    }

    @Deprecated("Deprecated in Android API; retained for WebView history navigation")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.webChromeClient = null
            webView.webViewClient = WebViewClient()
            webView.destroy()
        }
        super.onDestroy()
    }
}
