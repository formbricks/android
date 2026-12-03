package com.formbricks.android.model.user

import com.google.gson.annotations.SerializedName

internal data class UserResponse(@SerializedName("data") val data: UserResponseData)
