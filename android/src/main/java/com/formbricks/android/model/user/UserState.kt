package com.formbricks.android.model.user

import com.google.gson.annotations.SerializedName

internal data class UserState(
    @SerializedName("data") val data: UserStateData,
    @SerializedName("expiresAt") val expiresAt: String?
)
