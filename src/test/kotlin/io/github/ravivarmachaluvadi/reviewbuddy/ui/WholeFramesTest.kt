package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.ui.FlowLensBrowser.WholeFrames
import org.cef.browser.CefBrowser
import org.cef.callback.CefDragData
import org.cef.handler.CefNativeRenderHandler
import org.cef.handler.CefRenderHandler
import org.cef.handler.CefScreenInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.awt.Point
import java.awt.Rectangle
import java.nio.ByteBuffer

/**
 * Phase 7i: after zooming out, pieces of the older, larger diagram stayed on screen (IntelliJ 2025.2.6, 2026.2.5 and
 * 2026.3.2). Chromium runs in a process of its own there and announces each frame with the rectangles that changed;
 * IntelliJ remembers only the last frame and copies its rectangles when Swing paints. When two frames came before one
 * painting, the first one's rectangles were never copied. [WholeFrames] has every frame copied whole.
 */
class WholeFramesTest {

    /** Paints as IntelliJ's `JBCefNativeOsrHandler` does: one character is one pixel. */
    private open class LikeIntelliJ : CefNativeRenderHandler {
        val shared = CharArray(SIZE) { '.' }
        val screen = CharArray(SIZE) { '.' }
        var changed: List<IntRange> = emptyList()
        private var rects = 0
        val calls = ArrayList<String>()

        /** Chromium draws a frame: all of it is in the shared memory, with a list of what changed. */
        fun frame(on: CefRenderHandler, picture: String, vararg rectangles: IntRange) {
            picture.toCharArray().copyInto(shared)
            changed = rectangles.toList()
            (on as CefNativeRenderHandler).onPaintWithSharedMem(null, false, rectangles.size, "memory", 7L, SIZE, 1)
        }

        override fun onPaintWithSharedMem(browser: CefBrowser?, popup: Boolean, dirtyRectsCount: Int, sharedMemName: String?, sharedMemHandle: Long, width: Int, height: Int) {
            rects = dirtyRectsCount
            calls += "$popup $sharedMemName $sharedMemHandle $width $height"
        }

        fun swingPaints() {
            val copied = if (rects > 0) changed.take(rects) else listOf(0 until SIZE)
            copied.forEach { range -> range.forEach { screen[it] = shared[it] } }
        }

        override fun disposeNativeResources() { calls += "dispose" }
        override fun getViewRect(browser: CefBrowser?) = Rectangle(1, 2, 3, 4)
        override fun getScreenInfo(browser: CefBrowser?, screenInfo: CefScreenInfo?) = true
        override fun getScreenPoint(browser: CefBrowser?, viewPoint: Point?): Point = throw IllegalStateException("not on screen")
        override fun getDeviceScaleFactor(browser: CefBrowser?) = 2.0
        override fun onPopupShow(browser: CefBrowser?, show: Boolean) { calls += "popup $show" }
        override fun onPopupSize(browser: CefBrowser?, size: Rectangle?) = Unit
        override fun onPaint(browser: CefBrowser?, popup: Boolean, dirtyRects: Array<out Rectangle>?, buffer: ByteBuffer?, width: Int, height: Int) { calls += "onPaint ${dirtyRects?.size}" }
        override fun onCursorChange(browser: CefBrowser?, cursorType: Int) = false
        override fun startDragging(browser: CefBrowser?, dragData: CefDragData?, mask: Int, x: Int, y: Int) = false
        override fun updateDragCursor(browser: CefBrowser?, operation: Int) = Unit
    }

    /** Zooming out: ten wide, then six, then two. Each frame's rectangle covers the frame before it. */
    private fun zoomOutWithoutPaintingBetween(ide: LikeIntelliJ, handler: CefRenderHandler): String {
        ide.frame(handler, "AAAAAAAAAA", 0..9)
        ide.swingPaints()
        ide.frame(handler, "..BBBBBB..", 0..9)
        ide.frame(handler, "....CC....", 2..7) // before Swing painted the B's
        ide.swingPaints()
        return String(ide.screen)
    }

    @Test
    fun intelliJAloneLeavesPiecesOfTheOlderPicture() {
        val ide = LikeIntelliJ()
        assertEquals("AA..CC..AA", zoomOutWithoutPaintingBetween(ide, ide))
    }

    @Test
    fun withWholeFramesNothingOlderStays() {
        val ide = LikeIntelliJ()
        assertEquals("....CC....", zoomOutWithoutPaintingBetween(ide, WholeFrames.whole(ide)))
    }

    @Test
    fun theRestOfAFrameAndEveryOtherCallGoThroughUnchanged() {
        val ide = LikeIntelliJ()
        val handler = WholeFrames.whole(ide) as CefNativeRenderHandler
        assertNotSame(ide, handler)
        handler.onPaintWithSharedMem(null, true, 3, "name", 99L, 640, 480)
        handler.onPopupShow(null, true)
        handler.onPaint(null, false, arrayOf(Rectangle(), Rectangle()), null, 1, 1)
        handler.disposeNativeResources()
        assertEquals(listOf("true name 99 640 480", "popup true", "onPaint 1", "dispose"), ide.calls)
        assertEquals(Rectangle(1, 2, 3, 4), handler.getViewRect(null))
        assertEquals(2.0, handler.getDeviceScaleFactor(null), 0.0)
        assertTrue(handler.getScreenInfo(null, null))
    }

    @Test
    fun anErrorArrivesAsItWasThrown() {
        try {
            WholeFrames.whole(LikeIntelliJ()).getScreenPoint(null, Point())
            fail("nothing thrown")
        } catch (e: IllegalStateException) {
            assertEquals("not on screen", e.message)
        }
    }

    @Test
    fun aHandlerIsEqualOnlyToItself() {
        val ide = LikeIntelliJ()
        val handler = WholeFrames.whole(ide)
        assertTrue(handler == handler)
        assertFalse(handler == WholeFrames.whole(ide))
        assertEquals(handler.hashCode(), handler.hashCode())
    }

    /**
     * IntelliJ falls back to Chromium inside its own process, which hands each frame over with its rectangles. None is lost
     * there, but Chromium sometimes names a rectangle a few pixels too small: up to 63 wrong pixels after a zoom in 2026.3.2.
     */
    @Test
    fun aFrameFromChromiumInsideTheIdeIsCopiedWholeToo() {
        val given = ArrayList<List<Rectangle>>()
        val sizes = ArrayList<List<Any?>>()
        val buffer = ByteBuffer.allocate(4)
        val plain = object : CefRenderHandler by LikeIntelliJ() {
            override fun onPaint(browser: CefBrowser?, popup: Boolean, dirtyRects: Array<out Rectangle>?, buffer: ByteBuffer?, width: Int, height: Int) {
                given += dirtyRects!!.toList()
                sizes += listOf(popup, buffer, width, height)
            }
        }
        WholeFrames.whole(plain).onPaint(null, false, arrayOf(Rectangle(5, 6, 7, 8), Rectangle(1, 1, 1, 1)), buffer, 640, 480)
        assertEquals(listOf(listOf(Rectangle(0, 0, 640, 480))), given)
        assertEquals(listOf(listOf(false, buffer, 640, 480)), sizes)
    }

    private companion object {
        const val SIZE = 10
    }
}
