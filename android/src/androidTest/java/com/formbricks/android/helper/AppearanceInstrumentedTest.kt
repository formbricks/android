package com.formbricks.android.helper

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.formbricks.android.Formbricks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppearanceInstrumentedTest {
    private val night = Configuration.UI_MODE_NIGHT_YES
    private val day = Configuration.UI_MODE_NIGHT_NO

    @Before
    @After
    fun reset() {
        Appearance.reset()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    /** A context whose configuration says [nightFlag], like the Activity after the WebView reset. */
    private fun contextWithNight(nightFlag: Int): Context {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightFlag
        }
        return base.createConfigurationContext(config)
    }

    @Test
    fun defaultsToLightWhateverTheAppTheme() {
        assertEquals(FormbricksAppearance.LIGHT, Appearance.current)
        assertEquals("light", Appearance.resolve(night))
    }

    @Test
    fun lightAndDarkWinOverTheAppTheme() {
        Appearance.set(FormbricksAppearance.LIGHT)
        assertEquals("light", Appearance.resolve(night))
        Appearance.set(FormbricksAppearance.DARK)
        assertEquals("dark", Appearance.resolve(day))
    }

    @Test
    fun systemFollowsTheAppNightModeAndNeverResolvesToSystem() {
        Appearance.set(FormbricksAppearance.SYSTEM)
        assertEquals("dark", Appearance.resolve(night or 0x01))
        assertEquals("light", Appearance.resolve(day or 0x01))
        assertEquals("light", Appearance.resolve(0))
    }

    @Test
    fun systemResolvesFromAContextConfiguration() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Appearance.set(FormbricksAppearance.SYSTEM)
        val expected = if (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        ) {
            "dark"
        } else {
            "light"
        }
        assertEquals(expected, Appearance.resolve(context))
    }

    @Test
    fun systemPrefersAppCompatsForcedNightModeOverTheConfiguration() {
        Appearance.set(FormbricksAppearance.SYSTEM)
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        assertEquals("dark", Appearance.resolve(contextWithNight(day)))
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        assertEquals("light", Appearance.resolve(contextWithNight(night)))
    }

    @Test
    fun systemFallsBackToTheConfigurationWhenAppCompatFollowsTheSystem() {
        Appearance.set(FormbricksAppearance.SYSTEM)
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        assertEquals("dark", Appearance.resolve(contextWithNight(night)))
        assertEquals("light", Appearance.resolve(contextWithNight(day)))
    }

    @Test
    fun forcedLightAndDarkIgnoreAppCompat() {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        assertEquals("light", Appearance.resolve(contextWithNight(day), FormbricksAppearance.LIGHT))
    }

    @Test
    fun publicApiWorksBeforeSetupFromEnumOrString() {
        Formbricks.setAppearance(FormbricksAppearance.DARK)
        assertEquals(FormbricksAppearance.DARK, Appearance.current)
        Formbricks.setAppearance("system")
        assertEquals(FormbricksAppearance.SYSTEM, Appearance.current)
    }

    @Test
    fun anUnknownStringFallsBackToLight() {
        Appearance.set("dark")
        Appearance.set("sepia")
        assertEquals(FormbricksAppearance.LIGHT, Appearance.current)
        assertNull(FormbricksAppearance.from(null))
        assertEquals(FormbricksAppearance.DARK, FormbricksAppearance.from(" Dark "))
    }

    @Test
    fun configBuilderCarriesTheAppearance() {
        val withIt = FormbricksConfig.Builder("https://app.formbricks.com", "ws")
            .setAppearance(FormbricksAppearance.DARK)
            .build()
        assertEquals(FormbricksAppearance.DARK, withIt.appearance)
        assertNull(FormbricksConfig.Builder("https://app.formbricks.com", "ws").build().appearance)
    }

    @Test
    fun listenersHearChangesUntilRemoved() {
        var calls = 0
        val listener = {
            calls++
            Unit
        }
        Appearance.addListener(listener)
        Appearance.set(FormbricksAppearance.DARK)
        assertEquals(1, calls)
        Appearance.removeListener(listener)
        Appearance.set(FormbricksAppearance.LIGHT)
        assertEquals(1, calls)
    }

    @Test
    fun switchScriptToleratesAnOlderRenderer() {
        assertEquals(
            "window.formbricksSurveys?.setAppearance?.('dark');",
            Appearance.switchScript("dark")
        )
    }
}
