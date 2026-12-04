package com.formbricks.android.sdkcore

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting

/**
 * SDK Core in a hidden WebView: the backup engine, for phones whose WebView has no usable
 * JavaScriptSandbox (Android 7.x, or an old WebView). See [SdkCoreEngines].
 *
 * - The page is blank, with the CSP `default-src 'none'` (no forms or `<base>` either), so
 *   nothing can load into it and `fetch` is refused. The WebView is never attached to a
 *   window, blocks network loads and follows no navigation.
 * - SDK Core and the shell's helpers go in with one `evaluateJavascript`. JS reaches the shell
 *   through [Host], a `@JavascriptInterface`; the shell reaches JS by calling one global with
 *   `evaluateJavascript`, which does not wait for promises, so nothing here needs a result.
 *
 * A WebView is main-thread only, so every call to it is posted to the main looper, in order.
 */
internal class WebViewSdkCoreEngine(private val context: Context) : SdkCoreEngine {
    override val name: String = NAME

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var listener: SdkCoreEngine.Listener? = null
    private var webView: WebView? = null
    private var isStarted = false
    private var isClosed = false

    override fun start(code: String, listener: SdkCoreEngine.Listener) {
        synchronized(lock) { this.listener = listener }
        main.post { load(code) }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun load(code: String) {
        if (synchronized(lock) { isClosed }) return
        val created = try {
            WebView(context.applicationContext)
        } catch (e: RuntimeException) {
            // No WebView provider installed or enabled: an engine failure, never a crash.
            fail("the WebView could not be created: ${e.message}")
            return
        }
        created.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
        }
        created.addJavascriptInterface(Host(), HOST_NAME)
        created.webViewClient = Client(code)
        // A close() that came while the WebView was made found none to destroy.
        val closedMeanwhile = synchronized(lock) {
            if (!isClosed) webView = created
            isClosed
        }
        if (closedMeanwhile) {
            created.removeJavascriptInterface(HOST_NAME)
            created.destroy()
            return
        }
        created.loadDataWithBaseURL(null, PAGE, "text/html", "utf-8", null)
    }

    private inner class Client(private val code: String) : WebViewClient() {
        private var injected = false

        override fun onPageFinished(view: WebView, url: String?) {
            if (injected) return
            injected = true
            val current = synchronized(lock) { if (isClosed) null else listener } ?: return
            current.onCodeWillRun()
            val script = SdkCoreBootstrap.webViewScript(code, HOST_NAME, DELIVER_NAME)
            view.evaluateJavascript(script) { result ->
                // A file that does not parse never reaches its end, so neither STARTED nor FAILED
                // is posted; the completion value is how that shows.
                if (result != SdkCoreBootstrap.quote(SdkCoreBootstrap.WEBVIEW_COMPLETION)) {
                    fail("SDK Core could not be evaluated in the WebView")
                }
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            true

        /**
         * True: this WebView is ours alone, so the app must not be killed with the renderer.
         * Android only calls this from API 26; before that a renderer crash ends the app whatever
         * any WebView does.
         */
        @RequiresApi(Build.VERSION_CODES.O)
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            val reason = if (detail.didCrash()) "crashed" else "was killed to free memory"
            fail("the WebView renderer $reason")
            return true
        }
    }

    /** Frames from JS. Called on the WebView's JavaBridge thread, one at a time and in order. */
    private inner class Host {
        @JavascriptInterface
        public fun post(frame: String) {
            if (frame.isEmpty()) return
            val current = synchronized(lock) { if (isClosed) null else listener } ?: return
            val body = frame.substring(1)
            when (frame[0]) {
                SdkCoreBootstrap.FROM_CORE -> current.onMessage(body)
                SdkCoreBootstrap.THREW -> current.onThrow(body)
                SdkCoreBootstrap.STARTED -> started()
                SdkCoreBootstrap.FAILED -> fail("SDK Core could not start in the WebView: $body")
            }
        }
    }

    private fun started() {
        val current = synchronized(lock) {
            if (isClosed || isStarted) return
            isStarted = true
            listener
        }
        current?.onStarted()
    }

    override fun send(json: String) {
        if (synchronized(lock) { !isStarted || isClosed }) return
        val script = "$DELIVER_NAME(${SdkCoreBootstrap.quote(SdkCoreBootstrap.TO_CORE + json)});"
        main.post {
            val target = synchronized(lock) { if (isClosed) null else webView } ?: return@post
            target.evaluateJavascript(script, null)
        }
    }

    private fun fail(reason: String) {
        val current = synchronized(lock) {
            if (isClosed) return
            listener
        }
        close()
        current?.onFailure(reason)
    }

    override fun close() {
        val closing = synchronized(lock) {
            if (isClosed) return
            isClosed = true
            listener = null
            webView.also { webView = null }
        } ?: return
        main.post {
            closing.removeJavascriptInterface(HOST_NAME)
            closing.destroy()
        }
    }

    /** Kills the renderer, as a crash or the system's memory killer would. */
    @VisibleForTesting
    internal fun crashRendererForTesting() {
        main.post { synchronized(lock) { webView }?.loadUrl("chrome://crash") }
    }

    companion object {
        const val NAME: String = "WebView"
        private const val HOST_NAME = "formbricksSdkCoreHost"
        private const val DELIVER_NAME = "__formbricksSdkCoreDeliver"
        private const val PAGE = "<!doctype html><html><head>" +
            "<meta http-equiv=\"Content-Security-Policy\" " +
            "content=\"default-src 'none'; form-action 'none'; base-uri 'none'\">" +
            "</head><body></body></html>"
    }
}
