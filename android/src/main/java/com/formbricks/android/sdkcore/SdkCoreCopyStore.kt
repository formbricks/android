package com.formbricks.android.sdkcore

import android.content.Context
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** What the Loader knows about the stored copy: where it came from and what the manifest said about it. */
internal data class SdkCoreStoredCopy(
    val appUrl: String,
    val protocol: Int,
    val version: String,
    val sha256: String
)

/**
 * The one hash the Loader never downloads again, and the SDK release that marked it: a new release
 * may run that copy fine, so it forgets the mark.
 */
internal data class SdkCoreBadCopy(val sha256: String, val sdkVersion: String)

/**
 * The Loader's files, one folder per app URL (spec section 5): `<root>/<key>/` holds the stored copy
 * (`<sha256>.umd.cjs` and `copy.json`), the bad hash (`bad.json`) and the crash-guard note
 * (`starting`).
 *
 * The live root is the SDK's own folder in the app's no-backup files ([defaultRoot]), never the
 * host app's shared space: a restored device downloads a fresh copy instead. A file that can't be
 * read counts as missing. [root] is read on first use, so the store can be made before the SDK has a
 * `Context`.
 *
 * Not thread-safe: the Loader uses it on its own thread only.
 */
internal class SdkCoreCopyStore(
    private val warn: (String) -> Unit = {},
    private val root: () -> File?
) {
    /** The folder for [appUrl]. Named by a hash, so any app URL makes a safe file name. */
    fun folder(appUrl: String): File? {
        val key = SdkCoreHash.sha256(
            SdkCoreAppUrl.normalized(appUrl).toByteArray()
        ).take(KEY_LENGTH)
        return root()?.let { File(it, key) }
    }

    // The stored copy

    fun copyInfo(appUrl: String): SdkCoreStoredCopy? = readJson(INFO_FILE, appUrl)?.let { json ->
        SdkCoreStoredCopy(
            appUrl = json.string("appUrl") ?: return@let null,
            protocol = (json["protocol"] as? JsonPrimitive)?.intOrNull ?: return@let null,
            version = json.string("version") ?: return@let null,
            sha256 = json.string("sha256") ?: return@let null
        )
    }

    fun copyBytes(info: SdkCoreStoredCopy): ByteArray? = try {
        folder(info.appUrl)?.let { File(it, codeFileName(info.sha256)).readBytes() }
    } catch (ignored: IOException) {
        null
    }

    /**
     * Replaces the stored copy. The file goes first, under its own hash, and `copy.json` then points
     * at it in one atomic rename: an interrupted save leaves the last good copy in place.
     */
    @Throws(IOException::class)
    fun saveCopy(info: SdkCoreStoredCopy, bytes: ByteArray) {
        val folder = makeFolder(info.appUrl)
        val codeFile = codeFileName(info.sha256)
        writeAtomically(File(folder, codeFile), bytes)
        val json = buildJsonObject {
            put("appUrl", info.appUrl)
            put("protocol", info.protocol)
            put("version", info.version)
            put("sha256", info.sha256)
        }
        writeAtomically(File(folder, INFO_FILE), json.toString().toByteArray())
        removeCodeFiles(folder, except = codeFile)
    }

    fun deleteCopy(appUrl: String) {
        val folder = folder(appUrl) ?: return
        remove(File(folder, INFO_FILE))
        removeCodeFiles(folder, except = null)
    }

    // The bad hash

    fun badCopy(appUrl: String): SdkCoreBadCopy? = readJson(BAD_FILE, appUrl)?.let { json ->
        val sha256 = json.string("sha256")
        val sdkVersion = json.string("sdkVersion")
        if (sha256 != null && sdkVersion != null) SdkCoreBadCopy(sha256, sdkVersion) else null
    }

    fun setBadCopy(bad: SdkCoreBadCopy, appUrl: String) {
        val json = buildJsonObject {
            put("sha256", bad.sha256)
            put("sdkVersion", bad.sdkVersion)
        }
        try {
            writeAtomically(File(makeFolder(appUrl), BAD_FILE), json.toString().toByteArray())
        } catch (ignored: IOException) {
            // Not remembered: at worst the copy is downloaded and fails once more.
        }
    }

    fun clearBadCopy(appUrl: String) {
        folder(appUrl)?.let { remove(File(it, BAD_FILE)) }
    }

    // The crash-guard note

    /** The hash of the stored copy that was starting and has not sent `ready` since. */
    fun startingNote(appUrl: String): String? = try {
        folder(appUrl)?.let { File(it, NOTE_FILE) }?.takeIf { it.exists() }?.readText()
    } catch (ignored: IOException) {
        null
    }

    fun setStartingNote(sha256: String, appUrl: String) {
        try {
            writeAtomically(File(makeFolder(appUrl), NOTE_FILE), sha256.toByteArray())
        } catch (ignored: IOException) {
            // Without the note a crash goes unnoticed once; the ready timeout still applies.
        }
    }

    fun clearStartingNote(appUrl: String) {
        folder(appUrl)?.let { remove(File(it, NOTE_FILE)) }
    }

    // Files

    private fun makeFolder(appUrl: String): File {
        val folder = folder(appUrl) ?: throw IOException("The SDK has no files folder yet")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Could not create $folder")
        return folder
    }

    /** Writes a temporary file next to [target] and renames it over [target]. */
    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temporary = File(target.parentFile, "${target.name}.tmp")
        temporary.writeBytes(bytes)
        if (!temporary.renameTo(target)) {
            remove(temporary)
            throw IOException("Could not write $target")
        }
    }

    private fun readJson(name: String, appUrl: String): JsonObject? = try {
        val file = folder(appUrl)?.let { File(it, name) }?.takeIf { it.exists() }
        file?.let { Json.parseToJsonElement(it.readText()) as? JsonObject }
    } catch (ignored: IOException) {
        null
    } catch (ignored: SerializationException) {
        null
    }

    private fun removeCodeFiles(folder: File, except: String?) {
        folder.listFiles()
            ?.filter { it.name.endsWith(".$CODE_EXTENSION") && it.name != except }
            ?.forEach(::remove)
    }

    /** A file left behind is logged: a stale note or copy would be read again on the next start. */
    private fun remove(file: File) {
        if (!file.delete() && file.exists()) warn("Could not delete $file")
    }

    companion object {
        private const val INFO_FILE = "copy.json"
        private const val BAD_FILE = "bad.json"
        private const val NOTE_FILE = "starting"
        private const val CODE_EXTENSION = "umd.cjs"
        private const val KEY_LENGTH = 32

        private fun codeFileName(sha256: String) = "$sha256.$CODE_EXTENSION"

        /** `no_backup/formbricks/sdk-core` in the app's own files: kept out of Auto Backup. */
        fun defaultRoot(context: Context): File =
            File(context.noBackupFilesDir, "formbricks/sdk-core")
    }
}
