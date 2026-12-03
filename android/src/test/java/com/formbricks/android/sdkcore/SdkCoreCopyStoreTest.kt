package com.formbricks.android.sdkcore

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * The store's file errors: a file it can't read counts as missing, one it can't write is an
 * IOException only where the Loader handles it, and one it can't delete is logged. The happy paths
 * run in `SdkCoreLoaderTest`.
 */
class SdkCoreCopyStoreTest {
    private val root: File = Files.createTempDirectory("sdk-core-store").toFile()
    private val warnings = CopyOnWriteArrayList<String>()
    private val store = SdkCoreCopyStore(warnings::add) { root }
    private val info = SdkCoreStoredCopy(APP_URL, 1, "1.3.0", "a".repeat(64))

    @After
    fun tearDown() {
        root.setWritable(true)
        root.walkTopDown().forEach { it.setWritable(true) }
        root.deleteRecursively()
    }

    private fun folder(): File = checkNotNull(store.folder(APP_URL))

    @Test
    fun withoutARootNothingIsReadAndNothingIsWritten() {
        val noRoot = SdkCoreCopyStore(warnings::add) { null }
        assertNull(noRoot.folder(APP_URL))
        assertNull(noRoot.copyInfo(APP_URL))
        assertNull(noRoot.copyBytes(info))
        assertNull(noRoot.startingNote(APP_URL))
        noRoot.setStartingNote("a", APP_URL)
        noRoot.setBadCopy(SdkCoreBadCopy("a", "2.5.0"), APP_URL)
        noRoot.deleteCopy(APP_URL)
        noRoot.clearBadCopy(APP_URL)
        noRoot.clearStartingNote(APP_URL)
        assertThrows { noRoot.saveCopy(info, byteArrayOf(1)) }
        assertEquals(emptyList<String>(), warnings.toList())
    }

    @Test
    fun aFolderThatCannotBeMadeFailsTheSaveAndIsNotRemembered() {
        root.deleteRecursively()
        root.writeText("a file where the folder should be")
        assertThrows { store.saveCopy(info, byteArrayOf(1)) }
        store.setBadCopy(SdkCoreBadCopy("a", "2.5.0"), APP_URL)
        store.setStartingNote("a", APP_URL)
        assertNull(store.badCopy(APP_URL))
        assertNull(store.startingNote(APP_URL))
    }

    @Test
    fun unreadableOrIncompleteFilesCountAsMissing() {
        folder().mkdirs()
        File(folder(), "copy.json").writeText("{ not json")
        File(folder(), "bad.json").writeText("{\"sha256\":\"a\"}")
        assertNull(store.copyInfo(APP_URL))
        assertNull(store.badCopy(APP_URL))

        File(folder(), "copy.json").writeText("[1]")
        assertNull(store.copyInfo(APP_URL))

        // copy.json names a file that is not there.
        store.saveCopy(info, byteArrayOf(1))
        File(folder(), "${info.sha256}.umd.cjs").delete()
        assertNull(store.copyBytes(info))
    }

    @Test
    fun aSaveReplacesTheOldFileAndADeleteRemovesBoth() {
        store.saveCopy(info, byteArrayOf(1))
        val next = info.copy(version = "1.4.0", sha256 = "b".repeat(64))
        store.saveCopy(next, byteArrayOf(2))
        assertEquals(next, store.copyInfo(APP_URL))
        assertEquals(listOf("${next.sha256}.umd.cjs", "copy.json"), folder().list()?.sorted())

        store.deleteCopy(APP_URL)
        assertEquals(emptyList<String>(), folder().list()?.toList())
        assertEquals(emptyList<String>(), warnings.toList())
    }

    @Test
    fun aFileThatCannotBeDeletedIsLogged() {
        store.saveCopy(info, byteArrayOf(1))
        store.setStartingNote(info.sha256, APP_URL)
        store.setBadCopy(SdkCoreBadCopy(info.sha256, "2.5.0"), APP_URL)
        assumeFalse("root can delete anything", System.getProperty("user.name") == "root")
        folder().setWritable(false)

        store.deleteCopy(APP_URL)
        store.clearStartingNote(APP_URL)
        store.clearBadCopy(APP_URL)

        assertEquals(warnings.toList().toString(), 4, warnings.size)
        assertTrue(warnings.toList().toString(), warnings.all { it.startsWith("Could not delete") })
    }

    private fun assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (expected: IOException) {
            return
        }
        fail("expected an IOException")
    }

    private companion object {
        const val APP_URL = "https://app.formbricks.test"
    }
}
