// Helpers for the instrumented SDK Core tests; EngineUnderTest is only one of them.
@file:Suppress("MatchingDeclarationName")

package com.formbricks.android.sdkcore

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

/** The two engines, forced: each instrumented test that names one runs on exactly that engine. */
enum class EngineUnderTest(val engineName: String) {
    SANDBOX(SandboxSdkCoreEngine.NAME),
    WEBVIEW(WebViewSdkCoreEngine.NAME);

    internal fun make(context: Context): SdkCoreEngine = when (this) {
        SANDBOX -> SandboxSdkCoreEngine(context)
        WEBVIEW -> WebViewSdkCoreEngine(context)
    }

    /** Skips the test where this phone cannot run the engine (the sandbox needs a recent WebView). */
    fun assumeAvailable(context: Context) {
        if (this == SANDBOX) assumeSandboxUsable(context)
    }

    companion object {
        /**
         * Skips the test where the sandbox can't run. CI passes `requireSandbox=true`, so there a
         * missing sandbox fails the run instead of skipping every sandbox test with the job green.
         */
        internal fun assumeSandboxUsable(context: Context) {
            val usable = sandboxUsable(context)
            if (InstrumentationRegistry.getArguments().getString("requireSandbox") == "true") {
                assertTrue("JavaScriptSandbox is not usable here, and this run requires it", usable)
            } else {
                assumeTrue("JavaScriptSandbox is not usable here", usable)
            }
        }

        internal fun sandboxUsable(context: Context): Boolean {
            if (!SandboxSdkCoreEngine.mayBeSupported()) return false
            var usable = false
            val done = CountDownLatch(1)
            SdkCoreSandbox.connect(context) { sandbox, _ ->
                usable = sandbox != null && SdkCoreSandbox.supportsSdkCore(sandbox)
                done.countDown()
            }
            done.await(30, TimeUnit.SECONDS)
            return usable
        }
    }
}

internal val instrumentationContext: Context
    get() = InstrumentationRegistry.getInstrumentation().context

internal val targetContext: Context
    get() = InstrumentationRegistry.getInstrumentation().targetContext

/** A file the tests ship in `src/androidTest/assets/sdkcore`. */
internal fun testAsset(name: String): String =
    instrumentationContext.assets.open("sdkcore/$name").bufferedReader().use { it.readText() }

/** The conformance script from the monorepo build, as the shell's only copy. */
internal fun conformanceSource(): SdkCoreSource =
    SdkCoreSource(testAsset("conformance.umd.cjs"), "conformance", "", SdkCoreSource.Kind.TEST)

/**
 * A shell on [engine], fakes and the stub server, for tests. It runs [source] unless a [loader] is
 * given; [onEngine] sees every engine it makes.
 */
internal fun testShell(
    engine: EngineUnderTest,
    source: SdkCoreSource?,
    storage: SdkCoreStorage,
    presenter: SdkCoreSurveyPresenter,
    logs: LogRecorder,
    server: StubServer,
    readyTimeoutMs: Long = SdkCoreShell.READY_TIMEOUT_MS,
    loader: SdkCoreLoading = FixedSdkCoreLoader(source),
    onEngine: (SdkCoreEngine) -> Unit = {}
): SdkCoreShell = SdkCoreShell(
    SdkCoreShell.Dependencies(
        loader = loader,
        makeEngine = { engine.make(targetContext).also(onEngine) },
        storage = storage,
        transport = server.transport(),
        presenter = presenter,
        log = logs::record,
        readyTimeoutMs = readyTimeoutMs,
        observeToCore = logs::recordToCore
    )
)

/** Kills the shared JavaScriptSandbox, as a crash or the system's memory killer would. */
internal fun killSandbox() {
    val done = CountDownLatch(1)
    SdkCoreSandbox.connect(targetContext) { sandbox, _ ->
        sandbox?.killImmediatelyOnThread()
        done.countDown()
    }
    assertTrue(done.await(10, TimeUnit.SECONDS))
}

/** Kills [engine]'s renderer or the sandbox it runs in. */
internal fun EngineUnderTest.kill(engine: SdkCoreEngine) = when (this) {
    EngineUnderTest.SANDBOX -> killSandbox()
    EngineUnderTest.WEBVIEW -> (engine as WebViewSdkCoreEngine).crashRendererForTesting()
}
