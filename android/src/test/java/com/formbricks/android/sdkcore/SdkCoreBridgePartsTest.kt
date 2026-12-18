package com.formbricks.android.sdkcore

import com.formbricks.android.api.error.FormbricksAPIError
import com.formbricks.android.model.error.SDKError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The small pieces of the bridge: the call queue, origins, the start message, error mapping. */
class SdkCoreBridgePartsTest {
    @Test
    fun theCallQueueKeepsTheNewestHundredAndWarnsOncePerDroppedCall() {
        val warnings = mutableListOf<String>()
        val results = mutableMapOf<String, SdkCoreCommandResult>()
        val calls = SdkCoreCalls { warnings.add(it) }
        repeat(102) { index ->
            val id = "call-$index"
            calls.wait(SdkCoreCall(id, "track", JsonObject(emptyMap())) { results[id] = it })
        }
        assertEquals((2 until 102).map { "call-$it" }, calls.takeWaiting().map { it.id })
        assertEquals(2, warnings.size)
        assertEquals(
            SdkCoreCommandResult.Failure(
                SdkCoreCommandResult.DROPPED,
                "Too many calls waited for SDK Core"
            ),
            results["call-0"]
        )
    }

    @Test
    fun theCallQueueNeverDropsSetup() {
        val calls = SdkCoreCalls {}
        calls.wait(SdkCoreCall("setup", "setup", JsonObject(emptyMap()), null))
        repeat(101) { index ->
            calls.wait(SdkCoreCall("call-$index", "track", JsonObject(emptyMap()), null))
        }
        assertEquals(
            listOf("setup") + (2 until 101).map { "call-$it" },
            calls.takeWaiting().map { it.id }
        )
    }

    @Test
    fun failAllEndsWaitingAndInFlightCalls() {
        val results = mutableListOf<SdkCoreCommandResult>()
        val calls = SdkCoreCalls {}
        calls.wait(SdkCoreCall("a", "track", JsonObject(emptyMap())) { results.add(it) })
        calls.sent(SdkCoreCall("b", "track", JsonObject(emptyMap())) { results.add(it) })
        calls.failAll(SdkCoreCommandResult.NOT_SETUP, "gone")
        assertEquals(2, results.size)
        assertTrue(results.all { it.isNotSetup() })
        assertNull(calls.answered("b"))
    }

    @Test
    fun originsCompareSchemeHostAndPortWithDefaults() {
        assertEquals(
            SdkCoreOrigin.of("https://App.Formbricks.com"),
            SdkCoreOrigin.of("https://app.formbricks.com:443/x")
        )
        assertEquals(SdkCoreOrigin("http", "localhost", 80), SdkCoreOrigin.of("http://localhost/"))
        assertTrue(SdkCoreOrigin.of("https://a.test") != SdkCoreOrigin.of("http://a.test"))
        assertTrue(SdkCoreOrigin.of("https://a.test") != SdkCoreOrigin.of("https://a.test:8443"))
        assertNull(SdkCoreOrigin.of("file:///etc/passwd"))
        assertNull(SdkCoreOrigin.of("javascript:alert(1)"))
        assertNull(SdkCoreOrigin.of("not a url"))
        assertNull(SdkCoreOrigin.of(null))
    }

    @Test
    fun theStartMessageMatchesTheAndroidShellContract() {
        val start = SdkCoreStartMessage.make(
            saved = null,
            oldSdkData = null,
            loggingEnabled = false
        )
        assertEquals(JsonPrimitive("start"), start["type"])
        assertEquals(JsonPrimitive(1), start["protocol"])
        assertEquals(JsonArray(listOf(JsonPrimitive("memory"))), start["features"])
        assertEquals(JsonPrimitive("android"), start["platform"])
        // The build hands the tests its `releaseVersion`; the shell must not carry its own.
        val built = checkNotNull(System.getProperty("formbricks.releaseVersion"))
        assertEquals(JsonPrimitive(built), start["sdkVersion"])
        assertEquals(JsonPrimitive(false), start["debug"])
        assertTrue("oldSdkData" !in start)
        assertTrue("memory" !in start)
        assertTrue("preferredLanguages" !in start)
    }

    @Test
    fun theStartMessageListsPreferredLanguagesInOrder() {
        val start = SdkCoreStartMessage.make(
            saved = null,
            oldSdkData = null,
            loggingEnabled = false,
            preferredLanguages = listOf("de-CH", "fr-CH", "en")
        )
        assertEquals(
            JsonArray(listOf("de-CH", "fr-CH", "en").map(::JsonPrimitive)),
            start["preferredLanguages"]
        )
    }

    @Test
    fun loggingEnabledMapsToDebugAndOffToError() {
        assertEquals("debug", SdkCoreStartMessage.coreLogLevel(loggingEnabled = true))
        assertEquals("error", SdkCoreStartMessage.coreLogLevel(loggingEnabled = false))
    }

    @Test
    fun errorCodesMapOntoTheExistingErrorTypes() {
        assertSame(SDKError.sdkIsNotInitialized, SdkCoreErrorMapping.error("not_setup", "m"))
        assertSame(
            SDKError.sdkIsNotInitialized,
            SdkCoreErrorMapping.error(SdkCoreCommandResult.DROPPED, "m")
        )
        assertEquals(
            FormbricksAPIError(code = "network_error", messageText = "offline"),
            SdkCoreErrorMapping.error("network_error", "offline")
        )
        assertEquals(
            FormbricksAPIError(code = "forbidden", messageText = "no"),
            SdkCoreErrorMapping.error("forbidden", "no")
        )
        for (code in listOf("invalid_input", "unsupported", "a_code_from_a_newer_core")) {
            assertSame(SDKError.somethingWentWrongError, SdkCoreErrorMapping.error(code, "m"))
        }
    }

    @Test
    fun scriptStringsSurviveQuotesBackslashesAndLineSeparators() {
        val tricky = "quote \" backslash \\ newline \n separator   emoji 😀"
        val quoted = SdkCoreBootstrap.quote(tricky)
        assertTrue(quoted.startsWith("\"") && quoted.endsWith("\""))
        assertTrue(' ' !in quoted && '\n' !in quoted)
    }

    /** The survey page puts the renderer URL into an inline script, which a `</script>` would end. */
    @Test
    fun aScriptStringCannotCloseTheInlineScript() {
        val quoted = SdkCoreBootstrap.quote("https://app.test/</script><script>alert(1)//")
        assertTrue(quoted, '<' !in quoted)
        assertTrue(quoted.contains("\\u003c/script>"))
    }

    @Test
    fun theBundledCodeIsAppendedUnchanged() {
        val code = "  // indented\n\tvar keep = `   template\n  literal`;"
        assertTrue(SdkCoreBootstrap.sandboxScript(code, "port").contains("\n$code\n"))
        assertTrue(SdkCoreBootstrap.webViewScript(code, "host", "deliver").contains("\n$code\n"))
    }
}
