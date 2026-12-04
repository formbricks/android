package com.formbricks.android.sdkcore

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Each engine on its own, with small scripts in place of SDK Core: it loads a copy, carries messages
 * both ways in order, gives SDK Core working timers, reports throws, and fails without crashing.
 */
@RunWith(Parameterized::class)
class SdkCoreEngineInstrumentedTest(private val engine: EngineUnderTest) {
    private class Recorder : SdkCoreEngine.Listener {
        val codeWillRun = CountDownLatch(1)
        val started = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val messages = CopyOnWriteArrayList<String>()
        val throws = CopyOnWriteArrayList<String>()

        @Volatile
        var failure: String? = null

        override fun onCodeWillRun() = codeWillRun.countDown()

        override fun onStarted() = started.countDown()

        override fun onMessage(json: String) {
            messages.add(json)
        }

        override fun onThrow(message: String) {
            throws.add(message)
        }

        override fun onFailure(reason: String) {
            failure = reason
            failed.countDown()
        }
    }

    private val engines = mutableListOf<SdkCoreEngine>()

    @Before
    fun setUp() {
        engine.assumeAvailable(targetContext)
    }

    @After
    fun tearDown() {
        engines.forEach { it.close() }
    }

    private fun start(code: String): Pair<SdkCoreEngine, Recorder> {
        val recorder = Recorder()
        val created = engine.make(targetContext).also { engines.add(it) }
        created.start(code, recorder)
        return created to recorder
    }

    private fun started(code: String): Pair<SdkCoreEngine, Recorder> =
        start(code).also { (_, recorder) ->
            val isStarted = recorder.started.await(30, TimeUnit.SECONDS)
            assertTrue("${engine.engineName} did not start: ${recorder.failure}", isStarted)
            assertEquals("the code was announced first", 0L, recorder.codeWillRun.count)
        }

    @Test
    fun messagesGoBothWaysInOrderAndUnchanged() {
        val (created, recorder) = started(ECHO_CORE)
        val tricky = "{\"text\":\"quote \\\" backslash \\\\ separator   emoji 😀\"}"
        created.send("{\"n\":1}")
        created.send(tricky)
        created.send("{\"n\":3}")
        waitUntil("three echoes") { recorder.messages.size == 3 }
        assertEquals(listOf("{\"n\":1}", tricky, "{\"n\":3}"), recorder.messages.toList())
        assertEquals(engine.engineName, created.name)
    }

    @Test
    fun timersRunLaterInDelayOrderAndClearTimeoutCancels() {
        val (created, recorder) = started(TIMER_CORE)
        created.send("{}")
        waitUntil("the timers report") { recorder.messages.isNotEmpty() }
        val report = Json.parseToJsonElement(recorder.messages.first()) as JsonObject
        assertEquals(JsonArray(emptyList()), report["firedAtOnce"])
        assertEquals(
            JsonArray(listOf("0 ms", "10 ms", "30 ms").map(::JsonPrimitive)),
            report["fired"]
        )
    }

    @Test
    fun aThrowInReceiveIsReportedAndTheEngineCarriesOn() {
        val (created, recorder) = started(THROWING_CORE)
        created.send("{\"throw\":true}")
        created.send("{\"n\":2}")
        waitUntil("the echo after the throw") { recorder.messages.isNotEmpty() }
        assertTrue(recorder.throws.single().contains("thrown on purpose"))
        assertEquals(listOf("{\"n\":2}"), recorder.messages.toList())
    }

    @Test
    fun aFileWithoutCreateSdkCoreFailsToStart() {
        val (_, recorder) = start("var somethingElse = 1;")
        assertTrue(recorder.failed.await(30, TimeUnit.SECONDS))
        assertTrue(recorder.failure.orEmpty(), recorder.failure.orEmpty().contains("createSdkCore"))
        assertEquals(1L, recorder.started.count)
        assertEquals("the code ran, so the failure is the copy's", 0L, recorder.codeWillRun.count)
    }

    @Test
    fun aFileThatDoesNotParseFailsToStart() {
        val (_, recorder) = start("var formbricksSdkCore = {{{")
        assertTrue(recorder.failed.await(30, TimeUnit.SECONDS))
        assertEquals(1L, recorder.started.count)
    }

    @Test
    fun theEngineHoldsNothingPastTheBaselineWhereItCan() {
        val (created, recorder) = started(GLOBALS_CORE)
        created.send("{}")
        waitUntil("the globals report") { recorder.messages.isNotEmpty() }
        val report = Json.parseToJsonElement(recorder.messages.first()) as JsonObject
        val present = (report["present"] as JsonArray).map { (it as JsonPrimitive).content }
        assertEquals(JsonPrimitive("function"), report["setTimeout"])
        assertEquals(JsonPrimitive("function"), report["clearTimeout"])
        if (engine == EngineUnderTest.SANDBOX) {
            // A bare engine: the conformance check `baseline.globals` fails on anything listed.
            assertEquals(emptyList<String>(), present)
        } else {
            // In a WebView the browser's globals come with the engine; the page's CSP refuses fetch.
            assertTrue(present.contains("fetch"))
            assertEquals(JsonPrimitive("refused"), report["fetch"])
        }
    }

    @Test
    fun nothingReachesTheListenerAfterClose() {
        val (created, recorder) = started(TIMER_CORE)
        created.send("{}")
        created.close()
        // The timer may still report before close() on a slow device; nothing may come after it.
        val atClose = recorder.messages.toList()
        Thread.sleep(300)
        assertEquals(atClose, recorder.messages.toList())
    }

    @Test
    fun aDeadEngineIsAFailureNotACrash() {
        val (created, recorder) = started(ECHO_CORE)
        val sandboxBefore = if (engine == EngineUnderTest.SANDBOX) connectedSandbox() else null
        engine.kill(created)
        assertTrue("no failure reported", recorder.failed.await(30, TimeUnit.SECONDS))
        if (engine == EngineUnderTest.SANDBOX) {
            assertTrue(
                recorder.failure.orEmpty(),
                recorder.failure.orEmpty().contains("sandbox dead")
            )
            assertTrue("the dead sandbox is forgotten", connectedSandbox() !== sandboxBefore)
        }
        // A new engine starts afterwards, as the next setup's would.
        val (again, nextRecorder) = started(ECHO_CORE)
        again.send("{\"n\":1}")
        waitUntil("an echo from the new engine") { nextRecorder.messages.isNotEmpty() }
    }

    private fun connectedSandbox(): Any? {
        var connected: Any? = null
        val done = CountDownLatch(1)
        SdkCoreSandbox.connect(targetContext) { sandbox, _ ->
            connected = sandbox
            done.countDown()
        }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        return connected
    }

    companion object {
        /** Sends every message straight back. */
        private const val ECHO_CORE = """
            globalThis.formbricksSdkCore = { createSdkCore: function (host) {
              return { receive: function (json) { host.send(json); } };
            } };
        """

        /** The conformance check `baseline.timers`, reported as one message. */
        private const val TIMER_CORE = """
            globalThis.formbricksSdkCore = { createSdkCore: function (host) {
              return { receive: function () {
                var fired = [];
                setTimeout(function () { fired.push("30 ms"); }, 30);
                setTimeout(function () { fired.push("0 ms"); }, 0);
                setTimeout(function () { fired.push("10 ms"); }, 10);
                clearTimeout(setTimeout(function () { fired.push("cleared"); }, 20));
                var firedAtOnce = fired.slice();
                setTimeout(function () {
                  host.send(JSON.stringify({ firedAtOnce: firedAtOnce, fired: fired }));
                }, 150);
              } };
            } };
        """

        private const val THROWING_CORE = """
            globalThis.formbricksSdkCore = { createSdkCore: function (host) {
              return { receive: function (json) {
                if (JSON.parse(json).throw) { throw new Error("thrown on purpose"); }
                host.send(json);
              } };
            } };
        """

        /** Which globals outside the runtime baseline exist, and whether `fetch` gets anywhere. */
        private const val GLOBALS_CORE = """
            globalThis.formbricksSdkCore = { createSdkCore: function (host) {
              return { receive: function () {
                var outside = ["window", "self", "document", "navigator", "location", "localStorage",
                  "sessionStorage", "fetch", "XMLHttpRequest", "URL", "URLSearchParams", "crypto",
                  "console", "setInterval", "clearInterval", "setImmediate", "queueMicrotask",
                  "structuredClone", "TextEncoder", "TextDecoder", "process", "require", "Buffer"];
                var report = {
                  present: outside.filter(function (name) { return name in globalThis; }),
                  setTimeout: typeof setTimeout,
                  clearTimeout: typeof clearTimeout
                };
                if (typeof fetch !== "function") { host.send(JSON.stringify(report)); return; }
                fetch("https://example.com/").then(
                  function () { report.fetch = "allowed"; host.send(JSON.stringify(report)); },
                  function () { report.fetch = "refused"; host.send(JSON.stringify(report)); }
                );
              } };
            } };
        """

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun engines(): List<EngineUnderTest> = EngineUnderTest.entries
    }
}
