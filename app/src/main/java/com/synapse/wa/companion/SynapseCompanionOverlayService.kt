package com.synapse.wa.companion

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.synapse.wa.MainActivity
import timber.log.Timber
import kotlin.math.abs

/**
 * Pure Android [Service] displaying an opt-in, draggable Aurora Glass companion bubble over
 * WhatsApp using `TYPE_APPLICATION_OVERLAY`. Performs zero polling, zero network calls, and
 * zero accessibility interception.
 */
class SynapseCompanionOverlayService : Service() {
    private lateinit var windowManager: WindowManager
    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panelView: View? = null
    private var snapAnimator: ValueAnimator? = null
    private var touchSlopPx: Int = 0
    private var bubbleSizePx: Int = 0
    private var edgeMarginPx: Int = 0
    private var panelWidthPx: Int = 0
    private var panelGapPx: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!OverlayPermissionHelper.canDrawOverlays(this)) {
            Timber.w("Overlay permission missing; stopping companion overlay service")
            stopSelf()
            return
        }
        windowManager = getSystemService(WindowManager::class.java)
        touchSlopPx = ViewConfiguration.get(this).scaledTouchSlop
        bubbleSizePx = dp(BUBBLE_SIZE_DP)
        edgeMarginPx = dp(EDGE_MARGIN_DP)
        panelWidthPx = dp(PANEL_WIDTH_DP)
        panelGapPx = dp(PANEL_GAP_DP)
        if (attachBubble()) {
            OverlayPermissionHelper.setRunning(true)
        } else {
            stopSelf()
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (!OverlayPermissionHelper.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (bubbleView == null && !attachBubble()) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        collapsePanel()
        reclampAndSnapBubble()
    }

    override fun onDestroy() {
        snapAnimator?.cancel()
        snapAnimator = null
        collapsePanel()
        removeViewSafely(bubbleView)
        bubbleView = null
        bubbleParams = null
        OverlayPermissionHelper.setRunning(false)
        super.onDestroy()
    }

    private fun attachBubble(): Boolean {
        val bounds = safeScreenBounds()
        val initialY = bounds.top + ((bounds.height() - bubbleSizePx) * INITIAL_Y_FRACTION).toInt()
        val params =
            WindowManager
                .LayoutParams(
                    bubbleSizePx,
                    bubbleSizePx,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = bounds.right - bubbleSizePx - edgeMarginPx
                    y = clampY(initialY, bubbleSizePx, bounds)
                }
        val view = createBubbleView()
        return runCatching {
            windowManager.addView(view, params)
            bubbleView = view
            bubbleParams = params
            true
        }.getOrElse { error ->
            Timber.w(error, "Failed to attach companion bubble window")
            false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleView(): View {
        val container =
            FrameLayout(this).apply {
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(COLOR_MINT_ACCENT)
                        setStroke(dp(BUBBLE_BORDER_DP), COLOR_CARD_BORDER)
                    }
                elevation = dp(BUBBLE_ELEVATION_DP).toFloat()
                contentDescription = BUBBLE_CONTENT_DESCRIPTION
                isClickable = true
                isFocusable = true
                setOnClickListener { togglePanel() }
            }
        val icon =
            ImageView(this).apply {
                setImageDrawable(SparkleDrawable(COLOR_ICON_ON_MINT))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        val iconSize = dp(SPARKLE_ICON_DP)
        container.addView(icon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
        container.setOnTouchListener(BubbleDragListener())
        return container
    }

    private fun togglePanel() {
        if (panelView != null) {
            collapsePanel()
        } else {
            expandPanel()
        }
    }

    private fun expandPanel() {
        val anchor = bubbleParams ?: return
        val bounds = safeScreenBounds()
        val panel = createQuickPanelView()
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(panelWidthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val panelHeight = panel.measuredHeight
        val bubbleCenterX = anchor.x + bubbleSizePx / 2
        val targetX =
            if (bubbleCenterX > bounds.centerX()) {
                (anchor.x - panelWidthPx - panelGapPx).coerceAtLeast(bounds.left + edgeMarginPx)
            } else {
                (anchor.x + bubbleSizePx + panelGapPx)
                    .coerceAtMost(bounds.right - panelWidthPx - edgeMarginPx)
            }
        val targetY = clampY(anchor.y, panelHeight, bounds)
        val params =
            WindowManager
                .LayoutParams(
                    panelWidthPx,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = targetX
                    y = targetY
                }
        panel.alpha = 0f
        panel.scaleX = PANEL_INITIAL_SCALE
        panel.scaleY = PANEL_INITIAL_SCALE
        runCatching {
            windowManager.addView(panel, params)
            panelView = panel
            panel
                .animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(PANEL_ANIM_MS)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }.onFailure { error ->
            Timber.w(error, "Failed to attach companion quick panel")
        }
    }

    private fun collapsePanel() {
        val existing = panelView ?: return
        panelView = null
        existing.animate().cancel()
        removeViewSafely(existing)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createQuickPanelView(): View {
        val card =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(PANEL_CORNER_DP).toFloat()
                        setColor(COLOR_CARD_SURFACE)
                        setStroke(dp(1), COLOR_CARD_BORDER)
                    }
                elevation = dp(PANEL_ELEVATION_DP).toFloat()
                val pad = dp(PANEL_PADDING_DP)
                setPadding(pad, pad, pad, pad)
                setOnTouchListener { _, event ->
                    if (event.action == MotionEvent.ACTION_OUTSIDE) {
                        collapsePanel()
                        true
                    } else {
                        false
                    }
                }
            }
        card.addView(createPanelHeader())
        card.addView(
            createActionButton(
                label = LABEL_ASK_BRAIN,
                fillColor = COLOR_PRIMARY_BUTTON_FILL,
                borderColor = COLOR_PRIMARY_BUTTON_BORDER,
                textColor = COLOR_TEXT_PRIMARY,
                dotColor = COLOR_MINT_ACCENT,
            ) {
                openApp(route = ROUTE_BRAIN, startVoice = false)
            },
            actionButtonParams(topMarginDp = HEADER_BOTTOM_GAP_DP),
        )
        card.addView(
            createActionButton(
                label = LABEL_VOICE_CMD,
                fillColor = COLOR_BUTTON_SURFACE,
                borderColor = COLOR_CARD_BORDER,
                textColor = COLOR_TEXT_PRIMARY,
            ) {
                openApp(route = ROUTE_BRAIN, startVoice = true)
            },
            actionButtonParams(topMarginDp = BUTTON_GAP_DP),
        )
        card.addView(
            createActionButton(
                label = LABEL_CLEANUP,
                fillColor = COLOR_BUTTON_SURFACE,
                borderColor = COLOR_CARD_BORDER,
                textColor = COLOR_TEXT_PRIMARY,
            ) {
                openApp(route = ROUTE_CLEANUP, startVoice = false)
            },
            actionButtonParams(topMarginDp = BUTTON_GAP_DP),
        )
        card.addView(
            createActionButton(
                label = LABEL_HIDE,
                fillColor = COLOR_HIDE_SURFACE,
                borderColor = COLOR_CARD_BORDER,
                textColor = COLOR_TEXT_SECONDARY,
            ) {
                stopSelf()
            },
            actionButtonParams(topMarginDp = BUTTON_GAP_DP),
        )
        return card
    }

    private fun createPanelHeader(): View {
        val header =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val hPad = dp(4)
                setPadding(hPad, 0, hPad, 0)
            }
        val dot =
            View(this).apply {
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(COLOR_MINT_ACCENT)
                    }
            }
        val dotSize = dp(STATUS_DOT_DP)
        header.addView(
            dot,
            LinearLayout.LayoutParams(dotSize, dotSize).apply {
                marginEnd = dp(6)
            },
        )
        val title =
            TextView(this).apply {
                text = LABEL_HEADER
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, HEADER_TEXT_SP)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
        header.addView(
            title,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val close =
            TextView(this).apply {
                text = LABEL_CLOSE
                contentDescription = CLOSE_CONTENT_DESCRIPTION
                setTextColor(COLOR_TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, CLOSE_TEXT_SP)
                gravity = Gravity.CENTER
                val touchSize = dp(CLOSE_TOUCH_DP)
                minWidth = touchSize
                minHeight = touchSize
                isClickable = true
                isFocusable = true
                setOnClickListener { collapsePanel() }
            }
        header.addView(close)
        return header
    }

    private fun createActionButton(
        label: String,
        fillColor: Int,
        borderColor: Int,
        textColor: Int,
        dotColor: Int? = null,
        onClick: () -> Unit,
    ): View {
        val row =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(BUTTON_CORNER_DP).toFloat()
                        setColor(fillColor)
                        setStroke(dp(1), borderColor)
                    }
                val hPad = dp(BUTTON_H_PADDING_DP)
                setPadding(hPad, 0, hPad, 0)
                minimumHeight = dp(BUTTON_HEIGHT_DP)
                contentDescription = label
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        if (dotColor != null) {
            val dot =
                View(this).apply {
                    background =
                        GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(dotColor)
                        }
                }
            val dotSize = dp(6)
            row.addView(
                dot,
                LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    marginEnd = dp(8)
                },
            )
        }
        val textView =
            TextView(this).apply {
                text = label
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, BUTTON_TEXT_SP)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
        row.addView(textView)
        return row
    }

    private fun actionButtonParams(topMarginDp: Int): LinearLayout.LayoutParams =
        LinearLayout
            .LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(BUTTON_HEIGHT_DP),
            ).apply {
                topMargin = dp(topMarginDp)
            }

    private fun openApp(
        route: String,
        startVoice: Boolean,
    ) {
        collapsePanel()
        val intent =
            Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
                putExtra(OverlayPermissionHelper.EXTRA_OPEN_ROUTE, route)
                if (startVoice) {
                    putExtra(OverlayPermissionHelper.EXTRA_START_VOICE, true)
                }
            }
        runCatching {
            startActivity(intent)
        }.onFailure { error ->
            Timber.w(error, "Unable to launch MainActivity for route=%s", route)
        }
    }

    private fun snapToNearestEdge() {
        val params = bubbleParams ?: return
        val view = bubbleView ?: return
        val bounds = safeScreenBounds()
        val bubbleCenterX = params.x + bubbleSizePx / 2
        val targetX =
            if (bubbleCenterX >= bounds.centerX()) {
                bounds.right - bubbleSizePx - edgeMarginPx
            } else {
                bounds.left + edgeMarginPx
            }
        snapAnimator?.cancel()
        snapAnimator =
            ValueAnimator.ofInt(params.x, targetX).apply {
                duration = SNAP_ANIM_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { animator ->
                    params.x = animator.animatedValue as Int
                    updateViewLayoutSafely(view, params)
                }
                start()
            }
    }

    private fun reclampAndSnapBubble() {
        val params = bubbleParams ?: return
        val view = bubbleView ?: return
        val bounds = safeScreenBounds()
        params.y = clampY(params.y, bubbleSizePx, bounds)
        params.x = clampX(params.x, bubbleSizePx, bounds)
        updateViewLayoutSafely(view, params)
        snapToNearestEdge()
    }

    private fun safeScreenBounds(): Rect {
        val metrics = windowManager.currentWindowMetrics
        val windowBounds = metrics.bounds
        val insets =
            metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
        return Rect(
            insets.left,
            insets.top,
            (windowBounds.width() - insets.right).coerceAtLeast(insets.left + bubbleSizePx),
            (windowBounds.height() - insets.bottom).coerceAtLeast(insets.top + bubbleSizePx),
        )
    }

    private fun clampX(
        rawX: Int,
        viewWidth: Int,
        bounds: Rect,
    ): Int {
        val minX = bounds.left + edgeMarginPx
        val maxX = (bounds.right - viewWidth - edgeMarginPx).coerceAtLeast(minX)
        return rawX.coerceIn(minX, maxX)
    }

    private fun clampY(
        rawY: Int,
        viewHeight: Int,
        bounds: Rect,
    ): Int {
        val minY = bounds.top + edgeMarginPx
        val maxY = (bounds.bottom - viewHeight - edgeMarginPx).coerceAtLeast(minY)
        return rawY.coerceIn(minY, maxY)
    }

    private fun updateViewLayoutSafely(
        view: View,
        params: WindowManager.LayoutParams,
    ) {
        if (!view.isAttachedToWindow) return
        runCatching {
            windowManager.updateViewLayout(view, params)
        }.onFailure { error ->
            Timber.w(error, "Unable to update companion overlay layout")
        }
    }

    private fun removeViewSafely(view: View?) {
        if (view == null) return
        runCatching {
            if (view.isAttachedToWindow) {
                windowManager.removeView(view)
            }
        }.onFailure { error ->
            Timber.w(error, "Unable to remove companion overlay view")
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private inner class BubbleDragListener : View.OnTouchListener {
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var isDragging = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(
            view: View,
            event: MotionEvent,
        ): Boolean {
            val params = bubbleParams ?: return false
            return when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    animateBubbleScale(view, BUBBLE_PRESSED_SCALE)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!isDragging && (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx)) {
                        isDragging = true
                        collapsePanel()
                    }
                    if (isDragging) {
                        val bounds = safeScreenBounds()
                        params.x = clampX(initialX + dx.toInt(), bubbleSizePx, bounds)
                        params.y = clampY(initialY + dy.toInt(), bubbleSizePx, bounds)
                        updateViewLayoutSafely(view, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    animateBubbleScale(view, 1f)
                    if (isDragging) {
                        snapToNearestEdge()
                    } else {
                        view.performClick()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    animateBubbleScale(view, 1f)
                    if (isDragging) {
                        snapToNearestEdge()
                    }
                    true
                }

                else -> false
            }
        }

        private fun animateBubbleScale(
            view: View,
            scale: Float,
        ) {
            view
                .animate()
                .scaleX(scale)
                .scaleY(scale)
                .setDuration(SCALE_ANIM_MS)
                .start()
        }
    }

    /** Crisp 4-point Aurora sparkle icon drawn via Canvas path (zero bitmap/font dependency). */
    private class SparkleDrawable(
        color: Int,
    ) : Drawable() {
        private val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.FILL
            }
        private val mainStarPath = Path()
        private val miniStarPath = Path()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            buildFourPointStar(mainStarPath, w * 0.44f, h * 0.52f, w * 0.38f, w * 0.11f)
            buildFourPointStar(miniStarPath, w * 0.78f, h * 0.24f, w * 0.16f, w * 0.05f)
            canvas.drawPath(mainStarPath, paint)
            canvas.drawPath(miniStarPath, paint)
        }

        private fun buildFourPointStar(
            path: Path,
            cx: Float,
            cy: Float,
            outer: Float,
            inner: Float,
        ) {
            path.reset()
            path.moveTo(cx, cy - outer)
            path.quadTo(cx + inner, cy - inner, cx + outer, cy)
            path.quadTo(cx + inner, cy + inner, cx, cy + outer)
            path.quadTo(cx - inner, cy + inner, cx - outer, cy)
            path.quadTo(cx - inner, cy - inner, cx, cy - outer)
            path.close()
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private companion object {
        const val ROUTE_BRAIN = "brain"
        const val ROUTE_CLEANUP = "cleanup"

        const val BUBBLE_CONTENT_DESCRIPTION = "Synapse Companion"
        const val CLOSE_CONTENT_DESCRIPTION = "Close quick panel"
        const val LABEL_HEADER = "Synapse"
        const val LABEL_CLOSE = "×"
        const val LABEL_ASK_BRAIN = "Ask Brain"
        const val LABEL_VOICE_CMD = "Voice Cmd"
        const val LABEL_CLEANUP = "Cleanup"
        const val LABEL_HIDE = "Hide"

        const val BUBBLE_SIZE_DP = 54
        const val BUBBLE_BORDER_DP = 2
        const val BUBBLE_ELEVATION_DP = 8
        const val SPARKLE_ICON_DP = 26
        const val EDGE_MARGIN_DP = 12
        const val PANEL_WIDTH_DP = 176
        const val PANEL_GAP_DP = 10
        const val PANEL_CORNER_DP = 18
        const val PANEL_ELEVATION_DP = 12
        const val PANEL_PADDING_DP = 10
        const val STATUS_DOT_DP = 8
        const val CLOSE_TOUCH_DP = 24
        const val BUTTON_CORNER_DP = 12
        const val BUTTON_HEIGHT_DP = 38
        const val BUTTON_H_PADDING_DP = 12
        const val HEADER_BOTTOM_GAP_DP = 8
        const val BUTTON_GAP_DP = 6

        const val HEADER_TEXT_SP = 13f
        const val CLOSE_TEXT_SP = 16f
        const val BUTTON_TEXT_SP = 13f

        const val INITIAL_Y_FRACTION = 0.35f
        const val BUBBLE_PRESSED_SCALE = 0.93f
        const val PANEL_INITIAL_SCALE = 0.92f
        const val SNAP_ANIM_MS = 220L
        const val PANEL_ANIM_MS = 140L
        const val SCALE_ANIM_MS = 90L

        const val COLOR_CARD_SURFACE = 0xF21C2333.toInt()
        const val COLOR_CARD_BORDER = 0xFF2B3448.toInt()
        const val COLOR_MINT_ACCENT = 0xFF6EE7B7.toInt()
        const val COLOR_TEXT_PRIMARY = 0xFFF4F7FB.toInt()
        const val COLOR_TEXT_SECONDARY = 0xFFB5C0D4.toInt()
        const val COLOR_ICON_ON_MINT = 0xFF0E1118.toInt()
        const val COLOR_BUTTON_SURFACE = 0xFF252E42.toInt()
        const val COLOR_HIDE_SURFACE = 0xFF151A25.toInt()
        const val COLOR_PRIMARY_BUTTON_FILL = 0x296EE7B7
        const val COLOR_PRIMARY_BUTTON_BORDER = 0x666EE7B7
    }
}
