package com.formbricks.android.sdkcore

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The conformance script (the monorepo's `packages/sdk-core/src/conformance/README.md`): a fake SDK
 * Core that runs scripted checks against this shell in a real engine, once per engine. Every run
 * follows the README's "Runs" table, in its order, and every check in its table must arrive with
 * `ok: true`.
 *
 * The harness drives [SdkCoreShell], the bridge every public method goes through: the README's
 * "restart" is a new shell on the same storage, which the public API cannot express. The test
 * server is [StubServer] under the shell's own OkHttp client, which the README allows.
 */
@RunWith(Parameterized::class)
class SdkCoreConformanceInstrumentedTest(private val engine: EngineUnderTest) {
    private val storage = InMemorySdkCoreStorage()
    private val presenter = FakeSurveyPresenter()
    private val server = StubServer(::testServer)
    private val shells = mutableListOf<Pair<SdkCoreShell, LogRecorder>>()

    @Before
    fun setUp() {
        engine.assumeAvailable(targetContext)
    }

    @After
    fun tearDown() {
        shells.forEach { it.first.shutDown() }
    }

    @Test
    fun everyConformanceCheckPasses() {
        val source = conformanceSource()
        runTheFakesOwnRuns(source)
        val harnessChecks = mapOf(
            "protocol.mismatch" to runProtocolMismatch(source),
            "queue.notSetup" to runNeverReady(source)
        )
        storage.clear()

        val verdicts = verdicts(harnessChecks)
        for (name in CHECKS) {
            val verdict = verdicts[name] ?: (false to "No result arrived")
            assertTrue("${engine.engineName} $name: ${verdict.second}", verdict.first)
        }
    }

    /** Runs 1 to 5, whose checks the fake reports itself. */
    private fun runTheFakesOwnRuns(source: SdkCoreSource) {
        // 1. main: clear storage, start.
        storage.clear()
        val main = start(source)
        main.first.call(
            "setup",
            buildJsonObject {
                put("appUrl", APP_URL)
                put("workspaceId", "conformance-workspace")
            }
        )
        main.first.call("track", code("conformance:main"))
        waitForRun("main", main.second)

        // 2. restart.
        val restart = start(source)
        restart.first.call("track", code("conformance:restart"))
        waitForRun("restart", restart.second)

        // 3. restart. 4. Clear storage and arm the queue run in run 3's shell.
        val removed = start(source)
        removed.first.call("track", code("conformance:removed"))
        waitForRun("removed", removed.second)
        storage.clear()
        removed.first.callAndWait("track", code("conformance:arm:queue"), RUN_TIMEOUT_MS)

        // 5. restart, then a setup and 105 calls right away, before `ready`. The setup is kept.
        val queue = start(source)
        queue.first.call(
            "setup",
            buildJsonObject {
                put("appUrl", APP_URL)
                put("workspaceId", "conformance-workspace")
            }
        )
        for (call in 1..105) queue.first.call("track", code("conformance:queue:$call"))
        waitForRun("queue", queue.second)
        assertEquals(
            "The shell warns once per dropped call",
            6,
            queue.second.messages(SdkCoreLogLevel.WARN).count { it.startsWith("Dropped \"track\"") }
        )
    }

    /** 6. Clear storage, start, arm. 7. Restart: the copy answers protocol 2 and must be refused. */
    private fun runProtocolMismatch(source: SdkCoreSource): Pair<Boolean, String> {
        storage.clear()
        val armed = start(source).first
        armed.callAndWait("track", code("conformance:arm:protocol-mismatch"), RUN_TIMEOUT_MS)
        val mismatch = start(source)
        val result =
            mismatch.first.callAndWait("track", code("conformance:after-mismatch"), RUN_TIMEOUT_MS)
        val reachedCopy = records(mismatch.second).any { it.string("kind") == "check" }
        return if (result.isNotSetup() && !reachedCopy) {
            true to "The shell refused a copy that answered another protocol"
        } else {
            false to "The call reached the copy or didn't end as not_setup: $result"
        }
    }

    /** 8. Clear storage, start, arm. 9. Restart: the copy never sends ready. */
    private fun runNeverReady(source: SdkCoreSource): Pair<Boolean, String> {
        storage.clear()
        val armed = start(source).first
        armed.callAndWait("track", code("conformance:arm:never-ready"), RUN_TIMEOUT_MS)
        val neverReady = start(source)
        val started = System.currentTimeMillis()
        val answers = CopyOnWriteArrayList<SdkCoreCommandResult>()
        repeat(3) {
            neverReady.first.call("track", code("conformance:never-ready")) { answers.add(it) }
        }
        waitUntil("three calls end", timeoutMs = NEVER_READY_LIMIT_MS) { answers.size == 3 }
        val results = answers.toList()
        val elapsed = System.currentTimeMillis() - started
        return if (results.size == 3 && results.all { it.isNotSetup() }) {
            true to "Calls made while SDK Core never loads end as not_setup (${elapsed}ms)"
        } else {
            false to "Not every call ended as not_setup within 11 s: $results"
        }
    }

    /** One verdict per check: a failing report beats a passing one. */
    private fun verdicts(
        harnessChecks: Map<String, Pair<Boolean, String>>
    ): Map<String, Pair<Boolean, String>> {
        val reported = shells.flatMap { records(it.second) }
            .filter { it.string("kind") == "check" && it.string("check") != null }
            .map { record ->
                val ok = (record["ok"] as? JsonPrimitive)?.booleanOrNull == true
                record.string("check")!! to (ok to record.string("message").orEmpty())
            }
        val verdicts = mutableMapOf<String, Pair<Boolean, String>>()
        for ((name, verdict) in reported + harnessChecks.toList()) {
            if (verdicts[name]?.first != false) verdicts[name] = verdict
        }
        return verdicts
    }

    /**
     * A restart: the previous shell stops, as the app it ran in did, and a new one starts on the
     * same storage with logging on, because the results come as log lines.
     */
    private fun start(source: SdkCoreSource): Pair<SdkCoreShell, LogRecorder> {
        shells.lastOrNull()?.first?.shutDown()
        val logs = LogRecorder()
        val shell = testShell(engine, source, storage, presenter, logs, server)
        shell.start(APP_URL, loggingEnabled = true)
        return (shell to logs).also { shells.add(it) }
    }

    private fun code(value: String) = buildJsonObject { put("code", value) }

    private fun records(logs: LogRecorder): List<JsonObject> = logs.all.mapNotNull { (_, line) ->
        if (!line.startsWith(RESULT_PREFIX)) return@mapNotNull null
        Json.parseToJsonElement(line.removePrefix(RESULT_PREFIX)) as? JsonObject
    }

    private fun waitForRun(run: String, logs: LogRecorder) {
        waitUntil("the $run run reported", RUN_TIMEOUT_MS) {
            records(logs).any { it.string("kind") == "run" && it.string("run") == run }
        }
    }

    /** The README's test server: `GET /conformance/config`, `POST /conformance/echo`, 404 for the rest. */
    private fun testServer(request: okhttp3.Request, body: String): StubServer.Reply =
        when (request.method to request.url.encodedPath) {
            "GET" to "/conformance/config" -> StubServer.Reply(
                200,
                mapOf("Content-Type" to "application/json"),
                buildJsonObject { put("otherOrigin", OTHER_ORIGIN) }.toString()
            )

            "POST" to "/conformance/echo" -> StubServer.Reply(
                201,
                mapOf(
                    "Content-Type" to "application/json",
                    "X-Conformance" to request.header("x-conformance").orEmpty()
                ),
                body
            )

            else -> StubServer.Reply(404, mapOf("Content-Type" to "text/plain"), "Not found")
        }

    companion object {
        private const val APP_URL = "https://conformance.test"
        private const val OTHER_ORIGIN = "https://other.conformance.test"
        private const val RESULT_PREFIX = "[formbricks-conformance] "

        /** The fake's own runs report in about 6 s against a correct shell; this is generous. */
        private const val RUN_TIMEOUT_MS = 90_000L

        /** The shell gives up after 10 s; the README allows 11. */
        private const val NEVER_READY_LIMIT_MS = 11_000L

        private val CHECKS = listOf(
            "baseline.timers", "baseline.globals", "start.preferredLanguages", "http.roundTrip",
            "http.status", "http.otherOrigin", "messages.unknown", "survey.oneEnd", "survey.busy",
            "storage.order", "storage.saved", "storage.removed", "queue.order",
            "protocol.mismatch", "queue.notSetup"
        )

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun engines(): List<EngineUnderTest> = EngineUnderTest.entries
    }
}
