package com.formbricks.android.sdkcore

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** The levels the shell logs at, SDK Core's lines included. */
internal enum class SdkCoreLogLevel { ERROR, WARN, INFO, DEBUG }

/**
 * The Android shell around SDK Core (spec sections 3, 5 and 7). It runs SDK Core in an engine and
 * does only what SDK Core asks: save a string, make an HTTP call to the app URL's origin, show a
 * survey and write a log line. Every rule about surveys, users and the workspace lives in SDK Core.
 *
 * All state lives on one serial thread, and every message from SDK Core is handled there, never
 * while JS is on the stack. The app never crashes:
 * - Calls made before `ready` wait, up to 100; the oldest other than `setup` is dropped with a
 *   warning.
 * - A downloaded copy that throws during `start`, sends no `ready` in time, speaks another
 *   protocol, or whose engine dies once its code runs, gives way to the bundled copy in the same
 *   session; the Loader deletes it and marks its hash bad.
 * - An engine that fails before the code runs, or the bundled copy failing, breaks the shell: one
 *   error, waiting calls end as `not_setup`, and the next [start] (the next `setup`) tries again.
 * - An engine that dies after `ready` starts the same copy again, once per setup, and sends it the
 *   last `setup` and appearance before any other call.
 */
internal class SdkCoreShell(private val dependencies: Dependencies) {
    class Dependencies(
        val loader: SdkCoreLoading,
        val makeEngine: () -> SdkCoreEngine,
        val storage: SdkCoreStorage,
        val transport: SdkCoreHttpTransport,
        val presenter: SdkCoreSurveyPresenter,
        val log: (SdkCoreLogLevel, String) -> Unit,
        /** What the released 2.3 SDK saved, for `start.oldSdkData`: [OldSdkMigration.handOver]. */
        val oldSdkData: () -> JsonObject? = { null },
        /** Runs when a `logout` passes through: [OldSdkMigration.clearOldUserKeys]. */
        val clearOldSdkUser: () -> Unit = {},
        /** For `start.preferredLanguages`, read at every start: [SdkCorePreferredLanguages.read]. */
        val preferredLanguages: () -> List<String> = { emptyList() },
        val readyTimeoutMs: Long = READY_TIMEOUT_MS,
        /** For tests. Messages carry user ids and attributes, so the SDK never logs them. */
        val observeToCore: (String) -> Unit = {}
    )

    enum class State { IDLE, LOADING, READY, BROKEN }

    @Volatile
    private var shellThread: Thread? = null
    private val thread: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "formbricks-sdk-core").apply {
                isDaemon = true
                shellThread = this
            }
        }

    private var state = State.IDLE
    private var engine: SdkCoreEngine? = null
    private var source: SdkCoreSource? = null

    /** Whether the running copy's code got to run: only then does a failure count against it. */
    private var codeIsRunning = false

    /** An engine that dies after `ready` is restarted once per setup; the second death breaks it. */
    private var mayRestart = true

    /** Bumped whenever an engine starts or goes away, so a late answer from an earlier one is dropped. */
    private var generation = 0

    /**
     * What a restarted SDK Core needs again, since it keeps them only in memory: the last `setup`
     * args, and the last appearance from `setup` or `setAppearance`.
     */
    private var lastSetupArgs: JsonObject? = null
    private var lastAppearance: JsonElement? = null

    /**
     * The last `memory.save`: what SDK Core keeps in memory only (the Embedded Data bag), handed to the
     * next copy this shell starts. Never written to disk.
     */
    private var memory: String? = null

    /** Sent before the waiting calls once the restarted copy is ready. */
    private var replayOnReady: List<SdkCoreCall> = emptyList()

    private var appUrl: String? = null
    private var appOrigin: SdkCoreOrigin? = null
    private var loggingEnabled = false
    private var nextCallId = 0
    private var readyTimeout: ScheduledFuture<*>? = null
    private val calls = SdkCoreCalls { dependencies.log(SdkCoreLogLevel.WARN, it) }
    private val surveys = SdkCoreSurveyShows(
        presenter = dependencies.presenter,
        post = { task -> enqueue(task) },
        send = { sendToCore(it) }
    )
    private val http = SdkCoreHttpBridge(dependencies.transport) {
        dependencies.log(SdkCoreLogLevel.WARN, it)
    }

    /** Protocol 1, plus `memory.save` (feature `memory`). Unknown types are ignored. */
    private val messageHandlers: Map<String, (JsonObject) -> Unit> = mapOf(
        "ready" to ::handleReady,
        "storage.save" to { message -> message.string("value")?.let(dependencies.storage::save) },
        "storage.remove" to { _ -> dependencies.storage.remove() },
        "memory.save" to { message -> message.string("value")?.let { memory = it } },
        "http.request" to ::answerHttp,
        "command.result" to ::settle,
        "survey.show" to { message -> surveys.show(message, appOrigin) },
        "survey.close" to surveys::close,
        "survey.update" to surveys::update,
        "log" to ::log
        // `event`: Android has no host events (spec section 3), so they are dropped.
    )

    /** The state once everything queued so far has run. Blocks until then; never call it on the shell's thread. */
    val currentState: State
        get() = try {
            thread.submit<State> { state }.get()
        } catch (ignored: RejectedExecutionException) {
            State.IDLE
        }

    /**
     * Starts SDK Core for [appUrl], unless it runs already. Only [appUrl]'s origin gets HTTP answers.
     * While SDK Core runs, the first app URL stays, and a `setup` for another origin is refused.
     */
    fun start(appUrl: String, loggingEnabled: Boolean) {
        enqueue {
            this.loggingEnabled = loggingEnabled
            if (state == State.IDLE || state == State.BROKEN) {
                this.appUrl = appUrl
                appOrigin = SdkCoreOrigin.of(appUrl)
                load()
            }
        }
    }

    /**
     * Sends a command. [completion] runs on the shell's thread with SDK Core's answer, once the
     * command has really finished; calls made before `ready` wait for it.
     */
    fun call(
        name: String,
        args: JsonObject = JsonObject(emptyMap()),
        completion: ((SdkCoreCommandResult) -> Unit)? = null
    ) {
        enqueue {
            if (name == "setup" && refusedForAnotherOrigin(args, completion)) return@enqueue
            if (name == "logout") dependencies.clearOldSdkUser()
            // A forced setup on a running copy skips load(), which re-arms the restart otherwise.
            if (name == "setup") mayRestart = true
            remember(name, args)
            nextCallId += 1
            val call = SdkCoreCall("call-$nextCallId", name, args, completion)
            when (state) {
                State.BROKEN -> if (name == "logout") {
                    forgetSavedState()
                    call.finish(SdkCoreCommandResult.Ok)
                } else {
                    call.finish(
                        SdkCoreCommandResult.Failure(
                            SdkCoreCommandResult.NOT_SETUP,
                            "SDK Core didn't load"
                        )
                    )
                }

                State.READY -> send(call)

                State.IDLE, State.LOADING -> calls.wait(call)
            }
        }
    }

    /** Stops SDK Core at once, as an app that quits does; saved data stays. For tests. */
    fun shutDown() {
        try {
            thread.submit {
                tearDownEngine(sendStop = true)
                state = State.IDLE
                calls.failAll(SdkCoreCommandResult.NOT_SETUP, "Shut down")
            }.get()
        } catch (ignored: RejectedExecutionException) {
            return
        }
        thread.shutdown()
    }

    /**
     * Runs [task] on the shell's thread. Dropped once the shell is shut down. (Not named `run`: the
     * standard library's `run` would win inside a nested class and run the task in place.)
     */
    private fun enqueue(task: () -> Unit) {
        try {
            thread.execute(task)
        } catch (ignored: RejectedExecutionException) {
            // Shut down; nothing runs any more.
        }
    }

    /**
     * SDK Core refuses a `setup` on another origin than the first one in its run, and the shell
     * keeps that origin too. The shell refuses it before sending, so it is never replayed: a
     * restarted SDK Core has no first origin yet and would take it.
     */
    private fun refusedForAnotherOrigin(
        args: JsonObject,
        completion: ((SdkCoreCommandResult) -> Unit)?
    ): Boolean {
        if (state != State.LOADING && state != State.READY) return false
        val running = appOrigin ?: return false
        val requested = SdkCoreOrigin.of(args.string("appUrl")) ?: return false
        if (requested == running) return false
        dependencies.log(SdkCoreLogLevel.ERROR, APP_URL_CHANGED)
        completion?.invoke(SdkCoreCommandResult.Failure(INVALID_INPUT, APP_URL_CHANGED))
        return true
    }

    private fun remember(name: String, args: JsonObject) {
        if (name == "setup") lastSetupArgs = args
        val appearance = args["appearance"]
        if (appearance != null && (name == "setup" || name == "setAppearance")) {
            lastAppearance = appearance
        }
    }

    /** Calls wait while the Loader picks; a pick that comes back after a shutdown is dropped. */
    private fun load() {
        generation += 1
        val loadGeneration = generation
        state = State.LOADING
        mayRestart = true
        replayOnReady = emptyList()
        dependencies.loader.pickCopy(appUrl.orEmpty()) { picked ->
            enqueue { if (generation == loadGeneration && state == State.LOADING) runCopy(picked) }
        }
    }

    /**
     * The engine gets the ready timeout to reach [SdkCoreEngine.Listener.onCodeWillRun], and the
     * copy gets it again from there, so a slow engine never counts against the copy.
     */
    private fun runCopy(picked: SdkCoreSource?) {
        if (picked == null) {
            breakDown("SDK Core could not start: the bundled copy is missing")
            return
        }
        val runGeneration = generation
        source = picked
        codeIsRunning = false
        val created = dependencies.makeEngine()
        engine = created
        startReadyTimer(runGeneration, picked)
        created.start(picked.code, EngineListener(runGeneration, picked))
    }

    private fun startReadyTimer(runGeneration: Int, picked: SdkCoreSource) {
        readyTimeout?.cancel(false)
        readyTimeout = try {
            thread.schedule({
                if (generation == runGeneration && state == State.LOADING) readyTimedOut(picked)
            }, dependencies.readyTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (ignored: RejectedExecutionException) {
            null
        }
    }

    private fun readyTimedOut(picked: SdkCoreSource) {
        val waited = "within ${dependencies.readyTimeoutMs} ms"
        if (!codeIsRunning) {
            breakDown("The engine did not start $waited")
            return
        }
        sendToCore(buildJsonObject { put("type", "stop") })
        copyFailed("${describe(picked)} sent no ready $waited")
    }

    /**
     * The running copy failed before `ready`. A downloaded copy gives way to the bundled one,
     * started on the next turn of the thread so nothing of the failed engine is still on the stack;
     * the bundled copy failing breaks the shell.
     */
    private fun copyFailed(reason: String) {
        val failed = source
        if (failed == null || failed.kind != SdkCoreSource.Kind.DOWNLOADED) {
            breakDown(reason)
            return
        }
        dependencies.log(
            SdkCoreLogLevel.ERROR,
            "$reason. It is removed; the bundled copy starts instead."
        )
        tearDownEngine(sendStop = false)
        source = null
        dependencies.loader.didFail(failed)
        val fallbackGeneration = generation
        enqueue {
            if (generation == fallbackGeneration && state == State.LOADING) {
                runCopy(dependencies.loader.bundledCopy())
            }
        }
    }

    /** Engine callbacks, moved onto the shell's thread and dropped once their engine has gone. */
    private inner class EngineListener(
        private val runGeneration: Int,
        private val picked: SdkCoreSource
    ) : SdkCoreEngine.Listener {
        /**
         * Waits on the shell's thread, so the crash-guard note is on disk before the code runs and
         * an engine that has gone meanwhile writes none.
         */
        override fun onCodeWillRun() = onShellThreadAndWait {
            if (state != State.LOADING) return@onShellThreadAndWait
            dependencies.loader.willStart(picked)
            codeIsRunning = true
            startReadyTimer(runGeneration, picked)
        }

        override fun onStarted() = onShellThread {
            if (state != State.LOADING) return@onShellThread
            sendToCore(
                SdkCoreStartMessage.make(
                    saved = dependencies.storage.read(),
                    oldSdkData = dependencies.oldSdkData(),
                    loggingEnabled = loggingEnabled,
                    memory = memory,
                    preferredLanguages = dependencies.preferredLanguages()
                )
            )
        }

        override fun onMessage(json: String) = onShellThread { handle(json) }

        override fun onThrow(message: String) = onShellThread {
            if (state == State.LOADING) {
                copyFailed("${describe(picked)} threw during start: $message")
            } else {
                dependencies.log(SdkCoreLogLevel.ERROR, "SDK Core threw: $message")
            }
        }

        /** Before the code ran it is the engine's failure, not the copy's: no fallback, no bad mark. */
        override fun onFailure(reason: String) = onShellThread {
            val failure = "${describe(picked)} stopped: $reason"
            when {
                state == State.READY -> engineDied(failure)
                codeIsRunning -> copyFailed(failure)
                else -> breakDown("The engine could not start: $reason")
            }
        }

        private fun isCurrent() =
            generation == runGeneration && (state == State.LOADING || state == State.READY)

        private fun onShellThread(task: () -> Unit) = enqueue { if (isCurrent()) task() }

        private fun onShellThreadAndWait(task: () -> Unit) {
            if (Thread.currentThread() === shellThread) {
                if (isCurrent()) task()
                return
            }
            try {
                thread.submit { if (isCurrent()) task() }.get()
            } catch (ignored: RejectedExecutionException) {
                // Shut down; the engine is closing.
            } catch (ignored: ExecutionException) {
                // The task's own failure; nothing to wait for.
            } catch (ignored: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** The copy ran fine until its engine died (a killed sandbox or renderer): run it again, once. */
    private fun engineDied(failure: String) {
        val running = source
        if (!mayRestart || running == null) {
            breakDown(failure)
            return
        }
        mayRestart = false
        dependencies.log(SdkCoreLogLevel.ERROR, "$failure. SDK Core starts again.")
        tearDownEngine(sendStop = false)
        val resend = calls.unanswered(RESENT_AFTER_RESTART)
        calls.failAll(SdkCoreCommandResult.NOT_SETUP, failure)
        replayOnReady = replayCalls(resend)
        state = State.LOADING
        runCopy(running)
    }

    /**
     * `setup` first: SDK Core refuses everything else as `not_setup` until it has run. Then, in order,
     * the calls the dead engine never answered whose effect lives only in SDK Core's state: a
     * `logout`, so the user is still logged out from the saved data, and Embedded Data writes. SDK
     * Core sends `memory.save` before it answers one, so an answered write is in [memory] already.
     */
    private fun replayCalls(resend: List<SdkCoreCall>): List<SdkCoreCall> {
        val replay = mutableListOf<SdkCoreCall>()
        val setupArgs = lastSetupArgs
        val appearance = lastAppearance
        if (setupArgs != null) replay += replayCall("setup", setupArgs)
        if (setupArgs != null && appearance != null) {
            replay += replayCall("setAppearance", buildJsonObject { put("appearance", appearance) })
        }
        resend.forEach { replay += replayCall(it.name, it.args) }
        return replay
    }

    private fun replayCall(name: String, args: JsonObject): SdkCoreCall {
        nextCallId += 1
        return SdkCoreCall("call-$nextCallId", name, args, completion = null)
    }

    private fun breakDown(reason: String) {
        dependencies.log(SdkCoreLogLevel.ERROR, "$reason. Surveys stay off until the next setup.")
        tearDownEngine(sendStop = false)
        state = State.BROKEN
        if (calls.hasUnanswered("logout")) forgetSavedState()
        calls.failAll(SdkCoreCommandResult.NOT_SETUP, reason)
    }

    /**
     * A `logout` with no SDK Core to run it. 2.3 cleared the user at once; the saved string is
     * SDK Core's and the shell can't take the user out of it alone, so all of it goes, and the next
     * setup fetches the workspace again. Otherwise the next start would bring the user back. The
     * Embedded Data held for the next copy goes too, as SDK Core's logout clears it.
     */
    private fun forgetSavedState() {
        dependencies.storage.remove()
        memory = null
    }

    private fun tearDownEngine(sendStop: Boolean) {
        if (sendStop && engine != null) sendToCore(buildJsonObject { put("type", "stop") })
        readyTimeout?.cancel(false)
        readyTimeout = null
        engine?.close()
        engine = null
        generation += 1
        surveys.reset()
    }

    private fun describe(copy: SdkCoreSource) = "SDK Core ${copy.version} (${copy.kind.label})"

    private fun send(call: SdkCoreCall) {
        calls.sent(call)
        sendToCore(
            buildJsonObject {
                put("type", "command")
                put("id", call.id)
                put("name", call.name)
                put("args", call.args)
            }
        )
    }

    private fun settle(message: JsonObject) {
        val call = message.string("id")?.let(calls::answered) ?: return
        if ((message["ok"] as? JsonPrimitive)?.booleanOrNull == true) {
            call.finish(SdkCoreCommandResult.Ok)
            return
        }
        val error = message["error"] as? JsonObject
        call.finish(
            SdkCoreCommandResult.Failure(
                code = error?.string("code") ?: "unknown",
                message = error?.string("message") ?: "SDK Core sent no message"
            )
        )
    }

    private fun sendToCore(message: JsonObject) {
        val current = engine ?: return
        val json = message.toString()
        dependencies.observeToCore(json)
        current.send(json)
    }

    private fun handle(json: String) {
        val message = try {
            Json.parseToJsonElement(json) as? JsonObject
        } catch (ignored: SerializationException) {
            null
        } ?: return
        val type = message.string("type") ?: return
        messageHandlers[type]?.invoke(message)
    }

    private fun handleReady(message: JsonObject) {
        if (state != State.LOADING) return
        readyTimeout?.cancel(false)
        readyTimeout = null
        val coreVersion = message.string("coreVersion") ?: "unknown"
        val kind = source?.kind?.label ?: "unknown"
        val protocol = (message["protocol"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        val expected = SdkCoreStartMessage.PROTOCOL
        if (protocol != expected) {
            sendToCore(buildJsonObject { put("type", "stop") })
            copyFailed(
                "Refused SDK Core $coreVersion ($kind): protocol ${protocol ?: "missing"}, " +
                    "this shell speaks $expected"
            )
            return
        }
        state = State.READY
        val engineName = engine?.name ?: "unknown"
        dependencies.log(
            SdkCoreLogLevel.INFO,
            "SDK Core $coreVersion ($kind), protocol $expected, engine $engineName"
        )
        source?.let(dependencies.loader::didStart)
        val replay = replayOnReady
        replayOnReady = emptyList()
        (replay + calls.takeWaiting()).forEach(::send)
    }

    private fun log(message: JsonObject) {
        val text = message.string("message") ?: return
        val level = when (message.string("level")) {
            "error" -> SdkCoreLogLevel.ERROR
            "warn" -> SdkCoreLogLevel.WARN
            "info" -> SdkCoreLogLevel.INFO
            else -> SdkCoreLogLevel.DEBUG
        }
        dependencies.log(level, text)
    }

    /** An answer for an engine that has gone since is dropped; SDK Core ignores late answers anyway. */
    private fun answerHttp(message: JsonObject) {
        val requestGeneration = generation
        http.answer(message, appOrigin) { response ->
            enqueue { if (generation == requestGeneration) sendToCore(response) }
        }
    }

    companion object {
        const val READY_TIMEOUT_MS: Long = 10_000
        private const val INVALID_INPUT = "invalid_input"
        private val RESENT_AFTER_RESTART = setOf("logout", "setEmbeddedData", "clearEmbeddedData")
        private const val APP_URL_CHANGED =
            "The app URL changed. Restart the app to use the new server."
    }
}
