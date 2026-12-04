package com.formbricks.android.model.javascript

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

internal data class JsMessageData(
    @SerializedName("event") val event: EventType,
    /** Set by `onResponseCreated` and `onFinished` when the renderer passes the response's id. */
    @SerializedName("responseId") val responseId: String? = null
) {
    public companion object {
        public fun from(string: String): JsMessageData = try {
            Gson().fromJson(string, JsMessageData::class.java)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid JSON format: ${e.message}", e)
        }
    }
}
