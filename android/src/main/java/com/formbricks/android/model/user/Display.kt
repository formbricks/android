package com.formbricks.android.model.user

import com.google.gson.annotations.SerializedName

internal data class Display(
    @SerializedName("surveyId") val surveyId: String,
    @SerializedName("createdAt") val createdAt: String
)
