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
            val port = if (uri.port != -1) {
                uri.port
            } else if (scheme == "https") {
                443
            } else {
                80
            }
            return SdkCoreOrigin(scheme, host, port)
        }
    }
}

/**
 * OkHttp without cookies or a cache, so SDK Core's calls never read or write anything the app
 * keeps. Redirects are followed only within the same origin: the origin check would mean nothing
 * if a server could send the request elsewhere. Any other redirect reaches SDK Core as it came.
 */
internal class OkHttpSdkCoreTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
) : SdkCoreHttpTransport {
    override fun perform(request: SdkCoreHttpRequest, done: (SdkCoreHttpOutcome) -> Unit) {
        // `timeoutMs` is a hint: SDK Core owns the timeout and ignores late answers, so this one
        // only has to be later than SDK Core's.
        val timeoutMs = (request.timeoutMs ?: DEFAULT_TIMEOUT_MS) + TIMEOUT_MARGIN_MS
        val timed = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        val built = try {
            build(request.method, request.url, request.headers, request.body)
        } catch (ignored: IllegalArgumentException) {
            done(SdkCoreHttpOutcome.NetworkError)
            return
        }
        enqueue(timed, built, request, hops = 0, done = done)
    }

    private fun enqueue(
        client: OkHttpClient,
        built: Request,
        original: SdkCoreHttpRequest,
        hops: Int,
        done: (SdkCoreHttpOutcome) -> Unit
    ) {
        client.newCall(built).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) =
                done(SdkCoreHttpOutcome.NetworkError)

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val next = sameOriginRedirect(response, original)
                    if (next != null && hops < MAX_REDIRECTS) {
                        enqueue(client, next, original, hops + 1, done)
                        return
                    }
                    val body = try {
                        response.body?.string().orEmpty()
                    } catch (ignored: IOException) {
                        done(SdkCoreHttpOutcome.NetworkError)
                        return
                    }
                    val headers = response.headers.names().associate { name ->
                        name.lowercase(Locale.ROOT) to
                            response.headers.values(name).joinToString(", ")
                    }
                    done(SdkCoreHttpOutcome.Answer(response.code, headers, body))
                }
            }
        })
    }

    /** The request a same-origin redirect asks for, or null to hand the response over as it is. */
    private fun sameOriginRedirect(response: Response, original: SdkCoreHttpRequest): Request? {
        if (response.code !in REDIRECTS) return null
        val location = response.header("Location") ?: return null
        val target = response.request.url.resolve(location)?.toString() ?: return null
        if (SdkCoreOrigin.of(target) != SdkCoreOrigin.of(original.url)) return null
        // 307 and 308 repeat the request; the others turn it into a GET, as browsers do.
        val keepsMethod = response.code == 307 || response.code == 308
        return if (keepsMethod) {
            build(original.method, target, original.headers, original.body)
        } else {
            build("GET", target, original.headers, null)
        }
    }

    private fun build(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?
    ): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.header(name, value) }
        val requestBody = if (method == "GET" ||
            method == "HEAD"
        ) {
            null
        } else {
            (body ?: "").toRequestBody(null)
        }
        return builder.method(method, requestBody).build()
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 10_000L
        private const val TIMEOUT_MARGIN_MS = 5_000L
        private const val MAX_REDIRECTS = 5
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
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
            when (outcome) {
                is SdkCoreHttpOutcome.NetworkError -> reply(networkError(id))

                is SdkCoreHttpOutcome.Answer -> reply(
                    buildJsonObject {
                        put("type", "http.response")
                        put("id", id)
                        put("status", outcome.status)
                        put(
                            "headers",
                            JsonObject(
                                outcome.headers.mapValues {
                                    JsonPrimitive(it.value)
                                }
                            )
                        )
                        put("body", outcome.body)
                    }
                )
            }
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
