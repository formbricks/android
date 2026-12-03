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
    fun save(value: String)
    fun remove()
}

/**
 * `formbricks-android` in the SDK's existing `formbricks_prefs` file, which only Formbricks
 * writes. Written with `commit`, on the shell's own thread: SDK Core's saves must land in the
 * order it sent them, and a failed write is logged.
 *
 * The keys the released 2.3 SDK wrote are not read here; moving them over is ENG-7743, which passes
 * them to SDK Core as `start.oldSdkData` (see `SdkCoreShell.Dependencies.oldSdkData`).
 */
// UseKtx: the KTX `edit {}` drops `commit()`'s result, which is what tells a failed write.
@SuppressLint("UseKtx")
internal class SharedPreferencesSdkCoreStorage(
    private val context: () -> Context,
    private val logError: (String) -> Unit
) : SdkCoreStorage {
    private val preferences: SharedPreferences by lazy {
        context().getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
    }

    override fun read(): String? = preferences.getString(KEY, null)

    override fun save(value: String) {
        if (!preferences.edit().putString(KEY, value).commit()) {
            logError("Could not save the SDK state to $FILE_NAME")
        }
    }

    override fun remove() {
        if (!preferences.edit().remove(KEY).commit()) {
            logError("Could not remove the SDK state from $FILE_NAME")
        }
    }

    companion object {
        const val FILE_NAME: String = "formbricks_prefs"
        const val KEY: String = "formbricks-android"
    }
}
