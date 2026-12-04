package com.formbricks.android.sdkcore

import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Loader against a fake server (spec section 5, Testing Decision 9): the shell's real OkHttp
 * client, answered in process by [StubServer], and the real on-disk store in a temporary folder.
 * Each case runs the shell, so it checks what actually starts and what the `info` line says. The
 * copies are [FakeCopy] scripts, played by [FakeCopyEngine]; the instrumented
 * `SdkCoreLoaderInstrumentedTest` runs the same scripts in both real engines.
 */
class SdkCoreLoaderTest {
    private val logs = LogRecorder()
    private val host = "${UUID.randomUUID()}.formbricks.test"
    private var appUrl = "https://$host"
    private val root: File = Files.createTempDirectory("sdk-core-loader").toFile()
    private val store = SdkCoreCopyStore { root }
    private val shells = mutableListOf<SdkCoreShell>()
    private var bundled = SdkCoreSource(
        FakeCopy(BUNDLED_VERSION).code,
        BUNDLED_VERSION,
        "",
        SdkCoreSource.Kind.BUNDLED
    )

    @Volatile
    private var nextEngine: () -> SdkCoreEngine = { FakeCopyEngine() }

    @Volatile
    private var enginesMade = 0

    @Volatile
    private var answer: (okhttp3.Request) -> StubServer.Reply? = { null }
    private val server = StubServer { request, _ -> answer(request) }

    @Before
    fun setUp() {
        serveOffline()
    }

    @After
    fun tearDown() {
        quit()
        root.deleteRecursively()
    }

    // The fake server

    /**
     * The manifest names [copy]; the file it names answers with [fileBody], the copy's own code by
     * default. Anything else is a 404.
     */
    private fun serve(
        copy: FakeCopy,
        manifestUrl: String = copy.fileUrl,
        fileBody: String = copy.code,
        fileDelayMs: Long = 0
    ) {
        val manifest = buildJsonObject {
            put(
                "copies",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("protocol", copy.protocol)
                            put("version", copy.version)
                            put("sha256", copy.sha256)
                            put("url", manifestUrl)
                        }
                    )
                )
            )
        }.toString()
        val filePath = "mobile.umd.cjs?v=${copy.sha256.take(12)}"
        answer = { request ->
            val url = request.url.toString()
            when {
                url.endsWith("/js/sdk/mobile.json") ->
                    StubServer.Reply(200, mapOf("Content-Type" to "application/json"), manifest)

                url.endsWith(filePath) -> StubServer.Reply(200, emptyMap(), fileBody, fileDelayMs)

                else -> StubServer.Reply(404, emptyMap(), "")
            }
        }
    }

    private fun serveStatus(status: Int) {
        answer = { StubServer.Reply(status, emptyMap(), "") }
    }

    private fun serveOffline() {
        answer = { null }
    }

    /** What this test's app URL was asked for, as `path?query`. */
    private val requested: List<String>
        get() = server.requests.map { it.url }.filter { it.host == host }.map { url ->
            url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        }

    // The shell

    private fun makeShell(
        readyTimeoutMs: Long = SdkCoreShell.READY_TIMEOUT_MS,
        limits: SdkCoreLoader.Limits = SdkCoreLoader.Limits()
    ): SdkCoreShell {
        val transport = server.transport()
        val bundledCopy = bundled
        return SdkCoreShell(
            SdkCoreShell.Dependencies(
                loader = SdkCoreLoader(
                    store = store,
                    fetcher = transport,
                    bundled = { bundledCopy },
                    log = logs::record,
                    limits = limits
                ),
                makeEngine = {
                    enginesMade += 1
                    nextEngine()
                },
                storage = InMemorySdkCoreStorage(),
                transport = transport,
                presenter = FakeSurveyPresenter(),
                log = logs::record,
                readyTimeoutMs = readyTimeoutMs
            )
        ).also { shells.add(it) }
    }

    /** Starts a shell, as an app launch does, and waits for `ready`. */
    private fun launch(
        readyTimeoutMs: Long = SdkCoreShell.READY_TIMEOUT_MS,
        limits: SdkCoreLoader.Limits = SdkCoreLoader.Limits()
    ): SdkCoreShell {
        val shell = makeShell(readyTimeoutMs, limits)
        shell.start(appUrl, loggingEnabled = true)
        waitUntil("ready") { shell.currentState == SdkCoreShell.State.READY }
        return shell
    }

    /** Ends the app's session; the next [launch] is a later start on the same device. */
    private fun quit() {
        shells.forEach { it.shutDown() }
        shells.clear()
    }

    private val infoLines: List<String>
        get() = logs.messages(SdkCoreLogLevel.INFO).filter { it.startsWith("SDK Core ") }

    private fun info(version: String, kind: String) =
        "SDK Core $version ($kind), protocol 1, engine Puppet"

    private val bundledInfo get() = info(BUNDLED_VERSION, "bundled")

    private fun waitForLog(text: String) =
        waitUntil("a log line with $text") { logs.all.any { it.second.contains(text) } }

    /** Downloads [copy] on a first start and quits, leaving it as the stored copy. */
    private fun storeCopy(copy: FakeCopy) {
        serve(copy)
        launch()
        assertEquals(copy.sha256, store.copyInfo(appUrl)?.sha256)
        quit()
    }

    private fun track(shell: SdkCoreShell) =
        shell.callAndWait("track", buildJsonObject { put("code", "a") })

    // First start

    @Test
    fun aFirstStartRunsTheDownloadedCopyAndStoresIt() {
        val copy = FakeCopy("1.3.0")
        serve(copy)
        val shell = makeShell()
        shell.start(appUrl, loggingEnabled = true)
        // A call made while the copy downloads waits for it.
        assertEquals(SdkCoreCommandResult.Ok, track(shell))

        assertEquals(listOf(info("1.3.0", "downloaded")), infoLines)
        assertEquals(
            "one manifest read per start",
            listOf("/js/sdk/mobile.json", "/js/sdk/${copy.fileUrl}"),
            requested
        )
        assertEquals(SdkCoreStoredCopy(appUrl, 1, "1.3.0", copy.sha256), store.copyInfo(appUrl))
        waitUntil("the crash-guard note is cleared on ready") { store.startingNote(appUrl) == null }
    }

    /** The manifest's relative `url` resolves against the manifest's own URL, path included. */
    @Test
    fun anAppUrlWithAPathKeepsItForTheManifestAndTheFile() {
        appUrl = "https://$host/formbricks/"
        val copy = FakeCopy("1.3.0")
        serve(copy)
        launch()
        assertEquals(
            listOf("/formbricks/js/sdk/mobile.json", "/formbricks/js/sdk/${copy.fileUrl}"),
            requested
        )
        assertEquals(listOf(info("1.3.0", "downloaded")), infoLines)
    }

    @Test
    fun anOfflineFirstStartRunsTheBundledCopy() {
        serveOffline()
        launch()
        assertEquals(listOf(bundledInfo), infoLines)
        assertNull(store.copyInfo(appUrl))
    }

    /** A server from before 6.3 has no manifest. */
    @Test
    fun aServerWithoutAManifestRunsTheBundledCopy() {
        serveStatus(404)
        launch()
        assertEquals(listOf(bundledInfo), infoLines)
        assertEquals(listOf("/js/sdk/mobile.json"), requested)
    }

    @Test
    fun aFirstStartPastItsDeadlineRunsTheBundledCopyAndKeepsTheLateDownload() {
        val copy = FakeCopy("1.3.0")
        serve(copy, fileDelayMs = 1_000)
        launch(limits = SdkCoreLoader.Limits(firstStartDeadlineMs = 200))
        assertEquals(listOf(bundledInfo), infoLines)
        assertTrue(
            logs.messages(SdkCoreLogLevel.WARN).any {
                it.contains("could not be downloaded within")
            }
        )

        waitUntil("the late download is stored") { store.copyInfo(appUrl) != null }
        quit()
        serveOffline()
        launch()
        assertEquals(info("1.3.0", "downloaded"), infoLines.last())
    }

    @Test
    fun aDownloadThatFailsTheHashCheckNeverRuns() {
        val copy = FakeCopy("1.3.0")
        val cutOff = copy.code.take(40)
        serve(copy, fileBody = cutOff)
        launch()

        assertEquals(listOf(bundledInfo), infoLines)
        val error = logs.messages(SdkCoreLogLevel.ERROR).single {
            it.contains("failed the hash check")
        }
        assertTrue(error, error.contains(copy.sha256))
        assertTrue(error, error.contains(sha256Hex(cutOff.toByteArray())))
        assertTrue(error, error.contains("the bundled copy runs instead"))
        assertNull(store.copyInfo(appUrl))
    }

    @Test
    fun aFileOnAnotherOriginIsNeverFetched() {
        val urls = listOf(
            "https://elsewhere.test/mobile.umd.cjs",
            "//elsewhere.test/mobile.umd.cjs",
            "http://$host/x.cjs"
        )
        for (url in urls) {
            quit()
            server.requests.clear()
            serve(FakeCopy("1.3.0"), manifestUrl = url)
            launch()
            assertEquals(url, bundledInfo, infoLines.last())
            assertEquals(url, listOf("/js/sdk/mobile.json"), requested)
            assertFalse(url, server.requests.any { it.url.host == "elsewhere.test" })
        }
        assertEquals(
            3,
            logs.messages(SdkCoreLogLevel.WARN).count { it.contains("only the app URL's origin") }
        )
    }

    // Later starts

    @Test
    fun aLaterStartRunsTheStoredCopyWithoutWaitingForTheNetwork() {
        storeCopy(FakeCopy("1.3.0"))
        serveOffline()
        launch()
        assertEquals(info("1.3.0", "downloaded"), infoLines.last())
    }

    @Test
    fun aStoredCopyThatFailsTheHashCheckOnDiskRunsTheBundledCopy() {
        val copy = FakeCopy("1.3.0")
        storeCopy(copy)
        val folder = checkNotNull(store.folder(appUrl))
        val tampered = "var formbricksSdkCore = {};"
        File(folder, "${copy.sha256}.umd.cjs").writeText(tampered)

        serveOffline()
        launch()
        assertEquals(bundledInfo, infoLines.last())
        val error = logs.messages(SdkCoreLogLevel.ERROR).single {
            it.contains("failed the hash check")
        }
        assertTrue(error, error.contains(copy.sha256))
        assertTrue(error, error.contains(sha256Hex(tampered.toByteArray())))
        assertTrue(error, error.contains("the bundled copy runs instead"))
        assertNull("deleted, so the next update replaces it", store.copyInfo(appUrl))
    }

    @Test
    fun aStoredCopyOfAnotherProtocolDoesNotRun() {
        val copy = FakeCopy("2.0.0", protocol = 2, readyProtocol = 2)
        store.saveCopy(SdkCoreStoredCopy(appUrl, 2, "2.0.0", copy.sha256), copy.bytes)
        launch()
        assertEquals(listOf(bundledInfo), infoLines)
        assertTrue(logs.messages(SdkCoreLogLevel.WARN).any { it.contains("speaks protocol 2") })
        assertNull(store.copyInfo(appUrl))
    }

    /** One stored copy per app URL: another app URL starts as a first start and leaves this one alone. */
    @Test
    fun eachAppUrlHasItsOwnStoredCopy() {
        val copy = FakeCopy("1.3.0")
        storeCopy(copy)
        val firstAppUrl = appUrl
        appUrl = "https://$host/other"
        serveOffline()
        launch()
        assertEquals(bundledInfo, infoLines.last())
        assertEquals(copy.sha256, store.copyInfo(firstAppUrl)?.sha256)
        assertNotEquals(store.folder(firstAppUrl), store.folder(appUrl))
    }

    // Updates

    @Test
    fun anUpdateRunsFromTheNextStartAndARollbackIsJustAnotherUpdate() {
        val first = FakeCopy("1.3.0")
        val second = FakeCopy("1.4.0")
        storeCopy(first)

        serve(second)
        launch()
        assertEquals(
            "the stored copy runs this start",
            info("1.3.0", "downloaded"),
            infoLines.last()
        )
        waitUntil("1.4.0 replaces the stored copy") { store.copyInfo(appUrl)?.version == "1.4.0" }
        quit()

        // Rollback: the manifest names the older copy again.
        serve(first)
        launch()
        assertEquals(info("1.4.0", "downloaded"), infoLines.last())
        waitUntil("1.3.0 is back") { store.copyInfo(appUrl)?.version == "1.3.0" }
        quit()

        serveOffline()
        launch()
        assertEquals(info("1.3.0", "downloaded"), infoLines.last())
    }

    @Test
    fun anUpdateThatFailsTheHashCheckKeepsTheStoredCopy() {
        val stored = FakeCopy("1.3.0")
        val next = FakeCopy("1.4.0")
        storeCopy(stored)

        serve(next, fileBody = "mixed CDN copy")
        launch()
        waitForLog("SDK Core 1.4.0 failed the hash check")
        val error = logs.messages(SdkCoreLogLevel.ERROR).single {
            it.contains("failed the hash check")
        }
        assertTrue(error, error.contains(next.sha256))
        assertTrue(error, error.contains("the stored SDK Core 1.3.0 stays in use"))
        assertEquals(stored.sha256, store.copyInfo(appUrl)?.sha256)
    }

    @Test
    fun aManifest404DeletesTheStoredCopy() {
        storeCopy(FakeCopy("1.3.0"))
        serveStatus(404)
        launch()
        assertEquals(info("1.3.0", "downloaded"), infoLines.last())
        waitUntil("the stored copy is deleted") { store.copyInfo(appUrl) == null }
    }

    @Test
    fun a5xxOrANetworkErrorKeepsTheStoredCopy() {
        val copy = FakeCopy("1.3.0")
        storeCopy(copy)

        serveStatus(503)
        launch()
        waitForLog("/js/sdk/mobile.json → 503")
        assertEquals(copy.sha256, store.copyInfo(appUrl)?.sha256)
        quit()

        serveOffline()
        launch()
        waitForLog("/js/sdk/mobile.json → network error")
        assertEquals(copy.sha256, store.copyInfo(appUrl)?.sha256)
    }

    // Bad copies

    @Test
    fun aDownloadedCopyThatThrowsDuringStartGivesWayToTheBundledCopy() {
        val broken = FakeCopy("1.3.0", onStart = FakeCopy.OnStart.THROW)
        serve(broken)
        val shell = launch()
        assertGaveWay(broken, shell, reason = "threw during start")

        // The bad hash is never downloaded again while the manifest names it.
        quit()
        server.requests.clear()
        serve(broken)
        launch()
        waitForLog("SDK Core 1.3.0 is marked bad; not downloading it again")
        assertEquals(listOf("/js/sdk/mobile.json"), requested)
        assertEquals(bundledInfo, infoLines.last())
    }

    @Test
    fun aDownloadedCopyThatSendsNoReadyInTimeGivesWay() {
        val silent = FakeCopy("1.3.0", onStart = FakeCopy.OnStart.SILENT)
        serve(silent)
        val shell = launch(readyTimeoutMs = 300)
        assertGaveWay(silent, shell, reason = "sent no ready within")
    }

    @Test
    fun aDownloadedCopyThatReportsAnotherProtocolGivesWay() {
        val other = FakeCopy("1.3.0", readyProtocol = 2)
        serve(other)
        val shell = launch()
        assertGaveWay(other, shell, reason = "protocol 2")
    }

    /** Android: a renderer or isolate that dies before `ready` counts against the copy. */
    @Test
    fun aDownloadedCopyWhoseEngineDiesDuringStartGivesWay() {
        val dying = FakeCopy("1.3.0", onStart = FakeCopy.OnStart.DIE)
        serve(dying)
        val shell = launch()
        assertGaveWay(dying, shell, reason = "renderer crashed")
    }

    /**
     * The fallback ran in the same session: the bundled copy answers calls, the downloaded copy is
     * deleted and its hash is marked bad.
     */
    private fun assertGaveWay(copy: FakeCopy, shell: SdkCoreShell, reason: String) {
        assertEquals(listOf(bundledInfo), infoLines)
        assertEquals(SdkCoreCommandResult.Ok, track(shell))
        val errors = logs.messages(SdkCoreLogLevel.ERROR)
        assertEquals("$errors", 1, errors.count { it.contains(reason) })
        assertTrue("$errors", errors.any { it.contains("the bundled copy starts instead") })
        waitUntil("the hash is marked bad") { store.badCopy(appUrl)?.sha256 == copy.sha256 }
        assertNull(store.copyInfo(appUrl))
        assertNull(store.startingNote(appUrl))
    }

    @Test
    fun theBundledCopyFailingAfterAFallbackBreaksTheShell() {
        bundled = SdkCoreSource(
            FakeCopy("x", onStart = FakeCopy.OnStart.THROW).code,
            "0.0.1",
            "",
            SdkCoreSource.Kind.BUNDLED
        )
        serve(FakeCopy("1.3.0", onStart = FakeCopy.OnStart.THROW))
        val shell = makeShell()
        shell.start(appUrl, loggingEnabled = true)

        assertTrue(track(shell).isNotSetup())
        assertEquals(SdkCoreShell.State.BROKEN, shell.currentState)
        assertTrue(
            logs.messages(SdkCoreLogLevel.ERROR).any {
                it.contains("SDK Core 0.0.1 (bundled) threw during start")
            }
        )
    }

    /** A stored copy that was starting when the app died counts as bad on the next start. */
    @Test
    fun theCrashGuard() {
        val hanging = FakeCopy("1.3.0", onStart = FakeCopy.OnStart.SILENT)
        serve(hanging)
        val shell = makeShell()
        shell.start(appUrl, loggingEnabled = true)
        waitUntil("the note is written before the copy starts") {
            store.startingNote(appUrl) == hanging.sha256
        }
        // The app dies before `ready`: nothing clears the note.
        quit()

        serveOffline()
        launch()
        assertEquals(bundledInfo, infoLines.last())
        assertTrue(
            logs.messages(SdkCoreLogLevel.WARN).any {
                it.contains("sent no ready on the last start")
            }
        )
        assertEquals(hanging.sha256, store.badCopy(appUrl)?.sha256)
        assertNull(store.copyInfo(appUrl))
        assertNull(store.startingNote(appUrl))
    }

    /** A failure before the code runs is the engine's: the stored copy keeps its good name. */
    @Test
    fun anEngineThatCannotStartNeverCountsAgainstTheStoredCopy() {
        val copy = FakeCopy("1.3.0")
        storeCopy(copy)
        nextEngine = { FakeCopyEngine(engineFailure = "JavaScriptSandbox could not connect") }
        serveOffline()
        val shell = makeShell()
        shell.start(appUrl, loggingEnabled = true)
        waitUntil("the shell breaks") { shell.currentState == SdkCoreShell.State.BROKEN }
        assertEquals(copy.sha256, store.copyInfo(appUrl)?.sha256)
        assertNull(store.badCopy(appUrl))
        assertNull(store.startingNote(appUrl))
        quit()

        nextEngine = { FakeCopyEngine() }
        launch()
        assertEquals(info("1.3.0", "downloaded"), infoLines.last())
    }

    /** The crash guard only notes a copy once its code is about to run. */
    @Test
    fun anAppKilledWhileTheEngineConnectsLeavesTheStoredCopyGood() {
        val copy = FakeCopy("1.3.0")
        storeCopy(copy)
        nextEngine = { FakeCopyEngine(hangsConnecting = true) }
        serveOffline()
        val made = enginesMade
        makeShell().start(appUrl, loggingEnabled = true)
        waitUntil("the engine is connecting") { enginesMade > made }
        assertNull(store.startingNote(appUrl))
        quit()

        nextEngine = { FakeCopyEngine() }
        launch()
        assertEquals(info("1.3.0", "downloaded"), infoLines.last())
        assertNull(store.badCopy(appUrl))
    }

    @Test
    fun aBadHashIsForgottenWhenTheManifestNamesAnother() {
        store.setBadCopy(SdkCoreBadCopy("a".repeat(64), SdkCoreStartMessage.SDK_VERSION), appUrl)
        serve(FakeCopy("1.3.1"))
        launch()
        assertEquals(listOf(info("1.3.1", "downloaded")), infoLines)
        assertNull(store.badCopy(appUrl))
    }

    /** A new SDK release may run that copy fine. */
    @Test
    fun aBadHashIsForgottenWhenTheSdkReleaseChanges() {
        val copy = FakeCopy("1.3.0")
        store.setBadCopy(SdkCoreBadCopy(copy.sha256, "2.3.0"), appUrl)
        serve(copy)
        launch()
        assertEquals(listOf(info("1.3.0", "downloaded")), infoLines)
        assertNull(store.badCopy(appUrl))
    }

    // Pieces

    @Test
    fun oneFolderPerAppUrlWhateverItsTrailingSlash() {
        assertEquals(store.folder(appUrl), store.folder("$appUrl/"))
        assertNotEquals(store.folder(appUrl), store.folder("$appUrl/other"))
        assertEquals(root, store.folder(appUrl)?.parentFile)
    }

    @Test
    fun fileUrlsResolveAgainstTheManifestOnTheAppOriginOnly() {
        val manifestUrl = SdkCoreManifest.url("https://app.test/base/")
        assertEquals("https://app.test/base/js/sdk/mobile.json", manifestUrl)
        val origin = checkNotNull(SdkCoreOrigin.of("https://app.test"))
        fun resolve(url: String): String? = SdkCoreManifest.fileUrl(
            SdkCoreManifestCopy(protocol = 1, version = "1", sha256 = "", url = url),
            manifestUrl = checkNotNull(manifestUrl),
            appOrigin = origin
        )
        assertEquals(
            "https://app.test/base/js/sdk/mobile.umd.cjs?v=abc",
            resolve("mobile.umd.cjs?v=abc")
        )
        assertEquals("https://app.test/js/sdk/mobile.umd.cjs", resolve("/js/sdk/mobile.umd.cjs"))
        assertEquals("https://app.test/x.cjs", resolve("https://APP.test:443/x.cjs"))
        assertNull(resolve("https://cdn.test/mobile.umd.cjs"))
        assertNull(resolve("//cdn.test/mobile.umd.cjs"))
        assertNull(resolve("http://app.test/mobile.umd.cjs"))
        assertNull(resolve("https://app.test:8443/mobile.umd.cjs"))
    }

    private companion object {
        const val BUNDLED_VERSION = "0.0.1-bundled"
    }
}
