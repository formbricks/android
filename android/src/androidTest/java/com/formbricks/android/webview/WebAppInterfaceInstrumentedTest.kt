package com.formbricks.android.webview

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.formbricks.android.model.javascript.CardRect
import com.formbricks.android.model.javascript.EventType
import com.formbricks.android.model.javascript.FileUploadData
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebAppInterfaceInstrumentedTest {
    private lateinit var callback: FakeCallback
    private lateinit var webAppInterface: WebAppInterface

    internal class FakeCallback : WebAppInterface.WebAppCallback {
        var closed = false

        /** Counts down on [onClose], for tests where the messages arrive on another thread. */
        val closeSignal = CountDownLatch(1)
        var displayCreated = false
        var responseCreated = false
        var responseId: String? = null
        var finished = false
        var filePick: FileUploadData? = null
        var surveyLibraryLoadError = false
        var cardRectCalls = 0
        var cardRect: CardRect? = null
        override fun onCardRectChange(rect: CardRect?) {
            cardRectCalls++
            cardRect = rect
        }
        override fun onClose() {
            closed = true
            closeSignal.countDown()
        }
        override fun onDisplayCreated() {
            displayCreated = true
        }
        override fun onResponseCreated(responseId: String?) {
            responseCreated = true
            this.responseId = responseId
        }
        override fun onFinished(responseId: String?) {
            finished = true
        }
        override fun onFilePick(data: FileUploadData) {
            filePick = data
        }
        override fun onSurveyLibraryLoadError() {
            surveyLibraryLoadError = true
        }
        var surveyRendered = false
        override fun onSurveyRendered() {
            surveyRendered = true
        }
    }

    @Before
    fun setup() {
        callback = FakeCallback()
        webAppInterface = WebAppInterface(callback)
    }

    @Test
    fun testMessage_onCardRectChange() {
        webAppInterface.message(
            """{"event":"onCardRectChange","rect":{"x":0,"y":498,"width":411,"height":416}}"""
        )
        assertEquals(498f, callback.cardRect!!.y, 0.01f)

        // `rect: null` means the card has gone, and still has to reach the callback.
        webAppInterface.message("""{"event":"onCardRectChange","rect":null}""")
        assertEquals(2, callback.cardRectCalls)
        assertNull(callback.cardRect)
    }

    @Test
    fun testMessage_onClose() {
        val json = "{\"event\":\"onClose\"}"
        webAppInterface.message(json)
        assertTrue(callback.closed)
    }

    @Test
    fun testMessage_onDisplayCreated() {
        val json = "{\"event\":\"onDisplayCreated\"}"
        webAppInterface.message(json)
        assertTrue(callback.displayCreated)
    }

    @Test
    fun testMessage_onResponseCreated() {
        val json = "{\"event\":\"onResponseCreated\"}"
        webAppInterface.message(json)
        assertTrue(callback.responseCreated)
        assertNull("an older renderer sends no response id", callback.responseId)
    }

    @Test
    fun testMessage_onResponseCreatedCarriesTheResponseId() {
        webAppInterface.message("{\"event\":\"onResponseCreated\",\"responseId\":\"resp-1\"}")
        assertEquals("resp-1", callback.responseId)
    }

    @Test
    fun testMessage_onFinished() {
        val json = "{\"event\":\"onFinished\"}"
        webAppInterface.message(json)
        assertTrue(callback.finished)
    }

    @Test
    fun testMessage_onFilePick() {
        val json = "{\"event\":\"onFilePick\",\"fileUploadParams\":" +
            "{\"allowedFileExtensions\":\"jpg\",\"allowMultipleFiles\":true}}"
        webAppInterface.message(json)
        assertNotNull(callback.filePick)
        assertEquals("jpg", callback.filePick?.fileUploadParams?.allowedFileExtensions)
        assertEquals(true, callback.filePick?.fileUploadParams?.allowMultipleFiles)
    }

    @Test
    fun testMessage_onSurveyRendered() {
        assertFalse(callback.surveyRendered)
        webAppInterface.message("{\"event\":\"onSurveyRendered\"}")
        assertTrue(callback.surveyRendered)
    }

    @Test
    fun testMessage_onSurveyLibraryLoadError() {
        val json = "{\"event\":\"onSurveyLibraryLoadError\"}"
        webAppInterface.message(json)
        assertTrue(callback.surveyLibraryLoadError)
    }

    @Test
    fun testMessage_invalidJson() {
        // Should not throw, should not call any callback
        webAppInterface.message("not a json")
        assertFalse(callback.closed)
        assertFalse(callback.displayCreated)
        assertFalse(callback.responseCreated)
        assertNull(callback.filePick)
        assertFalse(callback.surveyLibraryLoadError)
    }

    @Test
    fun testMessage_unknownEvent() {
        val json = "{\"event\":\"unknown_event\"}"
        webAppInterface.message(json)
        // Should not call any callback
        assertFalse(callback.closed)
        assertFalse(callback.displayCreated)
        assertFalse(callback.responseCreated)
        assertNull(callback.filePick)
        assertFalse(callback.surveyLibraryLoadError)
    }
}
