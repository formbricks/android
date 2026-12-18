package com.formbricks.android.sdkcore

import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** `start.preferredLanguages`: the app's language, then the device's, for SDK Core's language pick. */
class SdkCorePreferredLanguagesTest {
    private val shells = mutableListOf<SdkCoreShell>()

    @After
    fun tearDown() {
        shells.forEach { it.shutDown() }
    }

    private fun locales(vararg tags: String) = tags.map(Locale::forLanguageTag)

    @Test
    fun theAppLanguageComesBeforeTheDeviceList() {
        assertEquals(
            listOf("de-CH", "fr-CH", "en-US"),
            SdkCorePreferredLanguages.merge(locales("de-CH"), locales("fr-CH", "en-US"))
        )
    }

    @Test
    fun theDeviceOrderIsKeptWhenTheAppHasNoLanguage() {
        assertEquals(
            listOf("fr-CH", "de-CH", "pt-BR"),
            SdkCorePreferredLanguages.merge(emptyList(), locales("fr-CH", "de-CH", "pt-BR"))
        )
    }

    @Test
    fun duplicatesKeepTheirFirstPlace() {
        assertEquals(
            listOf("de-CH", "fr-CH"),
            SdkCorePreferredLanguages.merge(locales("de-CH"), locales("fr-CH", "de-CH", "fr-CH"))
        )
    }

    @Test
    fun duplicatesAreFoundIgnoringCaseAndKeepTheFirstText() {
        assertEquals(
            listOf("en-us", "fr"),
            SdkCorePreferredLanguages.uniqueTags(listOf("en-us", "EN-US", "fr", "UND"))
        )
    }

    @Test
    fun aThrowingSourceCountsAsEmpty() {
        assertEquals(
            listOf("fr-CH"),
            SdkCorePreferredLanguages.fromSources(
                appLocales = { error("LocaleManager failed") },
                deviceLocales = { locales("fr-CH") }
            )
        )
        assertEquals(
            listOf("de-CH"),
            SdkCorePreferredLanguages.fromSources(
                appLocales = { locales("de-CH") },
                deviceLocales = { error("LocaleList failed") }
            )
        )
    }

    @Test
    fun undeterminedLocalesAreDropped() {
        assertEquals(
            listOf("fr"),
            SdkCorePreferredLanguages.merge(listOf(Locale.ROOT), locales("und", "fr"))
        )
    }

    @Test
    fun nothingKnownGivesAnEmptyListWithNoFallback() {
        assertEquals(
            emptyList<String>(),
            SdkCorePreferredLanguages.merge(emptyList(), listOf(Locale.ROOT))
        )
    }

    @Test
    fun tagsUseHyphens() {
        assertEquals(
            listOf("zh-Hant-TW"),
            SdkCorePreferredLanguages.merge(emptyList(), locales("zh-Hant-TW"))
        )
    }

    @Test
    fun theShellSendsTheLanguagesInItsStartMessage() {
        val start = startMessage { listOf("fr-CH", "de-CH") }
        assertEquals(
            JsonArray(listOf(JsonPrimitive("fr-CH"), JsonPrimitive("de-CH"))),
            start["preferredLanguages"]
        )
    }

    @Test
    fun theShellLeavesTheKeyOutWhenThereAreNoLanguages() {
        assertFalse("preferredLanguages" in startMessage { emptyList() })
    }

    private fun startMessage(preferredLanguages: () -> List<String>): JsonObject {
        val engine = PuppetSdkCoreEngine()
        val shell = SdkCoreShell(
            SdkCoreShell.Dependencies(
                loader = FixedSdkCoreLoader(
                    SdkCoreSource("// fake", "0.0.0-test", "", SdkCoreSource.Kind.TEST)
                ),
                makeEngine = { engine },
                storage = InMemorySdkCoreStorage(),
                transport = { _, _ -> },
                presenter = FakeSurveyPresenter(),
                log = LogRecorder()::record,
                preferredLanguages = preferredLanguages
            )
        ).also { shells.add(it) }
        shell.start(APP_URL, loggingEnabled = false)
        // Engine callbacks queue behind whatever runs, so a few barriers in a row, as in SdkCoreShellTest.
        repeat(SETTLE_ROUNDS - 1) { shell.currentState }
        assertEquals(SdkCoreShell.State.READY, shell.currentState)
        return engine.received.first { it["type"] == JsonPrimitive("start") }
    }

    private companion object {
        const val APP_URL = "https://app.formbricks.test"
        const val SETTLE_ROUNDS = 5
    }
}
