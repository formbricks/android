package com.formbricks.android.webview

import android.annotation.SuppressLint
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The survey's JavaScript must reach [WebAppInterface.message] through a real WebView.
 *
 * [WebAppInterface] is internal, and Kotlin renames internal members in bytecode. The WebView looks
 * the method up by its plain name, so this breaks if `message` ever stops being public.
 */
@RunWith(AndroidJUnit4::class)
class JavascriptBridgeInstrumentedTest {

    @SuppressLint("SetJavaScriptEnabled")
    @Test
    fun aSurveyThatOpensAnswersAndClosesReachesTheSdkThroughTheBridge() {
        val callback = WebAppInterfaceInstrumentedTest.FakeCallback()
        // The same messages, in the same order, as a survey that is shown, answered and closed.
        val html = """
            <script>
              ["onDisplayCreated", "onResponseCreated", "onFinished", "onClose"].forEach(function (event) {
                ${WebAppInterface.INTERFACE_NAME}.message(JSON.stringify({ event: event }));
              });
            </script>
        """.trimIndent()

        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val webView = WebView(activity)
                activity.setContentView(webView)
                webView.settings.javaScriptEnabled = true
                webView.addJavascriptInterface(
                    WebAppInterface(callback),
                    WebAppInterface.INTERFACE_NAME
                )
                webView.loadDataWithBaseURL(
                    "https://test.formbricks.com",
                    html,
                    "text/html",
                    "utf-8",
                    null
                )
            }

            assertTrue(
                "the survey's close never reached the SDK",
                callback.closeSignal.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            )
        }

        assertTrue("onDisplayCreated never reached the SDK", callback.displayCreated)
        assertTrue("onResponseCreated never reached the SDK", callback.responseCreated)
        assertTrue("onFinished never reached the SDK", callback.finished)
    }

    private companion object {
        const val TIMEOUT_SECONDS = 20L
    }
}
