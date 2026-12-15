package com.formbricks.android.webview

import com.formbricks.android.sdkcore.SurveyShowEvent
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class ActiveSurveyTest {
    private val events = mutableListOf<Pair<String, SurveyShowEvent>>()

    private fun begin(id: String) {
        ActiveSurvey.begin(id, JsonObject(emptyMap())) { events.add(id to it) }
    }

    @After
    fun tearDown() {
        ActiveSurvey.end()
    }

    @Test
    fun aFinishedThatArrivesAfterTheShowEndedStillReachesTheShell() {
        begin("show-1")
        ActiveSurvey.end()

        ActiveSurvey.report("show-1", SurveyShowEvent.Finished("response-1"))

        assertEquals(listOf("show-1" to SurveyShowEvent.Finished("response-1")), events)
    }

    @Test
    fun aDisplayOrResponseThatArrivesAfterTheShowEndedStillReachesTheShell() {
        begin("show-1")
        ActiveSurvey.end()

        ActiveSurvey.report("show-1", SurveyShowEvent.DisplayCreated)
        ActiveSurvey.report("show-1", SurveyShowEvent.ResponseCreated("response-1"))

        assertEquals(
            listOf(
                "show-1" to SurveyShowEvent.DisplayCreated,
                "show-1" to SurveyShowEvent.ResponseCreated("response-1")
            ),
            events
        )
    }

    @Test
    fun anEndedShowDoesNotEndAgainAndOtherShowsReportNothing() {
        begin("show-1")
        ActiveSurvey.end()

        ActiveSurvey.report("show-1", SurveyShowEvent.Closed)
        ActiveSurvey.report("show-1", SurveyShowEvent.Failed("late"))
        ActiveSurvey.report("show-2", SurveyShowEvent.ResponseCreated("response-2"))
        ActiveSurvey.report("show-2", SurveyShowEvent.Finished("response-2"))

        assertEquals(emptyList<Pair<String, SurveyShowEvent>>(), events)
    }
}
