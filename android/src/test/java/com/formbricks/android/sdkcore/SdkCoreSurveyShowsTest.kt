package com.formbricks.android.sdkcore

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/** The page's events that can arrive after their show ended (ENG-8211). */
class SdkCoreSurveyShowsTest {
    private val presenter = FakeSurveyPresenter()
    private val sent = mutableListOf<JsonObject>()
    private val shows = SdkCoreSurveyShows(presenter, post = { it() }, send = { sent.add(it) })

    private fun showAndClose() {
        shows.show(
            buildJsonObject {
                put("id", "show-1")
                put("props", buildJsonObject { put("appUrl", APP_URL) })
            },
            SdkCoreOrigin.of(APP_URL)
        )
        presenter.send(SurveyShowEvent.Closed)
        sent.clear()
    }

    @Test
    fun aDisplayOrResponseJustAfterTheCloseStillReachesSdkCore() {
        showAndClose()

        // The renderer reports these once the save returns, which can be after the close.
        presenter.send(SurveyShowEvent.DisplayCreated)
        presenter.send(SurveyShowEvent.ResponseCreated("resp-1"))

        assertEquals(
            listOf("survey.displayCreated" to "show-1", "survey.responseCreated" to "show-1"),
            sent.map { it.string("type") to it.string("id") }
        )
        assertEquals("resp-1", sent.last().string("responseId"))
    }

    @Test
    fun aLateEventFromBeforeAResetIsDropped() {
        showAndClose()
        shows.reset()

        presenter.send(SurveyShowEvent.DisplayCreated)
        presenter.send(SurveyShowEvent.ResponseCreated("resp-1"))
        presenter.send(SurveyShowEvent.Finished("resp-1"))

        assertEquals(emptyList<JsonObject>(), sent)
    }

    private companion object {
        const val APP_URL = "https://app.formbricks.test"
    }
}
