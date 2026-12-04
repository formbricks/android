package com.formbricks.android.sdkcore

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shell's own HTTP client, against [StubServer]: redirects stay on the request's origin (at
 * most five), a 303 turns into a GET, and the Loader's reads stop past their byte cap. The origin
 * check on SDK Core's requests is in `SdkCoreShellTest`.
 */
class OkHttpSdkCoreTransportTest {
    private val replies = mutableMapOf<String, StubServer.Reply>()
    private val server = StubServer { request, _ -> replies[request.url.encodedPath] }
    private val transport = server.transport()

    private fun reply(path: String, status: Int, body: String = "", location: String? = null) {
        val headers = if (location == null) emptyMap() else mapOf("Location" to location)
        replies[path] = StubServer.Reply(status, headers, body)
    }

    private fun perform(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap()
    ): SdkCoreHttpOutcome {
        val outcome = AtomicReference<SdkCoreHttpOutcome>()
        val done = CountDownLatch(1)
        transport.perform(SdkCoreHttpRequest(method, url, headers, body, 1_000)) {
            outcome.set(it)
            done.countDown()
        }
        assertTrue("no answer", done.await(10, TimeUnit.SECONDS))
        return outcome.get()
    }

    private fun fetch(url: String, maxBytes: Int): SdkCoreFetchOutcome {
        val outcome = AtomicReference<SdkCoreFetchOutcome>()
        val done = CountDownLatch(1)
        transport.fetch(url, 1_000, maxBytes) {
            outcome.set(it)
            done.countDown()
        }
        assertTrue("no answer", done.await(10, TimeUnit.SECONDS))
        return outcome.get()
    }

    private val requested: List<Request> get() = server.requests.toList()

    @Test
    fun anAnswerOfAnyStatusComesBackWithLowerCaseHeadersAndItsBody() {
        replies["/api"] = StubServer.Reply(418, mapOf("X-Thing" to "yes"), "teapot")
        val answer = perform("$APP/api") as SdkCoreHttpOutcome.Answer
        assertEquals(418, answer.status)
        assertEquals("yes", answer.headers["x-thing"])
        assertEquals("teapot", answer.body)
    }

    @Test
    fun aSameOriginRedirectIsFollowedAndKeepsTheHeaders() {
        reply("/old", 302, location = "/new")
        reply("/new", 200, "moved")
        val answer = perform(
            "$APP/old",
            headers = mapOf("x-api-key" to "k")
        ) as SdkCoreHttpOutcome.Answer
        assertEquals(200, answer.status)
        assertEquals("moved", answer.body)
        assertEquals(listOf("/old", "/new"), requested.map { it.url.encodedPath })
        assertEquals("k", requested.last().header("x-api-key"))
    }

    @Test
    fun aRedirectToAnotherOriginIsHandedBackUnfollowed() {
        reply("/old", 302, location = "https://elsewhere.formbricks.test/steal")
        val answer = perform("$APP/old") as SdkCoreHttpOutcome.Answer
        assertEquals(302, answer.status)
        assertEquals(listOf(APP_HOST), requested.map { it.url.host })
    }

    @Test
    fun aRedirectToAnotherSchemeOrPortCountsAsAnotherOrigin() {
        reply("/scheme", 301, location = "http://$APP_HOST/x")
        reply("/port", 301, location = "https://$APP_HOST:8443/x")
        assertEquals(301, (perform("$APP/scheme") as SdkCoreHttpOutcome.Answer).status)
        assertEquals(301, (perform("$APP/port") as SdkCoreHttpOutcome.Answer).status)
        assertEquals(listOf("/scheme", "/port"), requested.map { it.url.encodedPath })
    }

    @Test
    fun atMostFiveRedirectsAreFollowed() {
        for (hop in 0 until 6) reply("/r$hop", 307, location = "/r${hop + 1}")
        reply("/r6", 200, "never reached")
        val answer = perform("$APP/r0") as SdkCoreHttpOutcome.Answer
        assertEquals(307, answer.status)
        assertEquals((0..5).map { "/r$it" }, requested.map { it.url.encodedPath })
    }

    @Test
    fun a303TurnsAPostIntoAGetWithoutABodyOrItsHeaders() {
        reply("/form", 303, location = "/result")
        reply("/result", 200)
        perform(
            "$APP/form",
            method = "POST",
            body = "{\"a\":1}",
            headers = mapOf("Content-Type" to "application/json", "x-api-key" to "k")
        )
        assertEquals(listOf("POST", "GET"), requested.map { it.method })
        assertNull(requested.last().body)
        assertNull(requested.last().header("Content-Type"))
        assertEquals("k", requested.last().header("x-api-key"))
    }

    @Test
    fun a302TurnsOnlyAPostIntoAGet() {
        reply("/form", 302, location = "/again")
        reply("/again", 200)
        perform("$APP/form", method = "PUT", body = "{\"a\":1}")
        perform("$APP/form", method = "POST", body = "{\"a\":1}")
        assertEquals(listOf("PUT", "PUT", "POST", "GET"), requested.map { it.method })
    }

    @Test
    fun aHugeTimeoutHintStillGetsAnAnswer() {
        reply("/api", 200, "ok")
        val outcome = AtomicReference<SdkCoreHttpOutcome>()
        val done = CountDownLatch(1)
        val request = SdkCoreHttpRequest("GET", "$APP/api", emptyMap(), null, Long.MAX_VALUE)
        transport.perform(request) {
            outcome.set(it)
            done.countDown()
        }
        assertTrue("no answer", done.await(10, TimeUnit.SECONDS))
        assertEquals(200, (outcome.get() as SdkCoreHttpOutcome.Answer).status)
    }

    @Test
    fun a307KeepsTheMethodAndTheBody() {
        reply("/form", 307, location = "/again")
        reply("/again", 200)
        perform("$APP/form", method = "POST", body = "{\"a\":1}")
        assertEquals(listOf("POST", "POST"), requested.map { it.method })
        assertEquals(7L, requested.last().body?.contentLength())
    }

    @Test
    fun aRedirectWithoutALocationIsHandedBack() {
        reply("/old", 302)
        assertEquals(302, (perform("$APP/old") as SdkCoreHttpOutcome.Answer).status)
    }

    @Test
    fun noAnswerOrAnInvalidRequestIsANetworkError() {
        assertEquals(SdkCoreHttpOutcome.NetworkError, perform("$APP/nobody-answers"))
        assertEquals(SdkCoreHttpOutcome.NetworkError, perform("not a url"))
        assertEquals(SdkCoreHttpOutcome.NetworkError, perform("$APP/x", method = ""))
        assertEquals(SdkCoreFetchOutcome.NetworkError, fetch("$APP/nobody-answers", 10))
    }

    @Test
    fun aFetchStopsOneBytePastItsCap() {
        reply("/big", 200, "x".repeat(100))
        reply("/small", 200, "abc")
        val big = fetch("$APP/big", maxBytes = 10) as SdkCoreFetchOutcome.Answer
        assertEquals(11, big.body.size)
        val small = fetch("$APP/small", maxBytes = 10) as SdkCoreFetchOutcome.Answer
        assertEquals(200, small.status)
        assertArrayEquals("abc".toByteArray(), small.body)
    }

    @Test
    fun aFetchFollowsSameOriginRedirectsToo() {
        reply("/js/sdk/mobile.json", 302, location = "/js/sdk/mobile.v2.json")
        reply("/js/sdk/mobile.v2.json", 200, "{}")
        val answer = fetch("$APP/js/sdk/mobile.json", maxBytes = 10) as SdkCoreFetchOutcome.Answer
        assertArrayEquals("{}".toByteArray(), answer.body)
    }

    private companion object {
        const val APP_HOST = "app.formbricks.test"
        const val APP = "https://$APP_HOST"
    }
}
