package com.formbricks.android.sdkcore

import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Picks which SDK Core copy the shell runs, and hears how it went. The shell calls these on its thread. */
internal interface SdkCoreLoading {
    /** The copy to start for [appUrl]. [completion] runs once, on any thread. */
    fun pickCopy(appUrl: String, completion: (SdkCoreSource?) -> Unit)

    /** The copy shipped in the SDK, for when a picked copy fails. */
    fun bundledCopy(): SdkCoreSource?

    /** Right before a copy starts. */
    fun willStart(source: SdkCoreSource)

    /** The copy sent `ready` and speaks this shell's protocol. */
    fun didStart(source: SdkCoreSource)

    /** The copy threw during `start`, sent no `ready` in time, speaks another protocol, or its engine died. */
    fun didFail(source: SdkCoreSource)
}

/**
 * The Loader (spec section 5): a small part of the shell, never of SDK Core, because SDK Core can't
 * vouch for itself and a bug in its own update code would block its own fix.
 *
 * - First start (no stored copy): read `<appUrl>/js/sdk/mobile.json`, download the copy for this
 *   shell's protocol, check its SHA-256, store it and run it, all within
 *   [Limits.firstStartDeadlineMs]. Any failure runs the bundled copy.
 * - Later starts: run the stored copy only if it came from the same app URL, has this shell's
 *   protocol, passes the hash check again and isn't marked bad. Otherwise the bundled copy runs.
 * - After `ready`, unless this start read it already: read the manifest in the background. A
 *   different hash is downloaded, checked and replaces the stored copy for the next start; there is
 *   no "is it newer?" check, so a rollback is the manifest naming an older copy. A 404 deletes the
 *   stored copy; a network error or any other status deletes nothing.
 * - A copy that fails while starting (see [didFail]) is deleted and its hash marked bad. The crash
 *   guard writes "starting <hash>" before a stored copy starts and clears it on `ready`; a note
 *   found on the next start marks that copy bad too.
 * - The bad hash is never downloaded again. It is forgotten when the manifest names another hash or
 *   the SDK release changes.
 * - A hash mismatch never crashes: the file doesn't run, and an `error` names both hashes and what
 *   runs instead.
 *
 * Trust boundary: the file and its hash both come from the app URL's server over TLS, so the check
 * catches cut-off downloads, stale or mixed CDN copies and corrupted files, not a compromised
 * server. Only the app URL's origin is ever fetched.
 */
internal class SdkCoreLoader(
    private val store: SdkCoreCopyStore,
    private val fetcher: SdkCoreFileFetcher,
    private val bundled: () -> SdkCoreSource?,
    private val log: (SdkCoreLogLevel, String) -> Unit,
    private val limits: Limits = Limits(),
    private val sdkVersion: String = SdkCoreStartMessage.SDK_VERSION
) : SdkCoreLoading {
    data class Limits(
        /** The first start's budget for the manifest and the download together. */
        val firstStartDeadlineMs: Long = 10_000,
        val requestTimeoutMs: Long = 10_000,
        val maxManifestBytes: Int = MAX_MANIFEST_BYTES,
        val maxFileBytes: Int = MAX_FILE_BYTES
    )

    private val thread: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "formbricks-sdk-core-loader").apply { isDaemon = true }
        }
    private val protocol = SdkCoreStartMessage.PROTOCOL

    /** The app URL of the latest start. Only touched on [thread]. */
    private var appUrl: String? = null

    /** Whether this start read the manifest already, so `ready` doesn't read it a second time. */
    private var readManifestThisStart = false

    // SdkCoreLoading

    override fun pickCopy(appUrl: String, completion: (SdkCoreSource?) -> Unit) {
        val normalized = SdkCoreAppUrl.normalized(appUrl)
        onThread {
            this.appUrl = normalized
            readManifestThisStart = false
            val isLaterStart = store.copyInfo(normalized) != null
            forgetBadCopyFromAnotherRelease(normalized)
            applyCrashGuard(normalized)
            if (isLaterStart) {
                completion(storedSource(normalized) ?: bundled())
            } else {
                firstStart(normalized, completion)
            }
        }
    }

    override fun bundledCopy(): SdkCoreSource? = bundled()

    /** Blocks until the note is on disk: a crash while the copy starts would go unnoticed otherwise. */
    override fun willStart(source: SdkCoreSource) {
        if (source.kind != SdkCoreSource.Kind.DOWNLOADED) return
        try {
            thread.submit { appUrl?.let { store.setStartingNote(source.sha256, it) } }.get()
        } catch (ignored: RejectedExecutionException) {
            // The thread is never shut down; nothing to note.
        } catch (ignored: ExecutionException) {
            // The store logs nothing and swallows its own errors; nothing to note.
        }
    }

    override fun didStart(source: SdkCoreSource) = onThread {
        val current = appUrl ?: return@onThread
        if (source.kind == SdkCoreSource.Kind.DOWNLOADED) store.clearStartingNote(current)
        if (readManifestThisStart) return@onThread
        readManifestThisStart = true
        update(current, isFirstStart = false) {}
    }

    override fun didFail(source: SdkCoreSource) {
        if (source.kind != SdkCoreSource.Kind.DOWNLOADED) return
        onThread { appUrl?.let { markBad(source.sha256, it) } }
    }

    // Starting

    private fun firstStart(appUrl: String, completion: (SdkCoreSource?) -> Unit) {
        val pick = PendingPick(completion)
        schedule(limits.firstStartDeadlineMs) {
            if (pick.isPending) {
                log(
                    SdkCoreLogLevel.WARN,
                    "SDK Core could not be downloaded within ${limits.firstStartDeadlineMs} ms; " +
                        "the bundled copy runs instead"
                )
                pick.finish(bundled())
            }
        }
        readManifestThisStart = true
        // A download that lands after the deadline is still stored, for the next start.
        update(appUrl, isFirstStart = true) { downloaded ->
            if (pick.isPending) pick.finish(downloaded ?: bundled())
        }
    }

    /** The stored copy, if it may run. One that may not is deleted, so the next update replaces it. */
    private fun storedSource(appUrl: String): SdkCoreSource? {
        val info = store.copyInfo(appUrl) ?: return null
        val problem = problemWith(info, appUrl)
        if (problem != null) {
            log(
                SdkCoreLogLevel.WARN,
                "The stored SDK Core ${info.version} doesn't run: $problem. The bundled copy runs instead."
            )
            store.deleteCopy(appUrl)
            return null
        }
        val bytes = store.copyBytes(info)
        if (bytes == null) {
            log(
                SdkCoreLogLevel.WARN,
                "The stored SDK Core ${info.version} could not be read. The bundled copy runs instead."
            )
            store.deleteCopy(appUrl)
            return null
        }
        val actual = SdkCoreHash.sha256(bytes)
        if (actual != info.sha256) {
            log(
                SdkCoreLogLevel.ERROR,
                "The stored SDK Core ${info.version} failed the hash check: " +
                    "expected ${info.sha256}, found $actual. " +
                    "It doesn't run; the bundled copy runs instead."
            )
            store.deleteCopy(appUrl)
            return null
        }
        return SdkCoreSource(
            bytes.toString(Charsets.UTF_8),
            info.version,
            info.sha256,
            SdkCoreSource.Kind.DOWNLOADED
        )
    }

    private fun problemWith(info: SdkCoreStoredCopy, appUrl: String): String? = when {
        info.appUrl != appUrl -> "it came from another app URL"

        info.protocol != protocol ->
            "it speaks protocol ${info.protocol}, this shell speaks $protocol"

        store.badCopy(appUrl)?.sha256 == info.sha256 -> "it is marked bad"

        else -> null
    }

    private fun applyCrashGuard(appUrl: String) {
        val hash = store.startingNote(appUrl) ?: return
        log(
            SdkCoreLogLevel.WARN,
            "SDK Core ${hash.take(SHORT_HASH)} sent no ready on the last start; " +
                "it counts as bad and doesn't run again"
        )
        markBad(hash, appUrl)
    }

    private fun markBad(hash: String, appUrl: String) {
        if (store.copyInfo(appUrl)?.sha256 == hash) store.deleteCopy(appUrl)
        store.setBadCopy(SdkCoreBadCopy(hash, sdkVersion), appUrl)
        store.clearStartingNote(appUrl)
    }

    private fun forgetBadCopyFromAnotherRelease(appUrl: String) {
        val bad = store.badCopy(appUrl) ?: return
        if (bad.sdkVersion != sdkVersion) store.clearBadCopy(appUrl)
    }

    // Reading the manifest and downloading

    private class Update(
        val appUrl: String,
        val manifestUrl: String,
        val appOrigin: SdkCoreOrigin,
        /** On a first start a failed download means the bundled copy runs; later, what is stored stays. */
        val isFirstStart: Boolean,
        /** The downloaded copy, now stored, or null when nothing new was stored. */
        val completion: (SdkCoreSource?) -> Unit
    )

    /** Reads the manifest and stores the copy it names for this shell's protocol, if it is new. */
    private fun update(
        appUrl: String,
        isFirstStart: Boolean,
        completion: (SdkCoreSource?) -> Unit
    ) {
        val appOrigin = SdkCoreOrigin.of(appUrl)
        if (appOrigin == null) {
            completion(null)
            return
        }
        val update =
            Update(appUrl, SdkCoreManifest.url(appUrl), appOrigin, isFirstStart, completion)
        fetcher.fetch(
            update.manifestUrl,
            limits.requestTimeoutMs,
            limits.maxManifestBytes
        ) { outcome ->
            onThread { readManifest(outcome, update) }
        }
    }

    private fun readManifest(outcome: SdkCoreFetchOutcome, update: Update) {
        val copy = manifestCopy(outcome, update)
        if (copy == null) update.completion(null) else download(copy, update)
    }

    /**
     * The copy the manifest names for this shell's protocol, with its hash in lower case. A 404
     * deletes the stored copy; any other failure deletes nothing.
     */
    private fun manifestCopy(outcome: SdkCoreFetchOutcome, update: Update): SdkCoreManifestCopy? {
        val answer = outcome as? SdkCoreFetchOutcome.Answer
        log(
            SdkCoreLogLevel.DEBUG,
            "GET ${update.manifestUrl} → ${answer?.status ?: "network error"}"
        )
        // No manifest: a server from before 6.3, or one that withdrew SDK Core downloads.
        if (answer?.status == HTTP_NOT_FOUND && store.copyInfo(update.appUrl) != null) {
            log(
                SdkCoreLogLevel.INFO,
                "The server has no SDK Core manifest; removed the stored copy"
            )
            store.deleteCopy(update.appUrl)
        }
        if (answer == null || answer.status !in HTTP_OK) return null
        val copies = answer.body.takeIf { it.size <= limits.maxManifestBytes }
            ?.let { SdkCoreManifest.parse(it.toString(Charsets.UTF_8)) }
        if (copies == null) log(SdkCoreLogLevel.WARN, "The SDK Core manifest could not be read")
        val copy = copies?.firstOrNull { it.protocol == protocol }
        if (copies != null && copy == null) {
            log(SdkCoreLogLevel.DEBUG, "The SDK Core manifest names no copy for protocol $protocol")
        }
        return copy?.copy(sha256 = copy.sha256.lowercase())
    }

    private fun download(copy: SdkCoreManifestCopy, update: Update) {
        val fileUrl = downloadUrl(copy, update)
        if (fileUrl == null) {
            update.completion(null)
        } else {
            fetcher.fetch(fileUrl, limits.requestTimeoutMs, limits.maxFileBytes) { outcome ->
                onThread { update.completion(checkAndStore(outcome, copy, fileUrl, update)) }
            }
        }
    }

    /** Where to download [copy] from, or null when it is invalid, marked bad, stored already or off-origin. */
    private fun downloadUrl(copy: SdkCoreManifestCopy, update: Update): String? = when {
        !SHA256_HEX.matches(copy.sha256) -> {
            log(
                SdkCoreLogLevel.WARN,
                "The SDK Core manifest names no valid SHA-256 for ${copy.version}"
            )
            null
        }

        isMarkedBad(copy, update.appUrl) -> null

        store.copyInfo(update.appUrl)?.sha256 == copy.sha256 -> null

        else -> SdkCoreManifest.fileUrl(copy, update.manifestUrl, update.appOrigin).also {
            if (it == null) {
                log(
                    SdkCoreLogLevel.WARN,
                    "Refused SDK Core ${copy.version} at ${copy.url}: only the app URL's origin is used"
                )
            }
        }
    }

    /** Whether [copy] is the bad hash. A manifest that names another hash clears the mark. */
    private fun isMarkedBad(copy: SdkCoreManifestCopy, appUrl: String): Boolean {
        val bad = store.badCopy(appUrl) ?: return false
        if (bad.sha256 == copy.sha256) {
            log(
                SdkCoreLogLevel.DEBUG,
                "SDK Core ${copy.version} is marked bad; not downloading it again"
            )
            return true
        }
        store.clearBadCopy(appUrl)
        return false
    }

    /** Checks the download against the manifest's hash and stores it. Null when nothing was stored. */
    private fun checkAndStore(
        outcome: SdkCoreFetchOutcome,
        copy: SdkCoreManifestCopy,
        fileUrl: String,
        update: Update
    ): SdkCoreSource? {
        val bytes = checkedBytes(outcome, copy, fileUrl, update) ?: return null
        val info = SdkCoreStoredCopy(update.appUrl, copy.protocol, copy.version, copy.sha256)
        try {
            store.saveCopy(info, bytes)
        } catch (error: IOException) {
            log(
                SdkCoreLogLevel.WARN,
                "SDK Core ${copy.version} could not be stored: ${error.message}"
            )
            return null
        }
        log(SdkCoreLogLevel.DEBUG, "Stored SDK Core ${copy.version}")
        return SdkCoreSource(
            bytes.toString(Charsets.UTF_8),
            copy.version,
            copy.sha256,
            SdkCoreSource.Kind.DOWNLOADED
        )
    }

    /** The downloaded bytes, if the download succeeded and its SHA-256 is the manifest's. */
    private fun checkedBytes(
        outcome: SdkCoreFetchOutcome,
        copy: SdkCoreManifestCopy,
        fileUrl: String,
        update: Update
    ): ByteArray? {
        if (outcome !is SdkCoreFetchOutcome.Answer) {
            log(SdkCoreLogLevel.DEBUG, "GET $fileUrl → network error")
            return null
        }
        log(SdkCoreLogLevel.DEBUG, "GET $fileUrl → ${outcome.status}")
        val bytes = outcome.body
        val actual by lazy { SdkCoreHash.sha256(bytes) }
        return when {
            outcome.status !in HTTP_OK -> null

            bytes.size > limits.maxFileBytes -> {
                log(
                    SdkCoreLogLevel.WARN,
                    "SDK Core ${copy.version} is larger than ${limits.maxFileBytes} bytes; " +
                        "it isn't used"
                )
                null
            }

            actual != copy.sha256 -> {
                log(
                    SdkCoreLogLevel.ERROR,
                    "SDK Core ${copy.version} failed the hash check: " +
                        "the manifest says ${copy.sha256}, the download is $actual. " +
                        "It doesn't run; ${fallback(update)}."
                )
                null
            }

            else -> bytes
        }
    }

    /** What runs instead of a download that failed its check, for the error line. */
    private fun fallback(update: Update): String {
        if (update.isFirstStart) return "the bundled copy runs instead"
        val info = store.copyInfo(update.appUrl) ?: return "the bundled copy stays in use"
        return "the stored SDK Core ${info.version} stays in use"
    }

    private fun onThread(task: () -> Unit) {
        try {
            thread.execute(task)
        } catch (ignored: RejectedExecutionException) {
            // Never shut down; nothing to run on.
        }
    }

    private fun schedule(delayMs: Long, task: () -> Unit) {
        try {
            thread.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        } catch (ignored: RejectedExecutionException) {
            // Never shut down; nothing to run on.
        }
    }

    /** The first start's answer: the download or the deadline, whichever comes first. On [thread] only. */
    private class PendingPick(private var completion: ((SdkCoreSource?) -> Unit)?) {
        val isPending: Boolean get() = completion != null

        fun finish(source: SdkCoreSource?) {
            val pending = completion
            completion = null
            pending?.invoke(source)
        }
    }

    private companion object {
        const val HTTP_NOT_FOUND = 404
        val HTTP_OK = 200..299
        const val SHORT_HASH = 12
        val SHA256_HEX = Regex("[0-9a-f]{64}")
        const val MAX_MANIFEST_BYTES = 64 * 1024
        const val MAX_FILE_BYTES = 2 * 1024 * 1024
    }
}
