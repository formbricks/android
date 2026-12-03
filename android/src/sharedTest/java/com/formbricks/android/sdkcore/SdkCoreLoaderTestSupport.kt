package com.formbricks.android.sdkcore

import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

// Fakes for the Loader's tests and the other shell tests that talk HTTP, shared by the JVM tests
// (src/test) and the instrumented ones (src/androidTest).

/**
 * A server in process, under the shell's own OkHttp client: the transport the SDK ships runs, only
 * the network is replaced. It answers every origin, so a shell without the origin check would get
 * real answers for another one. A null reply is a network error.
 */
internal class StubServer(private val answer: (Request, String) -> Reply?) : Interceptor {
    /** [delayMs]: how long the server takes to answer. */
    data class Reply(
        val status: Int,
        val headers: Map<String, String>,
        val body: String,
        val delayMs: Long = 0
    )

    val requests = CopyOnWriteArrayList<Request>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        requests.add(request)
        val body = request.body?.let { Buffer().also(it::writeTo).readUtf8() }.orEmpty()
        val reply = answer(request, body) ?: throw java.io.IOException("stub network error")
        if (reply.delayMs > 0) Thread.sleep(reply.delayMs)
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(reply.status)
            .message("stub")
        reply.headers.forEach { (name, value) -> builder.header(name, value) }
        val type = reply.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value
        return builder.body(reply.body.toResponseBody(type?.toMediaType())).build()
    }

    fun transport(): OkHttpSdkCoreTransport = OkHttpSdkCoreTransport(
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(this)
            .build()
    )
}

/**
 * A copy of SDK Core the fake server can offer: a small script that answers `start` the way
 * [onStart] says, with `ready` for [version] and [readyProtocol] by default. Its first line says
 * the same in JSON, so [FakeCopyEngine] can play it on the JVM, where no JavaScript runs.
 */
internal data class FakeCopy(
    val version: String,
    val protocol: Int = 1,
    val onStart: OnStart = OnStart.READY,
    val readyProtocol: Int = 1
) {
    enum class OnStart {
        READY,
        THROW,

        /** Never answers, so no `ready` arrives. */
        SILENT,

        /** On the JVM, the engine dies on `start`; in a real engine it is [SILENT]. */
        DIE
    }

    val code: String
        get() {
            val header = buildJsonObject {
                put("version", version)
                put("onStart", onStart.name)
                put("readyProtocol", readyProtocol)
            }
            val start = when (onStart) {
                OnStart.READY ->
                    "host.send(JSON.stringify({ type: \"ready\", protocol: $readyProtocol, " +
                        "coreVersion: \"$version\" }));"

                OnStart.THROW -> "throw new Error(\"broken copy\");"

                OnStart.SILENT, OnStart.DIE -> ""
            }
            return """
                |$HEADER$header
                |globalThis.formbricksSdkCore = { createSdkCore: function (host) { return { receive: function (json) {
                |  var m = JSON.parse(json);
                |  if (m.type === "start") { $start }
                |  else if (m.type === "command") {
                |    host.send(JSON.stringify({ type: "command.result", id: m.id, ok: true }));
                |  }
                |} }; } };
            """.trimMargin()
        }

    val bytes: ByteArray get() = code.toByteArray(Charsets.UTF_8)
    val sha256: String get() = sha256Hex(bytes)

    /** The manifest's `url` for it, relative to the manifest, as the server writes it. */
    val fileUrl: String get() = "mobile.umd.cjs?v=${sha256.take(12)}"

    companion object {
        private const val HEADER = "// fake SDK Core "

        /** The copy [code] describes, or null when it is no fake copy. */
        fun parse(code: String): FakeCopy? {
            val line = code.lineSequence().firstOrNull()?.takeIf { it.startsWith(HEADER) }
                ?: return null
            val header = Json.parseToJsonElement(line.removePrefix(HEADER)) as JsonObject
            return FakeCopy(
                version = header.string("version").orEmpty(),
                onStart = OnStart.valueOf(header.string("onStart").orEmpty()),
                readyProtocol = header["readyProtocol"]?.jsonPrimitive?.intOrNull ?: 1
            )
        }
    }
}

/** The lower-case hex SHA-256 of [bytes], worked out apart from the SDK's own helper. */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * Plays a [FakeCopy] with a [PuppetSdkCoreEngine], for the JVM tests. [engineFailure] and
 * [hangsConnecting] make the engine itself fail or stall before the copy's code runs.
 */
internal class FakeCopyEngine(
    private val engineFailure: String? = null,
    private val hangsConnecting: Boolean = false
) : SdkCoreEngine {
    @Volatile
    private var delegate: SdkCoreEngine? = null

    override val name: String = "Puppet"

    override fun start(code: String, listener: SdkCoreEngine.Listener) {
        val copy = FakeCopy.parse(code)
        if (copy == null && engineFailure == null && !hangsConnecting) {
            listener.onCodeWillRun()
            listener.onFailure("the file does not define formbricksSdkCore.createSdkCore")
            return
        }
        val puppet = PuppetSdkCoreEngine(
            readyProtocol = copy?.readyProtocol?.takeIf { copy.onStart == FakeCopy.OnStart.READY },
            startFailure = engineFailure,
            throwsOnStart = copy?.onStart == FakeCopy.OnStart.THROW,
            coreVersion = copy?.version.orEmpty(),
            diesOnStart = copy?.onStart == FakeCopy.OnStart.DIE,
            hangsConnecting = hangsConnecting
        )
        delegate = puppet
        puppet.start(code, listener)
    }

    override fun send(json: String) {
        delegate?.send(json)
    }

    override fun close() {
        delegate?.close()
    }
}

/**
 * A Loader that always picks the same copy and has no bundled one to fall back to, so a failing
 * copy breaks the shell. For tests of the shell itself; `SdkCoreLoaderTest` runs the real Loader.
 */
internal class FixedSdkCoreLoader(private val source: SdkCoreSource?) : SdkCoreLoading {
    override fun pickCopy(appUrl: String, completion: (SdkCoreSource?) -> Unit) = completion(source)

    override fun bundledCopy(): SdkCoreSource? = null

    override fun willStart(source: SdkCoreSource) = Unit

    override fun didStart(source: SdkCoreSource) = Unit

    override fun didFail(source: SdkCoreSource) = Unit
}
