package com.formbricks.android.model.error

import androidx.annotation.Keep

@Keep
internal object SDKError {
    // Errors related to SDK initialization and configuration
    public val sdkIsNotInitialized: RuntimeException =
        RuntimeException("Formbricks SDK is not initialized")
    public val sdkIsAlreadyInitialized: RuntimeException =
        RuntimeException("Formbricks SDK is already initialized")
    public val fragmentManagerIsNotSet: RuntimeException =
        RuntimeException("The fragment manager is not set.")
    public val fragmentManagerIsDestroyed: RuntimeException = RuntimeException(
        "The fragment manager belongs to a destroyed Activity, so the survey cannot be " +
            "shown. Call Formbricks.setFragmentManager(supportFragmentManager) from the " +
            "Activity that is currently on screen."
    )

    // Errors related to network and connectivity
    public val connectionIsNotAvailable: RuntimeException =
        RuntimeException("There is no connection.")
    public val unableToLoadFormbicksJs: RuntimeException =
        RuntimeException("Unable to load Formbricks Javascript package.")

    public val somethingWentWrongError: RuntimeException =
        RuntimeException("Something went wrong. Please try again later")
}
