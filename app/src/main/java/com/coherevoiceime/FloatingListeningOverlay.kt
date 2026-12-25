package com.coherevoiceime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import java.util.Locale
import kotlin.math.sqrt

/**
 * Compact, non-focusable TYPE_APPLICATION_OVERLAY floating listening bar shown when a host
 * chat app hides the IME during scrolling. Keeping a visible overlay window attached ensures
 * Android 14/15 keeps the app visibly in the foreground (preventing AudioPolicyService from
 * muting AudioRecord and satisfying Android 15's visible-overlay FGS exemption) while allowing
 * full scroll/touch interaction with the chat above.
 */
internal class FloatingListeningOverlay(
    context: Context,
    private val onDismissClicked: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var overlayView: View? = null
    private var indicatorDot: View? = null
    private var indicatorDotDrawable: GradientDrawable? = null
    private var timerText: TextView? = null
    private var partStatusPill: TextView? = null
    private var waveformView: WaveformView? = null

    var isShowing: Boolean = false
        private set

    fun show(
        elapsedSeconds: Float,
        inFlightChunks: Int,
        completedChunks: Int,
    ): Boolean {
        if (overlayView != null && isShowing) {
            updateElapsed(elapsedSeconds)
            updatePartStatus(inFlightChunks, completedChunks)
            return true
        }
        if (!Settings.canDrawOverlays(appContext)) {
            return false
        }

        val view = buildOverlayView()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(28)
        }

        return try {
            windowManager.addView(view, params)
            overlayView = view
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
        val view = overlayView ?: run {
            isShowing = false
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
        if (!isShowing) return
        timerText?.text = formatElapsed(seconds)
    }

    fun updateAmplitude(rawLevel: Float) {
        if (!isShowing) return
        val clamped = rawLevel.coerceIn(0f, 1f)
        waveformView?.pushAmplitude(clamped)

        val boosted = sqrt((clamped * 3.5f).coerceIn(0f, 1f))
        val dotColor = ColorUtils.blendARGB(COLOR_LIVE_DOT_IDLE, COLOR_LIVE_DOT_ACTIVE, boosted)
        indicatorDotDrawable?.setColor(dotColor)
        indicatorDot?.let { dot ->
            dot.alpha = 0.72f + (boosted * 0.28f)
            val dotScale = 0.90f + (boosted * 0.38f)
            dot.scaleX = dotScale
            dot.scaleY = dotScale
        }
    }

    fun updatePartStatus(inFlightChunks: Int, completedChunks: Int) {
        if (!isShowing) return
        val pill = partStatusPill ?: return
        when {
            inFlightChunks > 0 -> {
                val partNumber = completedChunks + 1
                pill.visibility = View.VISIBLE
                pill.text = "Transcribing part $partNumber…"
                pill.setTextColor(COLOR_ACCENT_BLUE_TEXT)
                pill.background = roundedRect(
                    fillColor = COLOR_PILL_ACTIVE_BG,
                    radiusPx = dp(9).toFloat(),
                    strokeColor = COLOR_PILL_ACTIVE_BORDER,
                )
            }
            completedChunks > 0 -> {
                pill.visibility = View.VISIBLE
                pill.text = "$completedChunks saved"
                pill.setTextColor(COLOR_TEXT_SECONDARY)
                pill.background = roundedRect(
                    fillColor = COLOR_PILL_MUTED_BG,
                    radiusPx = dp(9).toFloat(),
                    strokeColor = COLOR_BORDER,
                )
            }
            else -> {
                pill.visibility = View.GONE
            }
        }
    }

    private fun buildOverlayView(): View {
        val wrapper = FrameLayout(appContext).apply {
            setPadding(dp(12), dp(2), dp(12), dp(2))
        }

        val card = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            elevation = dp(10).toFloat()
            background = roundedRect(
                fillColor = COLOR_CARD_BG,
                radiusPx = dp(18).toFloat(),
                strokeColor = COLOR_CARD_BORDER,
            )
            setPadding(dp(14), dp(8), dp(10), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val leftColumn = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        // Top row: glowing emerald dot + "Listening" + timer + part status pill
        val topRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_LIVE_DOT_IDLE)
        }
        indicatorDotDrawable = dotDrawable

        val dotView = View(appContext).apply {
            background = dotDrawable
            alpha = 0.78f
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(6)
            }
        }
        indicatorDot = dotView

        val listeningLabel = TextView(appContext).apply {
            text = "Listening"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(7)
            }
        }

        val timer = TextView(appContext).apply {
            text = formatElapsed(0f)
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        timerText = timer

        val topSpacer = View(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                marginStart = dp(6)
            }
        }

        val pill = TextView(appContext).apply {
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        partStatusPill = pill

        topRow.addView(dotView)
        topRow.addView(listeningLabel)
        topRow.addView(timer)
        topRow.addView(topSpacer)
        topRow.addView(pill)

        // Bottom row: compact glowing waveform + subtle hint text
        val bottomRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(5)
            }
        }

        val compactWave = WaveformView(appContext, barCount = 13).apply {
            layoutParams = LinearLayout.LayoutParams(dp(104), dp(20))
        }
        waveformView = compactWave

        val hintText = TextView(appContext).apply {
            text = "Tap text box to finish"
            setTextColor(COLOR_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                marginStart = dp(10)
            }
        }

        bottomRow.addView(compactWave)
        bottomRow.addView(hintText)

        leftColumn.addView(topRow)
        leftColumn.addView(bottomRow)

        val dismissButton = TextView(appContext).apply {
            text = "✕"
            contentDescription = "Cancel recording"
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isClickable = true
            isFocusable = false
            background = rippleRoundedRect(
                fillColor = COLOR_DISMISS_BG,
                rippleColor = COLOR_DISMISS_RIPPLE,
                radiusPx = dp(17).toFloat(),
                strokeColor = COLOR_BORDER,
            )
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginStart = dp(8)
            }
            setOnClickListener { onDismissClicked() }
        }

        card.addView(leftColumn)
        card.addView(dismissButton)
        wrapper.addView(card)
        return wrapper
    }

    private fun clearReferences() {
        overlayView = null
        indicatorDot = null
        indicatorDotDrawable = null
        timerText = null
        partStatusPill = null
        waveformView = null
        isShowing = false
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

    companion object {
        private const val COLOR_CARD_BG = 0xF5111622.toInt()
        private const val COLOR_CARD_BORDER = 0xFF2B3548.toInt()
        private const val COLOR_BORDER = 0xFF252D3D.toInt()
        private const val COLOR_DISMISS_BG = 0xFF1A2232.toInt()
        private const val COLOR_DISMISS_RIPPLE = 0x3394A3B8

        private const val COLOR_LIVE_DOT_IDLE = 0xFF2D6A56.toInt()
        private const val COLOR_LIVE_DOT_ACTIVE = 0xFF34D399.toInt()

        private const val COLOR_PILL_ACTIVE_BG = 0xFF172B4D.toInt()
        private const val COLOR_PILL_ACTIVE_BORDER = 0xFF2563EB.toInt()
        private const val COLOR_PILL_MUTED_BG = 0xFF1B2230.toInt()
        private const val COLOR_ACCENT_BLUE_TEXT = 0xFF60A5FA.toInt()

        private const val COLOR_TEXT_PRIMARY = 0xFFF1F5F9.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFF94A3B8.toInt()
        private const val COLOR_TEXT_MUTED = 0xFF64748B.toInt()
    }
}
