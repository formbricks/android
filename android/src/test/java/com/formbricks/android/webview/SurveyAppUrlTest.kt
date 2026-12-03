package com.formbricks.android.webview

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The survey renderer only ever loads from the app URL set up with: SDK Core can't point it elsewhere. */
class SurveyAppUrlTest {
    private fun props(appUrl: String?): JsonObject = buildJsonObject {
        if (appUrl != null) put("appUrl", appUrl)
    }

    @Test
    fun theSetupAppUrlsOriginIsAccepted() {
        val setup = "https://app.formbricks.com"
        assertNull(FragmentSurveyPresenter.appUrlProblem(props(setup), setup))
        assertNull(
            FragmentSurveyPresenter.appUrlProblem(props("HTTPS://App.Formbricks.com:443/"), setup)
        )
    }

    @Test
    fun anotherOriginAMissingOrANonWebAppUrlIsRefused() {
        val setup = "https://app.formbricks.com"
        for (appUrl in listOf(
            "https://evil.test",
            "http://app.formbricks.com",
            "https://app.formbricks.com:8443",
            "javascript:alert(1)",
            "file:///sdcard/surveys.js",
            "not a url",
            null
        )) {
            assertNotNull(appUrl, FragmentSurveyPresenter.appUrlProblem(props(appUrl), setup))
        }
    }

    @Test
    fun withoutASetupAppUrlNothingIsAccepted() {
        assertNotNull(
            FragmentSurveyPresenter.appUrlProblem(props("https://app.formbricks.com"), null)
        )
    }
}
