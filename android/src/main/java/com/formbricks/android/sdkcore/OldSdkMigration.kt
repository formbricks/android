package com.formbricks.android.sdkcore

import android.content.SharedPreferences
import androidx.core.content.edit
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The storage migration (spec section 4, ENG-7625). Up to 2.3 the SDK saved its state under its
 * own keys in `formbricks_prefs`. At the first start after the update, while SDK Core has saved
 * nothing yet, the shell reads those keys and hands them over once as `start.oldSdkData`; SDK Core
 * decides what they become.
 *
 * - Trigger: `formbricks-android` is empty and there is no migration marker. An app killed before
 *   SDK Core's first save migrates again on the next start, which is harmless: the user keys are
 *   still there.
 * - Only the user's history comes over, with ISO dates. A value that doesn't decode is left out
 *   with a `warn` naming its key; the rest still comes over.
 * - The old workspace keys are deleted (setup fetches the workspace again). The old user keys
 *   stay, so an app that rolls back to 2.3 still sees the history as it was on migration day,
 *   until a `logout` passes through and clears them.
 *
 * Only ever reads or removes old keys; it never writes one.
 */
internal class OldSdkMigration(
    private val storage: SdkCoreStorage,
    private val oldPreferences: () -> SharedPreferences,
    private val log: (SdkCoreLogLevel, String) -> Unit
) {
    /** `start.oldSdkData`, when the trigger holds and the old keys hold any history; null otherwise. */
    fun handOver(): JsonObject? {
        if (storage.read() != null || storage.hasMigrationMarker) return null
        val preferences = oldPreferences()
        val data = readOldSdkData(preferences.all)
        if (WORKSPACE_KEYS.any(preferences::contains)) {
            preferences.edit(commit = true) { WORKSPACE_KEYS.forEach(::remove) }
        }
        return data
    }

    /** For a `logout`, so a rollback to 2.3 can't bring back a user who logged out. */
    fun clearOldUserKeys() {
        val preferences = oldPreferences()
        if (USER_KEYS.any(preferences::contains)) {
            preferences.edit(commit = true) { USER_KEYS.forEach(::remove) }
        }
    }

    // Reading the old keys

    private class Unreadable : Exception()

    private fun readOldSdkData(old: Map<String, *>): JsonObject? {
        val data = buildJsonObject {
            read(old, USER_ID, ::decodeString)?.let { put("userId", it) }
            read(old, CONTACT_ID, ::decodeString)?.let { put("contactId", it) }
            read(old, SEGMENTS, ::decodeStrings)?.let { put("segments", it) }
            read(old, DISPLAYS, ::decodeDisplays)?.let { put("displays", it) }
            read(old, RESPONSES, ::decodeStrings)?.let { put("responses", it) }
            read(old, LAST_DISPLAYED_AT, ::decodeMilliseconds)?.let { put("lastDisplayAt", it) }
        }
        return data.takeIf { it.isNotEmpty() }
    }

    /**
     * The value at [key], or null when there is none. [decode] returns null for a value that means
     * "none" and throws for one it can't read, which is logged by key only: the values can be user
     * ids.
     */
    private fun <T> read(old: Map<String, *>, key: String, decode: (Any) -> T?): T? {
        val raw = old[key] ?: return null
        return try {
            decode(raw)
        } catch (ignored: Unreadable) {
            log(SdkCoreLogLevel.WARN, "Old SDK data: skipped $key, its value could not be read")
            null
        }
    }

    private fun decodeString(raw: Any): JsonPrimitive? {
        if (raw !is String) throw Unreadable()
        return raw.takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
    }

    /**
     * 2.3 saved segments and responses as string sets. They become lists, sorted so the same set
     * always hands over the same list: SDK Core only asks whether an id is in them.
     */
    private fun decodeStrings(raw: Any): JsonArray {
        val values =
            (raw as? Set<*>)?.map { it as? String ?: throw Unreadable() } ?: throw Unreadable()
        return JsonArray(values.sorted().map(::JsonPrimitive))
    }

    /** 2.3 read 0 as "never shown", like a missing value. */
    private fun decodeMilliseconds(raw: Any): JsonPrimitive? {
        if (raw !is Long || raw < 0) throw Unreadable()
        return if (raw == 0L) null else JsonPrimitive(isoString(Date(raw)))
    }

    /**
     * A JSON list of `{surveyId, createdAt}`, read all or nothing as 2.3's Gson did. A display
     * whose time can't be read is dropped alone.
     */
    private fun decodeDisplays(raw: Any): JsonArray? {
        val parsed = (raw as? String)?.let(::parseJson) ?: throw Unreadable()
        // 2.3 saved a `/user` answer without displays as `null`.
        if (parsed is JsonNull) return null
        val displays = (parsed as? JsonArray)?.map(::display) ?: throw Unreadable()
        val kept = displays.mapNotNull { (surveyId, createdAt) ->
            isoString(displayTime = createdAt)?.let { time ->
                buildJsonObject {
                    put("surveyId", surveyId)
                    put("createdAt", time)
                }
            }
        }
        if (kept.size < displays.size) {
            log(
                SdkCoreLogLevel.WARN,
                "Old SDK data: skipped ${displays.size - kept.size} display(s) whose time could not be read"
            )
        }
        return JsonArray(kept)
    }

    private fun parseJson(text: String): JsonElement? = try {
        Json.parseToJsonElement(text)
    } catch (ignored: SerializationException) {
        null
    }

    private fun display(element: JsonElement): Pair<String, String> {
        val display = element as? JsonObject ?: throw Unreadable()
        return display.stringField("surveyId") to display.stringField("createdAt")
    }

    private fun JsonObject.stringField(name: String): String =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw Unreadable()

    companion object {
        /** The keys 2.3 saved the user under: `lastDisplayedAtKey` and `expiresAtKey` are milliseconds. */
        const val USER_ID: String = "userIdKey"
        const val CONTACT_ID: String = "contactIdKey"
        const val SEGMENTS: String = "segmentsKey"
        const val DISPLAYS: String = "displaysKey"
        const val RESPONSES: String = "responsesKey"
        const val LAST_DISPLAYED_AT: String = "lastDisplayedAtKey"
        const val EXPIRES_AT: String = "expiresAtKey"

        val USER_KEYS: List<String> =
            listOf(
                USER_ID,
                CONTACT_ID,
                SEGMENTS,
                DISPLAYS,
                RESPONSES,
                LAST_DISPLAYED_AT,
                EXPIRES_AT
            )

        /** The workspace state 2.0–2.3 saved, and the environment state from before the rename. */
        val WORKSPACE_KEYS: List<String> =
            listOf("formbricksWorkspaceDataHolder", "formbricksDataHolder")

        private const val ISO_FORMAT = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"
        private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

        /** SDK Core's own date format, `Date.toISOString()`: UTC with milliseconds. */
        private fun isoString(date: Date): String =
            SimpleDateFormat(ISO_FORMAT, Locale.ROOT).apply { timeZone = UTC }.format(date)

        /**
         * Display times are ISO strings: from `/user`, or written by the SDK itself. Before 2.2 it
         * wrote them with the device's locale, so on some phones the digits aren't ASCII; they are
         * read as the digits they are.
         */
        private fun isoString(displayTime: String): String? {
            val ascii = String(
                displayTime.map {
                    if (it.isDigit()) '0' + Character.digit(it, 10) else it
                }.toCharArray()
            )
            val date = DISPLAY_TIME_FORMATS.firstNotNullOfOrNull { pattern ->
                val position = ParsePosition(0)
                val format = SimpleDateFormat(pattern, Locale.ROOT).apply {
                    timeZone = UTC
                    isLenient = false
                }
                format.parse(ascii, position)?.takeIf { position.index == ascii.length }
            }
            return date?.let(::isoString)
        }

        private val DISPLAY_TIME_FORMATS = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX"
        )
    }
}
