package com.formbricks.android.sdkcore

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** The engine choice: the sandbox where it works, the WebView otherwise, decided once per process. */
class SdkCoreEnginesInstrumentedTest {
    private class Started : SdkCoreEngine.Listener {
        val started = CountDownLatch(1)

        override fun onCodeWillRun() = Unit

        override fun onStarted() = started.countDown()

        override fun onMessage(json: String) = Unit

        override fun onThrow(message: String) = Unit

        override fun onFailure(reason: String) = Unit
    }

    private val engines = mutableListOf<SdkCoreEngine>()

    @Before
    fun setUp() {
        SdkCoreEngines.forgetChoice()
    }

    @After
    fun tearDown() {
        engines.forEach { it.close() }
        SdkCoreEngines.forgetChoice()
    }

    /** Starts [engine] on a do-nothing SDK Core and returns which engine ran it. */
    private fun run(engine: SdkCoreEngine): String {
        engines.add(engine)
        val listener = Started()
        engine.start(IDLE_CORE, listener)
        assertTrue("the engine did not start", listener.started.await(30, TimeUnit.SECONDS))
        return engine.name
    }

    @Test
    fun withoutTheSandboxServiceTheWebViewRuns() {
        val engine = SdkCoreEngines.create(targetContext, sandboxMayWork = { false })
        assertEquals(WebViewSdkCoreEngine.NAME, run(engine))
    }

    @Test
    fun aSandboxThatDoesNotConnectMeansTheWebView() {
        val engine = SdkCoreEngines.create(
            targetContext,
            sandboxMayWork = { true },
            connect = { _, done -> done(null, "no sandbox service") }
        )
        assertEquals(WebViewSdkCoreEngine.NAME, run(engine))
    }

    @Test
    fun laterEnginesFollowTheFirstChoice() {
        run(SdkCoreEngines.create(targetContext, sandboxMayWork = { false }))
        assertEquals(WebViewSdkCoreEngine.NAME, run(SdkCoreEngines.create(targetContext)))
    }

    @Test
    fun whereTheSandboxWorksItRuns() {
        assumeTrue(EngineUnderTest.sandboxUsable(targetContext))
        assertEquals(SandboxSdkCoreEngine.NAME, run(SdkCoreEngines.create(targetContext)))
    }

    @Test
    fun anEngineClosedWhileChoosingStartsNothing() {
        var connected: OnConnected? = null
        val engine = SdkCoreEngines.create(
            targetContext,
            sandboxMayWork = { true },
            connect = { _, done -> connected = done }
        )
        val listener = Started()
        engine.start(IDLE_CORE, listener)
        assertEquals("undecided", engine.name)
        engine.close()
        checkNotNull(connected).invoke(null, "too late")
        assertTrue(!listener.started.await(1, TimeUnit.SECONDS))
        assertEquals("undecided", engine.name)
    }

    private companion object {
        const val IDLE_CORE = """
            globalThis.formbricksSdkCore = { createSdkCore: function () {
              return { receive: function () {} };
            } };
        """
    }
}
