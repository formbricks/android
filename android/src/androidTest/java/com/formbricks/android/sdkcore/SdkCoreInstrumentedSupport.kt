package com.formbricks.android.sdkcore

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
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
        if (this ==
            SANDBOX
        ) {
            assumeTrue("JavaScriptSandbox is not usable here", sandboxUsable(context))
        }
    }

    companion object {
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

/**
 * A server in process, under the shell's own OkHttp client: the transport the SDK ships runs, only
 * the network is replaced. It answers every origin, so a shell without the origin check would get
 * real answers for another one.
 */
internal class StubServer(private val answer: (Request, String) -> Reply?) : Interceptor {
    data class Reply(val status: Int, val headers: Map<String, String>, val body: String)

    val requests = CopyOnWriteArrayList<Request>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        requests.add(request)
        val body = request.body?.let { Buffer().also(it::writeTo).readUtf8() }.orEmpty()
        val reply = answer(request, body) ?: throw java.io.IOException("stub network error")
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(reply.status)
            .message("stub")
        reply.headers.forEach { (name, value) -> builder.header(name, value) }
        val type = reply.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value
        return builder.body(reply.body.toResponseBody(type?.toMediaType())).build()
    }

    fun transport(): SdkCoreHttpTransport = OkHttpSdkCoreTransport(
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(this)
            .build()
    )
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

/** A shell on [engine], fakes and the stub server, for tests. */
internal fun testShell(
    engine: EngineUnderTest,
    source: SdkCoreSource?,
    storage: SdkCoreStorage,
    presenter: SdkCoreSurveyPresenter,
    logs: LogRecorder,
    server: StubServer,
    readyTimeoutMs: Long = SdkCoreShell.READY_TIMEOUT_MS
): SdkCoreShell = SdkCoreShell(
    SdkCoreShell.Dependencies(
        loadSource = { source },
        makeEngine = { engine.make(targetContext) },
        storage = storage,
        transport = server.transport(),
        presenter = presenter,
        log = logs::record,
        readyTimeoutMs = readyTimeoutMs,
        observeToCore = logs::recordToCore
    )
)
