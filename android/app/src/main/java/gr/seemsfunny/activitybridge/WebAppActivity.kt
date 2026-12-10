package gr.seemsfunny.activitybridge

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity

class WebAppActivity : ComponentActivity() {
    companion object {
        const val EXTRA_APP = "gr.seemsfunny.activitybridge.EXTRA_APP"
        const val APP_VOLTES = "voltes"
        const val APP_ZELDA = "zelda"

        private const val VOLTES_URL = "https://seemsfunny21.github.io/voltes/"
        private const val ZELDA_URL = "https://seemsfunny21.github.io/zeldatraveler/"
    }

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = intent.getStringExtra(EXTRA_APP)
        val (title, startUrl) = when (app) {
            APP_VOLTES -> "Ποδηλασία" to VOLTES_URL
            APP_ZELDA -> "Zelda Traveler" to ZELDA_URL
            else -> {
                finish()
                return
            }
        }

        window.statusBarColor = Color.rgb(7, 17, 31)
        window.navigationBarColor = Color.rgb(7, 17, 31)

        // Android 15 (targetSdk 35) draws app content edge-to-edge.
        // Keep the embedded web app below the status bar and above system navigation,
        // without changing the website's own browser layout or CSS.
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(7, 17, 31))
            setOnApplyWindowInsetsListener { view, insets ->
                val topInset: Int
                val bottomInset: Int
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    topInset = insets.getInsets(android.view.WindowInsets.Type.statusBars()).top
                    bottomInset = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        topInset = insets.systemWindowInsetTop
                        bottomInset = insets.systemWindowInsetBottom
                    }
                }
                view.setPadding(0, topInset, 0, bottomInset)
                insets
            }
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 8, 16, 8)
            setBackgroundColor(Color.rgb(10, 27, 47))
        }
        val back = TextView(this).apply {
            text = "‹  Πίσω"
            textSize = 16f
            setTextColor(Color.rgb(190, 225, 250))
            setPadding(8, 12, 18, 12)
            contentDescription = "Επιστροφή στο Activity"
            setOnClickListener { finish() }
        }
        val heading = TextView(this).apply {
            text = title
            textSize = 18f
            setTextColor(Color.rgb(239, 247, 255))
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
        }
        toolbar.addView(back, LinearLayout.LayoutParams(-2, -2))
        toolbar.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.VISIBLE
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, 3))

        webView = WebView(this)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.scheme == "intent") {
                    // Zelda emits Android intent:// links. WebView does not resolve these
                    // like a browser, so parse the intent and hand it to our native host.
                    try {
                        val nativeIntent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                        val target = nativeIntent.data
                        if (nativeIntent.getPackage() != null && nativeIntent.getPackage() != packageName) return true
                        if (target?.scheme != "seemsfunnyactivity" ||
                            target.host !in setOf("connect", "zelda-connect")) return true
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
                if (uri.scheme == "https" || uri.scheme == "http") return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }
        }

        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.requestApplyInsets()

        if (savedInstanceState != null && webView.restoreState(savedInstanceState) != null) {
            // The previous page and its navigation history were restored.
        } else {
            webView.loadUrl(startUrl)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::webView.isInitialized) webView.saveState(outState)
        super.onSaveInstanceState(outState)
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
