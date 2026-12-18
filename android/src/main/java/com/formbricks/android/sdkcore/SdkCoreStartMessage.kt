package com.formbricks.android.sdkcore

import com.formbricks.android.BuildConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The `start` message the Android shell sends. Its shape is pinned by the monorepo fixture
 * `packages/sdk-core/src/tests/shell-starts/android-2.5.0.json`: SDK Core never sends a shell a
 * message it didn't list in `features`, so a change here needs a new fixture there.
 */
internal object SdkCoreStartMessage {
    const val PROTOCOL: Int = 1
    const val PLATFORM: String = "android"

    /** `memory.save`: what SDK Core keeps in memory only, handed back to a restarted copy. */
    const val FEATURE_MEMORY: String = "memory"

    /** The SDK release this build is, from the release tag (`releaseVersion`, see RELEASING.md). */
    const val SDK_VERSION: String = BuildConfig.SDK_VERSION

    /**
     * [oldSdkData] is what the released 2.3 SDK saved, handed over once ([OldSdkMigration]).
     * [memory] is the last `memory.save` of the copy before this one in this app run.
     * [preferredLanguages] is [SdkCorePreferredLanguages.read]; left out when empty.
     */
    fun make(
        saved: String?,
        oldSdkData: JsonObject?,
        loggingEnabled: Boolean,
        memory: String? = null,
        preferredLanguages: List<String> = emptyList()
    ): JsonObject = buildJsonObject {
        put("type", "start")
        put("protocol", PROTOCOL)
        // The optional messages this shell understands.
        put("features", JsonArray(listOf(JsonPrimitive(FEATURE_MEMORY))))
        put("platform", PLATFORM)
        put("sdkVersion", SDK_VERSION)
        put("saved", saved?.let(::JsonPrimitive) ?: JsonNull)
        put("logLevel", coreLogLevel(loggingEnabled))
        // Only the web and Flutter's debug level turn on SDK Core's debug mode.
        put("debug", false)
        if (oldSdkData != null) put("oldSdkData", oldSdkData)
        if (memory != null) put("memory", memory)
        if (preferredLanguages.isNotEmpty()) {
            put("preferredLanguages", JsonArray(preferredLanguages.map(::JsonPrimitive)))
        }
    }

    /** Android's one log setting as SDK Core's `logLevel`: on → debug, off → error. */
    fun coreLogLevel(loggingEnabled: Boolean): String = if (loggingEnabled) "debug" else "error"
}
