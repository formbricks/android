package com.formbricks.android.sdkcore

import com.formbricks.android.api.error.FormbricksAPIError
import com.formbricks.android.model.error.SDKError

/**
 * SDK Core's command error codes, mapped onto the error types the SDK already had. No new type or
 * case is added (spec section 7); the SDK logs the result, as it logged these errors before.
 */
internal object SdkCoreErrorMapping {
    fun error(code: String, message: String): RuntimeException = when (code) {
        SdkCoreCommandResult.NOT_SETUP, SdkCoreCommandResult.DROPPED -> SDKError.sdkIsNotInitialized

        // A request failed or the server refused it. The old SDK surfaced the server's
        // {code, message} as a FormbricksAPIError; SDK Core's code and message take their place.
        "network_error", "forbidden" -> FormbricksAPIError(code = code, messageText = message)

        // "invalid_input", "unsupported", or a code a newer SDK Core added.
        else -> SDKError.somethingWentWrongError
    }
}
