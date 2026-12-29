package com.ez.gboardw.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.abs

internal enum class SwipeAxis {
    NONE,
    HORIZONTAL,
    VERTICAL,
}

internal enum class SwipeMoveOutcome {
    PENDING,
    DISARM,
    LOCKED_DRAG,
    DRAGGING,
}

internal enum class SwipeReleaseAction {
    NONE,
    SNAP_BACK,
    DISMISS,
}

internal data class SwipeGeometry(
    val viewWidth: Float,
    val viewHeight: Float,
    val density: Float,
    val touchSlop: Float,
    val allowHorizontal: Boolean = true,
) {
    val horizontalDismissDistance: Float
        get() = (viewWidth * 0.35f).coerceIn(44f * density, 96f * density)

    val verticalDismissDistance: Float
        get() = (viewHeight * 0.55f).coerceIn(24f * density, 44f * density)

    val minFlingDistance: Float
        get() = 16f * density

    val flingVelocityPxPerSec: Float
        get() = 400f * density

    fun flyOutPx(axis: SwipeAxis, direction: Int): Float = when (axis) {
        SwipeAxis.HORIZONTAL -> direction * maxOf(viewWidth * 1.15f, 120f * density)
        SwipeAxis.VERTICAL -> direction * maxOf(viewHeight * 1.25f, 56f * density)
        SwipeAxis.NONE -> 0f
    }
}

internal data class SwipeDragTransform(
    val translationX: Float,
    val translationY: Float,
    val alpha: Float,
)

internal data class SwipeReleaseDecision(
    val action: SwipeReleaseAction,
    val axis: SwipeAxis = SwipeAxis.NONE,
    val direction: Int = 0,
    val flyOutPx: Float = 0f,
)

/**
 * Pure JVM-testable swipe-to-dismiss gesture state machine for Gboard paste shortcuts.
 * Supports left/right and up/down dismissal with distance + same-direction flick velocity,
 * while preserving short taps and letting overflowing multi-chip bars scroll horizontally.
 */
internal class PasteChipSwipeState {
    var armed: Boolean = false
        private set
    var dragging: Boolean = false
        private set
    var axis: SwipeAxis = SwipeAxis.NONE
        private set
    var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
        private set

    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var geometry = SwipeGeometry(0f, 0f, 1f, 8f, true)

    private val sampleTimes = LongArray(SAMPLE_CAPACITY)
    private val sampleXs = FloatArray(SAMPLE_CAPACITY)
    private val sampleYs = FloatArray(SAMPLE_CAPACITY)
    private var sampleCount = 0

    fun onDown(
        rawX: Float,
        rawY: Float,
        pointerId: Int,
        timeMs: Long,
        geometry: SwipeGeometry,
    ) {
        reset()
        armed = true
        activePointerId = pointerId
        downRawX = rawX
        downRawY = rawY
        lastRawX = rawX
        lastRawY = rawY
        this.geometry = geometry
        recordSample(rawX, rawY, timeMs)
    }

    fun onMove(
        rawX: Float,
        rawY: Float,
        timeMs: Long,
    ): Pair<SwipeMoveOutcome, SwipeDragTransform?> {
        if (!armed) return SwipeMoveOutcome.PENDING to null
        lastRawX = rawX
        lastRawY = rawY
        recordSample(rawX, rawY, timeMs)

        val dx = rawX - downRawX
        val dy = rawY - downRawY
        if (!dragging) {
            if (abs(dx) < geometry.touchSlop && abs(dy) < geometry.touchSlop) {
                return SwipeMoveOutcome.PENDING to null
            }
            if (abs(dx) >= abs(dy)) {
                if (!geometry.allowHorizontal) {
                    reset()
                    return SwipeMoveOutcome.DISARM to null
                }
                axis = SwipeAxis.HORIZONTAL
            } else {
                axis = SwipeAxis.VERTICAL
            }
            dragging = true
            return SwipeMoveOutcome.LOCKED_DRAG to computeTransform(dx, dy)
        }
        return SwipeMoveOutcome.DRAGGING to computeTransform(dx, dy)
    }

    /** Returns true if a pre-drag touch was disarmed due to multi-touch rollover. */
    fun onPointerDown(): Boolean {
        if (!armed) return false
        if (!dragging) {
            reset()
            return true
        }
        return false
    }

    fun onUp(
        rawX: Float,
        rawY: Float,
        timeMs: Long,
    ): SwipeReleaseDecision {
        if (!armed) return SwipeReleaseDecision(SwipeReleaseAction.NONE)
        if (!dragging) {
            reset()
            return SwipeReleaseDecision(SwipeReleaseAction.NONE)
        }
        lastRawX = rawX
        lastRawY = rawY
        recordSample(rawX, rawY, timeMs)

        val activeAxis = axis
        val offset = when (activeAxis) {
            SwipeAxis.HORIZONTAL -> rawX - downRawX
            SwipeAxis.VERTICAL -> rawY - downRawY
            SwipeAxis.NONE -> 0f
        }
        val velocity = computeVelocity(activeAxis, timeMs)
        val dismissDist = when (activeAxis) {
            SwipeAxis.HORIZONTAL -> geometry.horizontalDismissDistance
            SwipeAxis.VERTICAL -> geometry.verticalDismissDistance
            SwipeAxis.NONE -> Float.MAX_VALUE
        }
        val passedDistance = abs(offset) >= dismissDist
        val passedFling = abs(offset) >= geometry.minFlingDistance &&
            abs(velocity) >= geometry.flingVelocityPxPerSec &&
            offset * velocity > 0f
        val decision = if (passedDistance || passedFling) {
            val dir = if (offset >= 0f) 1 else -1
            SwipeReleaseDecision(
                action = SwipeReleaseAction.DISMISS,
                axis = activeAxis,
                direction = dir,
                flyOutPx = geometry.flyOutPx(activeAxis, dir),
            )
        } else {
            SwipeReleaseDecision(
                action = SwipeReleaseAction.SNAP_BACK,
                axis = activeAxis,
            )
        }
        reset()
        return decision
    }

    fun onCancel(): SwipeReleaseDecision {
        if (!armed) return SwipeReleaseDecision(SwipeReleaseAction.NONE)
        val wasDragging = dragging
        val activeAxis = axis
        reset()
        return if (wasDragging) {
            SwipeReleaseDecision(SwipeReleaseAction.SNAP_BACK, activeAxis)
        } else {
            SwipeReleaseDecision(SwipeReleaseAction.NONE)
        }
    }

    fun reset() {
        armed = false
        dragging = false
        axis = SwipeAxis.NONE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        sampleCount = 0
    }

    private fun computeTransform(dx: Float, dy: Float): SwipeDragTransform {
        val tx = if (axis == SwipeAxis.HORIZONTAL) dx else 0f
        val ty = if (axis == SwipeAxis.VERTICAL) dy else 0f
        val offset = if (axis == SwipeAxis.HORIZONTAL) dx else dy
        val dismissDist = when (axis) {
            SwipeAxis.HORIZONTAL -> geometry.horizontalDismissDistance
            SwipeAxis.VERTICAL -> geometry.verticalDismissDistance
            SwipeAxis.NONE -> 1f
        }.coerceAtLeast(1f)
        val progress = (abs(offset) / dismissDist).coerceIn(0f, 1.2f)
        val alpha = (1f - progress * 0.85f).coerceIn(0.15f, 1f)
        return SwipeDragTransform(tx, ty, alpha)
    }

    private fun recordSample(x: Float, y: Float, timeMs: Long) {
        if (sampleCount > 0 && sampleTimes[sampleCount - 1] == timeMs) {
            sampleXs[sampleCount - 1] = x
            sampleYs[sampleCount - 1] = y
            return
        }
        if (sampleCount < SAMPLE_CAPACITY) {
            sampleTimes[sampleCount] = timeMs
            sampleXs[sampleCount] = x
            sampleYs[sampleCount] = y
            sampleCount++
        } else {
            for (i in 1 until SAMPLE_CAPACITY) {
                sampleTimes[i - 1] = sampleTimes[i]
                sampleXs[i - 1] = sampleXs[i]
                sampleYs[i - 1] = sampleYs[i]
            }
            sampleTimes[SAMPLE_CAPACITY - 1] = timeMs
            sampleXs[SAMPLE_CAPACITY - 1] = x
            sampleYs[SAMPLE_CAPACITY - 1] = y
        }
    }

    private fun computeVelocity(activeAxis: SwipeAxis, nowMs: Long): Float {
        if (sampleCount < 2) return 0f
        val latestIdx = sampleCount - 1
        var oldestIdx = latestIdx - 1
        while (oldestIdx > 0 && (nowMs - sampleTimes[oldestIdx - 1]) <= VELOCITY_WINDOW_MS) {
            oldestIdx--
        }
        val dtMs = sampleTimes[latestIdx] - sampleTimes[oldestIdx]
        if (dtMs <= 0L) return 0f
        val delta = when (activeAxis) {
            SwipeAxis.HORIZONTAL -> sampleXs[latestIdx] - sampleXs[oldestIdx]
            SwipeAxis.VERTICAL -> sampleYs[latestIdx] - sampleYs[oldestIdx]
            SwipeAxis.NONE -> 0f
        }
        return (delta * 1000f) / dtMs.toFloat()
    }

    companion object {
        private const val SAMPLE_CAPACITY = 6
        private const val VELOCITY_WINDOW_MS = 90L
    }
}

/**
 * Intercepts swipe gestures on Gboard's paste shortcut pills inside SoftKeyboardView:
 * - Native idle paste chip in ProactiveSuggestionsHolderView (animates the pill container
 *   ProactiveSuggestionsClippableHolderView cleanly across the header strip).
 * - In-strip synthetic paste chip in LatinFixedCountCandidatesHolderView (animates the
 *   candidate SoftKeyView and cleanly resets transforms before slot reuse).
 *
 * Short taps pass straight through untouched so tap-to-paste behaves identically to stock Gboard.
 */
internal class PasteChipSwipeController(
    private val autoPasteProvider: () -> AutoPasteController?,
    private val onDismissStarted: (clipId: Int) -> Unit,
    private val onDismissCompleted: (clipId: Int, wasInStripSlot: Boolean) -> Unit,
) {
    private data class SwipeTarget(
        val hostView: View,
        val hitView: View,
        val animatedView: View,
        val clipId: Int,
        val isRecycledSlot: Boolean,
        val allowHorizontal: Boolean,
    )

    private data class PendingDismiss(
        val animatedViewRef: WeakReference<View>,
        val hitViewRef: WeakReference<View>,
        val clipId: Int,
        val isRecycledSlot: Boolean,
        var completed: Boolean = false,
    )

    private val state = PasteChipSwipeState()
    private val interpolator = DecelerateInterpolator()
    private var activeTarget: SwipeTarget? = null
    private var pendingDismiss: PendingDismiss? = null
    private var lastTransformedHolderRef: WeakReference<View>? = null
    private var cachedHostRef: WeakReference<View>? = null
    private var cachedCandidateHolderRef: WeakReference<ViewGroup>? = null

    var isForwardingCancel: Boolean = false
        private set

    fun isActivelyDragging(hostView: View): Boolean =
        state.dragging && activeTarget?.hostView === hostView

    fun onNewClipShown() {
        val pending = pendingDismiss
        if (pending != null && !pending.completed) {
            pending.completed = true
            pendingDismiss = null
            val view = pending.animatedViewRef.get()
            if (view != null) {
                view.animate().cancel()
                resetViewTransform(view)
            }
            // Complete only if the live clip still matches the old dismissed clipId;
            // if a brand-new clip arrived, completeUserDismiss() is a safe no-op.
            onDismissCompleted(pending.clipId, pending.isRecycledSlot)
        }
        lastTransformedHolderRef?.get()?.let { holder ->
            resetViewTransform(holder)
        }
        lastTransformedHolderRef = null
    }

    fun flushAndReset() {
        if (state.armed) {
            val target = activeTarget
            state.reset()
            activeTarget = null
            if (target != null) {
                target.animatedView.animate().cancel()
                resetViewTransform(target.animatedView)
            }
        }
        val pending = pendingDismiss
        if (pending != null && !pending.completed) {
            finishPendingDismiss(pending)
        }
        lastTransformedHolderRef?.get()?.let { holder ->
            resetViewTransform(holder)
        }
        lastTransformedHolderRef = null
    }

    fun onTouch(softKeyboardView: View, ev: MotionEvent): Boolean {
        if (isForwardingCancel) return false
        return when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleDown(softKeyboardView, ev)
            MotionEvent.ACTION_MOVE -> handleMove(softKeyboardView, ev)
            MotionEvent.ACTION_POINTER_DOWN -> handlePointerDown()
            MotionEvent.ACTION_POINTER_UP -> handlePointerUp(softKeyboardView, ev)
            MotionEvent.ACTION_UP -> handleUp(softKeyboardView, ev)
            MotionEvent.ACTION_CANCEL -> handleCancel()
            else -> state.dragging && activeTarget?.hostView === softKeyboardView
        }
    }

    private fun handleDown(host: View, ev: MotionEvent): Boolean {
        disarmCurrent(snapBack = false)
        val ap = autoPasteProvider() ?: return false
        if (!ap.hasActiveClip() && ap.cachedClipInfo() == null) return false

        val target = findTouchedTarget(host, ev.getRawX(0), ev.getRawY(0), ap) ?: return false
        target.animatedView.animate().cancel()
        val ctx = host.context
        val density = ctx.resources.displayMetrics.density.coerceAtLeast(1f)
        val touchSlop = runCatching {
            ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
        }.getOrDefault(8f * density).coerceAtLeast(6f * density)

        val pointerId = ev.getPointerId(0)
        val geometry = SwipeGeometry(
            viewWidth = target.animatedView.width.toFloat().coerceAtLeast(1f),
            viewHeight = target.animatedView.height.toFloat().coerceAtLeast(1f),
            density = density,
            touchSlop = touchSlop,
            allowHorizontal = target.allowHorizontal,
        )
        activeTarget = target
        state.onDown(ev.getRawX(0), ev.getRawY(0), pointerId, ev.eventTime, geometry)
        return false
    }

    private fun handleMove(host: View, ev: MotionEvent): Boolean {
        val target = activeTarget ?: return false
        if (target.hostView !== host || !state.armed) return false
        val idx = ev.findPointerIndex(state.activePointerId)
        if (idx < 0) return handleCancel()

        val (outcome, transform) = state.onMove(ev.getRawX(idx), ev.getRawY(idx), ev.eventTime)
        return when (outcome) {
            SwipeMoveOutcome.PENDING -> false
            SwipeMoveOutcome.DISARM -> {
                activeTarget = null
                false
            }
            SwipeMoveOutcome.LOCKED_DRAG -> {
                sendSyntheticCancel(host)
                if (transform != null) applyTransform(target.animatedView, transform)
                true
            }
            SwipeMoveOutcome.DRAGGING -> {
                if (transform != null) applyTransform(target.animatedView, transform)
                true
            }
        }
    }

    private fun handlePointerDown(): Boolean {
        if (!state.armed) return false
        if (state.onPointerDown()) {
            activeTarget = null
            return false
        }
        return true
    }

    private fun handlePointerUp(host: View, ev: MotionEvent): Boolean {
        val target = activeTarget ?: return false
        if (target.hostView !== host || !state.armed) return false
        val liftedIdx = ev.actionIndex
        if (ev.getPointerId(liftedIdx) == state.activePointerId) {
            return finishUp(host, target, ev.getRawX(liftedIdx), ev.getRawY(liftedIdx), ev.eventTime)
        }
        return state.dragging
    }

    private fun handleUp(host: View, ev: MotionEvent): Boolean {
        val target = activeTarget ?: return false
        if (target.hostView !== host || !state.armed) return false
        val idx = ev.findPointerIndex(state.activePointerId).takeIf { it >= 0 } ?: 0
        return finishUp(host, target, ev.getRawX(idx), ev.getRawY(idx), ev.eventTime)
    }

    private fun finishUp(
        host: View,
        target: SwipeTarget,
        rawX: Float,
        rawY: Float,
        timeMs: Long,
    ): Boolean {
        val decision = state.onUp(rawX, rawY, timeMs)
        activeTarget = null
        return when (decision.action) {
            SwipeReleaseAction.NONE -> false
            SwipeReleaseAction.SNAP_BACK -> {
                animateSnapBack(target.animatedView)
                true
            }
            SwipeReleaseAction.DISMISS -> {
                commitDismiss(host, target, decision)
                true
            }
        }
    }

    private fun handleCancel(): Boolean {
        val target = activeTarget
        val decision = state.onCancel()
        activeTarget = null
        if (decision.action == SwipeReleaseAction.SNAP_BACK && target != null) {
            animateSnapBack(target.animatedView)
            return true
        }
        return false
    }

    private fun disarmCurrent(snapBack: Boolean) {
        val target = activeTarget
        val wasDragging = state.dragging
        state.reset()
        activeTarget = null
        if (snapBack && wasDragging && target != null) {
            animateSnapBack(target.animatedView)
        }
    }

    private fun applyTransform(view: View, transform: SwipeDragTransform) {
        view.translationX = transform.translationX
        view.translationY = transform.translationY
        view.alpha = transform.alpha
    }

    private fun animateSnapBack(view: View) {
        view.animate()
            .translationX(0f)
            .translationY(0f)
            .alpha(1f)
            .setDuration(SNAP_BACK_MS)
            .setInterpolator(interpolator)
            .setListener(null)
            .start()
    }

    private fun commitDismiss(host: View, target: SwipeTarget, decision: SwipeReleaseDecision) {
        runCatching { host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        val ap = autoPasteProvider()
        ap?.beginUserDismiss(target.clipId)
        onDismissStarted(target.clipId)

        val pending = PendingDismiss(
            animatedViewRef = WeakReference(target.animatedView),
            hitViewRef = WeakReference(target.hitView),
            clipId = target.clipId,
            isRecycledSlot = target.isRecycledSlot,
        )
        pendingDismiss = pending
        if (!target.isRecycledSlot) {
            lastTransformedHolderRef = WeakReference(target.animatedView)
        }

        val anim = target.animatedView.animate()
            .alpha(0f)
            .setDuration(FLY_OUT_MS)
            .setInterpolator(interpolator)
        when (decision.axis) {
            SwipeAxis.HORIZONTAL -> anim.translationX(decision.flyOutPx)
            SwipeAxis.VERTICAL -> anim.translationY(decision.flyOutPx)
            SwipeAxis.NONE -> Unit
        }
        anim.setListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                finishPendingDismiss(pending)
            }

            override fun onAnimationCancel(animation: Animator) {
                finishPendingDismiss(pending)
            }
        }).start()
    }

    private fun finishPendingDismiss(pending: PendingDismiss) {
        if (pending.completed) return
        pending.completed = true
        if (pendingDismiss === pending) pendingDismiss = null

        val animatedView = pending.animatedViewRef.get()
        val hitView = pending.hitViewRef.get()
        animatedView?.animate()?.setListener(null)

        if (pending.isRecycledSlot) {
            if (animatedView != null) {
                animatedView.visibility = View.INVISIBLE
                resetViewTransform(animatedView)
            }
            onDismissCompleted(pending.clipId, true)
            return
        }

        onDismissCompleted(pending.clipId, false)
        if (animatedView != null) {
            if (hitView == null || !hitView.isAttachedToWindow || hitView.parent == null) {
                resetViewTransform(animatedView)
                if (lastTransformedHolderRef?.get() === animatedView) {
                    lastTransformedHolderRef = null
                }
            } else {
                animatedView.post {
                    resetViewTransform(animatedView)
                    if (lastTransformedHolderRef?.get() === animatedView) {
                        lastTransformedHolderRef = null
                    }
                }
            }
        }
    }

    private fun resetViewTransform(view: View) {
        view.translationX = 0f
        view.translationY = 0f
        view.alpha = 1f
    }

    private fun sendSyntheticCancel(host: View) {
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        isForwardingCancel = true
        try {
            host.dispatchTouchEvent(cancel)
        } finally {
            isForwardingCancel = false
            cancel.recycle()
        }
    }

    private fun findTouchedTarget(
        host: View,
        rawX: Float,
        rawY: Float,
        autoPaste: AutoPasteController,
    ): SwipeTarget? {
        val clipId = autoPaste.activeFirstClipId()
        // 1. Native idle paste pill inside ProactiveSuggestionsHolderView.
        val nativeChips = autoPaste.activeChipViews()
        for (chip in nativeChips) {
            if (!isDescendantOf(chip, host)) continue
            val holder = findProactiveAnimatedContainer(chip, host)
            if (isRawPointInside(holder, rawX, rawY) || isRawPointInside(chip, rawX, rawY)) {
                val allowHorizontal = !canAncestorHorizontalScroll(chip, holder)
                return SwipeTarget(
                    hostView = host,
                    hitView = chip,
                    animatedView = holder,
                    clipId = clipId,
                    isRecycledSlot = false,
                    allowHorizontal = allowHorizontal,
                )
            }
        }

        // 2. Synthetic in-strip paste pill inside LatinFixedCountCandidatesHolderView.
        val label = autoPaste.cachedClipInfo()?.chipLabel ?: return null
        val holder = findCandidateHolder(host) ?: return null
        if (!holder.isShown || !isRawPointInside(holder, rawX, rawY)) return null
        val hitSlot = findTouchedPasteCandidateSlot(holder, rawX, rawY, label) ?: return null
        return SwipeTarget(
            hostView = host,
            hitView = hitSlot,
            animatedView = hitSlot,
            clipId = clipId,
            isRecycledSlot = true,
            allowHorizontal = true,
        )
    }

    private fun findProactiveAnimatedContainer(chip: View, host: View): View {
        var cur: View? = chip
        var fallbackScroll: View? = null
        while (cur != null && cur !== host) {
            val name = cur.javaClass.simpleName
            if (name == "ProactiveSuggestionsClippableHolderView") {
                return cur
            }
            if (cur is HorizontalScrollView) {
                fallbackScroll = cur
            }
            if (name == "ProactiveSuggestionsHolderView") {
                return fallbackScroll ?: chip
            }
            cur = cur.parent as? View
        }
        return fallbackScroll ?: chip
    }

    private fun canAncestorHorizontalScroll(chip: View, stopAt: View): Boolean {
        var cur: View? = chip.parent as? View
        while (cur != null) {
            if (cur is HorizontalScrollView) {
                return cur.canScrollHorizontally(-1) || cur.canScrollHorizontally(1)
            }
            if (cur === stopAt) break
            cur = cur.parent as? View
        }
        return false
    }

    private fun findCandidateHolder(host: View): ViewGroup? {
        if (cachedHostRef?.get() === host) {
            val cached = cachedCandidateHolderRef?.get()
            if (cached != null && cached.isAttachedToWindow) return cached
        }
        val found = findViewBySimpleName(host, "LatinFixedCountCandidatesHolderView")
        if (found != null) {
            cachedHostRef = WeakReference(host)
            cachedCandidateHolderRef = WeakReference(found)
        }
        return found
    }

    private fun findViewBySimpleName(node: View, simpleName: String): ViewGroup? {
        if (node is ViewGroup) {
            if (node.javaClass.simpleName == simpleName) return node
            for (i in 0 until node.childCount) {
                val found = findViewBySimpleName(node.getChildAt(i), simpleName)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findTouchedPasteCandidateSlot(
        node: ViewGroup,
        rawX: Float,
        rawY: Float,
        expectedLabel: String,
    ): View? {
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i)
            if (!child.isShown || child.width <= 0 || child.height <= 0) continue
            if (!isRawPointInside(child, rawX, rawY)) continue
            if (child.javaClass.simpleName == "SoftKeyView") {
                val text = findFirstTextViewText(child)
                if (text != null && (text == expectedLabel || text.startsWith("${AutoPasteController.CLIP_ICON} "))) {
                    return child
                }
            } else if (child is ViewGroup) {
                val nested = findTouchedPasteCandidateSlot(child, rawX, rawY, expectedLabel)
                if (nested != null) return nested
            }
        }
        return null
    }

    private fun findFirstTextViewText(node: View): String? {
        if (node is TextView) {
            val t = node.text?.toString()
            if (!t.isNullOrEmpty()) return t
        }
        if (node is ViewGroup) {
            for (i in 0 until node.childCount) {
                val found = findFirstTextViewText(node.getChildAt(i))
                if (!found.isNullOrEmpty()) return found
            }
        }
        return null
    }

    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        var p = view.parent
        while (p is View) {
            if (p === ancestor) return true
            p = p.parent
        }
        return false
    }

    private fun isRawPointInside(view: View, rawX: Float, rawY: Float): Boolean {
        if (!view.isShown || view.width <= 0 || view.height <= 0) return false
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        var sx = 1f
        var sy = 1f
        var cur: View? = view
        while (cur != null) {
            sx *= cur.scaleX
            sy *= cur.scaleY
            cur = cur.parent as? View
        }
        val right = loc[0] + view.width * abs(sx)
        val bottom = loc[1] + view.height * abs(sy)
        return rawX >= loc[0] && rawX <= right && rawY >= loc[1] && rawY <= bottom
    }

    companion object {
        private const val FLY_OUT_MS = 120L
        private const val SNAP_BACK_MS = 150L
    }
}
