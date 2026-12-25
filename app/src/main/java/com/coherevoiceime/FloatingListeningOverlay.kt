package com.coherevoiceime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Compact, draggable, non-focusable TYPE_APPLICATION_OVERLAY glowing floating orb shown when a
 * host chat app hides the IME during scrolling. Keeping a visible overlay window attached ensures
 * Android 14/15 keeps the app visibly in the foreground (preventing AudioPolicyService from
 * muting AudioRecord and satisfying Android 15's visible-overlay FGS exemption) while leaving the
 * chat text box and scroll area completely unobstructed.
 */
internal class FloatingListeningOverlay(
    context: Context,
    private val onFinishClicked: () -> Unit,
    private val onDismissClicked: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private enum class OverlayState {
        LISTENING,
        FINISHING,
        READY_TO_INSERT,
    }

    private var overlayView: LinearLayout? = null
    private var mainRow: LinearLayout? = null
    private var orbView: OrbView? = null
    private var actionPill: LinearLayout? = null
    private var readyPill: LinearLayout? = null
    private var hintBanner: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var orbX: Int = 0
    private var orbY: Int = 0
    private var isExpanded: Boolean = false
    private var overlayState: OverlayState = OverlayState.LISTENING

    private val hideHintRunnable = Runnable {
        hideTapTextBoxHint()
    }

    var isShowing: Boolean = false
        private set

    fun show(
        elapsedSeconds: Float,
        inFlightChunks: Int,
        completedChunks: Int,
    ): Boolean {
        if (overlayView != null && isShowing) {
            setListeningVisualState()
            updateElapsed(elapsedSeconds)
            updatePartStatus(inFlightChunks, completedChunks)
            return true
        }
        if (!Settings.canDrawOverlays(appContext)) {
            return false
        }

        val (screenW, screenH) = screenDimensions()
        val orbSlotSize = dp(ORB_SLOT_DP)
        val edgeMargin = dp(EDGE_MARGIN_DP)
        val defaultX = screenW - orbSlotSize - edgeMargin
        val defaultY = (screenH * DEFAULT_Y_FRACTION).toInt()

        orbX = clampOrbX(savedOrbX ?: defaultX, screenW)
        orbY = clampOrbY(savedOrbY ?: defaultY, screenH)
        isExpanded = false
        overlayState = OverlayState.LISTENING

        val view = buildOverlayView()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = orbX
            y = orbY
        }

        return try {
            windowManager.addView(view, params)
            overlayView = view
            layoutParams = params
            isShowing = true
            updateElapsed(elapsedSeconds)
            updatePartStatus(inFlightChunks, completedChunks)
            true
        } catch (_: Exception) {
            clearReferences()
            false
        }
    }

    fun hide() {
        mainHandler.removeCallbacks(hideHintRunnable)
        val view = overlayView ?: run {
            isShowing = false
            isExpanded = false
            overlayState = OverlayState.LISTENING
            return
        }
        clearReferences()
        try {
            windowManager.removeViewImmediate(view)
        } catch (_: Exception) {
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
                // View was already detached or window manager unavailable.
            }
        }
    }

    fun updateElapsed(seconds: Float) {
        if (!isShowing || overlayState != OverlayState.LISTENING) return
        orbView?.setElapsedText(formatElapsed(seconds))
    }

    fun updateAmplitude(rawLevel: Float) {
        if (!isShowing || overlayState != OverlayState.LISTENING) return
        orbView?.pushAmplitude(rawLevel)
    }

    fun updatePartStatus(inFlightChunks: Int, completedChunks: Int) {
        if (!isShowing || overlayState != OverlayState.LISTENING) return
        orbView?.setPartStatus(inFlightChunks, completedChunks)
    }

    fun collapse() {
        if (!isShowing || !isExpanded) return
        setExpanded(false)
    }

    fun showFinishingState() {
        if (!isShowing) return
        mainHandler.removeCallbacks(hideHintRunnable)
        overlayState = OverlayState.FINISHING
        isExpanded = false
        actionPill?.visibility = View.GONE
        readyPill?.visibility = View.GONE
        orbView?.setMode(OrbView.Mode.FINISHING)
        hintBanner?.let { banner ->
            banner.text = "Finishing…"
            banner.setTextColor(COLOR_RING_MID)
            banner.visibility = View.VISIBLE
        }
        syncWindowPosition()
    }

    fun showReadyToInsertState() {
        if (!isShowing) return
        mainHandler.removeCallbacks(hideHintRunnable)
        overlayState = OverlayState.READY_TO_INSERT
        isExpanded = false
        actionPill?.visibility = View.GONE
        hintBanner?.visibility = View.GONE
        readyPill?.visibility = View.VISIBLE
        orbView?.setMode(OrbView.Mode.READY)
        syncWindowPosition()
    }

    fun showTapTextBoxHint() {
        if (!isShowing || overlayState != OverlayState.LISTENING) return
        mainHandler.removeCallbacks(hideHintRunnable)
        if (isExpanded) {
            isExpanded = false
            actionPill?.visibility = View.GONE
        }
        hintBanner?.let { banner ->
            banner.text = "Tap text box"
            banner.setTextColor(COLOR_TEXT_PRIMARY)
            banner.visibility = View.VISIBLE
        }
        syncWindowPosition()
        mainHandler.postDelayed(hideHintRunnable, HINT_DURATION_MS)
    }

    private fun setListeningVisualState() {
        mainHandler.removeCallbacks(hideHintRunnable)
        overlayState = OverlayState.LISTENING
        isExpanded = false
        actionPill?.visibility = View.GONE
        readyPill?.visibility = View.GONE
        hintBanner?.visibility = View.GONE
        orbView?.setMode(OrbView.Mode.LISTENING)
        syncWindowPosition()
    }

    private fun hideTapTextBoxHint() {
        val banner = hintBanner ?: return
        if (overlayState != OverlayState.LISTENING) return
        if (banner.visibility != View.GONE) {
            banner.visibility = View.GONE
            if (isShowing) {
                syncWindowPosition()
            }
        }
    }

    private fun toggleExpanded() {
        if (overlayState != OverlayState.LISTENING) return
        setExpanded(!isExpanded)
    }

    private fun setExpanded(expanded: Boolean) {
        if (overlayState != OverlayState.LISTENING) return
        if (isExpanded == expanded) return
        isExpanded = expanded
        if (expanded) {
            mainHandler.removeCallbacks(hideHintRunnable)
            hintBanner?.visibility = View.GONE
            actionPill?.visibility = View.VISIBLE
        } else {
            actionPill?.visibility = View.GONE
        }
        syncWindowPosition()
    }

    private fun buildOverlayView(): LinearLayout {
        val root = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            clipChildren = false
            clipToPadding = false
        }

        val row = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        mainRow = row

        val orbSlotSize = dp(ORB_SLOT_DP)
        val orb = OrbView(appContext).apply {
            contentDescription = "Listening orb. Tap for actions or drag to move."
            isClickable = true
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(orbSlotSize, orbSlotSize)
        }
        attachOrbTouchHandler(orb)
        orbView = orb

        val pill = buildActionPill().apply {
            visibility = View.GONE
        }
        actionPill = pill

        val ready = buildReadyPill().apply {
            visibility = View.GONE
        }
        readyPill = ready

        row.addView(orb)
        row.addView(pill)

        val banner = TextView(appContext).apply {
            text = "Tap text box"
            visibility = View.GONE
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            elevation = dp(6).toFloat()
            background = roundedRect(
                fillColor = COLOR_PILL_BG,
                radiusPx = dp(12).toFloat(),
                strokeColor = COLOR_PILL_BORDER,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
            }
        }
        hintBanner = banner

        root.addView(row)
        root.addView(banner)
        return root
    }

    private fun buildActionPill(): LinearLayout {
        val pill = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(8).toFloat()
            background = roundedRect(
                fillColor = COLOR_PILL_BG,
                radiusPx = dp(22).toFloat(),
                strokeColor = COLOR_PILL_BORDER,
            )
            setPadding(dp(5), dp(5), dp(5), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val finishBtn = TextView(appContext).apply {
            text = "✓ Finish"
            contentDescription = "Finish and insert dictation"
            gravity = Gravity.CENTER
            maxLines = 1
            setTextColor(COLOR_FINISH_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isClickable = true
            isFocusable = false
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rippleRoundedRect(
                fillColor = COLOR_FINISH_BG,
                rippleColor = COLOR_FINISH_RIPPLE,
                radiusPx = dp(17).toFloat(),
                strokeColor = COLOR_FINISH_BORDER,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(5)
            }
            setOnClickListener { onFinishClicked() }
        }

        val cancelBtn = TextView(appContext).apply {
            text = "✕ Cancel"
            contentDescription = "Cancel dictation"
            gravity = Gravity.CENTER
            maxLines = 1
            setTextColor(COLOR_CANCEL_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isClickable = true
            isFocusable = false
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = rippleRoundedRect(
                fillColor = COLOR_CANCEL_BG,
                rippleColor = COLOR_CANCEL_RIPPLE,
                radiusPx = dp(17).toFloat(),
                strokeColor = COLOR_CANCEL_BORDER,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { onDismissClicked() }
        }

        pill.addView(finishBtn)
        pill.addView(cancelBtn)
        return pill
    }

    private fun buildReadyPill(): LinearLayout {
        val pill = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(8).toFloat()
            background = roundedRect(
                fillColor = COLOR_PILL_BG,
                radiusPx = dp(22).toFloat(),
                strokeColor = COLOR_FINISH_BORDER,
            )
            setPadding(dp(12), dp(5), dp(5), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val label = TextView(appContext).apply {
            text = "Tap text box"
            gravity = Gravity.CENTER
            maxLines = 1
            setTextColor(COLOR_FINISH_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(8)
            }
        }

        val discardBtn = TextView(appContext).apply {
            text = "✕"
            contentDescription = "Discard ready dictation"
            gravity = Gravity.CENTER
            maxLines = 1
            setTextColor(COLOR_CANCEL_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isClickable = true
            isFocusable = false
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = rippleRoundedRect(
                fillColor = COLOR_CANCEL_BG,
                rippleColor = COLOR_CANCEL_RIPPLE,
                radiusPx = dp(15).toFloat(),
                strokeColor = COLOR_CANCEL_BORDER,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { onDismissClicked() }
        }

        pill.addView(label)
        pill.addView(discardBtn)
        return pill
    }

    private fun attachOrbTouchHandler(orb: OrbView) {
        val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startOrbX = 0
        var startOrbY = 0
        var isDragging = false

        orb.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startOrbX = orbX
                    startOrbY = orbY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        isDragging = true
                        if (isExpanded) {
                            isExpanded = false
                            actionPill?.visibility = View.GONE
                        }
                        if (overlayState == OverlayState.LISTENING && hintBanner?.visibility == View.VISIBLE) {
                            mainHandler.removeCallbacks(hideHintRunnable)
                            hintBanner?.visibility = View.GONE
                        }
                    }
                    if (isDragging) {
                        val (screenW, screenH) = screenDimensions()
                        orbX = clampOrbX(startOrbX + dx.toInt(), screenW)
                        orbY = clampOrbY(startOrbY + dy.toInt(), screenH)
                        savedOrbX = orbX
                        savedOrbY = orbY
                        syncWindowPosition()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        view.performClick()
                        if (overlayState == OverlayState.LISTENING) {
                            toggleExpanded()
                        }
                    }
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun syncWindowPosition() {
        val root = overlayView ?: return
        val row = mainRow ?: return
        val orb = orbView ?: return
        val params = layoutParams ?: return
        if (!isShowing) return

        val (screenW, screenH) = screenDimensions()
        val orbSlotSize = dp(ORB_SLOT_DP)
        val edgeMargin = dp(EDGE_MARGIN_DP)
        val pillGap = dp(PILL_GAP_DP)

        orbX = clampOrbX(orbX, screenW)
        orbY = clampOrbY(orbY, screenH)

        val onRightHalf = (orbX + orbSlotSize / 2) >= (screenW / 2)
        val activePill: LinearLayout? = when {
            overlayState == OverlayState.READY_TO_INSERT -> readyPill
            overlayState == OverlayState.LISTENING && isExpanded -> actionPill
            else -> null
        }

        if (activePill != null) {
            root.gravity = Gravity.START
            val pillLp = (activePill.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )

            if (onRightHalf) {
                if (row.childCount != 2 || row.getChildAt(0) !== activePill || row.getChildAt(1) !== orb) {
                    row.removeAllViews()
                    row.addView(activePill)
                    row.addView(orb)
                }
                pillLp.marginStart = 0
                pillLp.marginEnd = pillGap
            } else {
                if (row.childCount != 2 || row.getChildAt(0) !== orb || row.getChildAt(1) !== activePill) {
                    row.removeAllViews()
                    row.addView(orb)
                    row.addView(activePill)
                }
                pillLp.marginStart = pillGap
                pillLp.marginEnd = 0
            }
            activePill.layoutParams = pillLp

            val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            activePill.measure(unspecified, unspecified)
            val pillW = activePill.measuredWidth
            val totalW = orbSlotSize + pillGap + pillW
            val desiredX = if (onRightHalf) orbX - (pillW + pillGap) else orbX
            val maxX = (screenW - totalW - edgeMargin).coerceAtLeast(edgeMargin)
            params.x = desiredX.coerceIn(edgeMargin, maxX)
            params.y = orbY
        } else {
            if (row.childCount != 1 || row.getChildAt(0) !== orb) {
                row.removeAllViews()
                row.addView(orb)
            }
            if (hintBanner?.visibility == View.VISIBLE) {
                val banner = hintBanner!!
                root.gravity = if (onRightHalf) Gravity.END else Gravity.START
                val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                banner.measure(unspecified, unspecified)
                val windowW = max(orbSlotSize, banner.measuredWidth)
                val desiredX = if (onRightHalf) orbX + orbSlotSize - windowW else orbX
                val maxX = (screenW - windowW - edgeMargin).coerceAtLeast(edgeMargin)
                params.x = desiredX.coerceIn(edgeMargin, maxX)
                params.y = orbY
            } else {
                root.gravity = Gravity.START
                params.x = orbX
                params.y = orbY
            }
        }

        try {
            windowManager.updateViewLayout(root, params)
        } catch (_: Exception) {
            // Window may have been detached concurrently.
        }
    }

    private fun screenDimensions(): Pair<Int, Int> {
        val dm = appContext.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun clampOrbX(rawX: Int, screenW: Int): Int {
        val orbSlotSize = dp(ORB_SLOT_DP)
        val margin = dp(EDGE_MARGIN_DP)
        val maxX = (screenW - orbSlotSize - margin).coerceAtLeast(margin)
        return rawX.coerceIn(margin, maxX)
    }

    private fun clampOrbY(rawY: Int, screenH: Int): Int {
        val orbSlotSize = dp(ORB_SLOT_DP)
        val topMargin = dp(VERTICAL_SAFE_MARGIN_DP)
        val bottomMargin = dp(VERTICAL_SAFE_MARGIN_DP)
        val maxY = (screenH - orbSlotSize - bottomMargin).coerceAtLeast(topMargin)
        return rawY.coerceIn(topMargin, maxY)
    }

    private fun clearReferences() {
        overlayView = null
        mainRow = null
        orbView = null
        actionPill = null
        readyPill = null
        hintBanner = null
        layoutParams = null
        isShowing = false
        isExpanded = false
        overlayState = OverlayState.LISTENING
    }

    private fun formatElapsed(seconds: Float): String {
        val totalSeconds = seconds.coerceAtLeast(0f).toInt()
        val minutes = totalSeconds / 60
        val remainderSeconds = totalSeconds % 60
        return String.format(Locale.US, "%d:%02d", minutes, remainderSeconds)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics,
        ).toInt()
    }

    private fun roundedRect(fillColor: Int, radiusPx: Float, strokeColor: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun rippleRoundedRect(
        fillColor: Int,
        rippleColor: Int,
        radiusPx: Float,
        strokeColor: Int? = null,
    ): RippleDrawable {
        val content = roundedRect(fillColor, radiusPx, strokeColor)
        val mask = roundedRect(Color.WHITE, radiusPx)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    /**
     * Custom ~64dp circular glowing orb view with reactive outer ring, pulsing emerald dot,
     * centered live elapsed timer, and compact corner status badge.
     */
    private class OrbView(context: Context) : View(context) {
        enum class Mode {
            LISTENING,
            FINISHING,
            READY,
        }

        private var mode: Mode = Mode.LISTENING
        private var smoothedLevel: Float = 0f
        private var elapsedLabel: String = "0:00"
        private var inFlightChunks: Int = 0
        private var completedChunks: Int = 0

        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x66000000
        }
        private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_ORB_BODY
        }
        private val innerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = COLOR_ORB_INNER_BORDER
            strokeWidth = dpF(1f)
        }
        private val glowRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val timerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_TEXT_PRIMARY
            textAlign = Paint.Align.CENTER
            textSize = spF(13f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        private val statusGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = spF(24f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.2f)
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = spF(10f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        fun setMode(newMode: Mode) {
            if (mode != newMode) {
                mode = newMode
                invalidate()
            }
        }

        fun setElapsedText(text: String) {
            if (elapsedLabel != text) {
                elapsedLabel = text
                invalidate()
            }
        }

        fun pushAmplitude(rawLevel: Float) {
            val clamped = rawLevel.coerceIn(0f, 1f)
            val target = sqrt((clamped * 3.5f).coerceIn(0f, 1f))
            // Fast attack, smooth decay so the ring breathes naturally with speech.
            smoothedLevel = if (target > smoothedLevel) {
                smoothedLevel + (target - smoothedLevel) * 0.65f
            } else {
                smoothedLevel + (target - smoothedLevel) * 0.25f
            }
            invalidate()
        }

        fun setPartStatus(inFlight: Int, completed: Int) {
            if (inFlightChunks != inFlight || completedChunks != completed) {
                inFlightChunks = inFlight
                completedChunks = completed
                invalidate()
            }
        }

        override fun performClick(): Boolean {
            return super.performClick()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val cx = w / 2f
            val cy = h / 2f
            val orbRadius = (minOf(w, h) / 2f - dpF(4f)).coerceAtLeast(dpF(24f))

            // 1. Subtle drop shadow & dark elevated circular body (#141923)
            canvas.drawCircle(cx, cy + dpF(1.8f), orbRadius + dpF(0.8f), shadowPaint)
            canvas.drawCircle(cx, cy, orbRadius, bodyPaint)
            canvas.drawCircle(cx, cy, orbRadius - dpF(0.5f), innerBorderPaint)

            when (mode) {
                Mode.FINISHING -> {
                    val ringStroke = dpF(2.8f)
                    val ringRadius = orbRadius - (ringStroke / 2f)
                    glowRingPaint.color = ColorUtils.setAlphaComponent(COLOR_RING_MID, 68)
                    glowRingPaint.strokeWidth = ringStroke + dpF(4.4f)
                    canvas.drawCircle(cx, cy, ringRadius, glowRingPaint)

                    ringPaint.color = ColorUtils.setAlphaComponent(COLOR_RING_MID, 235)
                    ringPaint.strokeWidth = ringStroke
                    canvas.drawCircle(cx, cy, ringRadius, ringPaint)

                    statusGlyphPaint.color = COLOR_RING_MID
                    statusGlyphPaint.textSize = spF(20f)
                    val fm = statusGlyphPaint.fontMetrics
                    val baseline = cy - (fm.ascent + fm.descent) / 2f
                    canvas.drawText("…", cx, baseline, statusGlyphPaint)
                    return
                }
                Mode.READY -> {
                    val ringStroke = dpF(3.0f)
                    val ringRadius = orbRadius - (ringStroke / 2f)
                    glowRingPaint.color = ColorUtils.setAlphaComponent(COLOR_RING_PEAK, 88)
                    glowRingPaint.strokeWidth = ringStroke + dpF(5.0f)
                    canvas.drawCircle(cx, cy, ringRadius, glowRingPaint)

                    ringPaint.color = COLOR_RING_PEAK
                    ringPaint.strokeWidth = ringStroke
                    canvas.drawCircle(cx, cy, ringRadius, ringPaint)

                    statusGlyphPaint.color = COLOR_RING_PEAK
                    statusGlyphPaint.textSize = spF(24f)
                    val fm = statusGlyphPaint.fontMetrics
                    val baseline = cy - (fm.ascent + fm.descent) / 2f
                    canvas.drawText("✓", cx, baseline, statusGlyphPaint)
                    return
                }
                Mode.LISTENING -> Unit
            }

            val t = smoothedLevel.coerceIn(0f, 1f)
            val ringColor = if (t <= 0.5f) {
                ColorUtils.blendARGB(COLOR_RING_IDLE, COLOR_RING_MID, t * 2f)
            } else {
                ColorUtils.blendARGB(COLOR_RING_MID, COLOR_RING_PEAK, (t - 0.5f) * 2f)
            }

            // 2. Reactive glowing outer ring
            val ringStroke = dpF(2.2f) + (t * dpF(2.0f))
            val ringRadius = orbRadius - (ringStroke / 2f)
            if (t > 0.06f) {
                val glowAlpha = (t * 92f).toInt().coerceIn(0, 92)
                glowRingPaint.color = ColorUtils.setAlphaComponent(ringColor, glowAlpha)
                glowRingPaint.strokeWidth = ringStroke + dpF(4.8f)
                canvas.drawCircle(cx, cy, ringRadius, glowRingPaint)
            }
            val ringAlpha = (168 + (t * 87f).toInt()).coerceIn(168, 255)
            ringPaint.color = ColorUtils.setAlphaComponent(ringColor, ringAlpha)
            ringPaint.strokeWidth = ringStroke
            canvas.drawCircle(cx, cy, ringRadius, ringPaint)

            // 3. Tiny pulsing emerald dot above the timer
            val dotColor = ColorUtils.blendARGB(COLOR_LIVE_DOT_IDLE, COLOR_LIVE_DOT_ACTIVE, t)
            val dotCy = cy - dpF(13f)
            val dotRadius = dpF(2.8f) + (t * dpF(1.2f))
            if (t > 0.1f) {
                dotHaloPaint.color = ColorUtils.setAlphaComponent(dotColor, (t * 80f).toInt().coerceIn(0, 80))
                canvas.drawCircle(cx, dotCy, dotRadius + dpF(2.4f), dotHaloPaint)
            }
            dotPaint.color = dotColor
            canvas.drawCircle(cx, dotCy, dotRadius, dotPaint)

            // 4. Crisp centered live elapsed timer
            val fm = timerPaint.fontMetrics
            val textBaseline = cy + dpF(4.5f) - (fm.ascent + fm.descent) / 2f
            canvas.drawText(elapsedLabel, cx, textBaseline, timerPaint)

            // 5. Compact corner status badge (visible only when parts are transcribing or saved)
            if (inFlightChunks > 0 || completedChunks > 0) {
                val badgeRadius = dpF(9.5f)
                val badgeCx = (cx + orbRadius * 0.72f).coerceAtMost(w - badgeRadius - dpF(1f))
                val badgeCy = (cy - orbRadius * 0.72f).coerceAtLeast(badgeRadius + dpF(1f))

                val badgeLabel: String
                if (inFlightChunks > 0) {
                    badgeBgPaint.color = COLOR_BADGE_AMBER_BG
                    badgeStrokePaint.color = COLOR_BADGE_AMBER_BORDER
                    badgeTextPaint.color = COLOR_BADGE_AMBER_TEXT
                    badgeLabel = "…"
                } else {
                    badgeBgPaint.color = COLOR_BADGE_EMERALD_BG
                    badgeStrokePaint.color = COLOR_BADGE_EMERALD_BORDER
                    badgeTextPaint.color = COLOR_BADGE_EMERALD_TEXT
                    badgeLabel = completedChunks.toString()
                }

                canvas.drawCircle(badgeCx, badgeCy, badgeRadius, badgeBgPaint)
                canvas.drawCircle(badgeCx, badgeCy, badgeRadius, badgeStrokePaint)

                val bfm = badgeTextPaint.fontMetrics
                val badgeBaseline = badgeCy - (bfm.ascent + bfm.descent) / 2f
                canvas.drawText(badgeLabel, badgeCx, badgeBaseline, badgeTextPaint)
            }
        }

        private fun dpF(value: Float): Float {
            return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                resources.displayMetrics,
            )
        }

        private fun spF(value: Float): Float {
            return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                value,
                resources.displayMetrics,
            )
        }
    }

    companion object {
        private const val ORB_SLOT_DP = 72
        private const val EDGE_MARGIN_DP = 12
        private const val VERTICAL_SAFE_MARGIN_DP = 44
        private const val PILL_GAP_DP = 8
        private const val DEFAULT_Y_FRACTION = 0.62f
        private const val HINT_DURATION_MS = 2_600L

        // Remember user's last orb position across scroll hides during the process lifetime.
        private var savedOrbX: Int? = null
        private var savedOrbY: Int? = null

        private const val COLOR_ORB_BODY = 0xFF141923.toInt()
        private const val COLOR_ORB_INNER_BORDER = 0xFF242E40.toInt()
        private const val COLOR_RING_IDLE = 0xFF3D4A5C.toInt()
        private const val COLOR_RING_MID = 0xFF38BDF8.toInt()
        private const val COLOR_RING_PEAK = 0xFF34D399.toInt()

        private const val COLOR_LIVE_DOT_IDLE = 0xFF2D6A56.toInt()
        private const val COLOR_LIVE_DOT_ACTIVE = 0xFF34D399.toInt()

        private const val COLOR_BADGE_AMBER_BG = 0xFF3A280D.toInt()
        private const val COLOR_BADGE_AMBER_BORDER = 0xFFF59E0B.toInt()
        private const val COLOR_BADGE_AMBER_TEXT = 0xFFFDE68A.toInt()

        private const val COLOR_BADGE_EMERALD_BG = 0xFF102B22.toInt()
        private const val COLOR_BADGE_EMERALD_BORDER = 0xFF34D399.toInt()
        private const val COLOR_BADGE_EMERALD_TEXT = 0xFF6EE7B7.toInt()

        private const val COLOR_PILL_BG = 0xF5141923.toInt()
        private const val COLOR_PILL_BORDER = 0xFF2B3548.toInt()

        private const val COLOR_FINISH_BG = 0xFF123026.toInt()
        private const val COLOR_FINISH_BORDER = 0xFF2E7D62.toInt()
        private const val COLOR_FINISH_TEXT = 0xFF34D399.toInt()
        private const val COLOR_FINISH_RIPPLE = 0x3334D399

        private const val COLOR_CANCEL_BG = 0xFF231B24.toInt()
        private const val COLOR_CANCEL_BORDER = 0xFF473345.toInt()
        private const val COLOR_CANCEL_TEXT = 0xFFFCA5A5.toInt()
        private const val COLOR_CANCEL_RIPPLE = 0x33F87171

        private const val COLOR_TEXT_PRIMARY = 0xFFF8FAFC.toInt()
    }
}
