package com.formbricks.android.sdkcore

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.fail

// Fakes for the shell's tests, shared by the JVM tests (src/test) and the instrumented ones
// (src/androidTest).

/** The shell's one storage key, in memory: a restart keeps it, [clear] is a fresh install. */
internal class InMemorySdkCoreStorage(initial: String? = null) : SdkCoreStorage {
    private val lock = Any()
    private var value: String? = initial
    private val writes = mutableListOf<String>()
    private var migrated = false

    override fun read(): String? = synchronized(lock) { value }

    override fun save(value: String) = synchronized(lock) {
        this.value = value
        migrated = true
        writes.add("save")
        Unit
    }

    override fun remove() = synchronized(lock) {
        value = null
        writes.add("remove")
        Unit
    }

    override val hasMigrationMarker: Boolean get() = synchronized(lock) { migrated }

    fun clear() = synchronized(lock) {
        value = null
        migrated = false
    }

    val operations: List<String> get() = synchronized(lock) { writes.toList() }
}

/** Every line the shell logged, its own and SDK Core's, and every message it sent SDK Core. */
internal class LogRecorder {
    private val lock = Any()
    private val lines = mutableListOf<Pair<SdkCoreLogLevel, String>>()
    private val toCore = mutableListOf<String>()

    fun record(level: SdkCoreLogLevel, message: String) {
        synchronized(lock) { lines.add(level to message) }
    }

    fun recordToCore(json: String) {
        synchronized(lock) { toCore.add(json) }
    }

    val all: List<Pair<SdkCoreLogLevel, String>> get() = synchronized(lock) { lines.toList() }

    fun messages(level: SdkCoreLogLevel): List<String> = all.filter {
        it.first == level
    }.map { it.second }

    /** Every message the shell sent SDK Core, in order. */
    val received: List<JsonObject>
        get() = synchronized(lock) {
            toCore.toList()
        }.map { Json.parseToJsonElement(it) as JsonObject }

    val receivedCommands: List<Pair<String, JsonObject>>
        get() = received.filter { it.string("type") == "command" }
            .map {
                it.string("name").orEmpty() to
                    (it["args"] as? JsonObject ?: JsonObject(emptyMap()))
            }
}

/**
 * A presenter that shows nothing. It records what it was asked, and [send] lets a test play the
 * survey page's part.
 */
internal class FakeSurveyPresenter : SdkCoreSurveyPresenter {
    private val lock = Any()
    private val presented = mutableListOf<JsonObject>()
    private val handlers = mutableListOf<(SurveyShowEvent) -> Unit>()
    private var dismissals = 0
    private val appearances = mutableListOf<String>()

    /** Set to end every show at once, as a renderer that fails to load does. */
    @Volatile
    var failsEveryShow: Boolean = false

    override fun present(showId: String, props: JsonObject, onEvent: (SurveyShowEvent) -> Unit) {
        synchronized(lock) {
            presented.add(props)
            handlers.add(onEvent)
        }
        if (failsEveryShow) onEvent(SurveyShowEvent.Failed("load error"))
    }

    override fun dismiss() {
        synchronized(lock) { dismissals += 1 }
    }

    override fun updateAppearance(appearance: String) {
        synchronized(lock) { appearances.add(appearance) }
    }

    val presentedProps: List<JsonObject> get() = synchronized(lock) { presented.toList() }
    val dismissCount: Int get() = synchronized(lock) { dismissals }
    val updatedAppearances: List<String> get() = synchronized(lock) { appearances.toList() }

    /** Plays an event of the latest show. */
    fun send(event: SurveyShowEvent) {
        val handler = synchronized(lock) { handlers.lastOrNull() }
        handler?.invoke(event)
    }
}

/**
 * A fake engine whose "SDK Core" answers `start` with `ready` and every command with `ok`
 * (`track("fail:<code>")` answers that error code). [emit] makes it send a message.
 *
 * - [startFailure]: the engine itself fails before any code runs (no sandbox, no WebView).
 * - [hangsConnecting]: the engine never gets as far as running the code.
 * - [connectDelayMs], [readyDelayMs]: how long the engine takes to start, and SDK Core to answer.
 * - [diesOnStart]: the engine dies on `start`, as a crashed renderer or isolate does.
 * - [needsSetup]: like the real SDK Core, every command but `setup` answers `not_setup` until a
 *   `setup` arrived.
 */
internal class PuppetSdkCoreEngine(
    private val readyProtocol: Int? = 1,
    private val startFailure: String? = null,
    private val throwsOnStart: Boolean = false,
    private val coreVersion: String = "0.0.0-test",
    private val diesOnStart: Boolean = false,
    private val hangsConnecting: Boolean = false,
    private val connectDelayMs: Long = 0,
    private val readyDelayMs: Long = 0,
    private val needsSetup: Boolean = false,
    /** Commands it takes and never answers, as an engine that dies with them in flight. */
    private val unanswered: Set<String> = emptySet()
) : SdkCoreEngine {
    override val name: String = "Puppet"

    @Volatile
    var listener: SdkCoreEngine.Listener? = null

    @Volatile
    var isClosed = false
    val received = CopyOnWriteArrayList<JsonObject>()

    @Volatile
    private var isSetUp = false

    override fun start(code: String, listener: SdkCoreEngine.Listener) {
        this.listener = listener
        if (hangsConnecting) return
        later(connectDelayMs) {
            if (startFailure != null) {
                listener.onFailure(startFailure)
            } else {
                listener.onCodeWillRun()
                listener.onStarted()
            }
        }
    }

    private fun later(delayMs: Long, task: () -> Unit) {
        if (delayMs <= 0) {
            task()
            return
        }
        Thread {
            Thread.sleep(delayMs)
            if (!isClosed) task()
        }.start()
    }

    override fun send(json: String) {
        if (isClosed) return
        val message = Json.parseToJsonElement(json) as JsonObject
        received.add(message)
        when (message.string("type")) {
            "start" -> when {
                throwsOnStart -> listener?.onThrow("boom")

                diesOnStart -> listener?.onFailure("the WebView renderer crashed")

                readyProtocol != null -> later(readyDelayMs) {
                    emit(
                        buildJsonObject {
                            put("type", "ready")
                            put("protocol", readyProtocol)
                            put("coreVersion", coreVersion)
                        }
                    )
                }
            }

            "command" -> {
                if (message.string("name") == "setup") isSetUp = true
                if (message.string("name") in unanswered) return
                val notSetUp = needsSetup && !isSetUp
                val code = if (notSetUp) {
                    "fail:${SdkCoreCommandResult.NOT_SETUP}"
                } else {
                    (message["args"] as? JsonObject)?.string("code").orEmpty()
                }
                emit(
                    buildJsonObject {
                        put("type", "command.result")
                        put("id", message.string("id"))
                        if (code.startsWith("fail:")) {
                            put(
                                "error",
                                buildJsonObject {
                                    put("code", code.removePrefix("fail:"))
                                    put("message", "failed on purpose")
                                }
                            )
                        } else {
                            put("ok", true)
                        }
                    }
                )
            }
        }
    }

    fun emit(message: JsonObject) {
        listener?.onMessage(message.toString())
    }

    override fun close() {
        isClosed = true
    }
}

private const val POLL_INTERVAL_MS = 20L

/** Waits until [condition] holds, checking every [POLL_INTERVAL_MS], or fails with [description]. */
internal fun waitUntil(description: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (!condition()) {
        if (System.nanoTime() > deadline) fail("Timed out waiting for: $description")
        Thread.sleep(POLL_INTERVAL_MS)
    }
}

/** Calls a command and waits for its answer. */
internal fun SdkCoreShell.callAndWait(
    name: String,
    args: JsonObject = JsonObject(emptyMap()),
    timeoutMs: Long = 10_000
): SdkCoreCommandResult? {
    val result = AtomicReference<SdkCoreCommandResult>()
    val answered = CountDownLatch(1)
    call(name, args) { answer ->
        result.set(answer)
        answered.countDown()
    }
    answered.await(timeoutMs, TimeUnit.MILLISECONDS)
    return result.get()
}

internal fun SdkCoreCommandResult?.isNotSetup(): Boolean =
    this is SdkCoreCommandResult.Failure && code == SdkCoreCommandResult.NOT_SETUP
