package com.formbricks.android.model.upload

import com.google.gson.annotations.SerializedName

internal data class SigningData(
    @SerializedName("signature") val signature: String,
    @SerializedName("timestamp") val timestamp: Long,
    @SerializedName("uuid") val uuid: String
)
