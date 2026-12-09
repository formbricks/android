package com.formbricks.android.sdkcore

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers.Companion.toHeaders
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** What an HTTP call SDK Core asked for came back with: a response of any status, or no answer. */
internal sealed class SdkCoreHttpOutcome {
    data class Answer(val status: Int, val headers: Map<String, String>, val body: String) :
        SdkCoreHttpOutcome()

    object NetworkError : SdkCoreHttpOutcome()
}

/** One request, as SDK Core's `http.request` describes it. */
internal data class SdkCoreHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
    val timeoutMs: Long?
)

/** Makes the HTTP calls SDK Core asks for. SDK Core never touches the network itself. */
internal fun interface SdkCoreHttpTransport {
    /** [done] may run on any thread. */
    fun perform(request: SdkCoreHttpRequest, done: (SdkCoreHttpOutcome) -> Unit)
}

/**
 * An origin (`scheme://host:port`), compared the way the origin check needs: case-insensitive,
 * with the default port filled in. Only http and https have one.
 */
internal data class SdkCoreOrigin(val scheme: String, val host: String, val port: Int) {
    override fun toString(): String = "$scheme://$host:$port"

    companion object {
        fun of(url: String?): SdkCoreOrigin? {
            val uri = try {
                URI(url ?: return null)
            } catch (ignored: URISyntaxException) {
                return null
            }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "https" && scheme != "http") return null
            val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
            val port =
                uri.port.takeIf { it != -1 } ?: if (scheme == "https") HTTPS_PORT else HTTP_PORT
            return SdkCoreOrigin(scheme, host, port)
        }

        private const val HTTPS_PORT = 443
        private const val HTTP_PORT = 80
    }
}

/**
 * What a GET for the Loader came back with: a response of any status with its raw bytes, or no
 * answer. Raw bytes, because the hash is checked on exactly what the server sent.
 */
internal sealed class SdkCoreFetchOutcome {
    class Answer(val status: Int, val body: ByteArray) : SdkCoreFetchOutcome()

    object NetworkError : SdkCoreFetchOutcome()
}

/** The Loader's GETs for the manifest and the SDK Core file. */
internal fun interface SdkCoreFileFetcher {
    /**
     * [done] may run on any thread. A body longer than [maxBytes] is cut after `maxBytes + 1`
     * bytes, so the caller sees it is too long without the whole file in memory.
     */
    fun fetch(url: String, timeoutMs: Long, maxBytes: Int, done: (SdkCoreFetchOutcome) -> Unit)
}

/**
 * OkHttp without cookies or a cache, so SDK Core's calls never read or write anything the app
 * keeps. Redirects are followed only within the same origin: the origin check would mean nothing
 * if a server could send the request elsewhere. Any other redirect reaches SDK Core as it came.
 * The Loader's GETs go through the same client, under the same rules.
 */
internal class OkHttpSdkCoreTransport(client: OkHttpClient = OkHttpClient()) :
    SdkCoreHttpTransport,
    SdkCoreFileFetcher {
    // OkHttp's own redirects would happen inside `proceed`, past the origin check. The check is
    // first in line, so every hop is checked before it is sent.
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .apply { interceptors().add(0, ::followSameOrigin) }
        .build()

    override fun perform(request: SdkCoreHttpRequest, done: (SdkCoreHttpOutcome) -> Unit) {
        // `timeoutMs` is a hint: SDK Core owns the timeout and ignores late answers, so this one
        // only has to be later than SDK Core's. Capped, as OkHttp refuses one past Int.MAX_VALUE.
        val hintMs = (request.timeoutMs ?: DEFAULT_TIMEOUT_MS).coerceAtMost(MAX_TIMEOUT_MS)
        val timeoutMs = hintMs + TIMEOUT_MARGIN_MS
        execute(request, timeoutMs, { done(SdkCoreHttpOutcome.NetworkError) }) { response ->
            val headers = response.headers.names().associate { name ->
                name.lowercase(Locale.ROOT) to response.headers.values(name).joinToString(", ")
            }
            done(
                SdkCoreHttpOutcome.Answer(response.code, headers, response.body?.string().orEmpty())
            )
        }
    }

    override fun fetch(
        url: String,
        timeoutMs: Long,
        maxBytes: Int,
        done: (SdkCoreFetchOutcome) -> Unit
    ) {
        val request = SdkCoreHttpRequest("GET", url, emptyMap(), null, timeoutMs)
        execute(request, timeoutMs, { done(SdkCoreFetchOutcome.NetworkError) }) { response ->
            val limit = maxBytes.toLong() + 1
            val source = response.body?.source()?.also { it.request(limit) }
            val bytes = source?.buffer?.let { it.readByteArray(minOf(it.size, limit)) }
            done(SdkCoreFetchOutcome.Answer(response.code, bytes ?: ByteArray(0)))
        }
    }

    /** An invalid request, a failed call or a body that fails to read ends in [onFailure]. */
    private fun execute(
        request: SdkCoreHttpRequest,
        timeoutMs: Long,
        onFailure: () -> Unit,
        onResponse: (Response) -> Unit
    ) {
        val built = try {
            val body = if (request.method == "GET" || request.method == "HEAD") {
                null
            } else {
                request.body.orEmpty().toRequestBody(null)
            }
            Request.Builder().url(request.url).headers(request.headers.toHeaders())
                .method(request.method, body).build()
        } catch (ignored: IllegalArgumentException) {
            onFailure()
            return
        }
        val timed = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        timed.newCall(built).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = onFailure()

            override fun onResponse(call: Call, response: Response) = response.use {
                try {
                    onResponse(response)
                } catch (ignored: IOException) {
                    onFailure()
                }
            }
        })
    }

    /** Follows up to [MAX_REDIRECTS] redirects on the request's own origin. */
    private fun followSameOrigin(chain: Interceptor.Chain): Response {
        var request = chain.request()
        var response = chain.proceed(request)
        repeat(MAX_REDIRECTS) {
            request = sameOriginRedirect(request, response) ?: return response
            response.close()
            response = chain.proceed(request)
        }
        return response
    }

    private fun sameOriginRedirect(request: Request, response: Response): Request? {
        if (response.code !in REDIRECTS) return null
        val target = response.header("Location")?.let(request.url::resolve) ?: return null
        if (SdkCoreOrigin.of(target.toString()) != SdkCoreOrigin.of(request.url.toString())) {
            return null
        }
        val next = request.newBuilder().url(target)
        // As browsers do (Fetch): a 303 turns all but HEAD into a GET, a 301 or 302 only a POST.
        val becomesGet = when (response.code) {
            303 -> request.method != "HEAD"
            301, 302 -> request.method == "POST"
            else -> false
        }
        if (!becomesGet) return next.build()
        BODY_HEADERS.forEach { next.removeHeader(it) }
        return next.get().build()
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 10_000L
        private const val MAX_TIMEOUT_MS = 10 * 60_000L
        private const val TIMEOUT_MARGIN_MS = 5_000L
        private const val MAX_REDIRECTS = 5
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        /** Dropped with the body when a redirect turns the request into a GET. */
        private val BODY_HEADERS = listOf(
            "Content-Type",
            "Content-Length",
            "Content-Encoding",
            "Content-Language",
            "Content-Location",
            "Transfer-Encoding"
        )
    }
}

/**
 * Turns SDK Core's `http.request` into a call on the transport, and its outcome into
 * `http.response`. Only the app URL's origin is answered; anything else gets `error: "network"`
 * and a warning. Bodies are never logged.
 */
internal class SdkCoreHttpBridge(
    private val transport: SdkCoreHttpTransport,
    private val warn: (String) -> Unit
) {
    /** [reply] gets the `http.response` message, from any thread. */
    fun answer(message: JsonObject, appOrigin: SdkCoreOrigin?, reply: (JsonObject) -> Unit) {
        val id = message.string("id") ?: return
        val url = message.string("url")
        val origin = SdkCoreOrigin.of(url)
        if (url == null || origin == null || origin != appOrigin) {
            warn(
                "Refused a request to ${origin ?: "an invalid URL"}: only the app URL's origin is answered"
            )
            reply(networkError(id))
            return
        }
        val headers = (message["headers"] as? JsonObject).orEmpty()
            .mapNotNull { (name, value) ->
                (value as? JsonPrimitive)?.takeIf { it.isString }?.let { name to it.content }
            }
            .toMap()
        val request = SdkCoreHttpRequest(
            method = message.string("method") ?: "GET",
            url = url,
            headers = headers,
            body = message.string("body"),
            timeoutMs = (message["timeoutMs"] as? JsonPrimitive)?.doubleOrNull
                ?.takeIf { it.isFinite() && it > 0 }
                ?.toLong()
        )
        transport.perform(request) { outcome ->
            val answer =
                outcome as? SdkCoreHttpOutcome.Answer ?: return@perform reply(networkError(id))
            val headers = JsonObject(answer.headers.mapValues { JsonPrimitive(it.value) })
            reply(
                buildJsonObject {
                    put("type", "http.response")
                    put("id", id)
                    put("status", answer.status)
                    put("headers", headers)
                    put("body", answer.body)
                }
            )
        }
    }

    private fun networkError(id: String) = buildJsonObject {
        put("type", "http.response")
        put("id", id)
        put("error", "network")
    }
}

/** A string field of a bridge message, or null when it is missing or not a string. */
internal fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.jsonPrimitive?.contentOrNull
