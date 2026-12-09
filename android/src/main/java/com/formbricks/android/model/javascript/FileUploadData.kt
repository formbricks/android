package com.formbricks.android.model.javascript

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

internal data class FileUploadData(
    @SerializedName("event") val event: EventType,
    @SerializedName("fileUploadParams") val fileUploadParams: FileUploadParams
) {

    companion object {
        fun from(string: String): FileUploadData =
            Gson().fromJson(string, FileUploadData::class.java)
    }
}

internal data class FileUploadParams(
    @SerializedName("allowedFileExtensions") val allowedFileExtensions: String?,
    @SerializedName("allowMultipleFiles") val allowMultipleFiles: Boolean
) {
    fun allowedExtensionsArray(): Array<String> = allowedFileExtensions?.split(",")?.map {
        it
    }?.toTypedArray() ?: arrayOf()
}
