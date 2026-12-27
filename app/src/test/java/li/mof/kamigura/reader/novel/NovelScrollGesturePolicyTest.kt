package li.mof.kamigura.reader.novel

import li.mof.kamigura.NovelReadingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NovelScrollGesturePolicyTest {
    private val width = 1000f
    private val height = 2000f
    private val thresholdPx = 144f

    private fun snapshot(
        vertical: Boolean = false,
        jsGeneration: Int = 1,
        currentGeneration: Int = 1,
        jsAtStart: Boolean = false,
        jsAtEnd: Boolean = false,
        nativeCanScrollTowardStart: Boolean = !jsAtStart,
        nativeCanScrollTowardEnd: Boolean = !jsAtEnd,
        canNavigatePrevious: Boolean = true,
        canNavigateNext: Boolean = true
    ) = OverscrollBoundarySnapshot(
        vertical = vertical,
        jsGeneration = jsGeneration,
        currentGeneration = currentGeneration,
        jsAtStart = jsAtStart,
        jsAtEnd = jsAtEnd,
        nativeCanScrollTowardStart = nativeCanScrollTowardStart,
        nativeCanScrollTowardEnd = nativeCanScrollTowardEnd,
        canNavigatePrevious = canNavigatePrevious,
        canNavigateNext = canNavigateNext
    )

    @Test
    fun singleTapPrecedence_linkBeatsMenuAndEdge_edgeIsSuppressed() {
        val policy = NovelScrollGesturePolicy(thresholdPx)
        policy.onActionDown(500f, 1000f, 1000L, snapshot(vertical = false))
        policy.onActionUp(500f, 1000f, 1020L)

        // Horizontal-tb: center 40% toggles menu, top/bottom 30% edges are NO-OP, link always wins.
        assertEquals(
            NovelScrollTapAction.ToggleMenu,
            policy.onSingleTapConfirmed(500f, 1000f, width, height, vertical = false, hasLink = false)
        )
        assertEquals(
            NovelScrollTapAction.None,
            policy.onSingleTapConfirmed(500f, 200f, width, height, vertical = false, hasLink = false)
        )
        assertEquals(
            NovelScrollTapAction.None,
            policy.onSingleTapConfirmed(500f, 1800f, width, height, vertical = false, hasLink = false)
        )
        assertEquals(
            NovelScrollTapAction.Link,
            policy.onSingleTapConfirmed(500f, 200f, width, height, vertical = false, hasLink = true)
        )
        assertEquals(
            NovelScrollTapAction.Link,
            policy.onSingleTapConfirmed(500f, 1000f, width, height, vertical = false, hasLink = true)
        )

        // Vertical-rl: center 40% horizontally toggles menu, right/left 30% edges are NO-OP.
        assertEquals(
            NovelScrollTapAction.ToggleMenu,
            policy.onSingleTapConfirmed(500f, 200f, width, height, vertical = true, hasLink = false)
        )
        assertEquals(
            NovelScrollTapAction.None,
            policy.onSingleTapConfirmed(850f, 1000f, width, height, vertical = true, hasLink = false)
        )
        assertEquals(
            NovelScrollTapAction.None,
            policy.onSingleTapConfirmed(150f, 1000f, width, height, vertical = true, hasLink = false)
        )
        assertEquals(
            NovelScrollTapAction.Link,
            policy.onSingleTapConfirmed(150f, 1000f, width, height, vertical = true, hasLink = true)
        )
    }

    @Test
    fun doubleTapPrecedence_illustrationBeatsEdgeTransition_bothWritingModes() {
        val policy = NovelScrollGesturePolicy(thresholdPx)

        // Illustration in edge zone opens illustration and does NOT commit transition.
        policy.onActionDown(500f, 100f, 1000L, snapshot(vertical = false))
        assertEquals(
            NovelScrollDoubleTapAction.OpenIllustration,
            policy.onDoubleTap(500f, 100f, width, height, vertical = false, hasIllustration = true)
        )
        assertFalse(policy.transitionCommitted)

        // horizontal-tb: top 30% => Previous, bottom 30% => Next, center => None.
        policy.onActionDown(500f, 100f, 2000L, snapshot(vertical = false))
        assertEquals(
            NovelScrollDoubleTapAction.Transition(OverscrollEdge.Previous),
            policy.onDoubleTap(500f, 100f, width, height, vertical = false, hasIllustration = false)
        )
        assertTrue(policy.transitionCommitted)

        policy.onActionDown(500f, 1900f, 3000L, snapshot(vertical = false))
        assertEquals(
            NovelScrollDoubleTapAction.Transition(OverscrollEdge.Next),
            policy.onDoubleTap(500f, 1900f, width, height, vertical = false, hasIllustration = false)
        )

        policy.onActionDown(500f, 1000f, 4000L, snapshot(vertical = false))
        assertEquals(
            NovelScrollDoubleTapAction.None,
            policy.onDoubleTap(500f, 1000f, width, height, vertical = false, hasIllustration = false)
        )
        assertFalse(policy.transitionCommitted)

        // vertical-rl: right 30% => Previous, left 30% => Next, center => None.
        policy.onActionDown(850f, 1000f, 5000L, snapshot(vertical = true))
        assertEquals(
            NovelScrollDoubleTapAction.Transition(OverscrollEdge.Previous),
            policy.onDoubleTap(850f, 1000f, width, height, vertical = true, hasIllustration = false)
        )

        policy.onActionDown(150f, 1000f, 6000L, snapshot(vertical = true))
        assertEquals(
            NovelScrollDoubleTapAction.Transition(OverscrollEdge.Next),
            policy.onDoubleTap(150f, 1000f, width, height, vertical = true, hasIllustration = false)
        )

        policy.onActionDown(500f, 1000f, 7000L, snapshot(vertical = true))
        assertEquals(
            NovelScrollDoubleTapAction.None,
            policy.onDoubleTap(500f, 1000f, width, height, vertical = true, hasIllustration = false)
        )
    }

    @Test
    fun flingStopSuppression_blocksTapDoubleTapAndOverscrollUntilIdle() {
        val policy = NovelScrollGesturePolicy(thresholdPx, idleWindowMs = 120L)

        // Momentum scroll event puts state into Flinging.
        policy.onRootScrollChanged(1000L)
        assertEquals(ScrollMotionState.Flinging, policy.motionStateAt(1050L))
        assertEquals(ScrollMotionState.Flinging, policy.motionStateAt(1119L))

        // ACTION_DOWN during Flinging is consumed as fling-stop.
        policy.onActionDown(500f, 200f, 1080L, snapshot(vertical = false, jsAtStart = true))
        assertTrue(policy.consumedAsFlingStop)
        assertFalse(policy.isOverscrollArmed)
        assertEquals(ScrollMotionState.Dragging, policy.motionStateAt(1080L))

        // Pull past threshold must NOT arm or commit.
        policy.onActionMove(500f, 450f)
        assertNull(policy.overscrollState.edge)
        assertNull(policy.onActionUp(500f, 450f, 1090L))

        // Single-tap and double-tap during fling-stop gesture are suppressed.
        assertEquals(
            NovelScrollTapAction.None,
            policy.onSingleTapConfirmed(500f, 1000f, width, height, vertical = false, hasLink = true)
        )
        assertEquals(
            NovelScrollDoubleTapAction.None,
            policy.onDoubleTap(500f, 100f, width, height, vertical = false, hasIllustration = true)
        )

        // Once idleWindowMs (120ms) elapses after lastScrollMs, motion becomes Idle and gestures resume.
        assertEquals(ScrollMotionState.Idle, policy.motionStateAt(1120L))
        policy.onActionDown(500f, 1000f, 1120L, snapshot(vertical = false, jsAtStart = true))
        assertFalse(policy.consumedAsFlingStop)
        assertTrue(policy.isOverscrollArmed)
        assertEquals(
            NovelScrollTapAction.ToggleMenu,
            policy.onSingleTapConfirmed(500f, 1000f, width, height, vertical = false, hasLink = false)
        )
    }

    @Test
    fun overscrollHorizontalTb_atStartDownPrev_atEndUpNext() {
        val policy = NovelScrollGesturePolicy(thresholdPx)

        // atStart + drag down (dy > 0) => Previous.
        policy.onActionDown(500f, 500f, 1000L, snapshot(vertical = false, jsAtStart = true))
        policy.onActionMove(500f, 572f)
        assertEquals(OverscrollEdge.Previous, policy.overscrollState.edge)
        assertEquals(0.5f, policy.overscrollState.progress, 0.01f)
        policy.onActionMove(500f, 660f)
        assertEquals(1f, policy.overscrollState.progress, 0.01f)
        assertEquals(OverscrollEdge.Previous, policy.onActionUp(500f, 660f, 1050L))
        assertTrue(policy.transitionCommitted)
        assertNull(policy.overscrollState.edge)

        // atEnd + drag up (dy < 0) => Next.
        policy.onActionDown(500f, 800f, 2000L, snapshot(vertical = false, jsAtEnd = true))
        policy.onActionMove(500f, 620f)
        assertEquals(OverscrollEdge.Next, policy.overscrollState.edge)
        assertEquals(1f, policy.overscrollState.progress, 0.01f)
        assertEquals(OverscrollEdge.Next, policy.onActionUp(500f, 620f, 2050L))
    }

    @Test
    fun overscrollVerticalRl_atStartLeftPrev_atEndRightNext() {
        val policy = NovelScrollGesturePolicy(thresholdPx)

        // vertical-rl atStart (right) + drag left (dx < 0) => Previous.
        policy.onActionDown(700f, 800f, 1000L, snapshot(vertical = true, jsAtStart = true))
        policy.onActionMove(520f, 800f)
        assertEquals(OverscrollEdge.Previous, policy.overscrollState.edge)
        assertEquals(1f, policy.overscrollState.progress, 0.01f)
        assertEquals(OverscrollEdge.Previous, policy.onActionUp(520f, 800f, 1050L))

        // vertical-rl atEnd (left) + drag right (dx > 0) => Next.
        policy.onActionDown(300f, 800f, 2000L, snapshot(vertical = true, jsAtEnd = true))
        policy.onActionMove(480f, 800f)
        assertEquals(OverscrollEdge.Next, policy.overscrollState.edge)
        assertEquals(1f, policy.overscrollState.progress, 0.01f)
        assertEquals(OverscrollEdge.Next, policy.onActionUp(480f, 800f, 2050L))
    }

    @Test
    fun overscrollRequiresGenerationMatchAndNativeAgreement() {
        val policy = NovelScrollGesturePolicy(thresholdPx)

        // Generation mismatch -> must NOT arm.
        policy.onActionDown(500f, 500f, 1000L, snapshot(jsGeneration = 1, currentGeneration = 2, jsAtStart = true))
        assertFalse(policy.isOverscrollArmed)
        policy.onActionMove(500f, 700f)
        assertNull(policy.onActionUp(500f, 700f, 1040L))

        // Native disagrees (can still scroll toward start) -> must NOT arm.
        policy.onActionDown(
            500f, 500f, 2000L,
            snapshot(jsAtStart = true, nativeCanScrollTowardStart = true)
        )
        assertFalse(policy.isOverscrollArmed)
        policy.onActionMove(500f, 700f)
        assertNull(policy.onActionUp(500f, 700f, 2040L))

        // JS disagrees (jsAtStart = false even if native says cannot scroll) -> must NOT arm.
        policy.onActionDown(
            500f, 500f, 3000L,
            snapshot(jsAtStart = false, nativeCanScrollTowardStart = false)
        )
        assertFalse(policy.isOverscrollArmed)
    }

    @Test
    fun overscrollDisarmsOnScrollMovementOrReversal() {
        val policy = NovelScrollGesturePolicy(thresholdPx)

        // Disarm immediately when onRootScrollChanged fires during drag.
        policy.onActionDown(500f, 500f, 1000L, snapshot(vertical = false, jsAtStart = true))
        policy.onActionMove(500f, 660f)
        assertEquals(OverscrollEdge.Previous, policy.overscrollState.edge)
        policy.onRootScrollChanged(1020L)
        assertFalse(policy.isOverscrollArmed)
        assertNull(policy.overscrollState.edge)
        assertNull(policy.onActionUp(500f, 700f, 1050L))

        // Disarm immediately when pull reverses back toward content.
        policy.onActionDown(500f, 500f, 2000L, snapshot(vertical = false, jsAtStart = true))
        policy.onActionMove(500f, 660f) // dy = +160
        assertEquals(OverscrollEdge.Previous, policy.overscrollState.edge)
        policy.onActionMove(500f, 580f) // reversed by 80px -> disarms
        assertFalse(policy.isOverscrollArmed)
        assertNull(policy.overscrollState.edge)
        policy.onActionMove(500f, 700f) // pulling again must NOT re-arm in the same gesture
        assertNull(policy.onActionUp(500f, 700f, 2080L))
    }

    @Test
    fun overscrollRejectsDiagonalCrossAxisAndSubThresholdPulls() {
        val policy = NovelScrollGesturePolicy(thresholdPx)

        // Sub-threshold pull does not commit.
        policy.onActionDown(500f, 500f, 1000L, snapshot(vertical = false, jsAtStart = true))
        policy.onActionMove(500f, 620f) // dy = 120 < 144
        assertNull(policy.onActionUp(500f, 620f, 1040L))

        // Diagonal drag failing 1.5x ratio: dy = 160, dx = 120 -> 160 < 120 * 1.5 (180).
        policy.onActionDown(500f, 500f, 2000L, snapshot(vertical = false, jsAtStart = true))
        policy.onActionMove(620f, 660f)
        assertEquals(0f, policy.overscrollState.progress, 0.001f)
        assertNull(policy.onActionUp(620f, 660f, 2040L))

        // Valid axis ratio: dy = 180, dx = 100 -> 180 >= 100 * 1.5 (150).
        policy.onActionDown(500f, 500f, 3000L, snapshot(vertical = false, jsAtStart = true))
        policy.onActionMove(600f, 680f)
        assertEquals(OverscrollEdge.Previous, policy.onActionUp(600f, 680f, 3040L))
    }

    @Test
    fun singleCommitLatchAndResetBehavior() {
        val policy = NovelScrollGesturePolicy(thresholdPx)

        // Once committed via overscroll, a subsequent double-tap or up cannot fire again in the same gesture.
        policy.onActionDown(500f, 500f, 1000L, snapshot(vertical = false, jsAtStart = true))
        policy.onActionMove(500f, 700f)
        assertEquals(OverscrollEdge.Previous, policy.onActionUp(500f, 700f, 1040L))
        assertNull(policy.onActionUp(500f, 700f, 1050L))
        assertEquals(
            NovelScrollDoubleTapAction.None,
            policy.onDoubleTap(500f, 100f, width, height, vertical = false, hasIllustration = false)
        )

        // reset() clears commit latch, fling-stop, and armed state (e.g., on spine/layout/mode/menu change).
        policy.onRootScrollChanged(1100L)
        policy.onActionDown(500f, 500f, 1120L, snapshot(vertical = false, jsAtStart = true))
        assertTrue(policy.consumedAsFlingStop)
        policy.reset()
        assertFalse(policy.consumedAsFlingStop)
        assertFalse(policy.transitionCommitted)
        assertFalse(policy.isOverscrollArmed)
        assertEquals(ScrollMotionState.Idle, policy.motionStateAt(1130L))
    }

    @Test
    fun multiTouchDisarmsOverscroll() {
        val policy = NovelScrollGesturePolicy(thresholdPx)
        policy.onActionDown(500f, 500f, 1000L, snapshot(vertical = false, jsAtStart = true, jsAtEnd = true))
        policy.onActionMove(500f, 660f)
        assertEquals(OverscrollEdge.Previous, policy.overscrollState.edge)
        policy.onMultiTouch()
        assertFalse(policy.isOverscrollArmed)
        assertNull(policy.overscrollState.edge)
        assertNull(policy.onActionUp(500f, 700f, 1050L))
    }

    @Test
    fun singleScreenSection_armsBothEndsAndRespectsPullDirection() {
        val policy = NovelScrollGesturePolicy(thresholdPx)
        policy.onActionDown(500f, 500f, 1000L, snapshot(vertical = false, jsAtStart = true, jsAtEnd = true))
        policy.onActionMove(500f, 340f) // pull up -> Next
        assertEquals(OverscrollEdge.Next, policy.overscrollState.edge)
        assertEquals(OverscrollEdge.Next, policy.onActionUp(500f, 340f, 1040L))

        policy.onActionDown(500f, 500f, 2000L, snapshot(vertical = true, jsAtStart = true, jsAtEnd = true))
        policy.onActionMove(340f, 500f) // vertical-rl pull left -> Previous
        assertEquals(OverscrollEdge.Previous, policy.overscrollState.edge)
        assertEquals(OverscrollEdge.Previous, policy.onActionUp(340f, 500f, 2040L))
    }

    @Test
    fun userInitiatedDirtyGate_onlyMarksDirtyForUserInitiatedScrollOnActiveSpine() {
        assertTrue(
            novelScrollPositionMarksDirty(
                readingMode = NovelReadingMode.Scroll,
                userInitiated = true,
                currentSpineRendered = true,
                closing = false
            )
        )
        assertFalse(
            novelScrollPositionMarksDirty(
                readingMode = NovelReadingMode.Scroll,
                userInitiated = false,
                currentSpineRendered = true,
                closing = false
            )
        )
        assertFalse(
            novelScrollPositionMarksDirty(
                readingMode = NovelReadingMode.Paged,
                userInitiated = true,
                currentSpineRendered = true,
                closing = false
            )
        )
        assertFalse(
            novelScrollPositionMarksDirty(
                readingMode = NovelReadingMode.Scroll,
                userInitiated = true,
                currentSpineRendered = false,
                closing = false
            )
        )
        assertFalse(
            novelScrollPositionMarksDirty(
                readingMode = NovelReadingMode.Scroll,
                userInitiated = true,
                currentSpineRendered = true,
                closing = true
            )
        )
    }

    @Test
    fun interactionEpochIncrementsOnDownScrollCancelAndReset() {
        val policy = NovelScrollGesturePolicy(thresholdPx)
        val initial = policy.interactionEpoch

        policy.onActionDown(500f, 500f, 1000L, snapshot(vertical = false))
        val afterDown = policy.interactionEpoch
        assertTrue(afterDown > initial)

        policy.onActionUp(500f, 500f, 1020L)
        assertEquals(afterDown, policy.interactionEpoch)

        policy.onRootScrollChanged(1040L)
        val afterScroll = policy.interactionEpoch
        assertTrue(afterScroll > afterDown)

        policy.onActionCancel()
        val afterCancel = policy.interactionEpoch
        assertTrue(afterCancel > afterScroll)

        policy.reset()
        val afterReset = policy.interactionEpoch
        assertTrue(afterReset > afterCancel)
    }
}
