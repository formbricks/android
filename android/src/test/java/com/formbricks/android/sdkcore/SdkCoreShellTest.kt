package com.formbricks.android.sdkcore

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shell's side of the bridge, message by message (spec sections 3, 5 and 7), on a puppet
 * engine. The conformance script covers the same rules end to end in both real engines
 * (SdkCoreConformanceInstrumentedTest); these pin each rule on its own, engine-agnostic.
 */
class SdkCoreShellTest {
    private val logs = LogRecorder()
    private val storage = InMemorySdkCoreStorage()
    private val presenter = FakeSurveyPresenter()
    private val engines = CopyOnWriteArrayList<PuppetSdkCoreEngine>()
    private val requests = CopyOnWriteArrayList<SdkCoreHttpRequest>()
    private var transportOutcome: SdkCoreHttpOutcome =
        SdkCoreHttpOutcome.Answer(
            200,
            mapOf("content-type" to "application/json"),
            "{\"secret\":1}"
        )
    private var nextEngine: () -> PuppetSdkCoreEngine = { PuppetSdkCoreEngine() }
    private var source: SdkCoreSource? =
        SdkCoreSource("// fake", "0.0.0-test", "", SdkCoreSource.Kind.TEST)
    private val shells = mutableListOf<SdkCoreShell>()

    @After
    fun tearDown() {
        shells.forEach { it.shutDown() }
    }

    private fun makeShell(readyTimeoutMs: Long = 10_000): SdkCoreShell = SdkCoreShell(
        SdkCoreShell.Dependencies(
            loader = FixedSdkCoreLoader(source),
            makeEngine = { nextEngine().also { engines.add(it) } },
            storage = storage,
            transport = { request, done ->
                requests.add(request)
                done(transportOutcome)
            },
            presenter = presenter,
            log = logs::record,
            readyTimeoutMs = readyTimeoutMs,
            observeToCore = logs::recordToCore
        )
    ).also { shells.add(it) }

    private fun startedShell(): SdkCoreShell = makeShell().also {
        it.start(APP_URL, loggingEnabled = true)
        assertEquals(SdkCoreShell.State.READY, it.settled())
    }

    /**
     * The state once the shell's thread has nothing left to do. Engine callbacks queue behind
     * whatever is running, so one barrier is not always enough; a few in a row are.
     */
    private fun SdkCoreShell.settled(): SdkCoreShell.State {
        repeat(SETTLE_ROUNDS - 1) { currentState }
        return currentState
    }

    private fun engine(): PuppetSdkCoreEngine = engines.last()

    /** Makes the puppet send [message] and waits until the shell has handled it. */
    private fun SdkCoreShell.emit(message: JsonObject) {
        engine().emit(message)
        settled()
    }

    private fun message(
        type: String,
        build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {
        }
    ) = buildJsonObject {
        put("type", type)
        build()
    }

    // Start, ready and the info line

    @Test
    fun startSendsTheSavedDataAndNoOldSdkData() {
        storage.save("{\"saved\":true}")
        startedShell()
        val start = engine().received.first()
        assertEquals("start", start.string("type"))
        assertEquals(JsonPrimitive("{\"saved\":true}"), start["saved"])
        assertEquals(JsonPrimitive("debug"), start["logLevel"])
        assertFalse("oldSdkData" in start)
    }

    @Test
    fun withNothingSavedStartCarriesNull() {
        startedShell()
        assertEquals(JsonNull, engine().received.first()["saved"])
    }

    @Test
    fun afterReadyOneInfoLineNamesTheCopyTheProtocolAndTheEngine() {
        startedShell()
        assertEquals(
            listOf("SDK Core 0.0.0-test (test), protocol 1, engine Puppet"),
            logs.messages(SdkCoreLogLevel.INFO)
        )
    }

    @Test
    fun aSecondStartWhileRunningStartsNothing() {
        val shell = startedShell()
        shell.start(APP_URL, loggingEnabled = true)
        assertEquals(1, engines.size)
        assertEquals(SdkCoreShell.State.READY, shell.settled())
    }

    // Failures: one error, every call not_setup, retried by the next start

    @Test
    fun anEngineThatCannotStartBreaksTheCopyAndTheNextStartRetries() {
        nextEngine = { PuppetSdkCoreEngine(startFailure = "no WebView") }
        val shell = makeShell()
        val waiting = mutableListOf<SdkCoreCommandResult>()
        shell.call("track", buildJsonObject { put("code", "a") }) { waiting.add(it) }
        shell.start(APP_URL, loggingEnabled = false)

        assertEquals(SdkCoreShell.State.BROKEN, shell.settled())
        assertEquals(1, logs.messages(SdkCoreLogLevel.ERROR).size)
        assertTrue(logs.messages(SdkCoreLogLevel.ERROR).single().contains("no WebView"))
        assertTrue(waiting.single().isNotSetup())
        assertTrue(shell.callAndWait("track").isNotSetup())

        nextEngine = { PuppetSdkCoreEngine() }
        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreShell.State.READY, shell.settled())
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("track"))
    }

    @Test
    fun theReadyTimerStartsWhenTheCodeIsAboutToRunNotWhenTheEngineIsMade() {
        nextEngine = { PuppetSdkCoreEngine(connectDelayMs = 300, readyDelayMs = 300) }
        val shell = makeShell(readyTimeoutMs = 500)
        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("track"))
        assertEquals(emptyList<String>(), logs.messages(SdkCoreLogLevel.ERROR))
    }

    @Test
    fun anEngineThatNeverGetsToTheCodeBreaksTheShellAfterTheTimeout() {
        nextEngine = { PuppetSdkCoreEngine(hangsConnecting = true) }
        val shell = makeShell(readyTimeoutMs = 200)
        shell.start(APP_URL, loggingEnabled = false)
        assertTrue(shell.callAndWait("track", timeoutMs = 5_000).isNotSetup())
        assertEquals(SdkCoreShell.State.BROKEN, shell.settled())
        assertTrue(
            logs.messages(SdkCoreLogLevel.ERROR).single().contains("engine did not start within")
        )
    }

    @Test
    fun aMissingBundledCopyBreaksTheCopy() {
        source = null
        val shell = makeShell()
        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreShell.State.BROKEN, shell.settled())
        assertTrue(
            logs.messages(SdkCoreLogLevel.ERROR).single().contains("bundled copy is missing")
        )
    }

    @Test
    fun noReadyInTimeBreaksTheCopy() {
        nextEngine = { PuppetSdkCoreEngine(readyProtocol = null) }
        val shell = makeShell(readyTimeoutMs = 200)
        shell.start(APP_URL, loggingEnabled = false)
        val result = shell.callAndWait("track", timeoutMs = 5_000)
        assertTrue(result.isNotSetup())
        assertEquals(SdkCoreShell.State.BROKEN, shell.settled())
        assertTrue(logs.messages(SdkCoreLogLevel.ERROR).single().contains("sent no ready"))
        assertTrue(engine().isClosed)
    }

    @Test
    fun anotherProtocolIsRefused() {
        nextEngine = { PuppetSdkCoreEngine(readyProtocol = 2) }
        val shell = makeShell()
        shell.start(APP_URL, loggingEnabled = false)
        assertTrue(shell.callAndWait("track").isNotSetup())
        assertTrue(logs.messages(SdkCoreLogLevel.ERROR).single().contains("protocol 2"))
        assertEquals("stop", engine().received.last().string("type"))
        assertTrue(engine().received.none { it.string("type") == "command" })
    }

    @Test
    fun aThrowDuringStartBreaksTheCopy() {
        nextEngine = { PuppetSdkCoreEngine(throwsOnStart = true) }
        val shell = makeShell()
        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreShell.State.BROKEN, shell.settled())
        assertTrue(logs.messages(SdkCoreLogLevel.ERROR).single().contains("threw during start"))
    }

    @Test
    fun aThrowAfterReadyIsLoggedAndTheShellCarriesOn() {
        val shell = startedShell()
        engine().listener?.onThrow("late boom")
        assertEquals(SdkCoreShell.State.READY, shell.settled())
        assertEquals(listOf("SDK Core threw: late boom"), logs.messages(SdkCoreLogLevel.ERROR))
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("track"))
    }

    @Test
    fun anEngineThatDiesAfterReadyRestartsOnce() {
        val shell = startedShell()
        shell.emit(
            message("survey.show") {
                put("id", "show-1")
                put("props", showProps())
            }
        )
        engine().listener?.onFailure("the JavaScriptSandbox isolate stopped")

        assertEquals(SdkCoreShell.State.READY, shell.settled())
        assertEquals(2, engines.size)
        assertEquals("an open survey goes with its engine", 1, presenter.dismissCount)
        assertEquals("start", engine().received.first().string("type"))
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("track"))
        assertEquals(
            1,
            logs.messages(SdkCoreLogLevel.ERROR).count { it.contains("isolate stopped") }
        )
    }

    @Test
    fun aRestartedCopyIsSetUpAgainBeforeAnyOtherCall() {
        nextEngine = { PuppetSdkCoreEngine(needsSetup = true) }
        val shell = startedShell()
        val setupArgs = buildJsonObject {
            put("appUrl", APP_URL)
            put("workspaceId", "workspace-1")
            put("appearance", "light")
        }
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("setup", setupArgs))
        shell.call("setAppearance", buildJsonObject { put("appearance", "dark") })

        engine().listener?.onFailure("the WebView renderer crashed")

        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("track"))
        assertEquals(2, engines.size)
        val restarted = engine().received.filter { it.string("type") == "command" }
        assertEquals(
            listOf("setup", "setAppearance", "track"),
            restarted.map { it.string("name") }
        )
        assertEquals(setupArgs, restarted[0]["args"])
        assertEquals(JsonPrimitive("dark"), (restarted[1]["args"] as JsonObject)["appearance"])
    }

    @Test
    fun aLogoutTheDeadEngineNeverAnsweredIsSentAgainAfterSetup() {
        val first = PuppetSdkCoreEngine(unanswered = setOf("logout"))
        nextEngine = { if (engines.isEmpty()) first else PuppetSdkCoreEngine() }
        val shell = startedShell()
        val setupArgs = buildJsonObject { put("appUrl", APP_URL) }
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("setup", setupArgs))
        shell.call("logout")
        waitUntil("the logout reached the engine") {
            first.received.any { it.string("name") == "logout" }
        }

        first.listener?.onFailure("the WebView renderer crashed")

        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("track"))
        val restarted = engine().received.filter { it.string("type") == "command" }
        assertEquals(listOf("setup", "logout", "track"), restarted.map { it.string("name") })
    }

    @Test
    fun aLogoutWhileBrokenRemovesTheSavedState() {
        storage.save("{\"user\":\"user-1\"}")
        source = null
        val shell = makeShell()
        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreShell.State.BROKEN, shell.settled())

        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("logout"))
        assertNull(storage.read())
        assertTrue(shell.callAndWait("track").isNotSetup())
    }

    @Test
    fun aLogoutWaitingWhenTheCopyBreaksRemovesTheSavedState() {
        storage.save("{\"user\":\"user-1\"}")
        nextEngine = { PuppetSdkCoreEngine(readyProtocol = null) }
        val shell = makeShell(readyTimeoutMs = 200)
        shell.start(APP_URL, loggingEnabled = false)

        assertTrue(shell.callAndWait("logout", timeoutMs = 5_000).isNotSetup())
        assertEquals(SdkCoreShell.State.BROKEN, shell.settled())
        assertNull(storage.read())
    }

    @Test
    fun aSecondDeathBreaksTheCopyWithoutCrashingAndTheNextStartRetries() {
        val shell = startedShell()
        engine().listener?.onFailure("the WebView renderer crashed")
        assertEquals(SdkCoreShell.State.READY, shell.settled())
        engine().listener?.onFailure("the WebView renderer crashed again")

        assertEquals(SdkCoreShell.State.BROKEN, shell.settled())
        assertTrue(logs.messages(SdkCoreLogLevel.ERROR).last().contains("crashed again"))
        assertTrue(shell.callAndWait("track").isNotSetup())

        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreShell.State.READY, shell.settled())
        assertEquals(3, engines.size)
    }

    @Test
    fun aForcedSetupOnARunningCopyAllowsAnotherRestart() {
        val shell = startedShell()
        engine().listener?.onFailure("the WebView renderer crashed")
        assertEquals(SdkCoreShell.State.READY, shell.settled())
        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("setup"))

        engine().listener?.onFailure("the WebView renderer crashed again")

        assertEquals(SdkCoreShell.State.READY, shell.settled())
        assertEquals(3, engines.size)
    }

    @Test
    fun messagesFromAnEngineThatHasGoneAreDropped() {
        val shell = startedShell()
        val old = engine()
        old.listener?.onFailure("killed")
        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreShell.State.READY, shell.settled())
        old.emit(message("storage.save") { put("value", "from the old engine") })
        shell.settled()
        assertNull(storage.read())
    }

    // Commands

    @Test
    fun callsMadeBeforeReadyWaitAndOnlyTheNewestHundredArrive() {
        val shell = makeShell()
        repeat(105) { shell.call("track", buildJsonObject { put("code", "c${it + 1}") }) }
        shell.start(APP_URL, loggingEnabled = false)
        assertEquals(SdkCoreShell.State.READY, shell.settled())

        val codes = logs.receivedCommands.map { it.second.string("code") }
        assertEquals((6..105).map { "c$it" }, codes)
        assertEquals(
            5,
            logs.messages(SdkCoreLogLevel.WARN).count {
                it.startsWith("Dropped \"track\"")
            }
        )
    }

    @Test
    fun aCommandEndsWithSdkCoresAnswer() {
        val shell = startedShell()
        assertEquals(
            SdkCoreCommandResult.Ok,
            shell.callAndWait(
                "track",
                buildJsonObject {
                    put("code", "a")
                }
            )
        )
        assertEquals(
            SdkCoreCommandResult.Failure("forbidden", "failed on purpose"),
            shell.callAndWait("track", buildJsonObject { put("code", "fail:forbidden") })
        )
    }

    // Storage, logs, events

    @Test
    fun storageMessagesAreAppliedInOrder() {
        val shell = startedShell()
        shell.emit(message("storage.save") { put("value", "1") })
        shell.emit(message("storage.remove"))
        shell.emit(message("storage.save") { put("value", "2") })
        shell.emit(message("storage.save") { put("value", "3") })
        assertEquals(listOf("save", "remove", "save", "save"), storage.operations)
        assertEquals("3", storage.read())
    }

    @Test
    fun sdkCoreLogLinesKeepTheirLevel() {
        val shell = startedShell()
        for (level in listOf("error", "warn", "info", "debug")) {
            shell.emit(
                message("log") {
                    put("level", level)
                    put("message", "a $level line")
                }
            )
        }
        assertEquals(listOf("a error line"), logs.messages(SdkCoreLogLevel.ERROR))
        assertEquals(listOf("a warn line"), logs.messages(SdkCoreLogLevel.WARN))
        assertTrue("a info line" in logs.messages(SdkCoreLogLevel.INFO))
        assertEquals(listOf("a debug line"), logs.messages(SdkCoreLogLevel.DEBUG))
    }

    @Test
    fun unknownMessagesFieldsAndEventsAreIgnored() {
        val shell = startedShell()
        shell.emit(message("no.such.message") { put("id", "x") })
        shell.emit(
            message("command.result") {
                put("id", "never-sent")
                put("ok", true)
            }
        )
        shell.emit(message("event") { put("name", "formbricks_survey_shown") })
        engine().listener?.onMessage("not json")
        shell.emit(
            message("storage.save") {
                put("value", "kept")
                put("unknownField", 1)
            }
        )
        assertEquals(SdkCoreShell.State.READY, shell.settled())
        assertEquals("kept", storage.read())
        assertEquals(emptyList<String>(), logs.messages(SdkCoreLogLevel.ERROR))
    }

    // HTTP

    @Test
    fun onlyTheAppUrlsOriginIsAnsweredAndBodiesAreNeverLogged() {
        val shell = startedShell()
        shell.emit(
            httpRequest("r1", "$APP_URL/api/v1/environment", method = "POST", body = "posted body")
        )
        shell.emit(httpRequest("r2", "https://other.formbricks.test/steal"))
        shell.settled()

        assertEquals(listOf("$APP_URL/api/v1/environment"), requests.map { it.url })
        val responses = engine().received.filter { it.string("type") == "http.response" }
        val answered = responses.single { it.string("id") == "r1" }
        assertEquals(JsonPrimitive(200), answered["status"])
        assertEquals("{\"secret\":1}", answered.string("body"))
        assertEquals("network", responses.single { it.string("id") == "r2" }.string("error"))
        assertTrue(
            logs.messages(
                SdkCoreLogLevel.WARN
            ).single().contains("https://other.formbricks.test:443")
        )
        assertTrue(
            logs.all.none {
                it.second.contains("secret") || it.second.contains("posted body")
            }
        )
    }

    @Test
    fun aRequestCarriesItsMethodHeadersBodyAndTimeout() {
        val shell = startedShell()
        shell.emit(httpRequest("r1", "$APP_URL/api/v2/user", method = "POST", body = "posted body"))
        shell.settled()
        val request = requests.single()
        assertEquals("POST", request.method)
        assertEquals(mapOf("content-type" to "application/json"), request.headers)
        assertEquals("posted body", request.body)
        assertEquals(10_000L, request.timeoutMs)
    }

    @Test
    fun aNetworkFailureIsANetworkError() {
        transportOutcome = SdkCoreHttpOutcome.NetworkError
        val shell = startedShell()
        shell.emit(httpRequest("r1", "$APP_URL/api/v1/environment"))
        shell.settled()
        val response = engine().received.single { it.string("type") == "http.response" }
        assertEquals("network", response.string("error"))
    }

    @Test
    fun aStartWithAnotherAppUrlWhileRunningKeepsTheFirstOrigin() {
        val shell = startedShell()
        shell.start("https://other.formbricks.test", loggingEnabled = true)
        shell.emit(httpRequest("r1", "$APP_URL/api/v1/environment"))
        shell.emit(httpRequest("r2", "https://other.formbricks.test/api/v1/environment"))
        shell.settled()

        assertEquals(listOf("$APP_URL/api/v1/environment"), requests.map { it.url })
        val responses = engine().received.filter { it.string("type") == "http.response" }
        assertEquals(JsonPrimitive(200), responses.single { it.string("id") == "r1" }["status"])
        assertEquals("network", responses.single { it.string("id") == "r2" }.string("error"))
    }

    @Test
    fun aSetupForAnotherOriginIsRefusedAndNeverReplayed() {
        val shell = startedShell()
        val firstSetup = buildJsonObject {
            put("appUrl", APP_URL)
            put("workspaceId", "workspace-1")
        }
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("setup", firstSetup))

        val refused = shell.callAndWait(
            "setup",
            buildJsonObject {
                put("appUrl", "https://other.formbricks.test")
                put("workspaceId", "workspace-2")
            }
        )
        assertEquals("invalid_input", (refused as? SdkCoreCommandResult.Failure)?.code)
        assertEquals(1, engine().received.count { it.string("name") == "setup" })

        engine().listener?.onFailure("the WebView renderer crashed")
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("track"))
        assertEquals(2, engines.size)
        val replayed = engine().received.filter { it.string("name") == "setup" }
        assertEquals(listOf(firstSetup), replayed.map { it["args"] })
    }

    private fun httpRequest(id: String, url: String, method: String = "GET", body: String? = null) =
        message("http.request") {
            put("id", id)
            put("method", method)
            put("url", url)
            put("headers", buildJsonObject { put("content-type", "application/json") })
            if (body != null) put("body", body)
            put("timeoutMs", 10_000)
        }

    // Surveys

    private fun showProps(appUrl: String? = APP_URL) = buildJsonObject {
        if (appUrl != null) put("appUrl", appUrl)
    }

    private fun show(id: String, appUrl: String?) = message("survey.show") {
        put("id", id)
        put("props", showProps(appUrl))
    }

    /** The renderer loads from the survey's `appUrl`, so SDK Core can't point it at another server. */
    @Test
    fun aShowOnlyOpensOnTheOriginTheShellRunsWith() {
        val shell = startedShell()
        // SDK Core refuses a setup for another server; the shell keeps the first one too.
        shell.start("https://other.formbricks.test", loggingEnabled = true)
        val refused = listOf(
            "https://other.formbricks.test",
            "http://app.formbricks.test",
            "https://app.formbricks.test:8443",
            "javascript:alert(1)",
            "file:///sdcard/surveys.js",
            "not a url",
            null
        )
        refused.forEachIndexed { index, appUrl -> shell.emit(show("refused-$index", appUrl)) }
        val sameOrigin = "HTTPS://App.Formbricks.test:443/"
        shell.emit(show("accepted", sameOrigin))

        assertEquals(listOf(showProps(sameOrigin)), presenter.presentedProps)
        val failed = engine().received.filter { it.string("type") == "survey.failed" }
        assertEquals(refused.indices.map { "refused-$it" }, failed.map { it.string("id") })
        assertTrue(failed.all { it.string("reason").orEmpty().contains("appUrl") })
    }

    @Test
    fun aShowIsPresentedWithItsPropsAndASecondOneIsBusy() {
        val shell = startedShell()
        val props = buildJsonObject {
            put("appUrl", APP_URL)
            put("survey", buildJsonObject { put("id", "s1") })
        }
        shell.emit(
            message("survey.show") {
                put("id", "show-1")
                put("props", props)
            }
        )
        shell.emit(
            message("survey.show") {
                put("id", "show-2")
                put("props", props)
            }
        )

        assertEquals(listOf(props), presenter.presentedProps)
        val failed = engine().received.single { it.string("type") == "survey.failed" }
        assertEquals("show-2", failed.string("id"))
        assertEquals("busy", failed.string("reason"))
    }

    @Test
    fun everyShowEndsExactlyOnceAndNoneThatWasNeverSent() {
        val shell = startedShell()
        shell.emit(
            message("survey.show") {
                put("id", "show-1")
                put("props", showProps())
            }
        )
        presenter.send(SurveyShowEvent.DisplayCreated)
        presenter.send(SurveyShowEvent.Closed)
        presenter.send(SurveyShowEvent.Closed)
        shell.emit(message("survey.close") { put("id", "show-1") })
        shell.emit(message("survey.close") { put("id", "never-shown") })
        shell.settled()

        val ends = engine().received.filter {
            it.string("type") == "survey.closed" || it.string("type") == "survey.failed"
        }
        assertEquals(listOf("show-1"), ends.map { it.string("id") })
        assertEquals(1, engine().received.count { it.string("type") == "survey.displayCreated" })
        assertEquals(1, presenter.dismissCount)
    }

    @Test
    fun aRendererThatFailsEndsTheShowAsFailed() {
        presenter.failsEveryShow = true
        val shell = startedShell()
        shell.emit(
            message("survey.show") {
                put("id", "show-1")
                put("props", showProps())
            }
        )
        shell.settled()
        val failed = engine().received.single { it.string("type") == "survey.failed" }
        assertEquals("load error", failed.string("reason"))
    }

    @Test
    fun responsesAndFinishesCarryTheResponseId() {
        val shell = startedShell()
        shell.emit(
            message("survey.show") {
                put("id", "show-1")
                put("props", showProps())
            }
        )
        presenter.send(SurveyShowEvent.ResponseCreated("resp-1"))
        presenter.send(SurveyShowEvent.Closed)
        // A finish may arrive just after the close; SDK Core still counts it.
        presenter.send(SurveyShowEvent.Finished("resp-1"))
        shell.settled()
        val types = engine().received.map { it.string("type") }.filter {
            it?.startsWith("survey.") ==
                true
        }
        assertEquals(listOf("survey.responseCreated", "survey.closed", "survey.finished"), types)
        assertEquals(
            "resp-1",
            engine().received.single { it.string("type") == "survey.finished" }.string("responseId")
        )
    }

    @Test
    fun closeAndUpdateReachThePresenter() {
        val shell = startedShell()
        shell.emit(
            message("survey.show") {
                put("id", "show-1")
                put("props", showProps())
            }
        )
        shell.emit(
            message("survey.update") {
                put("id", "show-1")
                put("appearance", "dark")
            }
        )
        shell.emit(
            message("survey.update") {
                put("id", "other")
                put("appearance", "light")
            }
        )
        shell.emit(message("survey.close") { put("id", "show-1") })
        assertEquals(listOf("dark"), presenter.updatedAppearances)
        assertEquals(1, presenter.dismissCount)
        assertEquals("survey.closed", engine().received.last().string("type"))
    }

    private companion object {
        const val APP_URL = "https://app.formbricks.test"
        const val SETTLE_ROUNDS = 5
    }
}
