package li.mof.kamigura.reader.novel

import android.content.Context
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import li.mof.kamigura.NovelReadingMode

internal const val NovelScrollIdleWindowMs = 120L
internal const val NovelScrollEdgeZoneFraction = 0.30f
internal const val NovelScrollOverscrollCrossAxisRatio = 1.5f

internal fun novelScrollPositionMarksDirty(
    readingMode: NovelReadingMode,
    userInitiated: Boolean,
    currentSpineRendered: Boolean,
    closing: Boolean
): Boolean = readingMode == NovelReadingMode.Scroll && userInitiated && currentSpineRendered && !closing

internal enum class ScrollMotionState { Idle, Dragging, Flinging }

internal enum class OverscrollEdge { Previous, Next }

internal data class NovelOverscrollState(
    val edge: OverscrollEdge? = null,
    val progress: Float = 0f
)

internal data class OverscrollBoundarySnapshot(
    val vertical: Boolean,
    val jsGeneration: Int,
    val currentGeneration: Int,
    val jsAtStart: Boolean,
    val jsAtEnd: Boolean,
    val nativeCanScrollTowardStart: Boolean,
    val nativeCanScrollTowardEnd: Boolean,
    val canNavigatePrevious: Boolean = true,
    val canNavigateNext: Boolean = true
)

internal sealed interface NovelScrollTapAction {
    data object None : NovelScrollTapAction
    data object Link : NovelScrollTapAction
    data object ToggleMenu : NovelScrollTapAction
}

internal sealed interface NovelScrollDoubleTapAction {
    data object None : NovelScrollDoubleTapAction
    data object OpenIllustration : NovelScrollDoubleTapAction
    data class Transition(val edge: OverscrollEdge) : NovelScrollDoubleTapAction
}

/**
 * Pure JVM-testable state machine governing Scroll-mode touch gestures:
 * - Motion state tracking (`Idle` / `Dragging` / `Flinging`) with 120ms idle window.
 * - Fling-stop suppression (`ACTION_DOWN` while `Flinging` suppresses tap, double-tap, overscroll).
 * - Single-owner tap precedence (link -> center menu; mid-chapter edge single-tap suppressed).
 * - Double-tap precedence (illustration -> prev/next edge zone transition; center non-illustration no-op).
 * - Stationary-edge overscroll arming, live progress, disarm on scroll/reversal, and single-commit latch.
 */
internal class NovelScrollGesturePolicy(
    private val thresholdPx: Float,
    private val idleWindowMs: Long = NovelScrollIdleWindowMs,
    private val reversalSlopPx: Float = 8f
) {
    private var lastScrollMs: Long = Long.MIN_VALUE
    private var pointerDown: Boolean = false
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var vertical: Boolean = false
    private var armedStart: Boolean = false
    private var armedEnd: Boolean = false
    private var activeEdge: OverscrollEdge? = null
    private var peakPrimaryPx: Float = 0f

    var consumedAsFlingStop: Boolean = false
        private set

    var transitionCommitted: Boolean = false
        private set

    var overscrollState: NovelOverscrollState = NovelOverscrollState()
        private set

    var interactionEpoch: Long = 0L
        private set

    val isOverscrollArmed: Boolean
        get() = armedStart || armedEnd

    fun motionStateAt(nowMs: Long): ScrollMotionState = when {
        pointerDown -> ScrollMotionState.Dragging
        lastScrollMs != Long.MIN_VALUE && (nowMs - lastScrollMs) < idleWindowMs -> ScrollMotionState.Flinging
        else -> ScrollMotionState.Idle
    }

    fun onRootScrollChanged(nowMs: Long) {
        interactionEpoch++
        lastScrollMs = nowMs
        if (pointerDown) {
            disarmOverscroll()
        }
    }

    fun onActionDown(x: Float, y: Float, nowMs: Long, snapshot: OverscrollBoundarySnapshot) {
        interactionEpoch++
        val stateBeforeDown = motionStateAt(nowMs)
        pointerDown = true
        downX = x
        downY = y
        vertical = snapshot.vertical
        transitionCommitted = false
        disarmOverscroll()

        if (stateBeforeDown == ScrollMotionState.Flinging) {
            consumedAsFlingStop = true
            return
        }
        consumedAsFlingStop = false

        val generationMatches = snapshot.jsGeneration == snapshot.currentGeneration && snapshot.currentGeneration > 0
        if (stateBeforeDown == ScrollMotionState.Idle && generationMatches) {
            armedStart = snapshot.canNavigatePrevious && snapshot.jsAtStart && !snapshot.nativeCanScrollTowardStart
            armedEnd = snapshot.canNavigateNext && snapshot.jsAtEnd && !snapshot.nativeCanScrollTowardEnd
        }
    }

    fun onMultiTouch() {
        disarmOverscroll()
    }

    fun onActionMove(x: Float, y: Float) {
        if (!pointerDown || consumedAsFlingStop || transitionCommitted || !isOverscrollArmed) return
        val dx = x - downX
        val dy = y - downY

        val chosen: OverscrollEdge = activeEdge ?: run {
            val edge = selectEdge(dx, dy)
            if (edge == null) {
                // Moving away from the sole armed boundary disarms immediately.
                val movingAway = when {
                    armedStart && !armedEnd -> primaryDelta(OverscrollEdge.Previous, dx, dy) < 0f
                    armedEnd && !armedStart -> primaryDelta(OverscrollEdge.Next, dx, dy) < 0f
                    else -> false
                }
                if (movingAway) disarmOverscroll()
                return
            }
            activeEdge = edge
            peakPrimaryPx = 0f
            edge
        }

        val primary = primaryDelta(chosen, dx, dy)
        val cross = crossDelta(dx, dy)
        if (primary <= 0f || (peakPrimaryPx > 0f && primary < peakPrimaryPx - reversalSlopPx)) {
            disarmOverscroll()
            return
        }
        if (primary > peakPrimaryPx) peakPrimaryPx = primary

        val validAxis = abs(primary) >= abs(cross) * NovelScrollOverscrollCrossAxisRatio
        val progress = if (validAxis && thresholdPx > 0f) (primary / thresholdPx).coerceIn(0f, 1f) else 0f
        overscrollState = NovelOverscrollState(edge = chosen, progress = progress)
    }

    fun onActionUp(x: Float, y: Float, nowMs: Long): OverscrollEdge? {
        val wasDown = pointerDown
        pointerDown = false
        if (!wasDown || consumedAsFlingStop || transitionCommitted || !isOverscrollArmed) {
            disarmOverscroll()
            return null
        }
        val edge = activeEdge
        if (edge == null) {
            disarmOverscroll()
            return null
        }
        val dx = x - downX
        val dy = y - downY
        val primary = primaryDelta(edge, dx, dy)
        val cross = crossDelta(dx, dy)
        val reversed = primary <= 0f || (peakPrimaryPx > 0f && primary < peakPrimaryPx - reversalSlopPx)
        val meetsThreshold = thresholdPx > 0f && primary >= thresholdPx
        val meetsAxisRatio = abs(primary) >= abs(cross) * NovelScrollOverscrollCrossAxisRatio

        disarmOverscroll()
        if (!reversed && meetsThreshold && meetsAxisRatio) {
            transitionCommitted = true
            return edge
        }
        return null
    }

    fun onActionCancel() {
        interactionEpoch++
        pointerDown = false
        disarmOverscroll()
    }

    fun shouldSuppressDoubleTap(): Boolean = consumedAsFlingStop || transitionCommitted

    fun onSingleTapConfirmed(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        vertical: Boolean,
        hasLink: Boolean
    ): NovelScrollTapAction {
        if (consumedAsFlingStop || transitionCommitted) return NovelScrollTapAction.None
        if (hasLink) return NovelScrollTapAction.Link
        if (isCenterZone(x, y, width, height, vertical)) return NovelScrollTapAction.ToggleMenu
        return NovelScrollTapAction.None
    }

    fun onDoubleTap(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        vertical: Boolean,
        hasIllustration: Boolean
    ): NovelScrollDoubleTapAction {
        if (consumedAsFlingStop || transitionCommitted) return NovelScrollDoubleTapAction.None
        if (hasIllustration) return NovelScrollDoubleTapAction.OpenIllustration
        val edge = edgeZoneFor(x, y, width, height, vertical) ?: return NovelScrollDoubleTapAction.None
        transitionCommitted = true
        disarmOverscroll()
        return NovelScrollDoubleTapAction.Transition(edge)
    }

    fun reset() {
        interactionEpoch++
        lastScrollMs = Long.MIN_VALUE
        pointerDown = false
        consumedAsFlingStop = false
        transitionCommitted = false
        disarmOverscroll()
    }

    private fun disarmOverscroll() {
        armedStart = false
        armedEnd = false
        activeEdge = null
        peakPrimaryPx = 0f
        overscrollState = NovelOverscrollState()
    }

    private fun selectEdge(dx: Float, dy: Float): OverscrollEdge? {
        val prevDelta = primaryDelta(OverscrollEdge.Previous, dx, dy)
        val nextDelta = primaryDelta(OverscrollEdge.Next, dx, dy)
        return when {
            armedStart && prevDelta > 0f -> OverscrollEdge.Previous
            armedEnd && nextDelta > 0f -> OverscrollEdge.Next
            else -> null
        }
    }

    private fun primaryDelta(edge: OverscrollEdge, dx: Float, dy: Float): Float = if (vertical) {
        // vertical-rl: start is on the right (drag left dx < 0 => Previous), end is on the left (drag right dx > 0 => Next).
        if (edge == OverscrollEdge.Previous) -dx else dx
    } else {
        // horizontal-tb: start is at top (drag down dy > 0 => Previous), end is at bottom (drag up dy < 0 => Next).
        if (edge == OverscrollEdge.Previous) dy else -dy
    }

    private fun crossDelta(dx: Float, dy: Float): Float = if (vertical) dy else dx

    companion object {
        fun isCenterZone(x: Float, y: Float, width: Float, height: Float, vertical: Boolean): Boolean {
            if (width <= 0f || height <= 0f || !x.isFinite() || !y.isFinite()) return false
            val axisCoord = if (vertical) x else y
            val axisSpan = if (vertical) width else height
            val low = axisSpan * NovelScrollEdgeZoneFraction
            val high = axisSpan * (1f - NovelScrollEdgeZoneFraction)
            return axisCoord in low..high
        }

        fun edgeZoneFor(x: Float, y: Float, width: Float, height: Float, vertical: Boolean): OverscrollEdge? {
            if (width <= 0f || height <= 0f || !x.isFinite() || !y.isFinite()) return null
            return if (vertical) {
                when {
                    x > width * (1f - NovelScrollEdgeZoneFraction) -> OverscrollEdge.Previous
                    x < width * NovelScrollEdgeZoneFraction -> OverscrollEdge.Next
                    else -> null
                }
            } else {
                when {
                    y < height * NovelScrollEdgeZoneFraction -> OverscrollEdge.Previous
                    y > height * (1f - NovelScrollEdgeZoneFraction) -> OverscrollEdge.Next
                    else -> null
                }
            }
        }
    }
}

/**
 * Android WebView bridge attaching a single-owner [GestureDetector] (`OnDoubleTapListener`)
 * and [NovelScrollGesturePolicy] to [NovelPageView.scrollTouchDelegate] and [NovelPageView.onRootScrollChanged].
 */
internal class NovelScrollTouchBridge(
    context: Context,
    private val view: NovelPageView,
    thresholdPx: Float,
    private val isVertical: () -> Boolean,
    private val isMenuOpen: () -> Boolean,
    private val isBlocked: () -> Boolean,
    private val boundarySnapshot: () -> OverscrollBoundarySnapshot,
    private val findLink: (x: Float, y: Float) -> NovelLink,
    private val onLink: (NovelLink) -> Unit,
    private val onToggleMenu: () -> Unit,
    private val onDoubleTapIllustration: (Offset, () -> Boolean, (Boolean) -> Unit) -> Unit,
    private val onTransition: (OverscrollEdge) -> Unit,
    private val onMotionStateChanged: (ScrollMotionState) -> Unit,
    private val onOverscrollChanged: (NovelOverscrollState) -> Unit,
    private val clock: () -> Long = SystemClock::uptimeMillis
) {
    private val policy = NovelScrollGesturePolicy(thresholdPx = thresholdPx)
    private var lastReportedMotion: ScrollMotionState = ScrollMotionState.Idle
    private var lastReportedOverscroll: NovelOverscrollState = NovelOverscrollState()
    private val idleCheckRunnable = Runnable {
        publishMotionState(clock())
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (isMenuOpen()) {
                if (NovelScrollGesturePolicy.isCenterZone(
                        e.x, e.y, view.width.toFloat(), view.height.toFloat(), isVertical()
                    )
                ) {
                    onToggleMenu()
                }
                return true
            }
            if (isBlocked()) return false
            val link = findLink(e.x, e.y)
            when (
                policy.onSingleTapConfirmed(
                    x = e.x,
                    y = e.y,
                    width = view.width.toFloat(),
                    height = view.height.toFloat(),
                    vertical = isVertical(),
                    hasLink = link != NovelLink.None
                )
            ) {
                NovelScrollTapAction.Link -> onLink(link)
                NovelScrollTapAction.ToggleMenu -> onToggleMenu()
                NovelScrollTapAction.None -> Unit
            }
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (isMenuOpen() || isBlocked() || policy.shouldSuppressDoubleTap()) return false
            val tapX = e.x
            val tapY = e.y
            val width = view.width.toFloat()
            val height = view.height.toFloat()
            val vertical = isVertical()
            val generation = view.currentGeneration
            val epoch = policy.interactionEpoch
            val isEpochCurrent = { policy.interactionEpoch == epoch }
            onDoubleTapIllustration(Offset(tapX, tapY), isEpochCurrent) { hitIllustration ->
                if (hitIllustration) return@onDoubleTapIllustration
                if (!isEpochCurrent() || isMenuOpen() || isBlocked() || view.currentGeneration != generation || policy.shouldSuppressDoubleTap()) {
                    return@onDoubleTapIllustration
                }
                when (
                    val action = policy.onDoubleTap(
                        x = tapX,
                        y = tapY,
                        width = width,
                        height = height,
                        vertical = vertical,
                        hasIllustration = false
                    )
                ) {
                    is NovelScrollDoubleTapAction.Transition -> onTransition(action.edge)
                    NovelScrollDoubleTapAction.OpenIllustration,
                    NovelScrollDoubleTapAction.None -> Unit
                }
            }
            return true
        }
    })

    fun onRootScrollChanged(scrollX: Int, scrollY: Int, oldX: Int, oldY: Int) {
        if (scrollX == oldX && scrollY == oldY) return
        val now = clock()
        policy.onRootScrollChanged(now)
        publishOverscrollState()
        publishMotionState(now)
        scheduleIdleCheck()
    }

    fun onTouchEvent(event: MotionEvent): Boolean {
        val now = clock()
        if (isMenuOpen()) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN ||
                event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                gestureDetector.onTouchEvent(event)
            }
            policy.onActionCancel()
            publishOverscrollState()
            return true
        }
        if (isBlocked()) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                policy.onActionCancel()
                publishOverscrollState()
                publishMotionState(now)
            }
            return false
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                policy.onActionDown(event.x, event.y, now, boundarySnapshot())
                publishOverscrollState()
                publishMotionState(now)
                if (policy.consumedAsFlingStop) {
                    cancelGestureDetector(event)
                } else {
                    gestureDetector.onTouchEvent(event)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                policy.onMultiTouch()
                publishOverscrollState()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!policy.consumedAsFlingStop) {
                    gestureDetector.onTouchEvent(event)
                }
                policy.onActionMove(event.x, event.y)
                publishOverscrollState()
                view.notifyUserScrollGesture()
            }
            MotionEvent.ACTION_UP -> {
                if (!policy.consumedAsFlingStop) {
                    gestureDetector.onTouchEvent(event)
                }
                val committed = policy.onActionUp(event.x, event.y, now)
                publishOverscrollState()
                publishMotionState(now)
                scheduleIdleCheck()
                if (committed != null) {
                    cancelGestureDetector(event)
                    onTransition(committed)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                gestureDetector.onTouchEvent(event)
                policy.onActionCancel()
                publishOverscrollState()
                publishMotionState(now)
                scheduleIdleCheck()
            }
        }
        // Return false so WebView performs native root scrolling and fling stopping.
        return false
    }

    fun reset() {
        view.removeCallbacks(idleCheckRunnable)
        policy.reset()
        publishOverscrollState()
        publishMotionState(clock())
    }

    private fun cancelGestureDetector(source: MotionEvent) {
        val cancel = MotionEvent.obtain(source)
        cancel.action = MotionEvent.ACTION_CANCEL
        try {
            gestureDetector.onTouchEvent(cancel)
        } finally {
            cancel.recycle()
        }
    }

    private fun scheduleIdleCheck() {
        view.removeCallbacks(idleCheckRunnable)
        view.postDelayed(idleCheckRunnable, NovelScrollIdleWindowMs)
    }

    private fun publishMotionState(now: Long) {
        val next = policy.motionStateAt(now)
        if (next != lastReportedMotion) {
            lastReportedMotion = next
            onMotionStateChanged(next)
        }
    }

    private fun publishOverscrollState() {
        val next = policy.overscrollState
        if (next != lastReportedOverscroll) {
            lastReportedOverscroll = next
            onOverscrollChanged(next)
        }
    }
}
