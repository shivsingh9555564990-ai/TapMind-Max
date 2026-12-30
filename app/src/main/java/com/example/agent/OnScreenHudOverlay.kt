package com.example.agent

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.text.method.ScrollingMovementMethod
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.example.R
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Draggable Skydive-Style Floating AI Orb + Live Status Pill + Text Reply Bubble + Hold-for-Keyboard Bar.
 *
 * - Standby Floating Mode: Clean dark orb displaying `T` with small `ON` below and ZERO idle animation.
 * - Single Tap on Floating Orb: Activates voice listening with animated Blue Edge Glow.
 * - Long-Press (Hold ~420ms) on Floating Orb: Opens focusable inline text input + soft keyboard for silent testing/typing.
 * - During Task Mode Execution: Shows real-time phase (`Thinking`, `Skill`, `Click`, `Wait`, `Paused`) + `✕` stop button.
 * - Short Text Reply Card below orb displays Normal AI's 1–3 sentence response (zero TTS speech in floating mode).
 * - Entirely detached from WindowManager during AI screenshots and synthetic touch/scroll gestures.
 */
class OnScreenHudOverlay(
    private val context: Context,
    private val useApplicationOverlay: Boolean = false
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootContainer: FrameLayout? = null
    private var rootColumn: LinearLayout? = null
    private var rowContainer: LinearLayout? = null

    private var ballContainer: FrameLayout? = null
    private var standbyColumn: LinearLayout? = null
    private var standbyTopText: TextView? = null
    private var standbySubText: TextView? = null
    private var activeSymbolText: TextView? = null

    private var pillContainer: LinearLayout? = null
    private var pillTopRow: LinearLayout? = null
    private var phaseDotView: View? = null
    private var pillPhaseText: TextView? = null
    private var pillCloseButton: TextView? = null
    private var pillDetailText: TextView? = null

    private var replyBubbleCard: LinearLayout? = null
    private var replyBubbleTitle: TextView? = null
    private var replyBubbleClose: TextView? = null
    private var replyBubbleBody: TextView? = null

    private var keyboardInputCard: LinearLayout? = null
    private var keyboardEditText: EditText? = null
    private var keyboardSendButton: TextView? = null
    private var keyboardCloseButton: TextView? = null

    private var ballBackgroundDrawable: GradientDrawable? = null
    private var pillBackgroundDrawable: GradientDrawable? = null
    private var dotBackgroundDrawable: GradientDrawable? = null

    private var isAttached = false
    private var isPillOnRightSide = false
    private var isKeyboardBarOpen = false

    @Volatile
    private var shouldStayVisible = false

    @Volatile
    private var userClosedLatch = false

    @Volatile
    private var temporaryHideDepth = 0
    private val isTemporarilyHidden: Boolean
        get() = temporaryHideDepth > 0

    @Volatile
    private var currentIsPaused: Boolean = false

    @Volatile
    private var latestIsListeningMic: Boolean = false

    @Volatile
    private var latestBadge: String = "IDLE"

    @Volatile
    private var latestStatusText: String = ""

    @Volatile
    private var latestFloatingSkydiveMode: Boolean = false

    @Volatile
    private var latestReplyText: String = ""

    @Volatile
    private var latestReplySeq: Long = 0L

    private var lastAccentColor: Int = 0
    private var lastShouldPulse: Boolean = false
    private var lastStrokeWidthPx: Int = -1
    private var windowLayoutParams: WindowManager.LayoutParams? = null
    private var activeFlingAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null
    private var pendingShowRunnable: Runnable? = null

    private var activeReplySeq: Long = 0L
    private var activeReplySourceText: String = ""
    private var activeReplyDismissedText: String = ""
    private var activeReplyShownCount: Int = 0
    private var activeReplyFinishedTypingAtUptimeMs: Long = 0L
    private var activeReplyHoldMs: Long = 0L
    private var activeReplyFadingOut: Boolean = false
    private var typewriterRunnable: Runnable? = null
    private var autoDismissRunnable: Runnable? = null
    private var replyFadeAnimator: ValueAnimator? = null

    private var savedBallX: Int? = null
    private var savedBallY: Int? = null

    init {
        registerInstance(this)
        loadSavedBallPosition()
    }

    fun allowShowAfterNewUserStart() {
        userClosedLatch = false
    }

    fun setTemporarilyHiddenForClick(hidden: Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return applyTemporaryHiddenStateOnMain(hidden)
        }
        var detachedNow = false
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                detachedNow = applyTemporaryHiddenStateOnMain(hidden)
            } finally {
                latch.countDown()
            }
        }
        runCatching {
            latch.await(260L, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        return detachedNow
    }

    private fun cancelReplyAnimationsAndTimers() {
        typewriterRunnable?.let { mainHandler.removeCallbacks(it) }
        typewriterRunnable = null
        autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        autoDismissRunnable = null
        replyFadeAnimator?.cancel()
        replyFadeAnimator = null
    }

    private fun resetActiveReplyTracking() {
        activeReplySeq = 0L
        activeReplySourceText = ""
        activeReplyShownCount = 0
        activeReplyFinishedTypingAtUptimeMs = 0L
        activeReplyHoldMs = 0L
        activeReplyFadingOut = false
    }

    private fun markReplyAsDismissed(replyText: String, replySeq: Long) {
        if (replySeq > globalLastDismissedReplySeq) {
            globalLastDismissedReplySeq = replySeq
        }
        if (replyText.isNotBlank()) {
            activeReplyDismissedText = replyText
        }
        latestReplyText = ""
        latestReplySeq = 0L
        resetActiveReplyTracking()
        AgentRuntimeState.update { stateNow ->
            val shouldClear = if (replySeq > 0L) {
                stateNow.floatingReplySeq == replySeq && stateNow.floatingReplyText.isNotBlank()
            } else {
                replyText.isNotBlank() && stateNow.floatingReplyText.trim() == replyText
            }
            if (shouldClear) {
                stateNow.copy(floatingReplyText = "")
            } else {
                stateNow
            }
        }
    }

    private fun disposeContainerViews(preserveReplyProgress: Boolean = false) {
        activeFlingAnimator?.cancel()
        activeFlingAnimator = null
        pulseAnimator?.cancel()
        pulseAnimator = null
        cancelReplyAnimationsAndTimers()
        if (preserveReplyProgress) {
            val expiredWhileActive = activeReplySourceText.isNotBlank() && (
                activeReplyFadingOut || (
                    activeReplyFinishedTypingAtUptimeMs > 0L &&
                        android.os.SystemClock.uptimeMillis() - activeReplyFinishedTypingAtUptimeMs >= activeReplyHoldMs
                    )
                )
            if (expiredWhileActive) {
                markReplyAsDismissed(activeReplySourceText, activeReplySeq)
            }
        } else {
            resetActiveReplyTracking()
        }
        isKeyboardBarOpen = false
        rootContainer = null
        rootColumn = null
        rowContainer = null
        ballContainer = null
        standbyColumn = null
        standbyTopText = null
        standbySubText = null
        activeSymbolText = null
        pillContainer = null
        pillTopRow = null
        phaseDotView = null
        pillPhaseText = null
        pillCloseButton = null
        pillDetailText = null
        replyBubbleCard = null
        replyBubbleTitle = null
        replyBubbleClose = null
        replyBubbleBody = null
        keyboardInputCard = null
        keyboardEditText = null
        keyboardSendButton = null
        keyboardCloseButton = null
        ballBackgroundDrawable = null
        pillBackgroundDrawable = null
        dotBackgroundDrawable = null
        lastAccentColor = 0
        lastShouldPulse = false
        lastStrokeWidthPx = -1
    }

    private fun hideSoftKeyboardNow() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val token = keyboardEditText?.windowToken ?: rootContainer?.windowToken
        if (imm != null && token != null) {
            runCatching { imm.hideSoftInputFromWindow(token, 0) }
        }
    }

    private fun setOverlayWindowFocusable(focusable: Boolean) {
        val container = rootContainer ?: return
        val lp = windowLayoutParams ?: return
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        lp.flags = if (focusable) {
            baseFlags
        } else {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        lp.softInputMode = if (focusable) {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        } else {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }
        if (isAttached && container.parent != null) {
            runCatching { windowManager.updateViewLayout(container, lp) }
        }
    }

    private fun openKeyboardInputBar() {
        ensureViewCreated()
        val container = rootContainer ?: return
        val bar = keyboardInputCard ?: return
        val edit = keyboardEditText ?: return

        isKeyboardBarOpen = true
        bar.visibility = View.VISIBLE
        setOverlayWindowFocusable(true)
        edit.isFocusable = true
        edit.isFocusableInTouchMode = true
        edit.requestFocus()
        container.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)

        val showImeAction = {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            if (imm != null && isKeyboardBarOpen) {
                edit.requestFocus()
                @Suppress("DEPRECATION")
                imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        edit.post(showImeAction)
        edit.postDelayed(showImeAction, 90L)
        clampLiveLayoutAfterContentChange()
    }

    private fun closeKeyboardInputBar() {
        isKeyboardBarOpen = false
        hideSoftKeyboardNow()
        keyboardEditText?.clearFocus()
        keyboardInputCard?.visibility = View.GONE
        setOverlayWindowFocusable(false)
        clampLiveLayoutAfterContentChange()
    }

    private fun detachContainerSafely(
        container: FrameLayout?,
        preserveReplyProgress: Boolean = false
    ): Boolean {
        val wasAttached = isAttached || (container != null && (container.isAttachedToWindow || container.parent != null))
        hideSoftKeyboardNow()
        isKeyboardBarOpen = false
        isAttached = false
        activeFlingAnimator?.cancel()
        activeFlingAnimator = null
        pulseAnimator?.cancel()
        pulseAnimator = null
        if (container != null) {
            container.visibility = View.GONE
            if (container.isAttachedToWindow || container.parent != null) {
                runCatching { windowManager.removeViewImmediate(container) }
            }
        }
        disposeContainerViews(preserveReplyProgress = preserveReplyProgress)
        return wasAttached
    }

    private fun applyTemporaryHiddenStateOnMain(hidden: Boolean): Boolean {
        return try {
            if (hidden) {
                temporaryHideDepth++
                detachContainerSafely(rootContainer, preserveReplyProgress = true)
            } else {
                temporaryHideDepth = (temporaryHideDepth - 1).coerceAtLeast(0)
                if (temporaryHideDepth == 0 && shouldStayVisible && !userClosedLatch && !isAttached) {
                    ensureViewCreated()
                    applyCachedStateToViews()
                    rootContainer?.let { attachOverlayToWindowManager(it) }
                }
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to toggle temporary floating ball attachment: ${e.message}")
            false
        }
    }

    private fun resolveStatusBarTopOffsetPx(): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarPx = if (resId > 0) {
            runCatching { context.resources.getDimensionPixelSize(resId) }.getOrDefault(0)
        } else {
            0
        }
        val minOffsetPx = dpToPx(36f).toInt()
        return maxOf(statusBarPx + dpToPx(8f).toInt(), minOffsetPx)
    }

    private fun screenDimensionsPx(): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(360) to dm.heightPixels.coerceAtLeast(640)
    }

    private fun estimatedContainerWidthPx(): Int {
        val measured = rootContainer?.width ?: 0
        if (measured > 0) return measured
        return dpToPx(220f).roundToInt()
    }

    private fun estimatedContainerHeightPx(): Int {
        val measured = rootContainer?.height ?: 0
        if (measured > 0) return measured
        return dpToPx(60f).roundToInt()
    }

    private fun computePositionLimits(): BallBounds {
        val (screenW, screenH) = screenDimensionsPx()
        val widthPx = estimatedContainerWidthPx()
        val heightPx = estimatedContainerHeightPx()
        val edgePad = dpToPx(4f).roundToInt()
        val minX = edgePad
        val maxX = (screenW - widthPx - edgePad).coerceAtLeast(minX)
        val minY = resolveStatusBarTopOffsetPx()
        val maxY = (screenH - heightPx - dpToPx(24f).roundToInt()).coerceAtLeast(minY)
        return BallBounds(minX = minX, maxX = maxX, minY = minY, maxY = maxY)
    }

    private fun loadSavedBallPosition() {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_BALL_X) && prefs.contains(KEY_BALL_Y)) {
                savedBallX = prefs.getInt(KEY_BALL_X, 0)
                savedBallY = prefs.getInt(KEY_BALL_Y, 0)
            }
        }
    }

    private fun persistBallPosition(x: Int, y: Int) {
        savedBallX = x
        savedBallY = y
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_BALL_X, x)
                .putInt(KEY_BALL_Y, y)
                .apply()
        }
    }

    private fun resolveInitialOrSavedPosition(): Pair<Int, Int> {
        val bounds = computePositionLimits()
        val rawX = savedBallX ?: bounds.maxX
        val rawY = savedBallY ?: (bounds.minY + dpToPx(56f).roundToInt()).coerceAtMost(bounds.maxY)
        return clampBallCoordinates(rawX, rawY, bounds)
    }

    private fun updateSideOrientationForX(windowX: Int) {
        val row = rowContainer ?: return
        val pill = pillContainer ?: return
        val orb = ballContainer ?: return
        val (screenW, _) = screenDimensionsPx()
        val centerApprox = windowX + (estimatedContainerWidthPx() / 2)
        val wantPillOnRight = centerApprox < (screenW / 2)
        if (wantPillOnRight != isPillOnRightSide || row.childCount < 2) {
            isPillOnRightSide = wantPillOnRight
            row.removeAllViews()
            if (wantPillOnRight) {
                row.addView(orb)
                row.addView(pill)
                rootColumn?.gravity = Gravity.START
            } else {
                row.addView(pill)
                row.addView(orb)
                rootColumn?.gravity = Gravity.END
            }
            val alignGravity = if (wantPillOnRight) Gravity.START else Gravity.END
            replyBubbleBody?.gravity = alignGravity
            (replyBubbleCard?.layoutParams as? LinearLayout.LayoutParams)?.gravity = alignGravity
            updateOrbAndPillMargins(pillOnRight = wantPillOnRight)
        }
    }

    private fun updateOrbAndPillMargins(pillOnRight: Boolean) {
        val pillLp = (pillContainer?.layoutParams as? LinearLayout.LayoutParams) ?: return
        val gapPx = dpToPx(6f).roundToInt()
        if (pillOnRight) {
            pillLp.marginStart = gapPx
            pillLp.marginEnd = 0
        } else {
            pillLp.marginStart = 0
            pillLp.marginEnd = gapPx
        }
        pillContainer?.layoutParams = pillLp
    }

    private fun attachOverlayToWindowManager(container: FrameLayout) {
        if (isAttached) return
        if (container.parent != null || container.isAttachedToWindow) {
            runCatching { windowManager.removeViewImmediate(container) }
        }
        container.visibility = View.VISIBLE
        val (initX, initY) = resolveInitialOrSavedPosition()
        updateSideOrientationForX(initX)
        val overlayType = if (useApplicationOverlay) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        } else {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
        val focusFlag = if (isKeyboardBarOpen) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val params = windowLayoutParams ?: WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            focusFlag or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }.also { windowLayoutParams = it }

        params.gravity = Gravity.TOP or Gravity.START
        params.x = initX
        params.y = initY
        params.flags = focusFlag or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        windowManager.addView(container, params)
        isAttached = true
    }

    private fun applyCachedStateToViews() {
        val model = resolveHudDisplay(
            badge = latestBadge,
            statusText = latestStatusText,
            isPaused = currentIsPaused,
            isListeningMic = latestIsListeningMic,
            isFloatingSkydiveMode = latestFloatingSkydiveMode
        )
        val accentColor = accentColorForPhase(model.phase)
        val strokePx = when {
            model.phase == HudExecutionPhase.LISTENING -> dpToPx(3.2f).roundToInt()
            model.phase == HudExecutionPhase.IDLE -> dpToPx(1.6f).roundToInt()
            else -> dpToPx(2.3f).roundToInt()
        }

        if (accentColor != lastAccentColor ||
            strokePx != lastStrokeWidthPx ||
            ballBackgroundDrawable == null ||
            pillBackgroundDrawable == null
        ) {
            lastAccentColor = accentColor
            lastStrokeWidthPx = strokePx

            val ballBg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EE0B132B"))
                setStroke(strokePx, accentColor)
            }
            ballBackgroundDrawable = ballBg
            ballContainer?.background = ballBg

            val pillBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(16f)
                setColor(Color.parseColor("#E60B132B"))
                setStroke(dpToPx(1.2f).roundToInt(), blendAlpha(accentColor, 185))
            }
            pillBackgroundDrawable = pillBg
            pillContainer?.background = pillBg

            val dotBg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accentColor)
            }
            dotBackgroundDrawable = dotBg
            phaseDotView?.background = dotBg
        }

        if (model.showOrbStandbyLogo) {
            standbyColumn?.visibility = View.VISIBLE
            activeSymbolText?.visibility = View.GONE
            standbySubText?.text = if (model.phase == HudExecutionPhase.LISTENING) "MIC" else "ON"
            standbySubText?.setTextColor(
                if (model.phase == HudExecutionPhase.LISTENING) Color.parseColor("#60A5FA")
                else Color.parseColor("#38BDF8")
            )
            ballContainer?.contentDescription = if (model.phase == HudExecutionPhase.LISTENING) {
                "TapMind Listening. Long press to type."
            } else {
                "TapMind AI Orb. Tap to talk, hold to type."
            }
        } else {
            standbyColumn?.visibility = View.GONE
            activeSymbolText?.visibility = View.VISIBLE
            activeSymbolText?.text = if (latestFloatingSkydiveMode) "T" else "✕"
            ballContainer?.contentDescription = if (latestFloatingSkydiveMode) {
                "TapMind AI Active. Tap to talk, hold to type."
            } else {
                "Stop Task Mode Agent"
            }
        }

        pillPhaseText?.apply {
            text = model.phaseLabel
            setTextColor(accentColor)
        }
        if (model.detailText.isNotBlank()) {
            pillDetailText?.apply {
                visibility = View.VISIBLE
                text = model.detailText
            }
        } else {
            pillDetailText?.visibility = View.GONE
        }

        // Clean standby: hide the status pill in pure standby IDLE unless showing a status or task action
        val showPillNow = !latestFloatingSkydiveMode ||
            model.phase != HudExecutionPhase.IDLE ||
            model.detailText.isNotBlank()
        pillContainer?.visibility = if (showPillNow) View.VISIBLE else View.GONE
        pillCloseButton?.visibility = if (latestFloatingSkydiveMode || model.phase != HudExecutionPhase.IDLE) {
            View.VISIBLE
        } else {
            View.GONE
        }

        updateTransparentTypewriterReply(latestReplyText.trim(), latestReplySeq)

        updateRingPulseAnimation(
            shouldPulse = model.shouldPulse,
            isBlueListening = (model.phase == HudExecutionPhase.LISTENING)
        )
        clampLiveLayoutAfterContentChange()
    }

    private fun scheduleReplyAutoDismiss(
        card: LinearLayout,
        body: TextView,
        replyClean: String,
        replySeq: Long,
        delayMs: Long
    ) {
        val dismissJob = Runnable {
            autoDismissRunnable = null
            if (replyBubbleCard == null ||
                activeReplySourceText != replyClean ||
                (replySeq > 0L && activeReplySeq != replySeq)
            ) {
                return@Runnable
            }
            activeReplyFadingOut = true
            var wasCancelled = false
            replyFadeAnimator = ValueAnimator.ofFloat(card.alpha, 0f).apply {
                duration = REPLY_FADE_OUT_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    card.alpha = anim.animatedValue as Float
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        wasCancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        replyFadeAnimator = null
                        if (wasCancelled) return
                        card.visibility = View.GONE
                        card.alpha = 1f
                        body.text = ""
                        markReplyAsDismissed(replyClean, replySeq)
                        clampLiveLayoutAfterContentChange()
                    }
                })
                start()
            }
        }
        autoDismissRunnable = dismissJob
        mainHandler.postDelayed(dismissJob, delayMs.coerceAtLeast(150L))
    }

    private fun startOrResumeTypewriterTicker(
        card: LinearLayout,
        body: TextView,
        replyClean: String,
        replySeq: Long
    ) {
        val charsPerTick = computeTypewriterCharsPerTick(replyClean.length)
        var shownCount = activeReplyShownCount.coerceIn(0, replyClean.length)
        var tickCount = 0

        val ticker = object : Runnable {
            override fun run() {
                if (replyBubbleBody == null ||
                    activeReplySourceText != replyClean ||
                    (replySeq > 0L && activeReplySeq != replySeq)
                ) {
                    typewriterRunnable = null
                    return
                }
                shownCount = (shownCount + charsPerTick).coerceAtMost(replyClean.length)
                activeReplyShownCount = shownCount
                body.text = replyClean.substring(0, shownCount)
                tickCount++
                if (tickCount == 1 || tickCount % 16 == 0) {
                    clampLiveLayoutAfterContentChange()
                }
                if (shownCount < replyClean.length) {
                    mainHandler.postDelayed(this, TYPEWRITER_TICK_MS)
                } else {
                    typewriterRunnable = null
                    activeReplyFinishedTypingAtUptimeMs = android.os.SystemClock.uptimeMillis()
                    clampLiveLayoutAfterContentChange()
                    scheduleReplyAutoDismiss(
                        card = card,
                        body = body,
                        replyClean = replyClean,
                        replySeq = replySeq,
                        delayMs = activeReplyHoldMs.takeIf { it > 0L } ?: computeReplyHoldDurationMs(replyClean.length)
                    )
                }
            }
        }
        typewriterRunnable = ticker
        mainHandler.post(ticker)
    }

    private fun updateTransparentTypewriterReply(replyClean: String, replySeq: Long) {
        val card = replyBubbleCard
        val body = replyBubbleBody
        if (replyClean.isBlank()) {
            resetActiveReplyTracking()
            cancelReplyAnimationsAndTimers()
            body?.text = ""
            card?.alpha = 1f
            card?.visibility = View.GONE
            return
        }
        if ((replySeq > 0L && replySeq <= globalLastDismissedReplySeq) ||
            (replySeq == 0L && replyClean == activeReplyDismissedText)
        ) {
            card?.alpha = 1f
            card?.visibility = View.GONE
            return
        }
        val isSameActiveReply = replyClean == activeReplySourceText
        if (isSameActiveReply) {
            if (replySeq > 0L) activeReplySeq = replySeq
            if (card?.visibility == View.VISIBLE) {
                // Same reply is actively typing, holding, or fading out — keep animation smooth without resetting.
                return
            }
            // Resuming on a freshly re-attached overlay after temporary HUD hide during Task Mode click/screenshot:
            if (card == null || body == null) return
            if (activeReplyFadingOut) {
                card.visibility = View.GONE
                markReplyAsDismissed(replyClean, replySeq)
                return
            }
            if (activeReplyFinishedTypingAtUptimeMs > 0L) {
                val elapsedMs = (android.os.SystemClock.uptimeMillis() - activeReplyFinishedTypingAtUptimeMs).coerceAtLeast(0L)
                val holdMs = activeReplyHoldMs.takeIf { it > 0L } ?: computeReplyHoldDurationMs(replyClean.length)
                val remainingMs = holdMs - elapsedMs
                if (remainingMs <= 250L) {
                    card.visibility = View.GONE
                    markReplyAsDismissed(replyClean, replySeq)
                    return
                }
                cancelReplyAnimationsAndTimers()
                card.alpha = 1f
                card.visibility = View.VISIBLE
                body.text = replyClean
                scheduleReplyAutoDismiss(
                    card = card,
                    body = body,
                    replyClean = replyClean,
                    replySeq = replySeq,
                    delayMs = remainingMs
                )
                return
            }
            // Resume typing smoothly from the character already reached (never restart from 0!)
            cancelReplyAnimationsAndTimers()
            card.alpha = 1f
            card.visibility = View.VISIBLE
            body.text = replyClean.substring(0, activeReplyShownCount.coerceIn(0, replyClean.length))
            startOrResumeTypewriterTicker(
                card = card,
                body = body,
                replyClean = replyClean,
                replySeq = replySeq
            )
            return
        }

        if (card == null || body == null) return
        activeReplyDismissedText = ""
        cancelReplyAnimationsAndTimers()
        activeReplySeq = replySeq
        activeReplySourceText = replyClean
        activeReplyShownCount = 0
        activeReplyFinishedTypingAtUptimeMs = 0L
        activeReplyHoldMs = computeReplyHoldDurationMs(replyClean.length)
        activeReplyFadingOut = false

        card.alpha = 1f
        card.visibility = View.VISIBLE
        body.text = ""
        startOrResumeTypewriterTicker(
            card = card,
            body = body,
            replyClean = replyClean,
            replySeq = replySeq
        )
    }

    private fun updateRingPulseAnimation(shouldPulse: Boolean, isBlueListening: Boolean) {
        if (shouldPulse == lastShouldPulse && (pulseAnimator?.isRunning == true || !shouldPulse)) {
            return
        }
        lastShouldPulse = shouldPulse
        pulseAnimator?.cancel()
        pulseAnimator = null

        val dot = phaseDotView ?: return
        val orb = ballContainer ?: return
        if (!shouldPulse) {
            dot.alpha = 1f
            dot.scaleX = 1f
            dot.scaleY = 1f
            orb.alpha = 1f
            orb.scaleX = 1f
            orb.scaleY = 1f
            return
        }

        val minScale = if (isBlueListening) 0.96f else 0.98f
        val maxScale = if (isBlueListening) 1.09f else 1.02f
        pulseAnimator = ValueAnimator.ofFloat(0.42f, 1.0f).apply {
            duration = if (isBlueListening) 540L else 680L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                dot.alpha = v
                val dotScale = 0.85f + (v * 0.28f)
                dot.scaleX = dotScale
                dot.scaleY = dotScale
                orb.alpha = if (isBlueListening) 0.82f + (v * 0.18f) else 0.88f + (v * 0.12f)
                val orbScale = minScale + (v * (maxScale - minScale))
                orb.scaleX = orbScale
                orb.scaleY = orbScale
            }
            start()
        }
    }

    private fun clampLiveLayoutAfterContentChange() {
        val container = rootContainer ?: return
        val lp = windowLayoutParams ?: return
        if (!isAttached || container.parent == null) return
        container.post {
            if (!isAttached || container.parent == null) return@post
            val bounds = computePositionLimits()
            val (clampedX, clampedY) = clampBallCoordinates(lp.x, lp.y, bounds)
            if (clampedX != lp.x || clampedY != lp.y) {
                lp.x = clampedX
                lp.y = clampedY
                savedBallX = clampedX
                savedBallY = clampedY
                runCatching { windowManager.updateViewLayout(container, lp) }
            }
        }
    }

    fun showOrUpdate(
        badge: String,
        statusText: String,
        isPaused: Boolean,
        isListeningMic: Boolean,
        @Suppress("UNUSED_PARAMETER") suggestedNextTasks: List<String> = emptyList(),
        @Suppress("UNUSED_PARAMETER") alternativeProposalLabel: String? = null,
        @Suppress("UNUSED_PARAMETER") onAcceptAlternative: (() -> Unit)? = null,
        @Suppress("UNUSED_PARAMETER") onRefuseAndRetrySame: (() -> Unit)? = null,
        isFloatingSkydiveMode: Boolean = false,
        floatingReplyText: String = "",
        floatingReplySeq: Long = 0L
    ) {
        if (userClosedLatch) {
            return
        }
        val runnable = Runnable {
            try {
                if (userClosedLatch) return@Runnable
                currentIsPaused = isPaused
                latestIsListeningMic = isListeningMic
                latestBadge = badge
                latestStatusText = statusText
                latestFloatingSkydiveMode = isFloatingSkydiveMode
                if (floatingReplySeq > 0L && floatingReplySeq <= globalLastDismissedReplySeq) {
                    latestReplyText = ""
                    latestReplySeq = 0L
                } else {
                    latestReplyText = floatingReplyText
                    latestReplySeq = floatingReplySeq
                }
                shouldStayVisible = true

                if (isTemporarilyHidden) {
                    return@Runnable
                }

                ensureViewCreated()
                val container = rootContainer ?: return@Runnable
                applyCachedStateToViews()

                if (!isAttached) {
                    attachOverlayToWindowManager(container)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to show/update floating status ball: ${e.message}")
            }
        }
        pendingShowRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingShowRunnable = runnable
        mainHandler.post(runnable)
    }

    fun hide(explicitUserClose: Boolean = false) {
        if (explicitUserClose) {
            userClosedLatch = true
            activeReplyDismissedText = ""
        }
        shouldStayVisible = false
        cancelReplyAnimationsAndTimers()
        pendingShowRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingShowRunnable = null

        val detachAction = Runnable {
            try {
                shouldStayVisible = false
                temporaryHideDepth = 0
                detachContainerSafely(rootContainer)
            } catch (e: Exception) {
                isAttached = false
                disposeContainerViews()
                Log.w(TAG, "Failed to hide floating status ball: ${e.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachAction.run()
        } else {
            mainHandler.post(detachAction)
        }
    }

    private fun ensureViewCreated() {
        if (rootContainer != null) return

        val padPx = dpToPx(4f).roundToInt()
        val wrapper = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (isKeyboardBarOpen &&
                    event.keyCode == KeyEvent.KEYCODE_BACK &&
                    event.action == KeyEvent.ACTION_UP
                ) {
                    closeKeyboardInputBar()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setPadding(padPx, padPx, padPx, padPx)
            clipChildren = false
            clipToPadding = false
        }

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val orbSizePx = dpToPx(50f).roundToInt()
        val orbFrame = FrameLayout(context).apply {
            elevation = dpToPx(8f)
            isClickable = true
            isFocusable = false
            isEnabled = true
            layoutParams = LinearLayout.LayoutParams(orbSizePx, orbSizePx)
        }

        val tOnStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val tLetterTv = TextView(context).apply {
            text = "T"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
        }

        val onSubTv = TextView(context).apply {
            text = "ON"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
        }

        tOnStack.addView(tLetterTv)
        tOnStack.addView(onSubTv)

        val activeSymTv = TextView(context).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        orbFrame.addView(tOnStack)
        orbFrame.addView(activeSymTv)

        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                dpToPx(10f).roundToInt(),
                dpToPx(5f).roundToInt(),
                dpToPx(8f).roundToInt(),
                dpToPx(5f).roundToInt()
            )
            elevation = dpToPx(6f)
            isClickable = true
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val dotSizePx = dpToPx(7f).roundToInt()
        val dotView = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dotSizePx, dotSizePx).apply {
                marginEnd = dpToPx(5f).roundToInt()
            }
        }

        val phaseTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            maxWidth = dpToPx(132f).roundToInt()
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val closeBtn = TextView(context).apply {
            text = "✕"
            contentDescription = "Stop or close floating AI"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(
                dpToPx(7f).roundToInt(),
                dpToPx(1f).roundToInt(),
                dpToPx(3f).roundToInt(),
                dpToPx(1f).roundToInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                triggerStopAgentNow()
            }
        }

        val detailTv = TextView(context).apply {
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            maxWidth = dpToPx(158f).roundToInt()
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(1f).roundToInt()
            }
        }

        topRow.addView(dotView)
        topRow.addView(phaseTv)
        topRow.addView(closeBtn)
        pill.addView(topRow)
        pill.addView(detailTv)

        row.addView(pill)
        row.addView(orbFrame)

        // Transparent Live Typewriter Floating Text below the orb (zero black box/border, larger readable font, crisp shadow)
        val replyCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = null
            visibility = View.GONE
            elevation = 0f
            clipChildren = false
            clipToPadding = false
            setPadding(
                dpToPx(4f).roundToInt(),
                dpToPx(4f).roundToInt(),
                dpToPx(4f).roundToInt(),
                dpToPx(2f).roundToInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(6f).roundToInt()
            }
        }

        val replyBody = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = if (isPillOnRightSide) Gravity.START else Gravity.END
            maxWidth = dpToPx(284f).roundToInt()
            maxLines = 9
            movementMethod = ScrollingMovementMethod()
            setLineSpacing(dpToPx(3f), 1.0f)
            setShadowLayer(
                dpToPx(3.2f).coerceAtMost(18f),
                0f,
                dpToPx(1.2f),
                Color.parseColor("#F0000000")
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        replyCard.addView(replyBody)

        // Hold-for-Keyboard inline input bar for silent typed testing & commands
        val kbBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(14f)
            setColor(Color.parseColor("#F50B132B"))
            setStroke(dpToPx(1.4f).roundToInt(), Color.parseColor("#3B82F6"))
        }
        val kbBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = kbBg
            visibility = View.GONE
            elevation = dpToPx(9f)
            setPadding(
                dpToPx(8f).roundToInt(),
                dpToPx(5f).roundToInt(),
                dpToPx(6f).roundToInt(),
                dpToPx(5f).roundToInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(6f).roundToInt()
            }
        }

        val submitTypedCommand: () -> Unit = {
            val typed = keyboardEditText?.text?.toString()?.trim().orEmpty()
            keyboardEditText?.setText("")
            closeKeyboardInputBar()
            if (typed.isNotBlank()) {
                TapMindAgentService.sendFloatingTextCommand(context, typed)
            }
        }

        val kbEdit = EditText(context).apply {
            hint = context.getString(R.string.floating_orb_input_hint)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            background = null
            minWidth = dpToPx(170f).roundToInt()
            maxWidth = dpToPx(212f).roundToInt()
            maxLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dpToPx(4f).roundToInt(), dpToPx(4f).roundToInt(), dpToPx(4f).roundToInt(), dpToPx(4f).roundToInt())
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitTypedCommand()
                    true
                } else {
                    false
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    closeKeyboardInputBar()
                    true
                } else {
                    false
                }
            }
        }

        val sendBtnBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#3B82F6"))
        }
        val kbSend = TextView(context).apply {
            text = "➤"
            contentDescription = "Send command"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = sendBtnBg
            val btnPx = dpToPx(32f).roundToInt()
            layoutParams = LinearLayout.LayoutParams(btnPx, btnPx).apply {
                marginStart = dpToPx(4f).roundToInt()
            }
            setOnClickListener { submitTypedCommand() }
        }

        val kbClose = TextView(context).apply {
            text = "✕"
            contentDescription = "Close keyboard input"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            val closePx = dpToPx(28f).roundToInt()
            layoutParams = LinearLayout.LayoutParams(closePx, closePx).apply {
                marginStart = dpToPx(2f).roundToInt()
            }
            setOnClickListener { closeKeyboardInputBar() }
        }

        kbBar.addView(kbEdit)
        kbBar.addView(kbSend)
        kbBar.addView(kbClose)

        column.addView(row)
        column.addView(replyCard)
        column.addView(kbBar)
        wrapper.addView(column)

        rootContainer = wrapper
        rootColumn = column
        rowContainer = row
        ballContainer = orbFrame
        standbyColumn = tOnStack
        standbyTopText = tLetterTv
        standbySubText = onSubTv
        activeSymbolText = activeSymTv
        pillContainer = pill
        pillTopRow = topRow
        phaseDotView = dotView
        pillPhaseText = phaseTv
        pillCloseButton = closeBtn
        pillDetailText = detailTv
        replyBubbleCard = replyCard
        replyBubbleTitle = null
        replyBubbleClose = null
        replyBubbleBody = replyBody
        keyboardInputCard = kbBar
        keyboardEditText = kbEdit
        keyboardSendButton = kbSend
        keyboardCloseButton = kbClose

        updateOrbAndPillMargins(pillOnRight = isPillOnRightSide)
        bindDraggableTouchBehavior(
            container = wrapper,
            touchTarget = orbFrame,
            isOrbTarget = true
        )
        bindDraggableTouchBehavior(
            container = wrapper,
            touchTarget = pill,
            isOrbTarget = false
        )
    }

    private fun triggerStopAgentNow() {
        if (isTemporarilyHidden || TapMindAccessibilityService.isSyntheticAiTouchWindowActive()) {
            return
        }
        hide(explicitUserClose = true)
        TapMindAgentService.markHardKilledByUser(context)
        TapMindAgentService.triggerHudActionImmediate(
            context,
            TapMindAgentService.ACTION_HARD_KILL
        )
    }

    private fun triggerOrbTapAction() {
        if (isTemporarilyHidden || TapMindAccessibilityService.isSyntheticAiTouchWindowActive()) {
            return
        }
        if (latestFloatingSkydiveMode) {
            TapMindAgentService.triggerFloatingOrbTap(context)
        } else {
            triggerStopAgentNow()
        }
    }

    private fun bindDraggableTouchBehavior(
        container: FrameLayout,
        touchTarget: View,
        isOrbTarget: Boolean
    ) {
        val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.coerceAtLeast(10)
        var initialWindowX = 0
        var initialWindowY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false
        var longPressTriggered = false
        var velocityTracker: VelocityTracker? = null
        var lastTapTriggerUptime = 0L

        val longPressRunnable = Runnable {
            if (!isDragging && isOrbTarget && !isTemporarilyHidden) {
                longPressTriggered = true
                touchTarget.alpha = 1.0f
                touchTarget.scaleX = 1.0f
                touchTarget.scaleY = 1.0f
                openKeyboardInputBar()
            }
        }

        fun updateOverlayCoords(newX: Int, newY: Int) {
            val lp = windowLayoutParams ?: return
            if (!isAttached || container.parent == null) return
            val bounds = computePositionLimits()
            val (clampedX, clampedY) = clampBallCoordinates(newX, newY, bounds)
            lp.x = clampedX
            lp.y = clampedY
            savedBallX = clampedX
            savedBallY = clampedY
            updateSideOrientationForX(clampedX)
            runCatching {
                windowManager.updateViewLayout(container, lp)
            }
        }

        touchTarget.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeFlingAnimator?.cancel()
                    activeFlingAnimator = null
                    mainHandler.removeCallbacks(longPressRunnable)
                    val lp = windowLayoutParams
                    val (curX, curY) = if (lp != null) lp.x to lp.y else resolveInitialOrSavedPosition()
                    initialWindowX = curX
                    initialWindowY = curY
                    downRawX = event.rawX
                    downRawY = event.rawY
                    isDragging = false
                    longPressTriggered = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                    v.alpha = 0.86f
                    v.scaleX = 0.95f
                    v.scaleY = 0.95f
                    if (isOrbTarget) {
                        mainHandler.postDelayed(longPressRunnable, LONG_PRESS_KEYBOARD_MS)
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!isDragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlopPx) {
                        isDragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        v.scaleX = 1.03f
                        v.scaleY = 1.03f
                        v.alpha = 0.96f
                    }
                    if (isDragging) {
                        updateOverlayCoords(initialWindowX + dx, initialWindowY + dy)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    v.alpha = 1.0f
                    v.scaleX = 1.0f
                    v.scaleY = 1.0f

                    if (longPressTriggered) {
                        velocityTracker?.recycle()
                        velocityTracker = null
                    } else if (isDragging) {
                        velocityTracker?.addMovement(event)
                        velocityTracker?.computeCurrentVelocity(1000, 6000f)
                        val vx = velocityTracker?.xVelocity ?: 0f
                        val vy = velocityTracker?.yVelocity ?: 0f
                        velocityTracker?.recycle()
                        velocityTracker = null

                        val bounds = computePositionLimits()
                        val startX = windowLayoutParams?.x ?: savedBallX ?: bounds.maxX
                        val startY = windowLayoutParams?.y ?: savedBallY ?: bounds.minY
                        val (targetX, targetY) = computeFlingDestination(
                            currentX = startX,
                            currentY = startY,
                            velocityX = vx,
                            velocityY = vy,
                            bounds = bounds
                        )

                        if (targetX != startX || targetY != startY) {
                            activeFlingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                                duration = 260L
                                interpolator = DecelerateInterpolator(1.8f)
                                addUpdateListener { anim ->
                                    val frac = anim.animatedValue as Float
                                    val ix = (startX + (targetX - startX) * frac).roundToInt()
                                    val iy = (startY + (targetY - startY) * frac).roundToInt()
                                    updateOverlayCoords(ix, iy)
                                }
                                addListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        persistBallPosition(targetX, targetY)
                                    }
                                })
                                start()
                            }
                        } else {
                            persistBallPosition(startX, startY)
                        }
                    } else {
                        velocityTracker?.recycle()
                        velocityTracker = null
                        v.performClick()
                        if (isOrbTarget) {
                            val now = android.os.SystemClock.uptimeMillis()
                            if (now - lastTapTriggerUptime >= 350L) {
                                lastTapTriggerUptime = now
                                triggerOrbTapAction()
                            }
                        }
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    v.alpha = 1.0f
                    v.scaleX = 1.0f
                    v.scaleY = 1.0f
                    velocityTracker?.recycle()
                    velocityTracker = null
                    if (isDragging) {
                        val lp = windowLayoutParams
                        if (lp != null) persistBallPosition(lp.x, lp.y)
                    }
                    isDragging = false
                    longPressTriggered = false
                    true
                }

                else -> false
            }
        }
    }

    private fun accentColorForPhase(phase: HudExecutionPhase): Int {
        return when (phase) {
            HudExecutionPhase.THINKING -> Color.parseColor("#38BDF8")
            HudExecutionPhase.SKILL -> Color.parseColor("#06B6D4")
            HudExecutionPhase.ACTION -> Color.parseColor("#818CF8")
            HudExecutionPhase.WAITING -> Color.parseColor("#FBBF24")
            HudExecutionPhase.LISTENING -> Color.parseColor("#3B82F6")
            HudExecutionPhase.PAUSED -> Color.parseColor("#F59E0B")
            HudExecutionPhase.ERROR -> Color.parseColor("#F43F5E")
            HudExecutionPhase.IDLE -> Color.parseColor("#64748B")
        }
    }

    private fun blendAlpha(rgbColor: Int, alpha: Int): Int {
        return Color.argb(
            alpha.coerceIn(0, 255),
            Color.red(rgbColor),
            Color.green(rgbColor),
            Color.blue(rgbColor)
        )
    }

    private fun dpToPx(dp: Float): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            context.resources.displayMetrics
        )
    }

    enum class HudExecutionPhase {
        THINKING,
        SKILL,
        ACTION,
        WAITING,
        LISTENING,
        PAUSED,
        ERROR,
        IDLE
    }

    data class HudDisplayModel(
        val phase: HudExecutionPhase,
        val phaseLabel: String,
        val detailText: String,
        val shouldPulse: Boolean,
        val showOrbStandbyLogo: Boolean = false
    )

    data class BallBounds(
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int
    )

    companion object {
        private const val TAG = "OnScreenHudOverlay"
        private const val PREFS_NAME = "tapmind_hud_ball_prefs"
        private const val KEY_BALL_X = "hud_ball_x"
        private const val KEY_BALL_Y = "hud_ball_y"
        private const val LONG_PRESS_KEYBOARD_MS = 420L
        private const val TYPEWRITER_TICK_MS = 20L
        private const val REPLY_FADE_OUT_MS = 420L

        internal fun computeTypewriterCharsPerTick(textLength: Int): Int {
            return when {
                textLength <= 80 -> 1
                textLength <= 180 -> 2
                else -> 3
            }
        }

        internal fun computeReplyHoldDurationMs(textLength: Int): Long {
            return (2600L + textLength.coerceAtLeast(0) * 22L).coerceIn(2800L, 5200L)
        }

        @Volatile
        private var globalLastDismissedReplySeq: Long = 0L

        private val activeInstances = CopyOnWriteArrayList<WeakReference<OnScreenHudOverlay>>()

        private fun registerInstance(instance: OnScreenHudOverlay) {
            activeInstances.removeAll { it.get() == null || it.get() === instance }
            activeInstances.add(WeakReference(instance))
        }

        fun setAllTemporarilyHiddenForClick(hidden: Boolean): Boolean {
            var anyDetached = false
            val snapshot = activeInstances.toList()
            for (ref in snapshot) {
                val overlay = ref.get()
                if (overlay == null) {
                    activeInstances.remove(ref)
                    continue
                }
                if (overlay.setTemporarilyHiddenForClick(hidden)) {
                    anyDetached = true
                }
            }
            return anyDetached
        }

        internal fun resolveHudDisplay(
            badge: String,
            statusText: String,
            isPaused: Boolean,
            isListeningMic: Boolean,
            isFloatingSkydiveMode: Boolean = false
        ): HudDisplayModel {
            val cleanBadge = badge.replace("\n", " ").trim()
            val cleanStatus = statusText.replace("\n", " ").trim()
            val bUpper = cleanBadge.uppercase()

            val phase = when {
                isListeningMic || bUpper.startsWith("WAKE") || bUpper.startsWith("LISTENING") ->
                    HudExecutionPhase.LISTENING
                isPaused || bUpper.startsWith("PAUSED") || bUpper.startsWith("DONE") ->
                    HudExecutionPhase.PAUSED
                bUpper.contains("ERROR") || bUpper.contains("FAIL") || bUpper.contains("LOOP BROKEN") ->
                    HudExecutionPhase.ERROR
                bUpper.startsWith("SKILL") || bUpper.contains("SEARCH") ->
                    HudExecutionPhase.SKILL
                bUpper.startsWith("THINKING") || bUpper.startsWith("PLANNING") || bUpper.contains("GEMINI 4 LIVE") ->
                    HudExecutionPhase.THINKING
                bUpper.startsWith("WAIT") || bUpper.startsWith("LOADING") || bUpper.contains("TOUCH") ->
                    HudExecutionPhase.WAITING
                bUpper.startsWith("ACTION") || bUpper.startsWith("BATCH") || bUpper.startsWith("STEP") ||
                    bUpper.startsWith("TELEPORT") || bUpper.startsWith("RESUMED") || bUpper.startsWith("PDF READY") ||
                    bUpper.startsWith("ALLOW") ->
                    HudExecutionPhase.ACTION
                bUpper.startsWith("IDLE") || bUpper.startsWith("READY") ->
                    HudExecutionPhase.IDLE
                cleanStatus.isNotBlank() -> HudExecutionPhase.ACTION
                else -> HudExecutionPhase.IDLE
            }

            val phaseLabel = cleanBadge.ifBlank { phase.name }.take(24)
            val detailText = when {
                cleanStatus.isBlank() || cleanStatus.equals(cleanBadge, ignoreCase = true) -> ""
                cleanStatus.length > 34 -> cleanStatus.take(33) + "…"
                else -> cleanStatus
            }
            val shouldPulse = phase == HudExecutionPhase.THINKING ||
                phase == HudExecutionPhase.SKILL ||
                phase == HudExecutionPhase.ACTION ||
                phase == HudExecutionPhase.WAITING ||
                phase == HudExecutionPhase.LISTENING

            val showStandbyLogo = isFloatingSkydiveMode &&
                (phase == HudExecutionPhase.IDLE || phase == HudExecutionPhase.LISTENING)

            return HudDisplayModel(
                phase = phase,
                phaseLabel = phaseLabel,
                detailText = detailText,
                shouldPulse = shouldPulse,
                showOrbStandbyLogo = showStandbyLogo
            )
        }

        internal fun clampBallCoordinates(x: Int, y: Int, bounds: BallBounds): Pair<Int, Int> {
            val cx = x.coerceIn(bounds.minX, bounds.maxX.coerceAtLeast(bounds.minX))
            val cy = y.coerceIn(bounds.minY, bounds.maxY.coerceAtLeast(bounds.minY))
            return cx to cy
        }

        internal fun computeFlingDestination(
            currentX: Int,
            currentY: Int,
            velocityX: Float,
            velocityY: Float,
            bounds: BallBounds
        ): Pair<Int, Int> {
            val speed = hypot(velocityX.toDouble(), velocityY.toDouble())
            if (speed < 480.0) {
                return clampBallCoordinates(currentX, currentY, bounds)
            }
            val projectedX = currentX + (velocityX * 0.22f).roundToInt()
            val projectedY = currentY + (velocityY * 0.22f).roundToInt()
            return clampBallCoordinates(projectedX, projectedY, bounds)
        }
    }
}
