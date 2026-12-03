package com.formbricks.android.sdkcore

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences

/**
 * The one string SDK Core saves (spec section 4). The shell reads it once, as `start.saved`, and
 * after that only writes what SDK Core sends in `storage.save` and `storage.remove`.
 */
internal interface SdkCoreStorage {
    fun read(): String?

    /** Also writes the migration marker, the first time. */
    fun save(value: String)

    /** Removes the saved string only; the migration marker stays. */
    fun remove()

    /** Whether SDK Core has saved here before: then Old SDK data was handed over already, or there was none. */
    val hasMigrationMarker: Boolean
}

/**
 * `formbricks-android` in the SDK's existing `formbricks_prefs` file, which only Formbricks
 * writes. Written with `commit`, on the shell's own thread: SDK Core's saves must land in the
 * order it sent them, and a failed write is logged.
 *
 * `formbricks-android-migrated` next to it is the migration marker (spec section 4): written with
 * the first save, in the same commit, and never removed, so a reset that removes
 * `formbricks-android` can't bring the Old SDK data back ([OldSdkMigration]).
 */
// UseKtx: the KTX `edit {}` drops `commit()`'s result, which is what tells a failed write.
@SuppressLint("UseKtx")
internal class SharedPreferencesSdkCoreStorage(
    private val context: () -> Context,
    private val logError: (String) -> Unit,
    private val fileName: String = FILE_NAME
) : SdkCoreStorage {
    private val preferences: SharedPreferences by lazy {
        context().getSharedPreferences(fileName, Context.MODE_PRIVATE)
    }

    override fun read(): String? = preferences.getString(KEY, null)

    override fun save(value: String) {
        val editor = preferences.edit().putString(KEY, value)
        if (!preferences.contains(MARKER_KEY)) editor.putBoolean(MARKER_KEY, true)
        if (!editor.commit()) {
            logError("Could not save the SDK state to $fileName")
        }
    }

    override val hasMigrationMarker: Boolean get() = preferences.contains(MARKER_KEY)

    override fun remove() {
        if (!preferences.edit().remove(KEY).commit()) {
            logError("Could not remove the SDK state from $fileName")
        }
    }

    companion object {
        const val FILE_NAME: String = "formbricks_prefs"
        const val KEY: String = "formbricks-android"
        const val MARKER_KEY: String = "formbricks-android-migrated"
    }
}
