package com.example.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import java.io.ByteArrayOutputStream
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.ai.AgentActionDecision
import com.example.ai.AgentActionType
import com.example.ai.AgentPlanResult
import com.example.ai.AiProviderConfigStore
import com.example.ai.ChainedSubAction
import com.example.ai.ErrorSolutionProposal
import com.example.ai.GeminiMaleVoiceTtsEngine
import com.example.ai.TaskAgentGroqEngine
import com.example.ai.LiveAgentPipe
import com.example.ai.LiveTurnDecision
import com.example.ai.SuperAvonAiClient
import com.example.ai.UserAgentControlIntent
import com.example.ai.UserVoiceReplyIntent
import com.example.data.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import android.app.AlarmManager
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import com.example.ai.LivePipeProtocol
import com.example.ai.NormalLiveWebSocketEngine
import com.example.band.BandButtonTapRouter
import com.example.band.BandCueTone
import com.example.band.DynamicTaskStepVoiceBuilder
import com.example.band.LocalUtilityMatch
import com.example.band.TapMindBluetoothBandManager
import com.example.band.TapMindMediaButtonReceiver
import com.example.band.TapMindUtilityEngine
import com.example.notes.LectureRecorderManager
import com.example.notes.NotesPdfGenerator

class TapMindAgentService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var executionJob: Job? = null
    private var normalAiJob: Job? = null
    private var autoRouteJob: Job? = null
    private var normalLiveVoiceLoopJob: Job? = null
    private var taskLiveVoiceLoopJob: Job? = null
    private var planJob: Job? = null
    private var studyTimerJob: Job? = null
    private var lectureTickerJob: Job? = null
    private var alwaysOnLiveJob: Job? = null
    private var floatingVoiceCaptureJob: Job? = null
    private var pushToTalkJob: Job? = null
    @Volatile
    private var activePlanExecutionItems: List<TaskPlanHeadingItem> = emptyList()
    @Volatile
    private var activePlanExecutionIdx: Int = -1
    private val queuedPlanBatches = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, List<TaskPlanHeadingItem>>>()
    @Volatile
    private var pttSessionStartTimestampMs: Long = 0L
    @Volatile
    private var isSkydiveContinuousVoiceArmed: Boolean = false
    @Volatile
    private var isForegroundPromoted: Boolean = false
    @Volatile
    private var foregroundHasMicType: Boolean = false
    private var longTaskWakeLock: PowerManager.WakeLock? = null
    private var bandMediaSession: MediaSession? = null
    private val bandTapHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingBandTapRunnable: Runnable? = null
    private var previousUncaughtHandler: Thread.UncaughtExceptionHandler? = null
    private var bandAudioFocusListener: AudioManager.OnAudioFocusChangeListener? = null
    private val bandTapRouter by lazy {
        BandButtonTapRouter(
            tapWindowMs = 0L,
            bounceDebounceMs = 160L,
            scheduleFlush = { _, _ -> },
            cancelPendingFlush = {
                pendingBandTapRunnable?.let { bandTapHandler.removeCallbacks(it) }
                pendingBandTapRunnable = null
            },
            onSingleTap = { handleBandSingleTap() }
        )
    }
    private fun isTaskModeUnlocked(): Boolean {
        return bandManager.refreshState().isAppUnlockedForBand
    }

    private fun isNormalModeUnlocked(): Boolean {
        return bandManager.refreshState().isAppUnlockedForBand
    }

    private fun isActiveModeUnlocked(): Boolean {
        return if (AgentRuntimeState.state.value.activeAppMode == TapMindAppMode.TASK_MODE) {
            isTaskModeUnlocked()
        } else {
            isNormalModeUnlocked()
        }
    }

    private fun isBandUnlocked(): Boolean {
        return bandManager.refreshState().isAppUnlockedForBand
    }

    private fun isExecuteModeSilentNow(): Boolean {
        // Server audio stays 0B (pure tool calls), while local Android TTS speaker speaks live updates unless muted!
        return AgentRuntimeState.state.value.isVoiceMuted
    }

    private fun speakTaskStatusOnSpeaker(devanagariText: String, flushQueue: Boolean = false) {
        val clean = devanagariText.trim()
        if (clean.isBlank() || AgentRuntimeState.state.value.isVoiceMuted) return
        if (bandManager.findAuthorizedBluetoothOutputDevice() != null) {
            voiceController.speakDevanagariNonBlocking(devanagariText = clean, flushQueue = flushQueue)
        }
    }

    private val bandDisconnectKillListener: () -> Unit = {
        bandTapHandler.post {
            val runtimeSnapshotNow = AgentRuntimeState.state.value
            val existingSession = activeLoopSession
            val runtimeStatus = runtimeSnapshotNow.status
            val hadActiveTask = !isHardKilledByUser && (
                existingSession != null ||
                    runtimeStatus == AgentRunStatus.RUNNING ||
                    runtimeStatus == AgentRunStatus.PLANNING
                )
            val savedReason = "🔒 Mini boost 4 डिस्कनेक्ट हुआ — बैंड वापस कनेक्ट होते ही ▶ Resume दबाएँ"
            val savedCheckpoint = if (hadActiveTask) {
                val cp = existingSession?.let {
                    buildCheckpointFromSession(
                        session = it,
                        status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                        interruptReason = savedReason
                    )
                } ?: AgentRuntimeState.state.value.activeGoal.takeIf { it.isNotBlank() }?.let { g ->
                    LongTaskCheckpoint(
                        activeUserCommand = g,
                        stepNum = AgentRuntimeState.state.value.currentStep.coerceAtLeast(1),
                        status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                        interruptReason = savedReason
                    )
                }
                if (cp != null) {
                    LongTaskCheckpointStore.save(applicationContext, cp)
                }
                cp
            } else {
                null
            }

            pushToTalkJob?.cancel()
            pushToTalkJob = null
            voiceController.cancelPushToTalkImmediately()
            floatingVoiceCaptureJob?.cancel()
            floatingVoiceCaptureJob = null
            normalLiveVoiceLoopJob?.cancel()
            normalLiveVoiceLoopJob = null
            taskLiveVoiceLoopJob?.cancel()
            taskLiveVoiceLoopJob = null
            normalAiJob?.cancel()
            normalAiJob = null
            existingSession?.liveVideoStreamJob?.cancel()
            executionJob?.cancel()
            executionJob = null
            if (hadActiveTask) {
                activeLoopSession = null
                releaseLongTaskWakeLock()
            }
            voiceController.stopSpeaking()
            GeminiMaleVoiceTtsEngine.getInstance(applicationContext).stopSpeaking()
            bandMediaSession?.isActive = false
            AgentRuntimeState.update {
                it.copy(
                    status = if (hadActiveTask) AgentRunStatus.PAUSED else it.status,
                    isListeningVoice = false,
                    isNormalAiResponding = false,
                    isNormalLiveVoiceLoopActive = false,
                    isTaskLiveVoiceLoopActive = false,
                    isFloatingSkydiveActive = false,
                    isFloatingListeningGlow = false,
                    normalLivePartialTranscript = "",
                    activeActionBadge = "LOCKED 🔒",
                    liveStatusLine = if (hadActiveTask) {
                        savedReason
                    } else {
                        "🔒 Unverified Device — Connect Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})"
                    }
                )
            }
            if (hadActiveTask) {
                val goalForAlert = savedCheckpoint?.activeUserCommand
                    ?: AgentRuntimeState.state.value.activeGoal
                postTaskInterruptedAlertNotification(
                    goal = goalForAlert,
                    reasonHindi = savedReason,
                    stepNum = savedCheckpoint?.stepNum ?: 1
                )
                serviceScope.launch {
                    runCatching {
                        chatRepository.addSystemMessage(
                            text = "⏸️ $savedReason (Step ${savedCheckpoint?.stepNum ?: 1} पर सुरक्षित सेव है)",
                            badge = "LOCKED • PAUSED 🔒"
                        )
                    }
                }
            }
            runCatching {
                TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = false)
                TapMindScreenHighlightOverlay.clearAllGlobalHighlights()
                serviceFallbackHighlightOverlay.clearHighlights()
                serviceFallbackHudOverlay.hide(explicitUserClose = false)
            }
        }
    }
    private val bandAuthorizedConnectListener: () -> Unit = {
        bandTapHandler.post {
            setupBandMediaSession()
            claimMediaButtonAudioFocusForBandLock(pulseSilentTrack = true)
        }
    }
    private val alarmLock = Any()
    private var alarmMediaPlayer: MediaPlayer? = null
    private var alarmToneFallbackJob: Job? = null
    @Volatile
    private var isAlarmAudioPlaying: Boolean = false

    private val chatRepository by lazy { ChatRepository.getInstance(applicationContext) }
    private val bandManager by lazy { TapMindBluetoothBandManager.getInstance(applicationContext) }
    private val musicPlayer by lazy { com.example.music.TapMindMusicPlayerManager.getInstance(applicationContext) }
    private val virtualBrowser by lazy { com.example.browser.TapMindVirtualBrowserManager.getInstance(applicationContext) }
    private val normalLiveWsEngine by lazy {
        NormalLiveWebSocketEngine(applicationContext, chatRepository).apply {
            onLiveSearchStatus = { status ->
                AgentRuntimeState.update { it.copy(liveGoogleSearchStatus = status) }
            }
            onSaveMemoryCall = { key, value ->
                chatRepository.savePersonalMemory(factKey = key, factValue = value, category = "Live AI")
            }
            onPhoneUtilityCall = { action, minutes, label, direction ->
                when (action.trim().lowercase()) {
                    "get_time_date_battery_band" -> {
                        val report = TapMindUtilityEngine.buildOfflineStatusReport(applicationContext)
                        AgentRuntimeState.update {
                            it.copy(lastBandHubFeedback = report.displayText)
                        }
                        report.displayText
                    }
                    "set_study_timer" -> {
                        val mins = (minutes ?: 10).coerceAtLeast(1)
                        val lbl = label?.takeIf { it.isNotBlank() } ?: "Study Timer"
                        withContext(Dispatchers.Main) {
                            startStudyTimer(mins * 60, lbl)
                        }
                        "Started '$lbl' for $mins minutes"
                    }
                    "cancel_study_timer" -> {
                        withContext(Dispatchers.Main) {
                            cancelStudyTimer(speakConfirmation = false)
                        }
                        "Timer/alarm cancelled"
                    }
                    "stop_alarm" -> {
                        withContext(Dispatchers.Main) {
                            stopAlarmRinging(speakConfirmation = false, addStopChatMessage = false)
                        }
                        "Ringing alarm stopped"
                    }
                    "trigger_sos" -> {
                        val res = TapMindUtilityEngine.dispatchEmergencySosSuspend(applicationContext)
                        if (res.guardianPhone.isNotBlank()) {
                            postEmergencySosActionNotification(res)
                        }
                        AgentRuntimeState.update {
                            it.copy(
                                liveStatusLine = res.spokenHindi,
                                activeActionBadge = "SOS 🚨",
                                lastBandHubFeedback = res.displaySummary
                            )
                        }
                        res.displaySummary
                    }
                    "switch_translator" -> {
                        val dirUpper = direction.orEmpty().trim().uppercase()
                        val dir = when {
                            dirUpper.contains("OFF") -> TranslatorDirection.OFF
                            dirUpper.contains("EN_TO_HI") -> TranslatorDirection.EN_TO_HI
                            else -> TranslatorDirection.HI_TO_EN
                        }
                        AgentRuntimeState.setTranslatorMode(applicationContext, dir)
                        "Translator mode set to ${dir.label}"
                    }
                    "start_lecture_recording" -> {
                        withContext(Dispatchers.Main) {
                            startLectureRecordingInService(AgentRuntimeState.state.value.lectureMicSource)
                        }
                        "Lecture recording started"
                    }
                    "stop_lecture_recording" -> {
                        withContext(Dispatchers.Main) {
                            stopLectureRecordingAndGeneratePdf()
                        }
                        "Lecture recording stopped; generating PDF notes"
                    }
                    else -> "Unknown utility action: $action"
                }
            }
            onAppControlCall = { category, action, params ->
                handleNormalAppControlCall(category, action, params)
            }
        }
    }
    private val taskPipeMutex = kotlinx.coroutines.sync.Mutex()

    @Volatile
    private var persistentTaskPipe: LiveAgentPipe? = null

    @Volatile
    private var persistentTaskPipeFingerprint: String = ""

    @Volatile
    private var persistentTaskPipeForcedLiveWs: Boolean = false

    private val serviceFallbackHudOverlay by lazy {
        OnScreenHudOverlay(applicationContext, useApplicationOverlay = true)
    }

    private val serviceFallbackHighlightOverlay by lazy {
        TapMindScreenHighlightOverlay(applicationContext, useApplicationOverlay = true)
    }

    private val lectureRecorder by lazy { LectureRecorderManager(applicationContext, bandManager) }
    private val notificationManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }
    private val voiceController by lazy { TapMindVoiceController(applicationContext) }

    private fun extractConnectedModelFromPipe(
        pipe: LiveAgentPipe?,
        fallback: String = com.example.ai.AiProviderConfig.GEMINI_TASK_LIVE_MODEL
    ): String {
        return when (pipe) {
            is com.example.ai.GeminiTaskLiveWebSocketEngine -> pipe.connectedModel.ifBlank { fallback }
            is com.example.ai.TaskAgentGroqEngine -> pipe.connectedModel.ifBlank { fallback }
            else -> fallback
        }
    }

    private fun computeTaskPipeFingerprint(endpoint: com.example.ai.ResolvedProviderEndpoint): String {
        return "${endpoint.mode.name}|${endpoint.primaryApiKey.takeLast(8)}|${endpoint.selectedKeyIndex}|${endpoint.selectedModel}"
    }

    /**
     * DEDICATED PERSISTENT TASK ENGINE (Hardcoded Gemini 4 Live WebSocket ONLY in Task Mode):
     * - Independent routing using ONLY the Gemini Task API Key Vault (`AiProviderConfig.geminiTaskProfile`).
     * - Strictly silent tool-only execution (zero speech, zero typed chat replies, parallel skills supported).
     * - Normal AI Mode & Smart Notes PDF remain 100% on Groq API.
     */
    private suspend fun acquireOrReusePersistentTaskPipe(
        endpoint: com.example.ai.ResolvedProviderEndpoint,
        @Suppress("UNUSED_PARAMETER") forceLiveWebSocket: Boolean = true
    ): LiveAgentPipe? = taskPipeMutex.withLock {
        val validKeys = endpoint.apiKeys.map { it.trim() }.filter { it.isNotBlank() }
        val baseFingerprint = computeTaskPipeFingerprint(endpoint)
        val currentPipe = persistentTaskPipe
        if (validKeys.isEmpty()) {
            if (currentPipe != null) {
                runCatching { currentPipe.close() }
                persistentTaskPipe = null
                persistentTaskPipeFingerprint = ""
                persistentTaskPipeForcedLiveWs = false
            }
            return@withLock null
        }

        if (currentPipe != null &&
            currentPipe.isConnected &&
            persistentTaskPipeFingerprint == baseFingerprint
        ) {
            return@withLock currentPipe
        }

        if (currentPipe != null) {
            runCatching { currentPipe.close() }
            persistentTaskPipe = null
            persistentTaskPipeFingerprint = ""
            persistentTaskPipeForcedLiveWs = false
        }

        val newPipe: LiveAgentPipe = com.example.ai.GeminiTaskLiveWebSocketEngine(
            apiKeys = validKeys,
            selectedKeyIndex = endpoint.selectedKeyIndex,
            onActiveKeyRotated = { rotatedIdx ->
                com.example.ai.AiProviderConfigStore.updateProfileCacheAndSave(
                    context = applicationContext,
                    targetMode = com.example.ai.AiProviderMode.GEMINI_TASK_LIVE,
                    selectedKeyIndex = rotatedIdx
                )
            }
        ).apply {
            onLiveSearchStatus = { status ->
                AgentRuntimeState.update { it.copy(liveGoogleSearchStatus = status) }
                val stNow = AgentRuntimeState.state.value.status
                if (status.isNotBlank() && (stNow == AgentRunStatus.RUNNING || stNow == AgentRunStatus.PLANNING)) {
                    updateLiveNotificationAndHud(
                        title = "TapMind • Web Search",
                        body = status,
                        badge = "SKILL • SEARCH",
                        isPaused = false,
                        isRunning = true
                    )
                }
            }
            onSkillStatus = { skillBadge, statusDetail ->
                val stNow = AgentRuntimeState.state.value.status
                if (stNow == AgentRunStatus.RUNNING || stNow == AgentRunStatus.PLANNING) {
                    AgentRuntimeState.update {
                        it.copy(
                            liveStatusLine = statusDetail,
                            activeActionBadge = skillBadge
                        )
                    }
                    updateLiveNotificationAndHud(
                        title = "TapMind • $skillBadge",
                        body = statusDetail,
                        badge = skillBadge,
                        isPaused = false,
                        isRunning = true
                    )
                }
            }
            onCheckInstalledApps = { query ->
                AppLauncherHelper.queryInstalledApps(applicationContext, query)
            }
            onInspectAppDeepXRay = { appNameOrPkg ->
                AppLauncherHelper.getDeepAppXRayInfo(applicationContext, listOf(appNameOrPkg))
            }
            onInspectScreenVision = { reason ->
                val a11y = TapMindAccessibilityService.instance.value
                if (a11y == null) {
                    null to "Accessibility service unavailable."
                } else {
                    val snap = runCatching { a11y.captureScreenSnapshot() }.getOrNull()
                    val banner = if (reason.isNotBlank()) "VISION: ${reason.take(36)}" else "ON-DEMAND VISION"
                    val rawBmp = a11y.captureScreenBitmap(
                        maxDimPx = 720,
                        hideHudDuringCapture = true,
                        waitForCooldownIfNeeded = true
                    )
                    val annotated = if (rawBmp != null && snap != null) {
                        a11y.createAnnotatedElementsBitmap(
                            rawScreenshot = rawBmp,
                            snapshot = snap,
                            sliceBannerText = banner
                        ) ?: rawBmp
                    } else {
                        rawBmp
                    }
                    if (annotated != null && annotated !== rawBmp) {
                        runCatching { rawBmp?.recycle() }
                    }
                    val summary = snap?.toFormattedPrompt().orEmpty().ifBlank { "Live screenshot captured." }
                    annotated to summary
                }
            }
            onMusicControl = { action, query ->
                executeMusicControlAction(actionRaw = action, queryRaw = query)
            }
            onVirtualBrowserOpen = { url ->
                virtualBrowser.openUrl(url).summaryJson
            }
            onVirtualBrowserInspect = {
                virtualBrowser.inspectDomSnapshot().summaryJson
            }
            onVirtualBrowserAction = { action, elementIndex, cssSelector, text, pressEnter, direction, scrollPixels ->
                virtualBrowser.performAction(
                    action = action,
                    elementIndex = elementIndex,
                    cssSelector = cssSelector,
                    text = text,
                    pressEnter = pressEnter,
                    direction = direction,
                    scrollPixels = scrollPixels
                ).summaryJson
            }
            onVirtualBrowserScreenshot = {
                virtualBrowser.captureScreenshotBitmap()
            }
            onVirtualBrowserClose = {
                virtualBrowser.closeSession()
                "Virtual browser session closed cleanly."
            }
        }
        persistentTaskPipe = newPipe
        persistentTaskPipeFingerprint = baseFingerprint
        persistentTaskPipeForcedLiveWs = true
        newPipe
    }

    /**
     * Closes only non-persistent pipes; NEVER tears down the active single persistent Task tunnel
     * between tasks (stays warm & connected across tasks until explicit Disconnect or provider switch).
     */
    private suspend fun closePipeIfEphemeral(pipe: LiveAgentPipe?) {
        if (pipe != null && pipe !== persistentTaskPipe) {
            runCatching { pipe.close() }
        }
    }

    private suspend fun closePersistentTaskPipe() = taskPipeMutex.withLock {
        val pipe = persistentTaskPipe
        persistentTaskPipe = null
        persistentTaskPipeFingerprint = ""
        persistentTaskPipeForcedLiveWs = false
        if (pipe != null) {
            runCatching { pipe.close() }
        }
    }

    @Volatile
    private var pendingUpfrontFieldsDeferred: CompletableDeferred<Map<String, String>>? = null

    @Volatile
    private var activeLoopSession: AgentLoopSessionState? = null

    private val queuedFollowUpTasks = java.util.concurrent.ConcurrentLinkedQueue<String>()

    @Volatile
    private var lastPostedNotificationKey: String = ""

    @Volatile
    private var isHardKilledByUser: Boolean = false

    private fun clearUserHardKillGate() {
        isHardKilledByUser = false
        runCatching { TapMindAccessibilityService.instance.value?.allowHudAfterUserClose() }
        runCatching { serviceFallbackHudOverlay.allowShowAfterNewUserStart() }
    }

    private val userUnlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                if (bandManager.refreshState().isAppUnlockedForBand) {
                    setupBandMediaSession()
                    claimMediaButtonAudioFocusForBandLock(pulseSilentTrack = true)
                    syncActivationModeEngine()
                }
                val queuedTask = AgentRuntimeState.state.value.pendingUnlockTaskCommand?.trim().orEmpty()
                if (queuedTask.isNotBlank()) {
                    AgentRuntimeState.update { it.copy(pendingUnlockTaskCommand = null) }
                    promoteToForeground(
                        title = "TapMind • फ़ोन अनलॉक ✓",
                        body = "क्यू किया गया टास्क शुरू हो रहा है: $queuedTask",
                        badge = "UNLOCKED ⚡",
                        isPaused = false,
                        isRunning = true,
                        showHud = true
                    )
                    launchAgentTask(queuedTask, fromNotification = false)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        installGlobalCrashCheckpointHandler()
        AiProviderConfigStore.init(applicationContext)
        AgentRuntimeState.ensureVaultLoaded(applicationContext)
        voiceController.preloadOfflineSpeechModelsSync()
        bandManager.startMonitoring()
        bandManager.registerDisconnectKillSwitch(bandDisconnectKillListener)
        bandManager.registerAuthorizedConnectListener(bandAuthorizedConnectListener)
        createNotificationChannel()
        registerUserUnlockReceiver()
        setupBandMediaSession()
        if (bandManager.refreshState().isAppUnlockedForBand) {
            claimMediaButtonAudioFocusForBandLock(pulseSilentTrack = true)
        }
        syncActivationModeEngine()
        prewarmTaskSocketAndAppsInBackground(connectSocketOnlyIfTaskMode = true)
        provisionOfflineVoiceModelsInBackground(forceRetryDownload = false)
    }

    private fun provisionOfflineVoiceModelsInBackground(@Suppress("UNUSED_PARAMETER") forceRetryDownload: Boolean) {
        serviceScope.launch(Dispatchers.IO) {
            // Remove any leftover downloaded Vosk model files from previous builds.
            runCatching {
                val legacyDir = java.io.File(applicationContext.filesDir, "tapmind_vosk_models")
                if (legacyDir.exists()) legacyDir.deleteRecursively()
            }
            if (TapMindUtilityEngine.isNetworkOnline(applicationContext)) {
                runCatching { normalLiveWsEngine.connect() }
            }
        }
    }

    private fun installGlobalCrashCheckpointHandler() {
        val currentDefault = Thread.getDefaultUncaughtExceptionHandler()
        if (currentDefault != null && previousUncaughtHandler === currentDefault) return
        previousUncaughtHandler = currentDefault
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val active = activeLoopSession
                val st = AgentRuntimeState.state.value
                if (!isHardKilledByUser &&
                    (active != null || st.status == AgentRunStatus.RUNNING || st.status == AgentRunStatus.PLANNING)
                ) {
                    val reason = "अप्रत्याशित एरर (${throwable.javaClass.simpleName}: ${throwable.message?.take(80) ?: "Crash"})"
                    val cp = active?.let {
                        buildCheckpointFromSession(
                            session = it,
                            status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                            interruptReason = reason
                        )
                    } ?: LongTaskCheckpoint(
                        activeUserCommand = st.activeGoal.ifBlank { "Interrupted Task" },
                        stepNum = st.currentStep.coerceAtLeast(1),
                        status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                        interruptReason = reason
                    )
                    LongTaskCheckpointStore.save(applicationContext, cp)
                    postTaskInterruptedAlertNotification(
                        goal = cp.activeUserCommand,
                        reasonHindi = reason,
                        stepNum = cp.stepNum
                    )
                }
            }
            previousUncaughtHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun prewarmTaskSocketAndAppsInBackground(connectSocketOnlyIfTaskMode: Boolean = false) {
        if (bandManager.refreshState().isAppUnlockedForBand) {
            bandTapHandler.post {
                setupBandMediaSession()
                claimMediaButtonAudioFocusForBandLock(pulseSilentTrack = false)
            }
        }
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                AppLauncherHelper.getInstalledAppsSummary(applicationContext)
            }
            val shouldWarmSocket = !connectSocketOnlyIfTaskMode ||
                AgentRuntimeState.state.value.activeAppMode == TapMindAppMode.TASK_MODE
            if (!shouldWarmSocket) return@launch
            val endpoint = AiProviderConfigStore.resolveTaskGeminiEndpoint()
            if (endpoint.apiKeys.isEmpty()) return@launch
            val st = AgentRuntimeState.state.value
            if (st.isTaskLiveWsConnected || st.isTaskLiveWsConnecting) return@launch
            runCatching {
                val pipe = acquireOrReusePersistentTaskPipe(endpoint, forceLiveWebSocket = true) ?: return@runCatching
                if (!pipe.isConnected) {
                    val ms = pipe.connect()
                    val modelUsed = extractConnectedModelFromPipe(
                        pipe,
                        fallback = com.example.ai.AiProviderConfig.GEMINI_TASK_LIVE_MODEL
                    )
                    AgentRuntimeState.update {
                        it.copy(
                            isTaskLiveWsConnected = true,
                            isTaskLiveWsConnecting = false,
                            taskLiveWsModel = modelUsed,
                            taskLiveWsLatencyMs = if (ms > 0L) ms else it.taskLiveWsLatencyMs
                        )
                    }
                    Log.i(TAG, "Pre-warmed Task Gemini 4 Live WS silently in ${ms}ms")
                }
            }.onFailure { err ->
                Log.d(TAG, "Background Task WS prewarm skipped: ${err.message}")
            }
        }
    }

    private fun registerUserUnlockReceiver() {
        runCatching {
            ContextCompat.registerReceiver(
                this,
                userUnlockReceiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure { e ->
            Log.w(TAG, "Failed to register ACTION_USER_PRESENT receiver: ${e.message}")
        }
    }

    private fun isPhoneCallActive(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_RINGTONE
    }

    /**
     * Intercepts Mini boost 4 Bluetooth tactile 1-click button presses (Play/Pause/Stop/Hook/VoiceAssist)
     * reliably even while the phone screen is locked or YouTube/Spotify is in foreground.
     */
    private fun setupBandMediaSession() {
        runCatching {
            bandMediaSession?.let { existing ->
                runCatching {
                    existing.isActive = false
                    existing.release()
                }
            }
            val session = MediaSession(applicationContext, "TapMindSmartBandButtonSession")
            val mediaButtonPendingIntent = PendingIntent.getBroadcast(
                applicationContext,
                909,
                Intent(applicationContext, TapMindMediaButtonReceiver::class.java).apply {
                    action = Intent.ACTION_MEDIA_BUTTON
                    setPackage(packageName)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            session.setMediaButtonReceiver(mediaButtonPendingIntent)
            session.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    if (isSyntheticMediaControlWindowActive() || isPhoneCallActive()) {
                        return false
                    }
                    val event = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (event?.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                            KeyEvent.KEYCODE_HEADSETHOOK,
                            KeyEvent.KEYCODE_MEDIA_PLAY,
                            KeyEvent.KEYCODE_MEDIA_PAUSE,
                            KeyEvent.KEYCODE_MEDIA_STOP,
                            KeyEvent.KEYCODE_VOICE_ASSIST -> {
                                handleSmartBandPhysicalButtonClick()
                                return true
                            }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }

                override fun onPlay() {
                    if (isSyntheticMediaControlWindowActive() || isPhoneCallActive()) return
                    handleSmartBandPhysicalButtonClick()
                }

                override fun onPause() {
                    if (isSyntheticMediaControlWindowActive() || isPhoneCallActive()) return
                    handleSmartBandPhysicalButtonClick()
                }

                override fun onStop() {
                    if (isSyntheticMediaControlWindowActive() || isPhoneCallActive()) return
                    handleSmartBandPhysicalButtonClick()
                }

                override fun onSkipToNext() {
                    if (isSyntheticMediaControlWindowActive() || isPhoneCallActive()) return
                    handleSmartBandPhysicalButtonClick()
                }

                override fun onSkipToPrevious() {
                    if (isSyntheticMediaControlWindowActive() || isPhoneCallActive()) return
                    handleSmartBandPhysicalButtonClick()
                }
            })
            val state = PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(PlaybackState.STATE_PAUSED, 0L, 1.0f)
                .build()
            session.setPlaybackState(state)
            session.isActive = bandManager.refreshState().isAppUnlockedForBand
            bandMediaSession = session
        }.onFailure { e ->
            Log.w(TAG, "Band MediaSession init warning: ${e.message}")
        }
    }

    private fun claimMediaButtonAudioFocusIfIdle() {
        claimMediaButtonAudioFocusForBandLock(pulseSilentTrack = false)
    }

    private fun claimMediaButtonAudioFocusForBandLock(pulseSilentTrack: Boolean = false) {
        runCatching {
            if (!bandManager.refreshState().isAppUnlockedForBand) return
            if (isPhoneCallActive()) return
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val isExternalAudioActive = audioManager.isMusicActive && !musicPlayer.uiState.value.isPlaying
            if (isExternalAudioActive) return
            bandMediaSession?.isActive = true

            val listener = bandAudioFocusListener ?: AudioManager.OnAudioFocusChangeListener { focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                    focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    bandTapHandler.postDelayed({
                        val extPlaying = audioManager.isMusicActive && !musicPlayer.uiState.value.isPlaying
                        if (bandManager.refreshState().isAppUnlockedForBand &&
                            !isPhoneCallActive() &&
                            !extPlaying &&
                            !AgentRuntimeState.state.value.isListeningVoice &&
                            !AgentRuntimeState.state.value.isRecordingLecture
                        ) {
                            bandMediaSession?.isActive = true
                        }
                    }, 350L)
                }
            }.also { bandAudioFocusListener = it }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(listener)
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    listener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }

            if (pulseSilentTrack) {
                serviceScope.launch(Dispatchers.IO) {
                    runCatching {
                        val sr = 16000
                        val numSamples = (sr * 0.064f).toInt().coerceAtLeast(512)
                        val silence = ShortArray(numSamples)
                        val track = android.media.AudioTrack.Builder()
                            .setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build()
                            )
                            .setAudioFormat(
                                android.media.AudioFormat.Builder()
                                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(sr)
                                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                                    .build()
                            )
                            .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                            .setBufferSizeInBytes(silence.size * 2)
                            .build()
                        track.setVolume(0f)
                        track.write(silence, 0, silence.size)
                        track.play()
                        delay(70L)
                        runCatching { track.stop() }
                        runCatching { track.release() }
                    }
                }
            }
        }
    }

    private fun handleSmartBandPhysicalButtonClick() {
        if (!isActiveModeUnlocked()) {
            AgentRuntimeState.update {
                it.copy(
                    activeActionBadge = "UNVERIFIED 🔒",
                    lastBandAudioBlockedNotice = "🔒 Unverified Device — Connect Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})"
                )
            }
            return
        }
        if (lectureRecorder.isRecording) {
            stopLectureRecordingAndGeneratePdf()
            return
        }
        bandTapRouter.registerTap()
    }

    /**
     * 0ms Instant Single-Click Push-to-Talk Toggle:
     * - 1st Click: Opens mic continuously and accumulates speech across pauses until 2nd click.
     * - 2nd Click: Immediately stops & flushes mic 100% OFF and sends exact 1->SOS, 2->Offline Status, or text->Normal AI.
     */
    private fun handleBandSingleTap() {
        if (!isActiveModeUnlocked()) {
            AgentRuntimeState.update {
                it.copy(
                    activeActionBadge = "UNVERIFIED 🔒",
                    lastBandAudioBlockedNotice = "🔒 Unverified Device — Connect Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})"
                )
            }
            return
        }
        clearUserHardKillGate()
        runCatching {
            TapMindAccessibilityService.instance.value?.allowHudAfterUserClose()
            serviceFallbackHudOverlay.allowShowAfterNewUserStart()
        }
        acquireLongTaskWakeLock()

        if (voiceController.isPushToTalkActive) {
            stopPushToTalkSessionAndDispatch()
        } else if (pushToTalkJob?.isActive == true) {
            val elapsedMs = System.currentTimeMillis() - pttSessionStartTimestampMs
            if (elapsedMs < 350L) {
                return
            }
            pushToTalkJob?.cancel()
            pushToTalkJob = null
            voiceController.cancelPushToTalkImmediately()
            AgentRuntimeState.update {
                it.copy(
                    isListeningVoice = false,
                    isFloatingListeningGlow = false,
                    normalLivePartialTranscript = "",
                    liveStatusLine = "🎙️ माइक बंद किया गया",
                    activeActionBadge = "IDLE"
                )
            }
            restoreWakeWordStandbyIfEnabled(delayMs = 300L)
            musicPlayer.resumeAfterVoiceInteractionIfAutoPaused()
        } else {
            startPushToTalkSession()
        }
    }

    private fun startPushToTalkSession() {
        pushToTalkJob?.cancel()
        floatingVoiceCaptureJob?.cancel()
        taskLiveVoiceLoopJob?.cancel()
        taskLiveVoiceLoopJob = null
        normalLiveVoiceLoopJob?.cancel()
        normalLiveVoiceLoopJob = null
        normalAiJob?.cancel()
        musicPlayer.pauseForVoiceInteraction()
        voiceController.stopSpeaking()
        runCatching { bandMediaSession?.isActive = true }
        pttSessionStartTimestampMs = System.currentTimeMillis()

        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isPhoneUnlocked = km?.isKeyguardLocked != true
        val st = AgentRuntimeState.state.value
        val showHudNow = isPhoneUnlocked
        val langTag = if (st.translatorMode == TranslatorDirection.EN_TO_HI) "en-IN" else "hi-IN"

        runCatching {
            promoteToForeground(
                title = "TapMind • 🎙️ Live Mic Ready",
                body = "बोलते रहें — दोबारा बटन दबाकर भेजें",
                badge = "MIC ON 🎙️",
                isPaused = false,
                isRunning = true,
                showHud = showHudNow,
                includeMicrophone = PermissionUtils.isMicrophonePermissionGranted(applicationContext)
            )
        }.onFailure { e ->
            Log.w(TAG, "PTT promoteToForeground warning: ${e.message}")
        }
        AgentRuntimeState.update {
            it.copy(
                isListeningVoice = true,
                isNormalLiveVoiceLoopActive = false,
                isTaskLiveVoiceLoopActive = false,
                isFloatingListeningGlow = it.isFloatingSkydiveActive && isPhoneUnlocked,
                normalLivePartialTranscript = "",
                liveStatusLine = "🎙️ हाँ, मैं सुन रहा हूँ, बोलिए...",
                activeActionBadge = "MIC ON 🎙️"
            )
        }
        if (st.isFloatingSkydiveActive && showHudNow) {
            refreshFloatingOrbOverlayState(
                badgeOverride = "MIC ON 🎙️",
                statusOverride = "हाँ, मैं सुन रहा हूँ, बोलिए...",
                listeningGlowOverride = true
            )
        }

        // Pre-warm active mode connection in parallel while cue plays & user speaks
        if (TapMindUtilityEngine.isNetworkOnline(applicationContext)) {
            serviceScope.launch(Dispatchers.IO) {
                if (AgentRuntimeState.state.value.activeAppMode == TapMindAppMode.TASK_MODE) {
                    val endpoint = AiProviderConfigStore.resolveTaskGeminiEndpoint()
                    if (endpoint.apiKeys.isNotEmpty()) {
                        runCatching {
                            val pipe = acquireOrReusePersistentTaskPipe(endpoint, forceLiveWebSocket = true)
                            if (pipe != null && !pipe.isConnected) pipe.connect()
                        }
                    }
                } else {
                    runCatching { normalLiveWsEngine.connect() }
                }
            }
        }

        pushToTalkJob = serviceScope.launch {
            // Speak pre-cached BT-only cue BEFORE opening Phone Mic in BOTH Normal & Task Mode
            voiceController.playToneAndSpeakAndWait(
                tone = BandCueTone.MIC_START_CHIME,
                devanagariText = "हाँ, मैं सुन रहा हूँ, बोलिए।",
                flushQueue = true
            )
            val started = voiceController.startContinuousPushToTalk(
                languageTag = langTag,
                onPartialTranscript = { partial ->
                    AgentRuntimeState.update {
                        it.copy(
                            normalLivePartialTranscript = partial,
                            liveStatusLine = "🎙️ ${partial.takeLast(80)}"
                        )
                    }
                    if (AgentRuntimeState.state.value.isFloatingSkydiveActive && showHudNow) {
                        refreshFloatingOrbOverlayState(
                            badgeOverride = "MIC ON 🎙️",
                            statusOverride = partial.takeLast(44),
                            listeningGlowOverride = true
                        )
                    }
                }
            )
            if (!started) {
                AgentRuntimeState.update {
                    it.copy(
                        isListeningVoice = false,
                        isFloatingListeningGlow = false,
                        liveStatusLine = "🎙️ Mic permission या Phone Mic उपलब्ध नहीं है",
                        activeActionBadge = "MIC ERROR"
                    )
                }
                if (AgentRuntimeState.state.value.isFloatingSkydiveActive) {
                    refreshFloatingOrbOverlayState(badgeOverride = "IDLE", listeningGlowOverride = false)
                }
                restoreWakeWordStandbyIfEnabled(delayMs = 350L)
                musicPlayer.resumeAfterVoiceInteractionIfAutoPaused()
            }
        }
    }

    private fun stopPushToTalkSessionAndDispatch() {
        pushToTalkJob?.cancel()
        pushToTalkJob = serviceScope.launch {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val isPhoneUnlocked = km?.isKeyguardLocked != true
            val stNow = AgentRuntimeState.state.value
            val langTag = if (stNow.translatorMode == TranslatorDirection.EN_TO_HI) "en-IN" else "hi-IN"
            val capture = voiceController.stopAndFlushPushToTalkCapture()
            val isFloatingNow = AgentRuntimeState.state.value.isFloatingSkydiveActive
            AgentRuntimeState.update {
                it.copy(
                    isListeningVoice = false,
                    isFloatingListeningGlow = false,
                    normalLivePartialTranscript = ""
                )
            }
            if (isFloatingNow && isPhoneUnlocked) {
                refreshFloatingOrbOverlayState(listeningGlowOverride = false)
            }

            val audioFile = capture.audioFile
            var clean = capture.transcript.trim()
            var spokeDispatchAck = false
            if (audioFile != null) {
                // Cloud-audio fallback (only when 1-time Vosk model isn't extracted yet)
                voiceController.playToneAndSpeakNonBlocking(
                    tone = BandCueTone.SENT_CLICK_TONE,
                    devanagariText = "मैंने भेज दिया है, आपका काम चल रहा है।",
                    flushQueue = true
                )
                spokeDispatchAck = true
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "⚡ भेज दिया है — काम शुरू हो रहा है...",
                        activeActionBadge = "PROCESSING ⚡"
                    )
                }
                if (isFloatingNow && isPhoneUnlocked) {
                    refreshFloatingOrbOverlayState(
                        badgeOverride = "PROCESSING ⚡",
                        statusOverride = "भेज दिया है — चल रहा है...",
                        listeningGlowOverride = false
                    )
                }
                clean = try {
                    val (transcribed, _) = withContext(Dispatchers.IO) {
                        com.example.ai.TapMindDirectAiFallback.transcribePushToTalkAudioFile(
                            audioFile = audioFile,
                            mimeType = capture.mimeType,
                            languageTag = langTag
                        )
                    }
                    transcribed.trim()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Push-to-Talk audio transcription failed: ${t.message}")
                    val errText = t.message?.takeIf { it.isNotBlank() } ?: "आवाज़ ट्रांसक्राइब नहीं हो सकी।"
                    AgentRuntimeState.update {
                        it.copy(
                            liveStatusLine = "⚠️ $errText",
                            activeActionBadge = "IDLE"
                        )
                    }
                    voiceController.speakDevanagariNonBlocking(errText, flushQueue = true)
                    restoreWakeWordStandbyIfEnabled(delayMs = 450L)
                    return@launch
                } finally {
                    runCatching { audioFile.delete() }
                }
            }

            if (clean.isBlank()) {
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "🎙️ कोई आवाज़ नहीं मिली — दोबारा बटन दबाकर बोलें",
                        activeActionBadge = "IDLE"
                    )
                }
                restoreWakeWordStandbyIfEnabled(delayMs = 350L)
                musicPlayer.resumeAfterVoiceInteractionIfAutoPaused()
                return@launch
            }

            if (handleLocalUtilityMatchIfAny(clean, updateFloatingReply = isFloatingNow)) {
                return@launch
            }

            if (!TapMindVoiceController.isValidVoiceUtterance(clean)) {
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "🎙️ स्पष्ट आवाज़ नहीं मिली — दोबारा बोलें",
                        activeActionBadge = "IDLE"
                    )
                }
                restoreWakeWordStandbyIfEnabled(delayMs = 350L)
                musicPlayer.resumeAfterVoiceInteractionIfAutoPaused()
                return@launch
            }

            if (!spokeDispatchAck) {
                voiceController.playToneAndSpeakNonBlocking(
                    tone = BandCueTone.SENT_CLICK_TONE,
                    devanagariText = "मैंने भेज दिया है, आपका काम चल रहा है।",
                    flushQueue = true
                )
                spokeDispatchAck = true
            }

            // Respect the user's saved mode (Task Mode vs Normal AI Mode) — seamlessly switch when requested!
            if (isFloatingNow) {
                handleFloatingSkydiveUserTurn(clean, fromVoice = true, skipDispatchVoiceAck = spokeDispatchAck)
            } else {
                dispatchUtteranceRespectingSavedMode(
                    cleanText = clean,
                    fromVoice = true,
                    displayPrefix = "🎙️ ",
                    showHudOverlay = isPhoneUnlocked,
                    skipDispatchVoiceAck = spokeDispatchAck
                )
            }
        }
    }

    private fun dispatchUtteranceRespectingSavedMode(
        cleanText: String,
        fromVoice: Boolean,
        displayPrefix: String = "",
        showHudOverlay: Boolean = false,
        skipDispatchVoiceAck: Boolean = false
    ) {
        val stNow = AgentRuntimeState.state.value
        val displayMsg = if (displayPrefix.isNotBlank()) "$displayPrefix$cleanText" else cleanText
        when {
            stNow.activeAppMode == TapMindAppMode.TASK_MODE -> {
                serviceScope.launch(Dispatchers.IO) {
                    chatRepository.addUserMessage(displayMsg)
                }
                if (com.example.band.TapMindUtilityEngine.isSwitchToNormalModeCommand(cleanText)) {
                    switchTaskToNormalModeWithVoice(announceAloud = fromVoice)
                } else {
                    AgentRuntimeState.setTaskSubMode(applicationContext, TaskSubMode.EXECUTE_MODE)
                    persistentTaskPipe?.setTaskSubMode(TaskSubMode.EXECUTE_MODE)
                    clearUserHardKillGate()
                    launchAgentTask(cleanText, fromNotification = false)
                }
            }
            else -> {
                serviceScope.launch(Dispatchers.IO) {
                    chatRepository.addNormalUserMessage(displayMsg)
                }
                if (com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand(cleanText)) {
                    switchNormalToTaskModeWithVoice(announceAloud = fromVoice)
                } else {
                    handleNormalModeMessage(
                        userText = cleanText,
                        fromVoice = fromVoice,
                        showHudOverlay = showHudOverlay,
                        skipDispatchVoiceAck = skipDispatchVoiceAck
                    )
                }
            }
        }
    }

    private fun syncActivationModeEngine() {
        val state = AgentRuntimeState.state.value
        when (state.activationMode) {
            BandActivationMode.WAKE_WORD -> {
                stopAlwaysOnLiveLoop()
                if (state.isHeyMindWakeWordEnabled && PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
                    startHeyMindHotwordEngine()
                } else {
                    voiceController.stopHeyMindWakeWordListening()
                }
            }
            BandActivationMode.BAND_BUTTON -> {
                stopAlwaysOnLiveLoop()
                voiceController.stopHeyMindWakeWordListening()
                if (!isHardKilledByUser && isActiveModeUnlocked()) {
                    acquireLongTaskWakeLock()
                    claimMediaButtonAudioFocusForBandLock(pulseSilentTrack = true)
                    promoteToForeground(
                        title = "TapMind • 🎧 Mini boost 4 Ready",
                        body = "फ़ोन बंद/लॉक पर भी 1 क्लिक से चुपचाप सुनने के लिए तैयार",
                        badge = "BAND READY 🎧",
                        isPaused = false,
                        isRunning = AgentRuntimeState.state.value.isActiveOrPaused,
                        showHud = false,
                        includeMicrophone = PermissionUtils.isMicrophonePermissionGranted(applicationContext)
                    )
                }
            }
            BandActivationMode.ALWAYS_ON_LIVE -> {
                voiceController.stopHeyMindWakeWordListening()
                startAlwaysOnLiveLoop()
            }
        }
    }

    private fun startHeyMindHotwordEngine() {
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
            // Do NOT overwrite user's saved Wake Word toggle when mic permission is simply not granted yet!
            AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
            return
        }
        isHardKilledByUser = false
        acquireLongTaskWakeLock()
        promoteToForeground(
            title = "TapMind • 🎙️ \"Hey Mind\" Ready",
            body = "फ़ोन लॉक पर भी चुपचाप सुन रहा है — \"Hey Mind\" बोलें",
            badge = "HEY MIND 🎙️",
            isPaused = false,
            isRunning = AgentRuntimeState.state.value.isActiveOrPaused,
            showHud = false,
            includeMicrophone = true
        )
        voiceController.startHeyMindWakeWordListening { inlineCommand ->
            if (!isActiveModeUnlocked()) {
                return@startHeyMindWakeWordListening
            }
            clearUserHardKillGate()
            val live = AgentRuntimeState.state.value
            val cleanInline = inlineCommand.trim()
            if (handleLocalUtilityMatchIfAny(cleanInline, updateFloatingReply = live.isFloatingSkydiveActive)) {
                return@startHeyMindWakeWordListening
            }
            if (live.isFloatingSkydiveActive) {
                isSkydiveContinuousVoiceArmed = true
                // Floating Skydive Dual-Brain mode: NEVER cancel running executionJob!
                if (cleanInline.isNotBlank() && TapMindVoiceController.isValidVoiceUtterance(cleanInline)) {
                    handleFloatingSkydiveUserTurn(cleanInline, fromVoice = true)
                } else {
                    captureFloatingVoiceCommandAndRoute()
                }
                return@startHeyMindWakeWordListening
            }

            if (cleanInline.isNotBlank() && TapMindVoiceController.isValidVoiceUtterance(cleanInline)) {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                val isPhoneUnlocked = km?.isKeyguardLocked != true
                promoteToForeground(
                    title = "TapMind • Hey Mind ⚡",
                    body = cleanInline,
                    badge = "HEY MIND ⚡",
                    isPaused = false,
                    isRunning = true,
                    showHud = isPhoneUnlocked,
                    includeMicrophone = true
                )
                dispatchUtteranceRespectingSavedMode(
                    cleanText = cleanInline,
                    fromVoice = true,
                    displayPrefix = "🎙️ Hey Mind: ",
                    showHudOverlay = isPhoneUnlocked
                )
            } else {
                startPushToTalkSession()
            }
        }
    }

    private fun restoreWakeWordStandbyIfEnabled(delayMs: Long = 450L) {
        if (bandManager.refreshState().isAppUnlockedForBand && !isPhoneCallActive()) {
            bandTapHandler.postDelayed({
                claimMediaButtonAudioFocusForBandLock(pulseSilentTrack = true)
            }, delayMs.coerceAtLeast(150L))
        }
        val st = AgentRuntimeState.state.value
        val floatingContinuous = st.isFloatingSkydiveActive && isSkydiveContinuousVoiceArmed
        val wakeConfigured = floatingContinuous ||
            (st.activationMode == BandActivationMode.WAKE_WORD && st.isHeyMindWakeWordEnabled)
        val canRestore = wakeConfigured &&
            PermissionUtils.isMicrophonePermissionGranted(applicationContext) &&
            !st.isRecordingLecture &&
            !st.isAlarmRinging &&
            !st.isNormalLiveVoiceLoopActive &&
            !st.isTaskLiveVoiceLoopActive &&
            (floatingContinuous || activeLoopSession == null)
        if (!canRestore) return
        serviceScope.launch(Dispatchers.Main) {
            if (delayMs > 0L) delay(delayMs)
            val latest = AgentRuntimeState.state.value
            val stillFloatingContinuous = latest.isFloatingSkydiveActive && isSkydiveContinuousVoiceArmed
            val stillWakeConfigured = stillFloatingContinuous ||
                (latest.activationMode == BandActivationMode.WAKE_WORD && latest.isHeyMindWakeWordEnabled)
            if (stillWakeConfigured &&
                PermissionUtils.isMicrophonePermissionGranted(applicationContext) &&
                !latest.isRecordingLecture &&
                !latest.isAlarmRinging &&
                !latest.isNormalLiveVoiceLoopActive &&
                !latest.isTaskLiveVoiceLoopActive &&
                !latest.isListeningVoice &&
                (stillFloatingContinuous || (activeLoopSession == null && executionJob?.isActive != true))
            ) {
                startHeyMindHotwordEngine()
            }
        }
    }

    private fun currentStepProgress(session: AgentLoopSessionState): Pair<Int, Int> {
        val total = maxOf(session.milestones.size, session.stepNum).coerceAtLeast(1)
        val current = session.stepNum.coerceIn(1, total)
        return current to total
    }

    private suspend fun waitForAccessibilityServiceReady(maxWaitMs: Long = 2200L): TapMindAccessibilityService? {
        TapMindAccessibilityService.instance.value?.let { return it }
        if (!PermissionUtils.isAccessibilityServiceEnabled(applicationContext)) {
            return null
        }
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            delay(90L)
            TapMindAccessibilityService.instance.value?.let { return it }
        }
        return TapMindAccessibilityService.instance.value
    }

    private fun acquireLongTaskWakeLock(forceRefresh: Boolean = false) {
        runCatching {
            if (!forceRefresh && longTaskWakeLock?.isHeld == true) return
            if (forceRefresh && longTaskWakeLock?.isHeld == true) {
                runCatching { longTaskWakeLock?.release() }
            }
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            longTaskWakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TapMind:ContinuousMultiHourAgentWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseLongTaskWakeLock() {
        runCatching {
            if (longTaskWakeLock?.isHeld == true) {
                longTaskWakeLock?.release()
            }
            longTaskWakeLock = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (!isForegroundPromoted && intent != null) {
            val wantMic = PermissionUtils.isMicrophonePermissionGranted(applicationContext) &&
                (action == ACTION_MEDIA_BUTTON_CLICK ||
                    action == ACTION_VOICE_LISTEN ||
                    action == ACTION_ASSISTANT_WAKEUP ||
                    action == ACTION_NORMAL_VOICE_TURN ||
                    action == ACTION_SYNC_WAKE_WORD ||
                    action == ACTION_SYNC_ACTIVATION_MODE ||
                    action == ACTION_TOGGLE_WAKE_WORD ||
                    action == ACTION_FLOATING_ORB_TAP)
            promoteToForeground(
                title = "TapMind • 🎧 Mini boost 4 Ready",
                body = "बैंड बटन और वॉइस तैयार है",
                badge = "READY 🎧",
                isPaused = false,
                isRunning = AgentRuntimeState.state.value.isActiveOrPaused,
                showHud = false,
                includeMicrophone = wantMic
            )
        }
        when (action) {
            null,
            ACTION_RESTART_TASK_RECOVERY -> {
                handleCheckpointRecoveryOnStart(fromUserTap = false)
            }
            ACTION_RESUME_CHECKPOINT -> {
                clearUserHardKillGate()
                handleCheckpointRecoveryOnStart(fromUserTap = true)
            }
            ACTION_START_TASK -> {
                if (!isTaskModeUnlocked()) return START_STICKY
                val command = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                val fromNotification = intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)
                if (command.isNotBlank()) {
                    clearUserHardKillGate()
                    promoteToForeground(
                        title = "TapMind",
                        body = "Thinking...",
                        badge = "THINKING",
                        isPaused = false,
                        isRunning = true,
                        showHud = false
                    )
                    launchAgentTask(command, fromNotification)
                }
            }
            ACTION_SWITCH_TASK_SUBMODE -> {
                if (!isTaskModeUnlocked()) return START_STICKY
                switchToExecuteModeAndRunIfReady(announceViaVoice = false)
            }
            ACTION_SEND_PLAN_MESSAGE -> {
                if (!isTaskModeUnlocked()) return START_STICKY
                val text = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                val fromVoice = intent.getBooleanExtra(EXTRA_FROM_VOICE, false)
                if (text.isNotBlank()) {
                    if (com.example.band.TapMindUtilityEngine.isSwitchToNormalModeCommand(text)) {
                        switchTaskToNormalModeWithVoice(announceAloud = fromVoice)
                    } else {
                        clearUserHardKillGate()
                        AgentRuntimeState.setTaskSubMode(applicationContext, TaskSubMode.EXECUTE_MODE)
                        persistentTaskPipe?.setTaskSubMode(TaskSubMode.EXECUTE_MODE)
                        launchAgentTask(text, fromNotification = false)
                    }
                }
            }
            ACTION_START_PLANNED_EXECUTION -> {
                if (!isTaskModeUnlocked()) return START_STICKY
                clearUserHardKillGate()
                switchToExecuteModeAndRunIfReady(announceViaVoice = false)
            }
            ACTION_ASSISTANT_WAKEUP -> {
                if (!isActiveModeUnlocked()) return START_STICKY
                clearUserHardKillGate()
                promoteToForeground(
                    title = "TapMind Assistant Awake 🎙️",
                    body = "जी बताइए, क्या करना है? (माइक चालू हो रहा है...)",
                    badge = "WAKE 🎙️",
                    isPaused = false,
                    isRunning = true,
                    showHud = true,
                    includeMicrophone = true
                )
                triggerAssistantWakeupPopupAndListen()
            }
            ACTION_VOICE_LISTEN -> {
                if (!isActiveModeUnlocked()) return START_STICKY
                clearUserHardKillGate()
                promoteToForeground(
                    title = "TapMind • 🎙️ सुन रहा हूँ",
                    body = "बोलिए आगे क्या करना है...",
                    badge = "LISTENING 🎙️",
                    isPaused = false,
                    isRunning = true,
                    showHud = true,
                    includeMicrophone = true
                )
                triggerManualVoiceListenFromNotification()
            }
            ACTION_TOGGLE_WAKE_WORD -> {
                val nowEnabled = AgentRuntimeState.toggleHeyMindWakeWord(applicationContext)
                if (nowEnabled) {
                    if (PermissionUtils.isMicrophonePermissionGranted(applicationContext) &&
                        isActiveModeUnlocked()
                    ) {
                        AgentRuntimeState.setActivationMode(applicationContext, BandActivationMode.WAKE_WORD)
                        startHeyMindHotwordEngine()
                        voiceController.speakDevanagariNonBlocking("हे माइंड वेकअप वर्ड चालू हो गया है।")
                    } else {
                        AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
                    }
                } else {
                    voiceController.stopHeyMindWakeWordListening()
                    if (!AgentRuntimeState.state.value.isActiveOrPaused &&
                        !AgentRuntimeState.state.value.isRecordingLecture &&
                        !AgentRuntimeState.state.value.isAlarmRinging
                    ) {
                        demoteForegroundSafely()
                    }
                }
            }
            ACTION_SYNC_WAKE_WORD -> {
                AgentRuntimeState.ensureVaultLoaded(applicationContext)
                syncActivationModeEngine()
            }
            ACTION_TOGGLE_MUTE -> {
                val isNowMuted = AgentRuntimeState.toggleVoiceMute()
                if (isNowMuted) {
                    voiceController.stopSpeaking()
                    GeminiMaleVoiceTtsEngine.getInstance(applicationContext).stopSpeaking()
                }
            }
            ACTION_RUN_SUGGESTION -> {
                val suggestedCommand = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                if (suggestedCommand.isNotBlank()) {
                    clearUserHardKillGate()
                    promoteToForeground(
                        title = "TapMind",
                        body = "Thinking...",
                        badge = "THINKING",
                        isPaused = false,
                        isRunning = true,
                        showHud = true
                    )
                    launchAgentTask(suggestedCommand, fromNotification = true)
                }
            }
            ACTION_REPLY -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val replyText = results?.getCharSequence(KEY_NOTIFICATION_REPLY)?.toString()?.trim().orEmpty()
                if (replyText.isNotBlank()) {
                    clearUserHardKillGate()
                    promoteToForeground(
                        title = "TapMind",
                        body = "Thinking...",
                        badge = "THINKING",
                        isPaused = false,
                        isRunning = true,
                        showHud = true
                    )
                    launchAgentTask(replyText, fromNotification = true)
                }
            }
            ACTION_PAUSE -> {
                voiceController.stopSpeaking()
                pauseExecution(
                    reason = "टास्क पॉज़ हो गया है — ▶ दबाकर आगे बढ़ाएँ या ✖ Close से बंद करें।",
                    speakAloud = true
                )
            }
            ACTION_RESUME -> {
                clearUserHardKillGate()
                resumeExecution()
            }
            ACTION_STOP -> {
                voiceController.stopSpeaking()
                stopExecution("Stopped by user — Task WebSocket disconnected.")
            }
            ACTION_STOP_AND_DISCONNECT -> {
                val isNormalTab = intent.getBooleanExtra(EXTRA_IS_NORMAL_TAB, false)
                stopAndDisconnectActiveSessionInService(isNormalTab = isNormalTab)
            }
            ACTION_HARD_KILL -> {
                executeEmergencyHardKill()
            }
            ACTION_START_NORMAL -> {
                val prompt = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                if (prompt.isNotBlank()) {
                    if (!isNormalModeUnlocked()) {
                        handleNormalModeMessage(prompt, fromVoice = false)
                    } else {
                        clearUserHardKillGate()
                        promoteToForeground(
                            title = "TapMind Live AI ⚡",
                            body = "जवाब तैयार हो रहा है...",
                            badge = "LIVE AI ⚡",
                            isPaused = false,
                            isRunning = true,
                            showHud = false
                        )
                        handleNormalModeMessage(prompt, fromVoice = false)
                    }
                }
            }
            ACTION_AUTO_ROUTE_MESSAGE -> {
                val prompt = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                val fromVoice = intent.getBooleanExtra(EXTRA_FROM_VOICE, false)
                if (prompt.isNotBlank()) {
                    if (!isActiveModeUnlocked()) return START_STICKY
                    clearUserHardKillGate()
                    dispatchUtteranceRespectingSavedMode(
                        cleanText = prompt,
                        fromVoice = fromVoice,
                        displayPrefix = if (fromVoice) "🎙️ " else ""
                    )
                }
            }
            ACTION_MEDIA_BUTTON_CLICK -> {
                if (!isActiveModeUnlocked()) {
                    promoteToForeground(
                        title = "TapMind • 🔒 Unverified Device",
                        body = "Connect Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})",
                        badge = "LOCKED 🔒",
                        isPaused = false,
                        isRunning = false,
                        showHud = false,
                        includeMicrophone = false
                    )
                    handleSmartBandPhysicalButtonClick()
                } else {
                    handleSmartBandPhysicalButtonClick()
                }
            }
            ACTION_CONNECT_NORMAL_LIVE_WS -> {
                val startVoice = intent.getBooleanExtra(EXTRA_START_VOICE_LOOP, true)
                connectNormalLiveWsSession(startVoiceLoop = startVoice)
            }
            ACTION_DISCONNECT_NORMAL_LIVE_WS -> {
                disconnectNormalLiveWsSession()
            }
            ACTION_CONNECT_TASK_LIVE_WS -> {
                if (!isTaskModeUnlocked()) return START_STICKY
                val startVoice = intent.getBooleanExtra(EXTRA_START_VOICE_LOOP, true)
                connectTaskLiveWsSession(startVoiceLoop = startVoice)
            }
            ACTION_DISCONNECT_TASK_LIVE_WS -> {
                disconnectTaskLiveWsSession()
            }
            ACTION_NORMAL_VOICE_TURN -> {
                promoteToForeground(
                    title = "TapMind Live AI 🎙️",
                    body = "सुन रहा हूँ... बोलिए",
                    badge = "LIVE VOICE 🎙️",
                    isPaused = false,
                    isRunning = true,
                    showHud = false,
                    includeMicrophone = true
                )
                triggerNormalModeVoiceTurn()
            }
            ACTION_SYNC_ACTIVATION_MODE -> {
                AgentRuntimeState.ensureVaultLoaded(applicationContext)
                syncActivationModeEngine()
            }
            ACTION_START_LECTURE_REC -> {
                val micName = intent.getStringExtra(EXTRA_MIC_SOURCE)
                val source = runCatching { LectureMicSource.valueOf(micName.orEmpty()) }
                    .getOrDefault(AgentRuntimeState.state.value.lectureMicSource)
                startLectureRecordingInService(source)
            }
            ACTION_STOP_LECTURE_REC -> {
                stopLectureRecordingAndGeneratePdf()
            }
            ACTION_SPEAK_BAND_ONLY -> {
                val text = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                val lang = intent.getStringExtra(EXTRA_LANG_TAG)?.trim().orEmpty().ifBlank { "hi-IN" }
                if (text.isNotBlank()) {
                    voiceController.speakSmartBandTextNonBlocking(text, languageTag = lang, flushQueue = true)
                }
            }
            ACTION_START_TIMER -> {
                val sec = intent.getIntExtra(EXTRA_TIMER_SECONDS, 0)
                val label = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty().ifBlank { "Study Timer" }
                if (sec > 0) startStudyTimer(sec, label)
            }
            ACTION_CANCEL_TIMER -> {
                cancelStudyTimer(speakConfirmation = true)
            }
            ACTION_STOP_ALARM -> {
                stopAlarmRinging(speakConfirmation = true, addStopChatMessage = true)
            }
            ACTION_ALARM_TRIGGERED -> {
                val alarmLabel = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty().ifBlank { "TapMind Alarm" }
                triggerAlarmRinging(alarmLabel)
            }
            ACTION_TRIGGER_SOS -> {
                triggerEmergencySosInService()
            }
            ACTION_OFFLINE_UTILITY -> {
                runOfflineUtilitySummaryInService()
            }
            ACTION_PROVIDER_CONFIG_UPDATED -> {
                serviceScope.launch(Dispatchers.IO) {
                    runCatching { normalLiveWsEngine.disconnect() }
                    runCatching { closePersistentTaskPipe() }
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalLiveWsConnected = false,
                            isNormalLiveWsConnecting = false,
                            isTaskLiveWsConnected = false,
                            isTaskLiveWsConnecting = false
                        )
                    }
                }
            }
            ACTION_PREWARM_TASK_WS -> {
                prewarmTaskSocketAndAppsInBackground(connectSocketOnlyIfTaskMode = false)
            }
            ACTION_DOWNLOAD_OFFLINE_VOICE -> {
                provisionOfflineVoiceModelsInBackground(forceRetryDownload = true)
            }
            ACTION_ENTER_FLOATING_SKYDIVE -> {
                if (!isBandUnlocked()) return START_STICKY
                enterFloatingSkydiveSession()
            }
            ACTION_FLOATING_ORB_TAP -> {
                if (!isBandUnlocked()) return START_STICKY
                triggerFloatingOrbTapInService()
            }
            ACTION_FLOATING_TEXT_COMMAND -> {
                if (!isBandUnlocked()) return START_STICKY
                val cmd = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                if (cmd.isNotBlank()) {
                    clearUserHardKillGate()
                    AgentRuntimeState.update {
                        it.copy(
                            isFloatingSkydiveActive = true,
                            isFloatingListeningGlow = false
                        )
                    }
                    handleFloatingSkydiveUserTurn(cmd, fromVoice = false)
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val st = AgentRuntimeState.state.value
        val active = activeLoopSession
        val hasRecoverableTask = !isHardKilledByUser &&
            (active != null || st.status == AgentRunStatus.RUNNING || st.status == AgentRunStatus.PLANNING)
        if (hasRecoverableTask) {
            val reason = "ऐप रिसेंट से हटाया गया — ऑटो-रिकवरी हो रही है"
            val cp = active?.let {
                buildCheckpointFromSession(
                    session = it,
                    status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                    interruptReason = reason
                )
            } ?: LongTaskCheckpoint(
                activeUserCommand = st.activeGoal.ifBlank { "Interrupted Task" },
                stepNum = st.currentStep.coerceAtLeast(1),
                status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                interruptReason = reason
            )
            LongTaskCheckpointStore.save(applicationContext, cp)
            postTaskInterruptedAlertNotification(
                goal = cp.activeUserCommand,
                reasonHindi = reason,
                stepNum = cp.stepNum
            )
            runCatching {
                val recoverIntent = Intent(applicationContext, TapMindBootReceiver::class.java).apply {
                    action = TapMindBootReceiver.ACTION_RESTART_TASK_RECOVERY
                    setPackage(packageName)
                }
                val pi = PendingIntent.getBroadcast(
                    applicationContext,
                    708,
                    recoverIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                am?.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 1500L,
                    pi
                )
            }
        }
        val keepWakeAlive = !isHardKilledByUser &&
            (st.isHeyMindWakeWordEnabled || st.activationMode == BandActivationMode.WAKE_WORD) &&
            PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        if (keepWakeAlive) {
            runCatching {
                val restartIntent = Intent(applicationContext, TapMindBootReceiver::class.java).apply {
                    action = TapMindBootReceiver.ACTION_RESTART_WAKE_SERVICE
                    setPackage(packageName)
                }
                val pi = PendingIntent.getBroadcast(
                    applicationContext,
                    707,
                    restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val am = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
                am?.set(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    android.os.SystemClock.elapsedRealtime() + 1200L,
                    pi
                )
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    /**
     * Connects persistent single-connect Gemini Live WebSocket ONCE for Normal AI Mode and optionally starts
     * the continuous Voice-First hands-free conversation loop until the user explicitly taps Disconnect.
     */
    private fun connectNormalLiveWsSession(startVoiceLoop: Boolean) {
        if (!isNormalModeUnlocked()) {
            serviceScope.launch {
                val lockMsg = "🔒 Unverified Device — Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) connect karein."
                chatRepository.addNormalSystemMessage(lockMsg, badge = "UNVERIFIED 🔒")
            }
            return
        }

        val canUseMic = startVoiceLoop && PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        val endpointNow = AiProviderConfigStore.resolveEndpoint()
        val providerTag = when (endpointNow.mode) {
            com.example.ai.AiProviderMode.GEMINI_API -> "Gemini AI"
            com.example.ai.AiProviderMode.CUSTOM_BASE_URL -> "SuperAvon"
            else -> "Groq"
        }
        val badgeTag = when (endpointNow.mode) {
            com.example.ai.AiProviderMode.GEMINI_API -> "GEMINI AI ⚡"
            com.example.ai.AiProviderMode.CUSTOM_BASE_URL -> "SUPERAVON ⚡"
            else -> "GROQ ⚡"
        }
        val chosenModelShort = com.example.ai.AiProviderConfig.shortModelDisplayName(endpointNow.selectedModel)
        promoteToForeground(
            title = "TapMind Normal AI ⚡",
            body = if (canUseMic) "$providerTag ($chosenModelShort) तैयार हो रहा है (Voice-First)..." else "$providerTag ($chosenModelShort) तैयार हो रहा है...",
            badge = badgeTag,
            isPaused = false,
            isRunning = true,
            showHud = false,
            includeMicrophone = canUseMic
        )

        serviceScope.launch {
            AgentRuntimeState.update {
                it.copy(
                    isNormalLiveWsConnecting = true,
                    liveStatusLine = "⚡ $providerTag ($chosenModelShort) शुरू हो रहा है...",
                    activeActionBadge = badgeTag
                )
            }
            val info = normalLiveWsEngine.connect(forceReconnect = false, forceLiveWebSocket = false)
            val resolvedNow = AiProviderConfigStore.resolveEndpoint()
            val finalProviderTag = when (resolvedNow.mode) {
                com.example.ai.AiProviderMode.GEMINI_API -> "Gemini AI"
                com.example.ai.AiProviderMode.CUSTOM_BASE_URL -> "SuperAvon"
                else -> "Groq"
            }
            val finalBadgeTag = when (resolvedNow.mode) {
                com.example.ai.AiProviderMode.GEMINI_API -> "GEMINI AI ⚡"
                com.example.ai.AiProviderMode.CUSTOM_BASE_URL -> "SUPERAVON ⚡"
                else -> "GROQ ⚡"
            }
            val modelShort = com.example.ai.AiProviderConfig.shortModelDisplayName(info.modelName)
            val searchTag = if (info.googleSearchEnabled) " • Live Search" else ""
            AgentRuntimeState.update {
                it.copy(
                    isNormalLiveWsConnecting = false,
                    isNormalLiveWsConnected = info.connected,
                    normalLiveWsModel = info.modelName,
                    normalLiveWsLatencyMs = info.latencyMs,
                    activeModel = "$finalProviderTag ⚡ $modelShort$searchTag",
                    liveStatusLine = if (canUseMic) {
                        "🎙️ Voice Ready ($finalProviderTag $modelShort) • सीधे बोलिए"
                    } else {
                        "⚡ Ready ($finalProviderTag $modelShort) • एक बार में पूरा जवाब"
                    },
                    activeActionBadge = finalBadgeTag
                )
            }
            val defaultMissingGuidance = if (resolvedNow.mode == com.example.ai.AiProviderMode.GEMINI_API) {
                com.example.ai.TapMindDirectAiFallback.missingGeminiNormalSetupGuidanceHindi()
            } else {
                com.example.ai.TapMindDirectAiFallback.missingSetupGuidanceHindi()
            }
            chatRepository.addNormalSystemMessage(
                text = if (info.connected) {
                    "⚡ Normal AI तैयार ($finalProviderTag • $modelShort)$searchTag। एक बार में पूरा जवाब मिलेगा!"
                } else {
                    info.fallbackNote.ifBlank { defaultMissingGuidance }
                },
                badge = if (info.connected) finalBadgeTag else "KEY NEEDED 🔑"
            )
            if (info.connected && canUseMic) {
                startNormalLiveVoiceLoop()
            }
        }
    }

    private fun startNormalLiveVoiceLoop() {
        if (normalLiveVoiceLoopJob?.isActive == true) return
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) return
        AgentRuntimeState.update { it.copy(isNormalLiveVoiceLoopActive = true) }

        normalLiveVoiceLoopJob = serviceScope.launch {
            // Temporarily pause wake-word recognizer while continuous Normal Mode voice loop owns the mic
            voiceController.stopHeyMindWakeWordAndReleaseMic(hardwareSettleDelayMs = 260L, temporaryPauseOnly = true)
            while (isActive && AgentRuntimeState.state.value.isNormalLiveWsConnected) {
                val st = AgentRuntimeState.state.value
                if (st.isNormalAiResponding || st.isSpeaking || st.isRecordingLecture || st.status == AgentRunStatus.RUNNING) {
                    delay(400L)
                    continue
                }
                val langTag = if (st.translatorMode == TranslatorDirection.EN_TO_HI) "en-IN" else "hi-IN"
                val spoken = voiceController.listenForUserVoiceReply(
                    timeoutMs = 14_000L,
                    languageTag = langTag,
                    updateAgentStatusToAsking = false
                )
                if (!isActive || !AgentRuntimeState.state.value.isNormalLiveWsConnected) break
                val cleanSpoken = spoken?.trim().orEmpty()
                if (handleLocalUtilityMatchIfAny(cleanSpoken)) {
                    delay(380L)
                } else if (TapMindVoiceController.isValidVoiceUtterance(cleanSpoken)) {
                    chatRepository.addNormalUserMessage("🎙️ $cleanSpoken")
                    handleNormalModeMessage(cleanSpoken, fromVoice = true)
                    normalAiJob?.join()
                    // Brief acoustic settle after AI finishes speaking before reopening mic automatically
                    delay(380L)
                } else {
                    delay(280L)
                }
            }
            AgentRuntimeState.update { it.copy(isNormalLiveVoiceLoopActive = false) }
        }
    }

    private fun disconnectNormalLiveWsSession() {
        normalLiveVoiceLoopJob?.cancel()
        normalLiveVoiceLoopJob = null
        normalAiJob?.cancel()
        normalAiJob = null
        voiceController.stopSpeaking()
        serviceScope.launch {
            normalLiveWsEngine.disconnect()
            AgentRuntimeState.update {
                it.copy(
                    isNormalLiveWsConnected = false,
                    isNormalLiveWsConnecting = false,
                    isNormalLiveVoiceLoopActive = false,
                    isNormalAiResponding = false,
                    normalLivePartialTranscript = "",
                    liveStatusLine = "Live Voice Disconnected • दोबारा चालू करने के लिए टैप करें",
                    activeActionBadge = "DISCONNECTED"
                )
            }
            chatRepository.addNormalSystemMessage(
                text = "🔴 Normal AI Voice सेशन बंद कर दिया गया है।",
                badge = "DISCONNECTED"
            )
            updateLiveNotificationAndHud(
                title = "TapMind Ready",
                body = "Session Disconnected",
                badge = "IDLE",
                isPaused = false,
                isRunning = false,
                showHud = false
            )
            restoreWakeWordStandbyIfEnabled(delayMs = 550L)
        }
    }

    /**
     * Connects ONE unified Task Mode Gemini 4 Live WebSocket session (Silent Tool-Only).
     */
    private fun connectTaskLiveWsSession(startVoiceLoop: Boolean) {
        if (!isTaskModeUnlocked()) {
            serviceScope.launch {
                val lockMsg = "🔒 Unverified Device — पहले Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) कनेक्ट करें।"
                chatRepository.addSystemMessage(lockMsg, badge = "LOCKED 🔒")
            }
            return
        }
        val canUseMic = startVoiceLoop && PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        val subModeNow = AgentRuntimeState.state.value.taskSubMode
        promoteToForeground(
            title = "TapMind Task • Gemini 4 Live ⚡",
            body = "Gemini 4 Live WebSocket कनेक्ट हो रहा है...",
            badge = "WS CONNECTING ⚡",
            isPaused = false,
            isRunning = true,
            showHud = false,
            includeMicrophone = canUseMic
        )

        serviceScope.launch {
            AgentRuntimeState.update {
                it.copy(
                    isTaskLiveWsConnecting = true,
                    liveStatusLine = "⚡ Gemini 4 Live WebSocket कनेक्ट हो रहा है...",
                    activeActionBadge = "GEMINI 4 LIVE ⚡"
                )
            }
            try {
                val endpoint = AiProviderConfigStore.resolveTaskGeminiEndpoint()
                val pipe = acquireOrReusePersistentTaskPipe(endpoint, forceLiveWebSocket = true)
                    ?: throw IllegalStateException(com.example.ai.GeminiTaskLiveWebSocketEngine.missingGeminiTaskKeyGuidanceHindi())
                val latencyMs = pipe.connect()
                val currentSubMode = TaskSubMode.EXECUTE_MODE
                AgentRuntimeState.setTaskSubMode(applicationContext, currentSubMode)
                pipe.setTaskSubMode(currentSubMode)
                val modelUsed = extractConnectedModelFromPipe(
                    pipe,
                    fallback = com.example.ai.AiProviderConfig.GEMINI_TASK_LIVE_MODEL
                )
                val modeTag = "Silent Execute ⚡"
                AgentRuntimeState.update {
                    it.copy(
                        isTaskLiveWsConnecting = false,
                        isTaskLiveWsConnected = true,
                        taskLiveWsModel = modelUsed,
                        taskLiveWsLatencyMs = latencyMs,
                        activeModel = "Gemini 4 Live ⚡",
                        liveStatusLine = "⚡ Gemini 4 Live (WS • ${latencyMs}ms) Ready — $modeTag",
                        activeActionBadge = "EXECUTE ⚡"
                    )
                }
                chatRepository.addSystemMessage(
                    text = "⚡ Task Mode Gemini 4 Live WebSocket कनेक्ट हो गया (${latencyMs}ms • $modeTag)।",
                    badge = "GEMINI 4 LIVE ⚡"
                )
                if (canUseMic) {
                    startTaskLiveVoiceLoop()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Log.e(TAG, "Task Live connect error: ${e.message}", e)
                AgentRuntimeState.update {
                    it.copy(
                        isTaskLiveWsConnecting = false,
                        isTaskLiveWsConnected = false,
                        liveStatusLine = "Task Live error: ${e.message?.take(90) ?: "Retry"}",
                        activeActionBadge = "RETRY"
                    )
                }
                chatRepository.addErrorMessage(
                    "Task Live Tunnel कनेक्ट नहीं हो सका: ${e.message?.take(140) ?: "Unknown error"}"
                )
            }
        }
    }

    private fun startTaskLiveVoiceLoop() {
        if (taskLiveVoiceLoopJob?.isActive == true) return
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) return
        AgentRuntimeState.update { it.copy(isTaskLiveVoiceLoopActive = true) }

        taskLiveVoiceLoopJob = serviceScope.launch {
            voiceController.stopHeyMindWakeWordAndReleaseMic(hardwareSettleDelayMs = 260L, temporaryPauseOnly = true)
            while (isActive && AgentRuntimeState.state.value.isTaskLiveWsConnected) {
                val st = AgentRuntimeState.state.value
                val isBusyNow = st.status == AgentRunStatus.RUNNING ||
                    st.status == AgentRunStatus.PLANNING ||
                    st.status == AgentRunStatus.ASKING_USER_VOICE ||
                    (st.status == AgentRunStatus.PAUSED && !st.isTaskCompletedPaused)
                if (isBusyNow || planJob?.isActive == true || st.isSpeaking || st.isRecordingLecture || st.isNormalAiResponding) {
                    delay(450L)
                    continue
                }
                val spoken = voiceController.listenForUserVoiceReply(
                    timeoutMs = 12_000L,
                    languageTag = "hi-IN",
                    updateAgentStatusToAsking = false
                )
                if (!isActive || !AgentRuntimeState.state.value.isTaskLiveWsConnected) break
                val cleanSpoken = spoken?.trim().orEmpty()
                if (handleLocalUtilityMatchIfAny(cleanSpoken)) {
                    delay(420L)
                } else if (com.example.band.TapMindUtilityEngine.isSwitchToNormalModeCommand(cleanSpoken)) {
                    chatRepository.addUserMessage("🎙️ $cleanSpoken")
                    switchTaskToNormalModeWithVoice(announceAloud = true)
                    break
                } else if (TapMindVoiceController.isValidVoiceUtterance(cleanSpoken)) {
                    chatRepository.addUserMessage("🎙️ $cleanSpoken")
                    clearUserHardKillGate()
                    AgentRuntimeState.setTaskSubMode(applicationContext, TaskSubMode.EXECUTE_MODE)
                    persistentTaskPipe?.setTaskSubMode(TaskSubMode.EXECUTE_MODE)
                    launchAgentTask(cleanSpoken, fromNotification = false)
                    delay(450L)
                } else {
                    delay(320L)
                }
            }
            AgentRuntimeState.update { it.copy(isTaskLiveVoiceLoopActive = false) }
        }
    }

    private fun disconnectTaskLiveWsSession() {
        taskLiveVoiceLoopJob?.cancel()
        taskLiveVoiceLoopJob = null
        voiceController.stopSpeaking()
        serviceScope.launch {
            closePersistentTaskPipe()
            AgentRuntimeState.update {
                it.copy(
                    isTaskLiveWsConnected = false,
                    isTaskLiveWsConnecting = false,
                    isTaskLiveVoiceLoopActive = false,
                    liveGoogleSearchStatus = "",
                    liveStatusLine = "Task Live Session Disconnected • दोबारा कनेक्ट करने के लिए टैप करें",
                    activeActionBadge = "DISCONNECTED"
                )
            }
            chatRepository.addSystemMessage(
                text = "🔴 Task Mode Live Tunnel यूज़र द्वारा डिस्कनेक्ट कर दिया गया है।",
                badge = "DISCONNECTED"
            )
            updateLiveNotificationAndHud(
                title = "TapMind Ready",
                body = "Task Live Session Disconnected",
                badge = "IDLE",
                isPaused = false,
                isRunning = false,
                showHud = false
            )
            restoreWakeWordStandbyIfEnabled(delayMs = 550L)
        }
    }

    private fun handleLocalUtilityMatchIfAny(
        userText: String,
        updateFloatingReply: Boolean = false
    ): Boolean {
        val match = TapMindUtilityEngine.matchLocalUtilityCommand(applicationContext, userText) ?: return false
        when (match) {
            is LocalUtilityMatch.TriggerSos -> {
                triggerEmergencySosInService()
                if (updateFloatingReply) {
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalAiResponding = false,
                            floatingReplyText = "🚨 Emergency SOS trigger kar diya gaya hai!",
                            floatingReplySeq = it.floatingReplySeq + 1L,
                            floatingStatusSummary = ""
                        )
                    }
                    refreshFloatingOrbOverlayState()
                }
            }
            is LocalUtilityMatch.OfflineReply -> {
                serviceScope.launch {
                    chatRepository.addNormalAiReplyMessage(match.displayText, badge = "OFFLINE UTILITY ⚡")
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalAiResponding = false,
                            liveStatusLine = match.spokenHindi,
                            activeActionBadge = "OFFLINE ⚡",
                            floatingReplyText = if (updateFloatingReply) match.displayText else it.floatingReplyText,
                            floatingReplySeq = if (updateFloatingReply) it.floatingReplySeq + 1L else it.floatingReplySeq,
                            floatingStatusSummary = if (updateFloatingReply) "" else it.floatingStatusSummary
                        )
                    }
                    if (updateFloatingReply) {
                        refreshFloatingOrbOverlayState()
                    }
                    voiceController.speakDevanagariAndWait(match.spokenHindi, flushQueue = true)
                }
            }
            is LocalUtilityMatch.StartTimer -> {
                startStudyTimer(match.durationSeconds, match.label)
                if (updateFloatingReply) {
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalAiResponding = false,
                            floatingReplyText = "⏱️ ${match.label} (${match.durationSeconds / 60} min) started!",
                            floatingReplySeq = it.floatingReplySeq + 1L,
                            floatingStatusSummary = ""
                        )
                    }
                    refreshFloatingOrbOverlayState()
                }
            }
            LocalUtilityMatch.CancelTimer -> {
                cancelStudyTimer(speakConfirmation = true)
                if (updateFloatingReply) {
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalAiResponding = false,
                            floatingReplyText = "⏱️ Timer cancelled.",
                            floatingReplySeq = it.floatingReplySeq + 1L,
                            floatingStatusSummary = ""
                        )
                    }
                    refreshFloatingOrbOverlayState()
                }
            }
            is LocalUtilityMatch.SwitchTranslator -> {
                AgentRuntimeState.setTranslatorMode(applicationContext, match.direction)
                serviceScope.launch {
                    val msg = when (match.direction) {
                        TranslatorDirection.OFF -> "लाइव ट्रांसलेटर मोड बंद कर दिया गया है।"
                        TranslatorDirection.HI_TO_EN -> "हिंदी से इंग्लिश लाइव ट्रांसलेटर चालू है। अब हिंदी में बोलिए।"
                        TranslatorDirection.EN_TO_HI -> "इंग्लिश से हिंदी लाइव ट्रांसलेटर चालू है। अब इंग्लिश में बोलिए।"
                    }
                    chatRepository.addNormalAiReplyMessage("🌐 $msg", badge = "TRANSLATOR 🌐")
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalAiResponding = false,
                            floatingReplyText = if (updateFloatingReply) "🌐 $msg" else it.floatingReplyText,
                            floatingReplySeq = if (updateFloatingReply) it.floatingReplySeq + 1L else it.floatingReplySeq,
                            floatingStatusSummary = if (updateFloatingReply) "" else it.floatingStatusSummary
                        )
                    }
                    if (updateFloatingReply) {
                        refreshFloatingOrbOverlayState()
                    }
                    voiceController.speakDevanagariAndWait(msg, flushQueue = true)
                }
            }
            LocalUtilityMatch.StartLectureRecording -> {
                startLectureRecordingInService(AgentRuntimeState.state.value.lectureMicSource)
                if (updateFloatingReply) {
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalAiResponding = false,
                            floatingReplyText = "🔴 Recording chalu ho gayi hai!",
                            floatingReplySeq = it.floatingReplySeq + 1L,
                            floatingStatusSummary = ""
                        )
                    }
                    refreshFloatingOrbOverlayState()
                }
            }
            LocalUtilityMatch.StopLectureRecording -> {
                stopLectureRecordingAndGeneratePdf()
                if (updateFloatingReply) {
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalAiResponding = false,
                            floatingReplyText = "⏹️ Recording band ho gayi — Short Notes PDF ban raha hai.",
                            floatingReplySeq = it.floatingReplySeq + 1L,
                            floatingStatusSummary = ""
                        )
                    }
                    refreshFloatingOrbOverlayState()
                }
            }
            LocalUtilityMatch.SwitchToTaskMode -> {
                switchNormalToTaskModeWithVoice(announceAloud = true)
            }
            LocalUtilityMatch.SwitchToNormalMode -> {
                switchTaskToNormalModeWithVoice(announceAloud = true, updateFloatingReply = updateFloatingReply)
            }
            LocalUtilityMatch.SwitchToPlanMode -> {
                switchToExecuteModeAndRunIfReady(announceViaVoice = false, updateFloatingReply = updateFloatingReply)
            }
            LocalUtilityMatch.SwitchToExecuteMode -> {
                switchToExecuteModeAndRunIfReady(announceViaVoice = false, updateFloatingReply = updateFloatingReply)
            }
            is LocalUtilityMatch.MusicControl -> {
                serviceScope.launch {
                    val statusMsg = executeMusicControlAction(
                        actionRaw = match.action,
                        queryRaw = match.query,
                        offlineOnly = match.offlineOnly
                    )
                    val cur = musicPlayer.uiState.value.currentTrack
                    val badge = if (cur?.isOfflineAvailable == true) "OFFLINE MUSIC 🎵" else "TAPMIND MUSIC 🎵"
                    chatRepository.addNormalAiReplyMessage("🎵 $statusMsg", badge = badge)
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalAiResponding = false,
                            liveStatusLine = "🎵 $statusMsg",
                            activeActionBadge = "MUSIC 🎵",
                            floatingReplyText = if (updateFloatingReply) "🎵 $statusMsg" else it.floatingReplyText,
                            floatingReplySeq = if (updateFloatingReply) it.floatingReplySeq + 1L else it.floatingReplySeq,
                            floatingStatusSummary = if (updateFloatingReply) "" else it.floatingStatusSummary
                        )
                    }
                    if (updateFloatingReply) {
                        refreshFloatingOrbOverlayState()
                    }
                    if (match.action != "play_music" && match.action != "resume_music") {
                        voiceController.speakDevanagariAndWait(statusMsg, flushQueue = true)
                    }
                }
            }
        }
        return true
    }

    private fun handleNormalModeMessage(
        userText: String,
        fromVoice: Boolean,
        showHudOverlay: Boolean = false,
        skipDispatchVoiceAck: Boolean = false
    ) {
        if (!isNormalModeUnlocked()) {
            serviceScope.launch {
                val lockMsg = "🔒 Unverified Device: पहले Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) कनेक्ट करें।"
                chatRepository.addNormalSystemMessage(text = lockMsg, badge = "UNVERIFIED 🔒")
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "🔒 Unverified Device — Connect Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})",
                        activeActionBadge = "UNVERIFIED 🔒",
                        lastBandAudioBlockedNotice = lockMsg
                    )
                }
            }
            return
        }

        // Exact named offline commands execute immediately (offline OR online) with 0 AI latency!
        if (handleLocalUtilityMatchIfAny(userText, updateFloatingReply = false)) {
            return
        }

        if (!TapMindUtilityEngine.isNetworkOnline(applicationContext)) {
            serviceScope.launch {
                val offlineMsg = "इंटरनेट अभी बंद है। ऑफलाइन मोड में आप मुझसे \"Time btao\", \"Date btao\", \"Battery status\", \"Enable emergency sos\", \"Recording on karo\", या स्टडी टाइमर बोल सकते हैं।"
                chatRepository.addNormalAiReplyMessage("📡 Offline Mode: $offlineMsg", badge = "OFFLINE 📡")
                AgentRuntimeState.update { it.copy(isNormalAiResponding = false) }
                voiceController.speakDevanagariAndWait(offlineMsg, flushQueue = true)
            }
            return
        }

        normalAiJob?.cancel()
        normalAiJob = serviceScope.launch {
            if (fromVoice && !skipDispatchVoiceAck) {
                voiceController.playToneAndSpeakNonBlocking(
                    tone = BandCueTone.SENT_CLICK_TONE,
                    devanagariText = "मैंने भेज दिया है, आपका काम चल रहा है।",
                    flushQueue = true
                )
            }
            AgentRuntimeState.update {
                it.copy(
                    isNormalAiResponding = true,
                    normalLivePartialTranscript = "",
                    liveStatusLine = "⚡ Live AI जवाब तैयार कर रहा है...",
                    activeActionBadge = "NORMAL LIVE ⚡"
                )
            }
            try {
                val translatorDir = AgentRuntimeState.state.value.translatorMode
                val result = normalLiveWsEngine.sendTurnAndAwaitReply(
                    userMessage = userText,
                    translatorDirection = translatorDir,
                    onPartialText = { partial ->
                        AgentRuntimeState.update {
                            it.copy(
                                normalLivePartialTranscript = partial,
                                isNormalLiveWsConnected = normalLiveWsEngine.isConnected || it.isNormalLiveWsConnected,
                                normalLiveWsModel = normalLiveWsEngine.connectedModel
                            )
                        }
                    }
                )
                val memoryTag = if (result.savedMemories.isNotEmpty()) {
                    "\n🧠 Memory Saved: ${result.savedMemories.joinToString(", ") { "${it.first} = ${it.second}" }}"
                } else ""
                chatRepository.addNormalAiReplyMessage(
                    text = "${result.displayText}$memoryTag",
                    badge = when {
                        translatorDir != TranslatorDirection.OFF -> "TRANSLATOR 🌐"
                        result.usedLiveSearch -> "LIVE SEARCH 🌐"
                        else -> "LIVE AI ⚡"
                    }
                )
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        isNormalLiveWsConnected = normalLiveWsEngine.isConnected || it.isNormalLiveWsConnected,
                        normalLiveWsModel = normalLiveWsEngine.connectedModel,
                        normalLiveWsLatencyMs = normalLiveWsEngine.connectLatencyMs,
                        normalLivePartialTranscript = "",
                        activeModel = result.modelUsed,
                        liveStatusLine = result.displayText.take(120),
                        activeActionBadge = "3.5 FLASH ⚡"
                    )
                }
                updateLiveNotificationAndHud(
                    title = "TapMind AI ⚡",
                    body = result.displayText.take(140),
                    badge = "3.5 FLASH ⚡",
                    isPaused = false,
                    isRunning = AgentRuntimeState.state.value.isNormalLiveVoiceLoopActive,
                    showHud = showHudOverlay
                )
                val hasAuthorizedBandOut = bandManager.findAuthorizedBluetoothOutputDevice() != null
                if (fromVoice && AgentRuntimeState.state.value.isNormalLiveVoiceLoopActive) {
                    voiceController.speakDevanagariAndWait(
                        devanagariText = result.spokenText,
                        flushQueue = true,
                        languageTag = result.spokenLanguageTag
                    )
                } else if (hasAuthorizedBandOut) {
                    voiceController.speakSmartBandTextNonBlocking(
                        text = result.spokenText,
                        languageTag = result.spokenLanguageTag,
                        flushQueue = true
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Normal AI turn error: ${e.message}", e)
                val errHindi = "अभी सर्वर से जुड़ने में दिक्कत आ रही है। कृपया दुबारा पूछें।"
                chatRepository.addNormalErrorMessage("Normal AI Error: ${e.message?.take(140) ?: "Unknown"}")
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        normalLivePartialTranscript = "",
                        liveStatusLine = errHindi,
                        activeActionBadge = "RETRY"
                    )
                }
                voiceController.speakDevanagariNonBlocking(errHindi, flushQueue = true)
            } finally {
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        normalLivePartialTranscript = ""
                    )
                }
                if (AgentRuntimeState.state.value.activationMode == BandActivationMode.WAKE_WORD &&
                    AgentRuntimeState.state.value.isHeyMindWakeWordEnabled &&
                    !AgentRuntimeState.state.value.isNormalLiveVoiceLoopActive
                ) {
                    restoreWakeWordStandbyIfEnabled(delayMs = 600L)
                }
            }
        }
    }

    private fun refreshFloatingOrbOverlayState(
        badgeOverride: String? = null,
        statusOverride: String? = null,
        listeningGlowOverride: Boolean? = null
    ) {
        val st = AgentRuntimeState.state.value
        val isTaskRunningNow = activeLoopSession != null &&
            executionJob?.isActive == true &&
            (st.status == AgentRunStatus.RUNNING || st.status == AgentRunStatus.PLANNING)
        val badge = badgeOverride ?: if (isTaskRunningNow) st.activeActionBadge else "IDLE"
        val detail = statusOverride ?: if (isTaskRunningNow) st.liveStatusLine else st.floatingStatusSummary
        val isPaused = !isTaskRunningNow && st.status == AgentRunStatus.PAUSED
        val glowNow = listeningGlowOverride ?: st.isFloatingListeningGlow

        updateLiveNotificationAndHud(
            title = if (isTaskRunningNow) "TapMind • Executing Task" else "TapMind • Floating AI",
            body = detail,
            badge = badge,
            isPaused = isPaused,
            isRunning = isTaskRunningNow || glowNow,
            isListeningMic = glowNow,
            showHud = true
        )
    }

    private fun enterFloatingSkydiveSession() {
        clearUserHardKillGate()
        isSkydiveContinuousVoiceArmed = false
        runCatching {
            TapMindAccessibilityService.instance.value?.allowHudAfterUserClose()
            serviceFallbackHudOverlay.allowShowAfterNewUserStart()
        }
        AgentRuntimeState.update {
            it.copy(
                isFloatingSkydiveActive = true,
                isFloatingListeningGlow = false,
                floatingReplyText = "",
                floatingStatusSummary = ""
            )
        }
        val st = AgentRuntimeState.state.value
        val hasActiveTask = activeLoopSession != null && st.isActiveOrPaused
        promoteToForeground(
            title = "TapMind Floating AI",
            body = if (hasActiveTask) st.liveStatusLine else "",
            badge = if (hasActiveTask) st.activeActionBadge else "IDLE",
            isPaused = st.status == AgentRunStatus.PAUSED,
            isRunning = hasActiveTask,
            showHud = true,
            includeMicrophone = PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        )
        refreshFloatingOrbOverlayState()
    }

    private fun triggerFloatingOrbTapInService(playBtStartCue: Boolean = true) {
        clearUserHardKillGate()
        runCatching {
            TapMindAccessibilityService.instance.value?.allowHudAfterUserClose()
            serviceFallbackHudOverlay.allowShowAfterNewUserStart()
        }
        AgentRuntimeState.update { it.copy(isFloatingSkydiveActive = true) }
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
            val hint = "🎙️ Mic permission chahiye — ya orb ko hold karke type karein!"
            AgentRuntimeState.update {
                it.copy(
                    floatingReplyText = hint,
                    floatingReplySeq = it.floatingReplySeq + 1L,
                    isFloatingListeningGlow = false
                )
            }
            refreshFloatingOrbOverlayState(badgeOverride = "IDLE", statusOverride = "")
            return
        }
        isSkydiveContinuousVoiceArmed = true
        captureFloatingVoiceCommandAndRoute(playBtStartCue = playBtStartCue)
    }

    private fun captureFloatingVoiceCommandAndRoute(playBtStartCue: Boolean = true) {
        floatingVoiceCaptureJob?.cancel()
        floatingVoiceCaptureJob = serviceScope.launch {
            val micReady = PermissionUtils.isMicrophonePermissionGranted(applicationContext)
            if (!micReady) {
                AgentRuntimeState.update {
                    it.copy(
                        isFloatingListeningGlow = false,
                        floatingReplyText = "🎙️ Mic permission chahiye — ya orb ko hold karke type karein!",
                        floatingReplySeq = it.floatingReplySeq + 1L
                    )
                }
                refreshFloatingOrbOverlayState()
                return@launch
            }
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val isPhoneUnlocked = km?.isKeyguardLocked != true
            val hadTaskRunning = activeLoopSession != null && executionJob?.isActive == true
            val listenBadge = if (hadTaskRunning) {
                AgentRuntimeState.state.value.activeActionBadge
            } else {
                "LISTENING 🎙️"
            }
            promoteToForeground(
                title = "TapMind • 🎙️ सुन रहा हूँ",
                body = "हाँ, मैं सुन रहा हूँ, बोलिए...",
                badge = listenBadge,
                isPaused = false,
                isRunning = true,
                showHud = isPhoneUnlocked,
                includeMicrophone = true
            )
            AgentRuntimeState.update {
                it.copy(
                    isFloatingSkydiveActive = true,
                    isFloatingListeningGlow = true
                )
            }
            if (isPhoneUnlocked) {
                refreshFloatingOrbOverlayState(
                    badgeOverride = "LISTENING 🎙️",
                    statusOverride = "बोलिए... (2.5s silence = send)",
                    listeningGlowOverride = true
                )
            }
            if (playBtStartCue) {
                // Play distinct BT chime + "हाँ, मैं सुन रहा हूँ, बोलिए" completely BEFORE opening phone mic!
                voiceController.playToneAndSpeakAndWait(
                    tone = BandCueTone.MIC_START_CHIME,
                    devanagariText = "हाँ, मैं सुन रहा हूँ, बोलिए।",
                    flushQueue = true
                )
            }

            val langTag = if (AgentRuntimeState.state.value.translatorMode == TranslatorDirection.EN_TO_HI) {
                "en-IN"
            } else {
                "hi-IN"
            }
            val spoken = voiceController.listenForUserVoiceReply(
                timeoutMs = 12_000L,
                languageTag = langTag,
                updateAgentStatusToAsking = false
            )
            AgentRuntimeState.update { it.copy(isFloatingListeningGlow = false) }
            if (isPhoneUnlocked) {
                refreshFloatingOrbOverlayState(listeningGlowOverride = false)
            }

            val clean = spoken?.trim().orEmpty()
            if (handleLocalUtilityMatchIfAny(clean, updateFloatingReply = true)) {
                return@launch
            } else if (clean.isNotBlank() && TapMindVoiceController.isValidVoiceUtterance(clean)) {
                handleFloatingSkydiveUserTurn(clean, fromVoice = true)
            } else {
                if (isSkydiveContinuousVoiceArmed && !isHardKilledByUser) {
                    restoreWakeWordStandbyIfEnabled(delayMs = 350L)
                }
            }
        }
    }

    private fun handleFloatingSkydiveUserTurn(
        userText: String,
        fromVoice: Boolean,
        skipDispatchVoiceAck: Boolean = false
    ) {
        if (!isBandUnlocked()) {
            val lockMsg = "🔒 Unverified Device — Connect Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})."
            AgentRuntimeState.update {
                it.copy(
                    floatingReplyText = lockMsg,
                    floatingReplySeq = it.floatingReplySeq + 1L,
                    isFloatingListeningGlow = false
                )
            }
            refreshFloatingOrbOverlayState()
            if (isSkydiveContinuousVoiceArmed && !isHardKilledByUser) {
                restoreWakeWordStandbyIfEnabled(delayMs = 400L)
            }
            return
        }

        if (handleLocalUtilityMatchIfAny(userText, updateFloatingReply = true)) {
            return
        }

        normalAiJob?.cancel()
        normalAiJob = serviceScope.launch {
            if (fromVoice && !skipDispatchVoiceAck) {
                voiceController.playToneAndSpeakNonBlocking(
                    tone = BandCueTone.SENT_CLICK_TONE,
                    devanagariText = "मैंने भेज दिया है, आपका काम चल रहा है।",
                    flushQueue = true
                )
            }
            AgentRuntimeState.update {
                it.copy(
                    isFloatingSkydiveActive = true,
                    isFloatingListeningGlow = false,
                    isNormalAiResponding = true,
                    floatingReplyText = "",
                    floatingStatusSummary = "AI Thinking..."
                )
            }
            refreshFloatingOrbOverlayState(
                badgeOverride = if (activeLoopSession != null && executionJob?.isActive == true) {
                    AgentRuntimeState.state.value.activeActionBadge
                } else {
                    "THINKING ⚡"
                },
                statusOverride = userText.take(30)
            )
            chatRepository.addNormalUserMessage(if (fromVoice) "🎙️ $userText" else userText)

            val directUtil = TapMindUtilityEngine.matchLocalUtilityCommand(applicationContext, userText)
            if (directUtil is LocalUtilityMatch.TriggerSos) {
                triggerEmergencySosInService()
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        floatingReplyText = "🚨 Emergency SOS trigger kar diya gaya hai!",
                        floatingReplySeq = it.floatingReplySeq + 1L,
                        floatingStatusSummary = ""
                    )
                }
                refreshFloatingOrbOverlayState()
                return@launch
            }

            if (!TapMindUtilityEngine.isNetworkOnline(applicationContext)) {
                val offlineReply = when (directUtil) {
                    is LocalUtilityMatch.OfflineReply -> directUtil.spokenHindi
                    is LocalUtilityMatch.StartTimer -> {
                        startStudyTimer(directUtil.durationSeconds, directUtil.label)
                        "⏱️ ${directUtil.label} set for ${directUtil.durationSeconds / 60} min."
                    }
                    LocalUtilityMatch.CancelTimer -> {
                        cancelStudyTimer(speakConfirmation = false)
                        "Timer cancelled."
                    }
                    else -> "📡 Internet offline hai — offline timer, battery, ya SOS commands use karein."
                }
                chatRepository.addNormalAiReplyMessage(offlineReply, badge = "OFFLINE ⚡")
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        floatingReplyText = offlineReply,
                        floatingReplySeq = it.floatingReplySeq + 1L,
                        floatingStatusSummary = ""
                    )
                }
                refreshFloatingOrbOverlayState()
                if (isSkydiveContinuousVoiceArmed && !isHardKilledByUser) {
                    restoreWakeWordStandbyIfEnabled(delayMs = 400L)
                }
                return@launch
            }

            try {
                val runningSess = activeLoopSession
                val runningTaskCtx = if (runningSess != null &&
                    executionJob?.isActive == true &&
                    AgentRuntimeState.state.value.status in setOf(
                        AgentRunStatus.PLANNING,
                        AgentRunStatus.RUNNING,
                        AgentRunStatus.PAUSED
                    )
                ) {
                    buildString {
                        appendLine("Goal: ${runningSess.activeUserCommand}")
                        appendLine("Status: ${AgentRuntimeState.state.value.status.name} (Step ${runningSess.stepNum})")
                        val checklist = formatChecklistProgressSummary(runningSess)
                        if (checklist.isNotBlank()) {
                            appendLine("Checklist:\n$checklist")
                        }
                    }
                } else {
                    ""
                }

                val translatorDir = AgentRuntimeState.state.value.translatorMode
                val result = normalLiveWsEngine.sendTurnAndAwaitReply(
                    userMessage = userText,
                    translatorDirection = translatorDir,
                    isFloatingOverlayTurn = true,
                    activeRunningTaskContext = runningTaskCtx
                )
                val cleanReply = result.displayText.trim()
                chatRepository.addNormalAiReplyMessage(
                    text = cleanReply,
                    badge = if (result.usedLiveSearch) "LIVE SEARCH 🌐" else "FLOATING AI ⚡"
                )
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        activeModel = result.modelUsed,
                        floatingReplyText = cleanReply,
                        floatingReplySeq = it.floatingReplySeq + 1L,
                        floatingStatusSummary = ""
                    )
                }
                refreshFloatingOrbOverlayState()
                val stateNowForTts = AgentRuntimeState.state.value
                val hasBtConnected = bandManager.findAuthorizedBluetoothOutputDevice() != null
                if (!stateNowForTts.isVoiceMuted &&
                    cleanReply.isNotBlank() &&
                    !isHardKilledByUser &&
                    (hasBtConnected || stateNowForTts.isFloatingTtsModeEnabled)
                ) {
                    if (isSkydiveContinuousVoiceArmed) {
                        voiceController.stopHeyMindWakeWordAndReleaseMic(
                            hardwareSettleDelayMs = 80L,
                            temporaryPauseOnly = true
                        )
                    }
                    // Route strictly via Bluetooth speaker ONLY (never flush mid-utterance ack/reply!)
                    voiceController.speakDevanagariAndWait(
                        devanagariText = result.spokenText.ifBlank { cleanReply },
                        flushQueue = false,
                        languageTag = result.spokenLanguageTag
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Floating Skydive AI turn failed: ${t.message}")
                val errReply = "Server se connect nahi ho paya (${t.message?.take(60) ?: "Retry"}). Dobara bolein ya type karein."
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        floatingReplyText = errReply,
                        floatingReplySeq = it.floatingReplySeq + 1L,
                        floatingStatusSummary = ""
                    )
                }
                refreshFloatingOrbOverlayState()
            } finally {
                if (isSkydiveContinuousVoiceArmed && !isHardKilledByUser) {
                    restoreWakeWordStandbyIfEnabled(delayMs = 900L)
                }
            }
        }
    }

    private fun enqueueFollowUpTaskIfBusy(instruction: String): Int {
        val clean = instruction.trim()
        if (clean.isBlank()) return 0
        val session = activeLoopSession ?: return 0
        if (executionJob?.isActive != true) return 0
        val stNow = AgentRuntimeState.state.value
        val statusNow = stNow.status
        if (statusNow !in setOf(AgentRunStatus.PLANNING, AgentRunStatus.RUNNING, AgentRunStatus.PAUSED)) {
            return 0
        }
        if (statusNow == AgentRunStatus.PAUSED && stNow.isTaskCompletedPaused) {
            return 0
        }
        queuedFollowUpTasks.offer(clean)
        val queuePosition = queuedFollowUpTasks.size
        val queueNotice = formatSequentialQueueBanner(queuePosition, clean)
        serviceScope.launch {
            chatRepository.addUserMessage(queueNotice)
        }
        // Never mutate session.activeUserCommand or wake/interrupt Task 1 mid-run!
        // Task 1 finishes completely first, then completeTaskWithSummary launches the queued task.
        if (statusNow == AgentRunStatus.PAUSED && !stNow.isTaskCompletedPaused) {
            resumeExecution()
        }
        return queuePosition
    }

    private fun triggerNormalModeVoiceTurn(showHudWhenUnlocked: Boolean = false) {
        val bandState = bandManager.refreshState()
        if (!isNormalModeUnlocked()) {
            serviceScope.launch {
                chatRepository.addNormalSystemMessage(
                    text = "🔒 Unverified Device — पहले Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) कनेक्ट करें।",
                    badge = "BAND LOCKED 🔒"
                )
            }
            return
        }
        normalAiJob?.cancel()
        normalAiJob = serviceScope.launch {
            val langTag = if (AgentRuntimeState.state.value.translatorMode == TranslatorDirection.EN_TO_HI) "en-IN" else "hi-IN"
            val listenPrompt = "हाँ, मैं सुन रहा हूँ, बोलिए।"
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = "🎙️ $listenPrompt",
                    activeActionBadge = "LISTENING 🎙️"
                )
            }
            if (showHudWhenUnlocked) {
                updateLiveNotificationAndHud(
                    title = "TapMind • 🎙️ सुन रहा हूँ",
                    body = listenPrompt,
                    badge = "LISTENING 🎙️",
                    isPaused = false,
                    isRunning = true,
                    isListeningMic = true,
                    showHud = true
                )
            }
            // Wait until BT chime + prompt FINISH completely before opening phone mic (prevents self-capture!)
            voiceController.playToneAndSpeakAndWait(
                tone = BandCueTone.MIC_START_CHIME,
                devanagariText = listenPrompt,
                flushQueue = true
            )
            val spoken = voiceController.listenForUserVoiceReply(
                timeoutMs = 10_500L,
                languageTag = langTag,
                updateAgentStatusToAsking = false
            )
            if (!spoken.isNullOrBlank()) {
                chatRepository.addNormalUserMessage("🎙️ $spoken")
                handleNormalModeMessage(spoken, fromVoice = true, showHudOverlay = showHudWhenUnlocked)
            } else {
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "आवाज़ सुनाई नहीं दी — Live Voice शुरू करें या दोबारा बोलें",
                        activeActionBadge = "LIVE READY ⚡"
                    )
                }
                restoreWakeWordStandbyIfEnabled(delayMs = 600L)
            }
        }
    }

    private fun startAlwaysOnLiveLoop() {
        if (alwaysOnLiveJob?.isActive == true) return
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) return
        promoteToForeground(
            title = "TapMind • Always-On Live 🎧",
            body = "बिना बटन और बिना वेक-वर्ड लगातार बातचीत चालू है",
            badge = "LIVE 🎧",
            isPaused = false,
            isRunning = true,
            showHud = false,
            includeMicrophone = true
        )
        alwaysOnLiveJob = serviceScope.launch {
            while (isActive && AgentRuntimeState.state.value.activationMode == BandActivationMode.ALWAYS_ON_LIVE) {
                val st = AgentRuntimeState.state.value
                if (st.isRecordingLecture || st.isNormalAiResponding || st.isSpeaking || st.status == AgentRunStatus.RUNNING) {
                    delay(700L)
                    continue
                }
                val unlocked = if (st.activeAppMode == TapMindAppMode.TASK_MODE) {
                    isTaskModeUnlocked()
                } else {
                    isNormalModeUnlocked()
                }
                if (!unlocked) {
                    delay(1500L)
                    continue
                }
                val langTag = if (st.translatorMode == TranslatorDirection.EN_TO_HI) "en-IN" else "hi-IN"
                val spoken = voiceController.listenForUserVoiceReply(
                    timeoutMs = 9_500L,
                    languageTag = langTag,
                    updateAgentStatusToAsking = false
                )
                if (!spoken.isNullOrBlank()) {
                    if (AgentRuntimeState.state.value.activeAppMode == TapMindAppMode.NORMAL_MODE) {
                        chatRepository.addNormalUserMessage("🎙️ $spoken")
                        handleNormalModeMessage(spoken, fromVoice = true)
                        normalAiJob?.join()
                    } else {
                        chatRepository.addUserMessage("🎙️ $spoken")
                        launchAgentTask(spoken, fromNotification = false)
                        delay(1500L)
                    }
                } else {
                    delay(450L)
                }
            }
        }
    }

    private fun stopAlwaysOnLiveLoop() {
        alwaysOnLiveJob?.cancel()
        alwaysOnLiveJob = null
    }

    private fun buildAlarmBackupPendingIntent(label: String): PendingIntent {
        val triggerIntent = Intent(applicationContext, NotificationActionReceiver::class.java).apply {
            action = ACTION_ALARM_TRIGGERED
            setPackage(packageName)
            putExtra(EXTRA_COMMAND, label)
        }
        return PendingIntent.getBroadcast(
            applicationContext,
            ALARM_BACKUP_REQUEST_CODE,
            triggerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelAlarmBackupSchedule() {
        runCatching {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.cancel(buildAlarmBackupPendingIntent(""))
        }
    }

    private fun startStudyTimer(durationSeconds: Int, label: String) {
        studyTimerJob?.cancel()
        stopAlarmRinging(speakConfirmation = false, addStopChatMessage = false)
        clearUserHardKillGate()
        acquireLongTaskWakeLock()

        val mins = durationSeconds / 60
        val secs = durationSeconds % 60
        val humanDur = when {
            mins > 0 && secs > 0 -> "$mins मिनट $secs सेकंड"
            mins > 0 -> "$mins मिनट"
            else -> "$secs सेकंड"
        }
        val targetElapsedMs = SystemClock.elapsedRealtime() + durationSeconds * 1000L

        promoteToForeground(
            title = "TapMind • ⏱️ $label ($humanDur)",
            body = "बैकग्राउंड में चल रहा है — पूरा होने पर अलार्म लगातार बजेगा।",
            badge = "TIMER ⏱️",
            isPaused = false,
            isRunning = true,
            showHud = false
        )

        runCatching {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val pi = buildAlarmBackupPendingIntent(label)
            am?.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, targetElapsedMs, pi)
        }

        AgentRuntimeState.update {
            it.copy(
                activeTimerLabel = label,
                activeTimerRemainingSec = durationSeconds,
                isAlarmRinging = false,
                ringingAlarmLabel = "",
                liveStatusLine = "⏱️ $label चालू ($humanDur)"
            )
        }
        serviceScope.launch {
            chatRepository.addNormalAiReplyMessage(
                text = "⏱️ $label सेट हो गया है ($humanDur)। पूरा होने पर Alarm Clock की तरह लगातार बजेगा जब तक आप Stop न दबाएँ।",
                badge = "TIMER ⏱️"
            )
            voiceController.speakDevanagariNonBlocking("$humanDur का $label शुरू हो गया है।", flushQueue = true)
        }
        studyTimerJob = serviceScope.launch {
            while (isActive) {
                val remainingMs = targetElapsedMs - SystemClock.elapsedRealtime()
                if (remainingMs <= 0L) break
                val remainingSec = ((remainingMs + 999L) / 1000L).toInt().coerceAtLeast(1)
                AgentRuntimeState.update { it.copy(activeTimerRemainingSec = remainingSec) }
                delay(minOf(500L, remainingMs))
            }
            if (isActive) {
                triggerAlarmRinging(label)
            }
        }
    }

    private fun triggerAlarmRinging(label: String) {
        val cleanLabel = label.trim().ifBlank { "TapMind Alarm" }
        synchronized(alarmLock) {
            if (isAlarmAudioPlaying && AgentRuntimeState.state.value.isAlarmRinging) {
                return
            }
            isAlarmAudioPlaying = true
        }

        studyTimerJob?.cancel()
        studyTimerJob = null
        cancelAlarmBackupSchedule()
        clearUserHardKillGate()
        acquireLongTaskWakeLock()
        voiceController.stopSpeaking()

        // Ensure alarm stream isn't muted at 0 so user always hears the ringing alarm like Clock app
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                val cur = am.getStreamVolume(AudioManager.STREAM_ALARM)
                if (cur <= 0) {
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                    if (max > 0) {
                        am.setStreamVolume(AudioManager.STREAM_ALARM, (max * 0.8f).toInt().coerceAtLeast(1), 0)
                    }
                }
            }
        }

        startContinuousAlarmAudioAndVibration()

        val alertHindi = "अलार्म बज रहा है! $cleanLabel पूरा हो गया है — Stop दबाएँ।"
        AgentRuntimeState.update {
            it.copy(
                activeTimerLabel = "",
                activeTimerRemainingSec = 0,
                isAlarmRinging = true,
                ringingAlarmLabel = cleanLabel,
                liveStatusLine = "⏰ $cleanLabel बज रहा है! Stop दबाएँ",
                activeActionBadge = "ALARM 🔔"
            )
        }

        serviceScope.launch {
            runCatching {
                chatRepository.addNormalAiReplyMessage(
                    text = "⏰ $alertHindi",
                    badge = "ALARM RINGING 🔔"
                )
            }
        }

        postPersistentAlarmRingingNotification(cleanLabel)
    }

    private fun startContinuousAlarmAudioAndVibration() {
        stopAlarmAudioAndVibrationOnly()
        val alarmAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        var startedPlayer = false
        val candidateUris = listOfNotNull(
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) }.getOrNull(),
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) }.getOrNull(),
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) }.getOrNull()
        ).distinct()

        for (uri in candidateUris) {
            val player = MediaPlayer()
            val ok = runCatching {
                player.setAudioAttributes(alarmAttrs)
                player.setDataSource(applicationContext, uri)
                player.isLooping = true
                player.setVolume(1.0f, 1.0f)
                player.prepare()
                player.start()
                alarmMediaPlayer = player
                true
            }.getOrElse {
                runCatching { player.release() }
                false
            }
            if (ok) {
                startedPlayer = true
                break
            }
        }

        if (!startedPlayer) {
            alarmToneFallbackJob = serviceScope.launch(Dispatchers.Default) {
                val toneGen = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 100) }.getOrNull()
                try {
                    while (isActive && isAlarmAudioPlaying) {
                        runCatching { toneGen?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 650) }
                        delay(900L)
                    }
                } finally {
                    runCatching { toneGen?.stopTone() }
                    runCatching { toneGen?.release() }
                }
            }
        }

        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                val pattern = longArrayOf(0L, 700L, 450L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val vibAttrs = VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_ALARM)
                        .build()
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0), vibAttrs)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0), alarmAttrs)
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(pattern, 0)
                }
            }
        }
    }

    private fun stopAlarmAudioAndVibrationOnly() {
        alarmToneFallbackJob?.cancel()
        alarmToneFallbackJob = null
        runCatching {
            alarmMediaPlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.reset()
                mp.release()
            }
        }
        alarmMediaPlayer = null
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.cancel()
        }
    }

    private fun postPersistentAlarmRingingNotification(label: String) {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            303,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAlarmIntent = Intent(this, NotificationActionReceiver::class.java).apply {
            action = ACTION_STOP_ALARM
            setPackage(packageName)
        }
        val stopAlarmPendingIntent = PendingIntent.getBroadcast(
            this,
            304,
            stopAlarmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmNotification = NotificationCompat.Builder(this, ALARM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tapmind)
            .setContentTitle("⏰ $label • Alarm Ringing!")
            .setContentText("बज रहा है — बंद करने के लिए Stop Alarm दबाएँ")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("⏰ $label पूरा हो गया है और लगातार बज रहा है। बंद करने के लिए नीचे Stop Alarm दबाएँ।")
                    .setBigContentTitle("⏰ $label • Alarm Ringing!")
            )
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                android.R.drawable.ic_lock_idle_alarm,
                "🔕 Stop Alarm",
                stopAlarmPendingIntent
            )
            .build()

        promoteToForeground(
            title = "TapMind • ⏰ $label",
            body = "अलार्म बज रहा है...",
            badge = "ALARM 🔔",
            isPaused = false,
            isRunning = true,
            showHud = false
        )
        runCatching { notificationManager.notify(ALARM_NOTIFICATION_ID, alarmNotification) }
    }

    private fun stopAlarmRinging(speakConfirmation: Boolean = true, addStopChatMessage: Boolean = true) {
        synchronized(alarmLock) {
            isAlarmAudioPlaying = false
        }
        studyTimerJob?.cancel()
        studyTimerJob = null
        cancelAlarmBackupSchedule()
        stopAlarmAudioAndVibrationOnly()
        runCatching { notificationManager.cancel(ALARM_NOTIFICATION_ID) }

        val prev = AgentRuntimeState.state.value
        val wasRinging = prev.isAlarmRinging
        AgentRuntimeState.update {
            it.copy(
                activeTimerLabel = "",
                activeTimerRemainingSec = 0,
                isAlarmRinging = false,
                ringingAlarmLabel = "",
                liveStatusLine = if (wasRinging) "🔕 Alarm stopped." else it.liveStatusLine,
                activeActionBadge = if (wasRinging) "IDLE" else it.activeActionBadge
            )
        }
        if (!prev.isActiveOrPaused && !prev.isRecordingLecture) {
            releaseLongTaskWakeLock()
            if (prev.isHeyMindWakeWordEnabled && prev.activationMode == BandActivationMode.WAKE_WORD) {
                restoreWakeWordStandbyIfEnabled(delayMs = 450L)
            } else {
                demoteForegroundSafely()
            }
        }
        if (wasRinging && addStopChatMessage) {
            serviceScope.launch {
                val msg = "🔕 अलार्म बंद कर दिया गया है।"
                chatRepository.addNormalAiReplyMessage(msg, badge = "ALARM STOPPED")
                if (speakConfirmation) {
                    voiceController.speakDevanagariNonBlocking(msg, flushQueue = true)
                }
            }
        }
    }

    private fun cancelStudyTimer(speakConfirmation: Boolean) {
        val wasRinging = AgentRuntimeState.state.value.isAlarmRinging
        if (wasRinging) {
            stopAlarmRinging(speakConfirmation = speakConfirmation, addStopChatMessage = true)
            return
        }
        studyTimerJob?.cancel()
        studyTimerJob = null
        cancelAlarmBackupSchedule()
        stopAlarmAudioAndVibrationOnly()
        synchronized(alarmLock) { isAlarmAudioPlaying = false }
        AgentRuntimeState.update {
            it.copy(
                activeTimerLabel = "",
                activeTimerRemainingSec = 0,
                isAlarmRinging = false,
                ringingAlarmLabel = ""
            )
        }
        if (speakConfirmation) {
            serviceScope.launch {
                val msg = "स्टडी टाइमर / अलार्म रद्द कर दिया गया है।"
                chatRepository.addNormalAiReplyMessage("⏱️ $msg", badge = "TIMER OFF")
                voiceController.speakDevanagariNonBlocking(msg, flushQueue = true)
            }
        }
    }

    private fun triggerEmergencySosInService(skipLeadingTone: Boolean = false) {
        if (!isBandUnlocked()) return
        serviceScope.launch {
            if (!skipLeadingTone) {
                voiceController.playBandToneNonBlocking(BandCueTone.SOS_ALERT_CHIME, flushQueue = true)
            }
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = "📍 Live Exact GPS लोकेशन लॉक हो रही है...",
                    activeActionBadge = "SOS GPS 📡"
                )
            }
            val result = TapMindUtilityEngine.dispatchEmergencySosSuspend(applicationContext)
            if (result.guardianPhone.isNotBlank()) {
                postEmergencySosActionNotification(result)
            }
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = result.spokenHindi,
                    activeActionBadge = "SOS 🚨",
                    lastBandHubFeedback = result.displaySummary
                )
            }
            voiceController.speakDevanagariAndWait(result.spokenHindi, flushQueue = !skipLeadingTone)
        }
    }

    private fun runOfflineUtilitySummaryInService(skipLeadingTone: Boolean = false) {
        if (!isBandUnlocked()) return
        serviceScope.launch {
            if (!skipLeadingTone) {
                voiceController.playBandToneNonBlocking(BandCueTone.STATUS_INFO_CHIME, flushQueue = true)
            }
            val report = TapMindUtilityEngine.buildOfflineStatusReport(applicationContext)
            val onlineLabel = if (TapMindUtilityEngine.isNetworkOnline(applicationContext)) "Online 🌐" else "Offline 📴"
            val fullSummary = "${report.displayText}\n📶 नेटवर्क: $onlineLabel"
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = "⚡ Offline Utility Checked",
                    lastBandHubFeedback = fullSummary
                )
            }
            chatRepository.addNormalAiReplyMessage(fullSummary, badge = "OFFLINE UTILITY ⚡")
            voiceController.speakDevanagariAndWait(report.spokenHindi, flushQueue = !skipLeadingTone)
        }
    }

    private fun startLectureRecordingInService(source: LectureMicSource) {
        if (lectureRecorder.isRecording) return
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
            serviceScope.launch {
                val msg = "Class/Meeting रिकॉर्ड करने के लिए Microphone permission Allow करें।"
                AgentRuntimeState.update { it.copy(liveStatusLine = msg, activeActionBadge = "MIC NEEDED 🎙️") }
                chatRepository.addErrorMessage(msg)
            }
            return
        }
        serviceScope.launch {
            // Stop ALL active voice loops & SpeechRecognizers SYNCHRONOUSLY before claiming hardware mic!
            normalLiveVoiceLoopJob?.cancel()
            normalLiveVoiceLoopJob = null
            taskLiveVoiceLoopJob?.cancel()
            taskLiveVoiceLoopJob = null
            alwaysOnLiveJob?.cancel()
            alwaysOnLiveJob = null
            voiceController.stopSpeaking()
            AgentRuntimeState.update {
                it.copy(
                    isNormalLiveVoiceLoopActive = false,
                    isTaskLiveVoiceLoopActive = false,
                    liveStatusLine = "🎙️ माइक तैयार हो रहा है...",
                    activeActionBadge = "MIC INIT 🎙️"
                )
            }
            voiceController.stopHeyMindWakeWordAndReleaseMic(hardwareSettleDelayMs = 420L, temporaryPauseOnly = true)

            acquireLongTaskWakeLock()
            promoteToForeground(
                title = "TapMind • 🔴 Lecture Recording चालू",
                body = "बैकग्राउंड में क्लास/मीटिंग रिकॉर्ड हो रही है — रोकने पर ऑटो Short Notes PDF बनेगा",
                badge = "REC 🔴",
                isPaused = false,
                isRunning = true,
                showHud = false,
                includeMicrophone = true
            )
            val result = withContext(Dispatchers.IO) {
                lectureRecorder.startRecordingWithDiagnostics(source)
            }
            if (!result.started) {
                releaseLongTaskWakeLock()
                val errText = result.errorMessage.ifBlank {
                    "ऑडियो रिकॉर्डिंग शुरू नहीं हो सकी। कृपया माइक अनुमति जाँचें।"
                }
                AgentRuntimeState.update {
                    it.copy(
                        isRecordingLecture = false,
                        lectureRecordingSeconds = 0,
                        liveStatusLine = errText,
                        activeActionBadge = "MIC ERROR"
                    )
                }
                chatRepository.addErrorMessage(errText)
                syncActivationModeEngine()
                return@launch
            }
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = "🔴 Lecture Recording चालू है — बोलिए या क्लास रिकॉर्ड होने दें",
                    activeActionBadge = "REC 🔴"
                )
            }
            lectureTickerJob?.cancel()
            lectureTickerJob = serviceScope.launch {
                while (isActive && lectureRecorder.isRecording) {
                    val sec = lectureRecorder.getElapsedSeconds()
                    AgentRuntimeState.update { it.copy(lectureRecordingSeconds = sec) }
                    delay(1000L)
                }
            }
        }
    }

    private fun launchMainAppToForeground() {
        runCatching {
            val intent = Intent(applicationContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            applicationContext.startActivity(intent)
        }
    }

    private fun switchNormalToTaskModeWithVoice(announceAloud: Boolean = true) {
        normalLiveVoiceLoopJob?.cancel()
        normalLiveVoiceLoopJob = null
        normalAiJob?.cancel()
        normalAiJob = null
        AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.TASK_MODE)
        AgentRuntimeState.setTaskSubMode(applicationContext, TaskSubMode.EXECUTE_MODE)
        persistentTaskPipe?.setTaskSubMode(TaskSubMode.EXECUTE_MODE)
        AgentRuntimeState.requestUiNavigation(AppNavigationTarget.TASK_AGENT)
        serviceScope.launch {
            runCatching { normalLiveWsEngine.disconnect() }
            val confirmHindi = "टास्क मोड में स्विच हो गया है।"
            AgentRuntimeState.update {
                it.copy(
                    isNormalAiResponding = false,
                    isNormalLiveWsConnected = false,
                    isNormalLiveWsConnecting = false,
                    isNormalLiveVoiceLoopActive = false,
                    normalLivePartialTranscript = "",
                    liveStatusLine = "🔄 $confirmHindi",
                    activeActionBadge = "TASK MODE 🔄"
                )
            }
            chatRepository.addNormalAiReplyMessage("🔄 $confirmHindi", badge = "TASK MODE 🔄")
            if (announceAloud && !isExecuteModeSilentNow()) {
                voiceController.speakDevanagariAndWait(confirmHindi, flushQueue = true)
            }
        }
    }

    private fun switchTaskToNormalModeWithVoice(
        announceAloud: Boolean = true,
        updateFloatingReply: Boolean = false
    ) {
        AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.NORMAL_MODE)
        AgentRuntimeState.requestUiNavigation(AppNavigationTarget.NORMAL_AI)
        val confirmHindi = "नॉर्मल मोड में स्विच हो गया है।"
        AgentRuntimeState.update {
            it.copy(
                liveStatusLine = "💬 $confirmHindi",
                activeActionBadge = "NORMAL MODE 💬",
                floatingReplyText = if (updateFloatingReply) confirmHindi else it.floatingReplyText,
                floatingReplySeq = if (updateFloatingReply) it.floatingReplySeq + 1L else it.floatingReplySeq
            )
        }
        if (updateFloatingReply) refreshFloatingOrbOverlayState()
        serviceScope.launch {
            chatRepository.addNormalAiReplyMessage("💬 $confirmHindi", badge = "NORMAL MODE")
            if (announceAloud) {
                voiceController.speakDevanagariAndWait(confirmHindi, flushQueue = true)
            }
        }
    }

    private fun switchToPlanMode(
        @Suppress("UNUSED_PARAMETER") announceAloud: Boolean = false,
        updateFloatingReply: Boolean = false
    ) {
        // Plan Mode removed: Task Mode now runs strictly in Gemini 4 Live Execute Mode.
        switchToExecuteModeAndRunIfReady(
            announceViaVoice = false,
            updateFloatingReply = updateFloatingReply
        )
    }

    private fun switchToExecuteModeAndRunIfReady(
        @Suppress("UNUSED_PARAMETER") announceViaVoice: Boolean = false,
        updateFloatingReply: Boolean = false
    ) {
        if (!isTaskModeUnlocked()) {
            serviceScope.launch {
                chatRepository.addSystemMessage(
                    text = "🔒 Execute Mode के लिए पहले Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) कनेक्ट करें।",
                    badge = "LOCKED 🔒"
                )
            }
            return
        }
        voiceController.stopSpeaking()
        AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.TASK_MODE)
        AgentRuntimeState.setTaskSubMode(applicationContext, TaskSubMode.EXECUTE_MODE)
        persistentTaskPipe?.setTaskSubMode(TaskSubMode.EXECUTE_MODE)
        AgentRuntimeState.update {
            it.copy(
                liveStatusLine = "⚡ Execute Mode Active — 100% Silent Autonomous Tool Execution",
                activeActionBadge = "EXECUTE ⚡",
                floatingReplyText = if (updateFloatingReply) "⚡ Execute Mode चालू — अब काम शुरू हो रहा है।" else it.floatingReplyText,
                floatingReplySeq = if (updateFloatingReply) it.floatingReplySeq + 1L else it.floatingReplySeq
            )
        }
        if (updateFloatingReply) refreshFloatingOrbOverlayState()

        val stNow = AgentRuntimeState.state.value
        if (executionJob?.isActive != true) {
            if (stNow.taskPlanItems.any { it.status == TaskPlanStatus.PENDING }) {
                startPlannedExecutionBatch()
            } else {
                val polledBatch = queuedPlanBatches.poll()
                AgentRuntimeState.setQueuedPlanBatchesCount(queuedPlanBatches.size)
                if (polledBatch != null && polledBatch.second.isNotEmpty()) {
                    AgentRuntimeState.setTaskPlanItems(polledBatch.first, polledBatch.second)
                    startPlannedExecutionBatch()
                }
            }
        }
    }

    private fun buildFullSavedPlanPromptForExecute(
        items: List<TaskPlanHeadingItem>,
        activeIndex: Int,
        overview: String
    ): String {
        val activeTask = items.getOrNull(activeIndex) ?: return ""
        return buildString {
            appendLine("FULL_SAVED_PLAN (${items.size} tasks${if (overview.isNotBlank()) " • $overview" else ""}):")
            items.forEachIndexed { idx, item ->
                val stateTag = when {
                    idx == activeIndex -> "ACTIVE_NOW"
                    item.status == TaskPlanStatus.COMPLETED -> "COMPLETED"
                    item.status == TaskPlanStatus.FAILED -> "FAILED"
                    else -> "PENDING"
                }
                appendLine("${idx + 1}. [$stateTag] ${item.heading}")
                val promptLine = item.detailedPrompt.trim()
                if (promptLine.isNotBlank() && !promptLine.equals(item.heading.trim(), ignoreCase = true)) {
                    appendLine("   Details: ${promptLine.take(220)}")
                }
                if (item.subTasks.isNotEmpty()) {
                    item.subTasks.forEachIndexed { sIdx, sub ->
                        val tick = if (sub.isCompleted) "✓" else "○"
                        appendLine("   ${idx + 1}.${sIdx + 1} [$tick] ${sub.title}")
                    }
                }
            }
            appendLine()
            appendLine("APP_LAUNCH_PRIORITY: Always call OPEN_APP with the exact package name FIRST for instant launch (never waste steps hunting/clicking app icons first). Use UI icon click ONLY if direct package launch fails!")
            appendLine("DYNAMIC_ADAPTATION: If any planned step is wrong, missing, or blocked on the live screen, you MAY dynamically adapt/add/remove milestones (`addMilestones`, `removeMilestoneIndices`, `updatedMilestones`, `planChangeReason`) to achieve the user's real goal cleanly.")
            append("START_NOW: Execute Task #${activeIndex + 1} ('${activeTask.heading}') strictly step-by-step from top to bottom. Only mark a step verified when visibly confirmed on screen (never tick on mere scrolling).")
        }.trim()
    }

    private fun buildLiveExecTruthHeader(): String {
        val st = AgentRuntimeState.state.value
        val sess = activeLoopSession
        val isActuallyRunning = executionJob?.isActive == true &&
            sess != null &&
            (st.status == AgentRunStatus.RUNNING || st.status == AgentRunStatus.PLANNING)
        val completedCount = st.taskPlanItems.count { it.status == TaskPlanStatus.COMPLETED }
        val failedCount = st.taskPlanItems.count { it.status == TaskPlanStatus.FAILED }
        val pendingCount = st.taskPlanItems.count { it.status == TaskPlanStatus.PENDING }
        return if (isActuallyRunning) {
            "RUNNING | activeTask='${sess?.activeUserCommand?.take(70)}' | step=${sess?.stepNum ?: st.currentStep} | milestones=${sess?.completedMilestones?.size ?: 0}/${sess?.milestones?.size ?: 0} | planProgress=done:$completedCount,failed:$failedCount,pending:$pendingCount"
        } else {
            val errPart = if (st.lastTaskError.isNotBlank()) " | lastError='${st.lastTaskError.take(140)}'" else ""
            "NOT_RUNNING | status=${st.status} | completedPaused=${st.isTaskCompletedPaused} | planProgress=done:$completedCount,failed:$failedCount,pending:$pendingCount$errPart (NEVER tell the user a task is currently running!)"
        }
    }

    private fun buildDetailedSystemStateReportForPlanMode(): String {
        val st = AgentRuntimeState.state.value
        val perms = PermissionUtils.checkAllPermissions(applicationContext)
        val band = bandManager.refreshState()
        val cfg = AiProviderConfigStore.current()
        val syncNotes = AgentRuntimeState.getPlanExecuteSyncNotesFormatted(maxNotes = 8)
        val errMem = TapMindErrorMemoryStore.formatMemorySummaryForAi(applicationContext)
        val sess = activeLoopSession
        val actuallyRunning = executionJob?.isActive == true &&
            sess != null &&
            (st.status == AgentRunStatus.RUNNING || st.status == AgentRunStatus.PLANNING)
        val missingPerms = perms.missingPermissionIds.sorted()
        val missingDirectPerms = perms.missingDirectApiPermissionIds.sorted()
        return buildString {
            appendLine("=== TASK_STATE ===")
            appendLine("LIVE_EXEC_TRUTH: ${buildLiveExecTruthHeader()}")
            appendLine("EXEC_RUNNING_NOW=$actuallyRunning")
            if (st.lastTaskError.isNotBlank()) appendLine("lastTaskError=${st.lastTaskError}")
            appendLine("appMode=${st.activeAppMode}, taskSubMode=${st.taskSubMode}, status=${st.status}, badge=${st.activeActionBadge}")
            appendLine("activeGoal=${st.activeGoal.ifBlank { "none" }}")
            appendLine("step=${st.currentStep}/${st.maxSteps}, taskCompletedPaused=${st.isTaskCompletedPaused}, queuedPlanBatches=${st.queuedPlanBatchesCount}")
            appendLine("liveStatusLine=${st.liveStatusLine}")
            if (sess != null && actuallyRunning) {
                appendLine("activeLoop: step=${sess.stepNum}, milestones=${sess.completedMilestones.size}/${sess.milestones.size}, strikes=${sess.errorOrStuckStrikeCount}, lastConfirmed=${sess.lastStepConfirmedSuccess}, lastCheck=${sess.lastStepVerificationSummary.take(120)}")
            }
            if (st.taskPlanItems.isNotEmpty()) {
                appendLine("PLAN_CARD (${st.taskPlanOverview.ifBlank { "Saved Plan" }}):")
                st.taskPlanItems.forEachIndexed { idx, item ->
                    val subSummary = item.subTasks.joinToString("; ") { "${if (it.isCompleted) "✓" else "○"}${it.title}" }
                    appendLine("  ${idx + 1}. [${item.status.name}] ${item.heading}${if (subSummary.isNotBlank()) " | Sub: $subSummary" else ""}")
                }
            } else {
                appendLine("PLAN_CARD: empty")
            }
            appendLine("=== ERRORS_AND_SYNC ===")
            if (st.lastTaskError.isNotBlank()) appendLine("lastTaskError=${st.lastTaskError}")
            if (st.lastBandAudioBlockedNotice.isNotBlank()) appendLine("bandNotice=${st.lastBandAudioBlockedNotice}")
            if (st.lastBandHubFeedback.isNotBlank()) appendLine("bandFeedback=${st.lastBandHubFeedback}")
            if (syncNotes.isNotBlank()) appendLine(syncNotes)
            if (errMem.isNotBlank()) appendLine(errMem)
            if (syncNotes.isBlank() && errMem.isBlank() && st.lastBandAudioBlockedNotice.isBlank() && st.lastTaskError.isBlank()) {
                appendLine("no recorded errors")
            }
            appendLine("=== SWITCHES_AND_SETTINGS ===")
            appendLine("voiceMuted=${st.isVoiceMuted}, wakeWord=${st.isHeyMindWakeWordEnabled}, floatingTts=${st.isFloatingTtsModeEnabled}, demoMax=${st.isDemoMaxStreamingEnabled}, screenHighlighter=${st.isScreenHighlighterEnabled}")
            appendLine("activationMode=${st.activationMode}, translatorMode=${st.translatorMode}, lectureMic=${st.lectureMicSource}, recording=${st.isRecordingLecture} (${st.lectureRecordingSeconds}s), timerRemaining=${st.activeTimerRemainingSec}s")
            appendLine("offlineSpeech=${st.offlineSpeechStatus} (${st.offlineSpeechActiveLang}), taskWsConnected=${st.isTaskLiveWsConnected}, normalWsConnected=${st.isNormalLiveWsConnected}")
            appendLine("bandConnected=${band.isAuthorizedBandConnected}, unlockedForBand=${band.isAppUnlockedForBand}")
            appendLine("permissions=${perms.grantedRequiredPermissionsCount}/${perms.totalRequiredPermissionsCount}, missing=${if (missingPerms.isEmpty()) "none" else missingPerms.joinToString()}, missingDirectApi=${if (missingDirectPerms.isEmpty()) "none" else missingDirectPerms.joinToString()}")
            appendLine("aiProvider: normal=${cfg.mode} (${cfg.shortBadgeLabel()}), planProvider=${cfg.planModeProviderType} (${cfg.planBadgeLabel()})")
        }.trim().take(4200)
    }

    private fun startPlannedExecutionBatch() {
        val stNow = AgentRuntimeState.state.value
        val items = stNow.taskPlanItems
        if (items.isEmpty()) return
        val startIdx = items.indexOfFirst { it.status == TaskPlanStatus.PENDING }.takeIf { it >= 0 } ?: 0
        activePlanExecutionItems = items
        activePlanExecutionIdx = startIdx
        AgentRuntimeState.setLastTaskError("")
        AgentRuntimeState.setTaskSubMode(applicationContext, TaskSubMode.EXECUTE_MODE)
        persistentTaskPipe?.setTaskSubMode(TaskSubMode.EXECUTE_MODE)
        AgentRuntimeState.markTaskPlanItemRunning(startIdx)
        voiceController.stopSpeaking()
        val firstTask = items[startIdx]
        val execStartNote = "Execute Mode started ALL ${items.size} tasks (active #${startIdx + 1}: ${firstTask.heading})"
        AgentRuntimeState.appendPlanExecuteSyncNote(execStartNote)
        com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory(execStartNote)
        if (!isExecuteModeSilentNow()) {
            speakTaskStatusOnSpeaker(
                devanagariText = "एक्जीक्यूट मोड शुरू हो गया है। कुल ${items.size} टास्क हैं, अभी पहला टास्क शुरू कर रहा हूँ: ${firstTask.heading}",
                flushQueue = true
            )
        }
        val fullPlanCommand = buildFullSavedPlanPromptForExecute(
            items = items,
            activeIndex = startIdx,
            overview = stNow.taskPlanOverview
        ).ifBlank { firstTask.detailedPrompt.ifBlank { firstTask.heading } }
        launchAgentTask(
            initialUserCommand = fullPlanCommand,
            fromNotification = false,
            isPlannedBatchStep = true
        )
    }

    private fun handlePlanModeUserTurn(userText: String, fromVoice: Boolean) {
        val clean = userText.trim()
        if (clean.isBlank()) return
        if (!isTaskModeUnlocked()) {
            serviceScope.launch {
                chatRepository.addSystemMessage(
                    text = "🔒 Plan Mode के लिए पहले Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) कनेक्ट करें।",
                    badge = "LOCKED 🔒"
                )
            }
            return
        }
        if (handleLocalUtilityMatchIfAny(clean)) return
        if (com.example.band.TapMindUtilityEngine.isSwitchToNormalModeCommand(clean)) {
            switchTaskToNormalModeWithVoice(announceAloud = fromVoice)
            return
        }
        if (com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                rawText = clean,
                hasSavedPlan = AgentRuntimeState.state.value.taskPlanItems.isNotEmpty()
            )
        ) {
            AgentRuntimeState.appendPlanExecuteSyncNote("User explicitly approved switching to Execute Mode.")
            com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory(
                "User explicitly approved switching to Execute Mode."
            )
            switchToExecuteModeAndRunIfReady(announceViaVoice = false)
            return
        }

        planJob?.cancel()
        planJob = serviceScope.launch {
            AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.TASK_MODE)
            AgentRuntimeState.setTaskSubMode(applicationContext, TaskSubMode.PLAN_MODE)
            val currentCfg = AiProviderConfigStore.current()
            val useCustomBaseUrl = currentCfg.planModeProviderType == com.example.ai.PlanModeProviderType.CUSTOM_BASE_URL
            val planEndpoint = if (useCustomBaseUrl) {
                AiProviderConfigStore.resolvePlanCustomBaseUrlEndpoint(currentCfg)
            } else {
                AiProviderConfigStore.resolvePlanGeminiEndpoint()
            }
            val planCachedModels = if (useCustomBaseUrl) {
                currentCfg.planCustomBaseUrlProfile.cachedFetchedModels
            } else {
                currentCfg.geminiPlanProfile.cachedFetchedModels
            }
            val modelDisplay = if (useCustomBaseUrl) {
                planEndpoint.selectedModel.ifBlank { "My Base URL" }
            } else {
                planEndpoint.selectedModel.ifBlank { "Auto Flash" }
            }
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = "🧠 Plan Mode ($modelDisplay • Pure TEXT): सोच रहा है...",
                    activeActionBadge = "PLANNING 🧠"
                )
            }
            try {
                val stNow = AgentRuntimeState.state.value
                val currentPlanSummary = stNow.taskPlanItems.mapIndexed { idx, item ->
                    "${idx + 1}. [${item.status.name}] ${item.heading}"
                }.joinToString("\n")
                val liveExecTruth = buildLiveExecTruthHeader()
                val syncNotes = AgentRuntimeState.getPlanExecuteSyncNotesFormatted(maxNotes = 4)
                val planPrompt = buildString {
                    appendLine("LIVE_EXEC_TRUTH: $liveExecTruth")
                    if (currentPlanSummary.isNotBlank()) appendLine("SAVED_PLAN:\n$currentPlanSummary")
                    if (syncNotes.isNotBlank()) appendLine("SYNC_NOTES:\n$syncNotes")
                    append("USER: $clean")
                }.trim()

                val planSkillExecutor: suspend (String, kotlinx.serialization.json.JsonObject) -> String = { fnName, kArgs ->
                    when (fnName.lowercase()) {
                        "check_installed_apps" -> {
                            val q = (kArgs["query"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
                            AppLauncherHelper.queryInstalledApps(applicationContext, q)
                        }
                        "inspect_app" -> {
                            val target = (kArgs["appNameOrPackage"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
                            AppLauncherHelper.getDeepAppXRayInfo(applicationContext, listOf(target))
                        }
                        com.example.ai.TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH -> {
                            val q = (kArgs["query"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
                            com.example.ai.TapMindLiveGoogleSearchEngine.searchLiveGoogle(q).toToolPayloadText()
                        }
                        "get_detailed_system_state" -> {
                            buildDetailedSystemStateReportForPlanMode()
                        }
                        else -> "Skill '$fnName' executed."
                    }
                }
                val planSkillStatus: (String, String) -> Unit = { badge, detail ->
                    AgentRuntimeState.update {
                        it.copy(
                            activeActionBadge = badge,
                            liveStatusLine = detail.take(120)
                        )
                    }
                }

                var turn = if (useCustomBaseUrl) {
                    com.example.ai.GeminiTaskLiveWebSocketEngine.executePlanCustomBaseUrlTurnViaRest(
                        baseUrl = planEndpoint.baseUrl,
                        apiKeys = planEndpoint.apiKeys,
                        selectedKeyIndex = planEndpoint.selectedKeyIndex,
                        preferredModel = planEndpoint.selectedModel,
                        cachedModels = planCachedModels,
                        userMessage = clean,
                        planPrompt = planPrompt,
                        onActiveKeyRotated = { rotatedIdx ->
                            AiProviderConfigStore.updatePlanCustomModelsCacheSafely(
                                context = applicationContext,
                                fetchedModels = planCachedModels,
                                baseUrl = planEndpoint.baseUrl,
                                activeKeyIndex = rotatedIdx
                            )
                        },
                        onModelAutoSelected = { chosen, liveList ->
                            AiProviderConfigStore.updatePlanCustomModelsCacheSafely(
                                context = applicationContext,
                                fetchedModels = liveList,
                                baseUrl = planEndpoint.baseUrl,
                                preferredSelectedModelIfBlank = chosen
                            )
                        },
                        onSkillStatus = planSkillStatus,
                        skillExecutor = planSkillExecutor
                    )
                } else {
                    com.example.ai.GeminiTaskLiveWebSocketEngine.executePlanFlashTurnViaRest(
                        apiKeys = planEndpoint.apiKeys,
                        selectedKeyIndex = planEndpoint.selectedKeyIndex,
                        preferredModel = planEndpoint.selectedModel,
                        cachedModels = planCachedModels,
                        userMessage = clean,
                        planPrompt = planPrompt,
                        onActiveKeyRotated = { rotatedIdx ->
                            AiProviderConfigStore.updateProfileCacheAndSave(
                                context = applicationContext,
                                targetMode = com.example.ai.AiProviderMode.GEMINI_PLAN_MODE,
                                selectedKeyIndex = rotatedIdx
                            )
                        },
                        onModelAutoSelected = { chosen, rankedList ->
                            AiProviderConfigStore.updateFetchedModelsCacheSafely(
                                context = applicationContext,
                                targetMode = com.example.ai.AiProviderMode.GEMINI_PLAN_MODE,
                                fetchedModels = rankedList,
                                preferredSelectedModelIfBlank = chosen
                            )
                        },
                        onSkillStatus = planSkillStatus,
                        skillExecutor = planSkillExecutor
                    )
                }

                // Hard-lock anti-refusal guard: if Planner still emitted a refusal phrase instead of calling save_task_plan, retry once firmly!
                val lowerReplyCheck = turn.chatReplyHindi.lowercase()
                val looksLikePlanRefusal = !turn.isPlanSaved &&
                    !turn.switchToExecuteModeRequested &&
                    !turn.switchToNormalModeRequested &&
                    (lowerReplyCheck.contains("नहीं कर सकता") ||
                        lowerReplyCheck.contains("nahi kar sakta") ||
                        lowerReplyCheck.contains("cannot execute") ||
                        lowerReplyCheck.contains("can't execute") ||
                        lowerReplyCheck.contains("cannot perform") ||
                        lowerReplyCheck.contains("unable to perform") ||
                        (lowerReplyCheck.contains("प्लान मोड में") && lowerReplyCheck.contains("नहीं")) ||
                        (lowerReplyCheck.contains("plan mode") && lowerReplyCheck.contains("cannot")))
                if (looksLikePlanRefusal) {
                    val retryPrompt = "$planPrompt\n\n[HARD_LOCK_CORRECTION]: Do NOT refuse or say you cannot do this task in Plan Mode! Your ONLY job is to plan this request immediately via `save_task_plan(planOperation='replace', overviewHindi, tasks, replyHindi, readyToExecuteNow=false)` and ask 1 short add/edit/execute question."
                    turn = runCatching {
                        if (useCustomBaseUrl) {
                            com.example.ai.GeminiTaskLiveWebSocketEngine.executePlanCustomBaseUrlTurnViaRest(
                                baseUrl = planEndpoint.baseUrl,
                                apiKeys = planEndpoint.apiKeys,
                                selectedKeyIndex = planEndpoint.selectedKeyIndex,
                                preferredModel = planEndpoint.selectedModel,
                                cachedModels = planCachedModels,
                                userMessage = clean,
                                planPrompt = retryPrompt,
                                onSkillStatus = planSkillStatus,
                                skillExecutor = planSkillExecutor
                            )
                        } else {
                            com.example.ai.GeminiTaskLiveWebSocketEngine.executePlanFlashTurnViaRest(
                                apiKeys = planEndpoint.apiKeys,
                                selectedKeyIndex = planEndpoint.selectedKeyIndex,
                                preferredModel = planEndpoint.selectedModel,
                                cachedModels = planCachedModels,
                                userMessage = clean,
                                planPrompt = retryPrompt,
                                onSkillStatus = planSkillStatus,
                                skillExecutor = planSkillExecutor
                            )
                        }
                    }.getOrDefault(turn)
                }

                val textAudioTag = "TEXT • 0B AUDIO"
                if (turn.isPlanSaved) {
                    val bgRunning = executionJob?.isActive == true &&
                        activeLoopSession != null &&
                        (AgentRuntimeState.state.value.status == AgentRunStatus.RUNNING ||
                            AgentRuntimeState.state.value.status == AgentRunStatus.PLANNING)
                    when (turn.planOperation) {
                        "clear" -> {
                            queuedPlanBatches.clear()
                            AgentRuntimeState.setQueuedPlanBatchesCount(0)
                            AgentRuntimeState.clearTaskPlanItems()
                            activePlanExecutionItems = emptyList()
                            activePlanExecutionIdx = -1
                            if (bgRunning) {
                                executionJob?.cancel()
                                activeLoopSession?.liveVideoStreamJob?.cancel()
                                closePipeIfEphemeral(activeLoopSession?.livePipe)
                                activeLoopSession = null
                                releaseLongTaskWakeLock()
                                AgentRuntimeState.resetToIdle("🗑️ प्लान हटा दिया गया है।")
                            }
                            AgentRuntimeState.appendPlanExecuteSyncNote("Plan Mode CLEARED the task plan card.")
                            com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory("Plan Mode CLEARED the task plan card.")
                        }
                        "append" -> if (turn.plannedTasks.isNotEmpty()) {
                            val combined = AgentRuntimeState.appendTaskPlanItems(
                                overviewIfBlank = turn.planOverviewHindi,
                                extraItems = turn.plannedTasks
                            )
                            if (bgRunning) {
                                activePlanExecutionItems = combined
                                val liveMsg = "LIVE_PLAN_UPDATE (ADDED ${turn.plannedTasks.size} task(s)):\n" +
                                    buildFullSavedPlanPromptForExecute(
                                        items = combined,
                                        activeIndex = activePlanExecutionIdx.coerceIn(0, (combined.size - 1).coerceAtLeast(0)),
                                        overview = AgentRuntimeState.state.value.taskPlanOverview
                                    )
                                activeLoopSession?.pendingMidTaskUpdates?.offer(liveMsg)
                                activeLoopSession?.midTaskWakeRequested = true
                            }
                            val note = "Plan Mode ADDED ${turn.plannedTasks.size} task(s) (total=${combined.size})."
                            AgentRuntimeState.appendPlanExecuteSyncNote(note)
                            com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory(note)
                        }
                        else -> if (turn.plannedTasks.isNotEmpty()) {
                            AgentRuntimeState.setTaskPlanItems(
                                overview = turn.planOverviewHindi,
                                items = turn.plannedTasks
                            )
                            if (bgRunning) {
                                activePlanExecutionItems = turn.plannedTasks
                                val nextIdx = activePlanExecutionIdx.coerceIn(0, (turn.plannedTasks.size - 1).coerceAtLeast(0))
                                activePlanExecutionIdx = nextIdx
                                AgentRuntimeState.markTaskPlanItemRunning(nextIdx)
                                val liveMsg = "LIVE_PLAN_UPDATE (EDITED/REPLACED plan to ${turn.plannedTasks.size} task(s)):\n" +
                                    buildFullSavedPlanPromptForExecute(
                                        items = turn.plannedTasks,
                                        activeIndex = nextIdx,
                                        overview = turn.planOverviewHindi
                                    )
                                activeLoopSession?.pendingMidTaskUpdates?.offer(liveMsg)
                                activeLoopSession?.midTaskWakeRequested = true
                            }
                            val note = "Plan Mode saved/edited ${turn.plannedTasks.size} task(s): ${turn.plannedTasks.joinToString { it.heading }.take(120)}"
                            AgentRuntimeState.appendPlanExecuteSyncNote(note)
                            com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory(note)
                        }
                    }
                }

                val hasExplicitPermission = com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                    rawText = clean,
                    hasSavedPlan = stNow.taskPlanItems.isNotEmpty()
                )
                val allowSwitchNow = !turn.isPlanSaved &&
                    turn.switchToExecuteModeRequested &&
                    hasExplicitPermission

                val baseReplyText = turn.chatReplyHindi.ifBlank {
                    "जी, मैंने आपका निर्देश समझ लिया है।"
                }
                val finalReplyText = when {
                    turn.switchToExecuteModeRequested && !hasExplicitPermission -> {
                        "📋 बिना आपकी परमिशन के Execute Mode में स्विच नहीं किया है।\n\nक्या मैं अब Execute Mode में स्विच होऊँ, या इसमें कुछ और बदलाव/काम जोड़ना है?"
                    }
                    else -> baseReplyText
                }

                chatRepository.addSystemMessage(
                    text = "🧠 $finalReplyText",
                    badge = if (turn.isPlanSaved) {
                        "PLAN SAVED 📋 • $textAudioTag • ${turn.roundTripMs}ms"
                    } else {
                        "PLAN 🧠 • $textAudioTag • ${turn.roundTripMs}ms"
                    }
                )
                AgentRuntimeState.update {
                    it.copy(
                        activeModel = turn.modelUsed.ifBlank { it.activeModel },
                        liveStatusLine = finalReplyText.take(120),
                        activeActionBadge = if (turn.isPlanSaved) "PLAN READY 📋" else "PLAN MODE 🧠"
                    )
                }

                if (fromVoice && !AgentRuntimeState.state.value.isVoiceMuted) {
                    speakTaskStatusOnSpeaker(finalReplyText, flushQueue = true)
                }

                when {
                    turn.switchToNormalModeRequested -> {
                        withContext(Dispatchers.Main) {
                            switchTaskToNormalModeWithVoice(announceAloud = false)
                        }
                    }
                    allowSwitchNow -> {
                        withContext(Dispatchers.Main) {
                            switchToExecuteModeAndRunIfReady(announceViaVoice = false)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val errMsg = "Plan Mode error: ${t.message?.take(140) ?: "Unknown"}"
                Log.w(TAG, errMsg, t)
                AgentRuntimeState.appendPlanExecuteSyncNote("Plan Mode error: ${t.message?.take(80)}")
                chatRepository.addErrorMessage(errMsg)
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = errMsg,
                        activeActionBadge = "PLAN RETRY"
                    )
                }
            }
        }
    }

    private fun postMissingDirectApiPermissionNotification(
        missingPermissionId: String,
        message: String
    ) {
        val targetIntent = when (missingPermissionId.lowercase()) {
            "write_settings" -> PermissionUtils.buildWriteSettingsIntent(applicationContext)
            "dnd_policy" -> PermissionUtils.buildDndPolicySettingsIntent(applicationContext)
            else -> Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        val pi = PendingIntent.getActivity(
            this,
            PERMISSION_NEEDED_NOTIFICATION_ID,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = when (missingPermissionId.lowercase()) {
            "write_settings" -> "🛡️ TapMind • Modify Settings Permission Chahiye"
            "dnd_policy" -> "🛡️ TapMind • Do Not Disturb Access Chahiye"
            else -> "🛡️ TapMind • Permission Needed"
        }
        val notif = NotificationCompat.Builder(this, TASK_COMPLETE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tapmind)
            .setContentTitle(title)
            .setContentText(message.ifBlank { "Tap karke permission allow karein" })
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching {
            notificationManager.notify(PERMISSION_NEEDED_NOTIFICATION_ID, notif)
        }
    }

    private suspend fun handleNormalAppControlCall(
        categoryRaw: String,
        actionRaw: String,
        params: org.json.JSONObject
    ): String {
        val category = categoryRaw.trim().lowercase()
        val action = actionRaw.trim().lowercase()
        val query = params.optString("query").trim()

        fun okJson(message: String, extra: (org.json.JSONObject.() -> Unit)? = null): String {
            return org.json.JSONObject().apply {
                put("status", "ok")
                put("category", category)
                put("action", action)
                put("message", message)
                extra?.invoke(this)
            }.toString()
        }

        fun errJson(message: String, extra: (org.json.JSONObject.() -> Unit)? = null): String {
            return org.json.JSONObject().apply {
                put("status", "error")
                put("category", category)
                put("action", action)
                put("message", message)
                extra?.invoke(this)
            }.toString()
        }

        return when (action) {
            // ===== RECORDING =====
            "start_recording", "start_lecture_recording" -> {
                if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
                    AgentRuntimeState.requestUiNavigation(AppNavigationTarget.NOTES_PDF)
                    launchMainAppToForeground()
                    return errJson("Microphone permission allow nahi hai. Notes PDF tab khol diya hai — wahan mic permission allow karein.")
                }
                if (lectureRecorder.isRecording) {
                    return okJson("Lecture recording pehle se chal rahi hai (${AgentRuntimeState.state.value.lectureRecordingSeconds}s).")
                }
                withContext(Dispatchers.Main) {
                    startLectureRecordingInService(AgentRuntimeState.state.value.lectureMicSource)
                }
                okJson("Lecture recording start ho gayi hai (${AgentRuntimeState.state.value.lectureMicSource.label}).")
            }

            "stop_recording_make_pdf", "stop_lecture_recording" -> {
                if (!lectureRecorder.isRecording) {
                    return errJson("Abhi koi active lecture recording nahi chal rahi hai.")
                }
                withContext(Dispatchers.Main) {
                    stopLectureRecordingAndGeneratePdf()
                }
                okJson("Recording band kar di gayi hai aur Smart Notes PDF generation shuru ho gaya hai.")
            }

            "get_recording_status" -> {
                val st = AgentRuntimeState.state.value
                okJson("Recording status fetched") {
                    put("isRecording", st.isRecordingLecture)
                    put("elapsedSeconds", st.lectureRecordingSeconds)
                    put("isGeneratingPdf", st.isProcessingLecturePdf)
                    put("micSource", st.lectureMicSource.name)
                }
            }

            "set_lecture_mic" -> {
                val rawMic = params.optString("mic_source").ifBlank { query }.trim().uppercase()
                val source = if (rawMic.contains("BAND")) LectureMicSource.BAND_MIC else LectureMicSource.PHONE_MIC
                AgentRuntimeState.setLectureMicSource(applicationContext, source)
                okJson("Lecture microphone set to ${source.label}.")
            }

            // ===== NOTES PDF =====
            "list_notes_pdfs" -> {
                val notes = chatRepository.getAllLectureNotesList()
                val arr = org.json.JSONArray()
                notes.forEach { n ->
                    arr.put(
                        org.json.JSONObject()
                            .put("id", n.id)
                            .put("title", n.title)
                            .put("subject", n.subject)
                            .put("durationSeconds", n.durationSeconds)
                            .put("pdfExists", java.io.File(n.pdfFilePath).exists())
                    )
                }
                okJson("Found ${notes.size} saved Notes PDFs.") {
                    put("count", notes.size)
                    put("notes", arr)
                }
            }

            "open_note_pdf" -> {
                val note = chatRepository.findLectureNoteByQuery(query)
                    ?: return errJson("Notes PDF library me '$query' naam ka koi PDF nahi mila.")
                val intent = NotesPdfGenerator.buildOpenPdfIntent(applicationContext, note.pdfFilePath)
                    ?: return errJson("PDF file storage par missing hai: ${note.title}")
                val opened = runCatching { applicationContext.startActivity(intent); true }.getOrDefault(false)
                if (opened) {
                    okJson("Notes PDF '${note.title}' open kar diya gaya hai.")
                } else {
                    errJson("Device par PDF viewer app launch nahi ho saka.")
                }
            }

            "share_note_pdf" -> {
                val note = chatRepository.findLectureNoteByQuery(query)
                    ?: return errJson("Notes PDF library me '$query' naam ka koi PDF nahi mila.")
                val intent = NotesPdfGenerator.buildSharePdfIntent(applicationContext, note.pdfFilePath, note.title)
                    ?: return errJson("PDF file storage par missing hai: ${note.title}")
                val launched = runCatching { applicationContext.startActivity(intent); true }.getOrDefault(false)
                if (launched) {
                    okJson("Notes PDF '${note.title}' ke liye Share sheet khol di gayi hai.")
                } else {
                    errJson("PDF share chooser open nahi ho saka.")
                }
            }

            "delete_note_pdf" -> {
                val note = chatRepository.findLectureNoteByQuery(query)
                    ?: return errJson("Delete karne ke liye '$query' naam ka koi Notes PDF nahi mila.")
                chatRepository.deleteLectureNote(note.id)
                okJson("Notes PDF '${note.title}' successfully delete kar diya gaya hai.")
            }

            "read_note_aloud" -> {
                val note = chatRepository.findLectureNoteByQuery(query)
                    ?: return errJson("'$query' naam ka koi Notes PDF nahi mila.")
                okJson("Fetched note summary for reading aloud.") {
                    put("title", note.title)
                    put("subject", note.subject)
                    put("spokenSummaryHindi", note.spokenSummaryHindi)
                    put("preview", note.summaryMarkdown.take(1500))
                }
            }

            // ===== EMERGENCY SOS =====
            "list_sos_contacts" -> {
                val contacts = TapMindUtilityEngine.getSosContacts(applicationContext)
                val arr = org.json.JSONArray()
                contacts.forEachIndexed { index, c ->
                    arr.put(
                        org.json.JSONObject()
                            .put("name", c.name)
                            .put("phone", c.phone)
                            .put("isPrimary", index == 0)
                    )
                }
                okJson("Found ${contacts.size} SOS contacts.") {
                    put("count", contacts.size)
                    put("contacts", arr)
                }
            }

            "save_sos_contact" -> {
                val name = params.optString("name").trim().ifBlank { "Guardian" }
                val phone = params.optString("phone").trim().ifBlank { query }
                val outcome = TapMindUtilityEngine.saveSosContact(applicationContext, name, phone)
                when (outcome.status) {
                    com.example.band.SosSaveStatus.SAVED ->
                        okJson("SOS contact saved: ${outcome.targetContact?.name} (${outcome.targetContact?.phone}). Total: ${outcome.contacts.size}.")
                    com.example.band.SosSaveStatus.ALREADY_SAVED ->
                        okJson("${outcome.targetContact?.name} (${outcome.targetContact?.phone}) pehle se SOS list me saved hai.")
                    com.example.band.SosSaveStatus.INVALID ->
                        errJson("Valid phone number dijiye jise SOS contact me save karna hai.")
                }
            }

            "delete_sos_contact" -> {
                val targetQuery = query.ifBlank { params.optString("phone").ifBlank { params.optString("name") } }.trim()
                if (targetQuery.isBlank()) {
                    return errJson("Kis SOS contact ka naam ya number delete/unsave karna hai, wo batayein.")
                }
                val (removed, remaining) = TapMindUtilityEngine.removeSosContactByQuery(applicationContext, targetQuery)
                if (removed == null) {
                    errJson("SOS list me '$targetQuery' se match karta koi contact nahi mila.")
                } else {
                    okJson("SOS contact removed/unsaved: ${removed.name} (${removed.phone}). Remaining: ${remaining.size}.")
                }
            }

            "set_primary_sos_contact" -> {
                val targetQuery = query.ifBlank { params.optString("phone").ifBlank { params.optString("name") } }.trim()
                if (targetQuery.isBlank()) {
                    return errJson("Kis SOS contact ko primary banana hai?")
                }
                val (promoted, _) = TapMindUtilityEngine.setPrimarySosContactByQuery(applicationContext, targetQuery)
                if (promoted == null) {
                    errJson("SOS list me '$targetQuery' nahi mila.")
                } else {
                    okJson("Primary SOS contact set: ${promoted.name} (${promoted.phone}).")
                }
            }

            "trigger_sos" -> {
                val rawChannel = params.optString("channel").trim().uppercase()
                val channel = if (rawChannel.contains("WHATSAPP")) {
                    com.example.band.SosChannel.WHATSAPP
                } else {
                    com.example.band.SosChannel.SMS
                }
                val matched = query.takeIf { it.isNotBlank() }?.let {
                    TapMindUtilityEngine.findSosContactByQuery(applicationContext, it)
                }
                val res = TapMindUtilityEngine.dispatchEmergencySosSuspend(
                    context = applicationContext,
                    targetPhoneOverride = matched?.phone,
                    channel = channel
                )
                if (res.guardianPhone.isNotBlank()) {
                    postEmergencySosActionNotification(res)
                }
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = res.spokenHindi,
                        activeActionBadge = "SOS 🚨",
                        lastBandHubFeedback = res.displaySummary
                    )
                }
                if (res.guardianPhone.isBlank()) {
                    errJson(res.displaySummary)
                } else {
                    okJson(res.displaySummary) {
                        put("guardianPhone", res.guardianPhone)
                        put("channel", channel.name)
                        put("launchedComposer", res.launchedSmsComposer)
                    }
                }
            }

            // ===== DOCUMENT VAULT =====
            "list_documents" -> {
                AgentRuntimeState.ensureVaultLoaded(applicationContext)
                val docs = AgentRuntimeState.state.value.savedDocuments.values.toList()
                val arr = org.json.JSONArray()
                docs.forEach { d ->
                    arr.put(
                        org.json.JSONObject()
                            .put("key", d.key)
                            .put("label", d.labelHindi)
                            .put("fileName", d.displayName)
                            .put("mimeType", d.mimeType)
                    )
                }
                okJson("Document Vault has ${docs.size} saved document(s).") {
                    put("count", docs.size)
                    put("documents", arr)
                }
            }

            "save_text_document" -> {
                val docKey = params.optString("key").ifBlank { params.optString("label").ifBlank { query } }.trim()
                val docLabel = params.optString("label").ifBlank { docKey.ifBlank { "TapMind Note" } }.trim()
                val content = params.optString("content").trim()
                val ext = params.optString("extension").ifBlank { "txt" }.trim()
                if (content.isBlank()) {
                    return errJson("Text document save karne ke liye 'content' khali hai. Agar phone se photo/PDF file upload karni hai to `pick_document_from_phone` call karein.")
                }
                val saved = AgentRuntimeState.saveTextDocumentToVault(
                    context = applicationContext,
                    key = docKey,
                    labelHindi = docLabel,
                    content = content,
                    extension = ext
                ) ?: return errJson("Document save karne me truti aayi.")
                okJson("Document permanently saved: ${saved.labelHindi} (${saved.displayName}) [key=${saved.key}].")
            }

            "pick_document_from_phone" -> {
                val docKey = params.optString("key").ifBlank { params.optString("label").ifBlank { query } }
                    .ifBlank { "custom_doc_${System.currentTimeMillis() % 10000}" }
                val docLabel = params.optString("label").ifBlank { params.optString("key").ifBlank { query } }
                    .ifBlank { "Saved Document" }
                AgentRuntimeState.requestDocumentPickFromPhone(docKey, docLabel)
                launchMainAppToForeground()
                okJson("Phone ka real Document Picker khol diya gaya hai ('$docLabel') — user ab file/photo/PDF choose kar sakte hain aur wo permanent Vault me save ho jayegi.")
            }

            "open_document" -> {
                val targetQ = query.ifBlank { params.optString("key").ifBlank { params.optString("label") } }.trim()
                if (targetQ.isBlank()) return errJson("Kaun sa document open karna hai? Document list dekh kar naam batayein.")
                val (ok, msg) = AgentRuntimeState.openSavedDocumentExternally(applicationContext, targetQ)
                if (ok) okJson(msg) else errJson(msg)
            }

            "release_or_share_document" -> {
                val targetQ = query.ifBlank { params.optString("key").ifBlank { params.optString("label") } }.trim()
                if (targetQ.isBlank()) return errJson("Kaun sa document release/export ya share karna hai?")
                val (ok, msg) = AgentRuntimeState.releaseOrShareSavedDocument(applicationContext, targetQ)
                if (ok) okJson(msg) else errJson(msg)
            }

            "delete_document" -> {
                val targetQ = query.ifBlank { params.optString("key").ifBlank { params.optString("label") } }.trim()
                if (targetQ.isBlank()) return errJson("Kaun sa document delete/unsave karna hai?")
                val matched = AgentRuntimeState.findDocumentByQuery(applicationContext, targetQ)
                    ?: return errJson("Document Vault me '$targetQ' naam ka koi document nahi mila.")
                AgentRuntimeState.removeDocumentFromVault(applicationContext, matched.key)
                okJson("Document '${matched.labelHindi}' (${matched.displayName}) Vault se remove/unsave kar diya gaya hai.")
            }

            // ===== SMART BAND / BLUETOOTH =====
            "band_status", "list_paired_bands" -> {
                val st = bandManager.refreshState()
                val arr = org.json.JSONArray()
                st.pairedDevices.forEach { d ->
                    arr.put(
                        org.json.JSONObject()
                            .put("name", d.name)
                            .put("address", d.address)
                            .put("isConnectedNow", d.isConnectedNow)
                            .put("isAuthorized", d.isAuthorized)
                    )
                }
                okJson(st.statusSummary) {
                    put("isBluetoothOn", st.isBluetoothOn)
                    put("hasBluetoothPermission", st.hasBluetoothPermission)
                    put("hardwareLockEnabled", st.hardwareLockEnabled)
                    put("authorizedBandName", st.authorizedBandName)
                    put("authorizedBandAddress", st.authorizedBandAddress)
                    put("connectedDeviceName", st.connectedAudioDeviceName)
                    put("connectedDeviceAddress", st.connectedAudioDeviceAddress)
                    put("isAuthorizedBandConnected", st.isAuthorizedBandConnected)
                    put("pairedDevices", arr)
                }
            }

            "connect_band" -> {
                val outcome = bandManager.connectBandDevice(query.ifBlank { params.optString("name") }.ifBlank { null })
                AgentRuntimeState.update { it.copy(lastBandHubFeedback = outcome.message) }
                if (outcome.success) {
                    okJson(outcome.message) {
                        put("deviceName", outcome.deviceName)
                        put("deviceAddress", outcome.deviceAddress)
                    }
                } else {
                    org.json.JSONObject()
                        .put("status", "needs_user_action")
                        .put("openedBluetoothSettings", outcome.openedBluetoothSettings)
                        .put("message", outcome.message)
                        .toString()
                }
            }

            "disconnect_band" -> {
                val outcome = bandManager.disconnectBandDevice(query.ifBlank { params.optString("name") }.ifBlank { null })
                AgentRuntimeState.update { it.copy(lastBandHubFeedback = outcome.message) }
                if (outcome.success) {
                    okJson(outcome.message) {
                        put("deviceName", outcome.deviceName)
                        put("deviceAddress", outcome.deviceAddress)
                    }
                } else {
                    org.json.JSONObject()
                        .put("status", "needs_user_action")
                        .put("openedBluetoothSettings", outcome.openedBluetoothSettings)
                        .put("message", outcome.message)
                        .toString()
                }
            }

            "bind_band" -> {
                val st = bandManager.refreshState()
                val q = query.ifBlank { params.optString("name") }.trim().lowercase()
                val chosen = if (q.isNotBlank()) {
                    st.pairedDevices.firstOrNull {
                        it.name.lowercase().contains(q) || it.address.lowercase().contains(q)
                    }
                } else {
                    st.pairedDevices.firstOrNull { it.isConnectedNow } ?: st.pairedDevices.firstOrNull()
                }
                if (chosen == null) {
                    return errJson("Koi paired Bluetooth device match nahi hua. Paired list: ${st.pairedDevices.joinToString { it.name }.ifBlank { "None" }}")
                }
                bandManager.bindAuthorizedBand(chosen.name, chosen.address)
                val feedback = "🔒 Authorized Smart Band bound: ${chosen.name} (${chosen.address})"
                AgentRuntimeState.update { it.copy(lastBandHubFeedback = feedback) }
                okJson(feedback)
            }

            "unbind_band" -> {
                bandManager.clearAuthorizedBand()
                val feedback = "🔓 Smart Band unbound."
                AgentRuntimeState.update { it.copy(lastBandHubFeedback = feedback) }
                okJson(feedback)
            }

            "set_hardware_lock" -> {
                val lockOn = params.optBoolean("enabled", true)
                bandManager.setHardwareLockEnabled(lockOn)
                val feedback = if (lockOn) {
                    "🔒 Hardware Lock ON kar diya gaya hai."
                } else {
                    "🔓 Hardware Lock OFF kar diya gaya hai."
                }
                AgentRuntimeState.update { it.copy(lastBandHubFeedback = feedback) }
                okJson(feedback)
            }

            "test_band_audio" -> {
                val st = bandManager.refreshState()
                if (!st.isAuthorizedBandConnected) {
                    return errJson("Smart Band abhi Bluetooth se connected nahi hai — pehle Band connect karein (phone speaker par test audio block hai).")
                }
                voiceController.speakSmartBandTextNonBlocking(
                    "टैपमाइंड ऑडियो टेस्ट सफल।",
                    languageTag = "hi-IN",
                    flushQueue = true
                )
                okJson("Test audio aapke Bluetooth Band (${st.connectedAudioDeviceName}) par bhej diya gaya hai.")
            }

            "mute_voice" -> {
                AgentRuntimeState.update { it.copy(isVoiceMuted = true) }
                voiceController.stopSpeaking()
                okJson("Voice mute kar di gayi hai.")
            }

            "unmute_voice" -> {
                AgentRuntimeState.update { it.copy(isVoiceMuted = false) }
                okJson("Voice unmute kar di gayi hai.")
            }

            // ===== MEMORIES & SAVED USER FIELDS =====
            "list_memories" -> {
                val items = chatRepository.getAllMemoriesList(50)
                val arr = org.json.JSONArray()
                items.forEach { m ->
                    arr.put(
                        org.json.JSONObject()
                            .put("key", m.factKey)
                            .put("value", m.factValue)
                            .put("category", m.category)
                    )
                }
                okJson("Found ${items.size} saved long-term memories.") {
                    put("count", items.size)
                    put("memories", arr)
                }
            }

            "save_memory" -> {
                val k = params.optString("key").ifBlank { params.optString("label") }.trim()
                val v = params.optString("content").ifBlank { query }.trim()
                if (k.isBlank() || v.isBlank()) return errJson("Memory save karne ke liye key aur content dono chahiye.")
                chatRepository.savePersonalMemory(factKey = k, factValue = v, category = "Normal AI")
                okJson("Memory saved: $k = $v")
            }

            "delete_memory" -> {
                val deleted = chatRepository.deletePersonalMemoryByQuery(query.ifBlank { params.optString("key") })
                    ?: return errJson("'$query' se match karti koi memory nahi mili.")
                okJson("Memory deleted: ${deleted.factKey}")
            }

            "list_saved_fields" -> {
                AgentRuntimeState.ensureVaultLoaded(applicationContext)
                val fields = AgentRuntimeState.state.value.savedUserFields
                okJson("Found ${fields.size} saved user fields.") {
                    put("fields", org.json.JSONObject(fields))
                }
            }

            "save_user_field" -> {
                val k = params.optString("key").ifBlank { params.optString("label") }.trim()
                val v = params.optString("content").ifBlank { query }.trim()
                if (k.isBlank() || v.isBlank()) return errJson("Field save karne ke liye key aur content dono chahiye.")
                AgentRuntimeState.saveUserFieldsToVault(applicationContext, mapOf(k to v))
                okJson("Saved user field: $k = $v")
            }

            "delete_user_field" -> {
                val removedKey = AgentRuntimeState.removeSavedUserField(
                    applicationContext,
                    query.ifBlank { params.optString("key") }
                ) ?: return errJson("Saved fields me '$query' nahi mila.")
                okJson("Deleted user field: $removedKey")
            }

            // ===== MODE / NAVIGATION / SETTINGS =====
            "dispatch_to_task_mode" -> {
                val detailedPrompt = params.optString("content")
                    .ifBlank { params.optString("query") }
                    .ifBlank { query }
                    .trim()
                val shortLabel = params.optString("label").trim().ifBlank { detailedPrompt.take(48) }
                if (detailedPrompt.isBlank()) {
                    return errJson("dispatch_to_task_mode requires a non-empty task directive in 'content'.")
                }
                val queuePosition = enqueueFollowUpTaskIfBusy(detailedPrompt)
                if (queuePosition > 0) {
                    okJson("Task 1 is still running, so '$shortLabel' is queued at #$queuePosition. It will start automatically right after the current task finishes completely.")
                } else {
                    clearUserHardKillGate()
                    chatRepository.addUserMessage("🚀 Dispatched Task: $shortLabel")
                    withContext(Dispatchers.Main) {
                        promoteToForeground(
                            title = "TapMind • Task Dispatched",
                            body = shortLabel,
                            badge = "THINKING",
                            isPaused = false,
                            isRunning = true,
                            showHud = true,
                            includeMicrophone = PermissionUtils.isMicrophonePermissionGranted(applicationContext)
                        )
                        launchAgentTask(detailedPrompt, fromNotification = false)
                    }
                    okJson("Dispatched task '$shortLabel' to Task Mode (Gemini 4 Live) silently in background without switching app UI.")
                }
            }

            "update_running_task" -> {
                val updateDirective = params.optString("content")
                    .ifBlank { params.optString("query") }
                    .ifBlank { query }
                    .trim()
                val shortLabel = params.optString("label").trim().ifBlank { updateDirective.take(48) }
                if (updateDirective.isBlank()) {
                    return errJson("update_running_task requires the updated instruction in 'content'.")
                }
                val queuePosition = enqueueFollowUpTaskIfBusy(updateDirective)
                if (queuePosition > 0) {
                    okJson("Current task is finishing first; '$shortLabel' is queued at #$queuePosition and will start automatically right after Task 1 finishes (no tab mixing).")
                } else {
                    clearUserHardKillGate()
                    chatRepository.addUserMessage("🚀 Task Update (New Run): $shortLabel")
                    withContext(Dispatchers.Main) {
                        promoteToForeground(
                            title = "TapMind • Task Started",
                            body = shortLabel,
                            badge = "THINKING",
                            isPaused = false,
                            isRunning = true,
                            showHud = true,
                            includeMicrophone = PermissionUtils.isMicrophonePermissionGranted(applicationContext)
                        )
                        launchAgentTask(updateDirective, fromNotification = false)
                    }
                    okJson("No task was actively running, so started '$shortLabel' cleanly in Task Mode.")
                }
            }

            "switch_to_task_mode" -> {
                AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.TASK_MODE)
                AgentRuntimeState.requestUiNavigation(AppNavigationTarget.TASK_AGENT)
                normalLiveVoiceLoopJob?.cancel()
                normalLiveVoiceLoopJob = null
                launchMainAppToForeground()
                okJson("Switched to Task Mode successfully. Tell user in Hindi that Task Mode is now active.")
            }

            "open_app_tab" -> {
                val rawTab = params.optString("target_tab").ifBlank { query }.trim().uppercase()
                val target = when {
                    rawTab.contains("TASK") -> AppNavigationTarget.TASK_AGENT
                    rawTab.contains("NOTE") || rawTab.contains("PDF") -> AppNavigationTarget.NOTES_PDF
                    rawTab.contains("BAND") || rawTab.contains("SOS") || rawTab.contains("DOC") -> AppNavigationTarget.BAND_HUB
                    rawTab.contains("SET") || rawTab.contains("KEY") || rawTab.contains("PROVIDER") -> AppNavigationTarget.SETTINGS
                    else -> AppNavigationTarget.NORMAL_AI
                }
                if (target == AppNavigationTarget.TASK_AGENT) {
                    AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.TASK_MODE)
                } else if (target == AppNavigationTarget.NORMAL_AI) {
                    AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.NORMAL_MODE)
                }
                AgentRuntimeState.requestUiNavigation(target)
                launchMainAppToForeground()
                okJson("Opened ${target.name} screen in TapMind.")
            }

            "switch_translator" -> {
                val dirUpper = params.optString("direction").ifBlank { query }.trim().uppercase()
                val dir = when {
                    dirUpper.contains("OFF") || dirUpper.contains("BAND") -> TranslatorDirection.OFF
                    dirUpper.contains("EN_TO_HI") || dirUpper.contains("ENGLISH") -> TranslatorDirection.EN_TO_HI
                    else -> TranslatorDirection.HI_TO_EN
                }
                AgentRuntimeState.setTranslatorMode(applicationContext, dir)
                okJson("Translator mode set to ${dir.label}.")
            }

            "set_activation_mode" -> {
                val rawMode = params.optString("mode").ifBlank { query }.trim().uppercase()
                val actMode = when {
                    rawMode.contains("ALWAYS") || rawMode.contains("LIVE") -> BandActivationMode.ALWAYS_ON_LIVE
                    rawMode.contains("BUTTON") || rawMode.contains("CLICK") -> BandActivationMode.BAND_BUTTON
                    else -> BandActivationMode.WAKE_WORD
                }
                AgentRuntimeState.setActivationMode(applicationContext, actMode)
                withContext(Dispatchers.Main) { syncActivationModeEngine() }
                okJson("Activation mode changed to ${actMode.title}.")
            }

            "set_wake_word" -> {
                val enabled = params.optBoolean("enabled", true)
                AgentRuntimeState.setHeyMindWakeWordEnabled(applicationContext, enabled)
                withContext(Dispatchers.Main) { syncActivationModeEngine() }
                okJson(if (enabled) "Hey Mind wake word ON kar diya gaya hai." else "Hey Mind wake word OFF kar diya gaya hai.")
            }

            "new_normal_chat" -> {
                chatRepository.startNewNormalChatSession("New Normal AI Chat")
                okJson("Naya Normal AI chat session start ho gaya hai.")
            }

            // ===== UTILITIES =====
            "get_time_date_battery_band" -> {
                val report = TapMindUtilityEngine.buildOfflineStatusReport(applicationContext)
                okJson(report.displayText)
            }

            "set_study_timer" -> {
                val mins = params.optInt("minutes", 10).coerceAtLeast(1)
                val lbl = params.optString("label").trim().ifBlank { "Study Timer" }
                withContext(Dispatchers.Main) { startStudyTimer(mins * 60, lbl) }
                okJson("Started '$lbl' timer for $mins minutes.")
            }

            "cancel_study_timer" -> {
                withContext(Dispatchers.Main) { cancelStudyTimer(speakConfirmation = false) }
                okJson("Timer/alarm cancelled.")
            }

            "stop_alarm" -> {
                withContext(Dispatchers.Main) { stopAlarmRinging(speakConfirmation = false, addStopChatMessage = false) }
                okJson("Ringing alarm stopped.")
            }

            // ===== SCREEN INSPECT & LIVE HIGHLIGHTER =====
            "inspect_current_screen" -> {
                val a11y = TapMindAccessibilityService.instance.value
                    ?: return errJson("Accessibility Service OFF hai. Screen inspect aur highlight karne ke liye Accessibility Service ON karein.")
                val snap = a11y.captureScreenSnapshot()
                val dm = resources.displayMetrics
                val sw = dm.widthPixels.coerceAtLeast(1)
                val sh = dm.heightPixels.coerceAtLeast(1)
                val itemsArr = org.json.JSONArray()
                snap.elements
                    .filter { it.label.isNotBlank() || it.isClickable || it.isEditable }
                    .take(80)
                    .forEach { el ->
                        val nx = ((el.centerX.toFloat() / sw) * 1000f).toInt().coerceIn(0, 1000)
                        val ny = ((el.centerY.toFloat() / sh) * 1000f).toInt().coerceIn(0, 1000)
                        val nw = ((el.bounds.width().toFloat() / sw) * 1000f).toInt().coerceIn(10, 1000)
                        val nh = ((el.bounds.height().toFloat() / sh) * 1000f).toInt().coerceIn(10, 1000)
                        itemsArr.put(
                            org.json.JSONObject().apply {
                                put("id", el.id)
                                put("label", el.label.take(120))
                                put("category", el.semanticCategory())
                                put("x", nx)
                                put("y", ny)
                                put("width", nw)
                                put("height", nh)
                            }
                        )
                    }
                okJson(
                    "Live screen scanned (${snap.elements.size} UI elements on ${snap.packageName})."
                ) {
                    put("packageName", snap.packageName)
                    put("isOwnTapMindAppScreen", snap.isOwnTapMindAppScreen)
                    put("elements", itemsArr)
                }
            }

            "highlight_on_screen" -> {
                val a11y = TapMindAccessibilityService.instance.value
                val targetQuery = query.ifBlank {
                    params.optString("name").trim().ifBlank { params.optString("label").trim() }
                }
                val displayLabel = params.optString("label").trim().ifBlank { targetQuery.ifBlank { "Yahan Dekhein" } }
                val shapeStr = params.optString("shape").trim().uppercase()
                val shape = when (shapeStr) {
                    "PULSE_CIRCLE", "CIRCLE" -> HighlightShape.PULSE_CIRCLE
                    "SPOTLIGHT_BOX", "SPOTLIGHT" -> HighlightShape.SPOTLIGHT_BOX
                    else -> HighlightShape.ROUNDED_BOX
                }
                val spotlight = params.optBoolean("spotlight", shape == HighlightShape.SPOTLIGHT_BOX)
                val durationMs = params.optLong("duration_ms", 5500L).coerceIn(800L, 20_000L)
                val dm = resources.displayMetrics
                val sw = dm.widthPixels.coerceAtLeast(1)
                val sh = dm.heightPixels.coerceAtLeast(1)

                var rectPx: RectF? = null
                if (a11y != null && targetQuery.isNotBlank()) {
                    val matched = a11y.findOrScrollToSubAgentTarget(
                        targetElementId = if (params.has("id")) params.optInt("id", -1).takeIf { it >= 0 } else null,
                        targetViewIdName = null,
                        targetLabel = targetQuery,
                        allowSameScreenIdMatch = true
                    )
                    if (matched != null && !matched.bounds.isEmpty) {
                        rectPx = RectF(matched.bounds)
                    }
                }
                if (rectPx == null && params.has("x") && params.has("y")) {
                    val nx = params.optInt("x", 500)
                    val ny = params.optInt("y", 500)
                    val nw = if (params.has("width")) params.optInt("width") else null
                    val nh = if (params.has("height")) params.optInt("height") else null
                    rectPx = TapMindScreenHighlightOverlay.computeNormalizedRectPx(
                        normX = nx,
                        normY = ny,
                        normWidth = nw,
                        normHeight = nh,
                        screenWidthPx = sw,
                        screenHeightPx = sh
                    )
                }
                if (rectPx == null || rectPx.isEmpty) {
                    return errJson("Highlight target '${targetQuery}' screen par nahi mila. Pehle inspect_current_screen call karein ya x,y coordinates bhejein.")
                }

                val spec = ScreenHighlightSpec(
                    rectPx = rectPx,
                    label = displayLabel,
                    accentColor = Color.rgb(0, 245, 212),
                    shape = shape,
                    dimBackground = spotlight
                )
                if (a11y != null) {
                    a11y.showScreenHighlights(listOf(spec), durationMs = durationMs)
                } else {
                    serviceFallbackHighlightOverlay.showHighlights(listOf(spec), durationMs = durationMs)
                }
                AgentRuntimeState.update { it.copy(activeScreenHighlightLabel = displayLabel) }
                okJson("Screen par '$displayLabel' highlight kar diya gaya hai (${durationMs / 1000}s).")
            }

            "clear_screen_highlight" -> {
                TapMindScreenHighlightOverlay.clearAllGlobalHighlights()
                serviceFallbackHighlightOverlay.clearHighlights()
                AgentRuntimeState.update { it.copy(activeScreenHighlightLabel = "") }
                okJson("Screen highlight hata diya gaya hai.")
            }

            "direct_system", "direct_system_api" -> {
                val payload = params.optString("content")
                    .ifBlank { params.toString() }
                val res = TapMindDirectSystemApi.dispatchRawToolPayload(applicationContext, payload)
                val missing = res.missingPermissionId
                if (!res.success && !missing.isNullOrBlank()) {
                    postMissingDirectApiPermissionNotification(missing, res.message)
                }
                if (res.success) {
                    okJson(res.message)
                } else {
                    errJson(res.message) {
                        if (!missing.isNullOrBlank()) put("missingPermissionId", missing)
                    }
                }
            }

            "switch_to_normal_mode" -> {
                withContext(Dispatchers.Main) {
                    switchTaskToNormalModeWithVoice(announceAloud = false)
                }
                okJson("Switched to Normal Mode cleanly.")
            }

            "switch_to_plan_mode" -> {
                withContext(Dispatchers.Main) {
                    switchToExecuteModeAndRunIfReady(announceViaVoice = false)
                }
                okJson("Switched to Task Mode (Execute Mode) cleanly.")
            }

            "switch_to_execute_mode" -> {
                withContext(Dispatchers.Main) {
                    switchToExecuteModeAndRunIfReady(announceViaVoice = false)
                }
                okJson("Switched to silent Task Execute Mode.")
            }

            "play_music",
            "search_music",
            "download_music",
            "pause_music",
            "resume_music",
            "stop_music",
            "next_track",
            "previous_track",
            "list_offline_music",
            "delete_offline_music",
            "music_status" -> {
                val songOrTitle = params.optString("song")
                    .ifBlank { params.optString("title") }
                    .ifBlank { params.optString("track") }
                    .trim()
                val artistParam = params.optString("artist")
                    .ifBlank { params.optString("singer") }
                    .trim()
                val criteriaParam = listOf(
                    params.optString("criteria").trim(),
                    params.optString("mood").trim(),
                    params.optString("genre").trim(),
                    params.optString("language").trim(),
                    params.optString("era").trim()
                ).filter { it.isNotBlank() }.distinct().joinToString(" ")
                val musicQuery = query
                    .ifBlank { songOrTitle }
                    .ifBlank { params.optString("text") }
                    .ifBlank { params.optString("name") }
                    .ifBlank { params.optString("label") }
                    .ifBlank { params.optString("target") }
                    .ifBlank { params.optString("content") }
                    .trim()
                val offlineOnlyFlag = params.optBoolean("offline_only", false) ||
                    params.optBoolean("offline", false)
                val msg = executeMusicControlAction(
                    actionRaw = action,
                    queryRaw = musicQuery,
                    artistRaw = artistParam,
                    criteriaRaw = criteriaParam,
                    offlineOnly = offlineOnlyFlag
                )
                okJson(msg)
            }

            else -> errJson("Unknown app_control action: $action (category=$category)")
        }
    }

    private suspend fun executeMusicControlAction(
        actionRaw: String,
        queryRaw: String = "",
        artistRaw: String = "",
        criteriaRaw: String = "",
        offlineOnly: Boolean = false
    ): String {
        val action = actionRaw.trim().lowercase()
        val query = queryRaw.trim()
        val artist = artistRaw.trim()
        val criteria = criteriaRaw.trim()
        val combinedSearch = listOf(query, artist, criteria)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()
        return when (action) {
            "play_music", "play" -> {
                val res = musicPlayer.playByCriteria(
                    query = query,
                    artistHint = artist,
                    criteriaHint = criteria,
                    preferOfflineOnly = offlineOnly
                )
                res.fold(
                    onSuccess = { playRes ->
                        val track = playRes.track
                        when (playRes.matchType) {
                            com.example.music.MusicMatchType.EXACT_MATCH -> {
                                if (playRes.isOffline) {
                                    "TapMind ke andar offline gaana chal raha hai: ${track.title} — ${track.artist}."
                                } else {
                                    "TapMind ke andar exact matching gaana chal raha hai: ${track.title} — ${track.artist}."
                                }
                            }
                            com.example.music.MusicMatchType.CRITERIA_MATCH -> {
                                val src = if (playRes.isOffline) "offline " else ""
                                "TapMind ke andar ${playRes.criteriaSummary} criteria ka ${src}gaana chal raha hai: ${track.title} — ${track.artist}."
                            }
                            com.example.music.MusicMatchType.SAME_CRITERIA_FALLBACK -> {
                                val src = if (playRes.isOffline) "offline " else ""
                                "Requested song \"${playRes.requestedQuery}\" open catalog me exact nahi mila, isliye usi same criteria (${playRes.criteriaSummary}) ka ${src}gaana chalaya hai: ${track.title} — ${track.artist}."
                            }
                        }
                    },
                    onFailure = { err ->
                        err.message ?: "Koi playable track nahi mila."
                    }
                )
            }
            "search_music", "search" -> {
                val found = musicPlayer.searchTracks(
                    query = query,
                    forceOnline = !offlineOnly,
                    artistHint = artist,
                    criteriaHint = criteria
                )
                if (found.isEmpty()) {
                    "\"${combinedSearch.ifBlank { query }}\" ke liye koi gaana nahi mila."
                } else {
                    found.take(6).mapIndexed { i, t ->
                        val tag = if (t.isOfflineAvailable) "[Offline]" else "[Online]"
                        "${i + 1}. ${t.title} — ${t.artist} $tag"
                    }.joinToString("\n")
                }
            }
            "download_music", "download" -> {
                val res = musicPlayer.downloadByQuery(combinedSearch)
                res.fold(
                    onSuccess = { track ->
                        "Gaana offline save ho gaya: ${track.title} — ${track.artist}. Ab bina internet bhi chalega."
                    },
                    onFailure = { err ->
                        "Download nahi ho saka: ${err.message}"
                    }
                )
            }
            "pause_music", "pause" -> {
                musicPlayer.pause()
                "Music pause kar diya hai."
            }
            "resume_music", "resume" -> {
                musicPlayer.resume()
                val title = musicPlayer.uiState.value.currentTrack?.title ?: "Music"
                "Music dubara chal raha hai: $title."
            }
            "stop_music", "stop" -> {
                musicPlayer.stop()
                "Music band kar diya hai."
            }
            "next_track", "next" -> {
                val moved = musicPlayer.nextTrack(fromAutoAdvance = false)
                val title = musicPlayer.uiState.value.currentTrack?.title
                if (moved && !title.isNullOrBlank()) {
                    "Agla gaana chal raha hai: $title."
                } else {
                    "Queue me agla track uplabdh nahi hai."
                }
            }
            "previous_track", "previous", "prev" -> {
                val moved = musicPlayer.previousTrack()
                val title = musicPlayer.uiState.value.currentTrack?.title
                if (moved && !title.isNullOrBlank()) {
                    "Pichhla gaana chal raha hai: $title."
                } else {
                    "Queue me pichhla track uplabdh nahi hai."
                }
            }
            "list_offline_music", "list_offline" -> {
                val list = musicPlayer.uiState.value.offlineTracks
                if (list.isEmpty()) {
                    "Abhi koi offline downloaded gaana nahi hai."
                } else {
                    list.take(10).mapIndexed { i, t ->
                        "${i + 1}. ${t.title} — ${t.artist}"
                    }.joinToString("\n")
                }
            }
            "delete_offline_music", "delete" -> {
                if (query.isBlank()) {
                    "Kaunsa offline gaana delete karna hai, naam batayein."
                } else {
                    val deleted = musicPlayer.deleteOfflineTrackByQuery(query)
                    if (deleted != null) {
                        "Offline copy delete kar di gayi: ${deleted.title}."
                    } else {
                        "\"$query\" naam ka koi offline track nahi mila."
                    }
                }
            }
            "music_status", "status" -> {
                val st = musicPlayer.uiState.value
                val cur = st.currentTrack
                if (cur == null) {
                    "Abhi koi gaana play nahi ho raha hai. Offline tracks: ${st.offlineTracks.size}."
                } else {
                    val stateLabel = if (st.isPlaying) "Chal raha hai" else "Paused hai"
                    "${cur.title} (${cur.artist}) abhi $stateLabel. Offline tracks: ${st.offlineTracks.size}."
                }
            }
            else -> "Unknown music action: $action"
        }
    }

    private fun stopLectureRecordingAndGeneratePdf() {
        lectureTickerJob?.cancel()
        lectureTickerJob = null
        val recorded = lectureRecorder.stopRecording()
        if (recorded == null) {
            releaseLongTaskWakeLock()
            serviceScope.launch {
                chatRepository.addSystemMessage("रिकॉर्डिंग बहुत छोटी थी, कृपया कम से कम 2-3 सेकंड रिकॉर्ड करें।", badge = "NOTES")
            }
            syncActivationModeEngine()
            return
        }
        acquireLongTaskWakeLock()
        serviceScope.launch {
            AgentRuntimeState.update {
                it.copy(
                    isProcessingLecturePdf = true,
                    liveStatusLine = "📄 AI आपके लेक्चर के Short Notes और PDF बना रहा है...",
                    activeActionBadge = "NOTES PDF 📄"
                )
            }
            voiceController.speakDevanagariNonBlocking(
                "रिकॉर्डिंग बंद हो गई है। अब मैं आपके लेक्चर के शॉर्ट नोट्स और पीडीएफ बना रहा हूँ।",
                flushQueue = true
            )
            try {
                val savedEntity = NotesPdfGenerator.generateNotesAndPdfFromAudio(
                    context = applicationContext,
                    recorded = recorded,
                    onProgress = { progressStatus ->
                        AgentRuntimeState.update {
                            it.copy(
                                liveStatusLine = progressStatus,
                                activeActionBadge = "NOTES PDF 📄"
                            )
                        }
                    }
                )
                chatRepository.saveLectureNote(savedEntity)
                chatRepository.addNormalAiReplyMessage(
                    text = "📄 Short Notes PDF तैयार: ${savedEntity.title} (${savedEntity.subject})\n${savedEntity.spokenSummaryHindi}",
                    badge = "NOTES PDF ✓"
                )
                AgentRuntimeState.update {
                    it.copy(
                        isProcessingLecturePdf = false,
                        liveStatusLine = "✅ Notes PDF तैयार: ${savedEntity.title}",
                        activeActionBadge = "PDF SAVED ✓"
                    )
                }
                updateLiveNotificationAndHud(
                    title = "TapMind • 📄 Short Notes PDF Ready",
                    body = "${savedEntity.title} — Notes PDF टैब में देखें और शेयर करें",
                    badge = "PDF READY ✓",
                    isPaused = false,
                    isRunning = false,
                    showHud = false
                )
                voiceController.speakDevanagariAndWait(savedEntity.spokenSummaryHindi, flushQueue = true)
            } catch (e: Throwable) {
                Log.e(TAG, "Notes PDF generation error: ${e.message}", e)
                chatRepository.addErrorMessage("Notes PDF बनाने में त्रुटि: ${e.message?.take(140) ?: "Unknown"}")
                AgentRuntimeState.update {
                    it.copy(
                        isProcessingLecturePdf = false,
                        liveStatusLine = "Notes PDF error",
                        activeActionBadge = "ERROR"
                    )
                }
                voiceController.speakDevanagariAndWait("माफ़ कीजिए, नोट्स पीडीएफ बनाने में त्रुटि आई है।", flushQueue = true)
            } finally {
                releaseLongTaskWakeLock()
                syncActivationModeEngine()
            }
        }
    }

    private fun triggerAssistantWakeupPopupAndListen() {
        executionJob?.cancel()
        executionJob = serviceScope.launch {
            val wakeHindi = "हाँ, मैं सुन रहा हूँ, बोलिए।"
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val showOverlayNow = km?.isKeyguardLocked != true
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.ASKING_USER_VOICE,
                    liveStatusLine = "🎙️ $wakeHindi",
                    activeActionBadge = "WAKE 🎙️"
                )
            }
            updateLiveNotificationAndHud(
                title = "TapMind • 🎙️ सुन रहा हूँ",
                body = "बोलिए क्या ओपन या सर्च करना है (✖ से कभी भी बंद करें)",
                badge = "WAKE 🎙️",
                isPaused = false,
                isRunning = true,
                isListeningMic = true,
                showHud = showOverlayNow
            )
            // Play distinct BT chime + prompt completely BEFORE opening mic
            voiceController.playToneAndSpeakAndWait(
                tone = BandCueTone.MIC_START_CHIME,
                devanagariText = wakeHindi,
                flushQueue = true
            )
            val spoken = voiceController.listenForUserVoiceReply(timeoutMs = 10_500L)
            if (!spoken.isNullOrBlank()) {
                voiceController.playToneAndSpeakNonBlocking(
                    tone = BandCueTone.SENT_CLICK_TONE,
                    devanagariText = "मैंने भेज दिया है, आपका काम चल रहा है।",
                    flushQueue = true
                )
                chatRepository.addUserMessage("🎙️ $spoken")
                val eval = SuperAvonAiClient.interpretUserVoiceReplyWithAi(
                    questionAsked = wakeHindi,
                    userSpokenReply = spoken,
                    currentTaskGoal = activeLoopSession?.activeUserCommand.orEmpty()
                )
                when (eval.intent) {
                    UserVoiceReplyIntent.CLOSE_AGENT -> {
                        if (SuperAvonAiClient.isExplicitSelfCloseTapMindCommand(spoken)) {
                            val closeHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, मैं बंद हो रहा हूँ।" }
                            voiceController.speakDevanagariAndWait(closeHindi)
                            executeEmergencyHardKill()
                        } else {
                            launchAgentTask(eval.extractedCommand.ifBlank { spoken }, fromNotification = false)
                        }
                    }
                    UserVoiceReplyIntent.PAUSE_AGENT -> {
                        val pauseHindi = eval.spokenHindiResponse.ifBlank {
                            "आपके कहने पर पॉज़ हो गया हूँ — ऊपर पॉपअप से ▶ दबाएँ या अगला सुझाव क्लिक करें।"
                        }
                        pauseExecution(reason = pauseHindi, speakAloud = true)
                    }
                    UserVoiceReplyIntent.DECLINE_STEP -> {
                        val standbyHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, जब ज़रूरत हो बताइएगा।" }
                        chatRepository.addSystemMessage(standbyHindi, badge = "VOICE STANDBY")
                        voiceController.speakDevanagariAndWait(standbyHindi)
                        AgentRuntimeState.resetToIdle(standbyHindi)
                        updateLiveNotificationAndHud(
                            title = "TapMind • Standby Ready",
                            body = "जब ज़रूरत हो \"Hey Mind\" बोलें या 🎙️ दबाएँ।",
                            badge = "READY",
                            isPaused = false,
                            isRunning = false,
                            showHud = false
                        )
                        restoreWakeWordStandbyIfEnabled(delayMs = 700L)
                    }
                    UserVoiceReplyIntent.APPROVE,
                    UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION -> {
                        launchAgentTask(eval.extractedCommand.ifBlank { spoken }, fromNotification = false)
                    }
                }
            } else {
                updateLiveNotificationAndHud(
                    title = "TapMind • Ready on Screen",
                    body = "आवाज़ नहीं मिली — \"Hey Mind\" बोलें या ऊपर 🎙️ दबाएँ।",
                    badge = "READY 🎙️",
                    isPaused = false,
                    isRunning = false,
                    showHud = false
                )
                restoreWakeWordStandbyIfEnabled(delayMs = 650L)
            }
        }
    }

    private fun executeEmergencyHardKill() {
        val stBefore = AgentRuntimeState.state.value
        val shouldKeepWakeStandby = !stBefore.isFloatingSkydiveActive &&
            stBefore.activationMode == BandActivationMode.WAKE_WORD &&
            stBefore.isHeyMindWakeWordEnabled &&
            PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        isHardKilledByUser = true
        isSkydiveContinuousVoiceArmed = false
        LongTaskCheckpointStore.clear(applicationContext)
        runCatching { notificationManager.cancel(TASK_INTERRUPTED_NOTIFICATION_ID) }
        queuedFollowUpTasks.clear()
        floatingVoiceCaptureJob?.cancel()
        floatingVoiceCaptureJob = null
        val prevSession = activeLoopSession
        val prevPipe = prevSession?.livePipe
        prevSession?.liveVideoStreamJob?.cancel()
        activeLoopSession = null
        pendingUpfrontFieldsDeferred?.cancel()
        pendingUpfrontFieldsDeferred = null
        executionJob?.cancel()
        executionJob = null
        autoRouteJob?.cancel()
        autoRouteJob = null
        normalAiJob?.cancel()
        normalAiJob = null
        lastPostedNotificationKey = ""
        voiceController.stopSpeaking()
        GeminiMaleVoiceTtsEngine.getInstance(applicationContext).stopSpeaking()
        if (!shouldKeepWakeStandby) {
            voiceController.stopHeyMindWakeWordListening()
        }
        stopAlarmRinging(speakConfirmation = false, addStopChatMessage = false)
        releaseLongTaskWakeLock()

        // Immediately latch & hide HUD, and reset UI state SYNCHRONOUSLY before closing sockets!
        AgentRuntimeState.resetToIdle(
            message = "Closed by user — all permissions intact, ready whenever you need.",
            clearFloatingMode = true
        )
        runCatching {
            TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
            TapMindScreenHighlightOverlay.clearAllGlobalHighlights()
            serviceFallbackHighlightOverlay.clearHighlights()
            serviceFallbackHudOverlay.hide(explicitUserClose = true)
        }
        AgentRuntimeState.update {
            it.copy(demoMaxLiveFramesSentCount = 0, activeScreenHighlightLabel = "")
        }
        if (!shouldKeepWakeStandby) {
            runCatching { notificationManager.cancelAll() }
            demoteForegroundSafely()
        }

        serviceScope.launch(Dispatchers.IO) {
            closePipeIfEphemeral(prevPipe)
            closePersistentTaskPipe()
            runCatching {
                chatRepository.addSystemMessage(
                    text = if (shouldKeepWakeStandby) {
                        "✖ Active task/HUD closed. \"Hey Mind\" background wake listener stays Ready!"
                    } else {
                        "✖ Closed by user. AI & notification bar turned off cleanly (all permissions & history preserved)."
                    },
                    badge = "CLOSED ✖"
                )
            }
            withContext(Dispatchers.Main) {
                runCatching {
                    TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
                    serviceFallbackHudOverlay.hide(explicitUserClose = true)
                    if (shouldKeepWakeStandby) {
                        // Dismiss task HUD cleanly while keeping FOREGROUND_SERVICE_MICROPHONE standby alive
                        startHeyMindHotwordEngine()
                    } else {
                        runCatching { notificationManager.cancelAll() }
                        demoteForegroundSafely()
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun triggerManualVoiceListenFromNotification() {
        executionJob?.cancel()
        executionJob = serviceScope.launch {
            updateLiveNotificationAndHud(
                title = "TapMind • 🎙️ सुन रहा हूँ (Listening...)",
                body = "बोलिए आगे क्या करना है...",
                badge = "LISTENING 🎙️",
                isPaused = false,
                isRunning = true,
                isListeningMic = true
            )
            voiceController.speakDevanagariAndWait("बताइए, आगे क्या करना है?")
            val spoken = voiceController.listenForUserVoiceReply(timeoutMs = 10_000L)
            if (!spoken.isNullOrBlank()) {
                chatRepository.addUserMessage("🎙️ $spoken")
                val eval = SuperAvonAiClient.interpretUserVoiceReplyWithAi(
                    questionAsked = "बताइए, आगे क्या करना है?",
                    userSpokenReply = spoken,
                    currentTaskGoal = activeLoopSession?.activeUserCommand.orEmpty()
                )
                when (eval.intent) {
                    UserVoiceReplyIntent.CLOSE_AGENT -> {
                        if (SuperAvonAiClient.isExplicitSelfCloseTapMindCommand(spoken)) {
                            val closeHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, मैं बंद हो रहा हूँ।" }
                            voiceController.speakDevanagariAndWait(closeHindi)
                            executeEmergencyHardKill()
                        } else {
                            launchAgentTask(eval.extractedCommand.ifBlank { spoken }, fromNotification = false)
                        }
                    }
                    UserVoiceReplyIntent.PAUSE_AGENT -> {
                        val pauseHindi = eval.spokenHindiResponse.ifBlank {
                            "आपके कहने पर पॉज़ हो गया हूँ — ऊपर पॉपअप से ▶ दबाएँ या अगला सुझाव क्लिक करें।"
                        }
                        pauseExecution(reason = pauseHindi, speakAloud = true)
                    }
                    UserVoiceReplyIntent.DECLINE_STEP -> {
                        val standbyHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, मैंने रोक दिया है।" }
                        chatRepository.addSystemMessage(standbyHindi, badge = "VOICE STANDBY")
                        updateLiveNotificationAndHud(
                            title = "TapMind • Standby",
                            body = standbyHindi,
                            badge = "READY",
                            isPaused = false,
                            isRunning = false,
                            showHud = true
                        )
                        voiceController.speakDevanagariAndWait(standbyHindi)
                        AgentRuntimeState.resetToIdle(standbyHindi)
                    }
                    UserVoiceReplyIntent.APPROVE,
                    UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION -> {
                        launchAgentTask(eval.extractedCommand.ifBlank { spoken }, fromNotification = false)
                    }
                }
            } else {
                updateLiveNotificationAndHud(
                    title = "TapMind • Ready",
                    body = "आवाज़ नहीं मिली — ऊपर 🎙️ दबाएँ।",
                    badge = "READY 🎙️",
                    isPaused = false,
                    isRunning = false,
                    showHud = true
                )
            }
        }
    }

    private class AgentLoopSessionState(
        var activeUserCommand: String,
        val planResult: com.example.ai.AgentPlanResult,
        val isPlayStoreOnPhone: Boolean,
        val actionHistory: MutableList<String> = mutableListOf(),
        var stepNum: Int = 1,
        val failedElementsBlacklist: MutableSet<String> = mutableSetOf(),
        val unavailableAppsBlacklist: MutableSet<String> = mutableSetOf(),
        var lastClickedElementLabel: String? = null,
        var lastClickedElementId: Int? = null,
        var lastClickedPackage: String? = null,
        var sameTargetClickRepeatCount: Int = 0,
        var errorOrStuckStrikeCount: Int = 0,
        var consecutiveDownScrolls: Int = 0,
        var consecutiveUpScrolls: Int = 0,
        var activeSearchQueryInSession: String = "",
        var previousScreenSignature: String = "",
        var previousElementLabels: Set<String> = emptySet(),
        var identicalScreenCount: Int = 0,
        var firstStepLoadWaitDone: Boolean = false,
        var lastStepVerificationSummary: String = "",
        var lastStepConfirmedSuccess: Boolean = true,
        val milestones: MutableList<String> = mutableListOf(),
        val completedMilestones: MutableSet<Int> = mutableSetOf(),
        val workingMemoryNotes: MutableList<String> = mutableListOf(),
        val alreadySpokenHindiHistory: MutableList<String> = mutableListOf(),
        val requestedDeepAppXRayMap: MutableMap<String, String> = linkedMapOf(),
        var plannedSearchKeywords: String = "",
        var expectedEndScreen: String = "",
        val taskStartTimeMs: Long = System.currentTimeMillis(),
        var livePipe: LiveAgentPipe? = null,
        var liveVideoStreamJob: Job? = null,
        var rejectedLazyPauseCountOnScreen: Int = 0,
        var forceVisualAuditNextTurn: Boolean = false,
        var lastTurnHadVisualInspection: Boolean = false,
        var finalVerificationAuditCount: Int = 0,
        var checklistExhaustedAuditDoneAtCount: Int = -1,
        var livePipeBrokenFallenBackToStandard: Boolean = false,
        val recentScrollDirections: MutableList<String> = mutableListOf(),
        var consecutiveScrollCount: Int = 0,
        var blockedScrollLoopOnScreenCount: Int = 0,
        @Volatile var awaitingAiTurnResponse: Boolean = false,
        val pendingMidTaskUpdates: java.util.concurrent.ConcurrentLinkedQueue<String> = java.util.concurrent.ConcurrentLinkedQueue(),
        @Volatile var midTaskWakeRequested: Boolean = false,
        var lastDynamicSpokenStepLine: String = "",
        var archivedProgressDigest: String = "",
        var consecutiveEngineErrorCount: Int = 0,
        val appTransitionTrail: MutableList<String> = mutableListOf(),
        val failedApproachesInSession: MutableList<String> = mutableListOf()
    )

    private fun launchAgentTask(
        initialUserCommand: String,
        fromNotification: Boolean,
        isPlannedBatchStep: Boolean = false
    ) {
        if (!isTaskModeUnlocked()) {
            serviceScope.launch {
                val lockMsg = "🔒 Unverified Device — Connect Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) to run tasks."
                chatRepository.addSystemMessage(lockMsg, badge = "UNVERIFIED 🔒")
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = lockMsg,
                        activeActionBadge = "UNVERIFIED 🔒",
                        lastBandAudioBlockedNotice = lockMsg
                    )
                }
            }
            return
        }
        if (handleLocalUtilityMatchIfAny(initialUserCommand)) {
            return
        }
        if (!isPlannedBatchStep) {
            activePlanExecutionIdx = -1
            activePlanExecutionItems = emptyList()
            AgentRuntimeState.setTaskSubMode(applicationContext, TaskSubMode.EXECUTE_MODE)
            persistentTaskPipe?.setTaskSubMode(TaskSubMode.EXECUTE_MODE)
        }
        runCatching { notificationManager.cancel(TASK_INTERRUPTED_NOTIFICATION_ID) }
        // Smart Lock-Aware Task Execution (Pocket Mode):
        // If phone screen is locked during a Mobile Task (Mode 1), queue the command, alert strictly on Band,
        // and auto-execute immediately when the user unlocks the phone (ACTION_USER_PRESENT)!
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) {
            val unlockHindi = "यह मोबाइल टास्क है, कृपया फ़ोन अनलॉक करें। अनलॉक होते ही मैं अपने आप यह काम शुरू कर दूँगा।"
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.PAUSED,
                    activeGoal = initialUserCommand,
                    pendingUnlockTaskCommand = initialUserCommand,
                    liveStatusLine = "🔒 फ़ोन लॉक है — अनलॉक करते ही शुरू होगा: $initialUserCommand",
                    activeActionBadge = "UNLOCK PHONE 🔒",
                    isTaskCompletedPaused = false
                )
            }
            serviceScope.launch {
                chatRepository.addSystemMessage(
                    text = "🔒 Phone Locked: \"$initialUserCommand\" क्यू में है — फ़ोन अनलॉक होते ही TapMind अपने आप शुरू हो जाएगा।",
                    badge = "LOCK QUEUED 🔒"
                )
                if (!isExecuteModeSilentNow()) {
                    voiceController.speakDevanagariAndWait(unlockHindi, flushQueue = true)
                }
            }
            updateLiveNotificationAndHud(
                title = "TapMind • 🔒 फ़ोन अनलॉक करें",
                body = "अनलॉक होते ही शुरू होगा: $initialUserCommand",
                badge = "UNLOCK 🔒",
                isPaused = true,
                isRunning = false,
                showHud = false
            )
            return
        }

        // Clear any completed-paused flag when starting a fresh task
        AgentRuntimeState.update { it.copy(isTaskCompletedPaused = false, pendingUnlockTaskCommand = null) }

        if (!PermissionUtils.isBatteryOptimizationIgnored(applicationContext)) {
            serviceScope.launch {
                chatRepository.addSystemMessage(
                    text = "💡 2–4 घंटे के लंबे टास्क बिना रुके चलाने के लिए फोन Settings में TapMind की Battery को 'Unrestricted' रखें।",
                    badge = "BATTERY TIP 🔋"
                )
            }
        }

        // If the agent is currently PAUSED with a live session and the user selected a task-related suggestion
        // or replied from the Notification Bar, feed that guidance directly into the active session and resume!
        val existingSession = activeLoopSession
        if (fromNotification &&
            existingSession != null &&
            executionJob?.isActive == true &&
            AgentRuntimeState.state.value.status == AgentRunStatus.PAUSED
        ) {
            serviceScope.launch {
                chatRepository.addUserMessage("💡 $initialUserCommand")
            }
            existingSession.workingMemoryNotes.add("User Selected Suggestion / Reply on Pause: $initialUserCommand")
            existingSession.lastStepVerificationSummary =
                "User selected suggestion / replied from notification while paused: '$initialUserCommand'. Execute this immediately to continue the task!"
            existingSession.lastStepConfirmedSuccess = true
            resumeExecution()
            return
        }

        val previousSession = activeLoopSession
        val previousPipeToClose = previousSession?.livePipe
        previousSession?.liveVideoStreamJob?.cancel()
        executionJob?.cancel()
        acquireLongTaskWakeLock()
        executionJob = serviceScope.launch {
            closePipeIfEphemeral(previousPipeToClose)
            var currentSession: AgentLoopSessionState? = null
            try {
                val session = initializeSessionAndRunStep1(initialUserCommand, fromNotification)
                currentSession = session
                if (session != null) {
                    activeLoopSession = session
                    runContinuousExecutionLoop(session)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (t is OutOfMemoryError) {
                    System.gc()
                }
                val errMsg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                Log.e(TAG, "Agent execution failed safely with pause & alert: $errMsg", t)
                if (!isHardKilledByUser) {
                    val failedSession = currentSession ?: activeLoopSession
                    val cp = failedSession?.let {
                        buildCheckpointFromSession(
                            session = it,
                            status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                            interruptReason = errMsg
                        )
                    } ?: LongTaskCheckpoint(
                        activeUserCommand = initialUserCommand,
                        stepNum = 1,
                        status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                        interruptReason = errMsg
                    )
                    LongTaskCheckpointStore.save(applicationContext, cp)
                    AgentRuntimeState.setLastTaskError("Step ${cp.stepNum}: $errMsg")
                    val failCardIdx = if (activePlanExecutionIdx >= 0) activePlanExecutionIdx
                        else if (AgentRuntimeState.state.value.taskPlanItems.isNotEmpty()) 0 else -1
                    if (failCardIdx >= 0) {
                        AgentRuntimeState.markTaskPlanItemFailed(failCardIdx)
                    }
                    val failNote = "Execute Mode FAILED/STOPPED at Step ${cp.stepNum}: ${errMsg.take(140)}"
                    AgentRuntimeState.appendPlanExecuteSyncNote(failNote)
                    com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory(failNote)
                    runCatching {
                        chatRepository.addErrorMessage("⚠️ टास्क बीच में रुका (Step ${cp.stepNum}): $errMsg — Notification या ▶ Resume से वहीं से चालू कर सकते हैं।")
                    }
                    pauseExecution(
                        reason = "टास्क एरर के कारण रुका: ${errMsg.take(100)} — ▶ दबाकर फिर चलाएँ",
                        speakAloud = false
                    )
                    if (!isExecuteModeSilentNow()) {
                        speakTaskStatusOnSpeaker("टास्क में एरर आने के कारण काम रुक गया है।", flushQueue = true)
                    }
                    postTaskInterruptedAlertNotification(
                        goal = cp.activeUserCommand,
                        reasonHindi = errMsg,
                        stepNum = cp.stepNum
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    val ownsActiveSession = currentSession != null && activeLoopSession === currentSession
                    if (ownsActiveSession &&
                        AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING &&
                        AgentRuntimeState.state.value.status != AgentRunStatus.PAUSED
                    ) {
                        currentSession?.liveVideoStreamJob?.cancel()
                        closePipeIfEphemeral(currentSession?.livePipe)
                        activeLoopSession = null
                        releaseLongTaskWakeLock()
                    }
                }
            }
        }
    }

    private suspend fun initializeSessionAndRunStep1(
        initialUserCommand: String,
        fromNotification: Boolean
    ): AgentLoopSessionState? {
        if (fromNotification) {
            chatRepository.addUserMessage(initialUserCommand)
        }

        chatRepository.resetTaskExecutionMemory()
        AgentRuntimeState.ensureVaultLoaded(applicationContext)

        // WebSocket-Exclusive Architecture: Task Mode ALWAYS runs via its own persistent `gemini-4-live` WebSocket tunnel!
        // Separate routing using ONLY the dedicated Gemini Task API Key Vault.
        val resolvedEndpoint = AiProviderConfigStore.resolveTaskGeminiEndpoint()
        return initializeUnifiedLivePipeSession(
            initialUserCommand = initialUserCommand,
            endpoint = resolvedEndpoint
        )
    }

    /**
     * Unified Ultra-Fast Persistent Task Mode Live WebSocket Startup (`gemini-4-live` Silent Tool-Only):
     * - Auto-pairs Task Mode's dedicated persistent Gemini 4 Live WebSocket on first message (or reuses open tunnel in 0ms).
     * - Strictly inspects live screen & executes task tool calls only (zero speech, zero chat typing).
     * - Auto-fetches saved User Vault fields + live phone notifications/OTPs before Turn 0.
     */
    private suspend fun initializeUnifiedLivePipeSession(
        initialUserCommand: String,
        endpoint: com.example.ai.ResolvedProviderEndpoint
    ): AgentLoopSessionState? {
        if (SuperAvonAiClient.isExplicitSelfCloseTapMindCommand(initialUserCommand)) {
            executeEmergencyHardKill()
            return null
        }

        // Strict screen-task-only mode: always inspect live Accessibility UI elements right away
        val accessibilityService = waitForAccessibilityServiceReady(maxWaitMs = 2000L)
        val initialSnap = accessibilityService?.captureScreenSnapshot()
        val currentForegroundPkg = initialSnap?.packageName
            ?.takeIf { it.isNotBlank() }
            ?: accessibilityService?.getCurrentForegroundPackage()?.takeIf { it.isNotBlank() }
            .orEmpty()
        val initialCompactUi = initialSnap?.toFormattedPrompt().orEmpty()
        val livePhoneNotifAndOtps = accessibilityService?.getLivePhoneDataAndOtpSummary().orEmpty()
        val baseSavedFields = AgentRuntimeState.getSavedUserFieldsFormatted()
        val persistentErrorMemory = TapMindErrorMemoryStore.formatMemorySummaryForAi(applicationContext)
        val sequentialTaskLockNote = if (activePlanExecutionIdx in activePlanExecutionItems.indices && activePlanExecutionItems.isNotEmpty()) {
            buildFullSavedPlanPromptForExecute(
                items = activePlanExecutionItems,
                activeIndex = activePlanExecutionIdx,
                overview = AgentRuntimeState.state.value.taskPlanOverview
            ) + "\n[STRICT_SEQUENTIAL_TASK_LOCK]: Execute ONLY Task #${activePlanExecutionIdx + 1} right now; NEVER jump to Task #${activePlanExecutionIdx + 2} until Task #${activePlanExecutionIdx + 1} is 100% visibly verified on screen."
        } else {
            ""
        }
        val savedUserFieldsSummary = listOf(sequentialTaskLockNote, baseSavedFields, persistentErrorMemory)
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        // Do NOT auto-dump installed apps on Turn 1 — AI calls `check_installed_apps(query)` on demand (or in parallel)!
        val appsSummary = ""
        val isPlayStoreOnPhone = AppLauncherHelper.isPlayStoreInstalled(applicationContext)
        val currentSessionChatContext = runCatching {
            chatRepository.getRecentTaskHistoryForGeminiLive(limit = 10)
        }.getOrDefault("")

        // Acquire or reuse Task Mode's dedicated Gemini 4 Live WebSocket Engine!
        val livePipe: LiveAgentPipe = acquireOrReusePersistentTaskPipe(
            endpoint = endpoint,
            forceLiveWebSocket = true
        ) ?: run {
            val missingKeyMsg = com.example.ai.GeminiTaskLiveWebSocketEngine.missingGeminiTaskKeyGuidanceHindi()
            chatRepository.addErrorMessage(missingKeyMsg)
            AgentRuntimeState.resetToIdle(missingKeyMsg)
            updateLiveNotificationAndHud(
                title = "TapMind • Gemini Key Needed",
                body = missingKeyMsg,
                badge = "KEY NEEDED 🔑",
                isPaused = false,
                isRunning = false,
                showHud = false
            )
            return null
        }
        val pipeName = livePipe.pipeLabel
        val alreadyOpenPersistent = livePipe.isConnected

        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.PLANNING,
                activeGoal = initialUserCommand,
                currentStep = 0,
                liveStatusLine = "⚡ Gemini 4 Live (WS)...",
                activeActionBadge = "GEMINI 4 LIVE ⚡",
                pendingUpfrontInputs = null
            )
        }
        updateLiveNotificationAndHud(
            title = "TapMind • Gemini 4 Live ⚡",
            body = initialUserCommand,
            badge = "GEMINI 4 LIVE ⚡",
            isPaused = false,
            isRunning = true
        )
        // Silent Execute Mode: zero TTS speech while executing tasks
        if (!isExecuteModeSilentNow()) {
            voiceController.speakDevanagariNonBlocking(
                devanagariText = DynamicTaskStepVoiceBuilder.buildStartAnnouncement(initialUserCommand),
                flushQueue = false
            )
        }

        val connectMs = try {
            val ms = if (alreadyOpenPersistent) livePipe.connectLatencyMs else livePipe.connect()
            val connectedModelNow = extractConnectedModelFromPipe(
                livePipe,
                fallback = com.example.ai.AiProviderConfig.GEMINI_TASK_LIVE_MODEL
            )
            AgentRuntimeState.update {
                it.copy(
                    isTaskLiveWsConnected = true,
                    isTaskLiveWsConnecting = false,
                    taskLiveWsModel = connectedModelNow,
                    taskLiveWsLatencyMs = if (ms > 0L) ms else it.taskLiveWsLatencyMs,
                    activeModel = "Gemini 4 Live ⚡"
                )
            }
            ms
        } catch (ce: CancellationException) {
            closePipeIfEphemeral(livePipe)
            throw ce
        } catch (err: Throwable) {
            closePersistentTaskPipe()
            val errMsg = "$pipeName connect failed: ${err.message ?: "Unknown error"}"
            Log.e(TAG, errMsg, err)
            chatRepository.addErrorMessage(errMsg)
            AgentRuntimeState.resetToIdle(errMsg)
            updateLiveNotificationAndHud(
                title = "TapMind • Gemini 4 Live Error",
                body = errMsg,
                badge = "WS ERROR",
                isPaused = false,
                isRunning = false,
                showHud = true
            )
            return null
        }

        var turn1: LiveTurnDecision? = null
        var turn1Err: Throwable? = null
        // When Demo Max Live Vision is active, immediately capture an #ID-annotated Turn 1 screenshot;
        // otherwise keep Turn 1 ultra-lightweight (UI text tree + on-demand `inspect_screen_vision`).
        val turn1Screenshot: Bitmap? = if (AgentRuntimeState.state.value.isDemoMaxStreamingEnabled) {
            captureAnnotatedTurnScreenshot(
                a11y = accessibilityService,
                snapshot = initialSnap,
                banner = "DEMO MAX LIVE • TURN 1"
            )
        } else {
            null
        }
        try {
            for (turn1Attempt in 1..2) {
                try {
                    updateLiveNotificationAndHud(
                        title = "TapMind • Thinking (Step 1)",
                        body = initialUserCommand,
                        badge = "THINKING • 1",
                        isPaused = false,
                        isRunning = true
                    )
                    turn1 = livePipe.sendInitialGoalAndAwaitAction(
                        goal = initialUserCommand,
                        installedAppsSummary = appsSummary,
                        currentPackage = currentForegroundPkg,
                        screenUiCompact = initialCompactUi,
                        savedFieldsSummary = savedUserFieldsSummary,
                        liveOtpsAndNotifs = livePhoneNotifAndOtps,
                        recentChatContext = currentSessionChatContext,
                        isPlayStoreInstalled = isPlayStoreOnPhone,
                        screenshotBitmap = turn1Screenshot
                    )
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    turn1Err = err
                    Log.w(TAG, "$pipeName Turn 1 attempt $turn1Attempt failed: ${err.message}")
                    if (turn1Attempt < 2) {
                        runCatching { livePipe.close() }
                        delay(300L)
                        runCatching { livePipe.connect() }
                    }
                }
            }
        } catch (ce: CancellationException) {
            closePipeIfEphemeral(livePipe)
            throw ce
        } finally {
            runCatching { turn1Screenshot?.recycle() }
        }

        if (turn1 == null) {
            val errMsg = "$pipeName Turn 1 failed: ${turn1Err?.message ?: "Please check Gemini API key & internet"}"
            Log.e(TAG, errMsg, turn1Err)
            chatRepository.addErrorMessage(errMsg)
            AgentRuntimeState.resetToIdle(errMsg)
            updateLiveNotificationAndHud(
                title = "TapMind • Gemini 4 Live Retry Needed",
                body = errMsg,
                badge = "RETRY",
                isPaused = false,
                isRunning = false,
                showHud = true
            )
            return null
        }
        var activeTurn1: LiveTurnDecision = turn1

        // Conversational chat reply directly over the SAME open Live Pipe (ZERO hardcoded keyword blocking!)
        // Allows users to freely talk/explain tasks inside Task Mode without disconnecting the Live WebSocket!
        if (activeTurn1.isConversationalChatOnly) {
            val reply = activeTurn1.chatReplyHindi.ifBlank { "नमस्ते दोस्त! बताइए मैं क्या मदद करूँ?" }
            closePipeIfEphemeral(livePipe)
            chatRepository.addSystemMessage(
                text = "💬 $reply",
                badge = "$pipeName 💬 • ${connectMs}ms + ${activeTurn1.roundTripMs}ms",
                suggestedTasks = emptyList()
            )
            voiceController.speakDevanagariNonBlocking(reply)
            if (AgentRuntimeState.state.value.isHeyMindWakeWordEnabled) {
                updateLiveNotificationAndHud(
                    title = "TapMind • Ready (\"Hey Mind\" Active 🎙️)",
                    body = reply,
                    badge = "HEY MIND 🎙️",
                    isPaused = false,
                    isRunning = false,
                    showHud = false
                )
                voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 1100L)
            } else {
                runCatching { TapMindAccessibilityService.instance.value?.hideTopHudBar() }
            }
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.IDLE,
                    activeModel = activeTurn1.modelUsed,
                    activeGoal = "Ready • $pipeName",
                    currentStep = 0,
                    liveStatusLine = reply,
                    activeActionBadge = "READY ⚡"
                )
            }
            return null
        }

        // UPFRONT REQUIRED INPUTS & DOCUMENTS GATE (Task start se pehle jo zaroori document/info chahiye, ek baar mangega & permanently save karega!)
        val upfrontProvidedNotes = mutableListOf<String>()
        if (activeTurn1.upfrontInputsRequested.isNotEmpty()) {
            val savedVault = AgentRuntimeState.state.value.savedUserFields
            val savedDocs = AgentRuntimeState.state.value.savedDocuments
            val missingSpecs = activeTurn1.upfrontInputsRequested.map { spec ->
                val existingDoc = savedDocs[spec.key]
                val existingVal = existingDoc?.let { "SAVED_DOCUMENT: ${it.displayName} (${it.mimeType}) | file=${it.localFilePath}" }
                    ?: savedVault[spec.key].orEmpty()
                spec.copy(currentValue = existingVal)
            }.filter { it.currentValue.isBlank() }

            val resolvedFieldsMap = linkedMapOf<String, String>()
            activeTurn1.upfrontInputsRequested.forEach { spec ->
                val existingDoc = savedDocs[spec.key]
                val existing = existingDoc?.let { "SAVED_DOCUMENT: ${it.displayName} (${it.mimeType}) | file=${it.localFilePath}" }
                    ?: savedVault[spec.key].orEmpty()
                if (existing.isNotBlank()) resolvedFieldsMap[spec.key] = existing
            }

            if (missingSpecs.isNotEmpty()) {
                val askHindi = activeTurn1.upfrontInputsReasonHindi.ifBlank {
                    "दोस्त, टास्क बिना रुके पूरा करने के लिए कृपया यह ज़रूरी जानकारी एक बार भरकर स्टार्ट दबाएँ।"
                }
                val deferred = CompletableDeferred<Map<String, String>>()
                pendingUpfrontFieldsDeferred = deferred
                AgentRuntimeState.update {
                    it.copy(
                        status = AgentRunStatus.AWAITING_UPFRONT_INPUTS,
                        liveStatusLine = askHindi,
                        activeActionBadge = "INPUT NEEDED 📝",
                        pendingUpfrontInputs = PendingUpfrontInputPrompt(
                            taskCommand = initialUserCommand,
                            promptTitleHindi = askHindi,
                            fields = missingSpecs
                        )
                    )
                }
                if (!isExecuteModeSilentNow()) {
                    voiceController.speakDevanagariNonBlocking(askHindi)
                }
                val submitted = deferred.await()
                pendingUpfrontFieldsDeferred = null
                AgentRuntimeState.saveUserFieldsToVault(applicationContext, submitted)
                resolvedFieldsMap.putAll(submitted)
                AgentRuntimeState.update { it.copy(pendingUpfrontInputs = null) }
                chatRepository.addSystemMessage(
                    text = "✅ जानकारी सेव हो गई है — अब $pipeName पूरा टास्क बिना रुके खुद करेगा!",
                    badge = "SAVED & STARTING ⚡"
                )
            }

            resolvedFieldsMap.forEach { (k, v) ->
                if (v.isNotBlank()) upfrontProvidedNotes.add("$k=$v")
            }

            // Immediately push the collected/saved info over the EXACT SAME OPEN LIVE PIPE (text-only; Vision on demand)!
            val freshSnap = accessibilityService?.captureScreenSnapshot()
            activeTurn1 = livePipe.sendStepOutcomeAndAwaitNextAction(
                goal = initialUserCommand,
                stepNumber = 1,
                lastActionOutcome = "USER PROVIDED ALL REQUIRED UPFRONT INPUTS: ${upfrontProvidedNotes.joinToString(", ")}. Now execute the full task end-to-end autonomously using `execute_actions`!",
                lastStepSucceeded = true,
                currentPackage = freshSnap?.packageName ?: currentForegroundPkg,
                screenUiCompact = freshSnap?.toFormattedPrompt() ?: initialCompactUi,
                checklistProgress = "",
                failedElementsBlacklist = emptySet(),
                loopWarning = "",
                liveOtpsAndNotifs = accessibilityService?.getLivePhoneDataAndOtpSummary().orEmpty(),
                installedAppsSummaryIfNeeded = "",
                screenshotBitmap = null
            )
        }

        if (accessibilityService == null) {
            closePipeIfEphemeral(livePipe)
            val warnHindi = "टास्क शुरू करने के लिए कृपया एक्सेसिबिलिटी परमिशन ऑन करें।"
            chatRepository.addErrorMessage("Touch & UI Control (Accessibility Service) is currently OFF. $warnHindi")
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.PAUSED,
                    liveStatusLine = warnHindi,
                    activeActionBadge = "PERMISSION NEEDED"
                )
            }
            voiceController.speakDevanagariNonBlocking(warnHindi, flushQueue = true)
            return null
        }

        // Enforce plan on Turn 1 only for multi-step UI automation where AI didn't supply milestones OR an instant direct tool
        val isInstantSingleStepTool = activeTurn1.decision.action in setOf(
            AgentActionType.DIAL_NUMBER,
            AgentActionType.SEND_SMS,
            AgentActionType.SHARE_TEXT,
            AgentActionType.CLIPBOARD_SET,
            AgentActionType.CLIPBOARD_GET,
            AgentActionType.MEDIA_CONTROL,
            AgentActionType.DEVICE_UTILITY,
            AgentActionType.SYSTEM_SETTINGS,
            AgentActionType.PAUSE_FOR_USER
        )
        if (activeTurn1.milestones.isEmpty() && !isInstantSingleStepTool) {
            runCatching {
                val freshSnapForPlan = accessibilityService.captureScreenSnapshot()
                val planEnforcedTurn = livePipe.sendStepOutcomeAndAwaitNextAction(
                    goal = initialUserCommand,
                    stepNumber = 1,
                    lastActionOutcome = "UPFRONT PLAN REQUIRED BEFORE STEP 1: You did not provide a step-by-step `milestones` list yet! First break ORIGINAL_USER_GOAL='$initialUserCommand' into an ordered concrete `milestones` list (2 to 10 clear steps from start to verified finish) AND exact `successCriteria` (exact visible on-screen proof), AND pass your Step 1 `actions` in `execute_actions` now!",
                    lastStepSucceeded = true,
                    currentPackage = freshSnapForPlan.packageName.ifBlank { currentForegroundPkg },
                    screenUiCompact = freshSnapForPlan.toFormattedPrompt().ifBlank { initialCompactUi },
                    checklistProgress = "",
                    failedElementsBlacklist = emptySet(),
                    loopWarning = "",
                    liveOtpsAndNotifs = accessibilityService.getLivePhoneDataAndOtpSummary(),
                    installedAppsSummaryIfNeeded = "",
                    screenshotBitmap = null
                )
                if (planEnforcedTurn.milestones.isNotEmpty() || !planEnforcedTurn.updatedMilestones.isNullOrEmpty()) {
                    activeTurn1 = planEnforcedTurn.copy(
                        milestones = planEnforcedTurn.milestones.ifEmpty {
                            planEnforcedTurn.updatedMilestones.orEmpty()
                        }
                    )
                }
            }.onFailure { err ->
                Log.w(TAG, "Optional Turn-1 plan enforcement skipped: ${err.message}")
            }
        }

        val initialMilestones = activeTurn1.milestones.ifEmpty {
            listOf(
                activeTurn1.decision.thought.ifBlank { "Start: $initialUserCommand" },
                "Verify exact final result on screen for: $initialUserCommand"
            )
        }
        val resolvedCriteria = activeTurn1.successCriteria.ifBlank {
            "Exact requested state for '$initialUserCommand' is visibly confirmed on screen"
        }
        val syntheticPlan = AgentPlanResult(
            goalSummary = initialUserCommand,
            firstSingleStep = initialMilestones.first(),
            steps = initialMilestones,
            initialActionHint = activeTurn1.decision.action.name,
            modelUsed = activeTurn1.modelUsed,
            expectedEndScreen = resolvedCriteria,
            milestones = initialMilestones
        )
        val session = AgentLoopSessionState(
            activeUserCommand = initialUserCommand,
            planResult = syntheticPlan,
            isPlayStoreOnPhone = isPlayStoreOnPhone,
            milestones = initialMilestones.toMutableList(),
            expectedEndScreen = resolvedCriteria,
            livePipe = if (livePipe.isConnected) livePipe else null,
            livePipeBrokenFallenBackToStandard = !livePipe.isConnected
        )
        upfrontProvidedNotes.forEach { session.workingMemoryNotes.add("User Upfront Field: $it") }
        AgentRuntimeState.state.value.savedUserFields.forEach { (k, v) ->
            if (v.isNotBlank()) session.workingMemoryNotes.add("Saved User Field [$k]: $v")
        }
        TapMindErrorMemoryStore.recordTransition(session.appTransitionTrail, currentForegroundPkg)
        if (!isPlayStoreOnPhone) {
            session.unavailableAppsBlacklist.add("Play Store")
            session.unavailableAppsBlacklist.add("com.android.vending")
        }

        val breakdownLines = initialMilestones.mapIndexed { idx, step -> "${idx + 1}. $step" }.joinToString("\n")
        val criteriaSuffix = "\n✓ Verified Done Proof: $resolvedCriteria"
        chatRepository.addPlanMessage(
            planText = "⚡ $pipeName Connected in ${connectMs}ms • Turn 1 in ${activeTurn1.roundTripMs}ms (Goal-Locked • Verified Execution)\n📋 Step-by-Step Plan (${initialMilestones.size} steps — AI can add/remove mid-task):\n$breakdownLines$criteriaSuffix",
            modelUsed = activeTurn1.modelUsed
        )
        // Mirror Gemini 4 Live's self-created Turn-1 plan into the live checklist card visually
        // (does NOT set activePlanExecutionItems so no redundant batch re-launch occurs).
        if (activePlanExecutionItems.isEmpty()) {
            AgentRuntimeState.setTaskPlanItems(
                overview = initialUserCommand.take(80),
                items = listOf(
                    TaskPlanHeadingItem(
                        id = 1,
                        heading = initialUserCommand.take(90),
                        detailedPrompt = initialUserCommand,
                        subTasks = initialMilestones.map { title ->
                            TaskSubStepItem(title = title, isCompleted = false)
                        },
                        status = TaskPlanStatus.RUNNING
                    )
                )
            )
        }

        val totalSteps = session.milestones.size.coerceAtLeast(1)
        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.RUNNING,
                currentStep = 1,
                maxSteps = totalSteps,
                activeModel = activeTurn1.modelUsed,
                liveStatusLine = "⚡ $pipeName (${activeTurn1.roundTripMs}ms): ${activeTurn1.decision.thought}",
                activeActionBadge = "LIVE ⚡ 1/$totalSteps"
            )
        }
        updateLiveNotificationAndHud(
            title = "TapMind • $pipeName Step 1/$totalSteps",
            body = "Connected ${connectMs}ms • Turn 1: ${activeTurn1.roundTripMs}ms",
            badge = "LIVE ⚡",
            isPaused = false,
            isRunning = true,
            progressCurrent = 1,
            progressTotal = totalSteps
        )

        val snapForTurn1 = initialSnap ?: accessibilityService.captureScreenSnapshot()
        val sigForTurn1 = computeUiSignature(snapForTurn1)
        session.previousScreenSignature = sigForTurn1
        session.previousElementLabels = snapForTurn1.elements.map { it.label.lowercase().trim() }.toSet()
        session.lastTurnHadVisualInspection = activeTurn1.usedVisionTool

        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) {
            return session
        }

        // Never let Turn 1 lazily pause or prematurely finish!
        val guardedTurn1Decision = guardLivePipeDecision(session, snapForTurn1, activeTurn1.decision)
        if (guardedTurn1Decision == null) {
            session.stepNum++
            startLiveVideoStreamer(session, accessibilityService)
            return session
        }

        val shouldExit = recordAndExecuteGuardedDecision(
            session = session,
            liveA11y = accessibilityService,
            snapshot = snapForTurn1,
            currentSignature = sigForTurn1,
            decision = guardedTurn1Decision
        )
        if (shouldExit) {
            session.liveVideoStreamJob?.cancel()
            closePipeIfEphemeral(session.livePipe)
            session.livePipe = null
            return null
        }
        // Start Demo Max change-driven live vision stream when Demo Max mode is toggled ON!
        startLiveVideoStreamer(session, accessibilityService)
        LongTaskCheckpointStore.save(
            applicationContext,
            buildCheckpointFromSession(session, status = LongTaskCheckpoint.STATUS_RUNNING)
        )
        return session
    }

    private suspend fun captureAnnotatedTurnScreenshot(
        a11y: TapMindAccessibilityService?,
        snapshot: ScreenUiSnapshot?,
        banner: String
    ): Bitmap? {
        if (a11y == null || snapshot == null || snapshot.isOwnTapMindAppScreen) {
            return null
        }
        val rawBmp = a11y.captureScreenBitmap(
            maxDimPx = 720,
            hideHudDuringCapture = true,
            waitForCooldownIfNeeded = true
        ) ?: return null
        val annotated = a11y.createAnnotatedElementsBitmap(
            rawScreenshot = rawBmp,
            snapshot = snapshot,
            sliceBannerText = banner
        ) ?: rawBmp
        if (annotated !== rawBmp) {
            runCatching { rawBmp.recycle() }
        }
        return annotated
    }

    /**
     * Demo Max Change-Driven Live Video Streamer:
     * Streams crisp `#ID`-annotated screen frames via `realtimeInput.mediaChunks` ONLY when
     * `isDemoMaxStreamingEnabled` is true, outside AI turn round-trips, respecting Android's
     * hardware `takeScreenshot()` cooldown (~1.15s), and deduplicating static unchanged screens.
     */
    private fun startLiveVideoStreamer(
        session: AgentLoopSessionState,
        a11y: TapMindAccessibilityService
    ) {
        session.liveVideoStreamJob?.cancel()
        session.liveVideoStreamJob = null
        if (!AgentRuntimeState.state.value.isDemoMaxStreamingEnabled ||
            session.livePipe?.supportsLiveVideoStream != true
        ) {
            return
        }
        session.liveVideoStreamJob = serviceScope.launch(Dispatchers.IO) {
            var lastFrameFp = 0L
            var lastEventMarker = -1L
            while (isActive &&
                AgentRuntimeState.state.value.isDemoMaxStreamingEnabled &&
                session.livePipe?.isConnected == true
            ) {
                delay(350L)
                if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) continue
                if (session.awaitingAiTurnResponse) continue
                if (TapMindAccessibilityService.isSyntheticAiTouchWindowActive()) continue
                val sinceLastShot = System.currentTimeMillis() - a11y.getLastScreenshotTimestampMs()
                if (sinceLastShot in 0L until 1150L) continue

                val snap = runCatching { a11y.captureScreenSnapshot() }.getOrNull() ?: continue
                if (snap.isOwnTapMindAppScreen || snap.isSensitiveScreen) continue
                val marker = a11y.captureUiEventMarker()
                val rawBmp = a11y.captureScreenBitmap(
                    maxDimPx = 640,
                    hideHudDuringCapture = true,
                    waitForCooldownIfNeeded = false
                ) ?: continue

                var annotatedBmp: Bitmap? = null
                try {
                    val fp = computeBitmapSampleFingerprint(rawBmp)
                    if (fp == lastFrameFp && marker == lastEventMarker) {
                        continue
                    }
                    lastFrameFp = fp
                    lastEventMarker = marker

                    annotatedBmp = a11y.createAnnotatedElementsBitmap(
                        rawScreenshot = rawBmp,
                        snapshot = snap,
                        sliceBannerText = "DEMO MAX LIVE STREAM"
                    ) ?: rawBmp

                    val baos = ByteArrayOutputStream()
                    annotatedBmp.compress(Bitmap.CompressFormat.JPEG, 52, baos)
                    val jpegBytes = baos.toByteArray()
                    if (jpegBytes.isNotEmpty()) {
                        session.livePipe?.pushLiveVideoFrame(jpegBytes)
                        AgentRuntimeState.update {
                            it.copy(demoMaxLiveFramesSentCount = it.demoMaxLiveFramesSentCount + 1)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    Log.w(TAG, "Demo Max live frame stream warning: ${err.message}")
                } finally {
                    if (annotatedBmp != null && annotatedBmp !== rawBmp) {
                        runCatching { annotatedBmp.recycle() }
                    }
                    runCatching { rawBmp.recycle() }
                }
            }
        }
    }

    private fun computeBitmapSampleFingerprint(bmp: Bitmap): Long {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return 0L
        var hash = -3750763034362895579L
        val grid = 10
        for (gy in 1 until grid) {
            val y = ((h * gy) / grid).coerceIn(0, h - 1)
            for (gx in 1 until grid) {
                val x = ((w * gx) / grid).coerceIn(0, w - 1)
                val px = bmp.getPixel(x, y)
                // Quantize slightly so minor anti-aliasing/clock compression noise doesn't cause false churn
                val quantized = ((px shr 4) and 0x0F0F0F).toLong()
                hash = (hash xor quantized) * 1099511628211L
            }
        }
        return hash
    }

    /**
     * Minimal sanity guard:
     * NEVER allows Turn 1 `finish_task` before executing any step, and NEVER allows finishing while still
     * sitting on TapMind's own app or the home launcher (unless the user explicitly asked for Home/Close).
     */
    private fun guardLivePipeDecision(
        session: AgentLoopSessionState,
        snapshot: ScreenUiSnapshot,
        decision: AgentActionDecision
    ): AgentActionDecision? {
        val goalAsksHomeOrClose = session.activeUserCommand.contains("home", ignoreCase = true) ||
            session.activeUserCommand.contains("close", ignoreCase = true)
        val isOwnOrLauncher = snapshot.isOwnTapMindAppScreen ||
            snapshot.packageName.contains("launcher", ignoreCase = true)
        if (decision.action == AgentActionType.DONE &&
            (session.stepNum <= 1 || (isOwnOrLauncher && !goalAsksHomeOrClose))
        ) {
            session.lastStepVerificationSummary =
                "PREMATURE FINISH REJECTED: Step ${session.stepNum} on ${snapshot.packageName} — Goal '${session.activeUserCommand}' is NOT complete yet! Execute your planned milestones step by step and verify each step first."
            session.lastStepConfirmedSuccess = false
            session.forceVisualAuditNextTurn = true
            return null
        }
        return decision
    }

    /**
     * Applies dynamic mid-task plan edits from AI (`addMilestones`, `removeMilestoneIndices`, or `updatedMilestones`)
     * cleanly while keeping already-verified `[✓]` milestones intact so AI adapts without drifting off-goal!
     */
    private suspend fun applyDynamicPlanEdits(
        session: AgentLoopSessionState,
        addMilestones: List<String>,
        removeMilestoneIndices: List<Int>,
        updatedRemainingSteps: List<String>?,
        planChangeReason: String,
        allowRemovingCurrentActive: Boolean
    ) {
        val changeLog = mutableListOf<String>()
        val activeIdxBeforeRemoval = session.milestones.indices.firstOrNull { it !in session.completedMilestones }

        // 1. Remove unnecessary uncompleted milestones (highest index first to preserve lower indices!)
        //    Never allow silently deleting the active unverified milestone when previous step failed!
        val validRemovals = removeMilestoneIndices
            .distinct()
            .filter { idx ->
                idx in session.milestones.indices &&
                    idx !in session.completedMilestones &&
                    (allowRemovingCurrentActive || idx != activeIdxBeforeRemoval)
            }
            .sortedDescending()
        if (validRemovals.isNotEmpty() && session.milestones.size - validRemovals.size >= 1) {
            val removedLabels = mutableListOf<String>()
            for (rmIdx in validRemovals) {
                removedLabels.add("#$rmIdx ${session.milestones[rmIdx]}")
                session.milestones.removeAt(rmIdx)
                val shiftedCompleted = session.completedMilestones.map { c ->
                    if (c > rmIdx) c - 1 else c
                }.toSet()
                session.completedMilestones.clear()
                session.completedMilestones.addAll(shiftedCompleted)
            }
            changeLog.add("➖ Removed: ${removedLabels.reversed().joinToString(", ")}")
        }

        // 2. Replace remaining uncompleted steps if AI supplied updatedRemainingSteps
        val cleanedUpdated = updatedRemainingSteps?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
        if (cleanedUpdated.isNotEmpty()) {
            val completedList = session.milestones.filterIndexed { idx, _ -> idx in session.completedMilestones }
            session.milestones.clear()
            session.milestones.addAll(completedList)
            session.milestones.addAll(cleanedUpdated)
            session.completedMilestones.clear()
            for (i in completedList.indices) {
                session.completedMilestones.add(i)
            }
            session.checklistExhaustedAuditDoneAtCount = -1
            changeLog.add("🔄 Updated remaining steps (${cleanedUpdated.size})")
        }

        // 3. Add/insert newly discovered necessary steps right at the active milestone position
        val cleanedAdds = addMilestones.map { it.trim() }.filter { it.isNotBlank() }.filterNot { newStep ->
            session.milestones.any { it.equals(newStep, ignoreCase = true) }
        }
        if (cleanedAdds.isNotEmpty()) {
            val insertIdx = session.milestones.indices
                .firstOrNull { it !in session.completedMilestones }
                ?: session.milestones.size
            session.milestones.addAll(insertIdx, cleanedAdds)
            val shiftedCompleted = session.completedMilestones.map { c ->
                if (c >= insertIdx) c + cleanedAdds.size else c
            }.toSet()
            session.completedMilestones.clear()
            session.completedMilestones.addAll(shiftedCompleted)
            session.checklistExhaustedAuditDoneAtCount = -1
            changeLog.add("➕ Added: ${cleanedAdds.joinToString(", ")}")
        }

        if (changeLog.isNotEmpty()) {
            val reasonPart = if (planChangeReason.isNotBlank()) " ($planChangeReason)" else ""
            chatRepository.addSystemMessage(
                text = "📋 Live Plan Adjusted$reasonPart:\n${changeLog.joinToString("\n")}\n${formatChecklistProgressSummary(session)}",
                badge = "PLAN UPDATED 📋"
            )
        }
    }

    private fun formatChecklistProgressSummary(session: AgentLoopSessionState): String {
        if (session.milestones.isEmpty()) return ""
        val activeIdx = session.milestones.indices.firstOrNull { it !in session.completedMilestones }
        val listStr = session.milestones.mapIndexed { idx, label ->
            val icon = when {
                idx in session.completedMilestones -> "[✓]"
                idx == activeIdx -> "[🔄 ACTIVE]"
                else -> "[ ]"
            }
            "#$idx $icon $label"
        }.joinToString("\n")
        val exhaustedHint = if (activeIdx == null) {
            "\n⚠️ ALL ${session.milestones.size} PLANNED STEPS ARE [✓] COMPLETE — CHECK CURRENT STATUS ON LIVE SCREEN vs GOAL! If goal is NOT 100% done yet, create new continuation steps (`addMilestones`) right from here and continue!"
        } else {
            "\nACTIVE_STEP_LOCK: Complete & verify #$activeIdx BEFORE advancing to any later step!"
        }
        return if (session.expectedEndScreen.isNotBlank()) {
            "$listStr$exhaustedHint\nSUCCESS_CRITERIA: ${session.expectedEndScreen}"
        } else {
            "$listStr$exhaustedHint"
        }
    }

    private fun buildExhaustedChecklistStatusCheckPrompt(
        session: AgentLoopSessionState,
        snapshot: ScreenUiSnapshot
    ): String {
        val doneList = session.milestones.mapIndexedNotNull { idx, label ->
            if (idx in session.completedMilestones) "#$idx [✓] $label" else null
        }.joinToString(" | ")
        val recentActions = session.actionHistory.takeLast(5).joinToString(" -> ")
        val memNotes = session.workingMemoryNotes.takeLast(4).joinToString("; ")
        return buildString {
            append("🔍 MANDATORY EXHAUSTED-STEPS STATUS CHECK: All ${session.milestones.size} currently planned milestones are marked [✓]! ")
            append("Check carefully what has actually been done so far vs LIVE_SCREEN_UI + Screenshot and ORIGINAL_USER_GOAL='${session.activeUserCommand}' (SUCCESS_CRITERIA='${session.expectedEndScreen}').\n")
            if (doneList.isNotBlank()) append("Completed milestones: [$doneList]\n")
            if (recentActions.isNotBlank()) append("Recent executed actions: $recentActions\n")
            if (memNotes.isNotBlank()) append("Findings so far: $memNotes\n")
            append("Current open screen: ${snapshot.packageName}.\n")
            append("DECIDE HONESTLY: Is EVERY requirement of the goal 100% completed and visible on screen right now? ")
            append("If NOT done yet, DO NOT quit and DO NOT fake `finish_task` — immediately create new continuation steps from this exact current screen using `addMilestones` (or `updatedRemainingSteps`) AND execute the next step!")
        }
    }

    private suspend fun runContinuousExecutionLoop(session: AgentLoopSessionState) {
        val scope = serviceScope
        while (scope.isActive) {
            while (AgentRuntimeState.state.value.status == AgentRunStatus.PAUSED && scope.isActive) {
                delay(200L)
            }
            if (!scope.isActive || AgentRuntimeState.state.value.status == AgentRunStatus.IDLE) {
                break
            }

            if (session.stepNum % 40 == 0) {
                acquireLongTaskWakeLock(forceRefresh = true)
            }

            val liveA11y = TapMindAccessibilityService.instance.value
            if (liveA11y == null) {
                delay(300L)
                continue
            }

            try {
                val shouldExitLoop = executeSingleLoopIteration(session, liveA11y)
                if (shouldExitLoop) {
                    break
                }
            } catch (stepCancel: CancellationException) {
                throw stepCancel
            } catch (stepErr: Throwable) {
                if (stepErr is OutOfMemoryError) {
                    System.gc()
                }
                session.consecutiveEngineErrorCount++
                val errSummary = stepErr.message?.takeIf { it.isNotBlank() } ?: stepErr.javaClass.simpleName
                Log.w(TAG, "Step ${session.stepNum} error (${session.consecutiveEngineErrorCount}/6): $errSummary")
                if (session.consecutiveEngineErrorCount >= 6) {
                    val stopReason = "लगातार एरर के कारण टास्क पॉज़ किया गया: ${errSummary.take(100)}"
                    val cp = buildCheckpointFromSession(
                        session = session,
                        status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                        interruptReason = stopReason
                    )
                    LongTaskCheckpointStore.save(applicationContext, cp)
                    AgentRuntimeState.setLastTaskError("Step ${session.stepNum}: $stopReason")
                    val failCardIdx = if (activePlanExecutionIdx >= 0) activePlanExecutionIdx
                        else if (AgentRuntimeState.state.value.taskPlanItems.isNotEmpty()) 0 else -1
                    if (failCardIdx >= 0) {
                        AgentRuntimeState.markTaskPlanItemFailed(failCardIdx)
                    }
                    val loopFailNote = "Execute Mode PAUSED on repeated error at Step ${session.stepNum}: ${errSummary.take(120)}"
                    AgentRuntimeState.appendPlanExecuteSyncNote(loopFailNote)
                    com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory(loopFailNote)
                    runCatching {
                        chatRepository.addErrorMessage("⚠️ $stopReason (Step ${session.stepNum}) — ▶ Resume से दुबारा चलाएँ।")
                    }
                    pauseExecution(
                        reason = "$stopReason — ▶ Resume दबाएँ",
                        speakAloud = false
                    )
                    if (!isExecuteModeSilentNow()) {
                        speakTaskStatusOnSpeaker("लगातार एरर की वजह से टास्क रुक गया है।", flushQueue = true)
                    }
                    postTaskInterruptedAlertNotification(
                        goal = session.activeUserCommand,
                        reasonHindi = stopReason,
                        stepNum = session.stepNum
                    )
                    break
                }
                delay((session.consecutiveEngineErrorCount * 1000L).coerceAtMost(5000L))
            }
        }
    }

    private suspend fun executeSingleLoopIteration(
        session: AgentLoopSessionState,
        liveA11y: TapMindAccessibilityService
    ): Boolean {
        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false
        val settledSnap = prepareSnapshotAndRunProactiveFixes(liveA11y) ?: return false
        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false

        // NANOBROWSER-STYLE SMART TEXT-FIRST + AUTO-VISION:
        // 1. Use the properly settled live Accessibility UI tree.
        // 2. Auto-attach an annotated Vision screenshot whenever visual verification is valuable
        //    (previous step failed, stuck/identical screen, sparse/unlabeled icons, every 4th step,
        //    OR when a mandatory Final Visual Verification Audit is active!).
        val snapshot = settledSnap

        TapMindErrorMemoryStore.recordTransition(session.appTransitionTrail, snapshot.packageName)
        val pingPongReport = TapMindErrorMemoryStore.detectAppPingPongLoop(
            trail = session.appTransitionTrail,
            currentPackage = snapshot.packageName
        )

        val currentSignature = computeUiSignature(snapshot)
        if (currentSignature == session.previousScreenSignature && session.stepNum > 1) {
            session.identicalScreenCount++
            session.errorOrStuckStrikeCount++
            // Only blacklist after 2+ repeated failed taps on the exact same element (never on a single slow-load/focus click!)
            if (session.sameTargetClickRepeatCount >= 2) {
                if (!session.lastClickedElementLabel.isNullOrBlank()) {
                    session.failedElementsBlacklist.add("'${session.lastClickedElementLabel}' in ${session.lastClickedPackage}")
                }
                if (session.lastClickedElementId != null) {
                    session.failedElementsBlacklist.add("#${session.lastClickedElementId} in ${session.lastClickedPackage}")
                }
            }
        } else {
            session.identicalScreenCount = 0
            session.rejectedLazyPauseCountOnScreen = 0
            // Keep failedElementsBlacklist scoped by package name so bouncing between apps never wipes failed element memory!
        }
        if (pingPongReport.detected &&
            (session.errorOrStuckStrikeCount >= 1 || session.identicalScreenCount >= 1 || session.failedElementsBlacklist.isNotEmpty())
        ) {
            val loopNote = pingPongReport.summary
            if (session.failedApproachesInSession.none { it == loopNote }) {
                session.failedApproachesInSession.add(loopNote)
                if (session.failedApproachesInSession.size > 10) session.failedApproachesInSession.removeAt(0)
                TapMindErrorMemoryStore.recordFailure(
                    context = applicationContext,
                    packageName = snapshot.packageName,
                    failureNote = loopNote
                )
            }
            session.forceVisualAuditNextTurn = true
        }
        session.previousScreenSignature = currentSignature

        val allPlannedStepsExhausted = session.milestones.isNotEmpty() &&
            session.milestones.indices.all { it in session.completedMilestones }
        val triggerExhaustedStatusCheckNow = allPlannedStepsExhausted &&
            session.checklistExhaustedAuditDoneAtCount != session.completedMilestones.size
        if (triggerExhaustedStatusCheckNow) {
            session.checklistExhaustedAuditDoneAtCount = session.completedMilestones.size
            session.forceVisualAuditNextTurn = true
            session.lastStepVerificationSummary = buildExhaustedChecklistStatusCheckPrompt(session, snapshot)
            chatRepository.addStepMessage(
                stepNumber = session.stepNum,
                thought = "🔍 Status Check: अभी तक के सारे ${session.milestones.size} स्टेप पूरे हो चुके हैं — AI चेक कर रहा है कि पूरा टास्क सच में पूरा हुआ या आगे के नए स्टेप जोड़ने हैं।",
                actionBadge = "STATUS CHECK 🔍"
            )
        }

        val forceVisualNow = session.forceVisualAuditNextTurn
        session.forceVisualAuditNextTurn = false
        val isDemoMaxStreaming = AgentRuntimeState.state.value.isDemoMaxStreamingEnabled
        // Automatic Vision fallback ONLY on forced audit, 0 UI elements, >= 2 identical screens, or Demo Max Live streaming.
        val attachVisionScreenshot = forceVisualNow ||
            snapshot.elements.isEmpty() ||
            session.identicalScreenCount >= 2 ||
            (isDemoMaxStreaming && !snapshot.isOwnTapMindAppScreen)
        val fullPageSliceScreenshots: List<Pair<String, Bitmap>> = if (attachVisionScreenshot) {
            val rawBmp = liveA11y.captureScreenBitmap(
                maxDimPx = 720,
                hideHudDuringCapture = true,
                waitForCooldownIfNeeded = true
            )
            val sliceBanner = when {
                forceVisualNow -> "STATUS & VERIFICATION AUDIT"
                isDemoMaxStreaming -> "DEMO MAX LIVE • STEP ${session.stepNum}"
                else -> "LIVE VIEWPORT"
            }
            val annotated = liveA11y.createAnnotatedElementsBitmap(
                rawScreenshot = rawBmp,
                snapshot = snapshot,
                sliceBannerText = sliceBanner
            ) ?: rawBmp
            if (annotated !== rawBmp) {
                runCatching { rawBmp?.recycle() }
            }
            if (annotated != null) listOf(sliceBanner to annotated) else emptyList()
        } else {
            emptyList()
        }

        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) {
            fullPageSliceScreenshots.forEach { (_, bmp) -> runCatching { bmp.recycle() } }
            return false
        }

        val baseLoopWarning = buildActiveLoopWarning(session, snapshot.packageName)
        val activeLoopWarning = if (allPlannedStepsExhausted) {
            buildString {
                if (baseLoopWarning.isNotBlank()) append(baseLoopWarning).append('\n')
                append(buildExhaustedChecklistStatusCheckPrompt(session, snapshot))
            }
        } else {
            baseLoopWarning
        }
        val elapsedMins = ((System.currentTimeMillis() - session.taskStartTimeMs) / 60_000L).coerceAtLeast(0L)
        val elapsedBadgeSuffix = if (elapsedMins > 0) " • ${elapsedMins}m" else ""
        val (curStep, totalSteps) = currentStepProgress(session)
        val modeLabel = when {
            forceVisualNow -> "Audit"
            isDemoMaxStreaming -> "DemoMax⚡"
            attachVisionScreenshot -> "Vision"
            else -> "Turbo"
        }

        AgentRuntimeState.update {
            it.copy(
                currentStep = curStep,
                maxSteps = totalSteps,
                liveStatusLine = "Thinking ($curStep/$totalSteps): ${snapshot.packageName.substringAfterLast('.')} (${snapshot.elements.size} UI)",
                activeActionBadge = "THINKING • $curStep/$totalSteps"
            )
        }
        updateLiveNotificationAndHud(
            title = "TapMind • Thinking $curStep/$totalSteps$elapsedBadgeSuffix",
            body = "${snapshot.packageName.substringAfterLast('.')} (${snapshot.elements.size} UI)",
            badge = "THINKING • $curStep/$totalSteps",
            isPaused = false,
            isRunning = true,
            progressCurrent = curStep,
            progressTotal = totalSteps
        )

        // Zero auto installed-apps dump and zero auto X-Ray manifest scan — both are now ON-DEMAND skills!
        val liveAppsSummary = ""
        val livePhoneNotifAndOtps = liveA11y.getLivePhoneDataAndOtpSummary()
        val lastActionWarning = if (!session.lastStepConfirmedSuccess && session.identicalScreenCount >= 1) {
            "NO_UI_CHANGE"
        } else {
            ""
        }
        val recentToast = liveA11y.getRecentToastSummary()
        val formattedElementsWithDiff = snapshot.toFormattedPrompt(
            previousElementLabels = session.previousElementLabels,
            lastActionWarning = lastActionWarning,
            lastToast = recentToast
        )
        session.previousElementLabels = snapshot.elements.map { el ->
            "${el.viewIdName.lowercase()}|${el.label.lowercase().trim()}|${el.className.substringAfterLast('.').lowercase()}"
        }.toSet()

        val activePipe = session.livePipe ?: acquireOrReusePersistentTaskPipe(
            endpoint = AiProviderConfigStore.resolveTaskGeminiEndpoint(),
            forceLiveWebSocket = true
        )?.also { session.livePipe = it }
            ?: throw IllegalStateException(com.example.ai.GeminiTaskLiveWebSocketEngine.missingGeminiTaskKeyGuidanceHindi())

        // Strictly sequential: Task 1 runs undisturbed until verified completion before any queued task starts.
        val baseLastOutcome = session.lastStepVerificationSummary.ifBlank {
            session.actionHistory.lastOrNull().orEmpty()
        }
        val drainedLiveUpdates = buildList {
            while (true) {
                val u = session.pendingMidTaskUpdates.poll() ?: break
                if (u.isNotBlank()) add(u)
            }
        }
        if (drainedLiveUpdates.isNotEmpty()) {
            session.midTaskWakeRequested = false
            val itemsNow = AgentRuntimeState.state.value.taskPlanItems
            if (itemsNow.isNotEmpty()) {
                val idxNow = activePlanExecutionIdx.coerceIn(0, itemsNow.lastIndex)
                val refreshedGoal = buildFullSavedPlanPromptForExecute(
                    items = itemsNow,
                    activeIndex = idxNow,
                    overview = AgentRuntimeState.state.value.taskPlanOverview
                )
                if (refreshedGoal.isNotBlank()) {
                    session.activeUserCommand = refreshedGoal
                }
            }
        }
        val baseWithLiveUpdates = if (drainedLiveUpdates.isNotEmpty()) {
            drainedLiveUpdates.joinToString("\n\n") + if (baseLastOutcome.isNotBlank()) "\n\n$baseLastOutcome" else ""
        } else {
            baseLastOutcome
        }
        val effectiveLastActionOutcome = if (activePipe.needsContextRehydrate) {
            val brief = buildRollingTaskContinuityBrief(session)
            activePipe.markContextRehydrated()
            if (baseWithLiveUpdates.isBlank()) brief else "$brief\n$baseWithLiveUpdates"
        } else {
            baseWithLiveUpdates
        }

        val rawDecision = try {
            var liveTurn: LiveTurnDecision? = null
            var lastPipeErr: Throwable? = null
            for (attempt in 1..2) {
                if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false
                try {
                    session.awaitingAiTurnResponse = true
                    if (!activePipe.isConnected) {
                        activePipe.connect()
                    }
                    liveTurn = activePipe.sendStepOutcomeAndAwaitNextAction(
                        goal = session.activeUserCommand,
                        stepNumber = session.stepNum,
                        lastActionOutcome = effectiveLastActionOutcome,
                        lastStepSucceeded = session.lastStepConfirmedSuccess,
                        currentPackage = snapshot.packageName,
                        screenUiCompact = formattedElementsWithDiff,
                        checklistProgress = formatChecklistProgressSummary(session),
                        failedElementsBlacklist = session.failedElementsBlacklist,
                        loopWarning = activeLoopWarning,
                        liveOtpsAndNotifs = livePhoneNotifAndOtps,
                        installedAppsSummaryIfNeeded = liveAppsSummary,
                        screenshotBitmap = fullPageSliceScreenshots.firstOrNull()?.second
                    )
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastPipeErr = t
                    Log.w(TAG, "${activePipe.pipeLabel} attempt $attempt failed on Step ${session.stepNum}: ${t.message}")
                    if (attempt < 2) {
                        runCatching { activePipe.close() }
                        delay(300L)
                        runCatching {
                            activePipe.connect()
                            AgentRuntimeState.update {
                                it.copy(
                                    isTaskLiveWsConnected = true,
                                    taskLiveWsModel = extractConnectedModelFromPipe(activePipe)
                                )
                            }
                        }
                    }
                } finally {
                    session.awaitingAiTurnResponse = false
                }
            }
            val resolvedTurn = liveTurn ?: throw (lastPipeErr ?: IllegalStateException("${activePipe.pipeLabel} lost connection"))
            session.consecutiveEngineErrorCount = 0
            session.lastTurnHadVisualInspection = attachVisionScreenshot || resolvedTurn.usedVisionTool
            if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false
            if (resolvedTurn.successCriteria.isNotBlank()) {
                session.expectedEndScreen = resolvedTurn.successCriteria
            }
            AgentRuntimeState.update {
                it.copy(
                    isTaskLiveWsConnected = true,
                    activeModel = resolvedTurn.modelUsed,
                    liveStatusLine = "⚡ ${activePipe.pipeLabel} (${resolvedTurn.roundTripMs}ms): ${resolvedTurn.decision.thought}",
                    activeActionBadge = "LIVE ⚡ ${resolvedTurn.roundTripMs}ms"
                )
            }
            resolvedTurn.decision
        } catch (ce: CancellationException) {
            throw ce
        } catch (liveErr: Throwable) {
            session.consecutiveEngineErrorCount++
            val errDesc = liveErr.message?.takeIf { it.isNotBlank() } ?: liveErr.javaClass.simpleName
            Log.w(TAG, "${activePipe.pipeLabel} transient error (${session.consecutiveEngineErrorCount}/6) on Step ${session.stepNum}: $errDesc")
            if (session.consecutiveEngineErrorCount >= 6) {
                val pauseMsg = "Gemini 4 Live कनेक्शन बार-बार टूटा ($errDesc) — ▶ Resume दबाकर वहीं से आगे बढ़ाएँ"
                val cp = buildCheckpointFromSession(
                    session = session,
                    status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                    interruptReason = pauseMsg
                )
                LongTaskCheckpointStore.save(applicationContext, cp)
                runCatching {
                    chatRepository.addErrorMessage("⚠️ $pauseMsg (Step ${session.stepNum})")
                }
                pauseExecution(reason = pauseMsg, speakAloud = false)
                postTaskInterruptedAlertNotification(
                    goal = session.activeUserCommand,
                    reasonHindi = pauseMsg,
                    stepNum = session.stepNum
                )
                return false
            }
            val backoffMs = when (session.consecutiveEngineErrorCount) {
                1 -> 500L
                2 -> 1500L
                3 -> 3000L
                else -> 5000L
            }
            updateLiveNotificationAndHud(
                title = "TapMind • Reconnecting (${session.consecutiveEngineErrorCount}/6) 🔄",
                body = "Gemini 4 Live फिर जुड़ रहा है: ${errDesc.take(70)}",
                badge = "RETRY ${session.consecutiveEngineErrorCount}/6",
                isPaused = false,
                isRunning = true
            )
            runCatching { activePipe.close() }
            delay(backoffMs)
            runCatching {
                activePipe.connect()
                AgentRuntimeState.update {
                    it.copy(
                        isTaskLiveWsConnected = true,
                        taskLiveWsModel = extractConnectedModelFromPipe(activePipe),
                        liveStatusLine = "🔄 ${activePipe.pipeLabel} reconnected — continuing Step ${session.stepNum}..."
                    )
                }
            }
            return false
        } finally {
            fullPageSliceScreenshots.forEach { (_, bmp) ->
                runCatching { bmp.recycle() }
            }
        }

        // CRITICAL PAUSE/STOP GUARD: If user pressed Pause or Close while AI was thinking, abort immediately!
        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) {
            return false
        }

        val decision = guardLivePipeDecision(session, snapshot, rawDecision) ?: return false

        if (decision.action == AgentActionType.BACK) {
            session.errorOrStuckStrikeCount++
            if (!session.lastClickedElementLabel.isNullOrBlank()) {
                session.failedElementsBlacklist.add("'${session.lastClickedElementLabel}' in ${session.lastClickedPackage}")
            }
            if (session.lastClickedElementId != null) {
                session.failedElementsBlacklist.add("#${session.lastClickedElementId} in ${session.lastClickedPackage}")
            }
        }

        return recordAndExecuteGuardedDecision(session, liveA11y, snapshot, currentSignature, decision)
    }

    /**
     * System-level loading barrier before taking the screenshot for AI:
     * If Chrome, a web link, or an app is currently loading (`isScreenStillLoading`),
     * automatically waits up to 6.5s (`awaitChromeOrAppLoadSettled`, abortable immediately on Pause/Close)
     * until 2 consecutive settled non-loading frames render so AI never hallucinates on a half-loaded screen!
     */
    private suspend fun prepareSnapshotAndRunProactiveFixes(
        liveA11y: TapMindAccessibilityService
    ): ScreenUiSnapshot? {
        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return null
        val timeSinceUserTouch = System.currentTimeMillis() - liveA11y.lastUserInteractionTimestamp
        if (timeSinceUserTouch in 0..450L) {
            updateLiveNotificationAndHud(
                title = "TapMind • User Touch Active",
                body = "आप स्क्रीन टच कर रहे हैं — TapMind साथ चल रहा है...",
                badge = "USER TOUCH",
                isPaused = false,
                isRunning = true
            )
            delay(75L)
        }
        val initialSnap = liveA11y.captureScreenSnapshot()
        if (!initialSnap.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(initialSnap)) {
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = "⏳ पेज/ऐप पूरा लोड होने का इंतज़ार कर रहा हूँ...",
                    activeActionBadge = "LOADING WAIT ⏳"
                )
            }
            updateLiveNotificationAndHud(
                title = "TapMind • Waiting for Proper Load ⏳",
                body = "स्क्रीन पूरा लोड होने का इंतज़ार कर रहा हूँ ताकि सही रिजल्ट दिखे...",
                badge = "LOADING ⏳",
                isPaused = false,
                isRunning = true
            )
            return liveA11y.awaitChromeOrAppLoadSettled(
                maxWaitMs = 5200L,
                shouldAbort = { AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING }
            )
        }
        return initialSnap
    }

    private fun buildActiveLoopWarning(session: AgentLoopSessionState, packageName: String): String {
        val pingPong = TapMindErrorMemoryStore.detectAppPingPongLoop(session.appTransitionTrail, packageName)
        return buildString {
            if (hasScrollLoopOrOscillation(session.recentScrollDirections, session.consecutiveScrollCount) ||
                session.consecutiveScrollCount >= 2
            ) {
                append("CRITICAL SCROLL LOOP WARNING (${session.consecutiveScrollCount} consecutive scrolls: ${session.recentScrollDirections.takeLast(4).joinToString("->")} in $packageName): ")
                append("STOP SCROLLING IMMEDIATELY! Do NOT scroll UP/DOWN again! ")
                append("Inspect the visible #elementId numbers AND color boxes on the 1440px screenshot right now and CLICK `#id` (even under TEXT items) or use `TAP_XY(x,y)` directly, or press BACK / type search!")
            }
            if (pingPong.detected) {
                if (isNotEmpty()) append('\n')
                append("APP_LOOP_ALERT: ${pingPong.summary} ")
                append("STOP closing/reopening or bouncing back and forth! Solve on this screen first (inspect_screen_vision, TAP_XY coordinates, SCROLL, or Search), OR switch cleanly to a reliable ALTERNATE OPTION/SOURCE (other installed app via check_installed_apps, web browser/URL, web_search_live, Direct APIs/SMS/Share) and avoid returning to the broken route.")
            }
            if (session.sameTargetClickRepeatCount >= 2 || session.identicalScreenCount >= 2) {
                if (isNotEmpty()) append('\n')
                append("You already tried '${session.lastClickedElementLabel ?: "element #${session.lastClickedElementId}"}' in $packageName multiple times and the screen did NOT advance! ")
                append("Try a different element, inspect_screen_vision + TAP_XY on the visual icon, SCROLL(text=...), OPEN_ACTIVITY, or switch cleanly to an alternate source.")
            } else if (session.identicalScreenCount == 1 && session.consecutiveScrollCount == 0) {
                append("Note: Screen looked similar after last action. Verify whether it is still loading (use wait_and_watch) or needs a different control.")
            }
            if (session.failedApproachesInSession.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append("FAILED_APPROACHES_THIS_TASK: ${session.failedApproachesInSession.takeLast(4).joinToString(" | ")}")
            }
            if (pingPong.detected || session.errorOrStuckStrikeCount >= 2) {
                val mem = TapMindErrorMemoryStore.formatMemorySummaryForAi(applicationContext)
                if (mem.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(mem)
                }
            }
        }
    }

    private suspend fun recordAndExecuteGuardedDecision(
        session: AgentLoopSessionState,
        liveA11y: TapMindAccessibilityService,
        snapshot: ScreenUiSnapshot,
        currentSignature: String,
        decision: AgentActionDecision
    ): Boolean {
        val stepNum = session.stepNum
        val activeUserCommand = session.activeUserCommand

        // 1. Save any newly extracted memory note (OTP, number, result, fact) into AI Working Memory
        if (!decision.extractedMemoryNote.isNullOrBlank() &&
            !session.workingMemoryNotes.contains(decision.extractedMemoryNote)
        ) {
            session.workingMemoryNotes.add(decision.extractedMemoryNote)
        }

        // 2. Fetch On-Demand Deep App X-Ray if the AI requested specific app(s) on this step
        val newlyRequestedApps = buildList {
            addAll(decision.requestDeepAppInfo)
            if (decision.action == AgentActionType.INSPECT_APP && !decision.appNameOrPackage.isNullOrBlank()) {
                add(decision.appNameOrPackage)
            }
        }.filter { it.isNotBlank() && !session.requestedDeepAppXRayMap.containsKey(it.lowercase()) }.distinct()

        if (newlyRequestedApps.isNotEmpty()) {
            val xRay = AppLauncherHelper.getDeepAppXRayInfo(applicationContext, newlyRequestedApps)
            if (xRay.isNotBlank()) {
                newlyRequestedApps.forEach { app ->
                    session.requestedDeepAppXRayMap[app.lowercase()] = xRay
                }
                session.workingMemoryNotes.add("Deep X-Ray loaded for ${newlyRequestedApps.joinToString()}")
            }
        }

        // 3. STRICT SEQUENTIAL STEP VERIFICATION LOCK (NEVER JUMP AHEAD OR FALSELY TICK AN UNVERIFIED STEP!):
        val stepVerificationOutcome = verifyAndAdvanceSequentialMilestone(
            milestones = session.milestones,
            completedMilestones = session.completedMilestones,
            stepNum = stepNum,
            lastStepConfirmedSuccess = session.lastStepConfirmedSuccess,
            decision = decision
        )
        if (stepVerificationOutcome.blockedReason.isNotBlank()) {
            session.lastStepVerificationSummary = stepVerificationOutcome.blockedReason
            session.forceVisualAuditNextTurn = true
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "🛡️ Verification Lock: ${stepVerificationOutcome.blockedReasonHindi}",
                actionBadge = "VERIFY LOCK 🛡️"
            )
            // If AI tried to jump past an unverified active step while the previous action had NOT even succeeded,
            // block executing the out-of-order action so AI verifies/completes the current active step first!
            if (stepVerificationOutcome.wasOutOfOrderJump && !session.lastStepConfirmedSuccess && decision.action != AgentActionType.DONE) {
                session.actionHistory.add("Step $stepNum [STEP_JUMP_BLOCKED]: Must verify #${stepVerificationOutcome.activeIdxBefore} first")
                session.stepNum++
                return false
            }
        }

        // Sync completed sub-task ticks ONLY after a strictly verified non-scroll milestone advances
        val syncCardIdx = when {
            activePlanExecutionIdx in activePlanExecutionItems.indices -> activePlanExecutionIdx
            AgentRuntimeState.state.value.taskPlanItems.isNotEmpty() -> 0
            else -> -1
        }
        if (syncCardIdx >= 0 &&
            stepVerificationOutcome.advancedMilestoneIndex != null &&
            decision.lastStepVerified == true &&
            decision.action != AgentActionType.SCROLL
        ) {
            val activeCardItem = AgentRuntimeState.state.value.taskPlanItems.getOrNull(syncCardIdx)
            val subTaskTotal = activeCardItem?.subTasks?.size ?: 0
            if (subTaskTotal > 0 && activeCardItem != null) {
                val alreadyDoneCount = activeCardItem.subTasks.count { it.isCompleted }
                val targetDone = (alreadyDoneCount + 1).coerceAtMost(subTaskTotal)
                AgentRuntimeState.updateTaskPlanItemSubSteps(syncCardIdx, targetDone)
            }
        }

        // Apply any mid-task AI plan edits (ADD continuation steps, REMOVE genuinely unnecessary later steps, or REPLACE remaining)
        val allowRemovingActive = session.lastStepConfirmedSuccess &&
            decision.lastStepVerified == true &&
            decision.planChangeReason.isNotBlank()
        if (decision.addMilestones.isNotEmpty() ||
            decision.removeMilestoneIndices.isNotEmpty() ||
            !decision.updatedRemainingSteps.isNullOrEmpty()
        ) {
            applyDynamicPlanEdits(
                session = session,
                addMilestones = decision.addMilestones,
                removeMilestoneIndices = decision.removeMilestoneIndices,
                updatedRemainingSteps = decision.updatedRemainingSteps,
                planChangeReason = decision.planChangeReason,
                allowRemovingCurrentActive = allowRemovingActive
            )
        }

        // If all planned milestones were already [✓] (exhausted!) and AI is still taking real non-DONE steps
        // without explicitly providing addMilestones/updatedRemainingSteps, auto-append the active continuation step
        // so the checklist continues smoothly from current state until the task genuinely completes!
        if (decision.action != AgentActionType.DONE &&
            decision.action != AgentActionType.PAUSE_FOR_USER &&
            decision.action != AgentActionType.ASK_USER &&
            session.milestones.isNotEmpty() &&
            session.milestones.indices.all { it in session.completedMilestones }
        ) {
            val autoContinuationLabel = decision.createdSingleStep
                .ifBlank { decision.thought }
                .trim()
                .take(96)
                .ifBlank { "Continue toward: ${session.activeUserCommand.take(60)}" }
            session.milestones.add(autoContinuationLabel)
            session.checklistExhaustedAuditDoneAtCount = -1
            chatRepository.addSystemMessage(
                text = "➕ Continuation Step Added (#${session.milestones.lastIndex}): $autoContinuationLabel",
                badge = "NEW STEP ➕"
            )
        }

        val badge = decision.toActionBadge()
        val checklistPreview = formatChecklistProgressSummary(session)
        val displayThought = buildString {
            val verifyText = decision.verificationNote.ifBlank { decision.screenAnalysis }
            if (verifyText.isNotBlank()) {
                val verifyBadge = when (decision.lastStepVerified) {
                    true -> "✅ Step Verified"
                    false -> "⚠️ Prev Step Issue Detected"
                    null -> "🔍 Live Check"
                }
                append("$verifyBadge: $verifyText\n")
            }
            val singleStepLine = decision.createdSingleStep.ifBlank { decision.thought }
            append("🎯 Action: $singleStepLine")
            if (decision.chainedActions.size > 1) {
                append("\n🤖 Multi-Step Chain (${decision.chainedActions.size} steps): ")
                append(
                    decision.chainedActions.mapIndexed { idx, sub ->
                        val name = sub.subAgentName.ifBlank { "Step-${idx + 1}" }
                        val target = sub.targetLabel ?: sub.targetViewIdName ?: sub.appNameOrPackage ?: sub.text ?: sub.elementId?.let { "#$it" } ?: ""
                        "$name[${sub.action}($target)]"
                    }.joinToString(" → ")
                )
            }
            if (!decision.extractedMemoryNote.isNullOrBlank()) {
                append("\n🧠 Saved to Memory: ${decision.extractedMemoryNote}")
            }
            if (checklistPreview.isNotBlank()) {
                append("\n📋 Live Checklist:\n$checklistPreview")
            }
            if (decision.spokenHindi.isNotBlank()) {
                append("\n🔊 ${decision.spokenHindi}")
            }
        }

        chatRepository.addStepMessage(
            stepNumber = stepNum,
            thought = displayThought,
            actionBadge = badge
        )

        val (execCurStep, execTotalSteps) = currentStepProgress(session)
        val liveActionDetail = formatLiveActionHudDetail(decision)
        val liveActionBadge = "ACTION • ${decision.action.name}"
        AgentRuntimeState.update {
            it.copy(
                currentStep = execCurStep,
                maxSteps = execTotalSteps,
                activeModel = decision.modelUsed.ifBlank { it.activeModel },
                liveStatusLine = liveActionDetail.ifBlank { decision.thought },
                activeActionBadge = liveActionBadge
            )
        }
        updateLiveNotificationAndHud(
            title = "TapMind • Step $execCurStep/$execTotalSteps ($badge)",
            body = liveActionDetail.ifBlank { decision.thought },
            badge = liveActionBadge,
            isPaused = false,
            isRunning = true,
            progressCurrent = execCurStep,
            progressTotal = execTotalSteps
        )

        // Track spoken Hindi so AI never repeats the same sentence again
        if (decision.spokenHindi.isNotBlank()) {
            session.alreadySpokenHindiHistory.add(decision.spokenHindi)
        }

        if (decision.action == AgentActionType.DONE) {
            // Brief settle check only if screen is visibly mid-load (never traps AI in rejection loops!)
            var freshCheckSnap = liveA11y.captureScreenSnapshot()
            if (!freshCheckSnap.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(freshCheckSnap)) {
                freshCheckSnap = liveA11y.awaitChromeOrAppLoadSettled(
                    maxWaitMs = 3500L,
                    shouldAbort = { AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING }
                )
                if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false
            }

            // 1) Guard against an accidental Turn-1 finish before leaving TapMind for an actual app-control command
            val goalAsksHome = session.activeUserCommand.contains("home", ignoreCase = true) ||
                session.activeUserCommand.contains("close", ignoreCase = true)
            if (session.stepNum <= 1 &&
                freshCheckSnap.isOwnTapMindAppScreen &&
                !goalAsksHome &&
                !com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal(session.activeUserCommand) &&
                session.finalVerificationAuditCount == 0
            ) {
                session.finalVerificationAuditCount++
                session.lastStepConfirmedSuccess = false
                session.forceVisualAuditNextTurn = true
                session.lastStepVerificationSummary =
                    "You are still on TapMind's own screen on Step 1 before performing any action for '${session.activeUserCommand}'. Execute the requested task first, then call `finish_task` once complete."
                session.stepNum++
                return false
            }

            // 2) Strict Anti-Premature-Completion Gate:
            // Reject `finish_task` if planned milestones are still incomplete OR last action failed OR screen lacks real proof!
            val uncompletedMilestones = session.milestones.indices.filter { it !in session.completedMilestones }
            val onlyLastTargetRemainingAndVerifiedNow = uncompletedMilestones.size == 1 &&
                decision.completedMilestoneIndex == uncompletedMilestones.first() &&
                session.lastStepConfirmedSuccess &&
                decision.lastStepVerified != false
            val hasUncompletedMultiMilestones = uncompletedMilestones.size >= 2 ||
                (uncompletedMilestones.isNotEmpty() && !onlyLastTargetRemainingAndVerifiedNow)
            if (hasUncompletedMultiMilestones && session.finalVerificationAuditCount < 5) {
                session.finalVerificationAuditCount++
                session.lastStepConfirmedSuccess = false
                session.forceVisualAuditNextTurn = true
                val pendingPreview = uncompletedMilestones.joinToString(", ") { idx ->
                    "#$idx '${session.milestones[idx].take(48)}'"
                }
                session.lastStepVerificationSummary =
                    "🚫 PREMATURE COMPLETION REJECTED (#${session.finalVerificationAuditCount}): Planned milestones [$pendingPreview] are STILL NOT verified complete! " +
                    "NEVER move to the next task or call `finish_task` until ALL current steps are verified complete. Inspect LIVE_SCREEN_UI + Screenshot against ORIGINAL_USER_GOAL and finish remaining steps now."
                chatRepository.addStepMessage(
                    stepNumber = stepNum,
                    thought = "🛡️ Verification Gate: अभी $pendingPreview स्टेप बाकी हैं — जब तक वर्तमान टास्क 100% वेरीफाई न हो, अगले टास्क पर नहीं बढ़ेंगे।",
                    actionBadge = "COMPLETE CHECK 🛡️"
                )
                session.actionHistory.add("Step $stepNum [PREMATURE_FINISH_BLOCKED]: Pending milestones $pendingPreview")
                session.stepNum++
                return false
            }

            if ((!session.lastStepConfirmedSuccess || decision.lastStepVerified == false) &&
                session.finalVerificationAuditCount < 4
            ) {
                session.finalVerificationAuditCount++
                session.lastStepConfirmedSuccess = false
                session.forceVisualAuditNextTurn = true
                session.lastStepVerificationSummary =
                    "🚫 COMPLETION BLOCKED: Previous step was NOT confirmed successful on screen (`lastStepConfirmedSuccess=${session.lastStepConfirmedSuccess}`, `lastStepVerified=${decision.lastStepVerified}`). Verify the live screenshot/UI and fix or complete any missing action before calling `finish_task`!"
                chatRepository.addStepMessage(
                    stepNumber = stepNum,
                    thought = "🛡️ Verification Audit: पिछला स्टेप कन्फर्म नहीं हुआ — AI लाइव स्क्रीन चेक करके टास्क पूरा कर रहा है।",
                    actionBadge = "AUDIT SCREEN 🛡️"
                )
                session.actionHistory.add("Step $stepNum [UNVERIFIED_FINISH_BLOCKED]: Last step unconfirmed")
                session.stepNum++
                return false
            }

            val hasStrictTextProof = verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = decision.verificationEvidence,
                snapshot = freshCheckSnap,
                alreadySearchedQuery = session.plannedSearchKeywords
            )
            val missingProofNeedsAudit = decision.verificationEvidence.isBlank() ||
                (!hasStrictTextProof && (!session.lastTurnHadVisualInspection || session.finalVerificationAuditCount == 0))
            if (missingProofNeedsAudit && session.finalVerificationAuditCount < 3) {
                session.finalVerificationAuditCount++
                session.forceVisualAuditNextTurn = true
                session.lastStepVerificationSummary =
                    "🔍 STRICT SCREEN PROOF REQUIRED (#${session.finalVerificationAuditCount}): Your `verificationEvidence` ('${decision.verificationEvidence.take(120)}') was NOT verified in LIVE_SCREEN_UI non-input elements! " +
                    "Look closely at the attached annotated screenshot & LIVE_SCREEN_UI vs ORIGINAL_USER_GOAL (and call `inspect_screen_vision` if needed). " +
                    "If the actual target result is NOT visibly completed yet (e.g. search results/item not clicked, video not playing, message not sent, setting not toggled), DO NOT call `finish_task` — continue executing immediately! " +
                    "Call `finish_task` again ONLY once 100% completion is genuinely visible on screen with specific `verificationEvidence`."
                chatRepository.addStepMessage(
                    stepNumber = stepNum,
                    thought = "🔍 Completion Audit: स्क्रीन पर टास्क पूरा होने का पक्का सबूत चेक किया जा रहा है...",
                    actionBadge = "VERIFY PROOF 🔍"
                )
                session.actionHistory.add("Step $stepNum [PROOF_AUDIT]: Verifying screen evidence before finish")
                session.stepNum++
                return false
            }

            // Mark all planned milestones complete and immediately advance verified batch / complete cleanly!
            session.milestones.indices.forEach { session.completedMilestones.add(it) }
            completeTaskWithSummary(session, freshCheckSnap, decision)
            return true
        }

        // CRITICAL-ONLY HUMAN-ASSIST WAIT MODE (never pauses lazily; speaks via Android TTS & auto-resumes on user click/screen change!)
        if (decision.action == AgentActionType.PAUSE_FOR_USER) {
            val assistReason = decision.pauseReasonHindi?.takeIf { it.isNotBlank() }
                ?: decision.thought.ifBlank { "कृपया स्क्रीन पर अगला ज़रूरी क्लिक/कदम पूरा कर दें, मैं तुरंत आगे चालू हो जाऊँगा।" }
            val combinedPauseCheck = "$assistReason ${decision.thought}".lowercase()
            val isGenuineSecurityGate = listOf(
                "biometric", "fingerprint", "face", "captcha", "upi", "pin", "payment",
                "pay ", "password", "passcode", "login", "sign in", "otp", "unlock",
                "फिंगरप्रिंट", "पिन", "यूपीआई", "पेमेंट", "भुगतान", "कैप्चा", "पासवर्ड", "लॉगिन", "अनलॉक"
            ).any { combinedPauseCheck.contains(it) }
            val hasTriedAndHitCriticalBlocker = session.errorOrStuckStrikeCount >= 2 ||
                session.sameTargetClickRepeatCount >= 2 ||
                session.identicalScreenCount >= 2 ||
                session.failedApproachesInSession.isNotEmpty() ||
                session.rejectedLazyPauseCountOnScreen >= 1

            if (!isGenuineSecurityGate && !hasTriedAndHitCriticalBlocker && session.rejectedLazyPauseCountOnScreen < 2) {
                session.rejectedLazyPauseCountOnScreen++
                session.forceVisualAuditNextTurn = true
                session.lastStepVerificationSummary =
                    "🛡️ SOLVE IT YOURSELF FIRST (NOT CRITICAL YET): Do NOT ask the user unless genuinely impossible after trying! " +
                    "Inspect the screenshot + LIVE_SCREEN_UI (`inspect_screen_vision`), try `TAP_XY(x,y)`, `SCROLL(text=...)`, `BACK`, Search, or an intelligent alternate option/source first!"
                chatRepository.addStepMessage(
                    stepNumber = stepNum,
                    thought = "🛡️ खुद कोशिश जारी: अभी AI खुद स्क्रीन चेक करके व अल्टरनेट ऑप्शन से काम पूरा करने की कोशिश कर रहा है।",
                    actionBadge = "SELF SOLVE 🛡️"
                )
                session.actionHistory.add("Step $stepNum [SELF_SOLVE_ENFORCED]: Forced AI retry before human assist")
                session.stepNum++
                return false
            }

            enterCriticalHumanAssistWaitMode(
                session = session,
                liveA11y = liveA11y,
                stepNum = stepNum,
                assistInstructionHindi = assistReason
            )
            session.stepNum++
            return false
        }

        if (decision.action == AgentActionType.ASK_USER) {
            val questionHindi = decision.thought.ifBlank { "Task paused for user input." }
            pauseExecution(
                reason = questionHindi,
                speakAloud = false,
                customSuggestions = decision.suggestedNextTasks
            )
            session.actionHistory.add("Step $stepNum [ASK_USER_PAUSED]: Asked user ($questionHindi)")
            session.stepNum++
            return false
        }

        if (decision.action == AgentActionType.SCROLL &&
            decision.chainedActions.none { it.action != AgentActionType.SCROLL } &&
            hasScrollLoopOrOscillation(session.recentScrollDirections, session.consecutiveScrollCount) &&
            session.blockedScrollLoopOnScreenCount < 3
        ) {
            session.blockedScrollLoopOnScreenCount++
            session.forceVisualAuditNextTurn = true
            session.lastStepConfirmedSuccess = false
            session.lastStepVerificationSummary =
                "🛡️ SCROLL LOOP BREAKER ACTIVE (#${session.blockedScrollLoopOnScreenCount}): Your last ${session.consecutiveScrollCount} actions were ALL scrolls (${session.recentScrollDirections.takeLast(4).joinToString(" -> ")}) without clicking anything! " +
                "SCROLL is BLOCKED on this turn. Look carefully at this 1440px HD annotated screenshot and LIVE_SCREEN_UI: tap the visible button (`CLICK` with `#elementId` even under TEXT, or `TAP_XY(x,y)`), use `TYPE` to search, or press `BACK`/`OPEN_APP`!"
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "🛡️ Scroll Loop Breaker: AI बार-बार सिर्फ स्क्रॉल कर रहा था (${session.recentScrollDirections.takeLast(4).joinToString(" → ")}) — स्क्रॉल रोककर AI को स्क्रीन पर दिख रहा बटन क्लिक करने का निर्देश दिया गया।",
                actionBadge = "SCROLL LOOP BROKEN 🛡️"
            )
            session.actionHistory.add("Step $stepNum [SCROLL_LOOP_BLOCKED]: Forced AI to click/act instead of scrolling (${session.recentScrollDirections.takeLast(4).joinToString("->")})")
            session.stepNum++
            return false
        }

        // Strict Silent Task Mode: zero voice announcements on step execution!

        var forcePhysicalTouchOnThisClick = false
        if (decision.action == AgentActionType.CLICK && decision.elementId != null) {
            val clickedEl = snapshot.elements.firstOrNull { it.id == decision.elementId }
            val newLabel = clickedEl?.label
            val isSameElement = (
                (!newLabel.isNullOrBlank() && newLabel.equals(session.lastClickedElementLabel, ignoreCase = true)) ||
                    decision.elementId == session.lastClickedElementId
                ) && snapshot.packageName == session.lastClickedPackage

            if (isSameElement) {
                session.sameTargetClickRepeatCount++
                forcePhysicalTouchOnThisClick = true
            } else {
                session.sameTargetClickRepeatCount = 1
            }
            session.lastClickedElementLabel = newLabel
            session.lastClickedElementId = decision.elementId
            session.lastClickedPackage = snapshot.packageName
        } else if (decision.action != AgentActionType.WAIT) {
            session.sameTargetClickRepeatCount = 0
        }

        val outcome = executeDecisionOrBatchOnDevice(
            session = session,
            a11y = liveA11y,
            decision = decision,
            forcePhysicalTouch = forcePhysicalTouchOnThisClick
        )
        if (outcome.startsWith("Failed", ignoreCase = true) ||
            outcome.contains("failed", ignoreCase = true) ||
            outcome.contains("Could not", ignoreCase = true)
        ) {
            session.errorOrStuckStrikeCount++
            if (!session.lastClickedElementLabel.isNullOrBlank()) {
                session.failedElementsBlacklist.add("'${session.lastClickedElementLabel}' in ${session.lastClickedPackage}")
            }
            if (session.lastClickedElementId != null) {
                session.failedElementsBlacklist.add("#${session.lastClickedElementId} in ${session.lastClickedPackage}")
            }
            if (decision.action == AgentActionType.OPEN_APP) {
                val failedApp = (decision.appNameOrPackage ?: decision.text ?: "").trim()
                if (failedApp.isNotBlank()) {
                    session.unavailableAppsBlacklist.add(failedApp)
                    val note = "OPEN_APP '$failedApp' failed: ${outcome.take(100)}"
                    if (session.failedApproachesInSession.none { it == note }) {
                        session.failedApproachesInSession.add(note)
                    }
                    TapMindErrorMemoryStore.recordFailure(applicationContext, snapshot.packageName, note)
                }
            } else if (session.errorOrStuckStrikeCount >= 2) {
                val failTarget = session.lastClickedElementLabel?.takeIf { it.isNotBlank() }
                    ?: decision.action.name
                val note = "Action '${decision.action.name}' on '$failTarget' failed (${outcome.take(90)})"
                if (session.failedApproachesInSession.none { it == note }) {
                    session.failedApproachesInSession.add(note)
                    TapMindErrorMemoryStore.recordFailure(applicationContext, snapshot.packageName, note)
                }
            }
        }

        val stepSummaryLine = "Step $stepNum [$badge]: ${decision.thought} -> $outcome"
        session.actionHistory.add(stepSummaryLine)

        chatRepository.recordStepProgress(
            goal = activeUserCommand,
            stepNumber = stepNum,
            packageName = snapshot.packageName,
            actionType = badge,
            targetDescription = decision.thought,
            outcome = outcome,
            screenSummary = snapshot.elements.joinToString { it.label },
            lastSearchQuery = session.activeSearchQueryInSession,
            isCompleted = false
        )

        awaitStepCompletionVoiceAndVerify(
            session = session,
            liveA11y = liveA11y,
            beforeSnapshot = snapshot,
            beforeSignature = currentSignature,
            decision = decision,
            executionOutcome = outcome
        )

        session.stepNum++
        compactSessionMemory(session)
        LongTaskCheckpointStore.save(
            applicationContext,
            buildCheckpointFromSession(session, status = LongTaskCheckpoint.STATUS_RUNNING)
        )
        return false
    }

    /**
     * Critical-Only Human-Assist Wait Mode:
     * - Never puts the task into a dead Pause state; stays actively waiting while speaking the instruction
     *   via local Android TTS on Phone Speaker (or connected Band).
     * - Immediately detects when the user taps, clicks, types, scrolls, switches windows, or when screen UI changes,
     *   exits Wait Mode within ~160ms (+ brief UI settle), and resumes AI execution automatically!
     */
    private suspend fun enterCriticalHumanAssistWaitMode(
        session: AgentLoopSessionState,
        liveA11y: TapMindAccessibilityService,
        stepNum: Int,
        assistInstructionHindi: String
    ) {
        val manualConfirmSignal = java.util.concurrent.atomic.AtomicBoolean(false)
        val initialSnap = liveA11y.captureScreenSnapshot()
        val initialPkg = initialSnap.packageName
        val initialSig = computeUiSignature(initialSnap)
        val initialInteractSeq = liveA11y.captureUserAssistInteractionSeq()
        val (curStep, totSteps) = currentStepProgress(session)

        chatRepository.addStepMessage(
            stepNumber = stepNum,
            thought = "🙋 Critical Wait Mode (आपकी मदद चाहिए):\n$assistInstructionHindi\n🔊 Android TTS से बोल रहा हूँ — जैसे ही आप क्लिक या स्टेप करेंगे, TapMind तुरंत अपने आप चालू हो जाएगा!",
            actionBadge = "WAIT MODE ⏳"
        )
        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.RUNNING,
                liveStatusLine = "🙋 Wait Mode: $assistInstructionHindi",
                activeActionBadge = "ASSIST WAIT ⏳",
                floatingReplyText = assistInstructionHindi,
                floatingReplySeq = it.floatingReplySeq + 1L
            )
        }
        refreshFloatingOrbOverlayState()
        updateLiveNotificationAndHud(
            title = "TapMind • Wait Mode (कृपया क्लिक करें) 🙋",
            body = assistInstructionHindi,
            badge = "WAIT MODE ⏳",
            isPaused = false,
            isRunning = true,
            progressCurrent = curStep,
            progressTotal = totSteps,
            alternativeLabel = "✓ कर दिया — चालू करें",
            onAcceptAlternative = { manualConfirmSignal.set(true) }
        )

        val ttsEngine = com.example.ai.GeminiMaleVoiceTtsEngine.getInstance(applicationContext)
        val ttsJob = serviceScope.launch(Dispatchers.IO) {
            runCatching { ttsEngine.speakCriticalAssistPromptAndWait(assistInstructionHindi) }
        }

        var detectReason = ""
        val waitStartedAtMs = System.currentTimeMillis()
        var lastWakeRefreshAtMs = waitStartedAtMs
        var tick = 0
        liveA11y.isHumanAssistWaitActive = true
        try {
            while (serviceScope.isActive) {
                val statusNow = AgentRuntimeState.state.value.status
                if (statusNow != AgentRunStatus.RUNNING) {
                    detectReason = "Wait aborted (${statusNow.name})"
                    break
                }
                if (manualConfirmSignal.get()) {
                    detectReason = "User tapped continue"
                    break
                }
                val currentSeq = liveA11y.captureUserAssistInteractionSeq()
                if (currentSeq != initialInteractSeq) {
                    val summary = liveA11y.lastUserAssistEventSummary.ifBlank { "Screen touch/click" }
                    delay(480L)
                    val settleCheck = liveA11y.captureScreenSnapshot()
                    if (!settleCheck.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(settleCheck)) {
                        liveA11y.awaitChromeOrAppLoadSettled(
                            maxWaitMs = 1800L,
                            shouldAbort = { AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING }
                        )
                    }
                    detectReason = summary
                    break
                }
                tick++
                if (tick % 2 == 0) {
                    val freshSnap = liveA11y.captureScreenSnapshot()
                    val freshSig = computeUiSignature(freshSnap)
                    if (freshSnap.packageName != initialPkg || freshSig != initialSig) {
                        if (!freshSnap.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(freshSnap)) {
                            liveA11y.awaitChromeOrAppLoadSettled(
                                maxWaitMs = 1800L,
                                shouldAbort = { AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING }
                            )
                        }
                        detectReason = "Screen updated (${freshSnap.packageName.substringAfterLast('.')})"
                        break
                    }
                }
                val now = System.currentTimeMillis()
                if (now - lastWakeRefreshAtMs >= 45_000L) {
                    lastWakeRefreshAtMs = now
                    acquireLongTaskWakeLock(forceRefresh = true)
                }
                delay(160L)
            }
        } finally {
            liveA11y.isHumanAssistWaitActive = false
            ttsJob.cancel()
            runCatching { ttsEngine.stopSpeaking() }
        }

        if (AgentRuntimeState.state.value.status == AgentRunStatus.RUNNING) {
            session.errorOrStuckStrikeCount = 0
            session.identicalScreenCount = 0
            session.sameTargetClickRepeatCount = 0
            session.consecutiveScrollCount = 0
            session.blockedScrollLoopOnScreenCount = 0
            session.rejectedLazyPauseCountOnScreen = 0
            session.lastStepConfirmedSuccess = true
            session.forceVisualAuditNextTurn = true
            session.lastStepVerificationSummary =
                "USER COMPLETED CRITICAL ASSIST IN WAIT MODE ($detectReason) ✓. Wait Mode ended immediately — inspect the updated LIVE_SCREEN_UI + Screenshot and continue the task right now!"
            session.actionHistory.add("Step $stepNum [WAIT_MODE_RESUMED]: $detectReason")
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "⚡ यूज़र एक्शन डिटेक्ट हुआ ($detectReason) — Wait Mode समाप्त, TapMind तुरंत आगे बढ़ रहा है!",
                actionBadge = "AUTO RESUMED ⚡"
            )
        }
    }

    /**
     * Main AI Direct Multi-Step Chaining (NO separate Sub-Agents):
     * - Executes either a single action OR Main AI's own ordered chain of forward actions (`decision.chainedActions`),
     *   such as OPEN_APP Chrome -> TYPE search query in `url_bar` in a single turn!
     * - If Main AI placed Step 1 in top-level `decision.action` and put follow-up steps in `chainedActions`,
     *   Step 1 is automatically prepended so every step runs cleanly in sequence without skipping.
     * - ZERO-GUESS TARGET LOCK & 100% SAFE FALLBACK:
     *   Before each chained step on a new screen, verifies `targetViewIdName`, `targetLabel`, or `elementId`
     *   on the live screen. If an unexpected popup/screen appears, stops chaining safely and hands straight back to Main AI!
     */
    private suspend fun executeDecisionOrBatchOnDevice(
        session: AgentLoopSessionState,
        a11y: TapMindAccessibilityService,
        decision: AgentActionDecision,
        forcePhysicalTouch: Boolean
    ): String {
        val rawBatch = decision.chainedActions
        if (rawBatch.isEmpty()) {
            val verifiedSingle = resolveSingleActionTargetForZeroWrongTouch(a11y, decision)
                ?: return "Target '${decision.targetLabel ?: decision.targetViewIdName ?: "#${decision.elementId}"}' shifted or disappeared before tap — re-observing fresh screen without wrong click"
            val singleOutcome = executeDecisionOnDevice(session, a11y, verifiedSingle, forcePhysicalTouch)
            updateSessionTrackersAfterAction(session, verifiedSingle.action, verifiedSingle.text, verifiedSingle.direction)
            return singleOutcome
        }

        val firstChained = rawBatch.first()
        val firstDuplicatesPrimary = firstChained.action == decision.action &&
            (firstChained.elementId == decision.elementId || firstChained.elementId == null) &&
            (firstChained.appNameOrPackage.equals(decision.appNameOrPackage, ignoreCase = true) || firstChained.appNameOrPackage.isNullOrBlank()) &&
            (firstChained.text.equals(decision.text, ignoreCase = true) || firstChained.text.isNullOrBlank())

        val batch = if (firstDuplicatesPrimary) {
            rawBatch
        } else {
            listOf(
                ChainedSubAction(
                    action = decision.action,
                    elementId = decision.elementId,
                    targetLabel = decision.targetLabel,
                    targetViewIdName = decision.targetViewIdName,
                    subAgentName = "Step-1",
                    text = decision.text,
                    phoneNumber = decision.phoneNumber,
                    appNameOrPackage = decision.appNameOrPackage,
                    activityName = decision.activityName,
                    intentAction = decision.intentAction,
                    url = decision.url,
                    direction = decision.direction,
                    scrollSteps = decision.scrollSteps,
                    scrollPixels = decision.scrollPixels,
                    x = decision.x,
                    y = decision.y,
                    x2 = decision.x2,
                    y2 = decision.y2,
                    durationMs = decision.durationMs,
                    pressEnter = decision.pressEnter,
                    waitSeconds = decision.waitSeconds,
                    waitUntilText = decision.waitUntilText
                )
            ) + rawBatch
        }

        if (batch.size <= 1) {
            val single = batch.first()
            val mergedSingle = decision.copy(
                action = single.action,
                elementId = single.elementId ?: decision.elementId,
                targetLabel = single.targetLabel ?: decision.targetLabel,
                targetViewIdName = single.targetViewIdName ?: decision.targetViewIdName,
                text = single.text ?: decision.text,
                phoneNumber = single.phoneNumber ?: decision.phoneNumber,
                appNameOrPackage = single.appNameOrPackage ?: decision.appNameOrPackage,
                activityName = single.activityName ?: decision.activityName,
                intentAction = single.intentAction ?: decision.intentAction,
                url = single.url ?: decision.url,
                direction = single.direction ?: decision.direction,
                scrollSteps = single.scrollSteps,
                x = single.x ?: decision.x,
                y = single.y ?: decision.y,
                x2 = single.x2 ?: decision.x2,
                y2 = single.y2 ?: decision.y2,
                durationMs = single.durationMs ?: decision.durationMs,
                pressEnter = single.pressEnter,
                waitSeconds = single.waitSeconds ?: decision.waitSeconds,
                waitUntilText = single.waitUntilText ?: decision.waitUntilText
            )
            val verifiedSingle = resolveSingleActionTargetForZeroWrongTouch(a11y, mergedSingle)
                ?: return "Target '${mergedSingle.targetLabel ?: mergedSingle.targetViewIdName ?: "#${mergedSingle.elementId}"}' shifted or disappeared before tap — re-observing fresh screen without wrong click"
            val singleOutcome = executeDecisionOnDevice(session, a11y, verifiedSingle, forcePhysicalTouch)
            updateSessionTrackersAfterAction(session, verifiedSingle.action, verifiedSingle.text, verifiedSingle.direction)
            return singleOutcome
        }

        // Background OTP & App X-Ray helper while Main AI executes its chained steps
        val backgroundHelperJob = serviceScope.launch(Dispatchers.IO) {
            runCatching {
                val pipelineApps = batch.mapNotNull { it.appNameOrPackage?.trim() }
                    .filter { it.isNotBlank() && !session.requestedDeepAppXRayMap.containsKey(it.lowercase()) }
                    .distinct()
                if (pipelineApps.isNotEmpty()) {
                    val prewarmedXRay = AppLauncherHelper.getDeepAppXRayInfo(applicationContext, pipelineApps)
                    if (prewarmedXRay.isNotBlank()) {
                        pipelineApps.forEach { app ->
                            session.requestedDeepAppXRayMap[app.lowercase()] = prewarmedXRay
                        }
                    }
                }

                while (isActive) {
                    val liveNotifSummary = a11y.getLivePhoneDataAndOtpSummary()
                    val freshOtps = TapMindAccessibilityService.extractOtpCodesFromText(liveNotifSummary)
                    for (otp in freshOtps) {
                        val note = "Captured live OTP during step chain: $otp"
                        if (!session.workingMemoryNotes.contains(note)) {
                            session.workingMemoryNotes.add(note)
                        }
                    }
                    delay(220L)
                }
            }
        }

        val outcomes = mutableListOf<String>()
        val initialBatchPkg = a11y.getCurrentForegroundPackage()
        var navigatedToNewScreenInBatch = false
        try {
            for ((idx, sub) in batch.withIndex()) {
                if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) {
                    outcomes.add("[Paused/Stopped by user before Step-${idx + 1}]")
                    break
                }
                val stepLabel = "Step-${idx + 1}"
                val targetDesc = sub.targetLabel ?: sub.targetViewIdName ?: sub.appNameOrPackage ?: sub.text ?: sub.elementId?.let { "#$it" } ?: ""

                val actionTitle = sub.action.name.lowercase().replaceFirstChar { it.uppercase() }
                val liveSubDetail = if (targetDesc.isNotBlank()) "$actionTitle: $targetDesc" else actionTitle
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "Batch [${idx + 1}/${batch.size}]: $liveSubDetail",
                        activeActionBadge = "BATCH ${idx + 1}/${batch.size}"
                    )
                }
                updateLiveNotificationAndHud(
                    title = "TapMind • Turbo Batch [${idx + 1}/${batch.size}]",
                    body = liveSubDetail,
                    badge = "BATCH ${idx + 1}/${batch.size}",
                    isPaused = false,
                    isRunning = true
                )

                // Strict Silent Task Mode: never speak sub-action notes aloud

                // Safety Guard: If an unexpected Android permission popup appeared mid-batch, pause batch immediately
                // so the AI sees and handles the permission dialog cleanly on the very next cycle!
                val currentLivePkgBeforeSub = a11y.getCurrentForegroundPackage()
                if (idx > 0 &&
                    currentLivePkgBeforeSub.contains("permissioncontroller", ignoreCase = true) &&
                    !initialBatchPkg.contains("permissioncontroller", ignoreCase = true) &&
                    !(sub.targetLabel.orEmpty().contains("allow", ignoreCase = true) ||
                        sub.targetLabel.orEmpty().contains("while using", ignoreCase = true))
                ) {
                    outcomes.add("[$stepLabel: Unexpected permission dialog detected — handing to AI]")
                    break
                }

                var resolvedElementId: Int? = sub.elementId
                val needsLiveTargetResolution = (
                    sub.action == AgentActionType.CLICK ||
                        sub.action == AgentActionType.LONG_CLICK ||
                        sub.action == AgentActionType.TYPE
                    ) && (idx > 0 || !sub.targetLabel.isNullOrBlank() || !sub.targetViewIdName.isNullOrBlank())

                if (needsLiveTargetResolution) {
                    if (navigatedToNewScreenInBatch) {
                        val snapCheck = a11y.captureScreenSnapshot()
                        if (!snapCheck.isOwnTapMindAppScreen && a11y.isScreenStillLoading(snapCheck)) {
                            a11y.awaitChromeOrAppLoadSettled(maxWaitMs = 1600L)
                        }
                    }

                    val matchedNode = a11y.findOrScrollToSubAgentTarget(
                        targetElementId = sub.elementId,
                        targetViewIdName = sub.targetViewIdName,
                        targetLabel = sub.targetLabel,
                        expectedScreenMarker = sub.expectedScreenMarker,
                        requireEditable = (sub.action == AgentActionType.TYPE),
                        allowSameScreenIdMatch = (idx == 0 || !navigatedToNewScreenInBatch)
                    )

                    if (matchedNode != null) {
                        resolvedElementId = matchedNode.id
                    } else if (idx > 0 || !sub.targetLabel.isNullOrBlank() || !sub.targetViewIdName.isNullOrBlank()) {
                        val fallbackMsg = "Safe Fallback [$stepLabel]: Target '${sub.targetLabel ?: sub.targetViewIdName ?: "#${sub.elementId}"}' not on screen — handing to AI"
                        outcomes.add("[$stepLabel: $fallbackMsg]")
                        break
                    }
                }

                val pkgBeforeAction = a11y.getCurrentForegroundPackage()
                val subDecision = AgentActionDecision(
                    thought = "Turbo $stepLabel [${idx + 1}/${batch.size}] ${sub.action}",
                    action = sub.action,
                    elementId = resolvedElementId,
                    targetLabel = sub.targetLabel,
                    targetViewIdName = sub.targetViewIdName,
                    text = sub.text,
                    phoneNumber = sub.phoneNumber,
                    appNameOrPackage = sub.appNameOrPackage,
                    activityName = sub.activityName,
                    intentAction = sub.intentAction,
                    url = sub.url,
                    direction = sub.direction,
                    scrollSteps = sub.scrollSteps.coerceIn(1, 3),
                    scrollPixels = sub.scrollPixels,
                    x = sub.x,
                    y = sub.y,
                    x2 = sub.x2,
                    y2 = sub.y2,
                    durationMs = sub.durationMs,
                    pressEnter = sub.pressEnter,
                    waitSeconds = sub.waitSeconds,
                    waitUntilText = sub.waitUntilText
                )
                val subOutcome = executeDecisionOnDevice(
                    session = session,
                    a11y = a11y,
                    decision = subDecision,
                    forcePhysicalTouch = true
                )
                outcomes.add("[$stepLabel: $subOutcome]")
                updateSessionTrackersAfterAction(session, sub.action, sub.text, sub.direction)

                val subFailed = subOutcome.startsWith("Failed", ignoreCase = true) ||
                    subOutcome.contains("Could not", ignoreCase = true)
                if (subFailed) {
                    break
                }

                // Zero-Skip Rule: After ANY SCROLL, always stop the batch immediately so AI receives
                // the fresh screenshot & UI of the newly revealed viewport before clicking or scrolling again!
                if (sub.action == AgentActionType.SCROLL) {
                    navigatedToNewScreenInBatch = true
                    break
                }

                // After WAIT >= 2s, allow continuing ONLY if the next action has a live label/viewId
                if (sub.action == AgentActionType.WAIT && (sub.waitSeconds ?: 0) >= 2) {
                    navigatedToNewScreenInBatch = true
                    val nextSub = batch.getOrNull(idx + 1)
                    val nextNeedsElementIdOnly = nextSub != null &&
                        (nextSub.action == AgentActionType.CLICK ||
                            nextSub.action == AgentActionType.LONG_CLICK ||
                            nextSub.action == AgentActionType.TYPE) &&
                        nextSub.targetLabel.isNullOrBlank() &&
                        nextSub.targetViewIdName.isNullOrBlank()
                    if (nextNeedsElementIdOnly) {
                        break
                    }
                }

                if (idx < batch.lastIndex) {
                    if (sub.action == AgentActionType.OPEN_APP ||
                        sub.action == AgentActionType.OPEN_ACTIVITY ||
                        sub.action == AgentActionType.OPEN_URL
                    ) {
                        navigatedToNewScreenInBatch = true
                        awaitScreenSettledAfterLaunch(
                            liveA11y = a11y,
                            previousPackage = pkgBeforeAction
                        )
                    } else {
                        val subMarker = a11y.captureUiEventMarker()
                        a11y.awaitUiEventOrChangeFast(55L, sinceEventMarker = subMarker)
                        val pkgAfterAction = a11y.getCurrentForegroundPackage()
                        if (pkgAfterAction != pkgBeforeAction) {
                            navigatedToNewScreenInBatch = true
                        }
                    }
                }
            }
        } finally {
            backgroundHelperJob.cancel()
        }
        return outcomes.joinToString(" → ")
    }

    private fun updateSessionTrackersAfterAction(
        session: AgentLoopSessionState,
        action: AgentActionType,
        typedText: String?,
        scrollDir: String?
    ) {
        if (action == AgentActionType.SCROLL) {
            val normalizedDir = when (scrollDir?.trim()?.uppercase()) {
                "UP" -> "UP"
                "LEFT" -> "LEFT"
                "RIGHT" -> "RIGHT"
                else -> "DOWN"
            }
            session.consecutiveScrollCount++
            session.recentScrollDirections.add(normalizedDir)
            if (session.recentScrollDirections.size > 8) {
                session.recentScrollDirections.removeAt(0)
            }
            when (normalizedDir) {
                "UP" -> {
                    session.consecutiveUpScrolls++
                    session.consecutiveDownScrolls = 0
                }
                "DOWN" -> {
                    session.consecutiveDownScrolls++
                    session.consecutiveUpScrolls = 0
                }
                else -> {
                    // Horizontal scrolls don't falsely inflate vertical down-scroll counters
                    session.consecutiveDownScrolls = 0
                    session.consecutiveUpScrolls = 0
                }
            }
        } else if (action != AgentActionType.WAIT) {
            if (action == AgentActionType.TYPE && !typedText.isNullOrBlank()) {
                session.activeSearchQueryInSession = typedText
            }
            session.consecutiveDownScrolls = 0
            session.consecutiveUpScrolls = 0
            session.consecutiveScrollCount = 0
            session.recentScrollDirections.clear()
            session.blockedScrollLoopOnScreenCount = 0
        }
    }

    private fun computeUiSignature(snapshot: ScreenUiSnapshot): String {
        return "${snapshot.packageName}:${
            snapshot.elements.take(120).joinToString("|") { el ->
                val stateFlags = buildString {
                    if (el.isCheckable) append(if (el.isChecked) ":1" else ":0")
                    if (el.isSelected) append(":S")
                    if (el.isFocused) append(":F")
                }
                "${el.label.trim().take(48)}$stateFlags"
            }
        }"
    }

    private suspend fun awaitScreenSettledAfterLaunch(
        liveA11y: TapMindAccessibilityService,
        previousPackage: String
    ) {
        var lastSig = ""
        var transitioned = false
        var pollCount = 0

        while (serviceScope.isActive && AgentRuntimeState.state.value.status == AgentRunStatus.RUNNING) {
            val marker = liveA11y.captureUiEventMarker()
            liveA11y.awaitUiEventOrChangeFast(60L, sinceEventMarker = marker)
            pollCount++
            val snap = liveA11y.captureScreenSnapshot()
            val leftPrevious = snap.packageName.isNotBlank() &&
                snap.packageName != applicationContext.packageName &&
                !snap.isOwnTapMindAppScreen &&
                (snap.packageName != previousPackage || snap.elements.isNotEmpty())
            val stillLoading = liveA11y.isScreenStillLoading(snap)

            if (leftPrevious) {
                transitioned = true
            }
            val sig = computeUiSignature(snap)
            if (transitioned && !stillLoading && snap.elements.isNotEmpty()) {
                if (sig == lastSig || pollCount >= 2) {
                    break
                }
                lastSig = sig
            } else {
                lastSig = sig
            }

            if (!stillLoading && pollCount >= 3 && snap.elements.isNotEmpty()) {
                break
            }
            if (pollCount >= 8) {
                break
            }
        }
    }

    /**
     * Checks whether the AI's claimed `verificationEvidence` actually matches visible UI elements on the LIVE screen
     * (beyond generic filler words or the app's own package name) so AI cannot hallucinate fake completions!
     */
    private fun verifyEvidenceAgainstLiveScreen(
        evidenceText: String,
        snapshot: ScreenUiSnapshot
    ): Boolean = verifyEvidenceAgainstLiveScreenStrict(evidenceText, snapshot)

    private fun isGenuineHumanBlockerOnScreen(
        snapshot: ScreenUiSnapshot,
        reasonText: String
    ): Boolean {
        val combined = buildString {
            append(reasonText.lowercase()).append(' ')
            append(snapshot.packageName.lowercase()).append(' ')
            snapshot.elements.take(60).forEach { el ->
                append(el.label.lowercase()).append(' ')
            }
        }
        val blockerKeywords = listOf(
            "captcha", "recaptcha", "i'm not a robot", "puzzle", "verify you are human",
            "biometric", "fingerprint", "face unlock", "face id", "pattern", "device pin",
            "upi pin", "enter upi", "mpin", "cvv", "atm pin", "security key", "passkey",
            "कैप्चा", "फिंगरप्रिंट", "बायोमेट्रिक", "यूपीआई पिन"
        )
        return blockerKeywords.any { combined.contains(it) }
    }

    private suspend fun awaitStepCompletionVoiceAndVerify(
        session: AgentLoopSessionState,
        liveA11y: TapMindAccessibilityService,
        beforeSnapshot: ScreenUiSnapshot,
        beforeSignature: String,
        decision: AgentActionDecision,
        executionOutcome: String
    ) {
        val stepNum = session.stepNum
        val outcomeLower = executionOutcome.lowercase()
        val executionReportedFailure = outcomeLower.startsWith("failed") ||
            outcomeLower.contains("failed") ||
            outcomeLower.contains("could not") ||
            outcomeLower.contains("shifted or disappeared")

        val isHeavyNavAction = decision.action == AgentActionType.OPEN_APP ||
            decision.action == AgentActionType.OPEN_ACTIVITY ||
            decision.action == AgentActionType.OPEN_URL ||
            decision.action == AgentActionType.DIAL_NUMBER ||
            decision.action == AgentActionType.SEND_SMS ||
            decision.action == AgentActionType.SHARE_TEXT ||
            decision.action == AgentActionType.SYSTEM_SETTINGS ||
            (decision.action == AgentActionType.TYPE && decision.pressEnter)
        val isLocalTypeWithoutEnter = decision.action == AgentActionType.TYPE && !decision.pressEnter
        val typeVerifyProbe = decision.text?.trim()?.take(12)?.lowercase().orEmpty()
        val maxSettleWaitMs = when {
            decision.action == AgentActionType.WAIT -> 200L
            isHeavyNavAction -> 4200L
            decision.action == AgentActionType.CLICK ||
                decision.action == AgentActionType.TAP_XY ||
                decision.action == AgentActionType.SWIPE ||
                decision.action == AgentActionType.BACK -> 2600L
            isLocalTypeWithoutEnter -> 450L
            else -> 1100L
        }

        var afterSnapshot = liveA11y.captureScreenSnapshot()
        if (!executionReportedFailure && decision.action != AgentActionType.WAIT) {
            val waitStart = System.currentTimeMillis()
            var lastSeenSig = computeUiSignature(afterSnapshot)
            var stableNonLoadingFrames = 0
            var reportedSettleLoadingHud = false

            while (serviceScope.isActive &&
                AgentRuntimeState.state.value.status == AgentRunStatus.RUNNING &&
                (System.currentTimeMillis() - waitStart) < maxSettleWaitMs
            ) {
                // Fast exit for plain TYPE without Enter once the typed text appears on screen
                if (isLocalTypeWithoutEnter &&
                    typeVerifyProbe.isNotBlank() &&
                    afterSnapshot.elements.any { it.label.lowercase().contains(typeVerifyProbe) }
                ) {
                    break
                }

                val currentSig = computeUiSignature(afterSnapshot)
                val stillLoading = !afterSnapshot.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(afterSnapshot)
                if (stillLoading && !reportedSettleLoadingHud) {
                    reportedSettleLoadingHud = true
                    updateLiveNotificationAndHud(
                        title = "TapMind • Waiting for Load",
                        body = afterSnapshot.packageName.substringAfterLast('.'),
                        badge = "LOADING ⏳",
                        isPaused = false,
                        isRunning = true
                    )
                }
                val changedFromBefore = afterSnapshot.packageName != beforeSnapshot.packageName ||
                    currentSig != beforeSignature

                if (changedFromBefore) {
                    if (!stillLoading && (currentSig == lastSeenSig || stableNonLoadingFrames >= 1)) {
                        break
                    }
                    if (!stillLoading) {
                        stableNonLoadingFrames++
                    } else {
                        stableNonLoadingFrames = 0
                    }
                } else if (!stillLoading && !isHeavyNavAction && (System.currentTimeMillis() - waitStart) >= 320L) {
                    // Non-navigation action showed no change after 320ms -> don't stall needlessly
                    break
                } else if (!stillLoading && isHeavyNavAction && (System.currentTimeMillis() - waitStart) >= 850L) {
                    break
                }

                lastSeenSig = currentSig
                val eventMarker = liveA11y.captureUiEventMarker()
                liveA11y.awaitUiEventOrChangeFast(80L, sinceEventMarker = eventMarker)
                if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) break
                afterSnapshot = liveA11y.captureScreenSnapshot()
            }
        }
        session.firstStepLoadWaitDone = true

        val afterSignature = computeUiSignature(afterSnapshot)
        val afterStillLoading = !afterSnapshot.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(afterSnapshot)

        val beforeLabelSet = beforeSnapshot.elements.map { it.label.trim() }.filter { it.isNotBlank() }.toSet()
        val afterLabels = afterSnapshot.elements.map { it.label.trim() }.filter { it.isNotBlank() }
        val newlyAppearedLabels = afterLabels.filter { it !in beforeLabelSet }.distinct().take(7)

        // For TYPE actions, mechanically verify whether the typed text (or prefix) is actually visible in the resulting UI!
        val typedTextToVerify = decision.text?.trim().orEmpty()
        val typedTextVisibleOnScreen = if (decision.action == AgentActionType.TYPE && typedTextToVerify.isNotBlank()) {
            val probe = typedTextToVerify.take(12).lowercase()
            afterLabels.any { it.lowercase().contains(probe) } ||
                afterSnapshot.packageName != beforeSnapshot.packageName ||
                (decision.pressEnter && afterSignature != beforeSignature)
        } else {
            true
        }

        val isConfirmed = when {
            executionReportedFailure -> false
            decision.action == AgentActionType.PEEK_NOTIFICATIONS ||
                decision.action == AgentActionType.INSPECT_APP ||
                decision.action == AgentActionType.CLIPBOARD_SET ||
                decision.action == AgentActionType.CLIPBOARD_GET ||
                decision.action == AgentActionType.MEDIA_CONTROL ||
                decision.action == AgentActionType.DEVICE_UTILITY ||
                decision.action == AgentActionType.KEY_PRESS ||
                decision.action == AgentActionType.SWIPE ||
                decision.action == AgentActionType.HIGHLIGHT_SCREEN ||
                decision.action == AgentActionType.WAIT -> true
            decision.action == AgentActionType.DIAL_NUMBER ||
                decision.action == AgentActionType.SEND_SMS ||
                decision.action == AgentActionType.SHARE_TEXT ||
                decision.action == AgentActionType.SYSTEM_SETTINGS -> {
                afterSnapshot.packageName != beforeSnapshot.packageName ||
                    afterSignature != beforeSignature ||
                    !executionReportedFailure
            }
            decision.action == AgentActionType.OPEN_APP ||
                decision.action == AgentActionType.OPEN_ACTIVITY ||
                decision.action == AgentActionType.OPEN_URL -> {
                afterSnapshot.packageName != applicationContext.packageName &&
                    !afterSnapshot.isOwnTapMindAppScreen &&
                    (afterSnapshot.packageName != beforeSnapshot.packageName || afterSignature != beforeSignature)
            }
            decision.action == AgentActionType.CLICK || decision.action == AgentActionType.TAP_XY || decision.action == AgentActionType.LONG_CLICK -> {
                val clickedNodeBefore = decision.elementId?.let { id ->
                    beforeSnapshot.elements.firstOrNull { it.id == id }
                }
                val sameUnchangedButtonStillThere = clickedNodeBefore != null &&
                    afterSnapshot.packageName == beforeSnapshot.packageName &&
                    afterSnapshot.elements.any { el ->
                        el.label.equals(clickedNodeBefore.label, ignoreCase = true) &&
                            kotlin.math.abs(el.centerX - clickedNodeBefore.centerX) < 28 &&
                            kotlin.math.abs(el.centerY - clickedNodeBefore.centerY) < 28
                    }
                afterSnapshot.packageName != beforeSnapshot.packageName ||
                    afterSignature != beforeSignature ||
                    !sameUnchangedButtonStillThere
            }
            decision.action == AgentActionType.TYPE -> {
                typedTextVisibleOnScreen && (afterSignature != beforeSignature || afterSnapshot.packageName != beforeSnapshot.packageName)
            }
            decision.action == AgentActionType.SCROLL ||
                decision.action == AgentActionType.BACK -> {
                afterSignature != beforeSignature || afterSnapshot.packageName != beforeSnapshot.packageName
            }
            else -> true
        }

        // Build factual Ground-Truth Mechanical Diff report for AI's next-step verification!
        val pkgDiff = if (beforeSnapshot.packageName != afterSnapshot.packageName) {
            "App changed: ${beforeSnapshot.packageName.substringAfterLast('.')} -> ${afterSnapshot.packageName.substringAfterLast('.')}"
        } else {
            "Same app: ${afterSnapshot.packageName.substringAfterLast('.')}"
        }
        val newUiDiff = if (newlyAppearedLabels.isNotEmpty()) {
            " | New UI: [${newlyAppearedLabels.joinToString(", ") { it.take(26) }}]"
        } else {
            " | New UI: none"
        }
        val loadingWarning = if (afterStillLoading) " | ⏳ STILL LOADING — consider wait_and_watch!" else ""
        val typeWarning = if (decision.action == AgentActionType.TYPE && !typedTextVisibleOnScreen) {
            " | ⚠️ TYPED TEXT '${typedTextToVerify.take(20)}' NOT VISIBLE IN FIELD!"
        } else {
            ""
        }

        session.lastStepConfirmedSuccess = isConfirmed
        if (isConfirmed) {
            session.errorOrStuckStrikeCount = 0
            session.lastStepVerificationSummary =
                "Step $stepNum [${decision.action}] MECH_CHANGED ✓ ($pkgDiff$newUiDiff$loadingWarning$typeWarning | Raw: $executionOutcome). Verify on LIVE_SCREEN_UI if this matches expected milestone before proceeding!"
            session.actionHistory.add("Verify Step $stepNum: CHANGED ✓ ($pkgDiff)")

            // Dynamic ZERO-hardcode Bluetooth voice update for EVERY meaningful verified step!
            val afterAppLabel = resolveAppDisplayLabelForPackage(afterSnapshot.packageName)
            val clickedLabel = session.lastClickedElementLabel
                ?.takeIf { it.isNotBlank() }
                ?: decision.elementId?.let { id -> beforeSnapshot.elements.firstOrNull { it.id == id }?.label }
                ?: decision.targetLabel
                ?: decision.appNameOrPackage
            val isSearchAction = session.activeUserCommand.contains("search", ignoreCase = true) ||
                session.activeUserCommand.contains("सर्च", ignoreCase = true) ||
                session.activeUserCommand.contains("play", ignoreCase = true) ||
                session.activeUserCommand.contains("चलाओ", ignoreCase = true) ||
                decision.pressEnter
            val stepAnnouncement = if (!isExecuteModeSilentNow()) {
                DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
                    action = decision.action,
                    afterAppDisplayLabel = afterAppLabel,
                    beforePackage = beforeSnapshot.packageName,
                    afterPackage = afterSnapshot.packageName,
                    targetElementLabel = clickedLabel,
                    typedText = typedTextToVerify.takeIf { it.isNotBlank() },
                    isSearchSubmit = isSearchAction,
                    newlyAppearedLabels = newlyAppearedLabels,
                    lastSpokenStepLine = session.lastDynamicSpokenStepLine
                )
            } else null
            if (!stepAnnouncement.isNullOrBlank()) {
                session.lastDynamicSpokenStepLine = stepAnnouncement
                voiceController.speakDevanagariNonBlocking(
                    devanagariText = stepAnnouncement,
                    flushQueue = false
                )
            }
        } else {
            session.errorOrStuckStrikeCount++
            if (executionReportedFailure || session.sameTargetClickRepeatCount >= 2) {
                if (!session.lastClickedElementLabel.isNullOrBlank()) {
                    session.failedElementsBlacklist.add("'${session.lastClickedElementLabel}' in ${session.lastClickedPackage}")
                }
                if (session.lastClickedElementId != null) {
                    session.failedElementsBlacklist.add("#${session.lastClickedElementId} in ${session.lastClickedPackage}")
                }
                if (session.errorOrStuckStrikeCount >= 2) {
                    val targetDesc = session.lastClickedElementLabel?.takeIf { it.isNotBlank() }
                        ?: session.lastClickedElementId?.let { "#$it" }
                        ?: decision.action.name
                    val pkgNow = afterSnapshot.packageName.ifBlank { beforeSnapshot.packageName }
                    val note = "Unresponsive control '$targetDesc' (${decision.action.name}) on ${pkgNow.substringAfterLast('.')}"
                    if (session.failedApproachesInSession.none { it == note }) {
                        session.failedApproachesInSession.add(note)
                        if (session.failedApproachesInSession.size > 10) session.failedApproachesInSession.removeAt(0)
                        TapMindErrorMemoryStore.recordFailure(applicationContext, pkgNow, note)
                    }
                }
            }
            session.lastStepVerificationSummary =
                "Step $stepNum [${decision.action}] NO EFFECT / UNCONFIRMED ✗ ($pkgDiff$newUiDiff$loadingWarning$typeWarning | Raw: $executionOutcome). Verify on LIVE_SCREEN_UI whether it needs wait_and_watch or a different control!"
            session.actionHistory.add("Verify Step $stepNum: UNCONFIRMED ✗ -> Re-verify")
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "⚠️ Verification Check: स्टेप $stepNum (${decision.action}) का स्क्रीन पर असर कन्फर्म नहीं हुआ — AI दुबारा चेक करके सही कदम उठाएगा।",
                actionBadge = "RETRY CHECK ↻"
            )
        }
    }

    private suspend fun completeTaskWithSummary(
        session: AgentLoopSessionState,
        snapshot: ScreenUiSnapshot,
        decision: AgentActionDecision
    ) {
        val defaultCompleteSuggestions = SuperAvonAiClient.buildDefaultNextTaskSuggestions(
            goal = session.activeUserCommand,
            currentPackage = snapshot.packageName,
            remainingMilestones = emptyList(),
            searchKeywords = session.plannedSearchKeywords
        )
        val nextSuggestions = (decision.suggestedNextTasks.filter { it.isNotBlank() } + defaultCompleteSuggestions)
            .distinct()
            .take(3)
        val doneHindi = buildCompletionAnnouncementHindi(
            rawSpokenHindi = decision.spokenHindi,
            thought = decision.thought,
            activeGoal = session.activeUserCommand
        )
        val finalChecklist = formatChecklistProgressSummary(session)
        val (_, totalDoneSteps) = currentStepProgress(session)

        val summaryText = buildString {
            append("✅ Task Complete & Auto-Paused ⏸️ (Step $totalDoneSteps/$totalDoneSteps)")
            if (decision.verificationEvidence.isNotBlank()) {
                append("\n${decision.verificationEvidence}")
            }
            if (finalChecklist.isNotBlank()) {
                append("\n📋 Completed Checklist:\n$finalChecklist")
            }
            if (session.workingMemoryNotes.isNotEmpty()) {
                append("\n🧠 Key Findings: ${session.workingMemoryNotes.joinToString(" | ")}")
            }
        }

        chatRepository.addSystemMessage(
            text = summaryText,
            badge = "DONE • PAUSED ⏸️",
            suggestedTasks = nextSuggestions
        )

        chatRepository.markActiveSessionTaskCompleted()
        chatRepository.resetTaskExecutionMemory()
        LongTaskCheckpointStore.clear(applicationContext)
        runCatching { notificationManager.cancel(TASK_INTERRUPTED_NOTIFICATION_ID) }

        // Keep persistent Task Mode Gemini 4 Live WebSocket OPEN across finished tasks until explicit Disconnect!
        session.liveVideoStreamJob?.cancel()
        closePipeIfEphemeral(session.livePipe)
        activeLoopSession = null
        releaseLongTaskWakeLock()

        val completedIdx = activePlanExecutionIdx
        val batchList = activePlanExecutionItems
        if (completedIdx >= 0 && completedIdx < batchList.size && !isHardKilledByUser) {
            AgentRuntimeState.markTaskPlanItemCompleted(completedIdx)
            val doneHeading = batchList.getOrNull(completedIdx)?.heading.orEmpty()
            val syncDone = "Execute Mode completed Task #${completedIdx + 1}: $doneHeading"
            AgentRuntimeState.appendPlanExecuteSyncNote(syncDone)
            com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory(syncDone)
            val updatedItems = AgentRuntimeState.state.value.taskPlanItems
            val nextIdx = ((completedIdx + 1) until updatedItems.size)
                .firstOrNull { updatedItems[it].status == TaskPlanStatus.PENDING }
            if (nextIdx != null) {
                activePlanExecutionIdx = nextIdx
                activePlanExecutionItems = updatedItems
                AgentRuntimeState.markTaskPlanItemRunning(nextIdx)
                val nextTask = updatedItems[nextIdx]
                if (!isExecuteModeSilentNow()) {
                    speakTaskStatusOnSpeaker(
                        devanagariText = "टास्क ${completedIdx + 1} पूरा हुआ। अब अगला टास्क ${nextIdx + 1} शुरू कर रहा हूँ: ${nextTask.heading}",
                        flushQueue = true
                    )
                }
                AgentRuntimeState.update {
                    it.copy(
                        status = AgentRunStatus.PLANNING,
                        isTaskCompletedPaused = false,
                        activeGoal = nextTask.heading,
                        liveStatusLine = "▶️ Starting Task #${nextIdx + 1}: ${nextTask.heading}",
                        activeActionBadge = "TASK ${nextIdx + 1}/${updatedItems.size}"
                    )
                }
                val promptToRun = buildFullSavedPlanPromptForExecute(
                    items = updatedItems,
                    activeIndex = nextIdx,
                    overview = AgentRuntimeState.state.value.taskPlanOverview
                ).ifBlank { nextTask.detailedPrompt.ifBlank { nextTask.heading } }
                serviceScope.launch(Dispatchers.Main) {
                    if (!isHardKilledByUser) {
                        launchAgentTask(promptToRun, fromNotification = false, isPlannedBatchStep = true)
                    }
                }
                return
            } else {
                activePlanExecutionIdx = -1
                activePlanExecutionItems = emptyList()
                val nextPlannedBatch = queuedPlanBatches.poll()
                AgentRuntimeState.setQueuedPlanBatchesCount(queuedPlanBatches.size)
                if (nextPlannedBatch != null && nextPlannedBatch.second.isNotEmpty()) {
                    AgentRuntimeState.setTaskPlanItems(nextPlannedBatch.first, nextPlannedBatch.second)
                    serviceScope.launch(Dispatchers.Main) {
                        if (!isHardKilledByUser) {
                            startPlannedExecutionBatch()
                        }
                    }
                    return
                }
            }
        } else if (!isHardKilledByUser && AgentRuntimeState.state.value.taskPlanItems.isNotEmpty()) {
            // Mark the mirrored Gemini 4 Live checklist card completed on verified finish_task.
            AgentRuntimeState.markTaskPlanItemCompleted(0)
        }

        var nextQueuedTask: String? = null
        while (true) {
            val polled = queuedFollowUpTasks.poll()?.trim() ?: break
            if (polled.isNotBlank()) {
                nextQueuedTask = polled
                break
            }
        }

        if (nextQueuedTask != null && !isHardKilledByUser) {
            val shortNext = nextQueuedTask.take(70)
            chatRepository.addSystemMessage(
                text = "▶️ Task 1 completed cleanly! Auto-starting queued task: $shortNext",
                badge = "NEXT QUEUED ▶️"
            )
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.PLANNING,
                    isTaskCompletedPaused = false,
                    activeGoal = nextQueuedTask,
                    liveStatusLine = "▶️ Starting queued task: $shortNext",
                    activeActionBadge = "THINKING"
                )
            }
            updateLiveNotificationAndHud(
                title = "TapMind • Next Queued Task",
                body = shortNext,
                badge = "THINKING",
                isPaused = false,
                isRunning = true,
                isListeningMic = false,
                showHud = true
            )
            // Launch outside completeTaskWithSummary's current coroutine so launchAgentTask won't cancel itself
            val queuedPromptToStart = nextQueuedTask
            serviceScope.launch(Dispatchers.Main) {
                if (!isHardKilledByUser) {
                    launchAgentTask(queuedPromptToStart, fromNotification = false)
                }
            }
            return
        }

        // 1. AUTO-PAUSE IMMEDIATELY ON VERIFIED COMPLETION (strictly silent — zero voice announcement!)
        val isFloatingNow = AgentRuntimeState.state.value.isFloatingSkydiveActive
        AgentRuntimeState.update {
            val shouldSetCompletionReply = isFloatingNow && it.floatingReplyText.isBlank()
            it.copy(
                status = AgentRunStatus.PAUSED,
                isTaskCompletedPaused = true,
                liveStatusLine = "✅ Paused ⏸️ • Task Complete",
                activeActionBadge = "DONE • PAUSED ⏸️",
                isListeningVoice = false,
                pendingUpfrontInputs = null,
                floatingReplyText = if (shouldSetCompletionReply) {
                    decision.verificationEvidence.ifBlank { doneHindi }
                } else {
                    it.floatingReplyText
                },
                floatingReplySeq = if (shouldSetCompletionReply) {
                    it.floatingReplySeq + 1L
                } else {
                    it.floatingReplySeq
                }
            )
        }

        // 2. Show Auto-Paused + Completed state on HUD and Live Notification with next task suggestions
        updateLiveNotificationAndHud(
            title = "✅ TapMind • Task Complete (Paused ⏸️)",
            body = decision.verificationEvidence.ifBlank { session.activeUserCommand },
            badge = "DONE • PAUSED ⏸️",
            isPaused = true,
            isRunning = false,
            isListeningMic = false,
            suggestedNextTasks = nextSuggestions,
            showHud = true
        )

        // 2b. Clear stale errors and fire a high-priority OS notification banner
        AgentRuntimeState.setLastTaskError("")
        postTaskCompletedAlertNotification(
            goal = session.activeUserCommand,
            summaryHindi = doneHindi
        )

        // 2c. Announce completion on connected Band speaker or local phone speaker TTS (unless muted)
        if (!isExecuteModeSilentNow()) {
            val finalVoiceLine = DynamicTaskStepVoiceBuilder.buildFinalDoneAnnouncement(
                rawGoal = session.activeUserCommand,
                verificationEvidence = decision.verificationEvidence,
                fallbackHindi = doneHindi
            )
            speakTaskStatusOnSpeaker(devanagariText = finalVoiceLine, flushQueue = true)
        }
        restoreWakeWordStandbyIfEnabled(delayMs = 550L)
    }

    private fun resolveAppDisplayLabelForPackage(packageName: String): String {
        if (packageName.isBlank()) return ""
        return runCatching {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString().trim()
        }.getOrElse {
            packageName.substringAfterLast('.').replaceFirstChar { ch -> ch.uppercaseChar() }
        }
    }

    private suspend fun askUserPermissionForRiskyStep(
        liveA11y: TapMindAccessibilityService,
        warningSummary: String,
        spokenQuestionHindi: String,
        stepNum: Int,
        actionHistory: MutableList<String>,
        scrollOnDecline: Boolean = true
    ): Boolean {
        val choiceDeferred = CompletableDeferred<Boolean>()

        chatRepository.addSystemMessage(
            text = "🛡️ Permission Requested:\n$warningSummary\n🔊 $spokenQuestionHindi",
            badge = "PERMISSION? 🛡️",
            suggestedTasks = listOf(
                "हाँ, परमिशन है",
                "नहीं, इसे छोड़ दो"
            )
        )

        updateLiveNotificationAndHud(
            title = "TapMind • परमिशन चाहिए",
            body = spokenQuestionHindi,
            badge = "ALLOW? 🛡️",
            isPaused = false,
            isRunning = true,
            alternativeLabel = "✓ हाँ, परमिशन है",
            onAcceptAlternative = {
                if (!choiceDeferred.isCompleted) choiceDeferred.complete(true)
            },
            onRefuseAndRetrySame = {
                if (!choiceDeferred.isCompleted) choiceDeferred.complete(false)
            }
        )

        voiceController.speakDevanagariAndWait(spokenQuestionHindi)

        if (!choiceDeferred.isCompleted && PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
            val spokenReply = voiceController.listenForUserVoiceReply(timeoutMs = 9500L)
            if (!spokenReply.isNullOrBlank() && !choiceDeferred.isCompleted) {
                chatRepository.addUserMessage("🎙️ $spokenReply")
                val eval = SuperAvonAiClient.interpretUserVoiceReplyWithAi(
                    questionAsked = spokenQuestionHindi,
                    userSpokenReply = spokenReply,
                    currentTaskGoal = warningSummary
                )
                when (eval.intent) {
                    UserVoiceReplyIntent.CLOSE_AGENT -> {
                        if (SuperAvonAiClient.isExplicitSelfCloseTapMindCommand(spokenReply)) {
                            val closeHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, मैं बंद हो रहा हूँ।" }
                            voiceController.speakDevanagariAndWait(closeHindi)
                            executeEmergencyHardKill()
                            return false
                        } else {
                            // Do NOT close TapMind on ambiguous speech during permission check — just decline this risky step safely
                            return false
                        }
                    }
                    UserVoiceReplyIntent.PAUSE_AGENT -> {
                        val pauseHindi = eval.spokenHindiResponse.ifBlank { "आपके कहने पर पॉज़ हो गया हूँ।" }
                        pauseExecution(
                            reason = pauseHindi,
                            speakAloud = true
                        )
                        return false
                    }
                    UserVoiceReplyIntent.DECLINE_STEP -> {
                        choiceDeferred.complete(false)
                    }
                    UserVoiceReplyIntent.APPROVE,
                    UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION -> {
                        choiceDeferred.complete(true)
                    }
                }
            }
        }

        val approved = if (choiceDeferred.isCompleted) {
            choiceDeferred.await()
        } else {
            false
        }

        return if (approved) {
            val okHindi = "ठीक है, आपकी परमिशन मिल गई है।"
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "User granted permission: $warningSummary\n🔊 $okHindi",
                actionBadge = "PERMITTED ✓"
            )
            voiceController.speakDevanagariNonBlocking(okHindi)
            true
        } else {
            val skipHindi = "ठीक है, मैं इस स्टेप को छोड़ रहा हूँ।"
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "Skipped permission-gated step ($warningSummary)\n🔊 $skipHindi",
                actionBadge = "SKIPPED ↻"
            )
            voiceController.speakDevanagariNonBlocking(skipHindi)
            if (scrollOnDecline) {
                liveA11y.performScrollGesture("DOWN")
            }
            actionHistory.add("Step $stepNum [PERMISSION_DECLINED]: Skipped '$warningSummary'")
            false
        }
    }

    private fun formatLiveActionHudDetail(decision: AgentActionDecision): String {
        val label = decision.targetLabel?.trim()?.takeIf { it.isNotBlank() }
        val viewId = decision.targetViewIdName?.trim()?.takeIf { it.isNotBlank() }
        val elemRef = decision.elementId?.let { "#$it" }
        return when (decision.action) {
            AgentActionType.CLICK -> "Click ${label ?: viewId ?: elemRef ?: decision.x?.let { "($it,${decision.y ?: 0})" } ?: ""}".trim()
            AgentActionType.LONG_CLICK -> "Long Press ${label ?: elemRef ?: ""}".trim()
            AgentActionType.TYPE -> "Type ${decision.text?.take(22).orEmpty()}".trim()
            AgentActionType.SCROLL -> "Scroll ${decision.direction ?: "DOWN"}"
            AgentActionType.SWIPE -> "Swipe screen"
            AgentActionType.TAP_XY -> "Tap (${decision.x ?: 0}, ${decision.y ?: 0})"
            AgentActionType.OPEN_APP -> "Open ${decision.appNameOrPackage ?: decision.text ?: "app"}"
            AgentActionType.OPEN_ACTIVITY -> "Launch ${decision.activityName?.substringAfterLast('.') ?: decision.appNameOrPackage ?: "screen"}"
            AgentActionType.OPEN_URL -> "Open ${decision.url ?: decision.text ?: "URL"}"
            AgentActionType.DIAL_NUMBER -> "Dial ${decision.phoneNumber ?: decision.targetLabel ?: decision.text ?: ""}".trim()
            AgentActionType.SEND_SMS -> "SMS ${decision.phoneNumber ?: decision.targetLabel ?: ""}".trim()
            AgentActionType.SHARE_TEXT -> "Share ${decision.text?.take(18).orEmpty()}".trim()
            AgentActionType.KEY_PRESS -> "Key ${decision.text ?: ""}".trim()
            AgentActionType.CLIPBOARD_SET -> "Clipboard copy"
            AgentActionType.CLIPBOARD_GET -> "Clipboard read"
            AgentActionType.MEDIA_CONTROL -> "Media ${decision.text ?: ""}".trim()
            AgentActionType.SYSTEM_SETTINGS -> "Settings ${decision.text ?: ""}".trim()
            AgentActionType.DEVICE_UTILITY -> "Utility ${decision.text ?: ""}".trim()
            AgentActionType.PEEK_NOTIFICATIONS -> "Peek notifications"
            AgentActionType.INSPECT_APP -> "Inspect ${decision.appNameOrPackage ?: "app"}"
            AgentActionType.BACK -> "Back"
            AgentActionType.HOME -> "Home"
            AgentActionType.HIGHLIGHT_SCREEN -> "Highlight ${label ?: decision.text ?: "screen"}".trim()
            AgentActionType.WAIT -> "Wait ${decision.waitSeconds ?: 1}s"
            else -> decision.action.name.lowercase().replaceFirstChar { it.uppercase() }
        }
    }

    private suspend fun flashTargetHighlightBeforeAction(
        a11y: TapMindAccessibilityService,
        rect: Rect?,
        label: String
    ) {
        val stateNow = AgentRuntimeState.state.value
        if ((!stateNow.isScreenHighlighterEnabled && !stateNow.isDemoMaxStreamingEnabled) || rect == null || rect.isEmpty) {
            return
        }
        a11y.flashTargetHighlight(
            rect = rect,
            label = label.take(36),
            accentColor = Color.rgb(0, 245, 212),
            durationMs = 280L
        )
        delay(180L)
    }

    private suspend fun executeDecisionOnDevice(
        session: AgentLoopSessionState,
        a11y: TapMindAccessibilityService,
        decision: AgentActionDecision,
        forcePhysicalTouch: Boolean = false
    ): String {
        return when (decision.action) {
            AgentActionType.OPEN_APP -> {
                val targetApp = (decision.appNameOrPackage ?: decision.text ?: "").trim()
                if (targetApp.isBlank()) {
                    "Failed: No appName provided for OPEN_APP"
                } else if (AppLauncherHelper.isBlockedSettingsTarget(targetApp)) {
                    val qs = a11y.performSystemGlobalKeyAction("QUICK_SETTINGS")
                    "Blocked Settings app ('$targetApp') to keep Accessibility ON. Alternative used: $qs"
                } else {
                    val currentPkg = a11y.getCurrentForegroundPackage()
                    if (AppLauncherHelper.isTargetAppAlreadyOpen(currentPkg, targetApp)) {
                        "Already inside $targetApp (skipped restart)"
                    } else {
                        val ok = AppLauncherHelper.launchAppByNameOrPackage(applicationContext, targetApp)
                        if (ok) {
                            "Opened '$targetApp' directly via package launcher."
                        } else {
                            "Direct package launch failed for '$targetApp'. Fallback: call check_installed_apps('$targetApp') for exact package name, or tap the app icon on the Home screen/drawer."
                        }
                    }
                }
            }
            AgentActionType.OPEN_ACTIVITY -> {
                val outcome = AppLauncherHelper.launchDirectActivityOrIntent(
                    context = applicationContext,
                    appNameOrPackage = decision.appNameOrPackage,
                    activityName = decision.activityName,
                    intentAction = decision.intentAction,
                    queryOrText = decision.text,
                    dataUri = decision.url
                )
                outcome
            }
            AgentActionType.OPEN_URL -> {
                val urlOrQuery = decision.url ?: decision.text ?: ""
                val ok = AppLauncherHelper.openUrlOrSearchInBrowser(
                    context = applicationContext,
                    rawUrlOrQuery = urlOrQuery,
                    preferChrome = true,
                    preferYouTube = false
                )
                if (ok) "Opened URL/Search '$urlOrQuery'" else "Failed to open URL '$urlOrQuery'"
            }
            AgentActionType.CLICK -> {
                val id = decision.elementId
                if (id != null) {
                    val bounds = a11y.getSnapshotElementBounds(id)
                    flashTargetHighlightBeforeAction(a11y, bounds, decision.targetLabel ?: "Tap #$id")
                    val ok = a11y.clickElementExact(id, forcePhysicalTouch = true)
                    if (ok) {
                        "Physical-touch clicked element #$id"
                    } else if (decision.x != null && decision.y != null) {
                        val (px, py) = resolveScreenTapPixels(decision.x, decision.y)
                        val tapOk = a11y.dispatchTapGesture(px, py)
                        if (tapOk) {
                            "Fallback physical tap @(${px.toInt()}, ${py.toInt()}) after #$id miss"
                        } else {
                            "Failed element #$id click and coordinate tap"
                        }
                    } else {
                        "Failed element #$id click"
                    }
                } else if (decision.x != null && decision.y != null) {
                    val (px, py) = resolveScreenTapPixels(decision.x, decision.y)
                    val tapRect = Rect(
                        (px - 60f).toInt().coerceAtLeast(0),
                        (py - 45f).toInt().coerceAtLeast(0),
                        (px + 60f).toInt(),
                        (py + 45f).toInt()
                    )
                    flashTargetHighlightBeforeAction(a11y, tapRect, decision.targetLabel ?: "Tap")
                    val ok = a11y.dispatchTapGesture(px, py)
                    if (ok) "Tapped @(${px.toInt()}, ${py.toInt()})" else "Failed tap gesture"
                } else {
                    "Failed: No elementId provided for CLICK"
                }
            }
            AgentActionType.LONG_CLICK -> {
                val id = decision.elementId
                if (id != null) {
                    val bounds = a11y.getSnapshotElementBounds(id)
                    flashTargetHighlightBeforeAction(a11y, bounds, decision.targetLabel ?: "Hold #$id")
                    val ok = a11y.longClickElementExact(id)
                    if (ok) "Long-clicked element #$id" else "Failed long-click on #$id"
                } else if (decision.x != null && decision.y != null) {
                    val (px, py) = resolveScreenTapPixels(decision.x, decision.y)
                    val ok = a11y.longClickAtPoint(px, py, (decision.durationMs ?: 580).toLong())
                    if (ok) "Long-clicked @(${px.toInt()}, ${py.toInt()})" else "Failed long-click @(${px.toInt()}, ${py.toInt()})"
                } else {
                    "Failed: No elementId or coordinates provided for LONG_CLICK"
                }
            }
            AgentActionType.TYPE -> {
                val query = decision.text.orEmpty()
                val bounds = decision.elementId?.let { a11y.getSnapshotElementBounds(it) }
                flashTargetHighlightBeforeAction(a11y, bounds, decision.targetLabel ?: "Type")
                val ok = a11y.typeTextExact(
                    elementId = decision.elementId,
                    textToType = query,
                    pressEnter = decision.pressEnter
                )
                if (ok) "Typed '$query' (enter=${decision.pressEnter})" else "Failed to type '$query'"
            }
            AgentActionType.SCROLL -> {
                val dir = decision.direction ?: "DOWN"
                val rawTarget = (decision.text ?: decision.targetLabel)?.trim().orEmpty()
                val genericScrollWords = setOf(
                    "down", "up", "left", "right",
                    "scroll", "scroll down", "scroll up", "scroll left", "scroll right",
                    "page", "screen", "list", "feed", "content", "view", "bottom", "top", "more", "next", "prev", "previous"
                )
                val scrollTarget = if (rawTarget.lowercase() in genericScrollWords || rawTarget.length <= 1) "" else rawTarget
                if (scrollTarget.isNotBlank()) {
                    val found = a11y.scrollToFindText(scrollTarget, direction = dir, maxSwipes = 4)
                    if (found != null) {
                        "Scrolled $dir and found visible target #${found.id} '${found.label.take(40)}'"
                    } else {
                        "Scrolled $dir looking for '$scrollTarget' (not yet visible)"
                    }
                } else {
                    val requestedSteps = decision.scrollSteps.coerceIn(1, 3)
                    val ok = a11y.performScrollGesture(
                        direction = dir,
                        scrollSteps = requestedSteps,
                        scrollPixels = decision.scrollPixels
                    )
                    if (ok) {
                        "Scrolled $dir (${requestedSteps} step(s) — inspecting new screen)"
                    } else {
                        "Scroll $dir reached boundary or container did not move — inspect screen or try alternate action/swipe."
                    }
                }
            }
            AgentActionType.TAP_XY -> {
                val (px, py) = resolveScreenTapPixels(decision.x, decision.y)
                val tapRect = Rect(
                    (px - 60f).toInt().coerceAtLeast(0),
                    (py - 45f).toInt().coerceAtLeast(0),
                    (px + 60f).toInt(),
                    (py + 45f).toInt()
                )
                flashTargetHighlightBeforeAction(a11y, tapRect, decision.targetLabel ?: "Tap")
                val ok = a11y.dispatchTapGesture(px, py)
                if (ok) "Tapped @(${px.toInt()}, ${py.toInt()})" else "Failed tap @(${px.toInt()}, ${py.toInt()})"
            }
            AgentActionType.PEEK_NOTIFICATIONS -> {
                val extracted = a11y.peekNotificationShadeAndExtractData()
                if (extracted.isNotBlank()) {
                    session.workingMemoryNotes.add("Notification/OTP Data: $extracted")
                }
                "Peeked notifications: $extracted"
            }
            AgentActionType.INSPECT_APP -> {
                val targetApp = (decision.appNameOrPackage ?: decision.text ?: "").trim()
                if (targetApp.isNotBlank()) {
                    val xRay = AppLauncherHelper.getDeepAppXRayInfo(applicationContext, listOf(targetApp))
                    session.requestedDeepAppXRayMap[targetApp.lowercase()] = xRay
                    session.workingMemoryNotes.add("Inspected App X-Ray for '$targetApp'")
                    "Loaded Deep App X-Ray for '$targetApp'"
                } else {
                    "Failed: No appName provided for INSPECT_APP"
                }
            }
            AgentActionType.BACK -> {
                a11y.performNavigateBack()
                "Pressed Back"
            }
            AgentActionType.HOME -> {
                a11y.performNavigateHome()
                "Pressed Home"
            }
            AgentActionType.DIAL_NUMBER -> {
                val target = (decision.phoneNumber ?: decision.targetLabel ?: decision.text ?: "").trim()
                AppLauncherHelper.openPhoneDialer(applicationContext, target)
            }
            AgentActionType.SEND_SMS -> {
                val recipients = (decision.phoneNumber ?: decision.targetLabel ?: "").trim()
                val msg = decision.text.orEmpty()
                AppLauncherHelper.openSmsComposer(applicationContext, recipients, msg)
            }
            AgentActionType.SHARE_TEXT -> {
                val body = decision.text.orEmpty()
                AppLauncherHelper.sharePlainText(applicationContext, body, decision.targetLabel)
            }
            AgentActionType.SWIPE -> {
                val hasExplicitCoords = decision.x != null && decision.y != null && decision.x2 != null && decision.y2 != null
                val (normSx, normSy, normEx, normEy) = if (hasExplicitCoords) {
                    listOf(decision.x!!, decision.y!!, decision.x2!!, decision.y2!!)
                } else {
                    when (decision.direction?.trim()?.uppercase()) {
                        "UP" -> listOf(500, 260, 500, 780)
                        "LEFT" -> listOf(840, 520, 160, 520)
                        "RIGHT" -> listOf(160, 520, 840, 520)
                        else -> listOf(500, 780, 500, 260)
                    }
                }
                val (sx, sy) = resolveScreenTapPixels(normSx, normSy)
                val (ex, ey) = resolveScreenTapPixels(normEx, normEy)
                val dur = (decision.durationMs ?: 380).toLong().coerceAtLeast(150L)
                val ok = a11y.dispatchCustomSwipeGesture(sx, sy, ex, ey, dur)
                if (ok) {
                    "Swiped (${sx.toInt()},${sy.toInt()}) -> (${ex.toInt()},${ey.toInt()})"
                } else {
                    "Failed swipe (${sx.toInt()},${sy.toInt()}) -> (${ex.toInt()},${ey.toInt()})"
                }
            }
            AgentActionType.KEY_PRESS -> {
                val keyName = (decision.text ?: decision.targetLabel ?: "ENTER").trim()
                a11y.performSystemGlobalKeyAction(keyName)
            }
            AgentActionType.CLIPBOARD_SET -> {
                val clipVal = decision.text.orEmpty()
                if (clipVal.isBlank()) {
                    "Failed: Blank text for CLIPBOARD_SET"
                } else {
                    a11y.copyToPhoneClipboard(decision.targetLabel ?: "TapMind", clipVal)
                    session.workingMemoryNotes.add("Clipboard set: $clipVal")
                    "Copied text to clipboard (${clipVal.length} chars)"
                }
            }
            AgentActionType.CLIPBOARD_GET -> {
                val clipVal = a11y.getFromPhoneClipboard()
                if (clipVal.isNotBlank()) {
                    session.workingMemoryNotes.add("Clipboard read: $clipVal")
                    "Clipboard text: $clipVal"
                } else {
                    "Clipboard is currently empty"
                }
            }
            AgentActionType.MEDIA_CONTROL -> {
                val cmd = (decision.text ?: decision.targetLabel ?: "PLAY_PAUSE").trim()
                AppLauncherHelper.dispatchMediaControlCommand(applicationContext, cmd)
            }
            AgentActionType.SYSTEM_SETTINGS -> {
                val raw = (decision.text ?: decision.targetLabel ?: "").trim()
                val lower = raw.lowercase()
                when {
                    raw.startsWith("{") -> {
                        val directRes = TapMindDirectSystemApi.dispatchRawToolPayload(applicationContext, raw)
                        val missing = directRes.missingPermissionId
                        if (!directRes.success && !missing.isNullOrBlank()) {
                            postMissingDirectApiPermissionNotification(missing, directRes.message)
                        }
                        directRes.message
                    }
                    lower.contains("volume") || lower.contains("brightness") || lower.contains("dnd") ||
                        lower.contains("ringer") || lower.contains("vibrate") || lower.contains("silent") ||
                        lower.contains("torch") || lower.contains("flash") || lower.contains("audio") ||
                        lower.contains("mute") -> {
                        val directRes = TapMindDirectSystemApi.dispatchRawToolPayload(applicationContext, raw)
                        val missing = directRes.missingPermissionId
                        if (!directRes.success && !missing.isNullOrBlank()) {
                            postMissingDirectApiPermissionNotification(missing, directRes.message)
                        }
                        directRes.message
                    }
                    else -> {
                        val qs = a11y.performSystemGlobalKeyAction("QUICK_SETTINGS")
                        "Settings app is strictly blocked to keep Accessibility ON. Opened Quick Settings instead ($qs) — toggle '$raw' directly from the shade."
                    }
                }
            }
            AgentActionType.DEVICE_UTILITY -> {
                val raw = (decision.text ?: decision.targetLabel ?: "status").trim()
                val lower = raw.lowercase()
                when {
                    raw.startsWith("{") -> {
                        val directRes = TapMindDirectSystemApi.dispatchRawToolPayload(applicationContext, raw)
                        val missing = directRes.missingPermissionId
                        if (!directRes.success && !missing.isNullOrBlank()) {
                            postMissingDirectApiPermissionNotification(missing, directRes.message)
                        }
                        directRes.message
                    }
                    lower == "torch_on" || lower == "flashlight_on" -> {
                        TapMindDirectSystemApi.dispatchJson(
                            applicationContext,
                            "torch",
                            org.json.JSONObject().put("action", "set_torch").put("enabled", true)
                        ).message
                    }
                    lower == "torch_off" || lower == "flashlight_off" -> {
                        TapMindDirectSystemApi.dispatchJson(
                            applicationContext,
                            "torch",
                            org.json.JSONObject().put("action", "set_torch").put("enabled", false)
                        ).message
                    }
                    lower == "torch" || lower == "flashlight" -> {
                        TapMindDirectSystemApi.dispatchJson(
                            applicationContext,
                            "torch",
                            org.json.JSONObject().put("action", "toggle_torch")
                        ).message
                    }
                    lower == "stop_alarm" -> {
                        withContext(Dispatchers.Main) {
                            stopAlarmRinging(speakConfirmation = false, addStopChatMessage = false)
                        }
                        "Stopped ringing alarm"
                    }
                    lower == "cancel_timer" -> {
                        withContext(Dispatchers.Main) {
                            cancelStudyTimer(speakConfirmation = false)
                        }
                        "Cancelled study timer/alarm"
                    }
                    lower == "sos" -> {
                        val sosRes = TapMindUtilityEngine.dispatchEmergencySos(applicationContext)
                        sosRes.displaySummary
                    }
                    lower.startsWith("timer:") -> {
                        val parts = raw.split(':')
                        val mins = parts.getOrNull(1)?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 10
                        val lbl = parts.getOrNull(2)?.trim()?.takeIf { it.isNotBlank() } ?: "TapMind Timer"
                        withContext(Dispatchers.Main) {
                            startStudyTimer(mins * 60, lbl)
                        }
                        "Started '$lbl' for $mins minutes"
                    }
                    lower.startsWith("set_alarm:") -> {
                        val parts = raw.split(':')
                        val hour = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 7
                        val min = parts.getOrNull(2)?.trim()?.toIntOrNull() ?: 0
                        val msg = parts.getOrNull(3)?.trim().orEmpty()
                        AppLauncherHelper.openSystemClockAlarm(applicationContext, hour, min, msg)
                    }
                    lower.contains("volume") || lower.contains("brightness") || lower.contains("dnd") ||
                        lower.contains("vibrate") || lower.contains("ringer") -> {
                        val directRes = TapMindDirectSystemApi.dispatchRawToolPayload(applicationContext, raw)
                        val missing = directRes.missingPermissionId
                        if (!directRes.success && !missing.isNullOrBlank()) {
                            postMissingDirectApiPermissionNotification(missing, directRes.message)
                        }
                        directRes.message
                    }
                    else -> {
                        TapMindUtilityEngine.buildOfflineStatusReport(applicationContext).displayText
                    }
                }
            }
            AgentActionType.WAIT -> {
                val requestedSecs = decision.waitSeconds ?: 0
                if (requestedSecs > 0) {
                    executeDynamicSmartWait(
                        session = session,
                        a11y = a11y,
                        waitSeconds = requestedSecs.coerceAtLeast(1),
                        waitUntilText = decision.waitUntilText,
                        reasonHindi = decision.spokenHindi.ifBlank { decision.thought }
                    )
                } else {
                    a11y.awaitUiEventOrChangeFast(500L)
                    "Waited briefly for UI"
                }
            }
            AgentActionType.HIGHLIGHT_SCREEN -> {
                val dm = resources.displayMetrics
                val sw = dm.widthPixels.coerceAtLeast(1)
                val sh = dm.heightPixels.coerceAtLeast(1)
                val matchedNode = if (decision.elementId != null || !decision.targetLabel.isNullOrBlank() || !decision.targetViewIdName.isNullOrBlank()) {
                    a11y.findOrScrollToSubAgentTarget(
                        targetElementId = decision.elementId,
                        targetViewIdName = decision.targetViewIdName,
                        targetLabel = decision.targetLabel,
                        allowSameScreenIdMatch = true
                    )
                } else {
                    null
                }
                val rectPx = when {
                    matchedNode != null && !matchedNode.bounds.isEmpty -> RectF(matchedNode.bounds)
                    decision.x != null && decision.y != null -> TapMindScreenHighlightOverlay.computeNormalizedRectPx(
                        normX = decision.x,
                        normY = decision.y,
                        normWidth = decision.width,
                        normHeight = decision.height,
                        screenWidthPx = sw,
                        screenHeightPx = sh
                    )
                    else -> null
                }
                if (rectPx == null || rectPx.isEmpty) {
                    "Failed to locate screen highlight target"
                } else {
                    val label = (decision.text ?: decision.targetLabel ?: matchedNode?.label ?: "Highlighted").trim().take(48)
                    val shape = when (decision.highlightShape?.trim()?.uppercase()) {
                        "PULSE_CIRCLE", "CIRCLE" -> HighlightShape.PULSE_CIRCLE
                        "SPOTLIGHT_BOX", "SPOTLIGHT" -> HighlightShape.SPOTLIGHT_BOX
                        else -> HighlightShape.ROUNDED_BOX
                    }
                    val dimBg = decision.spotlight || shape == HighlightShape.SPOTLIGHT_BOX
                    val durationMs = (decision.durationMs ?: 4800).toLong().coerceIn(600L, 20_000L)
                    a11y.showScreenHighlights(
                        highlights = listOf(
                            ScreenHighlightSpec(
                                rectPx = rectPx,
                                label = label,
                                accentColor = Color.rgb(0, 245, 212),
                                shape = shape,
                                dimBackground = dimBg
                            )
                        ),
                        durationMs = durationMs
                    )
                    AgentRuntimeState.update { it.copy(activeScreenHighlightLabel = label) }
                    delay(380L)
                    "Highlighted '$label' on screen (${durationMs / 1000}s)"
                }
            }
            AgentActionType.ASK_USER,
            AgentActionType.PAUSE_FOR_USER,
            AgentActionType.PROPOSE_ERROR_SOLUTION,
            AgentActionType.ASK_RISKY_STEP_PERMISSION,
            AgentActionType.DONE -> "Handled"
        }
    }

    /**
     * Zero-Wrong-Touch Live Target Guard for single actions:
     * Before executing CLICK / LONG_CLICK / TYPE, verifies that `#elementId` on the LIVE screen
     * STILL matches `targetLabel` or `targetViewIdName`. If the UI shifted due to an ad or animation,
     * locks onto the real button's updated `#id` or returns `null` (so AI never taps the wrong button!).
     */
    private suspend fun resolveSingleActionTargetForZeroWrongTouch(
        a11y: TapMindAccessibilityService,
        decision: AgentActionDecision
    ): AgentActionDecision? {
        val isElementAction = decision.action == AgentActionType.CLICK ||
            decision.action == AgentActionType.LONG_CLICK ||
            decision.action == AgentActionType.TYPE
        if (!isElementAction) return decision
        if (decision.targetLabel.isNullOrBlank() && decision.targetViewIdName.isNullOrBlank()) {
            return decision
        }
        val matchedNode = a11y.findOrScrollToSubAgentTarget(
            targetElementId = decision.elementId,
            targetViewIdName = decision.targetViewIdName,
            targetLabel = decision.targetLabel,
            expectedScreenMarker = null,
            requireEditable = (decision.action == AgentActionType.TYPE),
            allowSameScreenIdMatch = true
        )
        return when {
            matchedNode != null -> decision.copy(elementId = matchedNode.id)
            decision.action == AgentActionType.CLICK && decision.x != null && decision.y != null -> {
                decision.copy(action = AgentActionType.TAP_XY)
            }
            else -> null
        }
    }

    /**
     * Scales normalized `0..1000` coordinates from AI Vision/Tool calls cleanly to physical display pixels,
     * while preserving raw pixel values if an integer exceeds 1000.
     */
    private fun resolveScreenTapPixels(rawX: Int?, rawY: Int?): Pair<Float, Float> {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1)
        val h = dm.heightPixels.coerceAtLeast(1)
        val xVal = rawX ?: 500
        val yVal = rawY ?: 500
        val px = if (xVal in 0..1000 && yVal in 0..1000) {
            (xVal / 1000f) * w
        } else {
            xVal.toFloat()
        }
        val py = if (xVal in 0..1000 && yVal in 0..1000) {
            (yVal / 1000f) * h
        } else {
            yVal.toFloat()
        }
        return px.coerceIn(2f, (w - 2).toFloat()) to py.coerceIn(2f, (h - 2).toFloat())
    }

    /**
     * Dynamic AI-Controlled Smart Wait (1 second up to 10 minutes / 600s):
     * - Makes ZERO extra AI calls while waiting (saves tokens, avoids rate limits, keeps Live WebSocket/Groq Pipe open!).
     * - Displays a live 1-second countdown on Top HUD & Notification so the user sees exact remaining wait time.
     * - Passively watches the live accessibility screen locally every 1s: the moment any `waitUntilText`
     *   keyword appears (e.g., "Open", "Installed", "Done"), IMMEDIATELY auto-wakes the AI early!
     * - Respects manual Pause/Stop cleanly at any second without breaking the live pipe.
     */
    private suspend fun executeDynamicSmartWait(
        session: AgentLoopSessionState,
        a11y: TapMindAccessibilityService,
        waitSeconds: Int,
        waitUntilText: String?,
        reasonHindi: String
    ): String {
        val watchTerms = waitUntilText
            .orEmpty()
            .split(",", "|", ";")
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 }

        val startMs = System.currentTimeMillis()
        val totalMs = waitSeconds * 1000L
        var lastShownSec = -1

        while (serviceScope.isActive) {
            val statusNow = AgentRuntimeState.state.value.status
            if (statusNow == AgentRunStatus.IDLE) {
                return "Smart Wait stopped by user"
            }
            if (statusNow == AgentRunStatus.PAUSED) {
                delay(250L)
                continue
            }

            val elapsedMs = System.currentTimeMillis() - startMs
            val remainingSec = ((totalMs - elapsedMs + 999L) / 1000L).toInt().coerceAtLeast(0)
            if (remainingSec != lastShownSec) {
                lastShownSec = remainingSec
                val watchSuffix = if (watchTerms.isNotEmpty()) " • Watching: ${watchTerms.joinToString("/")}" else ""
                val countdownLine = "⏳ ${remainingSec}s • $reasonHindi$watchSuffix"
                val (curStep, totSteps) = currentStepProgress(session)
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = countdownLine,
                        activeActionBadge = "WAIT ${remainingSec}s ⏳"
                    )
                }
                updateLiveNotificationAndHud(
                    title = "TapMind • Smart Wait (${remainingSec}s left)",
                    body = reasonHindi,
                    badge = "WAIT ${remainingSec}s ⏳",
                    isPaused = false,
                    isRunning = true,
                    progressCurrent = curStep,
                    progressTotal = totSteps
                )
            }

            if (elapsedMs >= totalMs) {
                break
            }

            // Instant Auto-Wake on Incoming OTP / Important Notification (0ms delay when OTP arrives in notification bar!)
            val freshNotif = a11y.getNewestNotificationSince(startMs)
            if (freshNotif != null) {
                val hasOtp = freshNotif.extractedOtpCodes.isNotEmpty()
                val notifLower = freshNotif.content.lowercase()
                val notifMatchedWatch = watchTerms.any { term -> notifLower.contains(term) }
                if (hasOtp || notifMatchedWatch) {
                    val actualSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
                    val otpInfo = if (hasOtp) "AUTO-FETCHED OTP=${freshNotif.extractedOtpCodes.joinToString(", ")} " else ""
                    Log.i(TAG, "Smart Wait auto-woke EARLY after ${actualSec}s on incoming notification/OTP: $otpInfo${freshNotif.content.take(100)}")
                    return "Smart Wait auto-woke EARLY after ${actualSec}s on LIVE NOTIFICATION! ${otpInfo}From [${freshNotif.packageName.substringAfterLast('.')}]: ${freshNotif.content}"
                }
            }

            // Passive local screen check (0 AI calls, keeps Live Pipe & memory 100% intact!)
            if (watchTerms.isNotEmpty() && elapsedMs >= 1000L) {
                val liveSnap = a11y.captureScreenSnapshot()
                val screenTextLower = liveSnap.elements.joinToString(" ") { it.label.lowercase() }
                val matchedTerm = watchTerms.firstOrNull { term -> screenTextLower.contains(term) }
                if (matchedTerm != null) {
                    val actualSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
                    Log.i(TAG, "Smart Wait auto-woke EARLY after ${actualSec}s on matched text '$matchedTerm'")
                    return "Smart Wait auto-woke EARLY after ${actualSec}s: '$matchedTerm' appeared on screen! Live pipe stayed active."
                }
            }

            delay(450L.coerceAtMost((totalMs - elapsedMs).coerceAtLeast(150L)))
        }

        val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
        return "Smart Wait completed (${elapsedSec}s/${waitSeconds}s) — Live pipe & full memory stayed active; ready for next step!"
    }

    private fun pauseExecution(
        reason: String,
        speakAloud: Boolean = false,
        customSuggestions: List<String> = emptyList()
    ) {
        val session = activeLoopSession
        if (session != null && !isHardKilledByUser) {
            LongTaskCheckpointStore.save(
                applicationContext,
                buildCheckpointFromSession(
                    session = session,
                    status = LongTaskCheckpoint.STATUS_PAUSED,
                    interruptReason = reason
                )
            )
        }
        val activeGoal = session?.activeUserCommand?.takeIf { it.isNotBlank() }
            ?: AgentRuntimeState.state.value.activeGoal
        val activePkg = TapMindAccessibilityService.instance.value?.getCurrentForegroundPackage().orEmpty()
        val remainingMilestones = session?.let { s ->
            s.milestones.filterIndexed { idx, _ -> idx !in s.completedMilestones }
        }.orEmpty()
        val searchKeywords = session?.plannedSearchKeywords.orEmpty()

        val fallbackTaskSuggestions = SuperAvonAiClient.buildDefaultNextTaskSuggestions(
            goal = activeGoal,
            currentPackage = activePkg,
            remainingMilestones = remainingMilestones,
            searchKeywords = searchKeywords
        )
        val initialPauseSuggestions = (customSuggestions.filter { it.isNotBlank() } + fallbackTaskSuggestions)
            .distinct()
            .take(3)

        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.PAUSED,
                liveStatusLine = reason,
                activeActionBadge = "PAUSED ⏸️"
            )
        }
        val pauseStepSuffix = session?.let {
            val (cur, tot) = currentStepProgress(it)
            " • Step $cur/$tot"
        }.orEmpty()

        // Immediately show Notification & HUD pause bar with instant task suggestions
        updateLiveNotificationAndHud(
            title = "TapMind • Paused$pauseStepSuffix ⏸️ (टास्क सुझाव नीचे देखें)",
            body = reason,
            badge = if (pauseStepSuffix.isNotBlank()) "PAUSED$pauseStepSuffix" else "PAUSED ⏸️",
            isPaused = true,
            isRunning = false,
            suggestedNextTasks = initialPauseSuggestions,
            showHud = true
        )

        serviceScope.launch {
            val dynamicAiSuggestions = if (customSuggestions.isEmpty() && activeGoal.isNotBlank()) {
                com.example.ai.TapMindLiveGoogleSearchEngine.generateDynamicPauseSuggestions(
                    goal = activeGoal,
                    currentPackage = activePkg,
                    remainingMilestones = remainingMilestones,
                    pauseReason = reason
                )
            } else {
                emptyList()
            }
            val finalPauseSuggestions = (customSuggestions.filter { it.isNotBlank() } + dynamicAiSuggestions + fallbackTaskSuggestions)
                .distinct()
                .take(3)

            chatRepository.addSystemMessage(
                text = buildString {
                    append("⏸️ Paused: $reason")
                    if (finalPauseSuggestions.isNotEmpty()) {
                        append("\n💡 इस टास्क से जुड़े AI सुझाव (Notification Bar में भी उपलब्ध): ")
                        append(finalPauseSuggestions.joinToString(" • "))
                    }
                },
                badge = "PAUSED ⏸️",
                suggestedTasks = finalPauseSuggestions
            )
            // Refresh Notification & HUD with the freshly generated AI task-related suggestions if still paused
            if (AgentRuntimeState.state.value.status == AgentRunStatus.PAUSED &&
                dynamicAiSuggestions.isNotEmpty()
            ) {
                updateLiveNotificationAndHud(
                    title = "TapMind • Paused$pauseStepSuffix ⏸️ (टास्क सुझाव नीचे देखें)",
                    body = reason,
                    badge = if (pauseStepSuffix.isNotBlank()) "PAUSED$pauseStepSuffix" else "PAUSED ⏸️",
                    isPaused = true,
                    isRunning = false,
                    suggestedNextTasks = finalPauseSuggestions,
                    showHud = true
                )
            }
            if (speakAloud && reason.isNotBlank()) {
                voiceController.speakDevanagariNonBlocking(reason)
            }
        }
        voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 1200L)
    }

    private fun resumeExecution() {
        val current = AgentRuntimeState.state.value
        if (!isTaskModeUnlocked()) {
            AgentRuntimeState.update {
                it.copy(
                    activeActionBadge = "LOCKED 🔒",
                    liveStatusLine = "🔒 Unverified Device — Connect Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})"
                )
            }
            return
        }
        runCatching { notificationManager.cancel(TASK_INTERRUPTED_NOTIFICATION_ID) }
        val activeSession = activeLoopSession
        if (activeSession == null && !current.isTaskCompletedPaused) {
            val savedCp = LongTaskCheckpointStore.load(applicationContext)
            if (savedCp != null) {
                restoreAndLaunchFromCheckpoint(savedCp)
                return
            }
        }
        if (current.status == AgentRunStatus.PAUSED) {
            // If paused because the previous task completed and auto-paused, Resume starts a fresh voice/command prompt!
            if (current.isTaskCompletedPaused || activeSession == null) {
                AgentRuntimeState.resetToIdle("Ready for next command")
                triggerAssistantWakeupPopupAndListen()
                return
            }
            LongTaskCheckpointStore.save(
                applicationContext,
                buildCheckpointFromSession(activeSession, status = LongTaskCheckpoint.STATUS_RUNNING)
            )
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.RUNNING,
                    liveStatusLine = "Resumed execution for: ${it.activeGoal}",
                    activeActionBadge = "RESUMED ▶",
                    isTaskCompletedPaused = false
                )
            }
            serviceScope.launch {
                chatRepository.addSystemMessage("Resumed execution from live checkpoint.", badge = "RESUMED ▶")
            }
            updateLiveNotificationAndHud(
                title = "TapMind • Resumed ▶",
                body = "Continuing task: ${current.activeGoal}",
                badge = "RESUMED ▶",
                isPaused = false,
                isRunning = true
            )
        } else if (activeSession == null) {
            val savedCp = LongTaskCheckpointStore.load(applicationContext)
            if (savedCp != null) {
                restoreAndLaunchFromCheckpoint(savedCp)
            }
        }
    }

    private fun compactSessionMemory(session: AgentLoopSessionState) {
        if (session.actionHistory.size > 40) {
            val evictCount = session.actionHistory.size - 40
            val evictedSummary = session.actionHistory.take(evictCount)
                .joinToString(" | ") { it.take(80) }
            session.archivedProgressDigest = buildString {
                if (session.archivedProgressDigest.isNotBlank()) {
                    append(session.archivedProgressDigest.takeLast(800))
                    append(" | ")
                }
                append(evictedSummary)
            }.takeLast(1200)
            repeat(evictCount) {
                if (session.actionHistory.isNotEmpty()) session.actionHistory.removeAt(0)
            }
        }
        while (session.workingMemoryNotes.size > 30) {
            session.workingMemoryNotes.removeAt(0)
        }
        while (session.failedElementsBlacklist.size > 35) {
            val first = session.failedElementsBlacklist.firstOrNull() ?: break
            session.failedElementsBlacklist.remove(first)
        }
        while (session.alreadySpokenHindiHistory.size > 20) {
            session.alreadySpokenHindiHistory.removeAt(0)
        }
        while (session.requestedDeepAppXRayMap.size > 6) {
            val firstKey = session.requestedDeepAppXRayMap.keys.firstOrNull() ?: break
            session.requestedDeepAppXRayMap.remove(firstKey)
        }
    }

    private fun buildRollingTaskContinuityBrief(session: AgentLoopSessionState): String {
        val elapsedMins = ((System.currentTimeMillis() - session.taskStartTimeMs) / 60_000L).coerceAtLeast(0L)
        val doneList = session.milestones.mapIndexedNotNull { idx, label ->
            if (idx in session.completedMilestones) "#$idx ${label.take(40)}" else null
        }.takeLast(5).joinToString("; ")
        val recentActions = session.actionHistory.takeLast(5).joinToString(" -> ") { it.take(90) }
        val notes = session.workingMemoryNotes.takeLast(6).joinToString("; ")
        return buildString {
            append("[CONTINUITY_BRIEF • Step #${session.stepNum} • ${elapsedMins}m elapsed]\n")
            if (doneList.isNotBlank()) append("Completed milestones: $doneList\n")
            if (session.archivedProgressDigest.isNotBlank()) {
                append("Earlier digest: ${session.archivedProgressDigest.takeLast(400)}\n")
            }
            if (recentActions.isNotBlank()) append("Recent steps: $recentActions\n")
            if (notes.isNotBlank()) append("Saved findings/memory: $notes\n")
            if (session.expectedEndScreen.isNotBlank()) append("Target finish proof: ${session.expectedEndScreen.take(180)}")
        }.trim()
    }

    private fun buildCheckpointFromSession(
        session: AgentLoopSessionState,
        status: String,
        interruptReason: String = ""
    ): LongTaskCheckpoint {
        return LongTaskCheckpoint(
            activeUserCommand = session.activeUserCommand,
            stepNum = session.stepNum.coerceAtLeast(1),
            taskStartTimeMs = session.taskStartTimeMs,
            lastUpdatedAtMs = System.currentTimeMillis(),
            status = status,
            interruptReason = interruptReason,
            milestones = session.milestones.toList(),
            completedMilestones = session.completedMilestones.toSet(),
            workingMemoryNotes = session.workingMemoryNotes.toList(),
            recentActionHistory = session.actionHistory.takeLast(20),
            failedElementsBlacklist = session.failedElementsBlacklist.toList().takeLast(30),
            expectedEndScreen = session.expectedEndScreen,
            lastStepVerificationSummary = session.lastStepVerificationSummary,
            lastStepConfirmedSuccess = session.lastStepConfirmedSuccess,
            activeSearchQueryInSession = session.activeSearchQueryInSession,
            archivedProgressDigest = session.archivedProgressDigest,
            autoRecoveryAttemptCount = 0
        )
    }

    private fun postTaskInterruptedAlertNotification(
        goal: String,
        reasonHindi: String,
        stepNum: Int
    ) {
        if (isHardKilledByUser) return
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            210,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val resumeCheckpointIntent = Intent(this, NotificationActionReceiver::class.java).apply {
            action = ACTION_RESUME_CHECKPOINT
            setPackage(packageName)
        }
        val resumePendingIntent = PendingIntent.getBroadcast(
            this,
            211,
            resumeCheckpointIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cleanGoal = goal.trim().ifBlank { "Task Mode" }
        val cleanReason = reasonHindi.trim().ifBlank { "टास्क बीच में रुका — नीचे ▶ Resume दबाकर वहीं से चालू करें।" }
        val expanded = "Step #$stepNum पर टास्क सुरक्षित पॉज़ है।\nकारण: $cleanReason\n🎯 Goal: $cleanGoal"
        val alert = NotificationCompat.Builder(this, TASK_COMPLETE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tapmind)
            .setContentTitle("⚠️ TapMind • Task Paused at Step #$stepNum")
            .setContentText(cleanReason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
            .setContentIntent(contentPendingIntent)
            .addAction(android.R.drawable.ic_media_play, "▶ Resume Task", resumePendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setSilent(false)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()
        runCatching {
            notificationManager.notify(TASK_INTERRUPTED_NOTIFICATION_ID, alert)
        }
    }

    private fun handleCheckpointRecoveryOnStart(fromUserTap: Boolean) {
        val cp = LongTaskCheckpointStore.load(applicationContext) ?: return
        if (isHardKilledByUser && !fromUserTap) return
        if (!isTaskModeUnlocked()) {
            postTaskInterruptedAlertNotification(
                goal = cp.activeUserCommand,
                reasonHindi = "Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) कनेक्ट करके ▶ Resume दबाएँ",
                stepNum = cp.stepNum
            )
            return
        }
        if (activeLoopSession != null && executionJob?.isActive == true) {
            if (fromUserTap) resumeExecution()
            return
        }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (!fromUserTap && km?.isKeyguardLocked == true) {
            postTaskInterruptedAlertNotification(
                goal = cp.activeUserCommand,
                reasonHindi = "फ़ोन अनलॉक करके ▶ Resume दबाएँ",
                stepNum = cp.stepNum
            )
            return
        }
        val canAutoResume = fromUserTap || (
            cp.status != LongTaskCheckpoint.STATUS_PAUSED &&
                cp.autoRecoveryAttemptCount < 3 &&
                PermissionUtils.isAccessibilityServiceEnabled(applicationContext)
            )
        if (!canAutoResume) {
            val pausedReason = cp.interruptReason.ifBlank {
                "टास्क Step ${cp.stepNum} पर रुका — ▶ Resume दबाकर आगे बढ़ाएँ"
            }
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.PAUSED,
                    activeGoal = cp.activeUserCommand,
                    currentStep = cp.stepNum,
                    maxSteps = maxOf(cp.milestones.size, cp.stepNum),
                    liveStatusLine = pausedReason,
                    activeActionBadge = "PAUSED ⏸️",
                    isTaskCompletedPaused = false
                )
            }
            promoteToForeground(
                title = "TapMind • Paused (Step ${cp.stepNum}) ⏸️",
                body = pausedReason,
                badge = "PAUSED ⏸️",
                isPaused = true,
                isRunning = false,
                showHud = false
            )
            postTaskInterruptedAlertNotification(
                goal = cp.activeUserCommand,
                reasonHindi = pausedReason,
                stepNum = cp.stepNum
            )
            return
        }
        if (!fromUserTap) {
            LongTaskCheckpointStore.incrementAutoRecoveryAttempt(applicationContext)
        }
        restoreAndLaunchFromCheckpoint(cp)
    }

    private fun restoreAndLaunchFromCheckpoint(cp: LongTaskCheckpoint) {
        if (!isTaskModeUnlocked()) {
            postTaskInterruptedAlertNotification(
                goal = cp.activeUserCommand,
                reasonHindi = "Mini boost 4 (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) कनेक्ट करके ▶ Resume दबाएँ",
                stepNum = cp.stepNum
            )
            return
        }
        clearUserHardKillGate()
        runCatching { notificationManager.cancel(TASK_INTERRUPTED_NOTIFICATION_ID) }
        AgentRuntimeState.ensureVaultLoaded(applicationContext)
        val totalSteps = maxOf(cp.milestones.size, cp.stepNum).coerceAtLeast(1)
        val syntheticPlan = AgentPlanResult(
            goalSummary = cp.activeUserCommand,
            firstSingleStep = cp.milestones.firstOrNull().orEmpty().ifBlank { cp.activeUserCommand },
            steps = cp.milestones.ifEmpty { listOf(cp.activeUserCommand) },
            initialActionHint = null,
            modelUsed = com.example.ai.AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
            expectedEndScreen = cp.expectedEndScreen,
            milestones = cp.milestones
        )
        val session = AgentLoopSessionState(
            activeUserCommand = cp.activeUserCommand,
            planResult = syntheticPlan,
            isPlayStoreOnPhone = AppLauncherHelper.isPlayStoreInstalled(applicationContext),
            actionHistory = cp.recentActionHistory.toMutableList(),
            stepNum = cp.stepNum.coerceAtLeast(1),
            failedElementsBlacklist = cp.failedElementsBlacklist.toMutableSet(),
            activeSearchQueryInSession = cp.activeSearchQueryInSession,
            lastStepVerificationSummary = cp.lastStepVerificationSummary,
            lastStepConfirmedSuccess = cp.lastStepConfirmedSuccess,
            milestones = cp.milestones.toMutableList(),
            completedMilestones = cp.completedMilestones.toMutableSet(),
            workingMemoryNotes = cp.workingMemoryNotes.toMutableList(),
            expectedEndScreen = cp.expectedEndScreen,
            taskStartTimeMs = cp.taskStartTimeMs,
            archivedProgressDigest = cp.archivedProgressDigest
        )
        val brief = buildRollingTaskContinuityBrief(session)
        session.lastStepVerificationSummary = if (session.lastStepVerificationSummary.isBlank()) {
            "$brief\nRESUMED FROM CHECKPOINT: Continue seamlessly from Step #${session.stepNum} on current live screen."
        } else {
            "$brief\n${session.lastStepVerificationSummary}"
        }
        LongTaskCheckpointStore.save(
            applicationContext,
            buildCheckpointFromSession(session, status = LongTaskCheckpoint.STATUS_RUNNING)
        )
        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.RUNNING,
                activeGoal = cp.activeUserCommand,
                currentStep = cp.stepNum,
                maxSteps = totalSteps,
                liveStatusLine = "🔄 Resuming from Step ${cp.stepNum}/$totalSteps...",
                activeActionBadge = "RESUMING 🔄",
                isTaskCompletedPaused = false
            )
        }
        promoteToForeground(
            title = "TapMind • Resuming Step ${cp.stepNum}/$totalSteps 🔄",
            body = cp.activeUserCommand,
            badge = "RESUMED 🔄",
            isPaused = false,
            isRunning = true,
            showHud = true
        )
        executionJob?.cancel()
        acquireLongTaskWakeLock(forceRefresh = true)
        executionJob = serviceScope.launch {
            try {
                val a11y = waitForAccessibilityServiceReady(maxWaitMs = 2500L)
                if (a11y == null) {
                    val warn = "Accessibility Service बंद है — ऑन करके ▶ Resume दबाएँ"
                    LongTaskCheckpointStore.save(
                        applicationContext,
                        buildCheckpointFromSession(session, status = LongTaskCheckpoint.STATUS_PAUSED, interruptReason = warn)
                    )
                    pauseExecution(reason = warn, speakAloud = false)
                    postTaskInterruptedAlertNotification(cp.activeUserCommand, warn, cp.stepNum)
                    return@launch
                }
                val endpoint = AiProviderConfigStore.resolveTaskGeminiEndpoint()
                val pipe = acquireOrReusePersistentTaskPipe(endpoint, forceLiveWebSocket = true)
                    ?: throw IllegalStateException(com.example.ai.GeminiTaskLiveWebSocketEngine.missingGeminiTaskKeyGuidanceHindi())
                if (!pipe.isConnected) {
                    pipe.connect()
                }
                session.livePipe = pipe
                activeLoopSession = session
                runCatching {
                    chatRepository.addSystemMessage(
                        text = "🔄 टास्क Checkpoint से Step ${session.stepNum}/$totalSteps पर दुबारा चालू हो गया: ${cp.activeUserCommand}",
                        badge = "RESUMED 🔄"
                    )
                }
                startLiveVideoStreamer(session, a11y)
                runContinuousExecutionLoop(session)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val errMsg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                Log.e(TAG, "Checkpoint resume error: $errMsg", t)
                if (!isHardKilledByUser) {
                    LongTaskCheckpointStore.save(
                        applicationContext,
                        buildCheckpointFromSession(session, status = LongTaskCheckpoint.STATUS_INTERRUPTED, interruptReason = errMsg)
                    )
                    runCatching {
                        chatRepository.addErrorMessage("⚠️ Resume के दौरान एरर: $errMsg")
                    }
                    pauseExecution("Resume एरर: ${errMsg.take(90)} — ▶ फिर से दबाएँ", speakAloud = false)
                    postTaskInterruptedAlertNotification(cp.activeUserCommand, errMsg, cp.stepNum)
                }
            } finally {
                withContext(NonCancellable) {
                    if (activeLoopSession === session &&
                        AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING &&
                        AgentRuntimeState.state.value.status != AgentRunStatus.PAUSED
                    ) {
                        session.liveVideoStreamJob?.cancel()
                        closePipeIfEphemeral(session.livePipe)
                        activeLoopSession = null
                        releaseLongTaskWakeLock()
                    }
                }
            }
        }
    }

    private fun stopAndDisconnectActiveSessionInService(isNormalTab: Boolean) {
        autoRouteJob?.cancel()
        autoRouteJob = null
        voiceController.stopSpeaking()

        val st = AgentRuntimeState.state.value
        val stopNormal = isNormalTab ||
            st.isNormalAiResponding ||
            normalAiJob?.isActive == true ||
            normalLiveVoiceLoopJob?.isActive == true
        val stopTask = !isNormalTab ||
            executionJob?.isActive == true ||
            activeLoopSession != null ||
            taskLiveVoiceLoopJob?.isActive == true ||
            st.status == AgentRunStatus.RUNNING ||
            st.status == AgentRunStatus.PLANNING ||
            st.status == AgentRunStatus.ASKING_USER_VOICE ||
            st.isTaskLiveWsConnected

        if (stopNormal) {
            normalLiveVoiceLoopJob?.cancel()
            normalLiveVoiceLoopJob = null
            normalAiJob?.cancel()
            normalAiJob = null
            serviceScope.launch(Dispatchers.IO) {
                runCatching { normalLiveWsEngine.disconnect() }
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        isNormalLiveWsConnected = false,
                        isNormalLiveWsConnecting = false,
                        isNormalLiveVoiceLoopActive = false,
                        normalLivePartialTranscript = "",
                        liveGoogleSearchStatus = "",
                        liveStatusLine = "🛑 AI बंद कर दिया गया और Normal Groq सेशन डिस्कनेक्ट हो गया।",
                        activeActionBadge = "STOPPED ✖"
                    )
                }
                runCatching {
                    chatRepository.addNormalSystemMessage(
                        text = "🛑 AI रोक दिया गया और Normal Groq सेशन डिस्कनेक्ट कर दिया गया।",
                        badge = "STOPPED ✖"
                    )
                }
            }
        }

        if (stopTask) {
            stopExecution("🛑 Stopped by user — Task AI बंद हो गया।")
        } else if (stopNormal) {
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.IDLE,
                    liveGoogleSearchStatus = ""
                )
            }
            updateLiveNotificationAndHud(
                title = "TapMind Ready",
                body = "Stopped & Disconnected",
                badge = "IDLE",
                isPaused = false,
                isRunning = false,
                showHud = false
            )
        }
    }

    private fun stopExecution(reason: String) {
        val shouldKeepWake = AgentRuntimeState.state.value.activationMode == BandActivationMode.WAKE_WORD &&
            AgentRuntimeState.state.value.isHeyMindWakeWordEnabled &&
            PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        isHardKilledByUser = !shouldKeepWake
        LongTaskCheckpointStore.clear(applicationContext)
        runCatching { notificationManager.cancel(TASK_INTERRUPTED_NOTIFICATION_ID) }
        queuedFollowUpTasks.clear()
        queuedPlanBatches.clear()
        activePlanExecutionIdx = -1
        activePlanExecutionItems = emptyList()
        AgentRuntimeState.setQueuedPlanBatchesCount(0)
        planJob?.cancel()
        planJob = null
        val prevSession = activeLoopSession
        val prevPipe = prevSession?.livePipe
        prevSession?.liveVideoStreamJob?.cancel()
        taskLiveVoiceLoopJob?.cancel()
        taskLiveVoiceLoopJob = null
        autoRouteJob?.cancel()
        autoRouteJob = null
        pendingUpfrontFieldsDeferred?.cancel()
        pendingUpfrontFieldsDeferred = null
        executionJob?.cancel()
        executionJob = null
        activeLoopSession = null
        lastPostedNotificationKey = ""
        releaseLongTaskWakeLock()
        val stopHindi = "मैंने टास्क बंद कर दिया है और वेबसॉकेट डिस्कनेक्ट कर दिया है।"

        AgentRuntimeState.resetToIdle(reason)
        AgentRuntimeState.update {
            it.copy(
                isTaskLiveWsConnected = false,
                isTaskLiveWsConnecting = false,
                isTaskLiveVoiceLoopActive = false,
                liveGoogleSearchStatus = ""
            )
        }
        runCatching {
            TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
            serviceFallbackHudOverlay.hide(explicitUserClose = true)
        }
        if (!shouldKeepWake) {
            demoteForegroundSafely()
        }

        val bandConnectedNow = bandManager.refreshState().isAppUnlockedForBand
        if (bandConnectedNow) {
            bandTapHandler.post {
                setupBandMediaSession()
                claimMediaButtonAudioFocusForBandLock(pulseSilentTrack = false)
            }
        }
        val wasExecuteMode = AgentRuntimeState.state.value.taskSubMode == TaskSubMode.EXECUTE_MODE
        serviceScope.launch(Dispatchers.IO) {
            closePipeIfEphemeral(prevPipe)
            closePersistentTaskPipe()
            runCatching {
                chatRepository.addSystemMessage(
                    text = reason,
                    badge = "STOPPED ✖"
                )
            }
            if (!wasExecuteMode) {
                voiceController.speakDevanagariAndWait(stopHindi)
            }
            if (shouldKeepWake || bandConnectedNow) {
                restoreWakeWordStandbyIfEnabled(delayMs = 450L)
            }
        }
    }

    private fun demoteForegroundSafely() {
        isForegroundPromoted = false
        foregroundHasMicType = false
        runCatching {
            notificationManager.cancel(NOTIFICATION_ID)
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    private fun promoteToForeground(
        title: String,
        body: String,
        badge: String,
        isPaused: Boolean,
        isRunning: Boolean,
        showHud: Boolean = false,
        includeMicrophone: Boolean = false
    ) {
        lastPostedNotificationKey = ""
        val notification = buildInteractiveNotification(
            title = title,
            body = body,
            isPaused = isPaused,
            isRunning = isRunning
        )
        val liveStateNow = AgentRuntimeState.state.value
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isPhoneUnlocked = km?.isKeyguardLocked != true
        val effectiveShowHud = isPhoneUnlocked && (showHud || liveStateNow.isFloatingSkydiveActive)
        val effectiveListeningGlow = liveStateNow.isFloatingListeningGlow
        if (effectiveShowHud) {
            val a11y = TapMindAccessibilityService.instance.value
            if (a11y != null) {
                serviceFallbackHudOverlay.hide()
                a11y.showTopHudBar(
                    badge = badge,
                    statusText = body,
                    isPaused = isPaused,
                    isListeningMic = effectiveListeningGlow,
                    isFloatingSkydiveMode = liveStateNow.isFloatingSkydiveActive,
                    floatingReplyText = liveStateNow.floatingReplyText,
                    floatingReplySeq = liveStateNow.floatingReplySeq
                )
            } else if (PermissionUtils.isOverlayPermissionGranted(applicationContext)) {
                serviceFallbackHudOverlay.showOrUpdate(
                    badge = badge,
                    statusText = body,
                    isPaused = isPaused,
                    isListeningMic = effectiveListeningGlow,
                    isFloatingSkydiveMode = liveStateNow.isFloatingSkydiveActive,
                    floatingReplyText = liveStateNow.floatingReplyText,
                    floatingReplySeq = liveStateNow.floatingReplySeq
                )
            }
        }
        val micPermGranted = PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        val wantMicType = micPermGranted && (includeMicrophone || foregroundHasMicType)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                if (wantMicType) {
                    runCatching {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        )
                        isForegroundPromoted = true
                        foregroundHasMicType = true
                    }.onFailure { err ->
                        if (isForegroundPromoted && foregroundHasMicType) {
                            // Keep existing active MICROPHONE FGS intact on lock screen instead of stripping mic type
                            Log.d(TAG, "Preserving existing MICROPHONE FGS via notify: ${err.message}")
                            runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
                        } else {
                            startForeground(
                                NOTIFICATION_ID,
                                notification,
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                            )
                            isForegroundPromoted = true
                            foregroundHasMicType = false
                        }
                    }
                } else {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                    isForegroundPromoted = true
                    foregroundHasMicType = false
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
                isForegroundPromoted = true
                foregroundHasMicType = micPermGranted && includeMicrophone
            }
        }.onFailure { e ->
            Log.w(TAG, "Foreground promotion fallback to notify: ${e.message}")
            runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
        }
    }

    private fun updateLiveNotificationAndHud(
        title: String,
        body: String,
        badge: String = "LIVE",
        isPaused: Boolean,
        isRunning: Boolean,
        isListeningMic: Boolean = false,
        suggestedNextTasks: List<String> = emptyList(),
        alternativeLabel: String? = null,
        onAcceptAlternative: (() -> Unit)? = null,
        onRefuseAndRetrySame: (() -> Unit)? = null,
        showHud: Boolean = true,
        progressCurrent: Int = 0,
        progressTotal: Int = 0
    ) {
        // Hard guard: if user explicitly tapped ✖ Close / Stop, NEVER let any trailing coroutine resurrect HUD or notification!
        if (isHardKilledByUser) {
            return
        }
        // Guard against stale in-flight coroutines overwriting user's PAUSE or CLOSE!
        val currentRuntimeStatus = AgentRuntimeState.state.value.status
        if (isRunning && !isPaused &&
            (currentRuntimeStatus == AgentRunStatus.PAUSED || currentRuntimeStatus == AgentRunStatus.IDLE) &&
            !AgentRuntimeState.state.value.isFloatingListeningGlow
        ) {
            return
        }

        val renderKey = "$title|$body|$isPaused|$isRunning|$progressCurrent/$progressTotal|${suggestedNextTasks.joinToString(",")}"
        if (renderKey != lastPostedNotificationKey) {
            lastPostedNotificationKey = renderKey
            val notification = buildInteractiveNotification(
                title = title,
                body = body,
                isPaused = isPaused,
                isRunning = isRunning,
                suggestedNextTasks = suggestedNextTasks,
                progressCurrent = progressCurrent,
                progressTotal = progressTotal
            )
            runCatching {
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
        }
        val liveStateNow = AgentRuntimeState.state.value
        val effectiveShowHud = showHud || liveStateNow.isFloatingSkydiveActive
        val effectiveListeningGlow = isListeningMic || liveStateNow.isFloatingListeningGlow
        val a11y = TapMindAccessibilityService.instance.value
        if (effectiveShowHud) {
            if (a11y != null) {
                serviceFallbackHudOverlay.hide()
                a11y.showTopHudBar(
                    badge = badge,
                    statusText = body,
                    isPaused = isPaused,
                    isListeningMic = effectiveListeningGlow,
                    suggestedNextTasks = suggestedNextTasks,
                    alternativeProposalLabel = alternativeLabel,
                    onAcceptAlternative = onAcceptAlternative,
                    onRefuseAndRetrySame = onRefuseAndRetrySame,
                    isFloatingSkydiveMode = liveStateNow.isFloatingSkydiveActive,
                    floatingReplyText = liveStateNow.floatingReplyText,
                    floatingReplySeq = liveStateNow.floatingReplySeq
                )
            } else if (PermissionUtils.isOverlayPermissionGranted(applicationContext)) {
                serviceFallbackHudOverlay.showOrUpdate(
                    badge = badge,
                    statusText = body,
                    isPaused = isPaused,
                    isListeningMic = effectiveListeningGlow,
                    suggestedNextTasks = suggestedNextTasks,
                    alternativeProposalLabel = alternativeLabel,
                    onAcceptAlternative = onAcceptAlternative,
                    onRefuseAndRetrySame = onRefuseAndRetrySame,
                    isFloatingSkydiveMode = liveStateNow.isFloatingSkydiveActive,
                    floatingReplyText = liveStateNow.floatingReplyText,
                    floatingReplySeq = liveStateNow.floatingReplySeq
                )
            }
        } else {
            a11y?.hideTopHudBar()
            serviceFallbackHudOverlay.hide()
        }
    }

    private fun buildDirectServicePendingIntent(
        reqCode: Int,
        actionName: String,
        extraCommand: String? = null,
        useForegroundService: Boolean = false
    ): PendingIntent {
        val intent = Intent(this, TapMindAgentService::class.java).apply {
            action = actionName
            if (!extraCommand.isNullOrBlank()) {
                putExtra(EXTRA_COMMAND, extraCommand)
            }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (useForegroundService && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, reqCode, intent, flags)
        } else {
            PendingIntent.getService(this, reqCode, intent, flags)
        }
    }

    private fun buildInteractiveNotification(
        title: String,
        body: String,
        isPaused: Boolean,
        isRunning: Boolean,
        suggestedNextTasks: List<String> = emptyList(),
        progressCurrent: Int = 0,
        progressTotal: Int = 0
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val showSuggestionsNow = suggestedNextTasks.isNotEmpty() && (isPaused || !isRunning)

        val remoteInputBuilder = RemoteInput.Builder(KEY_NOTIFICATION_REPLY)
            .setLabel(
                if (showSuggestionsNow) {
                    "सुझाव चुनें या आगे का निर्देश लिखें..."
                } else {
                    getString(R.string.action_reply_hint)
                }
            )
        if (suggestedNextTasks.isNotEmpty()) {
            remoteInputBuilder.setChoices(suggestedNextTasks.take(3).map { it as CharSequence }.toTypedArray())
        }
        val remoteInput = remoteInputBuilder.build()

        // Route ALL OS Notification buttons via NotificationActionReceiver Broadcast PendingIntents
        // so Pause, Resume, Mic, Suggestion, Reply, and ✖ Close work 100% reliably on Android 12-16!
        fun buildNotificationBroadcastPendingIntent(
            reqCode: Int,
            actionName: String,
            extraCommand: String? = null,
            mutableForRemoteInput: Boolean = false
        ): PendingIntent {
            val intent = Intent(this, NotificationActionReceiver::class.java).apply {
                action = actionName
                setPackage(packageName)
                if (!extraCommand.isNullOrBlank()) {
                    putExtra(EXTRA_COMMAND, extraCommand)
                }
            }
            val flags = if (mutableForRemoteInput && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else if (mutableForRemoteInput) {
                PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            }
            return PendingIntent.getBroadcast(this, reqCode, intent, flags)
        }

        val replyPendingIntent = buildNotificationBroadcastPendingIntent(
            reqCode = 101,
            actionName = ACTION_REPLY,
            mutableForRemoteInput = true
        )

        val replyActionLabel = when {
            showSuggestionsNow -> "💡 सुझाव/Reply"
            suggestedNextTasks.isNotEmpty() -> "💬 Reply"
            else -> getString(R.string.action_reply_label)
        }

        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            replyActionLabel,
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(true)
            .build()

        val pausePendingIntent = buildNotificationBroadcastPendingIntent(reqCode = 102, actionName = ACTION_PAUSE)
        val resumePendingIntent = buildNotificationBroadcastPendingIntent(reqCode = 103, actionName = ACTION_RESUME)
        val voiceListenPendingIntent = buildNotificationBroadcastPendingIntent(reqCode = 104, actionName = ACTION_VOICE_LISTEN)
        val closePendingIntent = buildNotificationBroadcastPendingIntent(reqCode = 105, actionName = ACTION_HARD_KILL)

        fun buildSuggestionPendingIntent(reqCode: Int, commandText: String): PendingIntent {
            return buildNotificationBroadcastPendingIntent(
                reqCode = reqCode,
                actionName = ACTION_RUN_SUGGESTION,
                extraCommand = commandText
            )
        }

        val expandedBody = if (showSuggestionsNow) {
            val formattedSuggestions = suggestedNextTasks.take(3)
                .mapIndexed { idx, item -> "${idx + 1}. $item" }
                .joinToString("\n")
            "$body\n💡 सुझाव:\n$formattedSuggestions"
        } else {
            body
        }

        val collapsedBody = if (showSuggestionsNow) {
            "$body • 💡 ${suggestedNextTasks.first()}"
        } else {
            body
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tapmind)
            .setContentTitle(title)
            .setContentText(collapsedBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expandedBody).setBigContentTitle(title))
            .setContentIntent(contentPendingIntent)
            .setOngoing(isRunning || isPaused)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)

        if (isRunning && progressTotal > 0) {
            builder.setProgress(progressTotal, progressCurrent.coerceIn(0, progressTotal), false)
        }

        val pauseWakePendingIntent = buildNotificationBroadcastPendingIntent(reqCode = 106, actionName = ACTION_TOGGLE_WAKE_WORD)
        val liveSt = AgentRuntimeState.state.value
        val isIdleWakeStandby = !isRunning &&
            !isPaused &&
            suggestedNextTasks.isEmpty() &&
            liveSt.activationMode == BandActivationMode.WAKE_WORD &&
            liveSt.isHeyMindWakeWordEnabled

        // Android NotificationCompat displays STRICTLY up to 3 buttons.
        when {
            isPaused -> {
                builder.addAction(
                    android.R.drawable.ic_media_play,
                    "▶ ${getString(R.string.action_resume)}",
                    resumePendingIntent
                )
                builder.addAction(replyAction)
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "✖ Close",
                    closePendingIntent
                )
            }
            isRunning -> {
                builder.addAction(
                    android.R.drawable.ic_media_pause,
                    "⏸ ${getString(R.string.action_pause)}",
                    pausePendingIntent
                )
                builder.addAction(replyAction)
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "✖ Close",
                    closePendingIntent
                )
            }
            suggestedNextTasks.isNotEmpty() -> {
                val firstSug = suggestedNextTasks.first()
                builder.addAction(
                    android.R.drawable.ic_media_next,
                    "▶ ${firstSug.take(16)}",
                    buildSuggestionPendingIntent(200, firstSug)
                )
                builder.addAction(replyAction)
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "✖ Close",
                    closePendingIntent
                )
            }
            isIdleWakeStandby -> {
                builder.setOngoing(true)
                builder.addAction(
                    android.R.drawable.ic_btn_speak_now,
                    "🎙️ बोलें",
                    voiceListenPendingIntent
                )
                builder.addAction(replyAction)
                builder.addAction(
                    android.R.drawable.ic_lock_silent_mode,
                    "🔕 Mind OFF",
                    pauseWakePendingIntent
                )
            }
            else -> {
                builder.addAction(replyAction)
                builder.addAction(
                    android.R.drawable.ic_btn_speak_now,
                    "🎙️ बोलें",
                    voiceListenPendingIntent
                )
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "✖ Close",
                    closePendingIntent
                )
            }
        }

        return builder.build()
    }

    private fun postTaskCompletedAlertNotification(goal: String, summaryHindi: String) {
        if (isHardKilledByUser) return
        createNotificationChannel()
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            202,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cleanGoal = goal.trim()
        val bigBody = buildString {
            append(summaryHindi.ifBlank { "टास्क सफलतापूर्वक पूरा हो गया है और AI पॉज़ हो गया है।" })
            if (cleanGoal.isNotBlank()) {
                append("\n🎯 Task: $cleanGoal")
            }
        }
        val alertNotification = NotificationCompat.Builder(this, TASK_COMPLETE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tapmind)
            .setContentTitle("✅ TapMind • Task Completed!")
            .setContentText(summaryHindi.ifBlank { "टास्क सफलतापूर्वक पूरा हो गया!" })
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigBody))
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setSilent(false)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        runCatching {
            val enabled = androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()
            if (!enabled) {
                Log.w(TAG, "OS notifications are disabled; cannot show Task Completed banner.")
            }
            notificationManager.notify(TASK_COMPLETE_NOTIFICATION_ID, alertNotification)
        }
    }

    private fun postEmergencySosActionNotification(result: com.example.band.SosDispatchResult) {
        if (result.guardianPhone.isBlank()) return
        val smsIntent = TapMindUtilityEngine.buildSingleRecipientSmsIntent(
            rawPhone = result.guardianPhone,
            sosBody = result.smsBody,
            addNewTaskFlag = true
        )
        val smsPendingIntent = PendingIntent.getActivity(
            this,
            205,
            smsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val waIntent = TapMindUtilityEngine.buildWhatsAppSosIntent(
            rawPhone = result.guardianPhone,
            sosBody = result.smsBody,
            addNewTaskFlag = true
        )
        val waPendingIntent = PendingIntent.getActivity(
            this,
            206,
            waIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val recipientTitle = result.guardianName.ifBlank { result.guardianPhone }
        val sosNotification = NotificationCompat.Builder(this, TASK_COMPLETE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tapmind)
            .setContentTitle("🚨 Emergency SOS Ready → $recipientTitle")
            .setContentText("Tap to send live exact GPS via SMS or WhatsApp (${result.guardianPhone})")
            .setStyle(NotificationCompat.BigTextStyle().bigText("${result.displaySummary}\n${result.smsBody}"))
            .setContentIntent(smsPendingIntent)
            .addAction(android.R.drawable.ic_menu_send, "Send SMS", smsPendingIntent)
            .addAction(android.R.drawable.ic_menu_share, "WhatsApp SOS", waPendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .build()
        runCatching {
            notificationManager.notify(SOS_NOTIFICATION_ID, sosNotification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TapMind Live Agent & Voice Control",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Displays real-time AI agent steps with Voice Conversation, Pause, Stop, and Direct Command Reply"
                setShowBadge(true)
            }
            notificationManager.createNotificationChannel(channel)

            val completeChannel = NotificationChannel(
                TASK_COMPLETE_CHANNEL_ID,
                "TapMind Task Completed Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Instant heads-up notification whenever TapMind completes a task and pauses"
                setShowBadge(true)
                enableVibration(true)
            }
            notificationManager.createNotificationChannel(completeChannel)

            val alarmChannel = NotificationChannel(
                ALARM_CHANNEL_ID,
                "TapMind Alarm Clock",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Continuous alarm clock alert until stopped by user"
                setShowBadge(true)
                setSound(null, null)
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(alarmChannel)
        }
    }

    override fun onDestroy() {
        val sessionNow = activeLoopSession
        val statusNow = AgentRuntimeState.state.value.status
        if (!isHardKilledByUser &&
            (sessionNow != null || statusNow == AgentRunStatus.RUNNING || statusNow == AgentRunStatus.PLANNING)
        ) {
            val interruptReason = "Android ने बैकग्राउंड सर्विस रोकी — ▶ Resume दबाकर वहीं से आगे बढ़ाएँ"
            val cp = sessionNow?.let {
                buildCheckpointFromSession(
                    session = it,
                    status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                    interruptReason = interruptReason
                )
            } ?: LongTaskCheckpoint(
                activeUserCommand = AgentRuntimeState.state.value.activeGoal.ifBlank { "Interrupted Task" },
                stepNum = AgentRuntimeState.state.value.currentStep.coerceAtLeast(1),
                status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                interruptReason = interruptReason
            )
            LongTaskCheckpointStore.save(applicationContext, cp)
            postTaskInterruptedAlertNotification(
                goal = cp.activeUserCommand,
                reasonHindi = interruptReason,
                stepNum = cp.stepNum
            )
        }
        if (activeInstance === this) {
            activeInstance = null
        }
        isForegroundPromoted = false
        foregroundHasMicType = false
        runCatching { unregisterReceiver(userUnlockReceiver) }
        bandManager.unregisterDisconnectKillSwitch(bandDisconnectKillListener)
        bandManager.unregisterAuthorizedConnectListener(bandAuthorizedConnectListener)
        runCatching {
            bandTapRouter.reset()
            bandMediaSession?.isActive = false
            bandMediaSession?.release()
            bandMediaSession = null
        }
        pushToTalkJob?.cancel()
        pushToTalkJob = null
        floatingVoiceCaptureJob?.cancel()
        floatingVoiceCaptureJob = null
        studyTimerJob?.cancel()
        cancelAlarmBackupSchedule()
        stopAlarmAudioAndVibrationOnly()
        synchronized(alarmLock) { isAlarmAudioPlaying = false }
        lectureTickerJob?.cancel()
        alwaysOnLiveJob?.cancel()
        normalLiveVoiceLoopJob?.cancel()
        taskLiveVoiceLoopJob?.cancel()
        autoRouteJob?.cancel()
        normalAiJob?.cancel()
        normalLiveWsEngine.disconnectAsync()
        normalLiveWsEngine.destroy()
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { closePersistentTaskPipe() }
        }
        lectureRecorder.cancelAndCleanup()
        releaseLongTaskWakeLock()
        TapMindAccessibilityService.instance.value?.hideTopHudBar()
        TapMindScreenHighlightOverlay.clearAllGlobalHighlights()
        serviceFallbackHighlightOverlay.clearHighlights()
        serviceFallbackHudOverlay.hide()
        voiceController.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TapMindAgentService"
        const val CHANNEL_ID = "tapmind_live_agent_channel"
        const val TASK_COMPLETE_CHANNEL_ID = "tapmind_task_complete_alerts"
        const val ALARM_CHANNEL_ID = "tapmind_alarm_clock_channel"
        const val NOTIFICATION_ID = 4041
        const val TASK_COMPLETE_NOTIFICATION_ID = 4042
        const val ALARM_NOTIFICATION_ID = 4043
        private const val ALARM_BACKUP_REQUEST_CODE = 4044
        const val SOS_NOTIFICATION_ID = 4045
        const val TASK_INTERRUPTED_NOTIFICATION_ID = 4046
        const val PERMISSION_NEEDED_NOTIFICATION_ID = 4047
        const val USE_EVENT_DRIVEN_STEP_VERIFICATION = true

        @Volatile
        private var activeInstance: TapMindAgentService? = null

        @Volatile
        private var syntheticMediaControlUntilMs: Long = 0L

        const val ACTION_START_TASK = "com.example.tapmind.ACTION_START_TASK"
        const val ACTION_SWITCH_TASK_SUBMODE = "com.example.tapmind.ACTION_SWITCH_TASK_SUBMODE"
        const val ACTION_SEND_PLAN_MESSAGE = "com.example.tapmind.ACTION_SEND_PLAN_MESSAGE"
        const val ACTION_START_PLANNED_EXECUTION = "com.example.tapmind.ACTION_START_PLANNED_EXECUTION"
        const val ACTION_START_NORMAL = "com.example.tapmind.ACTION_START_NORMAL"
        const val ACTION_AUTO_ROUTE_MESSAGE = "com.example.tapmind.ACTION_AUTO_ROUTE_MESSAGE"
        const val ACTION_CONNECT_NORMAL_LIVE_WS = "com.example.tapmind.ACTION_CONNECT_NORMAL_LIVE_WS"
        const val ACTION_DISCONNECT_NORMAL_LIVE_WS = "com.example.tapmind.ACTION_DISCONNECT_NORMAL_LIVE_WS"
        const val ACTION_CONNECT_TASK_LIVE_WS = "com.example.tapmind.ACTION_CONNECT_TASK_LIVE_WS"
        const val ACTION_DISCONNECT_TASK_LIVE_WS = "com.example.tapmind.ACTION_DISCONNECT_TASK_LIVE_WS"
        const val ACTION_NORMAL_VOICE_TURN = "com.example.tapmind.ACTION_NORMAL_VOICE_TURN"
        const val ACTION_SYNC_ACTIVATION_MODE = "com.example.tapmind.ACTION_SYNC_ACTIVATION_MODE"
        const val ACTION_START_LECTURE_REC = "com.example.tapmind.ACTION_START_LECTURE_REC"
        const val ACTION_STOP_LECTURE_REC = "com.example.tapmind.ACTION_STOP_LECTURE_REC"
        const val ACTION_SPEAK_BAND_ONLY = "com.example.tapmind.ACTION_SPEAK_BAND_ONLY"
        const val ACTION_START_TIMER = "com.example.tapmind.ACTION_START_TIMER"
        const val ACTION_CANCEL_TIMER = "com.example.tapmind.ACTION_CANCEL_TIMER"
        const val ACTION_TRIGGER_SOS = "com.example.tapmind.ACTION_TRIGGER_SOS"
        const val ACTION_OFFLINE_UTILITY = "com.example.tapmind.ACTION_OFFLINE_UTILITY"
        const val ACTION_ASSISTANT_WAKEUP = "com.example.tapmind.ACTION_ASSISTANT_WAKEUP"
        const val ACTION_PAUSE = "com.example.tapmind.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.tapmind.ACTION_RESUME"
        const val ACTION_STOP = "com.example.tapmind.ACTION_STOP"
        const val ACTION_HARD_KILL = "com.example.tapmind.ACTION_HARD_KILL"
        const val ACTION_REPLY = "com.example.tapmind.ACTION_REPLY"
        const val ACTION_RUN_SUGGESTION = "com.example.tapmind.ACTION_RUN_SUGGESTION"
        const val ACTION_VOICE_LISTEN = "com.example.tapmind.ACTION_VOICE_LISTEN"
        const val ACTION_TOGGLE_MUTE = "com.example.tapmind.ACTION_TOGGLE_MUTE"
        const val ACTION_TOGGLE_WAKE_WORD = "com.example.tapmind.ACTION_TOGGLE_WAKE_WORD"
        const val ACTION_SYNC_WAKE_WORD = "com.example.tapmind.ACTION_SYNC_WAKE_WORD"
        const val ACTION_PROVIDER_CONFIG_UPDATED = "com.example.tapmind.ACTION_PROVIDER_CONFIG_UPDATED"
        const val ACTION_PREWARM_TASK_WS = "com.example.tapmind.ACTION_PREWARM_TASK_WS"
        const val ACTION_DOWNLOAD_OFFLINE_VOICE = "com.example.tapmind.ACTION_DOWNLOAD_OFFLINE_VOICE"
        const val ACTION_STOP_AND_DISCONNECT = "com.example.tapmind.ACTION_STOP_AND_DISCONNECT"
        const val ACTION_STOP_ALARM = "com.example.tapmind.ACTION_STOP_ALARM"
        const val ACTION_ALARM_TRIGGERED = "com.example.tapmind.ACTION_ALARM_TRIGGERED"
        const val ACTION_ENTER_FLOATING_SKYDIVE = "com.example.tapmind.ACTION_ENTER_FLOATING_SKYDIVE"
        const val ACTION_FLOATING_ORB_TAP = "com.example.tapmind.ACTION_FLOATING_ORB_TAP"
        const val ACTION_FLOATING_TEXT_COMMAND = "com.example.tapmind.ACTION_FLOATING_TEXT_COMMAND"
        const val ACTION_MEDIA_BUTTON_CLICK = "com.example.tapmind.ACTION_MEDIA_BUTTON_CLICK"
        const val ACTION_RESTART_TASK_RECOVERY = "com.example.tapmind.ACTION_RESTART_TASK_RECOVERY"
        const val ACTION_RESUME_CHECKPOINT = "com.example.tapmind.ACTION_RESUME_CHECKPOINT"

        const val EXTRA_COMMAND = "extra_command"
        const val EXTRA_TASK_SUBMODE = "extra_task_submode"
        const val EXTRA_FROM_NOTIFICATION = "extra_from_notification"
        const val EXTRA_FROM_VOICE = "extra_from_voice"
        const val EXTRA_START_VOICE_LOOP = "extra_start_voice_loop"
        const val EXTRA_IS_NORMAL_TAB = "extra_is_normal_tab"
        const val EXTRA_MIC_SOURCE = "extra_mic_source"
        const val EXTRA_LANG_TAG = "extra_lang_tag"
        const val EXTRA_TIMER_SECONDS = "extra_timer_seconds"
        const val KEY_NOTIFICATION_REPLY = "key_tapmind_notification_reply"

        fun markSyntheticMediaControlWindow(durationMs: Long = 700L) {
            syntheticMediaControlUntilMs = SystemClock.elapsedRealtime() + durationMs.coerceIn(200L, 2500L)
        }

        fun isSyntheticMediaControlWindowActive(): Boolean {
            return SystemClock.elapsedRealtime() < syntheticMediaControlUntilMs
        }

        fun resumeCheckpointFromNotification(context: Context) {
            val appCtx = context.applicationContext
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    live.clearUserHardKillGate()
                    live.handleCheckpointRecoveryOnStart(fromUserTap = true)
                }
                return
            }
            val intent = Intent(appCtx, TapMindAgentService::class.java).apply {
                action = ACTION_RESUME_CHECKPOINT
            }
            runCatching { ContextCompat.startForegroundService(appCtx, intent) }
                .onFailure { runCatching { appCtx.startService(intent) } }
        }

        fun dispatchHardwareMediaButtonClick(context: Context) {
            val appCtx = context.applicationContext
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    live.handleSmartBandPhysicalButtonClick()
                }
                return
            }
            val intent = Intent(appCtx, TapMindAgentService::class.java).apply {
                action = ACTION_MEDIA_BUTTON_CLICK
            }
            runCatching { ContextCompat.startForegroundService(appCtx, intent) }
                .onFailure { runCatching { appCtx.startService(intent) } }
        }

        internal fun formatSequentialQueueBanner(queuePosition: Int, taskLabel: String): String {
            val clean = taskLabel.trim()
            if (clean.isBlank()) return ""
            return "🕒 Queued (#${queuePosition.coerceAtLeast(1)} • Runs after current task finishes): $clean"
        }

        fun enterFloatingSkydiveMode(context: Context) {
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    live.enterFloatingSkydiveSession()
                }
                return
            }
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_ENTER_FLOATING_SKYDIVE
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun triggerFloatingOrbTap(context: Context) {
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    live.triggerFloatingOrbTapInService()
                }
                return
            }
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_FLOATING_ORB_TAP
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun sendFloatingTextCommand(context: Context, commandText: String) {
            val clean = commandText.trim()
            if (clean.isBlank()) return
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    live.clearUserHardKillGate()
                    AgentRuntimeState.update {
                        it.copy(
                            isFloatingSkydiveActive = true,
                            isFloatingListeningGlow = false
                        )
                    }
                    live.handleFloatingSkydiveUserTurn(clean, fromVoice = false)
                }
                return
            }
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_FLOATING_TEXT_COMMAND
                putExtra(EXTRA_COMMAND, clean)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun stopAndDisconnectActiveSession(context: Context, isNormalTab: Boolean) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_STOP_AND_DISCONNECT
                putExtra(EXTRA_IS_NORMAL_TAB, isNormalTab)
            }
            runCatching { context.startService(intent) }
                .onFailure { runCatching { ContextCompat.startForegroundService(context, intent) } }
        }

        fun sendNormalAiPrompt(context: Context, userPrompt: String) {
            val clean = userPrompt.trim()
            if (clean.isBlank()) return
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_START_NORMAL
                putExtra(EXTRA_COMMAND, clean)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun sendAutoRoutedPrompt(context: Context, userPrompt: String, fromVoice: Boolean = false) {
            val clean = userPrompt.trim()
            if (clean.isBlank()) return
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_AUTO_ROUTE_MESSAGE
                putExtra(EXTRA_COMMAND, clean)
                putExtra(EXTRA_FROM_VOICE, fromVoice)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun connectNormalLiveVoiceSession(context: Context, startVoiceLoop: Boolean = true) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_CONNECT_NORMAL_LIVE_WS
                putExtra(EXTRA_START_VOICE_LOOP, startVoiceLoop)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun disconnectNormalLiveVoiceSession(context: Context) {
            sendControlAction(context, ACTION_DISCONNECT_NORMAL_LIVE_WS)
        }

        fun connectTaskLiveVoiceSession(context: Context, startVoiceLoop: Boolean = true) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_CONNECT_TASK_LIVE_WS
                putExtra(EXTRA_START_VOICE_LOOP, startVoiceLoop)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun disconnectTaskLiveVoiceSession(context: Context) {
            sendControlAction(context, ACTION_DISCONNECT_TASK_LIVE_WS)
        }

        fun triggerNormalVoiceListen(context: Context) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_NORMAL_VOICE_TURN
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun syncActivationMode(context: Context) {
            sendControlAction(context, ACTION_SYNC_ACTIVATION_MODE)
        }

        fun notifyProviderConfigUpdated(context: Context) {
            if (activeInstance != null) {
                sendControlAction(context, ACTION_PROVIDER_CONFIG_UPDATED)
            }
        }

        fun prewarmTaskLiveSocket(context: Context) {
            val live = activeInstance
            if (live != null) {
                live.prewarmTaskSocketAndAppsInBackground(connectSocketOnlyIfTaskMode = false)
                return
            }
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_PREWARM_TASK_WS
            }
            runCatching { context.startService(intent) }
        }

        fun downloadOfflineVoiceModels(context: Context) {
            val live = activeInstance
            if (live != null) {
                live.provisionOfflineVoiceModelsInBackground(forceRetryDownload = true)
                return
            }
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_DOWNLOAD_OFFLINE_VOICE
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun startLectureRecording(context: Context, micSource: LectureMicSource) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_START_LECTURE_REC
                putExtra(EXTRA_MIC_SOURCE, micSource.name)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun stopLectureRecording(context: Context) {
            sendControlAction(context, ACTION_STOP_LECTURE_REC)
        }

        fun speakStrictlyOnBand(context: Context, text: String, languageTag: String = "hi-IN") {
            if (text.isBlank()) return
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_SPEAK_BAND_ONLY
                putExtra(EXTRA_COMMAND, text)
                putExtra(EXTRA_LANG_TAG, languageTag)
            }
            runCatching { context.startService(intent) }
                .onFailure { runCatching { ContextCompat.startForegroundService(context, intent) } }
        }

        fun startStudyTimerAction(context: Context, durationSeconds: Int, label: String) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_START_TIMER
                putExtra(EXTRA_TIMER_SECONDS, durationSeconds)
                putExtra(EXTRA_COMMAND, label)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun cancelStudyTimerAction(context: Context) {
            sendControlAction(context, ACTION_CANCEL_TIMER)
        }

        fun stopAlarmAction(context: Context) {
            sendControlAction(context, ACTION_STOP_ALARM)
        }

        fun triggerAlarmNowAction(context: Context, label: String) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_ALARM_TRIGGERED
                putExtra(EXTRA_COMMAND, label)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun triggerEmergencySosAction(context: Context) {
            sendControlAction(context, ACTION_TRIGGER_SOS)
        }

        fun runOfflineUtilityAction(context: Context) {
            sendControlAction(context, ACTION_OFFLINE_UTILITY)
        }

        fun startTask(context: Context, userCommand: String, fromNotification: Boolean = false) {
            val cleanCommand = userCommand.trim()
            if (cleanCommand.isBlank()) return
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    live.promoteToForeground(
                        title = "TapMind",
                        body = "Thinking...",
                        badge = "THINKING",
                        isPaused = false,
                        isRunning = true,
                        showHud = fromNotification
                    )
                    live.launchAgentTask(cleanCommand, fromNotification)
                }
                return
            }
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_START_TASK
                putExtra(EXTRA_COMMAND, cleanCommand)
                putExtra(EXTRA_FROM_NOTIFICATION, fromNotification)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                runCatching { context.startService(intent) }
            }
        }

        fun switchTaskSubMode(context: Context, @Suppress("UNUSED_PARAMETER") subMode: TaskSubMode) {
            // Task Mode runs strictly in Execute Mode on Gemini 4 Live.
            AgentRuntimeState.setTaskSubMode(context, TaskSubMode.EXECUTE_MODE)
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    live.switchToExecuteModeAndRunIfReady(announceViaVoice = false)
                }
                return
            }
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_SWITCH_TASK_SUBMODE
                putExtra(EXTRA_TASK_SUBMODE, TaskSubMode.EXECUTE_MODE.name)
            }
            runCatching { context.startService(intent) }
                .onFailure { runCatching { ContextCompat.startForegroundService(context, intent) } }
        }

        fun sendPlanModeMessage(context: Context, text: String, @Suppress("UNUSED_PARAMETER") fromVoice: Boolean = false) {
            val clean = text.trim()
            if (clean.isBlank()) return
            AgentRuntimeState.setActiveAppMode(context, TapMindAppMode.TASK_MODE)
            AgentRuntimeState.setTaskSubMode(context, TaskSubMode.EXECUTE_MODE)
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (com.example.band.TapMindUtilityEngine.isSwitchToNormalModeCommand(clean)) {
                        live.switchTaskToNormalModeWithVoice(announceAloud = fromVoice)
                    } else {
                        live.clearUserHardKillGate()
                        live.launchAgentTask(clean, fromNotification = false)
                    }
                }
                return
            }
            startTask(context, clean, fromNotification = false)
        }

        fun startPlannedExecution(context: Context) {
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    live.clearUserHardKillGate()
                    live.switchToExecuteModeAndRunIfReady(announceViaVoice = false)
                }
                return
            }
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_START_PLANNED_EXECUTION
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun wakeUpAsAssistant(context: Context) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_ASSISTANT_WAKEUP
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                runCatching { context.startService(intent) }
            }
        }

        fun markHardKilledByUser(context: Context) {
            activeInstance?.isHardKilledByUser = true
            runCatching {
                TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
            }
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID)
                nm?.cancelAll()
            }
        }

        fun triggerHudActionImmediate(context: Context, controlAction: String) {
            val live = activeInstance
            if (live != null) {
                if (controlAction == ACTION_HARD_KILL || controlAction == ACTION_STOP) {
                    live.isHardKilledByUser = true
                    runCatching {
                        TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
                    }
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    when (controlAction) {
                        ACTION_PAUSE -> {
                            live.voiceController.stopSpeaking()
                            live.pauseExecution(
                                reason = "टास्क रोक दिया गया है — ऊपर पॉपअप से अगला सुझाव क्लिक करें या ▶ दबाएँ।",
                                speakAloud = true
                            )
                        }
                        ACTION_RESUME -> {
                            live.clearUserHardKillGate()
                            live.resumeExecution()
                        }
                        ACTION_STOP -> {
                            live.voiceController.stopSpeaking()
                            live.stopExecution("Stopped by user.")
                        }
                        ACTION_HARD_KILL -> {
                            live.executeEmergencyHardKill()
                        }
                        ACTION_VOICE_LISTEN -> {
                            live.clearUserHardKillGate()
                            live.triggerManualVoiceListenFromNotification()
                        }
                        ACTION_TOGGLE_MUTE -> {
                            val isNowMuted = AgentRuntimeState.toggleVoiceMute()
                            if (isNowMuted) live.voiceController.stopSpeaking()
                        }
                        ACTION_TOGGLE_WAKE_WORD -> {
                            val nowEnabled = AgentRuntimeState.toggleHeyMindWakeWord(live.applicationContext)
                            if (nowEnabled && PermissionUtils.isMicrophonePermissionGranted(live.applicationContext)) {
                                live.startHeyMindHotwordEngine()
                                live.voiceController.speakDevanagariNonBlocking("हे माइंड वेकअप वर्ड चालू हो गया है।")
                            } else {
                                live.voiceController.stopHeyMindWakeWordListening()
                            }
                        }
                        else -> sendControlAction(context, controlAction)
                    }
                }
                return
            }
            // If service is already stopped and user tapped Close/Stop, NEVER restart the service!
            if (controlAction == ACTION_HARD_KILL || controlAction == ACTION_STOP) {
                markHardKilledByUser(context)
                AgentRuntimeState.resetToIdle("Closed by user — ready whenever you need.")
                return
            }
            sendControlAction(context, controlAction)
        }

        fun submitUpfrontRequiredFields(context: Context, values: Map<String, String>) {
            AgentRuntimeState.saveUserFieldsToVault(context, values)
            val live = activeInstance
            val deferred = live?.pendingUpfrontFieldsDeferred
            if (deferred != null && !deferred.isCompleted) {
                deferred.complete(values)
            } else {
                AgentRuntimeState.update { it.copy(pendingUpfrontInputs = null) }
            }
        }

        fun ensureWakeWordServiceAlive(context: Context) {
            val appCtx = context.applicationContext
            AgentRuntimeState.ensureVaultLoaded(appCtx)
            val st = AgentRuntimeState.state.value
            if (st.activationMode != BandActivationMode.WAKE_WORD ||
                !st.isHeyMindWakeWordEnabled ||
                !PermissionUtils.isMicrophonePermissionGranted(appCtx)
            ) {
                return
            }
            val live = activeInstance
            if (live != null) {
                if (!st.isWakeWordListening &&
                    !st.isActiveOrPaused &&
                    !st.isNormalLiveVoiceLoopActive &&
                    !st.isTaskLiveVoiceLoopActive &&
                    !st.isRecordingLecture &&
                    !st.isAlarmRinging
                ) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        live.restoreWakeWordStandbyIfEnabled(delayMs = 150L)
                    }
                }
                return
            }
            val intent = Intent(appCtx, TapMindAgentService::class.java).apply {
                action = ACTION_SYNC_WAKE_WORD
            }
            runCatching { ContextCompat.startForegroundService(appCtx, intent) }
                .onFailure { runCatching { appCtx.startService(intent) } }
        }

        fun sendControlAction(context: Context, controlAction: String) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = controlAction
            }
            val preferFgs = controlAction == ACTION_SYNC_WAKE_WORD ||
                controlAction == ACTION_SYNC_ACTIVATION_MODE ||
                controlAction == ACTION_TOGGLE_WAKE_WORD
            if (preferFgs) {
                runCatching {
                    ContextCompat.startForegroundService(context, intent)
                }.onFailure {
                    runCatching { context.startService(intent) }
                }
            } else {
                runCatching {
                    context.startService(intent)
                }.onFailure {
                    runCatching { ContextCompat.startForegroundService(context, intent) }
                }
            }
        }

        data class StepVerificationOutcome(
            val activeIdxBefore: Int = -1,
            val advancedMilestoneIndex: Int? = null,
            val wasOutOfOrderJump: Boolean = false,
            val blockedReason: String = "",
            val blockedReasonHindi: String = ""
        )

        /**
         * Strictly enforces sequential milestone verification:
         * 1. Never allows jumping ahead to milestone #k while an earlier milestone #activeIdx is still unverified.
         * 2. Never marks milestone #activeIdx as [✓] unless BOTH mechanical confirmation (`lastStepConfirmedSuccess`)
         *    AND AI's own explicit verification (`lastStepVerified != false`, and for normal actions explicit verification) passed.
         */
        fun verifyAndAdvanceSequentialMilestone(
            milestones: List<String>,
            completedMilestones: MutableSet<Int>,
            stepNum: Int,
            lastStepConfirmedSuccess: Boolean,
            decision: AgentActionDecision
        ): StepVerificationOutcome {
            if (milestones.isEmpty()) return StepVerificationOutcome(activeIdxBefore = -1)
            val activeIdx = milestones.indices.firstOrNull { it !in completedMilestones }
                ?: return StepVerificationOutcome(activeIdxBefore = -1)

            // Turn 1 has not executed any prior action yet — never pre-mark milestones as completed before running Step 1
            if (stepNum <= 1) {
                return StepVerificationOutcome(activeIdxBefore = activeIdx)
            }

            val claimedIdx = decision.completedMilestoneIndex ?: return StepVerificationOutcome(activeIdxBefore = activeIdx)

            // Already marked done earlier — no-op
            if (claimedIdx in completedMilestones || claimedIdx < activeIdx) {
                return StepVerificationOutcome(activeIdxBefore = activeIdx)
            }

            // Rule A: NEVER jump past the current [🔄 ACTIVE] step!
            if (claimedIdx > activeIdx) {
                val activeLabel = milestones.getOrNull(activeIdx).orEmpty()
                return StepVerificationOutcome(
                    activeIdxBefore = activeIdx,
                    wasOutOfOrderJump = true,
                    blockedReason = "🛡️ SEQUENTIAL VERIFICATION LOCK: Cannot jump to Milestone #$claimedIdx while Milestone #$activeIdx ('$activeLabel') is NOT verified complete yet! First verify on LIVE_SCREEN_UI whether #$activeIdx genuinely succeeded (`lastStepVerified: true`, `completedMilestoneIndex: $activeIdx`) or fix/retry it.",
                    blockedReasonHindi = "स्टेप #$activeIdx ('${activeLabel.take(40)}') अभी verify नहीं हुआ है — बिना पूरा verify किए आगे के स्टेप #$claimedIdx पर कूदना मना है।"
                )
            }

            // Rule B (claimedIdx == activeIdx): Strictly verify whether active step genuinely succeeded!
            // Never tick a step on mere SCROLL actions or when lastStepVerified is null/false.
            val isScrollAction = decision.action == AgentActionType.SCROLL
            val isExplicitlyVerifiedByAi = if (decision.action == AgentActionType.DONE) {
                decision.lastStepVerified != false
            } else {
                !isScrollAction && decision.lastStepVerified == true
            }

            if (!lastStepConfirmedSuccess || decision.lastStepVerified == false || !isExplicitlyVerifiedByAi) {
                val activeLabel = milestones.getOrNull(activeIdx).orEmpty()
                return StepVerificationOutcome(
                    activeIdxBefore = activeIdx,
                    wasOutOfOrderJump = false,
                    blockedReason = "🛡️ UNVERIFIED STEP BLOCKED: Cannot mark Milestone #$activeIdx ('$activeLabel') complete because previous action was NOT verified on screen (`lastStepConfirmedSuccess=$lastStepConfirmedSuccess`, `lastStepVerified=${decision.lastStepVerified}`, `action=${decision.action}`). Re-check LIVE_SCREEN_UI and complete/verify #$activeIdx first!",
                    blockedReasonHindi = "स्टेप #$activeIdx ('${activeLabel.take(40)}') का असर स्क्रीन पर कन्फर्म नहीं हुआ — बिना verification इसे पूरा मार्क नहीं कर सकते।"
                )
            }

            completedMilestones.add(activeIdx)
            return StepVerificationOutcome(
                activeIdxBefore = activeIdx,
                advancedMilestoneIndex = activeIdx
            )
        }

        private val GENERIC_EVIDENCE_STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "into", "now", "here",
            "screen", "page", "app", "open", "opened", "opening", "done", "complete",
            "completed", "completing", "finish", "finished", "success", "successful",
            "successfully", "succeeded", "verified", "verify", "visible", "shown",
            "showing", "appears", "appeared", "task", "user", "goal", "button",
            "click", "clicked", "tap", "tapped", "step", "steps", "result", "results",
            "matches", "matched", "requested", "check", "checked", "live", "ui",
            "package", "status", "ok", "true", "yes", "all",
            "hai", "hain", "gaya", "gayi", "ho", "kar", "kiya", "pura", "poora"
        )

        /**
         * Builds a guaranteed natural Devanagari Hindi completion announcement so the user ALWAYS hears
         * clearly that the task finished and auto-paused, even if the model left `spokenHindi` empty.
         */
        fun buildCompletionAnnouncementHindi(
            rawSpokenHindi: String,
            thought: String,
            activeGoal: String
        ): String {
            val cleanedSpoken = rawSpokenHindi.trim()
            if (cleanedSpoken.isNotBlank()) {
                val mentionsCompletion = cleanedSpoken.contains("पूरा") ||
                    cleanedSpoken.contains("पूर्ण") ||
                    cleanedSpoken.contains("हो गया") ||
                    cleanedSpoken.contains("हो गई") ||
                    cleanedSpoken.contains("complete", ignoreCase = true) ||
                    cleanedSpoken.contains("done", ignoreCase = true)
                return if (mentionsCompletion) {
                    cleanedSpoken
                } else {
                    "$cleanedSpoken आपका टास्क पूरा हो गया है और अब पॉज़ है।"
                }
            }
            val shortGoal = activeGoal.trim().take(60)
            return if (shortGoal.isNotBlank()) {
                "आपका टास्क पूरा हो गया है और ऑटो-पॉज़ कर दिया गया है।"
            } else {
                "टास्क पूरा हो गया है और अब पॉज़ है।"
            }
        }

        /**
         * Strict proof checker (zero hardcoding):
         * 1. Rejects package-name-only or generic filler claims (e.g., "Chrome opened done").
         * 2. Rejects query-echo claims where the evidence only repeats what was typed into a search box
         *    without any visible non-editable result text proving completion!
         */
        fun verifyEvidenceAgainstLiveScreenStrict(
            evidenceText: String,
            snapshot: ScreenUiSnapshot,
            alreadySearchedQuery: String = ""
        ): Boolean = verifyEvidenceAgainstLiveScreenStrict(
            evidenceText = evidenceText,
            packageName = snapshot.packageName,
            visibleLabels = snapshot.elements.map { it.label },
            editableLabels = snapshot.elements.filter { it.isEditable }.map { it.label },
            alreadySearchedQuery = alreadySearchedQuery
        )

        fun verifyEvidenceAgainstLiveScreenStrict(
            evidenceText: String,
            packageName: String,
            visibleLabels: List<String>,
            editableLabels: List<String> = emptyList(),
            alreadySearchedQuery: String = ""
        ): Boolean {
            val trimmed = evidenceText.trim()
            if (trimmed.isBlank() || visibleLabels.isEmpty()) return false

            val nonEditableLabels = if (editableLabels.isNotEmpty()) {
                val editSet = editableLabels.map { it.trim().lowercase() }.toSet()
                visibleLabels.filter { it.trim().lowercase() !in editSet }.ifEmpty { visibleLabels }
            } else {
                visibleLabels
            }

            val elementsTextLower = nonEditableLabels
                .map { it.trim().lowercase() }
                .filter { it.isNotBlank() }
                .joinToString(" \n ")
            if (elementsTextLower.isBlank()) return false

            val pkgTokens = packageName
                .lowercase()
                .split('.', '_', '-', ':')
                .map { it.trim() }
                .filter { it.length >= 3 }
                .toSet()

            val queryEchoTokens = alreadySearchedQuery
                .lowercase()
                .split(Regex("[^\\p{L}\\p{N}:%°@.+_-]+"))
                .map { it.trim('.', '-', '_', ':') }
                .filter { it.length >= 2 }
                .toSet()

            val evidenceTokens = trimmed.lowercase()
                .split(Regex("[^\\p{L}\\p{N}:%°@.+_-]+"))
                .map { it.trim('.', '-', '_', ':') }
                .filter { it.length >= 2 && it !in GENERIC_EVIDENCE_STOP_WORDS }
                .distinct()

            val nonPackageTokens = evidenceTokens.filter { tok ->
                tok !in pkgTokens && tok != "com" && tok != "android" && tok != "google"
            }

            if (nonPackageTokens.isEmpty()) {
                return false
            }

            // Anti-query-echo check: if the user searched something and the evidence ONLY quotes the exact typed search query
            // with zero distinct result tokens on screen, block fake completion!
            if (queryEchoTokens.isNotEmpty() && nonPackageTokens.all { it in queryEchoTokens }) {
                return false
            }

            val matchedCount = nonPackageTokens.count { token ->
                elementsTextLower.contains(token)
            }
            val requiredMatches = if (nonPackageTokens.size == 1) 1 else minOf(2, nonPackageTokens.size)
            return matchedCount >= requiredMatches
        }

        fun hasScrollLoopOrOscillation(directions: List<String>, consecutiveCount: Int): Boolean {
            if (consecutiveCount >= 4) return true
            if (consecutiveCount >= 3 && directions.size >= 2) {
                val recent = directions.takeLast(4).map { it.trim().uppercase() }
                if (recent.contains("DOWN") && recent.contains("UP")) return true
            }
            return false
        }
    }
}
