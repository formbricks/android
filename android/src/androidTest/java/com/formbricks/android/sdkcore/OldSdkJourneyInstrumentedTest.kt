package com.formbricks.android.sdkcore

import android.content.Context
import android.content.SharedPreferences
import com.formbricks.android.Formbricks
import com.formbricks.android.helper.FormbricksConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The storage migration with the real bundled SDK Core, through the public API, once per engine:
 * what the released 2.3 SDK saved (the captured `old-sdk-2.3-*.xml` fixtures) still decides which
 * survey shows after the update. The upgrade journey on a device (install a 2.3 app, install this
 * build over it) is not automated here.
 */
@RunWith(Parameterized::class)
class OldSdkJourneyInstrumentedTest(private val engine: EngineUnderTest) {
    private val logs = LogRecorder()
    private val storage = InMemorySdkCoreStorage()
    private val presenter = FakeSurveyPresenter()
    private val userBodies = CopyOnWriteArrayList<JsonObject>()
    private val server = StubServer(::answer)
    private val fileName = "test-old-sdk-${UUID.randomUUID()}"

    @Before
    fun setUp() {
        engine.assumeAvailable(targetContext)
        Formbricks.isInitialized = false
    }

    @After
    fun tearDown() {
        Formbricks.shell.shutDown()
        Formbricks.shell = Formbricks.makeLiveShell()
        Formbricks.isInitialized = false
        targetContext.deleteSharedPreferences(fileName)
    }

    /**
     * An anonymous user saw "show once" on 2.3: it stays hidden, the history is saved in the same
     * order with the same dates, and no `/user` call is made.
     */
    @Test
    fun aMigratedShowOnceSurveyStaysHidden() {
        useShell(withFixture = "old-sdk-2.3-anonymous")
        setUpFormbricks()

        Formbricks.track("checkout")
        assertEquals(
            SdkCoreCommandResult.Ok,
            Formbricks.shell.callAndWait("track", buildJsonObject { put("code", "checkout") })
        )
        assertEquals(0, presenter.presentedProps.size)
        assertEquals(0, userBodies.size)

        waitUntil("SDK Core saved the user") { savedUser() != null }
        val user = savedUser()!!
        assertEquals(JsonNull, user["expiresAt"])
        val data = user["data"] as JsonObject
        val expected = OldSdkMigrationInstrumentedTest.ANONYMOUS_OLD_SDK_DATA
        assertEquals(expected["displays"], data["displays"])
        assertEquals(expected["responses"], data["responses"])
        assertEquals(expected["lastDisplayAt"], data["lastDisplayAt"])
        assertEquals(emptyList<String>(), logs.messages(SdkCoreLogLevel.ERROR))
    }

    /**
     * An identified user carries over expired, so the first setup syncs `/user` for them at once,
     * even when the app sets no user id.
     */
    @Test
    fun anIdentifiedUserSyncsUserOnTheFirstSetup() {
        useShell(withFixture = "old-sdk-2.3-identified")
        setUpFormbricks()

        waitUntil("the user is synced") { userBodies.isNotEmpty() }
        assertEquals(JsonPrimitive("user-123"), userBodies.first()["userId"])
    }

    /**
     * The live wiring, with the 2.3 keys in the real `formbricks_prefs`: SDK Core saves next to
     * them with the marker, the old workspace key goes, and `logout` clears the old user keys.
     */
    @Test
    fun theLiveShellMigratesFromFormbricksPrefs() {
        val live = targetContext.getSharedPreferences(
            SharedPreferencesSdkCoreStorage.FILE_NAME,
            Context.MODE_PRIVATE
        )
        live.edit().clear().commit()
        copyFixture("old-sdk-2.3-anonymous", into = live)
        Formbricks.shell = Formbricks.makeLiveShell(server.transport())
        try {
            setUpFormbricks()
            waitUntil("SDK Core saved") { live.contains(SharedPreferencesSdkCoreStorage.KEY) }
            val saved = Json.parseToJsonElement(
                live.getString(SharedPreferencesSdkCoreStorage.KEY, null)!!
            ) as JsonObject
            assertEquals(
                OldSdkMigrationInstrumentedTest.ANONYMOUS_OLD_SDK_DATA["displays"],
                ((saved["user"] as JsonObject)["data"] as JsonObject)["displays"]
            )
            assertEquals(true, live.all[SharedPreferencesSdkCoreStorage.MARKER_KEY])
            assertEquals(false, live.contains("formbricksWorkspaceDataHolder"))
            assertEquals(true, live.contains("displaysKey"))

            Formbricks.logout()
            assertEquals(
                SdkCoreCommandResult.Ok,
                Formbricks.shell.callAndWait("track", buildJsonObject { put("code", "checkout") })
            )
            assertEquals(
                setOf(
                    SharedPreferencesSdkCoreStorage.KEY,
                    SharedPreferencesSdkCoreStorage.MARKER_KEY
                ),
                live.all.keys
            )
        } finally {
            Formbricks.shell.shutDown()
            live.edit().clear().commit()
        }
    }

    // Helpers

    /** Reads a captured fixture through Android's parser, then writes its values into [into]. */
    private fun copyFixture(name: String, into: SharedPreferences) {
        val file = File(targetContext.dataDir, "shared_prefs/$fileName.xml")
        file.parentFile?.mkdirs()
        file.writeText(testAsset("$name.xml"))
        val editor = into.edit()
        targetContext.getSharedPreferences(
            fileName,
            Context.MODE_PRIVATE
        ).all.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Long -> editor.putLong(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> error("unexpected $key in $name")
            }
        }
        editor.commit()
    }

    private fun useShell(withFixture: String) {
        val file = File(targetContext.dataDir, "shared_prefs/$fileName.xml")
        file.parentFile?.mkdirs()
        file.writeText(testAsset("$withFixture.xml"))
        val migration = OldSdkMigration(
            storage,
            { targetContext.getSharedPreferences(fileName, Context.MODE_PRIVATE) },
            logs::record
        )
        Formbricks.shell = SdkCoreShell(
            SdkCoreShell.Dependencies(
                loader = FixedSdkCoreLoader(BundledSdkCore.load(targetContext)),
                makeEngine = { engine.make(targetContext) },
                storage = storage,
                transport = server.transport(),
                presenter = presenter,
                log = logs::record,
                oldSdkData = migration::handOver,
                clearOldSdkUser = migration::clearOldUserKeys,
                observeToCore = logs::recordToCore
            )
        )
    }

    private fun setUpFormbricks() {
        Formbricks.setup(
            targetContext,
            FormbricksConfig.Builder(APP_URL, WORKSPACE_ID).setLoggingEnabled(true).build()
        )
        waitUntil("the workspace is fetched", timeoutMs = 30_000) {
            server.requests.any { it.url.encodedPath.endsWith("/environment") }
        }
    }

    private fun savedUser(): JsonObject? {
        val saved = storage.read() ?: return null
        return (Json.parseToJsonElement(saved) as JsonObject)["user"] as? JsonObject
    }

    /** A workspace with one "show once" survey, and `/user` answered with the user it was sent. */
    private fun answer(request: okhttp3.Request, body: String): StubServer.Reply {
        val json = mapOf("Content-Type" to "application/json")
        return when (request.url.encodedPath) {
            "/api/v1/client/$WORKSPACE_ID/environment" ->
                StubServer.Reply(
                    200,
                    json,
                    buildJsonObject {
                        put("data", workspaceState())
                    }.toString()
                )

            "/api/v2/client/$WORKSPACE_ID/user" -> {
                val sent = Json.parseToJsonElement(body) as JsonObject
                userBodies.add(sent)
                StubServer.Reply(200, json, userState(sent["userId"]).toString())
            }

            else -> StubServer.Reply(404, json, """{"code":"not_found","message":"Not found"}""")
        }
    }

    private fun userState(userId: kotlinx.serialization.json.JsonElement?) = buildJsonObject {
        put(
            "data",
            buildJsonObject {
                put(
                    "state",
                    buildJsonObject {
                        put("expiresAt", inAnHour())
                        put(
                            "data",
                            buildJsonObject {
                                put("userId", userId ?: JsonNull)
                                put("contactId", "contact-123")
                                put("segments", buildJsonArray { add(JsonPrimitive("segment-a")) })
                                put("displays", JsonArray(emptyList()))
                                put("responses", JsonArray(emptyList()))
                                put("lastDisplayAt", JsonNull)
                            }
                        )
                    }
                )
            }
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
        val survey = buildJsonObject {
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
        val settings = buildJsonObject {
            put("recontactDays", 0)
            put("clickOutsideClose", true)
            put("overlay", "none")
            put("placement", "bottomRight")
            put("inAppSurveyBranding", true)
            put("styling", buildJsonObject { put("allowStyleOverwrite", false) })
        }
        return buildJsonObject {
            put("expiresAt", inAnHour())
            put(
                "data",
                buildJsonObject {
                    put("surveys", buildJsonArray { add(survey) })
                    put("actionClasses", buildJsonArray { add(actionClass) })
                    put("settings", settings)
                }
            )
        }
    }

    private fun inAnHour(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(System.currentTimeMillis() + 3_600_000))

    companion object {
        private const val APP_URL = "https://app.formbricks.test"
        private const val WORKSPACE_ID = "workspace-1"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun engines(): List<EngineUnderTest> = EngineUnderTest.entries
    }
}
