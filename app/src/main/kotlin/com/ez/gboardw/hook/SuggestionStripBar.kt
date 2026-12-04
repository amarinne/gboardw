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
 * left toolbar button and right voice/power key). Uses pooled views so updates never
 * churn the View hierarchy or allocate drawables per keystroke, and hides (View.GONE)
 * when neither a fresh Fcitx5-style clipboard chip nor Laban-style VN suggestions exist.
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
    private val chipPool = ArrayList<TextView>(MAX_CHIPS)
    private val dividerPool = ArrayList<View>(MAX_CHIPS - 1)
    private val boundItems = arrayOfNulls<SuggestionItem>(MAX_CHIPS)

    private var idsResolved = false
    private var headerId = 0
    private var accessMenuId = 0
    private var powerKeyId = 0
    private var voiceKeyId = 0
    private var exprHeaderId = 0
    private var clipBackId = 0

    private var currentClip: ClipboardChip? = null
    private var currentSuggestions: List<SuggestionItem> = emptyList()
    private var cachedPalette: Palette? = null
    private var lastSurfaceColor: Int? = null
    private var lastAttachReason = "unattached"
    private var lastStartInset = 0
    private var lastEndInset = 0

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        syncBoundsAndVisibility()
    }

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

        if (hostViewRef?.get() === baseArea && headerHolderRef?.get() === headerHolder && stripRoot?.parent === baseArea) {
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
        hostViewRef = WeakReference(baseArea)
        headerHolderRef = WeakReference(headerHolder)
        headerHolder.addOnLayoutChangeListener(layoutListener)
        stripRoot = bar
        lastSurfaceColor = null
        cachedPalette = null
        lastAttachReason = "ok"
        applyTheme(ctx)
        render()
        return true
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
        chipPool.clear()
        dividerPool.clear()
        boundItems.fill(null)
    }

    fun update(clip: ClipboardChip?, suggestions: List<SuggestionItem>) {
        currentClip = clip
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
                "items=${currentSuggestions.size} clip=${currentClip != null}"
        }
    }

    private fun resolveIds(ctx: Context) {
        if (idsResolved) return
        idsResolved = true
        val res = ctx.resources
        headerId = res.getIdentifier("keyboard_header_view_holder", "id", EngineHook.TARGET)
        accessMenuId = res.getIdentifier("key_pos_header_access_points_menu", "id", EngineHook.TARGET)
        powerKeyId = res.getIdentifier("key_pos_header_power_key", "id", EngineHook.TARGET)
        voiceKeyId = res.getIdentifier("key_pos_header_voice", "id", EngineHook.TARGET)
        exprHeaderId = res.getIdentifier("keyboard_expression_header_container", "id", EngineHook.TARGET)
        clipBackId = res.getIdentifier("key_pos_clipboard_back_to_default", "id", EngineHook.TARGET)
    }

    private fun findHeaderHolder(root: View): ViewGroup? {
        if (headerId != 0) {
            val byId = root.findViewById<View>(headerId) as? ViewGroup
            if (byId != null) return byId
        }
        val base = root.findViewWithTag<View>(".keyboard-base-area") as? ViewGroup
        if (base != null) {
            return findFirstKeyboardViewHolder(base)
        }
        return findFirstKeyboardViewHolder(root)
    }

    private fun findFirstKeyboardViewHolder(node: View): ViewGroup? {
        if (node is ViewGroup) {
            if (node.javaClass.simpleName == "KeyboardViewHolder") return node
            for (i in 0 until node.childCount) {
                val found = findFirstKeyboardViewHolder(node.getChildAt(i))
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
            maxWidth = dp(ctx, 128)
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

        // Laban-style horizontally scrollable Vietnamese candidate strip with pooled views.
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
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                minWidth = dp(ctx, 56)
                setPadding(dp(ctx, 14), dp(ctx, 4), dp(ctx, 14), dp(ctx, 4))
                isClickable = true
                isFocusable = false
                setOnClickListener {
                    boundItems[slotIndex]?.let(onSuggestionTap)
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                setMargins(dp(ctx, 2), dp(ctx, 4), dp(ctx, 2), dp(ctx, 4))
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
        val clip = currentClip
        val suggestions = currentSuggestions
        if (clip == null && suggestions.isEmpty()) {
            bar.visibility = View.GONE
            return
        }

        val palette = cachedPalette ?: resolvePalette(ctx).also { cachedPalette = it }
        applyTheme(ctx, palette)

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

        val count = minOf(suggestions.size, chipPool.size)
        val equalWeight = count in 1..3 && clip == null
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
        val hasContent = currentClip != null || currentSuggestions.isNotEmpty()
        if (!hasContent) {
            bar.visibility = View.GONE
            return
        }
        val header = headerHolderRef?.get() ?: return
        val host = hostViewRef?.get() ?: return
        if (header.visibility != View.VISIBLE || header.height <= 0 || header.width <= 0 || isHostPanelOpen(header)) {
            bar.visibility = View.GONE
            return
        }
        val lp = bar.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            val startInset = computeStartInset(header)
            val endInset = computeEndInset(header)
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
        val clipBg: Int,
        val clipText: Int,
        val divider: Int,
        val ripple: Int,
    )

    private fun applyTheme(ctx: Context, palette: Palette = resolvePalette(ctx)) {
        if (lastSurfaceColor == palette.surface && stripRoot?.background != null) return
        lastSurfaceColor = palette.surface
        cachedPalette = palette
        stripRoot?.setBackgroundColor(palette.surface)
        clipSlot?.background = makeChipRipple(ctx, palette.clipBg, palette.ripple, 18)
        clipText?.setTextColor(palette.clipText)
        clipClose?.setTextColor(palette.clipText)
        dividerPool.forEach { it.setBackgroundColor(palette.divider) }
        boundItems.fill(null) // Force chip text/ripple refresh on next render.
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

    companion object {
        private const val MAX_CHIPS = 6
    }
}
