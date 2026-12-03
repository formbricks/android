package com.formbricks.android.webview

import com.formbricks.android.sdkcore.SurveyShowEvent
import java.util.Collections
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Puts a show into [ActiveSurvey], as the presenter does before [FormbricksFragment.show], and
 * returns what the page reports for it.
 *
 * The props point the page at an address that never answers, so the survey library neither loads
 * nor fails while a test runs, and nothing closes the survey behind the test's back.
 */
internal fun beginShow(showId: String, overlay: SurveyOverlay): MutableList<SurveyShowEvent> {
    val events = Collections.synchronizedList(mutableListOf<SurveyShowEvent>())
    val props = buildJsonObject {
        put("appUrl", NEVER_ANSWERS)
        put("workspaceId", "test-workspace")
        put("overlay", overlay.value)
        put("survey", buildJsonObject { put("id", showId) })
    }
    ActiveSurvey.begin(showId, props) { events.add(it) }
    return events
}

/** A reserved TEST-NET-1 address: connections to it hang instead of failing. */
private const val NEVER_ANSWERS = "https://192.0.2.1"
