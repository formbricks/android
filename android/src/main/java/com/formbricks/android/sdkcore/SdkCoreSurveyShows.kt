package com.formbricks.android.sdkcore

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What happened to a survey the shell is showing, as the survey page reports it. */
internal sealed class SurveyShowEvent {
    object DisplayCreated : SurveyShowEvent()

    data class ResponseCreated(val responseId: String?) : SurveyShowEvent()

    data class Finished(val responseId: String?) : SurveyShowEvent()

    /** The respondent closed it, or it went away with its screen. */
    object Closed : SurveyShowEvent()

    /** It never showed, or broke while showing: the renderer failed, or there was nowhere to show it. */
    data class Failed(val reason: String) : SurveyShowEvent()
}

/**
 * Shows the survey SDK Core asked for. The shell decides nothing here: it passes SDK Core's
 * `survey.show` props through and reports what the page does. Called on the shell's thread; an
 * implementation moves to the main thread itself.
 */
internal interface SdkCoreSurveyPresenter {
    /** [onEvent] may be called from any thread. */
    fun present(showId: String, props: JsonObject, onEvent: (SurveyShowEvent) -> Unit)

    fun dismiss()

    /** `setAppearance` while the survey is open: `light`, `dark` or `system`. */
    fun updateAppearance(appearance: String)
}

/**
 * The shell's half of showing surveys: `survey.show`, `survey.close` and `survey.update` in, the
 * page's events out. It keeps one rule of its own: exactly one `survey.closed` or `survey.failed`
 * ends every show, and only a show that is open. SDK Core alone decides "one survey at a time"; a
 * second show that still arrives is answered `busy`.
 *
 * Used on the shell's thread only; [post] puts a presenter event back onto it.
 */
internal class SdkCoreSurveyShows(
    private val presenter: SdkCoreSurveyPresenter,
    private val post: (() -> Unit) -> Unit,
    private val send: (JsonObject) -> Unit
) {
    private var openShowId: String? = null

    /** Bumped by [reset], so an event from a show of an engine that has gone is dropped. */
    private var epoch = 0

    /**
     * The survey page loads the renderer from the survey's `appUrl`, so a show opens only on
     * [appOrigin], the origin the shell runs with: SDK Core can't point it at another server.
     */
    fun show(message: JsonObject, appOrigin: SdkCoreOrigin?) {
        val id = message.string("id") ?: return
        if (openShowId != null) {
            send(ended(id, FAILED, "busy"))
            return
        }
        val props = message["props"] as? JsonObject
        if (props == null) {
            send(ended(id, FAILED, "survey.show carried no props"))
            return
        }
        val origin = SdkCoreOrigin.of(props.string("appUrl"))
        if (origin == null || origin != appOrigin) {
            send(ended(id, FAILED, "the survey's appUrl is not on the app URL's origin"))
            return
        }
        openShowId = id
        val showEpoch = epoch
        presenter.present(id, props) { event -> post { handle(event, id, showEpoch) } }
    }

    fun close(message: JsonObject) {
        val id = message.string("id") ?: return
        end(id, CLOSED, null)
    }

    fun update(message: JsonObject) {
        val id = message.string("id") ?: return
        val appearance = message.string("appearance") ?: return
        if (id == openShowId) presenter.updateAppearance(appearance)
    }

    /** The engine went away: take an open survey off the screen and forget it, without telling SDK Core. */
    fun reset() {
        epoch += 1
        if (openShowId == null) return
        openShowId = null
        presenter.dismiss()
    }

    private fun handle(event: SurveyShowEvent, showId: String, eventEpoch: Int) {
        if (eventEpoch != epoch) return
        when (event) {
            is SurveyShowEvent.Closed -> end(showId, CLOSED, null)

            is SurveyShowEvent.Failed -> end(showId, FAILED, event.reason)

            is SurveyShowEvent.DisplayCreated -> if (openShowId == showId) {
                send(
                    buildJsonObject {
                        put("type", "survey.displayCreated")
                        put("id", showId)
                    }
                )
            }

            is SurveyShowEvent.ResponseCreated -> if (openShowId == showId) {
                send(withResponseId("survey.responseCreated", showId, event.responseId))
            }

            // May come just after the close, and SDK Core still counts it for a show that just ended.
            is SurveyShowEvent.Finished ->
                send(withResponseId("survey.finished", showId, event.responseId))
        }
    }

    private fun end(id: String, type: String, reason: String?) {
        if (openShowId != id) return
        openShowId = null
        presenter.dismiss()
        send(ended(id, type, reason))
    }

    private fun ended(id: String, type: String, reason: String?) = buildJsonObject {
        put("type", type)
        put("id", id)
        if (reason != null) put("reason", reason)
    }

    private fun withResponseId(type: String, id: String, responseId: String?) = buildJsonObject {
        put("type", type)
        put("id", id)
        if (responseId != null) put("responseId", responseId)
    }

    private companion object {
        const val FAILED = "survey.failed"
        const val CLOSED = "survey.closed"
    }
}
