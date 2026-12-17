package gr.seemsfunny.activitybridge

import android.os.Bundle
import android.webkit.WebView
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream

class DashboardActivity:ComponentActivity(){
    private lateinit var web:WebView
    private val url="https://appassets.androidplatform.net/assets/index.html"
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        val loader=WebViewAssetLoader.Builder().addPathHandler("/assets/",WebViewAssetLoader.AssetsPathHandler(this)).build()
        web=WebView(this)
        web.isLongClickable=false
        web.overScrollMode=android.view.View.OVER_SCROLL_NEVER
        web.settings.javaScriptEnabled=true
        web.settings.allowFileAccess=false
        web.settings.allowContentAccess=false
        web.settings.domStorageEnabled=false
        web.settings.setSupportMultipleWindows(false)
        web.settings.javaScriptCanOpenWindowsAutomatically=false
        web.settings.mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
        web.settings.setSupportZoom(false)
        web.settings.builtInZoomControls=false
        web.settings.displayZoomControls=false
        web.settings.useWideViewPort=true
        web.settings.loadWithOverviewMode=false
        web.settings.mediaPlaybackRequiresUserGesture=false
        CookieManager.getInstance().setAcceptCookie(false)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web,false)
        web.webViewClient=object:WebViewClient(){
            override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest)=true
            override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest):WebResourceResponse{
                val u=request.url
                val allowed=u.scheme=="https"&&u.host=="appassets.androidplatform.net"&&u.path in setOf("/assets/index.html","/assets/core.js","/assets/adapters.js","/assets/vault.js","/assets/icon.svg","/assets/manifest.webmanifest")
                return if(allowed) loader.shouldInterceptRequest(u)?:blocked() else blocked()
            }
            override fun onPageFinished(view:WebView,loaded:String){
                if(loaded!=url)return
                lifecycleScope.launch{
                    try{
                        val snapshot=withContext(Dispatchers.IO){PrivateStore.snapshot(this@DashboardActivity).toString()}
                        if(!isFinishing&&!isDestroyed)view.evaluateJavascript("window.loadNativeSnapshot("+JSONObject.quote(snapshot)+")",null)
                    }catch(e:Exception){if(!isFinishing&&!isDestroyed)view.evaluateJavascript("window.nativeReadFailed()",null)}
                }
            }
        }
        setContentView(web)
        web.loadUrl(url)
    }
    private fun blocked()=WebResourceResponse("text/plain","UTF-8",403,"Blocked",emptyMap(),ByteArrayInputStream(ByteArray(0)))
    override fun onPause(){web.onPause();super.onPause()}
    override fun onResume(){super.onResume();web.onResume();web.requestFocus()}
    override fun onDestroy(){web.stopLoading();web.destroy();super.onDestroy()}
}
