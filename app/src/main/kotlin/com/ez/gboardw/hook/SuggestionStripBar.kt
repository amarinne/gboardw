package com.ez.gboardw.hook

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * Native-themed Vietnamese suggestion overlay docked cleanly inside Gboard's header slot:
 * - Only visible while Vietnamese suggestions are active; completely View.GONE when idle or in
 *   non-VN languages so Gboard's toolbar and native auto-paste chip stay 100% uncovered.
 * - When Gboard's native ProactiveSuggestionsHolderView paste chip IS visible during VN typing,
 *   coexists side-by-side (3 VN chips on the left, Gboard's own native paste chip untouched on the right).
 * - Renders a sleek 3 dp Material You indeterminate top-edge progress bar while Gboard loads a
 *   switched language engine, auto-clearing as soon as the new keyboard body swaps in.
 */
internal class SuggestionStripBar(
    private val onSuggestionTap: (SuggestionItem) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hostViewRef: WeakReference<FrameLayout>? = null
    private var headerHolderRef: WeakReference<ViewGroup>? = null
    private var bodyHolderRef: WeakReference<ViewGroup>? = null
    private var stripRoot: LinearLayout? = null
    private var scrollView: HorizontalScrollView? = null
    private var candidateRow: LinearLayout? = null
    private var loadingTrack: FrameLayout? = null
    private var loadingThumb: View? = null
    private var loadingAnimator: ObjectAnimator? = null
    private var loadingActive = false

    private val chipPool = ArrayList<TextView>(MAX_CHIPS)
    private val dividerPool = ArrayList<View>(MAX_CHIPS - 1)
    private val boundItems = arrayOfNulls<SuggestionItem>(MAX_CHIPS)

    private var idsResolved = false
    private var headerId = 0
    private var bodyId = 0
    private var accessMenuId = 0
    private var powerKeyId = 0
    private var voiceKeyId = 0
    private var exprHeaderId = 0
    private var clipBackId = 0
    private var proactiveId = 0
    private var proactiveStripId = 0

    // Saved original layout of Gboard's native proactive chip while docked beside VN suggestions.
    private var adjustedProactiveChildRef: WeakReference<View>? = null
    private var savedProactiveGravity = Gravity.CENTER
    private var adjustedProactiveTextRef: WeakReference<TextView>? = null
    private var savedProactiveTextMaxWidth = Int.MAX_VALUE

    private var currentSuggestions: List<SuggestionItem> = emptyList()
    private var cachedPalette: Palette? = null
    private var lastSurfaceColor: Int? = null
    private var lastAttachReason = "unattached"
    private var lastStartInset = 0
    private var lastEndInset = 0
    private var nativePasteVisible = false

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        syncBoundsAndVisibility()
    }

    private val bodyHierarchyListener = object : ViewGroup.OnHierarchyChangeListener {
        override fun onChildViewAdded(parent: View?, child: View?) {
            if (loadingActive) clearLanguageLoading()
        }
        override fun onChildViewRemoved(parent: View?, child: View?) {}
    }

    private val loadingTimeoutRunnable = Runnable { clearLanguageLoading() }

    fun needsAttach(): Boolean {
        val bar = stripRoot ?: return true
        val header = headerHolderRef?.get() ?: return true
        val host = hostViewRef?.get() ?: return true
        return bar.parent !== host || !bar.isAttachedToWindow || !header.isAttachedToWindow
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
        val bodyHolder = findBodyHolder(root, headerHolder)

        if (hostViewRef?.get() === baseArea && headerHolderRef?.get() === headerHolder && stripRoot?.parent === baseArea) {
            if (bodyHolder != null && bodyHolderRef?.get() !== bodyHolder) {
                bodyHolderRef?.get()?.setOnHierarchyChangeListener(null)
                bodyHolderRef = WeakReference(bodyHolder)
            }
            syncBoundsAndVisibility()
            return true
        }

        detach()

        val bar = buildStripView(ctx)
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(ctx, 42),
            Gravity.TOP,
        )
        baseArea.addView(bar, params)

        val track = buildLoadingBar(ctx)
        val trackLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(ctx, 3).coerceAtLeast(3),
            Gravity.TOP,
        )
        baseArea.addView(track, trackLp)

        hostViewRef = WeakReference(baseArea)
        headerHolderRef = WeakReference(headerHolder)
        bodyHolderRef = bodyHolder?.let(::WeakReference)
        headerHolder.addOnLayoutChangeListener(layoutListener)
        stripRoot = bar
        loadingTrack = track
        lastSurfaceColor = null
        cachedPalette = null
        lastAttachReason = "ok"
        applyTheme(ctx)
        render()
        return true
    }

    fun detach() {
        restoreProactiveChip()
        clearLanguageLoading()
        headerHolderRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        val bar = stripRoot
        (bar?.parent as? ViewGroup)?.removeView(bar)
        val track = loadingTrack
        (track?.parent as? ViewGroup)?.removeView(track)
        hostViewRef = null
        headerHolderRef = null
        bodyHolderRef = null
        stripRoot = null
        scrollView = null
        candidateRow = null
        loadingTrack = null
        loadingThumb = null
        chipPool.clear()
        dividerPool.clear()
        boundItems.fill(null)
    }

    fun update(suggestions: List<SuggestionItem>) {
        currentSuggestions = suggestions
        render()
    }

    fun refreshThemeAndBounds() {
        val bar = stripRoot ?: return
        lastSurfaceColor = null
        cachedPalette = null
        applyTheme(bar.context)
        syncBoundsAndVisibility()
    }

    fun showLanguageLoading() {
        val track = loadingTrack ?: return
        val thumb = loadingThumb ?: return
        val host = hostViewRef?.get() ?: return
        val header = headerHolderRef?.get()
        val ctx = track.context
        val palette = cachedPalette ?: resolvePalette(ctx).also { cachedPalette = it }
        (thumb.background as? GradientDrawable)?.setColor(palette.loadingAccent)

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
        bodyHolderRef?.get()?.setOnHierarchyChangeListener(bodyHierarchyListener)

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
        if (!loadingActive && loadingAnimator == null) return
        loadingActive = false
        mainHandler.removeCallbacks(loadingTimeoutRunnable)
        bodyHolderRef?.get()?.setOnHierarchyChangeListener(null)
        loadingAnimator?.cancel()
        loadingAnimator = null
        loadingTrack?.visibility = View.GONE
    }

    fun debugState(): String {
        val bar = stripRoot
        val header = headerHolderRef?.get()
        val host = hostViewRef?.get()
        return if (bar == null || header == null || host == null) {
            lastAttachReason
        } else {
            val lp = bar.layoutParams as? FrameLayout.LayoutParams
            "ok host=${host.javaClass.simpleName} hdr=${header.width}x${header.height}@${lp?.topMargin ?: -1} " +
                "insets=${lastStartInset}/${lastEndInset} vis=${bar.visibility} " +
                "items=${currentSuggestions.size} nativePaste=$nativePasteVisible loading=$loadingActive"
        }
    }

    private fun resolveIds(ctx: Context) {
        if (idsResolved) return
        idsResolved = true
        val res = ctx.resources
        headerId = res.getIdentifier("keyboard_header_view_holder", "id", EngineHook.TARGET)
        bodyId = res.getIdentifier("keyboard_body_view_holder", "id", EngineHook.TARGET)
        accessMenuId = res.getIdentifier("key_pos_header_access_points_menu", "id", EngineHook.TARGET)
        powerKeyId = res.getIdentifier("key_pos_header_power_key", "id", EngineHook.TARGET)
        voiceKeyId = res.getIdentifier("key_pos_header_voice", "id", EngineHook.TARGET)
        exprHeaderId = res.getIdentifier("keyboard_expression_header_container", "id", EngineHook.TARGET)
        clipBackId = res.getIdentifier("key_pos_clipboard_back_to_default", "id", EngineHook.TARGET)
        proactiveId = res.getIdentifier("key_pos_proactive_suggestions", "id", EngineHook.TARGET)
        proactiveStripId = res.getIdentifier("key_pos_proactive_suggestions_strip", "id", EngineHook.TARGET)
    }

    private fun findHeaderHolder(root: View): ViewGroup? {
        if (headerId != 0) {
            val byId = root.findViewById<View>(headerId) as? ViewGroup
            if (byId != null) return byId
        }
        val base = root.findViewWithTag<View>(".keyboard-base-area") as? ViewGroup
        if (base != null) {
            return findKeyboardViewHolder(base, exclude = null)
        }
        return findKeyboardViewHolder(root, exclude = null)
    }

    private fun findBodyHolder(root: View, headerHolder: ViewGroup): ViewGroup? {
        if (bodyId != 0) {
            val byId = root.findViewById<View>(bodyId) as? ViewGroup
            if (byId != null && byId !== headerHolder) return byId
        }
        val parent = headerHolder.parent as? ViewGroup
        if (parent != null) {
            for (i in 0 until parent.childCount) {
                val child = parent.getChildAt(i) as? ViewGroup ?: continue
                if (child !== headerHolder && child.javaClass.simpleName == "KeyboardViewHolder") {
                    return child
                }
            }
        }
        return findKeyboardViewHolder(root, exclude = headerHolder)
    }

    private fun findKeyboardViewHolder(node: View, exclude: View?): ViewGroup? {
        if (node is ViewGroup) {
            if (node !== exclude && node.javaClass.simpleName == "KeyboardViewHolder") return node
            for (i in 0 until node.childCount) {
                val found = findKeyboardViewHolder(node.getChildAt(i), exclude)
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
                setColor(0xFF8AB4F8.toInt())
            }
        }
        track.addView(thumb, FrameLayout.LayoutParams(dp(ctx, 80), ViewGroup.LayoutParams.MATCH_PARENT))
        loadingThumb = thumb
        return track
    }

    private fun buildStripView(ctx: Context): LinearLayout {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = false
            setPadding(dp(ctx, 2), 0, dp(ctx, 2), 0)
        }

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (idx in 0 until MAX_CHIPS) {
            if (idx > 0) {
                val divider = View(ctx).apply { visibility = View.GONE }
                val divLp = LinearLayout.LayoutParams(dp(ctx, 1), dp(ctx, 18)).apply {
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(divider, divLp)
                dividerPool.add(divider)
            }
            val slotIndex = idx
            val chip = TextView(ctx).apply {
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                visibility = View.GONE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                minWidth = dp(ctx, 32)
                setPadding(dp(ctx, 6), dp(ctx, 4), dp(ctx, 6), dp(ctx, 4))
                isClickable = true
                isFocusable = false
                setOnClickListener {
                    boundItems[slotIndex]?.let(onSuggestionTap)
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                setMargins(dp(ctx, 1), dp(ctx, 4), dp(ctx, 1), dp(ctx, 4))
            }
            row.addView(chip, lp)
            chipPool.add(chip)
        }

        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            addView(row, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        root.addView(scroller, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        scrollView = scroller
        candidateRow = row
        return root
    }

    private fun render() {
        val bar = stripRoot ?: return
        val ctx = bar.context
        val suggestions = currentSuggestions
        if (suggestions.isEmpty()) {
            bar.visibility = View.GONE
            restoreProactiveChip()
            return
        }

        val palette = cachedPalette ?: resolvePalette(ctx).also { cachedPalette = it }
        applyTheme(ctx, palette)

        val header = headerHolderRef?.get()
        val nativeChipReserve = if (header != null) reserveNativePasteChipSpace(header) else 0
        nativePasteVisible = nativeChipReserve > 0

        val maxVisible = if (nativePasteVisible) SUGGESTIONS_WITH_NATIVE_PASTE else MAX_CHIPS
        val count = minOf(suggestions.size, maxVisible, chipPool.size)
        val equalWeight = count in 1..3
        for (i in 0 until chipPool.size) {
            val chip = chipPool[i]
            if (i < count) {
                val item = suggestions[i]
                val prev = boundItems[i]
                boundItems[i] = item
                if (prev?.text != item.text) chip.text = item.text
                if (prev == null || prev.isPrimary != item.isPrimary) {
                    chip.setTextColor(if (item.isPrimary) palette.primaryText else palette.text)
                    chip.typeface = if (item.isPrimary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    chip.background = makeChipRipple(
                        ctx = ctx,
                        fillColor = if (item.isPrimary) palette.primaryChipBg else Color.TRANSPARENT,
                        rippleColor = palette.ripple,
                        radiusDp = 16,
                    )
                }
                val lp = chip.layoutParams as LinearLayout.LayoutParams
                val targetWidth = if (equalWeight) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
                val targetWeight = if (equalWeight) 1f else 0f
                if (lp.width != targetWidth || lp.weight != targetWeight) {
                    lp.width = targetWidth
                    lp.weight = targetWeight
                    chip.layoutParams = lp
                }
                chip.visibility = View.VISIBLE
            } else {
                boundItems[i] = null
                if (chip.visibility != View.GONE) chip.visibility = View.GONE
            }
            if (i > 0) {
                val div = dividerPool[i - 1]
                val targetVis = if (i < count) View.VISIBLE else View.GONE
                if (div.visibility != targetVis) div.visibility = targetVis
            }
        }
        if (count > 0) scrollView?.scrollTo(0, 0)

        syncBoundsAndVisibility()
    }

    private fun syncBoundsAndVisibility() {
        val bar = stripRoot ?: return
        if (currentSuggestions.isEmpty()) {
            bar.visibility = View.GONE
            restoreProactiveChip()
            return
        }
        val header = headerHolderRef?.get() ?: return
        val host = hostViewRef?.get() ?: return
        if (header.visibility != View.VISIBLE || header.height <= 0 || header.width <= 0 || isHostPanelOpen(header)) {
            bar.visibility = View.GONE
            restoreProactiveChip()
            return
        }
        val lp = bar.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            val startInset = computeStartInset(header)
            val baseEndInset = computeEndInset(header)
            val nativeReserve = reserveNativePasteChipSpace(header)
            nativePasteVisible = nativeReserve > 0
            val endInset = baseEndInset + nativeReserve
            lastStartInset = startInset
            lastEndInset = endInset
            val topInset = topInAncestor(header, host) ?: header.top
            val height = header.height
            if (lp.height != height || lp.topMargin != topInset ||
                lp.leftMargin != startInset || lp.rightMargin != endInset) {
                lp.height = height
                lp.topMargin = topInset
                lp.leftMargin = startInset
                lp.rightMargin = endInset
                bar.layoutParams = lp
            }
        }
        if (bar.visibility != View.VISIBLE) bar.visibility = View.VISIBLE
        if (host.indexOfChild(bar) != host.childCount - 1) bar.bringToFront()
        if (loadingActive) loadingTrack?.bringToFront()
    }

    /**
     * When Gboard's native ProactiveSuggestionsHolderView is displaying a native paste chip,
     * right-aligns it cleanly inside its native holder and returns its width so our VN strip
     * sits beside it on the left without ever covering or replacing Gboard's native paste UI.
     */
    private fun reserveNativePasteChipSpace(header: ViewGroup): Int {
        val holder = findProactiveHolder(header) ?: run {
            restoreProactiveChip()
            return 0
        }
        if (!holder.isShown || holder.childCount == 0) {
            restoreProactiveChip()
            return 0
        }
        val child = holder.getChildAt(0)
        if (!child.isShown) {
            restoreProactiveChip()
            return 0
        }
        val ctx = header.context
        val screenDp = ctx.resources.displayMetrics.widthPixels / ctx.resources.displayMetrics.density
        val maxChipTextPx = dp(ctx, if (screenDp < 360f) 66 else 92)
        val maxReservePx = (header.width * 0.34f).toInt().coerceAtLeast(dp(ctx, 76))

        val lp = child.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && lp.gravity != (Gravity.END or Gravity.CENTER_VERTICAL)) {
            if (adjustedProactiveChildRef?.get() !== child) {
                restoreProactiveChip()
                adjustedProactiveChildRef = WeakReference(child)
                savedProactiveGravity = lp.gravity
            }
            lp.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            child.layoutParams = lp
        }
        val tv = findFirstTextView(child)
        if (tv != null && tv.maxWidth > maxChipTextPx) {
            if (adjustedProactiveTextRef?.get() !== tv) {
                adjustedProactiveTextRef = WeakReference(tv)
                savedProactiveTextMaxWidth = tv.maxWidth
            }
            tv.maxWidth = maxChipTextPx
            tv.ellipsize = TextUtils.TruncateAt.END
            tv.isSingleLine = true
        }
        val measured = if (child.width > 0) child.width else dp(ctx, 88)
        return (measured + dp(ctx, 4)).coerceAtMost(maxReservePx)
    }

    private fun restoreProactiveChip() {
        val child = adjustedProactiveChildRef?.get()
        if (child != null) {
            val lp = child.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && lp.gravity != savedProactiveGravity) {
                lp.gravity = savedProactiveGravity
                child.layoutParams = lp
            }
        }
        val tv = adjustedProactiveTextRef?.get()
        if (tv != null && savedProactiveTextMaxWidth != Int.MAX_VALUE) {
            tv.maxWidth = savedProactiveTextMaxWidth
        }
        adjustedProactiveChildRef = null
        adjustedProactiveTextRef = null
        savedProactiveTextMaxWidth = Int.MAX_VALUE
        nativePasteVisible = false
    }

    private fun findProactiveHolder(header: ViewGroup): ViewGroup? {
        if (proactiveId != 0) {
            val v = header.findViewById<View>(proactiveId) as? ViewGroup
            if (v != null && v.childCount > 0) return v
        }
        if (proactiveStripId != 0) {
            val v = header.findViewById<View>(proactiveStripId) as? ViewGroup
            if (v != null && v.childCount > 0) return v
        }
        return findByClassName(header, "ProactiveSuggestionsHolderView")
    }

    private fun findByClassName(node: View, simpleName: String): ViewGroup? {
        if (node is ViewGroup) {
            if (node.javaClass.simpleName == simpleName) return node
            for (i in 0 until node.childCount) {
                val found = findByClassName(node.getChildAt(i), simpleName)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findFirstTextView(node: View): TextView? {
        if (node is TextView && !node.text.isNullOrEmpty()) return node
        if (node is ViewGroup) {
            for (i in 0 until node.childCount) {
                val found = findFirstTextView(node.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun isHostPanelOpen(header: ViewGroup): Boolean {
        val expr = if (exprHeaderId != 0) header.findViewById<View>(exprHeaderId) else null
        if (expr != null && expr.isShown && expr.width > 0) return true
        val clipBack = if (clipBackId != 0) header.findViewById<View>(clipBackId) else null
        return clipBack != null && clipBack.isShown && clipBack.width > 0
    }

    private fun computeStartInset(header: ViewGroup): Int {
        val menu = if (accessMenuId != 0) header.findViewById<View>(accessMenuId) else null
        if (menu != null && menu.isShown && menu.width > 0) {
            val left = leftInAncestor(menu, header)
            if (left != null) {
                val right = left + menu.width
                if (right in 1..(header.width / 3)) return right
            }
        }
        return dp(header.context, 48)
    }

    private fun computeEndInset(header: ViewGroup): Int {
        val rightKey = (if (powerKeyId != 0) header.findViewById<View>(powerKeyId) else null)
            ?: (if (voiceKeyId != 0) header.findViewById<View>(voiceKeyId) else null)
        if (rightKey != null && rightKey.isShown && rightKey.width > 0) {
            val left = leftInAncestor(rightKey, header)
            if (left != null && left > header.width * 2 / 3) {
                val inset = header.width - left
                if (inset in 1..(header.width / 3)) return inset
            }
        }
        return if (header.width > dp(header.context, 200)) dp(header.context, 48) else 0
    }

    private fun leftInAncestor(view: View, ancestor: View): Int? {
        var x = view.left
        var p = view.parent
        while (p is View && p !== ancestor) {
            x += p.left
            p = p.parent
        }
        return if (p === ancestor) x else null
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

    private data class Palette(
        val surface: Int,
        val text: Int,
        val primaryText: Int,
        val primaryChipBg: Int,
        val loadingAccent: Int,
        val divider: Int,
        val ripple: Int,
    )

    private fun applyTheme(ctx: Context, palette: Palette = resolvePalette(ctx)) {
        if (lastSurfaceColor == palette.surface && stripRoot?.background != null) return
        lastSurfaceColor = palette.surface
        cachedPalette = palette
        stripRoot?.setBackgroundColor(palette.surface)
        (loadingThumb?.background as? GradientDrawable)?.setColor(palette.loadingAccent)
        dividerPool.forEach { it.setBackgroundColor(palette.divider) }
        boundItems.fill(null)
    }

    private fun resolvePalette(ctx: Context): Palette {
        val hostBg = sampleHostBackground()
        val dark = if (hostBg != null) isDarkColor(hostBg) else isDarkMode(ctx)
        val surface = hostBg ?: sysColor(ctx,
            if (dark) android.R.color.system_neutral1_900 else android.R.color.system_neutral1_50,
            if (dark) 0xFF1F1F22.toInt() else 0xFFF2F3F7.toInt())
        val text = sysColor(ctx,
            if (dark) android.R.color.system_neutral1_100 else android.R.color.system_neutral1_900,
            if (dark) 0xFFE6E6EA.toInt() else 0xFF1B1C1E.toInt())
        val primaryText = sysColor(ctx,
            if (dark) android.R.color.system_accent1_100 else android.R.color.system_accent1_900,
            if (dark) 0xFFD8E6FF.toInt() else 0xFF0B3D91.toInt())
        val primaryChipBg = sysColor(ctx,
            if (dark) android.R.color.system_neutral2_800 else android.R.color.system_accent1_100,
            if (dark) 0xFF32353C.toInt() else 0xFFDCE7FA.toInt())
        val loadingAccent = sysColor(ctx,
            if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600,
            if (dark) 0xFFB7CAFF.toInt() else 0xFF1A73E8.toInt())
        val divider = if (dark) 0x26FFFFFF else 0x1F000000
        val ripple = if (dark) 0x33FFFFFF else 0x22000000
        return Palette(surface, text, primaryText, primaryChipBg, loadingAccent, divider, ripple)
    }

    private fun sampleHostBackground(): Int? {
        val header = headerHolderRef?.get()
        val host = hostViewRef?.get()
        for (v in listOfNotNull(header, header?.parent as? View, host)) {
            val bg = v.background
            if (bg is ColorDrawable && Color.alpha(bg.color) >= 220) return bg.color
        }
        return null
    }

    private fun isDarkMode(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun isDarkColor(color: Int): Boolean {
        val lum = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
        return lum < 128.0
    }

    private fun sysColor(ctx: Context, resId: Int, fallback: Int): Int =
        runCatching { ctx.getColor(resId) }.getOrDefault(fallback)

    private fun makeChipRipple(ctx: Context, fillColor: Int, rippleColor: Int, radiusDp: Int): RippleDrawable {
        val radius = dp(ctx, radiusDp).toFloat()
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fillColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private fun dp(ctx: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), ctx.resources.displayMetrics).toInt()

    companion object {
        private const val MAX_CHIPS = 6
        private const val SUGGESTIONS_WITH_NATIVE_PASTE = 3
        private const val LOADING_SAFETY_TIMEOUT_MS = 1_800L
    }
}
