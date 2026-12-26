package com.immichframe.immichframe

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Keeps the WebView frame on the ImmichFrame page through outages. A watchdog checks the server
 * and reloads the page once it answers again, so the frame never gets stuck on an error page
 * (such as a Cloudflare 5xx) until someone opens settings. It checks every 5s while the server
 * is down and every 30s while it's healthy. Page errors and network changes trigger an
 * immediate check.
 *
 * Based on immichFrame/ImmichFrame_Android#93 by TJJP.
 */
class WebViewRecovery(
    private val webView: WebView,
    private val scope: CoroutineScope,
    /** The page to show, auth secret included; null while there's nothing to load. */
    private val url: () -> String?,
    /** True while the frame is asleep, when nothing should load. */
    private val isSuspended: () -> Boolean,
    /** The page's renderer died; the host must replace this WebView (it can't be reused). */
    private val onRendererGone: () -> Unit,
) {
    private var job: Job? = null
    private val poke = Channel<Unit>(Channel.CONFLATED)
    private var needsLoad = true

    @SuppressLint("SetJavaScriptEnabled")
    fun start() {
        webView.settings.javaScriptEnabled = true
        webView.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        webView.settings.domStorageEnabled = true
        webView.webViewClient = client
        needsLoad = true
        job?.cancel()
        job = scope.launch { watch() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** Check the server now, e.g. because the network just came back. */
    fun checkNow() {
        poke.trySend(Unit)
    }

    /** Load the page again on the next check (the frame woke up, or settings changed). */
    fun reloadSoon() {
        needsLoad = true
        checkNow()
    }

    private suspend fun watch() {
        var wasDown = false
        var lastLoad = 0L
        while (scope.isActive) {
            val target = url()
            if (target.isNullOrBlank() || isSuspended()) {
                needsLoad = true
                withTimeoutOrNull(5_000) { poke.receive() }
                continue
            }
            val up = withContext(Dispatchers.IO) { Helpers.isServerReachable(target) }
            if (up) {
                // Space reloads out so a page that keeps failing can't cause a reload loop
                val sinceLoad = android.os.SystemClock.uptimeMillis() - lastLoad
                if (needsLoad && sinceLoad < MIN_RELOAD_SPACING_MS) {
                    kotlinx.coroutines.delay(MIN_RELOAD_SPACING_MS - sinceLoad)
                    continue
                }
                if (needsLoad) {
                    Log.i(TAG, if (wasDown) "Server is back, reloading the frame" else "Loading the frame")
                    webView.loadUrl(target)
                    needsLoad = false
                    lastLoad = android.os.SystemClock.uptimeMillis()
                }
                wasDown = false
            } else {
                if (!wasDown) Log.w(TAG, "Server unreachable, waiting for it to come back")
                wasDown = true
                needsLoad = true
            }
            withTimeoutOrNull(if (up) 30_000 else 5_000) { poke.receive() }
        }
    }

    private val client = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val link: Uri = request?.url ?: return false
            // Links (e.g. "Open in Immich") go to the browser, not into the frame
            try {
                view?.context?.startActivity(
                    Intent(Intent.ACTION_VIEW, link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
            return true
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            super.onReceivedError(view, request, error)
            // Subresource errors (XHR, images, event streams) are the page's own business
            if (request?.isForMainFrame != true) return
            Log.w(TAG, "Page failed to load: ${error?.errorCode} ${error?.description}")
            if (error != null) {
                view?.loadUrl("file:///android_asset/error_page.html")
                view?.postDelayed({
                    val description = JSONObject.quote(error.description.toString())
                    view.evaluateJavascript("showError('${error.errorCode}', $description)", null)
                }, 500)
            }
            needsLoad = true
            checkNow()
        }

        override fun onRenderProcessGone(
            view: WebView?,
            detail: android.webkit.RenderProcessGoneDetail?,
        ): Boolean = handleRendererGone(view, onRendererGone)

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?,
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (request?.isForMainFrame != true) return
            val status = errorResponse?.statusCode ?: return
            // 5xx (including a proxy's error page) means the server isn't serving the frame yet
            if (status >= 500) {
                Log.w(TAG, "Page returned HTTP $status, will reload when the server recovers")
                needsLoad = true
                checkNow()
            }
        }
    }

    companion object {
        /**
         * A crashed or killed WebView renderer takes the whole app down unless this returns true.
         * Returning true means the WebView is dead: the host has to remove and recreate it.
         */
        fun handleRendererGone(view: WebView?, recreate: () -> Unit): Boolean {
            Log.w(TAG, "WebView renderer gone, recreating the WebView")
            view?.post(recreate)
            return true
        }

        /** For a WebView that only sits idle (native mode): survive its renderer dying too. */
        fun guardClient(recreate: () -> Unit) = object : WebViewClient() {
            override fun onRenderProcessGone(
                view: WebView?,
                detail: android.webkit.RenderProcessGoneDetail?,
            ): Boolean = handleRendererGone(view, recreate)
        }

        private const val TAG = "WebViewRecovery"
        private const val MIN_RELOAD_SPACING_MS = 10_000L
    }
}
