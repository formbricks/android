package com.formbricks.android.sdkcore

import android.content.Context
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * A copy of SDK Core the shell can run: its code, the version it was published as, and where it
 * came from, for the `SDK Core 0.0.3 (bundled), protocol 1` line.
 */
internal data class SdkCoreSource(
    val code: String,
    val version: String,
    val sha256: String,
    val kind: Kind
) {
    enum class Kind(val label: String) {
        BUNDLED("bundled"),

        /** For tests: the conformance script and other fakes. */
        TEST("test")
    }
}

/**
 * The copy shipped inside the SDK, `assets/formbricks/sdk-core/mobile.umd.cjs`, with the
 * `{version, sha256}` it was published with in `mobile-build.json` next to it. It is what runs
 * today; the Loader (ENG-7742) adds the downloaded copy and falls back to this one. The folder is
 * namespaced because a library's assets merge into the app's.
 */
internal object BundledSdkCore {
    const val FOLDER: String = "formbricks/sdk-core"
    const val CODE_FILE: String = "$FOLDER/mobile.umd.cjs"
    const val BUILD_FILE: String = "$FOLDER/mobile-build.json"

    fun load(context: Context): SdkCoreSource? = try {
        val assets = context.assets
        val code = assets.open(CODE_FILE).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val info = assets.open(BUILD_FILE).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val build = Json.parseToJsonElement(info) as JsonObject
        val version = build.string("version")
        val sha256 = build.string("sha256")
        if (version == null ||
            sha256 == null
        ) {
            null
        } else {
            SdkCoreSource(code, version, sha256, SdkCoreSource.Kind.BUNDLED)
        }
    } catch (ignored: IOException) {
        null
    } catch (ignored: SerializationException) {
        null
    } catch (ignored: ClassCastException) {
        null
    }
}
