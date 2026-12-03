package com.formbricks.android.model.workspace

import com.google.gson.annotations.SerializedName
import kotlinx.serialization.Serializable

@Serializable
internal data class Styling(
    @SerializedName("roundness") val roundness: Double? = null,
    @SerializedName("allowStyleOverwrite") val allowStyleOverwrite: Boolean? = null
)
