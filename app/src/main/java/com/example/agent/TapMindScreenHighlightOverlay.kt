package com.example.agent

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max

enum class HighlightShape {
    ROUNDED_BOX,
    PULSE_CIRCLE,
    SPOTLIGHT_BOX
}

data class ScreenHighlightSpec(
    val rectPx: RectF,
    val label: String = "",
    val accentColor: Int = Color.rgb(0, 245, 212),
    val shape: HighlightShape = HighlightShape.ROUNDED_BOX,
    val dimBackground: Boolean = false
)

/**
 * Full-Screen Touch-Pass-Through Visual Screen Marker & Highlighter Overlay.
 *
 * - Uses `FLAG_NOT_TOUCHABLE or FLAG_NOT_FOCUSABLE` so user touches pass straight through to underlying apps.
 * - Draws animated glowing neon boxes, corner reticles, concentric pulse rings, optional spotlight dim cutout,
 *   and smart-clamped callout label pills with directional pointer arrows.
 * - Safely detaches (`setAllTemporarilyHidden(true)`) during `takeScreenshot()` and synthetic touches so
 *   AI screenshots stay unobstructed and Android `filterTouchesWhenObscured` never blocks taps.
 */
class TapMindScreenHighlightOverlay(
    private val context: Context,
    private val useApplicationOverlay: Boolean = false
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var highlightView: HighlightCanvasView? = null
    private var pulseAnimator: ValueAnimator? = null
    private var autoHideRunnable: Runnable? = null
    private var isAttached = false

    @Volatile
    private var temporaryHideDepth = 0

    @Volatile
    private var activeSpecs: List<ScreenHighlightSpec> = emptyList()

    @Volatile
    private var expiresAtUptimeMs: Long = 0L

    init {
        registerInstance(this)
    }

    fun showHighlights(
        highlights: List<ScreenHighlightSpec>,
        durationMs: Long = 5200L
    ) {
        val cleanList = highlights.filter { !it.rectPx.isEmpty }
        if (cleanList.isEmpty()) {
            clearHighlights()
            return
        }
        val safeDuration = durationMs.coerceIn(220L, 20_000L)
        activeSpecs = cleanList
        expiresAtUptimeMs = SystemClock.uptimeMillis() + safeDuration

        runOnMain {
            cancelAutoHideTimer()
            if (temporaryHideDepth <= 0) {
                attachOrUpdateOnMainLocked(cleanList)
            }
            val r = Runnable { clearHighlightsOnMain() }
            autoHideRunnable = r
            mainHandler.postDelayed(r, safeDuration)
        }
    }

    fun flashActionTarget(
        rectPx: RectF,
        label: String = "",
        accentColor: Int = Color.rgb(0, 245, 212),
        durationMs: Long = 320L
    ) {
        showHighlights(
            highlights = listOf(
                ScreenHighlightSpec(
                    rectPx = rectPx,
                    label = label,
                    accentColor = accentColor,
                    shape = HighlightShape.ROUNDED_BOX,
                    dimBackground = false
                )
            ),
            durationMs = durationMs
        )
    }

    fun clearHighlights() {
        activeSpecs = emptyList()
        expiresAtUptimeMs = 0L
        runOnMain {
            clearHighlightsOnMain()
        }
    }

    fun setTemporarilyHidden(hidden: Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return applyTemporaryHiddenOnMain(hidden)
        }
        var detachedNow = false
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                detachedNow = applyTemporaryHiddenOnMain(hidden)
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(220L, TimeUnit.MILLISECONDS) }
        return detachedNow
    }

    private fun applyTemporaryHiddenOnMain(hidden: Boolean): Boolean {
        if (hidden) {
            temporaryHideDepth++
            if (isAttached) {
                detachImmediateOnMain()
                return true
            }
            return false
        } else {
            if (temporaryHideDepth > 0) temporaryHideDepth--
            val stillValid = temporaryHideDepth == 0 &&
                activeSpecs.isNotEmpty() &&
                SystemClock.uptimeMillis() < expiresAtUptimeMs
            if (stillValid) {
                attachOrUpdateOnMainLocked(activeSpecs)
            }
            return false
        }
    }

    private fun attachOrUpdateOnMainLocked(specs: List<ScreenHighlightSpec>) {
        if (useApplicationOverlay && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            return
        }
        val view = highlightView ?: HighlightCanvasView(context).also { highlightView = it }
        view.updateSpecs(specs)

        if (!isAttached) {
            val windowType = if (useApplicationOverlay) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }
            } else {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            runCatching {
                windowManager.addView(view, params)
                isAttached = true
            }.onFailure { err ->
                Log.w(TAG, "Failed to attach ScreenHighlightOverlay: ${err.message}")
                isAttached = false
            }
        }
        startPulseAnimationOnMain()
    }

    private fun startPulseAnimationOnMain() {
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator?.cancel()
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 680L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                highlightView?.setPulseProgress((anim.animatedValue as? Float) ?: 0f)
            }
            start()
        }
    }

    private fun clearHighlightsOnMain() {
        cancelAutoHideTimer()
        activeSpecs = emptyList()
        expiresAtUptimeMs = 0L
        detachImmediateOnMain()
        AgentRuntimeState.update { stateNow ->
            if (stateNow.activeScreenHighlightLabel.isNotBlank()) {
                stateNow.copy(activeScreenHighlightLabel = "")
            } else {
                stateNow
            }
        }
    }

    private fun detachImmediateOnMain() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        val view = highlightView
        if (isAttached && view != null) {
            runCatching { windowManager.removeViewImmediate(view) }
                .onFailure { runCatching { windowManager.removeView(view) } }
        }
        isAttached = false
    }

    private fun cancelAutoHideTimer() {
        autoHideRunnable?.let { mainHandler.removeCallbacks(it) }
        autoHideRunnable = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private class HighlightCanvasView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private var specs: List<ScreenHighlightSpec> = emptyList()
        private var pulseProgress: Float = 0.5f

        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(138, 4, 8, 18)
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val fillTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(235, 10, 16, 30)
        }
        private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
        }
        private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13.5f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        private val scrimPath = Path()
        private val pointerPath = Path()
        private val tempRect = RectF()
        private val textBounds = Rect()

        fun updateSpecs(newSpecs: List<ScreenHighlightSpec>) {
            specs = newSpecs
            invalidate()
        }

        fun setPulseProgress(value: Float) {
            pulseProgress = value.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (specs.isEmpty() || width <= 0 || height <= 0) return

            val pad = 6f * density
            val expand = pulseProgress * 5f * density
            val needsSpotlightScrim = specs.any { it.dimBackground || it.shape == HighlightShape.SPOTLIGHT_BOX }

            if (needsSpotlightScrim) {
                scrimPath.reset()
                scrimPath.fillType = Path.FillType.EVEN_ODD
                scrimPath.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
                for (spec in specs) {
                    tempRect.set(
                        (spec.rectPx.left - pad).coerceAtLeast(0f),
                        (spec.rectPx.top - pad).coerceAtLeast(0f),
                        (spec.rectPx.right + pad).coerceAtMost(width.toFloat()),
                        (spec.rectPx.bottom + pad).coerceAtMost(height.toFloat())
                    )
                    if (spec.shape == HighlightShape.PULSE_CIRCLE) {
                        val r = (max(tempRect.width(), tempRect.height()) * 0.56f).coerceAtLeast(28f * density)
                        scrimPath.addCircle(tempRect.centerX(), tempRect.centerY(), r, Path.Direction.CW)
                    } else {
                        scrimPath.addRoundRect(tempRect, 14f * density, 14f * density, Path.Direction.CW)
                    }
                }
                canvas.drawPath(scrimPath, scrimPaint)
            }

            for (spec in specs) {
                val baseRect = RectF(
                    (spec.rectPx.left - pad).coerceIn(2f, width - 8f),
                    (spec.rectPx.top - pad).coerceIn(2f, height - 8f),
                    (spec.rectPx.right + pad).coerceIn(8f, width - 2f),
                    (spec.rectPx.bottom + pad).coerceIn(8f, height - 2f)
                )
                val animatedRect = RectF(
                    (baseRect.left - expand * 0.6f).coerceAtLeast(2f),
                    (baseRect.top - expand * 0.6f).coerceAtLeast(2f),
                    (baseRect.right + expand * 0.6f).coerceAtMost(width - 2f),
                    (baseRect.bottom + expand * 0.6f).coerceAtMost(height - 2f)
                )

                val red = Color.red(spec.accentColor)
                val green = Color.green(spec.accentColor)
                val blue = Color.blue(spec.accentColor)

                fillTintPaint.color = Color.argb((22 + (pulseProgress * 22)).toInt(), red, green, blue)
                glowPaint.color = Color.argb((85 + (pulseProgress * 75)).toInt(), red, green, blue)
                glowPaint.strokeWidth = 9f * density
                strokePaint.color = spec.accentColor
                strokePaint.strokeWidth = 2.8f * density
                reticlePaint.color = Color.WHITE
                reticlePaint.strokeWidth = 3.2f * density

                if (spec.shape == HighlightShape.PULSE_CIRCLE) {
                    val cx = baseRect.centerX()
                    val cy = baseRect.centerY()
                    val radius = (max(baseRect.width(), baseRect.height()) * 0.54f).coerceAtLeast(24f * density) + expand
                    canvas.drawCircle(cx, cy, radius, fillTintPaint)
                    canvas.drawCircle(cx, cy, radius, glowPaint)
                    canvas.drawCircle(cx, cy, radius, strokePaint)
                    canvas.drawCircle(cx, cy, (radius * 0.62f).coerceAtLeast(10f * density), strokePaint)
                } else {
                    val corner = 12f * density
                    canvas.drawRoundRect(baseRect, corner, corner, fillTintPaint)
                    canvas.drawRoundRect(animatedRect, corner + 2f * density, corner + 2f * density, glowPaint)
                    canvas.drawRoundRect(baseRect, corner, corner, strokePaint)

                    // Draw crisp L-shaped corner targeting reticles
                    val arm = (minOf(baseRect.width(), baseRect.height()) * 0.24f)
                        .coerceIn(10f * density, 24f * density)
                    val l = animatedRect.left
                    val t = animatedRect.top
                    val r = animatedRect.right
                    val b = animatedRect.bottom
                    // Top-left
                    canvas.drawLine(l, t + arm, l, t, reticlePaint)
                    canvas.drawLine(l, t, l + arm, t, reticlePaint)
                    // Top-right
                    canvas.drawLine(r - arm, t, r, t, reticlePaint)
                    canvas.drawLine(r, t, r, t + arm, reticlePaint)
                    // Bottom-left
                    canvas.drawLine(l, b - arm, l, b, reticlePaint)
                    canvas.drawLine(l, b, l + arm, b, reticlePaint)
                    // Bottom-right
                    canvas.drawLine(r - arm, b, r, b, reticlePaint)
                    canvas.drawLine(r, b - arm, r, b, reticlePaint)
                }

                if (spec.label.isNotBlank()) {
                    drawCalloutLabel(canvas, baseRect, spec.label, spec.accentColor)
                }
            }
        }

        private fun drawCalloutLabel(
            canvas: Canvas,
            targetRect: RectF,
            rawLabel: String,
            accentColor: Int
        ) {
            val clean = rawLabel.trim().take(56)
            labelTextPaint.getTextBounds(clean, 0, clean.length, textBounds)
            val horizPad = 12f * density
            val vertPad = 7f * density
            val pillW = (textBounds.width() + horizPad * 2f).coerceAtMost(width - 24f * density)
            val pillH = textBounds.height() + vertPad * 2f + 4f * density
            val arrowSize = 8f * density
            val gap = 10f * density

            val placeAbove = targetRect.top > (pillH + arrowSize + 44f * density)
            val pillTop = if (placeAbove) {
                (targetRect.top - gap - arrowSize - pillH).coerceAtLeast(32f * density)
            } else {
                (targetRect.bottom + gap + arrowSize).coerceAtMost(height - pillH - 24f * density)
            }
            val pillLeft = (targetRect.centerX() - pillW * 0.5f)
                .coerceIn(10f * density, (width - pillW - 10f * density).coerceAtLeast(10f * density))
            val pillRect = RectF(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)

            pillBorderPaint.color = accentColor
            canvas.drawRoundRect(pillRect, 14f * density, 14f * density, pillBgPaint)
            canvas.drawRoundRect(pillRect, 14f * density, 14f * density, pillBorderPaint)

            // Draw pointer arrow triangle from pill toward target center
            val arrowX = targetRect.centerX().coerceIn(pillRect.left + 16f * density, pillRect.right - 16f * density)
            pointerPath.reset()
            if (placeAbove) {
                pointerPath.moveTo(arrowX - arrowSize * 0.7f, pillRect.bottom - 1f)
                pointerPath.lineTo(arrowX + arrowSize * 0.7f, pillRect.bottom - 1f)
                pointerPath.lineTo(arrowX, pillRect.bottom + arrowSize)
            } else {
                pointerPath.moveTo(arrowX - arrowSize * 0.7f, pillRect.top + 1f)
                pointerPath.lineTo(arrowX + arrowSize * 0.7f, pillRect.top + 1f)
                pointerPath.lineTo(arrowX, pillRect.top - arrowSize)
            }
            pointerPath.close()
            canvas.drawPath(pointerPath, pillBgPaint)
            canvas.drawPath(pointerPath, pillBorderPaint)

            val textX = pillRect.left + horizPad
            val textY = pillRect.centerY() - (labelTextPaint.descent() + labelTextPaint.ascent()) * 0.5f
            canvas.drawText(clean, textX, textY, labelTextPaint)
        }
    }

    companion object {
        private const val TAG = "TapMindHighlighter"
        private val activeInstances = CopyOnWriteArrayList<WeakReference<TapMindScreenHighlightOverlay>>()

        private fun registerInstance(instance: TapMindScreenHighlightOverlay) {
            activeInstances.removeAll { it.get() == null }
            if (activeInstances.none { it.get() === instance }) {
                activeInstances.add(WeakReference(instance))
            }
        }

        fun setAllTemporarilyHidden(hidden: Boolean): Boolean {
            var anyDetached = false
            activeInstances.forEach { ref ->
                val inst = ref.get() ?: return@forEach
                if (inst.setTemporarilyHidden(hidden)) {
                    anyDetached = true
                }
            }
            return anyDetached
        }

        fun clearAllGlobalHighlights() {
            activeInstances.forEach { ref ->
                ref.get()?.clearHighlights()
            }
        }

        /**
         * Converts normalized `0..1000` coordinates (plus optional normalized width/height) to screen pixels.
         */
        fun computeNormalizedRectPx(
            normX: Int,
            normY: Int,
            normWidth: Int?,
            normHeight: Int?,
            screenWidthPx: Int,
            screenHeightPx: Int
        ): RectF {
            val w = screenWidthPx.coerceAtLeast(1).toFloat()
            val h = screenHeightPx.coerceAtLeast(1).toFloat()
            val cx = if (normX in 0..1000) (normX / 1000f) * w else normX.toFloat().coerceIn(0f, w)
            val cy = if (normY in 0..1000) (normY / 1000f) * h else normY.toFloat().coerceIn(0f, h)
            val boxW = if (normWidth != null && normWidth > 0) {
                if (normWidth <= 1000) (normWidth / 1000f) * w else normWidth.toFloat()
            } else {
                (w * 0.18f).coerceAtLeast(96f)
            }
            val boxH = if (normHeight != null && normHeight > 0) {
                if (normHeight <= 1000) (normHeight / 1000f) * h else normHeight.toFloat()
            } else {
                (h * 0.08f).coerceAtLeast(72f)
            }
            val left = (cx - boxW * 0.5f).coerceIn(4f, (w - 24f).coerceAtLeast(4f))
            val top = (cy - boxH * 0.5f).coerceIn(4f, (h - 24f).coerceAtLeast(4f))
            val right = (left + boxW).coerceAtMost(w - 4f)
            val bottom = (top + boxH).coerceAtMost(h - 4f)
            return RectF(left, top, right, bottom)
        }
    }
}
