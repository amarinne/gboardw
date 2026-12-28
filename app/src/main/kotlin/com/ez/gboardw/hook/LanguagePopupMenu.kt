package com.ez.gboardw.hook

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * Floating Material You rounded-grid popup anchored above Gboard's globe/language key,
 * styled like Gboard's long-press accent popup:
 * - Long-hold globe key (260ms) -> opens grid of enabled languages right above the key.
 * - Slide finger onto any language cell and release -> switches directly in one hop.
 * - Release directly over the globe key -> keeps popup open for one-tap selection.
 * - Short tap (<260ms) -> passes straight through to Gboard's normal globe key.
 */
internal class LanguagePopupMenu(
    private val switcherProvider: () -> LanguageSwitcher?,
    private val activeLanguageProvider: () -> String,
    private val onSwitching: (LanguageOption) -> Unit,
    private val onSwitched: () -> Unit,
    private val onSelectOption: ((LanguageOption, List<LanguageOption>) -> PairOutcome)? = null,
    private val loaderGate: LanguageSwitchLoaderGate? = null,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var globeIdsResolved = false
    private var globeIds = IntArray(0)
    private var cachedRootRef: WeakReference<View>? = null
    private var cachedGlobeRef: WeakReference<View>? = null

    private var armedViewRef: WeakReference<View>? = null
    private var armedGlobeRef: WeakReference<View>? = null
    private var downX = 0f
    private var downY = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var longPressArmed = false
    private var popupActiveFromHold = false
    private var draggedOutOfGlobe = false
    private var forwardingCancel = false

    private var popup: PopupWindow? = null
    private var currentOptions: List<LanguageOption> = emptyList()
    private val cellViews = ArrayList<LinearLayout>()
    private val cellCodeViews = ArrayList<TextView>()
    private val cellSubViews = ArrayList<TextView>()
    private var hoveredIndex = -1
    private var palette: PopupPalette? = null

    private val longPressRunnable = Runnable {
        if (!longPressArmed) return@Runnable
        val host = armedViewRef?.get() ?: return@Runnable
        val globe = armedGlobeRef?.get() ?: return@Runnable
        longPressArmed = false
        openPopup(host, globe)
    }

    /**
     * Intercepts SoftKeyboardView.dispatchTouchEvent. Returns true when this menu
     * consumes the event (during an active hold-and-slide gesture).
     */
    fun onTouch(softKeyboardView: View, ev: MotionEvent): Boolean {
        if (forwardingCancel) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (popup?.isShowing == true) {
                    // User tapped keyboard while popup was open in tap mode -> dismiss cleanly.
                    dismiss()
                }
                cancelArm()
                val switcher = switcherProvider() ?: return false
                val globe = findTouchedGlobeKey(softKeyboardView, ev.x, ev.y) ?: return false
                if (switcher.count() < 2) return false
                armedViewRef = WeakReference(softKeyboardView)
                armedGlobeRef = WeakReference(globe)
                downX = ev.x
                downY = ev.y
                downRawX = ev.rawX
                downRawY = ev.rawY
                longPressArmed = true
                popupActiveFromHold = false
                draggedOutOfGlobe = false
                handler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (popupActiveFromHold) {
                    if (abs(ev.rawX - downRawX) > dp(softKeyboardView.context, 16) ||
                        abs(ev.rawY - downRawY) > dp(softKeyboardView.context, 16)) {
                        draggedOutOfGlobe = true
                    }
                    updateHover(ev.rawX, ev.rawY, softKeyboardView)
                    return true
                }
                if (longPressArmed) {
                    val slop = dp(softKeyboardView.context, 24).toFloat()
                    if (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop) {
                        cancelArm()
                    }
                }
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                if (!popupActiveFromHold) {
                    // Multi-touch rollover while typing fast must never arm a globe long-press.
                    cancelArm()
                    return false
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                cancelArm()
                if (popupActiveFromHold) {
                    popupActiveFromHold = false
                    val idx = hoveredIndex
                    if (idx in currentOptions.indices && draggedOutOfGlobe) {
                        val chosen = currentOptions[idx]
                        val snapshot = currentOptions
                        dismiss()
                        // Defer switching until after dispatchTouchEvent unwinds so Gboard's
                        // view hierarchy and touch state machine are never torn down re-entrantly.
                        handler.post { performSwitch(chosen, snapshot) }
                    } else if (draggedOutOfGlobe) {
                        // Released outside any cell after dragging -> cancel.
                        dismiss()
                    }
                    // If released without dragging off the globe key, keep popup open in tap mode.
                    return true
                }
                return false
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelArm()
                if (popupActiveFromHold) {
                    popupActiveFromHold = false
                    dismiss()
                    return true
                }
                return false
            }
            else -> return popupActiveFromHold
        }
    }

    fun dismiss() {
        cancelArm()
        popupActiveFromHold = false
        draggedOutOfGlobe = false
        hoveredIndex = -1
        runCatching { popup?.dismiss() }
        popup = null
        palette = null
        cellViews.clear()
        cellCodeViews.clear()
        cellSubViews.clear()
        currentOptions = emptyList()
    }

    private fun cancelArm() {
        longPressArmed = false
        armedViewRef = null
        armedGlobeRef = null
        handler.removeCallbacks(longPressRunnable)
    }

    private fun openPopup(hostView: View, globeView: View) {
        val switcher = switcherProvider() ?: return
        val activeLang = activeLanguageProvider()
        val options = switcher.listOptions(fallbackActiveLang = activeLang, activeLangOverride = activeLang)
        if (options.size < 2) return
        val ctx = hostView.context
        if (hostView.windowToken == null || !hostView.isAttachedToWindow ||
            !globeView.isAttachedToWindow || globeView.width <= 0 || globeView.height <= 0) return

        // Cancel Gboard's own globe-key press/long-press so it neither fires short-tap nor opens the system dialog.
        sendSyntheticCancel(hostView)
        runCatching { hostView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }

        dismiss()
        currentOptions = options
        val pal = resolvePalette(ctx)
        palette = pal

        val cols = gridColumns(options.size)
        val rows = (options.size + cols - 1) / cols
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(ctx, 8)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 20).toFloat()
                setColor(pal.surface)
            }
            elevation = dp(ctx, 10).toFloat()
        }

        val cellW = dp(ctx, 58)
        val cellH = dp(ctx, 52)
        val cellMargin = dp(ctx, 3)

        var idx = 0
        for (r in 0 until rows) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            for (c in 0 until cols) {
                if (idx >= options.size) break
                val optionIndex = idx
                val opt = options[optionIndex]
                val cell = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = false
                    setOnClickListener {
                        val snapshot = currentOptions
                        dismiss()
                        performSwitch(opt, snapshot)
                    }
                }
                val codeTv = TextView(ctx).apply {
                    text = opt.code
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                val subTv = TextView(ctx).apply {
                    text = opt.sublabel
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                cell.addView(codeTv, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                cell.addView(subTv, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                val lp = LinearLayout.LayoutParams(cellW, cellH).apply {
                    setMargins(cellMargin, cellMargin, cellMargin, cellMargin)
                }
                row.addView(cell, lp)
                cellViews.add(cell)
                cellCodeViews.add(codeTv)
                cellSubViews.add(subTv)
                idx++
            }
            card.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // Pre-highlight currently active language so user immediately sees where they are.
        hoveredIndex = options.indexOfFirst { it.isActive }
        applyCellStyles(ctx)

        card.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val popupW = card.measuredWidth
        val popupH = card.measuredHeight

        val globeLoc = IntArray(2)
        globeView.getLocationOnScreen(globeLoc)
        val screenW = ctx.resources.displayMetrics.widthPixels
        val x = (globeLoc[0] + globeView.width / 2 - popupW / 2)
            .coerceIn(dp(ctx, 8), (screenW - popupW - dp(ctx, 8)).coerceAtLeast(dp(ctx, 8)))
        val y = (globeLoc[1] - popupH - dp(ctx, 14)).coerceAtLeast(dp(ctx, 24))

        val pw = PopupWindow(card, popupW, popupH, false).apply {
            isOutsideTouchable = true
            isTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(ctx, 10).toFloat()
            setOnDismissListener {
                popupActiveFromHold = false
                hoveredIndex = -1
                popup = null
                cellViews.clear()
                cellCodeViews.clear()
                cellSubViews.clear()
                currentOptions = emptyList()
            }
        }
        runCatching {
            pw.showAtLocation(hostView, Gravity.NO_GRAVITY, x, y)
            popup = pw
            popupActiveFromHold = true
        }.onFailure {
            dismiss()
        }
    }

    private fun updateHover(rawX: Float, rawY: Float, hapticView: View) {
        val loc = IntArray(2)
        var hit = -1
        val slop = dp(hapticView.context, 4)
        for (i in cellViews.indices) {
            val cell = cellViews[i]
            cell.getLocationOnScreen(loc)
            if (rawX >= loc[0] - slop && rawX <= loc[0] + cell.width + slop &&
                rawY >= loc[1] - slop && rawY <= loc[1] + cell.height + slop) {
                hit = i
                break
            }
        }
        if (hit != hoveredIndex) {
            hoveredIndex = hit
            applyCellStyles(hapticView.context)
            if (hit >= 0) {
                runCatching { hapticView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
            }
        }
    }

    private fun applyCellStyles(ctx: Context) {
        val pal = palette ?: return
        val radius = dp(ctx, 26).toFloat()
        val strokePx = dp(ctx, 1).coerceAtLeast(1)
        val highlighted = if (hoveredIndex in cellViews.indices) hoveredIndex
            else currentOptions.indexOfFirst { it.isActive }
        for (i in cellViews.indices) {
            val cell = cellViews[i]
            val codeTv = cellCodeViews[i]
            val subTv = cellSubViews[i]
            val opt = currentOptions.getOrNull(i) ?: continue
            val selected = i == highlighted
            cell.background = when {
                selected -> GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radius
                    setColor(pal.selectedBg)
                }
                opt.isActive -> GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radius
                    setColor(Color.TRANSPARENT)
                    setStroke(strokePx, pal.activeRing)
                }
                else -> null
            }
            codeTv.setTextColor(if (selected) pal.selectedText else pal.text)
            subTv.setTextColor(if (selected) pal.selectedSubText else pal.subText)
        }
    }

    private fun performSwitch(option: LanguageOption, optionsSnapshot: List<LanguageOption> = emptyList()) {
        val switcher = switcherProvider() ?: return
        val activeLang = activeLanguageProvider()
        val options = optionsSnapshot.ifEmpty {
            currentOptions.ifEmpty {
                switcher.listOptions(fallbackActiveLang = activeLang, activeLangOverride = activeLang)
            }
        }
        val selector = onSelectOption
        if (selector != null) {
            when (selector.invoke(option, options)) {
                PairOutcome.Handled, PairOutcome.Failed -> return
                PairOutcome.Passthrough -> { /* fall through to stock switch below */ }
            }
        }
        val gate = loaderGate
        val switched = if (gate != null) {
            gate.runSwitch(
                switchCall = { switcher.switchTo(option.entry) },
                onStillPending = {
                    if (!option.isActive) {
                        onSwitching(option)
                    }
                },
            )
        } else {
            val ok = switcher.switchTo(option.entry)
            if (ok && !option.isActive) {
                onSwitching(option)
            }
            ok
        }
        if (switched) {
            onSwitched()
        }
    }

    private fun sendSyntheticCancel(target: View) {
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        forwardingCancel = true
        try {
            target.dispatchTouchEvent(cancel)
        } finally {
            forwardingCancel = false
            cancel.recycle()
        }
    }

    private fun findTouchedGlobeKey(root: View, x: Float, y: Float): View? {
        // Fast bottom-row guard: normal letter rows never contain the globe key, avoiding
        // full SoftKeyboardView tree traversals on every typing ACTION_DOWN.
        val h = root.height
        if (h > 0 && y < h * 0.55f) return null
        val cachedRoot = cachedRootRef?.get()
        val cachedGlobe = cachedGlobeRef?.get()
        if (cachedRoot === root && cachedGlobe != null && cachedGlobe.isAttachedToWindow) {
            if (cachedGlobe.isShown && cachedGlobe.width > 0 && cachedGlobe.height > 0) {
                val left = leftInAncestor(cachedGlobe, root)
                val top = topInAncestor(cachedGlobe, root)
                if (left != null && top != null) {
                    return if (x >= left && x <= left + cachedGlobe.width &&
                        y >= top && y <= top + cachedGlobe.height) cachedGlobe else null
                }
            }
        }
        resolveGlobeIds(root.context)
        for (id in globeIds) {
            if (id == 0) continue
            val v = root.findViewById<View>(id) ?: continue
            if (!v.isShown || v.width <= 0 || v.height <= 0) continue
            val left = leftInAncestor(v, root) ?: continue
            val top = topInAncestor(v, root) ?: continue
            cachedRootRef = WeakReference(root)
            cachedGlobeRef = WeakReference(v)
            if (x >= left && x <= left + v.width && y >= top && y <= top + v.height) {
                return v
            }
        }
        return null
    }

    private fun resolveGlobeIds(ctx: Context) {
        if (globeIdsResolved) return
        globeIdsResolved = true
        val res = ctx.resources
        val names = arrayOf(
            "key_pos_switch_to_next_language",
            "key_pos_qwerty_globe",
            "key_pos_10key_switch_to_next_language",
            "key_pos_12key_switch_to_next_language",
        )
        globeIds = IntArray(names.size) { i -> res.getIdentifier(names[i], "id", EngineHook.TARGET) }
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

    private data class PopupPalette(
        val surface: Int,
        val text: Int,
        val subText: Int,
        val selectedBg: Int,
        val selectedText: Int,
        val selectedSubText: Int,
        val activeRing: Int,
    )

    private fun resolvePalette(ctx: Context): PopupPalette {
        val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val surface = sysColor(ctx,
            if (dark) android.R.color.system_neutral2_800 else android.R.color.system_neutral1_10,
            if (dark) 0xFF2C2F36.toInt() else 0xFFFFFFFF.toInt())
        val text = sysColor(ctx,
            if (dark) android.R.color.system_neutral1_100 else android.R.color.system_neutral1_900,
            if (dark) 0xFFE8EAED.toInt() else 0xFF1F1F1F.toInt())
        val subText = sysColor(ctx,
            if (dark) android.R.color.system_neutral2_300 else android.R.color.system_neutral2_600,
            if (dark) 0xFF9AA0A6.toInt() else 0xFF5F6368.toInt())
        val selectedBg = sysColor(ctx,
            if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_100,
            if (dark) 0xFFB7CAFF.toInt() else 0xFFD3E3FD.toInt())
        val selectedText = sysColor(ctx,
            if (dark) android.R.color.system_accent1_900 else android.R.color.system_accent1_900,
            0xFF0B2559.toInt())
        val selectedSubText = sysColor(ctx,
            if (dark) android.R.color.system_accent1_800 else android.R.color.system_accent1_800,
            0xFF1A3A7A.toInt())
        val activeRing = if (dark) 0x66FFFFFF else 0x44000000
        return PopupPalette(surface, text, subText, selectedBg, selectedText, selectedSubText, activeRing)
    }

    private fun sysColor(ctx: Context, resId: Int, fallback: Int): Int =
        runCatching { ctx.getColor(resId) }.getOrDefault(fallback)

    private fun dp(ctx: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), ctx.resources.displayMetrics).toInt()

    companion object {
        private const val LONG_PRESS_MS = 260L

        internal fun gridColumns(count: Int): Int = when {
            count <= 3 -> count.coerceAtLeast(1)
            count == 4 -> 2
            else -> 3
        }
    }
}
