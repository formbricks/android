package com.formbricks.android.webview

import android.annotation.SuppressLint
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.formbricks.android.model.javascript.FileUploadData
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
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

    private class RecordingCallback : WebAppInterface.WebAppCallback {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val closed = CountDownLatch(1)

        override fun onDisplayCreated() {
            events.add("display")
        }

        override fun onResponseCreated(responseId: String?) {
            events.add("response $responseId")
        }

        override fun onFinished(responseId: String?) {
            events.add("finished $responseId")
        }

        override fun onClose() {
            events.add("close")
            closed.countDown()
        }

        override fun onFilePick(data: FileUploadData) = Unit

        override fun onSurveyLibraryLoadError() = Unit
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Test
    fun aSurveyThatOpensAnswersAndClosesReachesTheSdkThroughTheBridge() {
        val callback = RecordingCallback()
        // The same messages, in the same order, as a survey that is shown, answered and closed.
        val html = """
            <script>
              ["onDisplayCreated", "onResponseCreated", "onFinished", "onClose"].forEach(function (event) {
                var withId = event === "onResponseCreated" || event === "onFinished";
                ${WebAppInterface.INTERFACE_NAME}.message(
                  JSON.stringify({ event: event, responseId: withId ? "resp-1" : undefined })
                );
              });
            </script>
        """.trimIndent()

        lateinit var webView: WebView
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                webView = WebView(activity)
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

            try {
                assertTrue(
                    "the survey's close never reached the SDK",
                    callback.closed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                )
            } finally {
                // A WebView left alive without a renderer-crash handler would take the test
                // process down when a later test kills the shared renderer.
                scenario.onActivity { webView.destroy() }
            }
        }

        assertEquals(
            listOf("display", "response resp-1", "finished resp-1", "close"),
            callback.events.toList()
        )
    }

    private companion object {
        const val TIMEOUT_SECONDS = 20L
    }
}
