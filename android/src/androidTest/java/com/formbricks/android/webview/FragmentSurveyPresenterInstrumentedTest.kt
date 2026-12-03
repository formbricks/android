package com.formbricks.android.webview

import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.formbricks.android.sdkcore.SurveyShowEvent
import com.formbricks.android.sdkcore.waitUntil
import java.util.Collections
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Whatever keeps a survey off the screen ends its show as failed, so SDK Core never waits for a
 * survey that is not there, and never crashes the host.
 */
@RunWith(AndroidJUnit4::class)
class FragmentSurveyPresenterInstrumentedTest {
    private val events = Collections.synchronizedList(mutableListOf<SurveyShowEvent>())
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @After
    fun tearDown() {
        instrumentation.runOnMainSync { ActiveSurvey.end() }
    }

    private fun props(appUrl: String = APP_URL): JsonObject = buildJsonObject {
        put("appUrl", appUrl)
        put("workspaceId", "test-workspace")
        put("overlay", SurveyOverlay.NONE.value)
        put("survey", buildJsonObject { put("id", "survey-1") })
    }

    private fun present(manager: FragmentManager?, props: JsonObject = props()) {
        FragmentSurveyPresenter(fragmentManager = { manager }, appUrl = { APP_URL })
            .present("show-1", props) { events.add(it) }
    }

    private fun failure(): String {
        waitUntil("the show fails") { events.isNotEmpty() }
        val event = events.single()
        assertTrue("$event", event is SurveyShowEvent.Failed)
        return (event as SurveyShowEvent.Failed).reason
    }

    private fun surveysIn(scenario: ActivityScenario<FragmentActivity>): Int {
        var count = 0
        scenario.onActivity { activity ->
            count = activity.supportFragmentManager.fragments.count { it is FormbricksFragment }
        }
        return count
    }

    private fun managerOf(scenario: ActivityScenario<FragmentActivity>): FragmentManager {
        lateinit var manager: FragmentManager
        scenario.onActivity { manager = it.supportFragmentManager }
        return manager
    }

    @Test
    fun aSurveyShowsInTheHostsFragmentManager() {
        ActivityScenario.launch(FragmentActivity::class.java).use { scenario ->
            present(managerOf(scenario))
            waitUntil("the survey is shown") { surveysIn(scenario) == 1 }
            assertEquals(emptyList<SurveyShowEvent>(), events.toList())
        }
    }

    @Test
    fun aSurveyFromAnotherOriginNeverShows() {
        ActivityScenario.launch(FragmentActivity::class.java).use { scenario ->
            present(managerOf(scenario), props(appUrl = "https://evil.formbricks.test"))
            assertTrue(failure().contains("appUrl"))
            assertEquals(0, surveysIn(scenario))
        }
    }

    @Test
    fun withoutAFragmentManagerTheShowFails() {
        present(null)
        assertTrue(failure().contains("not set"))
    }

    @Test
    fun aFragmentManagerOfADestroyedActivityFailsTheShow() {
        val scenario = ActivityScenario.launch(FragmentActivity::class.java)
        val manager = managerOf(scenario)
        scenario.close()
        present(manager)
        assertTrue(failure().contains("destroyed"))
    }

    @Test
    fun aHostThatSavedItsStateFailsTheShow() {
        ActivityScenario.launch(FragmentActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.CREATED)
            present(managerOf(scenario))
            assertTrue(failure().contains("saved its state"))
        }
    }

    /** A manager not attached to a host yet: the commit throws, and the show fails instead. */
    @Test
    fun aCommitThatThrowsFailsTheShowWithoutCrashing() {
        lateinit var manager: FragmentManager
        instrumentation.runOnMainSync { manager = FragmentActivity().supportFragmentManager }
        present(manager)
        assertTrue(failure().contains("could not be shown"))
    }

    private companion object {
        /** A reserved TEST-NET-1 address: the renderer neither loads nor fails while a test runs. */
        const val APP_URL = "https://192.0.2.1"
    }
}
