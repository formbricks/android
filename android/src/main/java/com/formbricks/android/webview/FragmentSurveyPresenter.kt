package com.formbricks.android.webview

import android.os.Handler
import android.os.Looper
import androidx.fragment.app.FragmentManager
import com.formbricks.android.helper.Appearance
import com.formbricks.android.helper.FormbricksAppearance
import com.formbricks.android.logger.Logger
import com.formbricks.android.model.error.SDKError
import com.formbricks.android.sdkcore.SdkCoreSurveyPresenter
import com.formbricks.android.sdkcore.SurveyShowEvent
import com.formbricks.android.sdkcore.string
import kotlinx.serialization.json.JsonObject

/**
 * The survey SDK Core is showing: its props and where its events go. The props stay here, in
 * memory, rather than in the fragment's arguments: a survey can be large, and the arguments are
 * written into the host Activity's saved state, which has a size limit.
 *
 * [FormbricksFragment] registers itself here, so the show can be ended from the shell even after
 * the host was recreated and the fragment with it.
 */
internal object ActiveSurvey {
    private class Show(
        val id: String,
        val props: JsonObject,
        val onEvent: (SurveyShowEvent) -> Unit
    )

    private val lock = Any()
    private var show: Show? = null
    private var fragment: FormbricksFragment? = null

    /**
     * The show [end] took off the screen. Its page can still report `DisplayCreated`,
     * `ResponseCreated` or `Finished`: the renderer sends them once the save returns, which can be
     * just after the close (see [SdkCoreSurveyShows]).
     */
    private var ended: Show? = null

    fun begin(id: String, props: JsonObject, onEvent: (SurveyShowEvent) -> Unit) {
        synchronized(lock) { show = Show(id, props, onEvent) }
    }

    /** The props of [id] when it is still the survey on screen, else null. */
    fun attach(id: String, shown: FormbricksFragment): JsonObject? = synchronized(lock) {
        val current = show?.takeIf { it.id == id } ?: return@synchronized null
        fragment = shown
        current.props
    }

    fun detach(shown: FormbricksFragment) {
        synchronized(lock) { if (fragment === shown) fragment = null }
    }

    /**
     * What the page did, for show [id] only. Of the show that just ended, only a late
     * `DisplayCreated`, `ResponseCreated` or `Finished` still goes through; it can't end again.
     */
    fun report(id: String, event: SurveyShowEvent) {
        val onEvent = synchronized(lock) {
            val target = show?.takeIf { it.id == id }
                ?: ended?.takeIf {
                    it.id == id &&
                        event !is SurveyShowEvent.Closed &&
                        event !is SurveyShowEvent.Failed
                }
            target?.onEvent
        } ?: return
        onEvent(event)
    }

    /** Takes the survey off the screen and forgets it. Main thread only. */
    fun end() {
        val shown = synchronized(lock) {
            // Without its props: a survey can be large, and only its events are needed now.
            show?.let { ended = Show(it.id, JsonObject(emptyMap()), it.onEvent) }
            show = null
            fragment.also { fragment = null }
        }
        shown?.safeDismiss()
    }
}

/**
 * Shows SDK Core's surveys in [FormbricksFragment], in the host's current [FragmentManager]
 * (`Formbricks.setFragmentManager` keeps it current). Anything that keeps a survey from showing
 * ends the show as failed, so SDK Core never waits for a survey that is not there.
 */
internal class FragmentSurveyPresenter(private val fragmentManager: () -> FragmentManager?) :
    SdkCoreSurveyPresenter {
    private val main = Handler(Looper.getMainLooper())

    override fun present(showId: String, props: JsonObject, onEvent: (SurveyShowEvent) -> Unit) {
        main.post {
            ActiveSurvey.begin(showId, props, onEvent)
            val failure = show(showId, SurveyOverlay.from(props.string("overlay")))
            if (failure != null) onEvent(SurveyShowEvent.Failed(failure))
        }
    }

    /** Null once shown, else why not. */
    private fun show(showId: String, overlay: SurveyOverlay): String? {
        val manager = fragmentManager()
        return when {
            manager == null -> {
                Logger.e(SDKError.fragmentManagerIsNotSet)
                "the fragment manager is not set"
            }

            // The Activity that owned this manager is gone; the host has to hand over a live one.
            manager.isDestroyed -> {
                Logger.e(SDKError.fragmentManagerIsDestroyed)
                "the fragment manager belongs to a destroyed Activity"
            }

            // A commit after onSaveInstanceState throws, and the host is on its way to the
            // background, so there is nothing to show.
            manager.isStateSaved -> {
                Logger.d("Skipping survey $showId: the host has already saved its state.")
                "the host has already saved its state"
            }

            else -> try {
                FormbricksFragment.show(manager, showId, overlay)
                null
            } catch (e: IllegalStateException) {
                // Backstop for any remaining commit-time race: failing to show a survey must
                // never take the host app down.
                Logger.e(RuntimeException("Unable to show survey $showId: ${e.message}"))
                "the survey could not be shown: ${e.message}"
            }
        }
    }

    override fun dismiss() {
        main.post { ActiveSurvey.end() }
    }

    /** The open survey follows through [Appearance]'s listeners, which resolve `system`. */
    override fun updateAppearance(appearance: String) {
        val value = FormbricksAppearance.from(appearance) ?: return
        main.post { Appearance.set(value) }
    }
}
