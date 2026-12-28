package com.ez.gboardw.hook

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import java.lang.ref.WeakReference

/**
 * Ultra-lightweight 3 dp Material You top-edge progress indicator docked along Gboard's header
 * while Gboard loads a switched language engine. Creates ZERO suggestion-strip overlay views —
 * all Vietnamese suggestions render natively through Gboard's own candidate strip via
 * [NativeCandidateBridge].
 */
internal class SuggestionStripBar {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hostViewRef: WeakReference<FrameLayout>? = null
    private var headerHolderRef: WeakReference<ViewGroup>? = null
    private var candidateHolderRef: WeakReference<ViewGroup>? = null
    private var loadingTrack: FrameLayout? = null
    private var loadingThumb: View? = null
    private var loadingAnimator: ObjectAnimator? = null
    private var loadingActive = false

    private var idsResolved = false
    private var headerId = 0
    private var lastAttachReason = "unattached"
    @Volatile private var cachedSlots: Int = NativeCandidateBridge.DEFAULT_VISIBLE_SLOTS

    private val loadingTimeoutRunnable = Runnable { clearLanguageLoading() }
    private val loadingDelayRunnable = Runnable { showLanguageLoadingNow() }

    fun needsAttach(): Boolean {
        val track = loadingTrack ?: return true
        val header = headerHolderRef?.get() ?: return true
        val host = hostViewRef?.get() ?: return true
        return track.parent !== host || !track.isAttachedToWindow || !header.isAttachedToWindow
    }

    fun attach(root: View): Boolean {
        val ctx = root.context
        resolveIds(ctx)

        val headerHolder = findHeaderHolder(root)
        if (headerHolder == null) {
            lastAttachReason = "no_header:${root.javaClass.simpleName}"
            return false
        }
        val baseArea = findOverlayHost(headerHolder)
        if (baseArea == null) {
            lastAttachReason = "no_frame:${headerHolder.parent?.javaClass?.simpleName}"
            return false
        }

        if (hostViewRef?.get() === baseArea && headerHolderRef?.get() === headerHolder && loadingTrack?.parent === baseArea) {
            return true
        }

        detach()

        val track = buildLoadingBar(ctx)
        val trackLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(ctx, 3).coerceAtLeast(3),
            Gravity.TOP,
        )
        baseArea.addView(track, trackLp)

        hostViewRef = WeakReference(baseArea)
        headerHolderRef = WeakReference(headerHolder)
        loadingTrack = track
        lastAttachReason = "ok"
        candidateSlotCount()
        return true
    }

    fun detach() {
        clearLanguageLoading()
        val track = loadingTrack
        (track?.parent as? ViewGroup)?.removeView(track)
        hostViewRef = null
        headerHolderRef = null
        candidateHolderRef = null
        loadingTrack = null
        loadingThumb = null
    }

    /** Thread-safe cached slot count for off-main callers (never walks Android Views). */
    fun cachedSlotCount(): Int = cachedSlots

    /**
     * Returns the visible candidate slot count of Gboard's LatinFixedCountCandidatesHolderView
     * (typically 3 on phones, 5 on unfolded foldables/tablets), defaulting to 3 when unattached.
     */
    fun candidateSlotCount(): Int {
        val cached = candidateHolderRef?.get()
        if (cached != null && cached.isAttachedToWindow && cached.childCount >= 2) {
            return cached.childCount.coerceIn(2, 9).also { cachedSlots = it }
        }
        val header = headerHolderRef?.get() ?: return cachedSlots
        val found = findCandidateHolder(header) ?: return cachedSlots
        candidateHolderRef = WeakReference(found)
        if (found.childCount < 2) return cachedSlots
        return found.childCount.coerceIn(2, 9).also { cachedSlots = it }
    }

    private fun findCandidateHolder(node: View): ViewGroup? {
        if (node is ViewGroup) {
            if (node.javaClass.simpleName == "LatinFixedCountCandidatesHolderView") return node
            for (i in 0 until node.childCount) {
                val found = findCandidateHolder(node.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    fun showLanguageLoading(delayMs: Long = 0L) {
        mainHandler.removeCallbacks(loadingDelayRunnable)
        if (delayMs > 0L) {
            mainHandler.postDelayed(loadingDelayRunnable, delayMs)
        } else {
            showLanguageLoadingNow()
        }
    }

    private fun showLanguageLoadingNow() {
        val track = loadingTrack ?: return
        val thumb = loadingThumb ?: return
        val host = hostViewRef?.get() ?: return
        if (!track.isAttachedToWindow || !host.isAttachedToWindow) return
        val header = headerHolderRef?.get()
        val ctx = track.context
        (thumb.background as? GradientDrawable)?.setColor(resolveAccent(ctx))

        val lp = track.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && header != null) {
            val topInset = topInAncestor(header, host) ?: header.top
            if (lp.topMargin != topInset) {
                lp.topMargin = topInset
                track.layoutParams = lp
            }
        }
        val width = (header?.width ?: host.width).coerceAtLeast(dp(ctx, 200))
        val thumbW = (width * 0.34f).toInt().coerceAtLeast(dp(ctx, 64))
        val tlp = thumb.layoutParams as FrameLayout.LayoutParams
        if (tlp.width != thumbW) {
            tlp.width = thumbW
            thumb.layoutParams = tlp
        }

        loadingActive = true
        track.visibility = View.VISIBLE
        track.bringToFront()

        loadingAnimator?.cancel()
        loadingAnimator = ObjectAnimator.ofFloat(
            thumb, View.TRANSLATION_X, -thumbW.toFloat(), width.toFloat()
        ).apply {
            duration = 680L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        mainHandler.removeCallbacks(loadingTimeoutRunnable)
        mainHandler.postDelayed(loadingTimeoutRunnable, LOADING_SAFETY_TIMEOUT_MS)
    }

    fun clearLanguageLoading() {
        mainHandler.removeCallbacks(loadingDelayRunnable)
        if (!loadingActive && loadingAnimator == null) return
        loadingActive = false
        mainHandler.removeCallbacks(loadingTimeoutRunnable)
        loadingAnimator?.cancel()
        loadingAnimator = null
        loadingTrack?.visibility = View.GONE
    }

    fun debugState(): String {
        val header = headerHolderRef?.get()
        val host = hostViewRef?.get()
        return if (loadingTrack == null || header == null || host == null) {
            lastAttachReason
        } else {
            "ok host=${host.javaClass.simpleName} hdr=${header.width}x${header.height} loading=$loadingActive"
        }
    }

    private fun resolveIds(ctx: Context) {
        if (idsResolved) return
        idsResolved = true
        val res = ctx.resources
        headerId = res.getIdentifier("keyboard_header_view_holder", "id", EngineHook.TARGET)
    }

    private fun findHeaderHolder(root: View): ViewGroup? {
        if (headerId != 0) {
            val byId = root.findViewById<View>(headerId) as? ViewGroup
            if (byId != null) return byId
        }
        val base = root.findViewWithTag<View>(".keyboard-base-area") as? ViewGroup
        if (base != null) return findKeyboardViewHolder(base)
        return findKeyboardViewHolder(root)
    }

    private fun findKeyboardViewHolder(node: View): ViewGroup? {
        if (node is ViewGroup) {
            if (node.javaClass.simpleName == "KeyboardViewHolder") return node
            for (i in 0 until node.childCount) {
                val found = findKeyboardViewHolder(node.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun findOverlayHost(headerHolder: ViewGroup): FrameLayout? {
        var p = headerHolder.parent
        while (p is View) {
            if (p is FrameLayout) return p
            p = p.parent
        }
        return null
    }

    private fun buildLoadingBar(ctx: Context): FrameLayout {
        val track = FrameLayout(ctx).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        val thumb = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 2).toFloat()
                setColor(resolveAccent(ctx))
            }
        }
        track.addView(thumb, FrameLayout.LayoutParams(dp(ctx, 80), ViewGroup.LayoutParams.MATCH_PARENT))
        loadingThumb = thumb
        return track
    }

    private fun topInAncestor(view: View, ancestor: View): Int? {
        var y = view.top
        var p = view.parent
        while (p is View && p !== ancestor) {
            y += p.top
            p = p.parent
        }
        return if (p === ancestor) y else null
    }

    private fun resolveAccent(ctx: Context): Int {
        val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val resId = if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600
        val fallback = if (dark) 0xFFB7CAFF.toInt() else 0xFF1A73E8.toInt()
        return runCatching { ctx.getColor(resId) }.getOrDefault(fallback)
    }

    private fun dp(ctx: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), ctx.resources.displayMetrics).toInt()

    companion object {
        private const val LOADING_SAFETY_TIMEOUT_MS = 1_800L
    }
}

/**
 * Coordinates host language switch settlement against delayed loading indicators so a switch
 * that already settled synchronously inside `setCurrentEntry` never posts a stale 1.8 s
 * loading bar on an idle keyboard.
 */
internal class LanguageSwitchLoaderGate {
    private val lock = Any()
    @Volatile private var settledGen = 0L

    fun begin(): Long = synchronized(lock) { settledGen }

    fun markSettled(): Long = synchronized(lock) { ++settledGen }

    fun isPending(token: Long): Boolean = synchronized(lock) { settledGen == token }

    inline fun runSwitch(
        switchCall: () -> Boolean,
        onStillPending: (Long) -> Unit,
    ): Boolean {
        val token = begin()
        val switched = switchCall()
        if (switched && isPending(token)) {
            onStillPending(token)
        }
        return switched
    }
}
