package com.ez.gboardw.hook

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * Native-themed overlay docked cleanly inside Gboard's header slot (between Gboard's
 * left toolbar button and right voice button). Hides completely (View.GONE) when neither
 * a fresh Fcitx5-style clipboard chip nor Laban-style Vietnamese suggestions are active.
 */
internal class SuggestionStripBar(
    private val onSuggestionTap: (SuggestionItem) -> Unit,
    private val onClipboardPaste: () -> Unit,
    private val onClipboardDismiss: () -> Unit,
) {
    private var hostViewRef: WeakReference<FrameLayout>? = null
    private var headerHolderRef: WeakReference<ViewGroup>? = null
    private var stripRoot: LinearLayout? = null
    private var clipSlot: LinearLayout? = null
    private var clipText: TextView? = null
    private var clipClose: TextView? = null
    private var scrollView: HorizontalScrollView? = null
    private var candidateRow: LinearLayout? = null
    private var accessMenuId = 0
    private var voiceKeyId = 0
    private var exprHeaderId = 0
    private var clipBackId = 0

    private var currentClip: ClipboardChip? = null
    private var currentSuggestions: List<SuggestionItem> = emptyList()
    private var lastSurfaceColor: Int? = null

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        syncBoundsAndVisibility()
    }

    fun attach(inputView: View) {
        val ctx = inputView.context
        val res = ctx.resources
        val headerId = res.getIdentifier("keyboard_header_view_holder", "id", EngineHook.TARGET)
        accessMenuId = res.getIdentifier("key_pos_header_access_points_menu", "id", EngineHook.TARGET)
        voiceKeyId = res.getIdentifier("key_pos_header_voice", "id", EngineHook.TARGET)
        exprHeaderId = res.getIdentifier("keyboard_expression_header_container", "id", EngineHook.TARGET)
        clipBackId = res.getIdentifier("key_pos_clipboard_back_to_default", "id", EngineHook.TARGET)

        val headerHolder = if (headerId != 0) inputView.findViewById<ViewGroup>(headerId) else null
        val baseArea = findOverlayHost(inputView, headerHolder) ?: return

        if (hostViewRef?.get() === baseArea && stripRoot?.parent === baseArea) {
            syncBoundsAndVisibility()
            return
        }

        detach()

        val bar = buildStripView(ctx)
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(ctx, 42),
            Gravity.TOP,
        )
        baseArea.addView(bar, params)
        hostViewRef = WeakReference(baseArea)
        headerHolderRef = headerHolder?.let(::WeakReference)
        headerHolder?.addOnLayoutChangeListener(layoutListener)
        stripRoot = bar
        lastSurfaceColor = null
        applyTheme(ctx)
        render()
    }

    fun detach() {
        headerHolderRef?.get()?.removeOnLayoutChangeListener(layoutListener)
        val bar = stripRoot
        val parent = bar?.parent as? ViewGroup
        if (bar != null && parent != null) parent.removeView(bar)
        hostViewRef = null
        headerHolderRef = null
        stripRoot = null
        clipSlot = null
        clipText = null
        clipClose = null
        scrollView = null
        candidateRow = null
    }

    fun update(clip: ClipboardChip?, suggestions: List<SuggestionItem>) {
        currentClip = clip
        currentSuggestions = suggestions
        render()
    }

    fun refreshThemeAndBounds() {
        val bar = stripRoot ?: return
        applyTheme(bar.context)
        syncBoundsAndVisibility()
    }

    private fun findOverlayHost(inputView: View, headerHolder: ViewGroup?): FrameLayout? {
        val parent = headerHolder?.parent as? View
        val grandParent = parent?.parent
        if (grandParent is FrameLayout) return grandParent
        val tagged = inputView.findViewWithTag<View>(".keyboard-base-area")
        if (tagged is FrameLayout) return tagged
        return inputView as? FrameLayout
    }

    private fun buildStripView(ctx: Context): LinearLayout {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = false
            setPadding(dp(ctx, 4), 0, dp(ctx, 4), 0)
        }

        // Fcitx5-style compact one-tap clipboard paste chip with explicit dismiss button.
        val clipContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
            isClickable = true
            isFocusable = false
            setOnClickListener { onClipboardPaste() }
            setOnLongClickListener { onClipboardDismiss(); true }
        }
        val clipLabel = TextView(ctx).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(ctx, 136)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
        }
        val closeBtn = TextView(ctx).apply {
            text = "\u00D7"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 7), dp(ctx, 2), dp(ctx, 6), dp(ctx, 2))
            isClickable = true
            isFocusable = false
            setOnClickListener { onClipboardDismiss() }
        }
        clipContainer.addView(clipLabel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        clipContainer.addView(closeBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val clipParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dp(ctx, 6)
        }
        root.addView(clipContainer, clipParams)

        // Laban-style horizontally scrollable Vietnamese candidate strip.
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            addView(row, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        root.addView(scroller, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        clipSlot = clipContainer
        clipText = clipLabel
        clipClose = closeBtn
        scrollView = scroller
        candidateRow = row
        return root
    }

    private fun render() {
        val bar = stripRoot ?: return
        val ctx = bar.context
        val palette = resolvePalette(ctx)
        applyTheme(ctx, palette)

        val clip = currentClip
        val suggestions = currentSuggestions
        if (clip == null && suggestions.isEmpty()) {
            bar.visibility = View.GONE
            return
        }

        val cSlot = clipSlot
        val cText = clipText
        val scroller = scrollView
        if (cSlot != null && cText != null) {
            if (clip != null) {
                cText.maxWidth = dp(ctx, if (suggestions.isEmpty()) 220 else 128)
                cText.text = "\uD83D\uDCCB ${clip.preview}"
                cSlot.visibility = View.VISIBLE
            } else {
                cSlot.visibility = View.GONE
            }
        }
        if (scroller != null) {
            scroller.visibility = if (suggestions.isEmpty()) View.GONE else View.VISIBLE
        }
        bar.gravity = if (suggestions.isEmpty()) Gravity.CENTER else Gravity.CENTER_VERTICAL

        val row = candidateRow
        if (row != null) {
            row.removeAllViews()
            suggestions.forEachIndexed { idx, item ->
                if (idx > 0) {
                    val divider = View(ctx).apply {
                        setBackgroundColor(palette.divider)
                    }
                    val divLp = LinearLayout.LayoutParams(dp(ctx, 1), dp(ctx, 18)).apply {
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    row.addView(divider, divLp)
                }
                val chip = TextView(ctx).apply {
                    text = item.text
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                    setTextColor(if (item.isPrimary) palette.primaryText else palette.text)
                    typeface = if (item.isPrimary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    minWidth = dp(ctx, 56)
                    setPadding(dp(ctx, 14), dp(ctx, 4), dp(ctx, 14), dp(ctx, 4))
                    background = makeChipRipple(
                        ctx = ctx,
                        fillColor = if (item.isPrimary) palette.primaryChipBg else Color.TRANSPARENT,
                        rippleColor = palette.ripple,
                        radiusDp = 16,
                    )
                    isClickable = true
                    isFocusable = false
                    setOnClickListener { onSuggestionTap(item) }
                }
                val lp = if (suggestions.size <= 3 && clip == null) {
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        setMargins(dp(ctx, 2), dp(ctx, 4), dp(ctx, 2), dp(ctx, 4))
                    }
                } else {
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
                    ).apply {
                        setMargins(dp(ctx, 2), dp(ctx, 4), dp(ctx, 2), dp(ctx, 4))
                    }
                }
                row.addView(chip, lp)
            }
            scrollView?.scrollTo(0, 0)
        }

        syncBoundsAndVisibility()
    }

    private fun syncBoundsAndVisibility() {
        val bar = stripRoot ?: return
        val hasContent = currentClip != null || currentSuggestions.isNotEmpty()
        if (!hasContent) {
            bar.visibility = View.GONE
            return
        }
        val header = headerHolderRef?.get()
        val host = hostViewRef?.get()
        if (header != null) {
            if (header.visibility != View.VISIBLE || header.height <= 0 || isHostPanelOpen(header)) {
                bar.visibility = View.GONE
                return
            }
            val lp = bar.layoutParams as? FrameLayout.LayoutParams
            if (lp != null) {
                val startInset = computeStartInset(header)
                val endInset = computeEndInset(header)
                val topInset = if (host != null) topInAncestor(header, host) ?: header.top else header.top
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
        }
        bar.visibility = View.VISIBLE
        bar.bringToFront()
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
        val voice = if (voiceKeyId != 0) header.findViewById<View>(voiceKeyId) else null
        if (voice != null && voice.isShown && voice.width > 0) {
            val left = leftInAncestor(voice, header)
            if (left != null && left > header.width * 2 / 3) {
                val inset = header.width - left
                if (inset in 1..(header.width / 3)) return inset
            }
        }
        return 0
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
        val clipBg: Int,
        val clipText: Int,
        val divider: Int,
        val ripple: Int,
    )

    private fun applyTheme(ctx: Context, palette: Palette = resolvePalette(ctx)) {
        if (lastSurfaceColor == palette.surface && stripRoot?.background != null) return
        lastSurfaceColor = palette.surface
        stripRoot?.setBackgroundColor(palette.surface)
        clipSlot?.background = makeChipRipple(ctx, palette.clipBg, palette.ripple, 18)
        clipText?.setTextColor(palette.clipText)
        clipClose?.setTextColor(palette.clipText)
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
        val clipBg = sysColor(ctx,
            if (dark) android.R.color.system_accent1_800 else android.R.color.system_accent1_100,
            if (dark) 0xFF28436A.toInt() else 0xFFD8E6FF.toInt())
        val clipText = sysColor(ctx,
            if (dark) android.R.color.system_neutral1_50 else android.R.color.system_accent1_900,
            if (dark) 0xFFFFFFFF.toInt() else 0xFF0A3378.toInt())
        val divider = if (dark) 0x26FFFFFF else 0x1F000000
        val ripple = if (dark) 0x33FFFFFF else 0x22000000
        return Palette(surface, text, primaryText, primaryChipBg, clipBg, clipText, divider, ripple)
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
}
