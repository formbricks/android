package com.formbricks.android.webview

import android.webkit.JavascriptInterface
import com.formbricks.android.logger.Logger
import com.formbricks.android.model.javascript.CardRect
import com.formbricks.android.model.javascript.CardRectData
import com.formbricks.android.model.javascript.EventType
import com.formbricks.android.model.javascript.FileUploadData
import com.formbricks.android.model.javascript.JsMessageData
import com.google.gson.JsonParseException
import java.lang.RuntimeException

internal class WebAppInterface(private val callback: WebAppCallback?) {

    interface WebAppCallback {
        fun onClose()
        fun onDisplayCreated()

        /** [responseId] is the server's id; renderers before Formbricks 6.3 send none. */
        fun onResponseCreated(responseId: String?)
        fun onFinished(responseId: String?)
        fun onFilePick(data: FileUploadData)
        fun onSurveyLibraryLoadError()

        /** The survey card moved, resized, or left the screen ([rect] null). */
        fun onCardRectChange(rect: CardRect?)
        fun onSurveyRendered()
    }

    /**
     * Javascript interface to get messages from the WebView's embedded JS
     */
    @JavascriptInterface
    public fun message(data: String) {
        Logger.d(data)

        try {
            val jsMessage = JsMessageData.from(data)
            when (jsMessage.event) {
                EventType.ON_CLOSE -> callback?.onClose()

                EventType.ON_DISPLAY_CREATED -> callback?.onDisplayCreated()

                EventType.ON_RESPONSE_CREATED -> callback?.onResponseCreated(jsMessage.responseId)

                EventType.ON_FINISHED -> callback?.onFinished(jsMessage.responseId)

                EventType.ON_FILE_PICK -> {
                    callback?.onFilePick(FileUploadData.from(data))
                }

                EventType.ON_SURVEY_LIBRARY_LOAD_ERROR -> {
                    callback?.onSurveyLibraryLoadError()
                }

                EventType.ON_CARD_RECT_CHANGE -> {
                    callback?.onCardRectChange(CardRectData.from(data).rect)
                }

                EventType.ON_SURVEY_RENDERED -> callback?.onSurveyRendered()
            }
        } catch (e: Exception) {
            Logger.e(RuntimeException(e.message))
        } catch (e: JsonParseException) {
            Logger.e(RuntimeException("Failed to parse JSON message: $data"))
        } catch (e: IllegalArgumentException) {
            Logger.e(RuntimeException("Invalid message format: $data"))
        } catch (e: Exception) {
            Logger.e(RuntimeException("Unexpected error processing message: $data"))
        }
    }

    companion object {
        const val INTERFACE_NAME: String = "FormbricksJavascript"
    }
}
