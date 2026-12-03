package com.formbricks.android.model.workspace

import com.google.gson.annotations.SerializedName
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class SurveyLanguage(
    @SerializedName("enabled") val enabled: Boolean,
    @SerializedName("default") val default: Boolean,
    @SerializedName("language") val language: LanguageDetail
)

@Serializable
internal data class LanguageDetail(
    @SerializedName("id") val id: String,
    @SerializedName("code") val code: String,
    @SerializedName("alias") val alias: String?,
    @SerializedName("projectId") val projectId: String
)

@Serializable
internal data class Survey(
    @SerializedName("id") val id: String,
    // `name` intentionally omitted — internal label, not returned by the
    // public client API. Cached payloads from older SDK versions may still
    // carry it in JSON; Gson silently ignores unknown keys.
    @SerializedName("triggers") val triggers: List<Trigger>?,
    @SerializedName("recontactDays") val recontactDays: Double?,
    @SerializedName("displayLimit") val displayLimit: Double?,
    @SerializedName("delay") val delay: Double?,
    @SerializedName("displayPercentage") val displayPercentage: Double?,
    @SerializedName("displayOption") val displayOption: String?,
    @SerializedName("segment") val segment: Segment?,
    @SerializedName("styling") val styling: Styling?,
    @SerializedName("languages") val languages: List<SurveyLanguage>?,
    @SerializedName("projectOverwrites") val projectOverwrites: SurveyProjectOverwrites? = null,
    // Whether interacting with this survey can change some live survey's segment
    // membership. Absent unless the workspace uses survey-interaction targeting.
    @SerializedName("interactionRefresh") val interactionRefresh: InteractionRefresh? = null,
    @SerializedName("customCss") val customCss: CustomCss? = null
)

// / Defines the overlay style displayed behind a survey modal.
@Serializable
internal enum class SurveyOverlay(public val value: String) {
    // `@SerializedName` for Gson, `@SerialName` for kotlinx.serialization —
    // wire path is Gson, but kotlinx annotation kept for parity in case the
    // codec ever switches.
    @SerializedName("none")
    @SerialName("none")
    NONE("none"),

    @SerializedName("light")
    @SerialName("light")
    LIGHT("light"),

    @SerializedName("dark")
    @SerialName("dark")
    DARK("dark");

    public companion object {
        /**
         * The overlay a survey actually renders with: its own override, then the workspace
         * setting, then [NONE].
         *
         * One function for both callers on purpose. The WebView payload decides what the renderer
         * paints, the presentation decides whether the native side blocks touches, and if they
         * disagree the user gets either a backdrop they can tap through or a corner card that
         * freezes the app.
         */
        public fun resolve(
            surveyOverride: SurveyOverlay?,
            workspaceSetting: SurveyOverlay?
        ): SurveyOverlay = surveyOverride ?: workspaceSetting ?: NONE
    }
}

@Serializable
internal data class SurveyProjectOverwrites(
    @SerializedName("brandColor") val brandColor: String? = null,
    @SerializedName("highlightBorderColor") val highlightBorderColor: String? = null,
    @SerializedName("clickOutsideClose") val clickOutsideClose: Boolean? = null,
    @SerializedName("placement") val placement: String? = null,
    @SerializedName("overlay") val overlay: SurveyOverlay? = null
)
