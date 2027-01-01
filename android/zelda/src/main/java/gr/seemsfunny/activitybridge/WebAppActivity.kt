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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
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
    private lateinit var gateOverlay: TextView
    private var widgetTarget: String = ""
    private var pendingStartUrl: String? = null
    private var healthReplyProxy: JavaScriptReplyProxy? = null
    private var firstOpenRequestInFlight = false
    private var lastHealthSyncAt = 0L
    // Prompt priority: update / Health / pairing / notification decisions
    // run one at a time, before and above the Chronicle. While any of
    // them is active, nothing else may load, sync-repair, or bring this
    // activity in front of an external permission/installer screen.
    private var gameLoaded = false
    private var healthPromptActive = false
    private var notificationPromptActive = false
    private var pendingSyncAfterGate = false
    private var pendingHealthRequest = false
    private var pendingPairingIntent: Intent? = null
    private var pendingUpdateForceCheck = false
    private var gateLoadFallback: Runnable? = null

    private fun promptGateActive(): Boolean =
        AppUpdater.isGateActive() || healthPromptActive || notificationPromptActive

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            notificationPromptActive = false
            if (granted && ::webView.isInitialized) {
                webView.evaluateJavascript("window.ZeldaWorldTravel?.syncNativeBattleReminders?.()", null)
            }
            processQueuedAfterGate()
        }

    private val requestHealthPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        val wasFirstOpen = firstOpenRequestInFlight
        firstOpenRequestInFlight = false
        healthPromptActive = false
        if (wasFirstOpen) {
            getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
                .edit().putBoolean("health_permission_asked", true).apply()
        }
        val reply = healthReplyProxy
        healthReplyProxy = null
        if (ZeldaHealthPermissions.steps in granted) {
            BackgroundSync.schedule(this)
            reply?.postMessage("healthPermissionGranted")
        } else {
            reply?.postMessage("healthPermissionDenied")
        }
        // Strict order: Health decision first, then the update decision,
        // and only then does the Chronicle load. Never in parallel.
        if (pendingStartUrl != null && !gameLoaded) {
            runUpdateGateThenLoad()
        } else {
            if (ZeldaHealthPermissions.steps in granted) syncHealthNow()
            processQueuedAfterGate()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetTarget = intent?.getStringExtra(EXTRA_TARGET).orEmpty()
        window.statusBarColor = Color.rgb(36,24,14)
        window.navigationBarColor = Color.rgb(36,24,14)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(36, 24, 14))
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, 3))

        webView = WebView(this).apply {
            setBackgroundColor(Color.rgb(36, 24, 14))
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
        // Opaque native cover while a startup decision is pending: the
        // Chronicle neither shows nor takes taps behind the prompt.
        gateOverlay = TextView(this).apply {
            text = ""
            textSize = 20f
            gravity = android.view.Gravity.CENTER
            setTextColor(Color.rgb(226, 189, 112))
            setBackgroundColor(Color.rgb(36, 24, 14))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
        }
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(36, 24, 14))
            addView(root, FrameLayout.LayoutParams(-1, -1))
            addView(gateOverlay, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(frame)
        frame.requestApplyInsets()

        BackgroundSync.scheduleIfEnabled(this)
        AppUpdater.schedule(this)
        startWithPermissionGate()
    }

    // Startup order, strictly one decision at a time:
    //   1. Health Connect permission (first opening only)
    //   2. Update prompt / install-permission / installer
    //   3. Chronicle load
    // Pairing repair, step sync and notification permission queue behind
    // the gate, so none of them can cover an external prompt screen.
    private fun startWithPermissionGate() {
        pendingStartUrl = ZELDA_URL
        val asked = getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
            .getBoolean("health_permission_asked", false)
        if (asked ||
            HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE
        ) {
            runUpdateGateThenLoad()
            return
        }
        lifecycleScope.launch {
            val granted = runCatching {
                HealthConnectClient.getOrCreate(this@WebAppActivity)
                    .permissionController.getGrantedPermissions()
            }.getOrDefault(emptySet())
            val missing = ZeldaHealthPermissions.all - granted
            if (missing.isEmpty()) {
                getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
                    .edit().putBoolean("health_permission_asked", true).apply()
                BackgroundSync.schedule(this@WebAppActivity)
                runUpdateGateThenLoad()
            } else {
                firstOpenRequestInFlight = true
                healthPromptActive = true
                requestHealthPermissions.launch(missing)
            }
        }
    }

    private fun runUpdateGateThenLoad() {
        // Cache/Chronicle first: load immediately, update check hidden in
        // parallel. Only a real decision prompt becomes modal; no black
        // checking screen and no serial network wait before the game.
        loadPendingGame()
        AppUpdater.checkOnLaunch(this) { processQueuedAfterGate() }
    }

    private fun loadPendingGame() {
        if (gameLoaded || !::webView.isInitialized || isFinishing || isDestroyed) return
        gameLoaded = true
        val url = pendingStartUrl ?: ZELDA_URL
        pendingStartUrl = null
        if (::gateOverlay.isInitialized) gateOverlay.visibility = View.GONE
        pendingSyncAfterGate = true
        webView.loadUrl(url)
        webView.requestFocus()
    }

    // Runs only when no prompt decision is active. Order: queued pairing
    // intent, queued Health request, forced update check, step sync,
    // widget target, notification permission.
    private fun processQueuedAfterGate() {
        if (promptGateActive() || isFinishing || isDestroyed) return
        if (!gameLoaded) {
            loadPendingGame()
            return
        }
        pendingPairingIntent?.let { queued ->
            pendingPairingIntent = null
            runCatching { startActivity(queued) }
            return
        }
        if (pendingHealthRequest) {
            pendingHealthRequest = false
            launchHealthPermissionRequest()
            return
        }
        if (pendingUpdateForceCheck) {
            pendingUpdateForceCheck = false
            AppUpdater.checkOnLaunch(this, force = true) { processQueuedAfterGate() }
            return
        }
        if (pendingSyncAfterGate) {
            pendingSyncAfterGate = false
            syncHealthNow(force = true)
        }
        if (::webView.isInitialized) openWidgetTarget(webView)
        requestBattleNotificationsIfNeeded()
    }

    private fun launchHealthPermissionRequest() {
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            healthReplyProxy?.postMessage("healthPermissionDenied")
            healthReplyProxy = null
            processQueuedAfterGate()
            return
        }
        lifecycleScope.launch {
            val granted = runCatching {
                HealthConnectClient.getOrCreate(this@WebAppActivity)
                    .permissionController.getGrantedPermissions()
            }.getOrDefault(emptySet())
            val missing = ZeldaHealthPermissions.all - granted
            if (missing.isEmpty()) {
                BackgroundSync.schedule(this@WebAppActivity)
                healthReplyProxy?.postMessage("healthPermissionGranted")
                healthReplyProxy = null
                syncHealthNow()
                processQueuedAfterGate()
            } else {
                healthPromptActive = true
                requestHealthPermissions.launch(missing)
            }
        }
    }

    // Best-effort: upload daily step totals (only when paired) and refresh
    // the encrypted local history (sleep, vitals, distance...). Failure
    // never blocks or disturbs the game.
    private fun syncHealthNow(force: Boolean = false) {
        if (promptGateActive()) {
            // Sync repair can trigger the pairing intent; it must never
            // run while an update/Health decision owns the screen.
            pendingSyncAfterGate = true
            return
        }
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
                if (promptGateActive()) {
                    gameLoaded = false
                    pendingStartUrl = ZELDA_URL
                } else {
                    view.loadUrl(ZELDA_URL)
                }
                return true
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val uri = request.url
                if (uri.scheme == "intent") {
                    if (promptGateActive()) {
                        // Pairing repair must not raise this activity over
                        // the external allow/installer screen.
                        runCatching {
                            val queued = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                            val target = queued.data
                            if (target?.scheme == "seemsfunnyactivity" &&
                                target.host in setOf("zelda-connect", "steps")
                            ) {
                                queued.setPackage(packageName)
                                queued.addFlags(
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                                )
                                pendingPairingIntent = queued
                            }
                        }
                        return true
                    }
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
                    val pairing = Intent(Intent.ACTION_VIEW, uri)
                        .setPackage(packageName)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    if (promptGateActive()) {
                        pendingPairingIntent = pairing
                    } else {
                        runCatching { startActivity(pairing) }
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
                    healthReplyProxy = replyProxy
                    if (promptGateActive()) {
                        pendingHealthRequest = true
                    } else {
                        launchHealthPermissionRequest()
                    }
                }
                data.startsWith("pairDevice:") -> {
                    // Hidden pairing inside the game: exchange the code
                    // without opening a separate (black) pairing screen.
                    val code = data.substringAfter("pairDevice:")
                    lifecycleScope.launch {
                        val ok = runCatching {
                            withContext(Dispatchers.IO) {
                                ZeldaCloud.exchangeDevicePairCode(this@WebAppActivity, code)
                            }
                        }.isSuccess
                        if (ok) {
                            BackgroundSync.schedule(this@WebAppActivity)
                            syncHealthNow(force = true)
                            replyProxy.postMessage(
                                "devicePaired:" + ZeldaCloud.deviceTokenForWeb(this@WebAppActivity)
                            )
                        } else {
                            replyProxy.postMessage("devicePairFailed")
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
        if (promptGateActive() || !gameLoaded) return
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        val prefs = getSharedPreferences("zelda-battle-notifications", MODE_PRIVATE)
        if (prefs.getBoolean("permission_asked", false)) return
        prefs.edit().putBoolean("permission_asked", true).apply()
        notificationPromptActive = true
        requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == AppUpdater.ACTION_SHOW_UPDATE) {
            if (promptGateActive()) {
                pendingUpdateForceCheck = true
            } else {
                AppUpdater.checkOnLaunch(this, force = true) { processQueuedAfterGate() }
            }
        }
        widgetTarget = intent.getStringExtra(EXTRA_TARGET).orEmpty()
        if (::webView.isInitialized && !promptGateActive()) openWidgetTarget(webView)
    }

    private fun openWidgetTarget(view: WebView) {
        if (promptGateActive() || !gameLoaded) return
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
        AppUpdater.onHostPause()
        if (::webView.isInitialized) webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // Return from the external allow/installer screen is handled
        // first and alone: no second check, sync, pairing or focus may
        // race the player's decision in the same resume.
        val externalHandled = AppUpdater.onHostResume(this)
        if (::webView.isInitialized) webView.onResume()
        if (externalHandled || promptGateActive()) return
        if (!gameLoaded) return
        // Every return is an opening: offer the update first, sync steps
        // only after that decision resolves.
        pendingSyncAfterGate = true
        AppUpdater.checkOnLaunch(this) { processQueuedAfterGate() }
        if (::webView.isInitialized) webView.requestFocus()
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
        gateLoadFallback?.let { if (::gateOverlay.isInitialized) gateOverlay.removeCallbacks(it) }
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.webChromeClient = null
            webView.webViewClient = WebViewClient()
            webView.destroy()
        }
        super.onDestroy()
    }
}
