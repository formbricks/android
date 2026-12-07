package com.formbricks.android.logger

import android.util.Log
import com.formbricks.android.Formbricks

internal object Logger {
    private const val TAG = "FormbricksSDK"

    fun d(message: String) {
        if (Formbricks.loggingEnabled) {
            Log.d(TAG, message)
        }
    }

    fun i(message: String) {
        if (Formbricks.loggingEnabled) {
            Log.i(TAG, message)
        }
    }

    fun e(exception: RuntimeException) {
        if (Formbricks.loggingEnabled) {
            Log.e(TAG, exception.localizedMessage, exception)
        }
    }

    fun e(message: String) {
        if (Formbricks.loggingEnabled) {
            Log.e(TAG, message)
        }
    }

    fun w(message: String? = "Warning", exception: RuntimeException? = null) {
        if (Formbricks.loggingEnabled) {
            Log.w(TAG, message, exception)
        }
    }
}
