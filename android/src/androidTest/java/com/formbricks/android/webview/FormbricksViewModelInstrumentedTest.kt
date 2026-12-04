package com.formbricks.android.webview

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The survey page renders SDK Core's `survey.show` props: unchanged, apart from the fields a shell
 * may add. Which survey, its overlay, placement and styling are SDK Core's decisions now, so they
 * are not tested here.
 */
@RunWith(AndroidJUnit4::class)
class FormbricksViewModelInstrumentedTest {
    private val props = buildJsonObject {
        put(
            "survey",
            buildJsonObject {
                put("id", "s1")
                put("name", "quote \" and </script>")
            }
        )
        put("appUrl", "https://app.formbricks.test")
        put("workspaceId", "ws123")
        put("contactId", "contact123")
        put("overlay", "dark")
        put("clickOutside", true)
        put("appearance", "system")
        put("hiddenFieldsRecord", buildJsonObject { put("plan", "pro") })
    }

    @Test
    fun sdkCoresPropsReachTheRendererUnchangedPlusTheShellsFields() {
        val rendered = FormbricksViewModel.rendererProps(props, appearance = "dark")

        for ((key, value) in props) {
            if (key != "appearance") assertEquals(key, value, rendered[key])
        }
        assertEquals(
            "system resolves to what the app shows",
            JsonPrimitive("dark"),
            rendered["appearance"]
        )
        assertEquals(JsonPrimitive(false), rendered["isWebEnvironment"])
        assertEquals(
            "older renderers read environmentId",
            JsonPrimitive("ws123"),
            rendered["environmentId"]
        )
    }

    @Test
    fun anEnvironmentIdSdkCoreSentIsKept() {
        val withEnvironment = JsonObject(props + ("environmentId" to JsonPrimitive("env-1")))
        assertEquals(
            JsonPrimitive("env-1"),
            FormbricksViewModel.rendererProps(withEnvironment, "light")["environmentId"]
        )
    }

    @Test
    fun thePageCarriesThePropsAsBase64AndLoadsTheRendererFromTheAppUrl() {
        val viewModel = FormbricksViewModel()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            viewModel.loadHtml(props, appearance = "light")
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val html = viewModel.html.value.orEmpty()

        val encoded = Regex("atob\\(\"([A-Za-z0-9+/=]+)\"\\)").find(html)?.groupValues?.get(1)
        val decoded = Json.parseToJsonElement(
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        )
        assertEquals(FormbricksViewModel.rendererProps(props, "light"), decoded)
        assertTrue(
            html.contains("script.src = \"https://app.formbricks.test/js/surveys.umd.cjs\";")
        )
    }

    @Test
    fun thePagePassesTheResponseIdOnAndSaysRenderedOnlyAfterRenderSurvey() {
        // The fragment holds appearance changes until this message, so it must follow renderSurvey.
        val html = FormbricksViewModel::class.java.getDeclaredField("htmlTemplate")
            .apply { isAccessible = true }
            .get(FormbricksViewModel()) as String
        val render = html.indexOf("window.formbricksSurveys.renderSurvey(surveyProps);")
        val rendered = html.indexOf(
            """FormbricksJavascript.message(JSON.stringify({ event: "onSurveyRendered" }));"""
        )
        assertTrue("renderSurvey call missing", render >= 0)
        assertTrue("onSurveyRendered must be posted after renderSurvey", rendered > render)
        assertTrue(html.contains("function onResponseCreated(responseId)"))
        assertTrue(html.contains("function onFinished(responseId)"))
    }
}
