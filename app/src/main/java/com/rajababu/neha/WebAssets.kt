package com.rajababu.neha

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

/** Shared WebView plumbing used by both the full-screen activity and the floating overlay. */
object WebAssets {
    const val HOST = "appassets.androidplatform.net"
    private const val TAG = "NehaWeb"

    fun pageUrl(overlay: Boolean) = "https://$HOST/assets/index.html" + if (overlay) "?mode=overlay" else ""

    /** Model / fps / facing settings for the 3D page. */
    fun configJson(ctx: Context): JSONObject {
        val s = Prefs.load(ctx)
        val custom = s.modelUri.isNotBlank()
        val url = if (custom) "https://$HOST/usermodel/current.glb?v=${s.modelUri.hashCode()}" else "https://$HOST/assets/character.glb"
        return JSONObject()
            .put("model", url)
            .put("fallback", "https://$HOST/assets/character.glb")
            .put("fps", s.fps)
            .put("yaw", s.yaw)
            .put("isDefault", !custom)
    }

    private class UserModelHandler(private val ctx: Context) : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            val uri = Prefs.load(ctx).modelUri.takeIf { it.isNotBlank() } ?: return null
            return try {
                val stream = ctx.contentResolver.openInputStream(Uri.parse(uri)) ?: return null
                WebResourceResponse("model/gltf-binary", null, stream)
            } catch (e: Exception) {
                null
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun setup(web: WebView, ctx: Context, onPageFinished: () -> Unit) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx))
            .addPathHandler("/usermodel/", UserModelHandler(ctx))
            .build()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun onPageFinished(view: WebView, url: String) {
                onPageFinished()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                Log.d(TAG, "JS: ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                return true
            }
        }
    }
}
