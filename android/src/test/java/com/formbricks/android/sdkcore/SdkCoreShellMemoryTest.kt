package com.formbricks.android.sdkcore

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Feature `memory`: SDK Core keeps the Embedded Data bag in memory only, so the shell holds its last
 * `memory.save` and hands it to the copy it starts after an engine died. The rules about the bag stay
 * in SDK Core; the shell never reads the string.
 */
class SdkCoreShellMemoryTest {
    private val engines = CopyOnWriteArrayList<PuppetSdkCoreEngine>()
    private val shells = mutableListOf<SdkCoreShell>()

    @After
    fun tearDown() {
        shells.forEach { it.shutDown() }
    }

    private fun startedShell(
        nextEngine: () -> PuppetSdkCoreEngine = {
            PuppetSdkCoreEngine()
        }
    ): SdkCoreShell {
        val shell = SdkCoreShell(
            SdkCoreShell.Dependencies(
                loader = FixedSdkCoreLoader(
                    SdkCoreSource("// fake", "0.0.0-test", "", SdkCoreSource.Kind.TEST)
                ),
                makeEngine = { nextEngine().also { engines.add(it) } },
                storage = InMemorySdkCoreStorage(),
                transport = { _, _ -> },
                presenter = FakeSurveyPresenter(),
                log = LogRecorder()::record
            )
        ).also { shells.add(it) }
        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreShell.State.READY, shell.settled())
        return shell
    }

    private fun PuppetSdkCoreEngine.startMessage(): JsonObject = received.first {
        it.string("type") ==
            "start"
    }

    private fun SdkCoreShell.saveMemory(value: String) {
        engines.last().emit(
            buildJsonObject {
                put("type", "memory.save")
                put("value", value)
            }
        )
        settled()
    }

    @Test
    fun aRestartedCopyStartsWithTheLastMemory() {
        val shell = startedShell()
        shell.saveMemory("{\"embeddedData\":{\"plan\":\"free\"}}")
        shell.saveMemory("{\"embeddedData\":{\"plan\":\"pro\"}}")

        engines.last().listener?.onFailure("the WebView renderer crashed")

        assertEquals(SdkCoreShell.State.READY, shell.settled())
        assertEquals(2, engines.size)
        assertTrue("memory" !in engines.first().startMessage())
        assertEquals(
            JsonPrimitive("{\"embeddedData\":{\"plan\":\"pro\"}}"),
            engines.last().startMessage()["memory"]
        )
    }

    @Test
    fun anEmbeddedDataWriteTheDeadEngineNeverAnsweredIsSentAgain() {
        val first = PuppetSdkCoreEngine(unanswered = setOf("setEmbeddedData", "clearEmbeddedData"))
        val shell =
            startedShell(nextEngine = { if (engines.isEmpty()) first else PuppetSdkCoreEngine() })
        assertEquals(
            SdkCoreCommandResult.Ok,
            shell.callAndWait(
                "setup",
                buildJsonObject {
                    put("appUrl", APP_URL)
                }
            )
        )
        val data = buildJsonObject { put("data", buildJsonObject { put("plan", "pro") }) }
        shell.call("setEmbeddedData", data)
        shell.call("clearEmbeddedData", buildJsonObject { put("key", "seats") })
        waitUntil("the write reached the engine") {
            first.received.any {
                it.string("name") ==
                    "clearEmbeddedData"
            }
        }

        first.listener?.onFailure("the WebView renderer crashed")

        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("track"))
        val restarted = engines.last().received.filter { it.string("type") == "command" }
        assertEquals(
            listOf("setup", "setEmbeddedData", "clearEmbeddedData", "track"),
            restarted.map { it.string("name") }
        )
        assertEquals(data, restarted[1]["args"])
    }

    @Test
    fun aLogoutWithNoCopyRunningForgetsTheMemory() {
        val shell = startedShell()
        shell.saveMemory("{\"embeddedData\":{\"hashedId\":\"abc\"}}")
        engines.last().listener?.onFailure("the WebView renderer crashed")
        assertEquals(SdkCoreShell.State.READY, shell.settled())
        engines.last().listener?.onFailure("the WebView renderer crashed again")
        assertEquals(SdkCoreShell.State.BROKEN, shell.settled())

        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("logout"))
        shell.start(APP_URL, loggingEnabled = false)

        assertEquals(SdkCoreShell.State.READY, shell.settled())
        assertNull(engines.last().startMessage()["memory"])
    }

    /** Engine callbacks queue behind whatever runs, so a few barriers in a row, as in SdkCoreShellTest. */
    private fun SdkCoreShell.settled(): SdkCoreShell.State {
        repeat(SETTLE_ROUNDS - 1) { currentState }
        return currentState
    }

    private companion object {
        const val APP_URL = "https://app.formbricks.test"
        const val SETTLE_ROUNDS = 5
    }
}
