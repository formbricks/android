package com.formbricks.android.webview

import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.formbricks.android.Formbricks
import com.formbricks.android.manager.SurveyManager
import com.formbricks.android.model.workspace.WorkspaceDataHolder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A rotation recreates the host, and the FragmentManager then rebuilds [FormbricksFragment] (and
 * its ViewModel) by reflection from the class name. Both classes are internal, so this checks they
 * can still be built that way.
 *
 * No workspace is stored, so the WebView never loads the survey library and nothing closes the
 * survey while the host is recreated.
 */
@RunWith(AndroidJUnit4::class)
class FormbricksFragmentRotationInstrumentedTest {

    private var workspaceBefore: WorkspaceDataHolder? = null

    @Before
    fun setUp() {
        Formbricks.applicationContext =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        Formbricks.appUrl = "https://test.formbricks.com"
        Formbricks.workspaceId = "test-workspace"
        workspaceBefore = SurveyManager.workspaceDataHolder
        SurveyManager.workspaceDataHolder = null
    }

    @After
    fun tearDown() {
        SurveyManager.workspaceDataHolder = workspaceBefore
    }

    private fun surveysIn(activity: FragmentActivity) =
        activity.supportFragmentManager.fragments.filterIsInstance<FormbricksFragment>()

    @Test
    fun anOpenSurveyIsRebuiltWhenTheHostIsRecreated() {
        ActivityScenario.launch(FragmentActivity::class.java).use { scenario ->
            lateinit var before: FormbricksFragment
            scenario.onActivity { activity ->
                FormbricksFragment.show(activity.supportFragmentManager, "survey-one")
                before = surveysIn(activity).single()
            }

            scenario.recreate()

            scenario.onActivity { activity ->
                val after = surveysIn(activity).single()
                assertNotSame("the survey is a new instance", before, after)
                assertEquals("survey-one", after.requireArguments().getString("survey_id"))
            }
        }
    }
}
