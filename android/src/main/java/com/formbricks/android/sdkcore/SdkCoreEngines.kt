package com.formbricks.android.sdkcore

import android.content.Context

/**
 * Which engine runs SDK Core, decided once per process start:
 *
 * - [SandboxSdkCoreEngine] when the phone is on API 26+, its WebView ships the JavaScriptSandbox
 *   service (`JavaScriptSandbox.isSupported()`), and the connected sandbox has every feature in
 *   [SdkCoreSandbox.requiredFeatures] (message ports above all).
 * - [WebViewSdkCoreEngine] otherwise: Android 7.x, an old WebView, or a sandbox that would not
 *   connect.
 *
 * Deciding needs a sandbox connection, so the first engine decides while it starts. Later engines
 * in the same process follow that decision: after a sandbox dies, the next engine connects a new
 * one rather than switching to the WebView.
 */
internal object SdkCoreEngines {
    enum class Kind { SANDBOX, WEBVIEW }

    @Volatile
    private var chosen: Kind? = null

    /** [sandboxMayWork] and [connect] are replaceable for tests only. */
    fun create(
        context: Context,
        sandboxMayWork: () -> Boolean = SandboxSdkCoreEngine::mayBeSupported,
        connect: (Context, OnConnected) -> Unit = SdkCoreSandbox::connect
    ): SdkCoreEngine = ChoosingEngine(context, sandboxMayWork, connect)

    /** Test-only: decide again, as a fresh process would. */
    fun forgetChoice() {
        chosen = null
    }

    /** Picks the engine on [start], then hands every call to it. */
    private class ChoosingEngine(
        private val context: Context,
        private val sandboxMayWork: () -> Boolean,
        private val connect: (Context, OnConnected) -> Unit
    ) : SdkCoreEngine {
        private val lock = Any()
        private var delegate: SdkCoreEngine? = null
        private var isClosed = false

        override val name: String
            get() = synchronized(lock) { delegate?.name } ?: "undecided"

        override fun start(code: String, listener: SdkCoreEngine.Listener) {
            when (chosen) {
                Kind.SANDBOX -> run(SandboxSdkCoreEngine(context), code, listener)

                Kind.WEBVIEW -> run(WebViewSdkCoreEngine(context), code, listener)

                null -> if (!sandboxMayWork()) {
                    chosen = Kind.WEBVIEW
                    run(WebViewSdkCoreEngine(context), code, listener)
                } else {
                    connect(context) { sandbox, _ ->
                        val usable = sandbox != null && SdkCoreSandbox.supportsSdkCore(sandbox)
                        if (sandbox != null && !usable) SdkCoreSandbox.forget(sandbox)
                        chosen = if (usable) Kind.SANDBOX else Kind.WEBVIEW
                        start(code, listener)
                    }
                }
            }
        }

        private fun run(engine: SdkCoreEngine, code: String, listener: SdkCoreEngine.Listener) {
            synchronized(lock) {
                if (isClosed) return
                delegate = engine
            }
            engine.start(code, listener)
        }

        override fun send(json: String) {
            synchronized(lock) { delegate }?.send(json)
        }

        override fun close() {
            val closing = synchronized(lock) {
                isClosed = true
                delegate
            }
            closing?.close()
        }
    }
}
