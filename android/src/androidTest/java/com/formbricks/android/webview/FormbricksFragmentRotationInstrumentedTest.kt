package com.formbricks.android.webview

import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.formbricks.android.sdkcore.SurveyShowEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A rotation recreates the host, and the FragmentManager then rebuilds [FormbricksFragment] (and
 * its ViewModel) by reflection from the class name. Both classes are internal, so this checks they
 * can still be built that way.
 *
 * The props stay in [ActiveSurvey], not in the arguments, and a recreation is not the end of the
 * show: only a fragment that goes for good reports it closed.
 */
@RunWith(AndroidJUnit4::class)
class FormbricksFragmentRotationInstrumentedTest {

    @After
    fun tearDown() {
        ActiveSurvey.end()
    }

    private fun surveysIn(activity: FragmentActivity) =
        activity.supportFragmentManager.fragments.filterIsInstance<FormbricksFragment>()

    @Test
    fun anOpenSurveyIsRebuiltWhenTheHostIsRecreated() {
        ActivityScenario.launch(FragmentActivity::class.java).use { scenario ->
            lateinit var before: FormbricksFragment
            val events = beginShow("show-one", SurveyOverlay.LIGHT)
            scenario.onActivity { activity ->
                FormbricksFragment.show(
                    activity.supportFragmentManager,
                    "show-one",
                    SurveyOverlay.LIGHT
                )
                before = surveysIn(activity).single()
            }

            scenario.recreate()

            scenario.onActivity { activity ->
                val after = surveysIn(activity).single()
                assertNotSame("the survey is a new instance", before, after)
                assertEquals("show-one", after.requireArguments().getString("show_id"))
                assertEquals(
                    "only the show id is in the arguments",
                    2,
                    after.requireArguments().size()
                )
            }
            assertEquals(
                "a recreation does not end the show",
                emptyList<SurveyShowEvent>(),
                events.toList()
            )
        }
    }

    @Test
    fun aSurveyThatGoesWithItsHostEndsItsShowOnce() {
        val events = beginShow("show-one", SurveyOverlay.NONE)
        ActivityScenario.launch(FragmentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                FormbricksFragment.show(
                    activity.supportFragmentManager,
                    "show-one",
                    SurveyOverlay.NONE
                )
            }
        }
        // The host finished: the survey went with it, so SDK Core must hear that the show ended.
        assertEquals(listOf<SurveyShowEvent>(SurveyShowEvent.Closed), events.toList())
    }
}
