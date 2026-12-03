package com.formbricks.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.formbricks.android.helper.Appearance
import com.formbricks.android.helper.FormbricksAppearance
import com.formbricks.android.helper.FormbricksConfig
import com.formbricks.android.model.embeddeddata.EmbeddedDataValue
import com.formbricks.android.model.user.AttributeValue
import com.formbricks.android.sdkcore.FakeSurveyPresenter
import com.formbricks.android.sdkcore.FixedSdkCoreLoader
import com.formbricks.android.sdkcore.InMemorySdkCoreStorage
import com.formbricks.android.sdkcore.LogRecorder
import com.formbricks.android.sdkcore.PuppetSdkCoreEngine
import com.formbricks.android.sdkcore.SdkCoreHttpOutcome
import com.formbricks.android.sdkcore.SdkCoreShell
import com.formbricks.android.sdkcore.SdkCoreSource
import com.formbricks.android.sdkcore.waitUntil
import java.util.Date
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The public API: every method turns into the SDK Core command it stands for, with native types
 * converted at the edge, and the checks the API always made (setup first, HTTPS only, setup once)
 * still hold. SDK Core is a puppet here; the real one runs in BundledSdkCoreJourneyInstrumentedTest.
 */
@RunWith(AndroidJUnit4::class)
class FormbricksInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val logs = LogRecorder()
    private var engineFailure: String? = null

    @Before
    fun setUp() {
        Formbricks.isInitialized = false
        Formbricks.language = "default"
        Appearance.reset()
        Formbricks.shell = SdkCoreShell(
            SdkCoreShell.Dependencies(
                loader = FixedSdkCoreLoader(
                    SdkCoreSource("// puppet", "0.0.0-test", "", SdkCoreSource.Kind.TEST)
                ),
                makeEngine = { PuppetSdkCoreEngine(startFailure = engineFailure) },
                storage = InMemorySdkCoreStorage(),
                transport = { _, done -> done(SdkCoreHttpOutcome.NetworkError) },
                presenter = FakeSurveyPresenter(),
                log = logs::record,
                observeToCore = logs::recordToCore
            )
        )
    }

    @After
    fun tearDown() {
        Formbricks.shell.shutDown()
        Formbricks.shell = Formbricks.makeLiveShell()
        Formbricks.isInitialized = false
        Appearance.reset()
    }

    private fun setUpSdk(
        config: FormbricksConfig = FormbricksConfig.Builder(APP_URL, WORKSPACE_ID).build()
    ) {
        Formbricks.setup(context, config)
    }

    /** The commands SDK Core received, once [count] of them have arrived. */
    private fun commands(count: Int): List<Pair<String, JsonObject>> {
        waitUntil("$count commands reach SDK Core") { logs.receivedCommands.size >= count }
        return logs.receivedCommands
    }

    private fun lastArgs(name: String, count: Int): JsonObject =
        commands(count).last { it.first == name }.second

    @Test
    fun callsBeforeSetupAreRefusedExceptEmbeddedDataAndAppearance() {
        Formbricks.setUserId("user-1")
        Formbricks.setAttribute("value", "key")
        Formbricks.setLanguage("de")
        Formbricks.track("action")
        Formbricks.logout()
        Formbricks.setEmbeddedData(mapOf("plan" to EmbeddedDataValue.string("pro")))
        Formbricks.setAppearance(FormbricksAppearance.DARK)
        setUpSdk()

        val names = commands(3).map { it.first }
        assertEquals(listOf("setEmbeddedData", "setAppearance", "setup"), names)
        assertEquals("default", Formbricks.language)
    }

    @Test
    fun setupSendsTheConfigAndItsUser() {
        setUpSdk(
            FormbricksConfig.Builder(APP_URL, WORKSPACE_ID)
                .setUserId("user-1")
                .setAttributes(
                    mutableMapOf(
                        "language" to AttributeValue.string("de"),
                        "age" to AttributeValue.number(30.0)
                    )
                )
                .setAppearance(FormbricksAppearance.SYSTEM)
                .build()
        )
        val sent = commands(3)
        assertEquals(listOf("setup", "setUserId", "setAttributes"), sent.map { it.first })
        assertEquals(
            buildJsonObject {
                put("appUrl", APP_URL)
                put("workspaceId", WORKSPACE_ID)
                put("appearance", "system")
            },
            sent[0].second
        )
        assertEquals(buildJsonObject { put("userId", "user-1") }, sent[1].second)
        assertEquals(
            buildJsonObject {
                put(
                    "attributes",
                    buildJsonObject {
                        put("language", "de")
                        put("age", 30.0)
                    }
                )
            },
            sent[2].second
        )
        assertEquals("de", Formbricks.language)
        assertTrue(Formbricks.isInitialized)
    }

    @Test
    fun anHttpAppUrlIsRefused() {
        setUpSdk(FormbricksConfig.Builder("http://app.formbricks.test", WORKSPACE_ID).build())
        assertFalse(Formbricks.isInitialized)
        assertEquals(SdkCoreShell.State.IDLE, Formbricks.shell.currentState)
    }

    @Test
    fun aSecondSetupIsRefusedUnlessForced() {
        setUpSdk()
        setUpSdk()
        assertEquals(1, commands(1).count { it.first == "setup" })

        Formbricks.setup(
            context,
            FormbricksConfig.Builder(APP_URL, WORKSPACE_ID).build(),
            forceRefresh = true
        )
        assertEquals(JsonPrimitive(true), lastArgs("setup", 2)["force"])
    }

    @Test
    fun aSetupAfterTheEngineFailedTriesAgain() {
        engineFailure = "no engine"
        setUpSdk()
        waitUntil("the copy is broken") {
            Formbricks.shell.currentState == SdkCoreShell.State.BROKEN
        }

        engineFailure = null
        setUpSdk()
        waitUntil("the copy is ready") { Formbricks.shell.currentState == SdkCoreShell.State.READY }
        assertEquals("setup", commands(1).single().first)
    }

    @Test
    fun attributesAreConvertedAtTheEdge() {
        setUpSdk()
        Formbricks.setAttribute("John", "name")
        Formbricks.setAttribute(9.5, "score")
        Formbricks.setAttribute(42, "age")
        Formbricks.setAttribute(Date(0), "signupDate")
        Formbricks.setAttributes(
            mapOf("ok" to AttributeValue.number(1.0), "nan" to AttributeValue.number(Double.NaN))
        )
        val sent = commands(6).filter {
            it.first == "setAttributes"
        }.map { it.second["attributes"] }
        assertEquals(
            listOf(
                buildJsonObject { put("name", "John") },
                buildJsonObject { put("score", 9.5) },
                buildJsonObject { put("age", 42.0) },
                buildJsonObject { put("signupDate", "1970-01-01T00:00:00.000Z") },
                buildJsonObject { put("ok", 1.0) }
            ),
            sent
        )
    }

    @Test
    fun embeddedDataIsConvertedAtTheEdge() {
        Formbricks.setEmbeddedData(
            mapOf(
                "plan" to EmbeddedDataValue.string("pro"),
                "seats" to EmbeddedDataValue.number(25.0),
                "isTrial" to EmbeddedDataValue.boolean(false),
                "since" to EmbeddedDataValue.date(Date(0)),
                "screen" to null,
                "broken" to EmbeddedDataValue.number(Double.POSITIVE_INFINITY)
            )
        )
        Formbricks.clearEmbeddedData("plan")
        Formbricks.clearEmbeddedData()
        setUpSdk()
        val sent = commands(4)
        assertEquals(
            buildJsonObject {
                put(
                    "data",
                    buildJsonObject {
                        put("plan", "pro")
                        put("seats", 25.0)
                        put("isTrial", false)
                        put("since", "1970-01-01T00:00:00.000Z")
                        put("screen", JsonNull)
                    }
                )
            },
            sent[0].second
        )
        assertEquals(buildJsonObject { put("key", "plan") }, sent[1].second)
        assertEquals(JsonObject(emptyMap()), sent[2].second)
    }

    @Test
    fun theOtherCallsBecomeTheirCommands() {
        setUpSdk()
        Formbricks.setUserId("user-1")
        Formbricks.setLanguage("fr")
        Formbricks.track("checkout")
        Formbricks.setAppearance("nonsense")
        Formbricks.logout()
        val sent = commands(6)
        assertEquals(
            listOf("setup", "setUserId", "setLanguage", "track", "setAppearance", "logout"),
            sent.map { it.first }
        )
        assertEquals(buildJsonObject { put("language", "fr") }, sent[2].second)
        assertEquals(buildJsonObject { put("code", "checkout") }, sent[3].second)
        assertEquals(
            "an unknown appearance falls back to light",
            buildJsonObject {
                put("appearance", "light")
            },
            sent[4].second
        )
        assertEquals("fr", Formbricks.language)
    }

    // workspaceId / environmentId

    /** The deprecated `withEnvironmentId` factory is still supported for backward compatibility. */
    @Suppress("DEPRECATION")
    @Test
    fun testSetupWithDeprecatedEnvironmentIdFactory() {
        val legacyId = "legacy-env-id"
        val config = FormbricksConfig.Builder.withEnvironmentId(APP_URL, legacyId).build()
        setUpSdk(config)

        assertTrue(Formbricks.isInitialized)
        assertEquals(
            "environmentId should be stored as workspaceId",
            legacyId,
            Formbricks.workspaceId
        )
        assertEquals(JsonPrimitive(legacyId), lastArgs("setup", 1)["workspaceId"])
        assertTrue(config.usedDeprecatedEnvironmentId)
    }

    /** New `Builder(workspaceId)` path does not mark the config as using a deprecated parameter. */
    @Test
    fun testSetupWithWorkspaceIdDoesNotFlagDeprecation() {
        val config = FormbricksConfig.Builder(APP_URL, WORKSPACE_ID).build()
        setUpSdk(config)

        assertTrue(Formbricks.isInitialized)
        assertEquals(WORKSPACE_ID, Formbricks.workspaceId)
        assertFalse(config.usedDeprecatedEnvironmentId)
    }

    /** The legacy `Formbricks.environmentId` accessor still returns the canonical id. */
    @Suppress("DEPRECATION")
    @Test
    fun testLegacyEnvironmentIdAccessorMirrorsWorkspaceId() {
        setUpSdk()
        assertEquals(WORKSPACE_ID, Formbricks.environmentId)
        assertEquals(Formbricks.workspaceId, Formbricks.environmentId)
    }

    private companion object {
        const val APP_URL = "https://app.formbricks.test"
        const val WORKSPACE_ID = "workspace-1"
    }
}
