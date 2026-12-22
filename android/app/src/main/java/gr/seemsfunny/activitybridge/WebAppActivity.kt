package gr.seemsfunny.activitybridge

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.webkit.WebViewFeature

class WebAppActivity : ComponentActivity() {
    companion object {
        const val EXTRA_APP = "gr.seemsfunny.activitybridge.EXTRA_APP"
        const val APP_VOLTES = "voltes"
        const val APP_ZELDA = "zelda"
        const val EXTRA_TARGET = "gr.seemsfunny.activitybridge.EXTRA_TARGET"

        private const val VOLTES_URL = "https://seemsfunny21.github.io/voltes/"
        private const val ZELDA_URL = "https://seemsfunny21.github.io/zeldatraveler/"
    }

    private var healthReplyProxy: androidx.webkit.JavaScriptReplyProxy? = null
    private val requestBattleNotificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && ::webView.isInitialized) webView.evaluateJavascript("window.ZeldaWorldTravel?.syncNativeBattleReminders?.()", null)
    }
    private val stepsPermission = HealthPermission.getReadPermission(StepsRecord::class)
    private val backgroundPermission = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
    private val requestHealthPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        val reply = healthReplyProxy
        healthReplyProxy = null
        // First-open gate: intro/login load only after the permission answer,
        // granted or denied alike.
        pendingStartUrl?.let { url -> pendingStartUrl = null; if (::webView.isInitialized) webView.loadUrl(url) }
        if (BuildConfig.DIRECT_ZELDA) checkForZeldaUpdate(force = true)
        if (stepsPermission in granted) {
            BackgroundSync.schedule(this)
            reply?.postMessage("healthPermissionGranted")
            // Best-effort immediate sync; permission itself is already granted
            // even if the account is not paired yet.
            lifecycleScope.launch {
                runCatching {
                    val client = HealthConnectClient.getOrCreate(this@WebAppActivity)
                    withContext(Dispatchers.IO) {
                        ActivityCloud.syncZeldaDailySteps(this@WebAppActivity, client, 7)
                    }
                }
            }
        } else {
            reply?.postMessage("healthPermissionDenied")
        }
    }
    private var pendingStartUrl: String? = null
    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private var widgetTarget: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = intent.getStringExtra(EXTRA_APP) ?: APP_ZELDA
        widgetTarget = intent.getStringExtra(EXTRA_TARGET).orEmpty()
        val (title, startUrl) = when (app) {
            APP_VOLTES -> "Ποδηλασία" to VOLTES_URL
            APP_ZELDA -> "Zelda Traveler" to ZELDA_URL
            else -> {
                finish()
                return
            }
        }

        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.VISIBLE
        }
        progress.isClickable = false
        progress.isFocusable = false
        root.addView(progress, LinearLayout.LayoutParams(-1, 3))

        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isEnabled = true
            isClickable = true
            isLongClickable = false
            isFocusable = true
            isFocusableInTouchMode = true
            // Keep the WebView as the touch target inside the native container.
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        if (!view.isFocused) view.requestFocus()
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                false
            }
        }
        if (app == APP_ZELDA && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            // Origin-scoped message bridge: only the main Zelda page can request
            // its paired device token. Cross-origin frames never receive it.
            WebViewCompat.addWebMessageListener(
                webView,
                "ZeldaNative",
                setOf("https://seemsfunny21.github.io")
            ) { _, message, sourceOrigin, isMainFrame, replyProxy ->
                if (isMainFrame && sourceOrigin.host == "seemsfunny21.github.io") {
                    val messageData = message.data.orEmpty()
                    when {
                        messageData == "openHealthConnectSettings" -> {
                            // Ask Health Connect directly from the game screen:
                            // steps + background read, no detour through the
                            // native settings panel and no stuck web note.
                            if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
                                replyProxy.postMessage("healthPermissionDenied")
                            } else {
                                healthReplyProxy = replyProxy
                                lifecycleScope.launch {
                                    val granted = runCatching {
                                        HealthConnectClient.getOrCreate(this@WebAppActivity)
                                            .permissionController.getGrantedPermissions()
                                    }.getOrDefault(emptySet())
                                    if (stepsPermission in granted && backgroundPermission in granted) {
                                        healthReplyProxy = null
                                        BackgroundSync.schedule(this@WebAppActivity)
                                        replyProxy.postMessage("healthPermissionGranted")
                                    } else {
                                        requestHealthPermissions.launch(
                                            setOf(stepsPermission, backgroundPermission)
                                        )
                                    }
                                }
                            }
                        }
                        messageData == "getDeviceToken" ->
                            replyProxy.postMessage(ActivityCloud.getZeldaDeviceTokenForWeb(this))
                        messageData == "getSessionTokens" ->
                            replyProxy.postMessage(
                                org.json.JSONObject()
                                    .put("deviceToken", ActivityCloud.getZeldaDeviceTokenForWeb(this))
                                    .put("playerToken", ActivityCloud.getZeldaPlayerTokenForWeb(this))
                                    .toString()
                            )
                        messageData.startsWith("setBattleReminderCount:") -> {
                            val count = messageData.substringAfter("setBattleReminderCount:").toIntOrNull()
                            if (count != null) ZeldaBattleReminderWorker.update(this, count)
                            replyProxy.postMessage("battleRemindersUpdated")
                        }
                        messageData.startsWith("savePlayerToken:") -> {
                            val token = messageData.substringAfter("savePlayerToken:")
                            try {
                                ActivityCloud.saveZeldaPlayerTokenFromWeb(this, token)
                                replyProxy.postMessage("playerTokenSaved")
                            } catch (_: Exception) {
                                replyProxy.postMessage("playerTokenSaveFailed")
                            }
                        }
                        messageData.startsWith("saveWidgetGoal:") -> {
                            val goal = messageData.substringAfter("saveWidgetGoal:").toLongOrNull()
                            if (goal != null) ZeldaWidget.saveGoal(this, goal)
                            replyProxy.postMessage("widgetGoalSaved")
                        }
                        messageData.startsWith("saveWidgetState:") -> {
                            val payload = messageData.removePrefix("saveWidgetState:")
                            if (payload.trimStart().startsWith("{")) {
                                ZeldaWidget.saveStateJson(this, payload)
                            } else {
                                // Legacy saveWidgetState:<goal>:<chapter>:<area>
                                val parts = payload.split(":", limit = 3)
                                val goal = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                                fun decode(value: String?) = try {
                                    java.net.URLDecoder.decode(value.orEmpty(), "UTF-8")
                                } catch (_: Exception) { "" }
                                ZeldaWidget.saveState(
                                    this, goal, decode(parts.getOrNull(1)), decode(parts.getOrNull(2))
                                )
                            }
                            replyProxy.postMessage("widgetStateSaved")
                        }
                        messageData == "clearWidgetState" -> {
                            ZeldaWidget.clearState(this)
                            replyProxy.postMessage("widgetStateCleared")
                        }
                        messageData == "clearPlayerToken" -> {
                            ActivityCloud.clearZeldaPlayerTokenFromWeb(this)
                            ZeldaBattleReminderWorker.update(this, 0)
                            // Logout must also clear the previous player's
                            // widget, even if the web side sends no
                            // separate clearWidgetState message.
                            ZeldaWidget.clearState(this)
                            replyProxy.postMessage("playerTokenCleared")
                        }
                    }
                }
            }
        }
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            // Games handle their own layout; browser zoom gestures can delay or
            // swallow taps, especially on rotated battle cards.
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = false
            // Logo and boss videos must start without an extra native tap.
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, false)
        }
        if (app == APP_ZELDA) {
            BackgroundSync.scheduleIfEnabled(this)
            AppUpdater.schedule(this)
            lifecycleScope.launch {
                runCatching {
                    if (HealthConnectClient.getSdkStatus(this@WebAppActivity) == HealthConnectClient.SDK_AVAILABLE) {
                        val client = HealthConnectClient.getOrCreate(this@WebAppActivity)
                        val granted = client.permissionController.getGrantedPermissions()
                        if (stepsPermission in granted) {
                            withContext(Dispatchers.IO) {
                                ActivityCloud.syncZeldaDailySteps(this@WebAppActivity, client, 7)
                            }
                        }
                    }
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                if (newProgress >= 100) progress.visibility = View.GONE
                else if (progress.visibility != View.VISIBLE) progress.visibility = View.VISIBLE
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                progress.visibility = View.GONE
                super.onPageFinished(view, url)
                openWidgetTarget(view)
                if (BuildConfig.DIRECT_ZELDA) requestBattleNotificationsIfNeeded()
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) showLoadError(view, startUrl)
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: android.webkit.WebResourceResponse
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                    showLoadError(view, startUrl)
                }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: android.webkit.RenderProcessGoneDetail
            ): Boolean {
                // Recover a crashed renderer by reloading the canonical app
                // instead of leaving a frozen, untappable page.
                progress.visibility = View.VISIBLE
                view.loadUrl(startUrl)
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.scheme == "intent") {
                    try {
                        val nativeIntent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                        val target = nativeIntent.data
                        if (nativeIntent.getPackage() != null && nativeIntent.getPackage() != packageName) return true
                        if (target?.scheme != "seemsfunnyactivity" ||
                            target.host !in setOf("connect", "zelda-connect", "steps")) return true
                        nativeIntent.setPackage(packageName)
                        nativeIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        startActivity(nativeIntent)
                    } catch (_: Exception) {
                        // Keep the Zelda session intact if the native hand-off is unavailable.
                    }
                    return true
                }
                if (uri.scheme == "seemsfunnyactivity") {
                    try {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, uri)
                                .setPackage(packageName)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                    } catch (_: Exception) {
                        // Keep the web app open if the native connection hand-off is unavailable.
                    }
                    return true
                }
                val trustedPath = if (app == APP_ZELDA) "/zeldatraveler/" else "/voltes/"
                if (uri.scheme == "https" && uri.host == "seemsfunny21.github.io" &&
                    uri.path?.startsWith(trustedPath) == true) return false
                if (uri.scheme == "https" || uri.scheme == "http") {
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        true
                    } catch (_: Exception) {
                        true
                    }
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }
        }

        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        webView.requestFocus()
        setContentView(root)
        root.requestApplyInsets()

        // Check the step-read permission on every Zelda app launch.
        // Request it only when missing; an existing grant never triggers a
        // second prompt. Background access remains optional for periodic sync.
        if (BuildConfig.DIRECT_ZELDA && app == APP_ZELDA &&
            HealthConnectClient.getSdkStatus(this) == HealthConnectClient.SDK_AVAILABLE) {
            pendingStartUrl = startUrl
            lifecycleScope.launch {
                val granted = runCatching {
                    HealthConnectClient.getOrCreate(this@WebAppActivity)
                        .permissionController.getGrantedPermissions()
                }.getOrDefault(emptySet())
                if (stepsPermission in granted) {
                    pendingStartUrl = null
                    webView.loadUrl(startUrl)
                    checkForZeldaUpdate(force = true)
                } else {
                    requestHealthPermissions.launch(setOf(stepsPermission))
                }
            }
        } else {
            webView.loadUrl(startUrl)
            if (BuildConfig.DIRECT_ZELDA) checkForZeldaUpdate(force = true)
        }
    }

    private fun requestBattleNotificationsIfNeeded() {
        if (!BuildConfig.DIRECT_ZELDA || Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("zelda-battle-notifications", MODE_PRIVATE)
        if (prefs.getBoolean("permission_asked", false)) return
        prefs.edit().putBoolean("permission_asked", true).apply()
        requestBattleNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun checkForZeldaUpdate(force: Boolean = false) {
        lifecycleScope.launch { AppUpdater.check(this@WebAppActivity, force = force) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.DIRECT_ZELDA && intent.action == AppUpdater.ACTION_SHOW_UPDATE) {
            checkForZeldaUpdate(force = true)
        }
        widgetTarget = intent.getStringExtra(EXTRA_TARGET).orEmpty()
        if (::webView.isInitialized) openWidgetTarget(webView)
    }

    // Widget tap destination. Battle falls back to Chronicle/missions tab
    // buttons already present in the game; no game state is changed here.
    private fun openWidgetTarget(view: WebView) {
        val target = widgetTarget
        if (target.isBlank()) return
        widgetTarget = ""
        val script = when (target) {
            "map" -> "document.querySelector('.nav-btn[data-tab=\\\"map\\\"]')?.click();"
            "missions" -> "document.querySelector('.nav-btn[data-tab=\\\"missions\\\"]')?.click();"
            "chronicle" -> "document.querySelector('.nav-btn[data-tab=\\\"chronicle\\\"]')?.click();"
            "battle" -> "document.querySelector('.nav-btn[data-tab=\\\"map\\\"]')?.click(); window.ZeldaWorldTravel?.openNextQueuedEncounter?.();"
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
        if (BuildConfig.DIRECT_ZELDA) AppUpdater.installPending(this)
        if (::webView.isInitialized) {
            webView.onResume()
            webView.requestFocus()
        }
    }

    private fun showLoadError(view: WebView, startUrl: String) {
        progress.visibility = View.GONE
        val safeUrl = startUrl.replace("&", "&amp;").replace("'", "&#39;")
        val html = """
            <!doctype html><html lang="el"><meta name="viewport" content="width=device-width,initial-scale=1">
            <body style="margin:0;background:#07111f;color:#e5edf6;font:16px sans-serif;display:grid;min-height:100vh;place-items:center;text-align:center">
              <main style="padding:28px;max-width:420px">
                <h2 style="color:#e2bd70">Δεν φορτώθηκε η εφαρμογή</h2>
                <p>Ελέγξτε τη σύνδεση στο διαδίκτυο και δοκιμάστε ξανά.</p>
                <a href="$safeUrl" style="display:inline-block;margin-top:12px;padding:13px 22px;border-radius:10px;background:#b58a43;color:#07111f;text-decoration:none;font-weight:bold">Επανάληψη φόρτωσης</a>
              </main>
            </body></html>
        """.trimIndent()
        view.loadDataWithBaseURL(startUrl, html, "text/html", "UTF-8", null)
    }

    @Deprecated("Deprecated in Android API; retained for WebView history navigation")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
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
