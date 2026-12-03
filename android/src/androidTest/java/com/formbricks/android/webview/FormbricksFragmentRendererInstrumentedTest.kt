package com.formbricks.android.webview

import android.os.Build
import android.webkit.WebView
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.formbricks.android.R
import com.formbricks.android.sdkcore.SurveyShowEvent
import com.formbricks.android.sdkcore.waitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app's WebViews share one renderer, so it can die under an open survey (a crash, the
 * memory killer, or SDK Core's own WebView taking it down). The survey ends as failed and the
 * host app carries on.
 */
@RunWith(AndroidJUnit4::class)
class FormbricksFragmentRendererInstrumentedTest {
    @Before
    fun setUp() {
        // Before API 26 Android has no hook for this, and a renderer crash ends the app regardless.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
    }

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { ActiveSurvey.end() }
    }

    private fun surveysIn(activity: FragmentActivity) =
        activity.supportFragmentManager.fragments.filterIsInstance<FormbricksFragment>()

    private fun aDeadRendererEndsTheSurvey(overlay: SurveyOverlay) {
        val events = beginShow("show-one", overlay)
        ActivityScenario.launch(FragmentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                FormbricksFragment.show(activity.supportFragmentManager, "show-one", overlay)
                val survey = surveysIn(activity).single()
                survey.requireView().findViewById<WebView>(R.id.formbricks_webview)
                    .loadUrl("chrome://crash")
            }

            waitUntil("the show ends", timeoutMs = 30_000) { events.isNotEmpty() }
            scenario.onActivity { activity ->
                activity.supportFragmentManager.executePendingTransactions()
                assertTrue("the survey is closed", surveysIn(activity).isEmpty())
                assertFalse("the host carries on", activity.isFinishing)
            }
        }
        val ended = events.single()
        assertTrue("$ended", ended is SurveyShowEvent.Failed)
        assertEquals(
            "the survey's WebView renderer crashed",
            (ended as SurveyShowEvent.Failed).reason
        )
    }

    @Test
    fun aSurveyWithoutAnOverlayWhoseRendererDiesEndsAsFailed() =
        aDeadRendererEndsTheSurvey(SurveyOverlay.NONE)

    @Test
    fun aSurveyBehindADialogWhoseRendererDiesEndsAsFailed() =
        aDeadRendererEndsTheSurvey(SurveyOverlay.LIGHT)
}
