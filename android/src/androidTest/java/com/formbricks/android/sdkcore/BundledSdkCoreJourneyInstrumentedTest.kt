package com.formbricks.android.sdkcore

import com.formbricks.android.Formbricks
import com.formbricks.android.helper.FormbricksConfig
import com.formbricks.android.model.embeddeddata.EmbeddedDataValue
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The real bundled SDK Core, through the public API, against a stub Formbricks server, once per
 * engine: setup fetches the workspace, `track` shows the survey SDK Core picked, and the targeting
 * rules that moved out of the shell (here "show once") still hold. It is not the golden journey
 * (`playground/src/androidTest`), which needs a real server and the real renderer; it proves the
 * shell and the bundled copy work together in each engine.
 */
@RunWith(Parameterized::class)
class BundledSdkCoreJourneyInstrumentedTest(private val engine: EngineUnderTest) {
    private val logs = LogRecorder()
    private val storage = InMemorySdkCoreStorage()
    private val presenter = FakeSurveyPresenter()
    private val server = StubServer(::answer)

    @Before
    fun setUp() {
        engine.assumeAvailable(targetContext)
        Formbricks.isInitialized = false
        Formbricks.shell = testShell(
            engine = engine,
            source = BundledSdkCore.load(targetContext),
            storage = storage,
            presenter = presenter,
            logs = logs,
            server = server
        )
    }

    @After
    fun tearDown() {
        Formbricks.shell.shutDown()
        Formbricks.shell = Formbricks.makeLiveShell()
        Formbricks.isInitialized = false
    }

    @Test
    fun setupTrackShowAndShowOnce() {
        // Before setup, as a host pushing context at launch does.
        Formbricks.setEmbeddedData(mapOf("plan" to EmbeddedDataValue.string("pro")))
        Formbricks.setup(
            targetContext,
            FormbricksConfig.Builder(APP_URL, WORKSPACE_ID).setLoggingEnabled(true).build()
        )
        waitUntil("SDK Core is ready", timeoutMs = 30_000) {
            Formbricks.shell.currentState == SdkCoreShell.State.READY
        }
        val bundled = assertNotNull(BundledSdkCore.load(targetContext))
        assertEquals(
            "one info line after ready",
            listOf(
                "SDK Core ${bundled.version} (bundled), protocol 1, engine ${engine.engineName}"
            ),
            logs.messages(SdkCoreLogLevel.INFO).filter { it.startsWith("SDK Core ") }
        )

        waitUntil("the workspace is fetched") { environmentRequest() != null }
        val environment = environmentRequest()!!.url
        assertEquals("android", environment.queryParameter("sdk"))
        assertEquals(bundled.version, environment.queryParameter("core"))

        // 1. The survey shows with SDK Core's props.
        Formbricks.track("checkout")
        waitUntil("the survey is shown") { presenter.presentedProps.size == 1 }
        val props = presenter.presentedProps.single()
        assertEquals(JsonPrimitive("survey-once"), (props["survey"] as JsonObject)["id"])
        assertEquals(JsonPrimitive(APP_URL), props["appUrl"])
        assertEquals(JsonPrimitive(WORKSPACE_ID), props["workspaceId"])
        assertEquals(JsonPrimitive("none"), props["overlay"])
        assertEquals(JsonPrimitive("pro"), (props["hiddenFieldsRecord"] as JsonObject)["plan"])

        // 2. The respondent sees it and closes it; SDK Core records the display and saves it.
        presenter.send(SurveyShowEvent.DisplayCreated)
        presenter.send(SurveyShowEvent.Closed)
        waitUntil("the display is saved") { storage.read()?.contains("survey-once") == true }
        waitUntil("the survey is dismissed") { presenter.dismissCount == 1 }

        // 3. "Show once": the same action shows nothing now. SDK Core runs commands one at a
        // time, so once the second track is answered, the first has been decided too.
        Formbricks.track("checkout")
        assertEquals(
            SdkCoreCommandResult.Ok,
            Formbricks.shell.callAndWait("track", buildJsonObject { put("code", "checkout") })
        )
        assertEquals(1, presenter.presentedProps.size)
        assertEquals(emptyList<String>(), logs.messages(SdkCoreLogLevel.ERROR))
    }

    @Test
    fun theBundledCopyMatchesItsRecordedHash() {
        val bundled = assertNotNull(BundledSdkCore.load(targetContext))
        val digest = MessageDigest.getInstance(
            "SHA-256"
        ).digest(bundled.code.toByteArray(Charsets.UTF_8))
        assertEquals(bundled.sha256, digest.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun theStartMessageMatchesTheCommittedMonorepoFixture() {
        val fixture = Json.parseToJsonElement(testAsset("shell-start-android-2.5.0.json"))
            as JsonObject
        // Recorded from release 2.5.0; every build sends its own release (SdkCoreBridgePartsTest).
        assertTrue(fixture["sdkVersion"] is JsonPrimitive)
        val ownRelease = JsonPrimitive(SdkCoreStartMessage.SDK_VERSION)
        assertEquals(
            JsonObject(fixture + ("sdkVersion" to ownRelease)),
            SdkCoreStartMessage.make(saved = null, oldSdkData = null, loggingEnabled = false)
        )
    }

    private fun <T> assertNotNull(value: T?): T {
        org.junit.Assert.assertNotNull(value)
        return value!!
    }

    private fun environmentRequest() =
        server.requests.firstOrNull { it.url.encodedPath.endsWith("/environment") }

    private fun answer(
        request: okhttp3.Request,
        @Suppress("UNUSED_PARAMETER") body: String
    ): StubServer.Reply {
        val json = mapOf("Content-Type" to "application/json")
        if (request.url.encodedPath == "/api/v1/client/$WORKSPACE_ID/environment") {
            return StubServer.Reply(
                200,
                json,
                buildJsonObject {
                    put("data", workspaceState())
                }.toString()
            )
        }
        return StubServer.Reply(
            404,
            json,
            buildJsonObject {
                put("code", "not_found")
                put("message", "Not found")
            }.toString()
        )
    }

    private fun workspaceState(): JsonObject {
        val actionClass = buildJsonObject {
            put("id", "action-checkout")
            put("key", "checkout")
            put("type", "code")
            put("name", "checkout")
            put("noCodeConfig", JsonNull)
        }
        val settings = buildJsonObject {
            put("recontactDays", 0)
            put("clickOutsideClose", true)
            put("overlay", "none")
            put("placement", "bottomRight")
            put("inAppSurveyBranding", true)
            put("styling", buildJsonObject { put("allowStyleOverwrite", false) })
        }
        val expiresAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(System.currentTimeMillis() + 3_600_000))
        return buildJsonObject {
            put("expiresAt", expiresAt)
            put(
                "data",
                buildJsonObject {
                    put("surveys", buildJsonArray { add(showOnceSurvey(actionClass)) })
                    put("actionClasses", buildJsonArray { add(actionClass) })
                    put("settings", settings)
                }
            )
        }
    }

    private fun showOnceSurvey(actionClass: JsonObject): JsonObject = buildJsonObject {
        put("id", "survey-once")
        put("name", "Show once")
        put("welcomeCard", JsonNull)
        put("questions", JsonArray(emptyList()))
        put("variables", JsonArray(emptyList()))
        put("type", "app")
        put("showLanguageSwitch", JsonNull)
        put("endings", JsonArray(emptyList()))
        put("autoClose", JsonNull)
        put("status", "inProgress")
        put("recontactDays", JsonNull)
        put("displayLimit", JsonNull)
        put("displayOption", "displayOnce")
        put("hiddenFields", buildJsonObject { put("enabled", false) })
        put("delay", 0)
        put("workspaceOverwrites", JsonNull)
        put("isBackButtonHidden", false)
        put("isAutoProgressingEnabled", false)
        put("recaptcha", JsonNull)
        put("languages", JsonArray(emptyList()))
        put(
            "triggers",
            buildJsonArray {
                add(buildJsonObject { put("actionClass", actionClass) })
            }
        )
        put("displayPercentage", JsonNull)
        put("segment", JsonNull)
    }

    companion object {
        private const val APP_URL = "https://app.formbricks.test"
        private const val WORKSPACE_ID = "workspace-1"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun engines(): List<EngineUnderTest> = EngineUnderTest.entries
    }
}
