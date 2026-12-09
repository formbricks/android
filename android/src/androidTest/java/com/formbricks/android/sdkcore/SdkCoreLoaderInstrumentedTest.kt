package com.formbricks.android.sdkcore

import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The Loader in each real engine, against the stub server: a downloaded copy runs and says so in
 * the `info` line, and a downloaded copy that throws during `start` or whose engine dies before
 * `ready` (the sandbox isolate or the WebView renderer) gives way to the real bundled copy in the
 * same session. Every other Loader rule is engine-agnostic and covered by the JVM's
 * `SdkCoreLoaderTest`.
 */
@RunWith(Parameterized::class)
class SdkCoreLoaderInstrumentedTest(private val engine: EngineUnderTest) {
    private val logs = LogRecorder()
    private val appUrl = "https://${UUID.randomUUID()}.formbricks.test"
    private val root = File(targetContext.cacheDir, "sdk-core-loader-${UUID.randomUUID()}")
    private val store = SdkCoreCopyStore { root }
    private val engines = CopyOnWriteArrayList<SdkCoreEngine>()
    private val shells = mutableListOf<SdkCoreShell>()
    private val bundled = checkNotNull(BundledSdkCore.load(targetContext))

    @Volatile
    private var offered: FakeCopy? = null
    private val server = StubServer { request, _ -> answer(request) }

    @Before
    fun setUp() {
        engine.assumeAvailable(targetContext)
    }

    @After
    fun tearDown() {
        shells.forEach { it.shutDown() }
        root.deleteRecursively()
    }

    private fun answer(request: okhttp3.Request): StubServer.Reply {
        val copy = offered ?: return StubServer.Reply(404, emptyMap(), "")
        val url = request.url.toString()
        return when {
            url.endsWith("/js/sdk/mobile.json") -> StubServer.Reply(
                200,
                mapOf("Content-Type" to "application/json"),
                buildJsonObject {
                    put(
                        "copies",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("protocol", copy.protocol)
                                    put("version", copy.version)
                                    put("sha256", copy.sha256)
                                    put("url", copy.fileUrl)
                                }
                            )
                        )
                    )
                }.toString()
            )

            url.endsWith(copy.fileUrl) -> StubServer.Reply(200, emptyMap(), copy.code)

            else -> StubServer.Reply(404, emptyMap(), "")
        }
    }

    private fun startShell(): SdkCoreShell {
        val shell = testShell(
            engine = engine,
            source = null,
            storage = InMemorySdkCoreStorage(),
            presenter = FakeSurveyPresenter(),
            logs = logs,
            server = server,
            loader = SdkCoreLoader(
                store = store,
                fetcher = server.transport(),
                bundled = { bundled },
                log = logs::record
            ),
            onEngine = { engines.add(it) }
        ).also { shells.add(it) }
        shell.start(appUrl, loggingEnabled = true)
        return shell
    }

    private fun waitForReady(shell: SdkCoreShell) = waitUntil("ready", timeoutMs = 30_000) {
        shell.currentState == SdkCoreShell.State.READY
    }

    private val infoLines: List<String>
        get() = logs.messages(SdkCoreLogLevel.INFO).filter { it.startsWith("SDK Core ") }

    private val bundledInfo: String
        get() = "SDK Core ${bundled.version} (bundled), protocol 1, engine ${engine.engineName}"

    @Test
    fun aDownloadedCopyRunsAndTheInfoLineSaysSo() {
        offered = FakeCopy("1.3.0")
        val shell = startShell()
        waitForReady(shell)
        assertEquals(
            listOf("SDK Core 1.3.0 (downloaded), protocol 1, engine ${engine.engineName}"),
            infoLines
        )
        assertEquals(
            SdkCoreCommandResult.Ok,
            shell.callAndWait("track", buildJsonObject { put("code", "a") })
        )
    }

    @Test
    fun aDownloadedCopyThatThrowsDuringStartGivesWayToTheBundledCopy() {
        val broken = FakeCopy("1.3.0", onStart = FakeCopy.OnStart.THROW)
        offered = broken
        waitForReady(startShell())
        assertGaveWay(broken, reason = "threw during start")
    }

    @Test
    fun aDownloadedCopyWhoseEngineDiesDuringStartGivesWayToTheBundledCopy() {
        val hanging = FakeCopy("1.3.0", onStart = FakeCopy.OnStart.SILENT)
        offered = hanging
        val shell = startShell()
        waitUntil("the downloaded copy got start", timeoutMs = 30_000) {
            logs.received.any { it.string("type") == "start" }
        }
        assertEquals("only the downloaded copy has started", 1, engines.size)
        engine.kill(engines.single())
        waitForReady(shell)
        val death = when (engine) {
            EngineUnderTest.SANDBOX -> "the JavaScriptSandbox isolate stopped"
            EngineUnderTest.WEBVIEW -> "the WebView renderer"
        }
        assertGaveWay(hanging, reason = "SDK Core 1.3.0 (downloaded) stopped: $death")
    }

    /** A killed sandbox or renderer after `ready` costs nothing: the same copy starts again. */
    @Test
    fun aCopyWhoseEngineDiesAfterReadyStartsAgain() {
        val copy = FakeCopy("1.3.0")
        offered = copy
        val shell = startShell()
        waitForReady(shell)
        engine.kill(engines.single())
        waitUntil("a second engine is ready", timeoutMs = 30_000) {
            engines.size == 2 && shell.currentState == SdkCoreShell.State.READY
        }
        val downloadedInfo = "SDK Core 1.3.0 (downloaded), protocol 1, engine ${engine.engineName}"
        assertEquals(listOf(downloadedInfo, downloadedInfo), infoLines)
        assertEquals(
            SdkCoreCommandResult.Ok,
            shell.callAndWait("track", buildJsonObject { put("code", "a") })
        )
        assertNull(store.badCopy(appUrl))
        assertEquals(copy.sha256, store.copyInfo(appUrl)?.sha256)
    }

    private fun assertGaveWay(copy: FakeCopy, reason: String) {
        assertEquals(listOf(bundledInfo), infoLines)
        val errors = logs.messages(SdkCoreLogLevel.ERROR)
        assertTrue(
            "$errors",
            errors.any {
                it.contains(reason) &&
                    it.contains("the bundled copy starts instead")
            }
        )
        waitUntil("the hash is marked bad") { store.badCopy(appUrl)?.sha256 == copy.sha256 }
        assertNull(store.copyInfo(appUrl))
    }

    @Test
    fun theLiveStoreIsInTheAppsNoBackupFiles() {
        val live = SdkCoreCopyStore.defaultRoot(targetContext)
        assertEquals(File(targetContext.noBackupFilesDir, "formbricks/sdk-core"), live)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun engines(): List<EngineUnderTest> = EngineUnderTest.entries
    }
}
