package io.github.wkbin.pocketlx.input

import io.github.wkbin.pocketlx.input.TrackpadGestureProcessor.GestureAction
import io.github.wkbin.pocketlx.input.TrackpadGestureProcessor.PointerSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackpadGestureTest {

    private class RecordingListener : TrackpadGestureProcessor.TrackpadActionListener {
        val moves = mutableListOf<Triple<Float, Float, Int>>()
        val absolutes = mutableListOf<Triple<Float, Float, Int>>()
        val buttons = mutableListOf<Int>()
        val scrolls = mutableListOf<Pair<Float, Float>>()
        val transforms = mutableListOf<Triple<Float, Float, Float>>()
        var threeFingerTaps = 0

        override fun onThreeFingerTap() {
            threeFingerTaps++
        }

        override fun onPointerMove(dx: Float, dy: Float, buttonsMask: Int) {
            moves.add(Triple(dx, dy, buttonsMask))
        }

        override fun onPointerAbsolute(x: Float, y: Float, buttonsMask: Int) {
            absolutes.add(Triple(x, y, buttonsMask))
        }

        override fun onPointerButtons(buttonsMask: Int) {
            buttons.add(buttonsMask)
        }

        override fun onScroll(vscroll: Float, hscroll: Float) {
            scrolls.add(vscroll to hscroll)
        }

        override fun onViewportTransform(scale: Float, panX: Float, panY: Float) {
            transforms.add(Triple(scale, panX, panY))
        }
    }

    @Test
    fun oneFingerMoveEmitsRelativeDeltasAndOneFingerTapEmitsLeftClick() {
        val listener = RecordingListener()
        val proc = TrackpadGestureProcessor(listener)
        proc.touchMode = InputTouchMode.TRACKPAD

        // 1-finger tap (down -> up within tapTimeoutMs & touchSlopPx)
        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 200f, 300f)), 100L)
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 202f, 301f)), 160L)
        assertEquals(listOf(InputBridge.BUTTON_PRIMARY, 0), listener.buttons)
        assertTrue(listener.moves.isEmpty())

        // 1-finger move past touch slop
        listener.buttons.clear()
        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 200f, 300f)), 500L)
        proc.onTouch(GestureAction.MOVE, listOf(PointerSample(0, 230f, 320f)), 516L)
        proc.onTouch(GestureAction.MOVE, listOf(PointerSample(0, 250f, 335f)), 532L)
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 250f, 335f)), 550L)

        assertEquals(2, listener.moves.size)
        assertTrue(listener.moves[0].first > 0f && listener.moves[0].second > 0f)
        assertEquals(0, listener.moves[0].third)
        assertTrue("Tap click should not fire after move", listener.buttons.isEmpty())
    }

    @Test
    fun twoFingerTapEmitsRightClickAndTwoFingerDragEmitsScroll() {
        val listener = RecordingListener()
        val proc = TrackpadGestureProcessor(listener)
        proc.touchMode = InputTouchMode.TRACKPAD

        // 2-finger tap -> right click
        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 100f, 100f)), 100L)
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 100f, 100f), PointerSample(1, 180f, 100f)),
            120L
        )
        proc.onTouch(
            GestureAction.POINTER_UP,
            listOf(PointerSample(0, 101f, 100f), PointerSample(1, 181f, 100f)),
            180L
        )
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 101f, 100f)), 190L)
        assertEquals(listOf(InputBridge.BUTTON_SECONDARY, 0), listener.buttons)

        // 2-finger vertical drag -> vscroll
        listener.buttons.clear()
        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 300f, 300f)), 400L)
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 300f, 300f), PointerSample(1, 380f, 300f)),
            410L
        )
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 300f, 340f), PointerSample(1, 380f, 340f)),
            430L
        )
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 300f, 390f), PointerSample(1, 380f, 390f)),
            450L
        )
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 300f, 390f)), 470L)

        assertTrue("Expected scroll events", listener.scrolls.isNotEmpty())
        assertTrue("Expected vertical scroll delta", listener.scrolls.any { it.first != 0f })
        assertTrue("Scroll gesture must not fire right click", listener.buttons.isEmpty())
    }

    @Test
    fun twoFingerPinchZoomsAndThreeFingerDragPansWhileZoomed() {
        val listener = RecordingListener()
        val proc = TrackpadGestureProcessor(listener)
        proc.viewWidth = 1080f
        proc.viewHeight = 1920f
        proc.touchMode = InputTouchMode.TRACKPAD

        // 2-finger pinch outward (distance 100 -> 220)
        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 450f, 800f)), 100L)
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 450f, 800f), PointerSample(1, 550f, 800f)),
            110L
        )
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 410f, 800f), PointerSample(1, 590f, 800f)),
            130L
        )
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 390f, 800f), PointerSample(1, 610f, 800f)),
            150L
        )
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 390f, 800f)), 170L)

        assertTrue("Pinch should zoom scale > 1.0", proc.viewportScale > 1.0f)
        assertTrue("Pinch should emit viewport transform", listener.transforms.isNotEmpty())

        val transformCountBeforePan = listener.transforms.size
        // 3-finger pan while zoomed
        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 400f, 800f)), 300L)
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 400f, 800f), PointerSample(1, 500f, 800f)),
            310L
        )
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 400f, 800f), PointerSample(1, 500f, 800f), PointerSample(2, 600f, 800f)),
            320L
        )
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 460f, 840f), PointerSample(1, 560f, 840f), PointerSample(2, 660f, 840f)),
            340L
        )
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 460f, 840f)), 360L)

        assertTrue("3-finger pan while zoomed should emit transform", listener.transforms.size > transformCountBeforePan)
        val last = listener.transforms.last()
        assertEquals(proc.viewportScale, last.first, 0.001f)
        assertTrue("Expected panX > 0", last.second > 0f)
        assertTrue("Expected panY > 0", last.third > 0f)
    }

    @Test
    fun twoFingerVerticalDragWithSlightFingerSpreadScrollsInsteadOfPinching() {
        val listener = RecordingListener()
        val proc = TrackpadGestureProcessor(listener)
        proc.viewWidth = 1080f
        proc.viewHeight = 1920f
        proc.touchMode = InputTouchMode.TRACKPAD

        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 400f, 600f)), 100L)
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 400f, 600f), PointerSample(1, 500f, 600f)),
            110L
        )
        // Fingers move up ~90px while incidentally spreading apart by 25px (100 -> 125)
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 388f, 540f), PointerSample(1, 513f, 540f)),
            130L
        )
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 388f, 480f), PointerSample(1, 513f, 480f)),
            150L
        )
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 388f, 480f)), 170L)

        assertTrue("Expected scroll events on vertical drag with slight spread", listener.scrolls.isNotEmpty())
        assertTrue("Expected positive vertical scroll when dragging up", listener.scrolls.any { it.first > 0f })
        assertTrue("Slight finger spread must not trigger pinch zoom", listener.transforms.isEmpty())
    }

    @Test
    fun twoFingerInwardDriftAtDefaultZoomScrollsInsteadOfDeadPinch() {
        val listener = RecordingListener()
        val proc = TrackpadGestureProcessor(listener)
        proc.viewWidth = 1080f
        proc.viewHeight = 1920f
        proc.touchMode = InputTouchMode.TRACKPAD

        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 350f, 600f)), 100L)
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 350f, 600f), PointerSample(1, 550f, 600f)),
            110L
        )
        // Fingers pinch inward by 60px (200 -> 140) while moving slightly up (20px) at 1:1 scale
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 380f, 580f), PointerSample(1, 520f, 580f)),
            130L
        )
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 380f, 520f), PointerSample(1, 520f, 520f)),
            150L
        )
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 380f, 520f)), 170L)

        assertTrue("Expected scroll events instead of dead pinch at 1:1 zoom", listener.scrolls.isNotEmpty())
        assertTrue("Expected positive vertical scroll when dragging up", listener.scrolls.any { it.first > 0f })
        assertTrue("Inward drift at 1:1 zoom must not trigger viewport transform", listener.transforms.isEmpty())
    }

    @Test
    fun nearVerticalTwoFingerDragSuppressesHorizontalNoise() {
        val listener = RecordingListener()
        val proc = TrackpadGestureProcessor(listener)
        proc.touchMode = InputTouchMode.TRACKPAD

        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 400f, 600f)), 100L)
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 400f, 600f), PointerSample(1, 500f, 600f)),
            110L
        )
        // Move 40px vertically with 10px incidental horizontal drift (ratio 4:1 >= 1.5)
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 410f, 560f), PointerSample(1, 510f, 560f)),
            130L
        )
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 418f, 510f), PointerSample(1, 518f, 510f)),
            150L
        )
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 418f, 510f)), 170L)

        assertTrue("Expected vertical scroll events", listener.scrolls.isNotEmpty())
        assertTrue("Expected all scroll events to suppress horizontal noise", listener.scrolls.all { it.second == 0f })
    }

    @Test
    fun threeFingerQuickTapEmitsThreeFingerTapWithoutFiringOnPan() {
        val listener = RecordingListener()
        val proc = TrackpadGestureProcessor(listener)
        proc.touchMode = InputTouchMode.TRACKPAD

        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 300f, 500f)), 100L)
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 300f, 500f), PointerSample(1, 400f, 500f)),
            110L
        )
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 300f, 500f), PointerSample(1, 400f, 500f), PointerSample(2, 500f, 500f)),
            120L
        )
        proc.onTouch(
            GestureAction.POINTER_UP,
            listOf(PointerSample(0, 302f, 501f), PointerSample(1, 402f, 501f), PointerSample(2, 502f, 501f)),
            180L
        )
        proc.onTouch(
            GestureAction.POINTER_UP,
            listOf(PointerSample(0, 302f, 501f), PointerSample(1, 402f, 501f)),
            190L
        )
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 302f, 501f)), 200L)
        assertEquals(1, listener.threeFingerTaps)

        // Large 3-finger drag must NOT trigger 3-finger tap
        proc.onTouch(GestureAction.DOWN, listOf(PointerSample(0, 300f, 500f)), 500L)
        proc.onTouch(
            GestureAction.POINTER_DOWN,
            listOf(PointerSample(0, 300f, 500f), PointerSample(1, 400f, 500f), PointerSample(2, 500f, 500f)),
            510L
        )
        proc.onTouch(
            GestureAction.MOVE,
            listOf(PointerSample(0, 380f, 560f), PointerSample(1, 480f, 560f), PointerSample(2, 580f, 560f)),
            560L
        )
        proc.onTouch(GestureAction.UP, listOf(PointerSample(0, 380f, 560f)), 600L)
        assertEquals(1, listener.threeFingerTaps)
    }
}
