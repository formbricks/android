package com.formbricks.android.webview

/**
 * The backdrop behind a survey, from SDK Core's `props.overlay`. It decides how the survey is
 * shown: a backdrop blocks the app, so it is a dialog; `none` lets touches outside the card through.
 */
internal enum class SurveyOverlay(val value: String) {
    NONE("none"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        /** An unknown or missing value is [NONE], the renderer's own default. */
        fun from(value: String?): SurveyOverlay = entries.firstOrNull { it.value == value } ?: NONE
    }
}
