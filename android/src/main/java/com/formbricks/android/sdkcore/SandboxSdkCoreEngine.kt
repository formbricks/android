package com.formbricks.android.sdkcore

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import androidx.javascriptengine.Message
import androidx.javascriptengine.MessagePort
import androidx.javascriptengine.MessagePortClient
import androidx.javascriptengine.SandboxDeadException
import androidx.javascriptengine.TerminationInfo
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * SDK Core in an AndroidX JavaScriptSandbox isolate: a V8 isolate in the WebView provider's own
 * sandboxed process, with nothing but the JS language. It is the engine of choice where the phone's
 * WebView supports it (see [SdkCoreEngines]).
 *
 * - The bridge is one message port: `createMessageChannel` here, `android.getNamedPort` in JS. A
 *   message posted before JS sets `onmessage` is dropped, so nothing is sent until the start
 *   script's promise resolves, which happens only after `onmessage` is set.
 * - The isolate has no `setTimeout`. The start script defines it as frames this class answers
 *   from its own single thread, so callbacks run on a later turn and in delay order.
 */
internal class SandboxSdkCoreEngine(private val context: Context) : SdkCoreEngine {
    override val name: String = NAME

    /**
     * Messages from the isolate and timers run here, one at a time and in order. A cleared timer
     * leaves the queue at once, not when its delay is up.
     */
    private val thread: ScheduledExecutorService =
        ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "formbricks-sdk-core-sandbox").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

    /**
     * [thread] for callbacks the sandbox library makes. A callback that arrives after [close] is
     * dropped here: throwing on the library's binder thread would take the app down.
     */
    private val callbacks = Executor { task ->
        try {
            thread.execute(task)
        } catch (ignored: RejectedExecutionException) {
            // Closed; nothing may reach the listener any more.
        }
    }
    private val lock = Any()
    private var listener: SdkCoreEngine.Listener? = null
    private var isolate: JavaScriptIsolate? = null
    private var port: MessagePort? = null
    private var isStarted = false
    private var isClosed = false
    private val timers = mutableMapOf<String, ScheduledFuture<*>>()

    override fun start(code: String, listener: SdkCoreEngine.Listener) {
        synchronized(lock) { this.listener = listener }
        SdkCoreSandbox.connect(context) { sandbox, error ->
            callbacks.execute {
                when {
                    sandbox != null -> load(sandbox, code)
                    else -> fail("JavaScriptSandbox could not connect: $error")
                }
            }
        }
    }

    private fun load(sandbox: JavaScriptSandbox, code: String) {
        if (synchronized(lock) { isClosed }) return
        // SdkCoreEngines only picks this engine when these hold; checked again for a forced one.
        if (!SdkCoreSandbox.supportsSdkCore(sandbox)) {
            fail("this JavaScriptSandbox lacks a feature SDK Core needs")
            return
        }
        val created = try {
            sandbox.createIsolate()
        } catch (e: IllegalStateException) {
            // The sandbox died between connecting and here; the next start connects again.
            SdkCoreSandbox.forget(sandbox)
            fail("JavaScriptSandbox could not create an isolate: ${e.message}")
            return
        }
        created.addOnTerminatedCallback(callbacks) { info -> onTerminated(sandbox, info) }
        // Always true here (see above); the explicit check is what lint's RequiresFeature reads.
        val createdPort = if (sandbox.isFeatureSupported(
                JavaScriptSandbox.JS_FEATURE_MESSAGE_PORTS
            )
        ) {
            created.createMessageChannel(
                PORT_NAME,
                callbacks,
                MessagePortClient { message -> receiveFrame(message) }
            )
        } else {
            created.close()
            fail("this JavaScriptSandbox has no message ports")
            return
        }
        val current = synchronized(lock) {
            if (isClosed) {
                created.close()
                return
            }
            isolate = created
            port = createdPort
            listener
        }
        current?.onCodeWillRun()

        val evaluation = created.evaluateJavaScriptAsync(
            SdkCoreBootstrap.sandboxScript(code, PORT_NAME)
        )
        evaluation.addListener({ onStartScriptDone(sandbox, evaluation) }, callbacks)
    }

    private fun onStartScriptDone(sandbox: JavaScriptSandbox, evaluation: Future<String>) {
        try {
            val result = evaluation.get()
            if (result == SdkCoreBootstrap.SANDBOX_COMPLETION) {
                started()
            } else {
                fail("SDK Core did not start in the sandbox: $result")
            }
        } catch (e: ExecutionException) {
            // fail() shuts [thread] down, so the termination callback that would forget the
            // dead sandbox may never run.
            if (e.cause is SandboxDeadException) SdkCoreSandbox.forget(sandbox)
            fail(e.cause?.message ?: e.message ?: "the start script failed")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            fail("the start script was interrupted")
        }
    }

    private fun started() {
        val current = synchronized(lock) {
            if (isClosed) return
            isStarted = true
            listener
        }
        current?.onStarted()
    }

    override fun send(json: String) {
        val current = synchronized(lock) {
            if (!isStarted || isClosed) return
            port
        } ?: return
        post(current, SdkCoreBootstrap.TO_CORE + json)
    }

    private fun post(target: MessagePort, frame: String) {
        try {
            target.postMessage(Message.createStringMessage(frame))
        } catch (ignored: IllegalStateException) {
            // The isolate is closing or dead; its termination callback reports it.
            return
        }
    }

    /** One frame from the isolate, on [thread]. */
    private fun receiveFrame(message: Message) {
        if (message.type != Message.TYPE_STRING) return
        val frame = message.string
        if (frame.isEmpty()) return
        val current = synchronized(lock) { if (isClosed) null else listener } ?: return
        val body = frame.substring(1)
        when (frame[0]) {
            SdkCoreBootstrap.FROM_CORE -> current.onMessage(body)

            SdkCoreBootstrap.THREW -> current.onThrow(body)

            SdkCoreBootstrap.TIMER_START -> startTimer(body)

            SdkCoreBootstrap.TIMER_CLEAR -> synchronized(lock) {
                timers.remove(body)
            }?.cancel(false)
        }
    }

    /** `id:ms` from the isolate's `setTimeout`. Fires on [thread], always on a later turn. */
    private fun startTimer(body: String) {
        val id = body.substringBefore(':')
        val delay = body.substringAfter(':').toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        val future = try {
            thread.schedule({
                val target = synchronized(lock) {
                    if (isClosed || timers.remove(id) == null) return@schedule
                    port
                } ?: return@schedule
                post(target, SdkCoreBootstrap.TIMER_FIRED + id)
            }, maxOf(0L, delay.toLong()), TimeUnit.MILLISECONDS)
        } catch (ignored: RejectedExecutionException) {
            return
        }
        synchronized(lock) { timers[id] = future }
    }

    private fun onTerminated(sandbox: JavaScriptSandbox, info: TerminationInfo) {
        if (info.status == TerminationInfo.STATUS_SANDBOX_DEAD) SdkCoreSandbox.forget(sandbox)
        fail("the JavaScriptSandbox isolate stopped (${info.statusString}): ${info.message}")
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
        val (closingPort, closingIsolate, pending) = synchronized(lock) {
            if (isClosed) return
            isClosed = true
            listener = null
            val pending = timers.values.toList()
            timers.clear()
            Triple(port, isolate, pending)
        }
        pending.forEach { it.cancel(false) }
        try {
            closingPort?.close()
            closingIsolate?.close()
        } catch (ignored: IllegalStateException) {
            // Already gone with its sandbox.
        }
        thread.shutdown()
    }

    companion object {
        const val NAME: String = "JavaScriptSandbox"
        private const val PORT_NAME = "formbricks-sdk-core"

        /** API 26+, and a WebView whose provider ships the sandbox service. Cheap, no connection. */
        fun mayBeSupported(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && JavaScriptSandbox.isSupported()
    }
}

internal typealias OnConnected = (JavaScriptSandbox?, String?) -> Unit

/**
 * The process's one JavaScriptSandbox connection. Only one may exist per process, and connecting
 * costs a process start, so every engine shares it; each runs in its own isolate. A sandbox that
 * died is forgotten, and the next engine connects again.
 */
internal object SdkCoreSandbox {
    /** What SDK Core needs from the sandbox: the bridge, settling a promise, and death notices. */
    val requiredFeatures: List<String> = listOf(
        JavaScriptSandbox.JS_FEATURE_MESSAGE_PORTS,
        JavaScriptSandbox.JS_FEATURE_PROMISE_RETURN,
        JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION
    )

    private val lock = Any()

    // StaticFieldLeak: the sandbox holds the application context only (see [open]).
    @SuppressLint("StaticFieldLeak")
    private var sandbox: JavaScriptSandbox? = null
    private var waiting: MutableList<OnConnected>? = null

    /** [done] gets the live sandbox, or null and why. It may run on any thread. */
    fun connect(context: Context, done: OnConnected) {
        var connected: JavaScriptSandbox? = null
        var isFirst = false
        synchronized(lock) {
            connected = sandbox
            if (connected == null) {
                isFirst = waiting == null
                val queue = waiting ?: mutableListOf<OnConnected>().also { waiting = it }
                queue.add(done)
            }
        }
        val current = connected
        when {
            current != null -> done(current, null)
            isFirst -> open(context)
        }
    }

    private fun open(context: Context) {
        val future = try {
            JavaScriptSandbox.createConnectedInstanceAsync(context.applicationContext)
        } catch (e: IllegalStateException) {
            finish(null, e.message ?: "could not connect")
            return
        }
        future.addListener({
            try {
                finish(future.get(), null)
            } catch (e: ExecutionException) {
                finish(null, e.cause?.message ?: e.message ?: "could not connect")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                finish(null, "interrupted")
            }
        }, Runnable::run)
    }

    private fun finish(connected: JavaScriptSandbox?, error: String?) {
        val callbacks = synchronized(lock) {
            sandbox = connected
            val callbacks = waiting.orEmpty()
            waiting = null
            callbacks
        }
        callbacks.forEach { it(connected, error) }
    }

    /** The sandbox died: drop it, so the next [connect] starts a new one. */
    fun forget(dead: JavaScriptSandbox) {
        synchronized(lock) {
            if (sandbox === dead) sandbox = null
        }
        try {
            dead.close()
        } catch (ignored: IllegalStateException) {
            // Already closed.
        }
    }

    fun supportsSdkCore(connected: JavaScriptSandbox): Boolean =
        requiredFeatures.all { connected.isFeatureSupported(it) }
}
