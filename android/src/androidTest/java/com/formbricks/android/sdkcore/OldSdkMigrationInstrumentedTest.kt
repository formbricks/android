package com.formbricks.android.sdkcore

import android.content.Context
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The storage migration (spec section 4, ENG-7625): what the released 2.3 SDK saved in
 * `formbricks_prefs` reaches SDK Core once, as `start.oldSdkData`.
 *
 * The `old-sdk-2.3-*.xml` fixtures are what the 2.3 SDK wrote: the 2.3.1 tag ran on an emulator
 * (API 36), through its own `Formbricks.setup`, `UserManager.onDisplay`/`onResponse` and a mocked
 * `/user` answer, and its `shared_prefs/formbricks_prefs.xml` was copied as stored. Each test loads
 * one as a real preferences file, so Android's own parser reads it. `old-sdk-2.3-broken.xml` is the
 * anonymous capture with values damaged by hand, plus the pre-2.0 `formbricksDataHolder`.
 */
@RunWith(AndroidJUnit4::class)
class OldSdkMigrationInstrumentedTest {
    private val logs = LogRecorder()
    private val fileName = "test-old-sdk-${UUID.randomUUID()}"
    private val shells = mutableListOf<SdkCoreShell>()
    private val engines = mutableListOf<PuppetSdkCoreEngine>()

    private val preferences: SharedPreferences
        get() = targetContext.getSharedPreferences(fileName, Context.MODE_PRIVATE)

    @After
    fun tearDown() {
        shells.forEach { it.shutDown() }
        targetContext.deleteSharedPreferences(fileName)
    }

    // Reading the old keys

    @Test
    fun anonymousHistoryCarriesOverInTheSameOrderWithExactDates() {
        loadFixture("old-sdk-2.3-anonymous")
        assertEquals(ANONYMOUS_OLD_SDK_DATA, migration().handOver())
        assertEquals(emptyList<String>(), logs.messages(SdkCoreLogLevel.WARN))
    }

    /** The `/user` history and a display shown on the device after it, without the old `expiresAt`. */
    @Test
    fun anIdentifiedUserCarriesOver() {
        loadFixture("old-sdk-2.3-identified")
        val expected = json(
            """
            {"userId":"user-123","contactId":"contact-123","segments":["segment-a","segment-b"],
             "displays":[{"surveyId":"survey-once","createdAt":"2026-11-20T08:00:01.250Z"},
                         {"surveyId":"survey-multiple","createdAt":"2026-11-28T09:15:42.120Z"},
                         {"surveyId":"survey-local","createdAt":"2026-12-03T11:12:58.862Z"}],
             "responses":["survey-multiple"],"lastDisplayAt":"2026-12-03T11:12:58.862Z"}
            """
        )
        assertEquals(expected, migration().handOver())
    }

    /**
     * Each value that doesn't decode is left out with one `warn` naming its key, never its value;
     * the rest still comes over.
     */
    @Test
    fun aBrokenValueIsSkippedWithAWarning() {
        loadFixture("old-sdk-2.3-broken")
        assertEquals(
            json("""{"userId":"user-broken","responses":["survey-multiple"]}"""),
            migration().handOver()
        )
        val warnings = logs.messages(SdkCoreLogLevel.WARN)
        assertEquals(warnings.toString(), 3, warnings.size)
        for (key in listOf("displaysKey", "lastDisplayedAtKey", "segmentsKey")) {
            assertEquals("$key in $warnings", 1, warnings.count { it.contains(key) })
        }
        assertFalse(warnings.any { it.contains("user-broken") || it.contains("yesterday") })
    }

    /**
     * A display time from before 2.2, written in the phone's own digits (here Persian), is read as
     * the digits it is; one that can't be read at all is dropped alone, with a warning.
     */
    @Test
    fun displayTimesAreHandedOverAsIsoDates() {
        preferences.edit().putString(
            "displaysKey",
            """[{"surveyId":"a","createdAt":"۲۰۲۶-۱۱-۲۰T۰۸:۰۰:۰۱.۲۵۰Z"},""" +
                """{"surveyId":"b","createdAt":"2026-11-20T08:00:01Z"},""" +
                """{"surveyId":"c","createdAt":"not a date"}]"""
        ).commit()
        assertEquals(
            json(
                """{"displays":[{"surveyId":"a","createdAt":"2026-11-20T08:00:01.250Z"},
                {"surveyId":"b","createdAt":"2026-11-20T08:00:01.000Z"}]}"""
            ),
            migration().handOver()
        )
        assertEquals(1, logs.messages(SdkCoreLogLevel.WARN).size)
    }

    /** 2.3 saved a `/user` answer without displays as JSON `null`, and 0 as "never shown". */
    @Test
    fun displaysSavedAsNullAndALastDisplayOfZeroAreNoHistory() {
        preferences.edit().putString("displaysKey", "null").putLong("lastDisplayedAtKey", 0L)
            .commit()
        assertNull(migration().handOver())
        assertEquals(emptyList<String>(), logs.messages(SdkCoreLogLevel.WARN))
    }

    @Test
    fun nothingIsHandedOverOnAFreshInstall() {
        assertNull(migration().handOver())
    }

    // Old keys

    @Test
    fun oldWorkspaceKeysAreDeletedAndOldUserKeysStayUnchanged() {
        loadFixture("old-sdk-2.3-broken")
        val before = preferences.all
        migration().handOver()

        val after = preferences.all
        assertFalse(after.containsKey("formbricksWorkspaceDataHolder"))
        assertFalse(after.containsKey("formbricksDataHolder"))
        assertEquals(before - OldSdkMigration.WORKSPACE_KEYS.toSet(), after)
        assertTrue(after.containsKey("userIdKey"))
        assertTrue(after.containsKey("displaysKey"))
    }

    @Test
    fun clearingTheOldUserLeavesEverythingElse() {
        loadFixture("old-sdk-2.3-identified")
        val storage = sharedPreferencesStorage()
        storage.save("saved by SDK Core")
        migration(storage).clearOldUserKeys()
        assertEquals(
            setOf(
                "formbricks-android",
                "formbricks-android-migrated",
                "formbricksWorkspaceDataHolder"
            ),
            preferences.all.keys
        )
    }

    // Trigger and marker

    /** Saved data wins: no handover, and the old keys are left alone. */
    @Test
    fun noHandOverWhenSavedDataExists() {
        loadFixture("old-sdk-2.3-anonymous")
        assertNull(migration(InMemorySdkCoreStorage("{\"workspaceId\":\"ws\"}")).handOver())
        assertTrue(preferences.contains("formbricksWorkspaceDataHolder"))
    }

    /** The marker sits next to `formbricks-android`, is written by the first save and never removed. */
    @Test
    fun theMarkerIsWrittenByTheFirstSaveAndNeverRemoved() {
        val storage = sharedPreferencesStorage()
        assertFalse(storage.hasMigrationMarker)
        storage.save("saved by SDK Core")
        assertTrue(storage.hasMigrationMarker)
        assertEquals(true, preferences.all["formbricks-android-migrated"])
        storage.remove()
        assertNull(storage.read())
        assertTrue(storage.hasMigrationMarker)
    }

    /**
     * Through the shell: the handover rides on `start`; an app killed before the first save hands
     * the same data over again; after a save, a reset that removes the saved data doesn't bring it
     * back.
     */
    @Test
    fun theMarkerStopsASecondMigrationOnlyAfterTheFirstSave() {
        loadFixture("old-sdk-2.3-anonymous")
        val storage = sharedPreferencesStorage()

        startShell(storage).shutDown() // Killed before SDK Core saved anything.
        assertEquals(ANONYMOUS_OLD_SDK_DATA, oldSdkDataOfStart(1))
        assertFalse(storage.hasMigrationMarker)

        val restarted = startShell(storage)
        assertEquals(ANONYMOUS_OLD_SDK_DATA, oldSdkDataOfStart(2))
        engines.last().emit(
            buildJsonObject {
                put("type", "storage.save")
                put("value", "{}")
            }
        )
        waitUntil("SDK Core's save landed") { storage.hasMigrationMarker }
        restarted.shutDown()

        // A reset that removes the saved data.
        storage.remove()
        startShell(storage)
        assertNull(oldSdkDataOfStart(3))
    }

    /** `logout` clears the old user keys, so a rollback to 2.3 can't bring back a user who logged out. */
    @Test
    fun logoutPassedThroughClearsTheOldUserKeys() {
        loadFixture("old-sdk-2.3-identified")
        val shell = startShell(InMemorySdkCoreStorage())
        assertEquals("user-123", preferences.getString("userIdKey", null))

        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("logout"))
        for (key in OldSdkMigration.USER_KEYS) assertFalse(key, preferences.contains(key))
    }

    @Test
    fun otherCommandsLeaveTheOldUserKeys() {
        loadFixture("old-sdk-2.3-identified")
        val shell = startShell(InMemorySdkCoreStorage())
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("track"))
        assertEquals(SdkCoreCommandResult.Ok, shell.callAndWait("setUserId"))
        for (key in OldSdkMigration.USER_KEYS) assertTrue(key, preferences.contains(key))
    }

    // Helpers

    private fun migration(storage: SdkCoreStorage = InMemorySdkCoreStorage()) =
        OldSdkMigration(storage, { preferences }, logs::record)

    private fun sharedPreferencesStorage() =
        SharedPreferencesSdkCoreStorage({ targetContext }, { error(it) }, fileName)

    /** Writes a captured fixture as this test's preferences file, before anything reads it. */
    private fun loadFixture(name: String) {
        val file = File(targetContext.dataDir, "shared_prefs/$fileName.xml")
        file.parentFile?.mkdirs()
        file.writeText(testAsset("$name.xml"))
    }

    private fun startShell(storage: SdkCoreStorage): SdkCoreShell {
        val migration = migration(storage)
        val shell = SdkCoreShell(
            SdkCoreShell.Dependencies(
                loader = FixedSdkCoreLoader(
                    SdkCoreSource("// puppet", "0.0.0-test", "", SdkCoreSource.Kind.TEST)
                ),
                makeEngine = { PuppetSdkCoreEngine().also { engines.add(it) } },
                storage = storage,
                transport = { _, _ -> },
                presenter = FakeSurveyPresenter(),
                log = logs::record,
                oldSdkData = migration::handOver,
                clearOldSdkUser = migration::clearOldUserKeys,
                observeToCore = logs::recordToCore
            )
        )
        shells.add(shell)
        shell.start(APP_URL, loggingEnabled = true)
        waitUntil("ready") { shell.currentState == SdkCoreShell.State.READY }
        return shell
    }

    /** `oldSdkData` of the [number]th `start` the shell sent in this test. */
    private fun oldSdkDataOfStart(number: Int): JsonElement? {
        val starts = logs.received.filter { it.string("type") == "start" }
        assertEquals(number, starts.size)
        return starts.last()["oldSdkData"]
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    companion object {
        private const val APP_URL = "https://app.formbricks.test"

        /**
         * The anonymous capture as SDK Core must receive it: same displays in the same order, the
         * dates as written, and `lastDisplayedAtKey` (milliseconds) as the ISO date of the last one.
         */
        val ANONYMOUS_OLD_SDK_DATA: JsonObject = Json.parseToJsonElement(
            """
            {"displays":[{"surveyId":"survey-once","createdAt":"2026-12-03T11:13:02.246Z"},
                         {"surveyId":"survey-multiple","createdAt":"2026-12-03T11:13:02.557Z"},
                         {"surveyId":"survey-once","createdAt":"2026-12-03T11:13:03.014Z"}],
             "responses":["survey-multiple"],"lastDisplayAt":"2026-12-03T11:13:03.014Z"}
            """
        ) as JsonObject
    }
}
