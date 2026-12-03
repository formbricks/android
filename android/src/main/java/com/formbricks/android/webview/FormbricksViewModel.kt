package com.formbricks.android.webview

import android.util.Base64
import android.webkit.WebView
import androidx.databinding.BindingAdapter
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.formbricks.android.sdkcore.SdkCoreBootstrap
import com.formbricks.android.sdkcore.string
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A view model for the Formbricks WebView.
 * It generates the HTML string with the necessary data to render the survey: SDK Core's
 * `survey.show` props, passed to the renderer unchanged apart from the fields a shell may add
 * (see [rendererProps]).
 */
internal class FormbricksViewModel : ViewModel() {
    public var html: MutableLiveData<String> = MutableLiveData<String>()

    /**
     * The HTML template to render the Formbricks WebView.
     */
    private val htmlTemplate = """
 <!doctype html>
        <html>
            <meta name="viewport" content="initial-scale=1.0, maximum-scale=1.0">

            <head>
                <title>Formbricks WebView Survey</title>
            </head>

            <body style="overflow: hidden; height: 100vh; display: flex; flex-direction: column; justify-content: flex-end;">
                <div id="formbricks-android" style="width: 100%;"></div>
            </body>

            <script type="text/javascript">
                // {{WEBVIEW_DATA}} is a base64-encoded JSON string (see loadHtml). Decoding
                // it here means the survey payload is never parsed as JS source, so survey
                // content cannot break out of a string literal and execute as code.
                const json = new TextDecoder().decode(Uint8Array.from(atob("{{WEBVIEW_DATA}}"), c => c.charCodeAt(0)));

                function onClose() {
                    FormbricksJavascript.message(JSON.stringify({ event: "onClose" }));
                };

                function onDisplayCreated() {
                    FormbricksJavascript.message(JSON.stringify({ event: "onDisplayCreated" }));
                };

                // Newer renderers pass the server's response id; older ones pass nothing.
                function onResponseCreated(responseId) {
                    FormbricksJavascript.message(JSON.stringify({ event: "onResponseCreated", responseId: typeof responseId === "string" ? responseId : undefined }));
                };

                // Fires once the finished response has been accepted by the backend — the
                // surveys library gates this on `isResponseSendingFinished`, and we supply
                // `getSetIsResponseSendingFinished` below, so it starts out false.
                function onFinished(responseId) {
                    FormbricksJavascript.message(JSON.stringify({ event: "onFinished", responseId: typeof responseId === "string" ? responseId : undefined }));
                };

                // Where the survey card is. The native side cannot work this out for itself —
                // CSS decides it inside the page — and it needs it to pass touches outside the
                // card through to the host app. `rect` is null when no card is on screen.
                //
                // Only the renderer shipped with Formbricks 6.0+ calls this. Against an older
                // self-hosted server it never fires, and the native side keeps its previous
                // behaviour of taking every touch.
                function onCardRectChange(rect) {
                    FormbricksJavascript.message(JSON.stringify({ event: "onCardRectChange", rect: rect }));
                };

                let setResponseFinished = null;
                function getSetIsResponseSendingFinished(callback) {
                    setResponseFinished = callback;
                }

                function loadSurvey() {
                    const options = JSON.parse(json);
                    const surveyProps = {
                        ...options,
                        getSetIsResponseSendingFinished,
                        onDisplayCreated,
                        onResponseCreated,
                        onFinished,
                        onClose,
                        onCardRectChange,
                    };

                    window.formbricksSurveys.renderSurvey(surveyProps);
                    FormbricksJavascript.message(JSON.stringify({ event: "onSurveyRendered" }));
                };

              function attachFilePickerOverride() {
                const inputs = document.querySelectorAll('input[type="file"]');
                  inputs.forEach(input => {
                    if (!input.getAttribute('data-file-picker-overridden')) {
                      input.setAttribute('data-file-picker-overridden', 'true');

                      const allowedFileExtensions = input.getAttribute('data-accept-extensions');
                      const allowMultipleFiles = input.getAttribute('data-accept-multiple');

                      input.addEventListener('click', function (e) {
                        e.preventDefault();
                        FormbricksJavascript.message(JSON.stringify({
                          event: "onFilePick",
                          fileUploadParams: {
                            allowedFileExtensions: allowedFileExtensions,
                            allowMultipleFiles: allowMultipleFiles === "true",
                          }
                        }));
                      });
                    }
                  });
                };

              attachFilePickerOverride();

              const observer = new MutationObserver(function (mutations) {
                attachFilePickerOverride();
              });

              observer.observe(document.body, { childList: true, subtree: true });
                const script = document.createElement("script");
                script.src = {{SURVEY_SCRIPT_URL}};
                script.async = true;
                script.onload = () => loadSurvey();
                script.onerror = (error) => {
                    FormbricksJavascript.message(JSON.stringify({ event: "onSurveyLibraryLoadError" }));
                    console.error("Failed to load Formbricks Surveys library:", error);
                };
                document.head.appendChild(script);
            </script>
        </html>
"""

    /**
     * Builds the survey page from SDK Core's [props]. [appearance] is what it opens with ("light"
     * or "dark"); it is part of the page, so a change while the survey is open goes through
     * `evaluateJavascript` instead of loading again, which would lose the respondent's answers.
     */
    public fun loadHtml(props: JsonObject, appearance: String = "light") {
        val json = rendererProps(props, appearance).toString()
        // Base64-encode the payload before embedding it in the HTML. Base64 output is
        // limited to [A-Za-z0-9+/=], so survey content can no longer contain characters
        // (backticks, `${...}`, quotes, "</script>") that would break out of the
        // surrounding JS string and execute. The WebView decodes it back to JSON.
        val encoded = Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val appUrl = props.string("appUrl").orEmpty()
        val htmlString = htmlTemplate
            .replace("{{WEBVIEW_DATA}}", encoded)
            .replace("{{SURVEY_SCRIPT_URL}}", SdkCoreBootstrap.quote("$appUrl/js/surveys.umd.cjs"))
        html.postValue(htmlString)
    }

    public companion object {
        /**
         * SDK Core's props plus what this shell adds (a shell may add fields, never change one,
         * except `appearance`): the renderer takes only `light` or `dark`, so `system` is resolved
         * here against the app's theme. `isWebEnvironment` and `environmentId` keep the renderer
         * an older self-hosted server serves working.
         */
        public fun rendererProps(props: JsonObject, appearance: String): JsonObject {
            val result = props.toMutableMap()
            result["appearance"] = JsonPrimitive(appearance)
            result["isWebEnvironment"] = JsonPrimitive(false)
            if ("environmentId" !in
                result
            ) {
                props["workspaceId"]?.let { result["environmentId"] = it }
            }
            return JsonObject(result)
        }
    }
}

@BindingAdapter("htmlText")
internal fun WebView.setHtmlText(htmlString: String?) {
    // loadDataWithBaseURL (null base URL) loads the document verbatim, without the
    // URL-decoding that loadData applies to its data: URL. That keeps the base64-encoded
    // survey payload (which may contain +, / and =) intact. Mirrors iOS's baseURL: nil.
    loadDataWithBaseURL(null, htmlString ?: "", "text/html", "UTF-8", null)
}
