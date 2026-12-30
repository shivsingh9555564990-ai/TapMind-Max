package com.example.agent

import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.example.band.BandCueTone
import com.example.band.TapMindBandAudioEngine
import com.example.band.TapMindBluetoothBandManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

data class HeyMindWakeWordMatch(
    val detected: Boolean,
    val inlineCommand: String = ""
)

data class PushToTalkCaptureResult(
    val transcript: String = "",
    val audioFile: File? = null,
    val mimeType: String = "audio/mp4",
    val durationSeconds: Int = 0,
    val hadVoiceActivity: Boolean = false
)

/**
 * Unified Voice Controller for TapMind Mobile Agent.
 *
 * STRICT HARDWARE AUDIO RULE:
 * - ALL speech output routes exclusively through [TapMindBandAudioEngine] -> Bluetooth-pinned AudioTrack.
 * - Direct phone speaker output is 100% disabled. If the Bluetooth Smart Band is disconnected,
 *   audio playback is cleanly suppressed.
 * - Microphone listening routes through Bluetooth Band SCO mic when connected, and cleanly
 *   releases SCO afterward so A2DP Band speaker output remains loud and crisp.
 */
class TapMindVoiceController(private val context: Context) {

    private val bandManager = TapMindBluetoothBandManager.getInstance(context.applicationContext)
    private val bandAudioEngine = TapMindBandAudioEngine(context.applicationContext, bandManager)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeSpeechRecognizer: SpeechRecognizer? = null
    private var wakeWordRecognizer: SpeechRecognizer? = null

    @Volatile
    private var isWakeWordLoopEnabled = false

    @Volatile
    private var isWakeWordPausedForActiveVoice = false

    @Volatile
    private var wakeWordCallback: ((String) -> Unit)? = null

    @Volatile
    private var lastWakeTriggerUptimeMs: Long = 0L

    @Volatile
    private var preferOnDeviceForWake: Boolean = true

    @Volatile
    private var wakeLanguageTag: String = "en-IN"

    @Volatile
    private var consecutiveWakeErrors: Int = 0

    @Volatile
    var isPushToTalkActive: Boolean = false
        private set

    private val pttLock = Any()
    private val pttSegments = mutableListOf<String>()
    @Volatile
    private var pttCurrentPartial: String = ""
    @Volatile
    private var pttLanguageTag: String = "hi-IN"
    @Volatile
    private var pttPartialCallback: ((String) -> Unit)? = null
    @Volatile
    private var pttFlushDeferred: CompletableDeferred<Unit>? = null
    @Volatile
    private var pttStopping: Boolean = false
    @Volatile
    private var pttMediaRecorder: MediaRecorder? = null
    @Volatile
    private var pttAudioFile: File? = null
    @Volatile
    private var pttAudioMimeType: String = "audio/mp4"
    @Volatile
    private var pttStartedAtMs: Long = 0L
    @Volatile
    private var pttHadVoiceEnergy: Boolean = false
    @Volatile
    private var pttUsingMediaRecorder: Boolean = false
    @Volatile
    private var pttPreferOfflineRecognizer: Boolean = false

    @Volatile
    private var pttUsingUnifiedOfflineEngine: Boolean = false

    private val pttRestartRunnable = Runnable {
        startPushToTalkChunkOnMain()
    }

    private val pttTickerRunnable = object : Runnable {
        override fun run() {
            if (!isPushToTalkActive || pttStopping || !pttUsingMediaRecorder) return
            val elapsedSec = ((System.currentTimeMillis() - pttStartedAtMs) / 1000L).toInt().coerceAtLeast(0)
            val amp = runCatching { pttMediaRecorder?.maxAmplitude ?: 0 }.getOrDefault(0)
            if (amp > 250) {
                pttHadVoiceEnergy = true
            }
            pttPartialCallback?.invoke("सुन रहा हूँ (${elapsedSec}s)... फिर बटन दबाकर भेजें")
            mainHandler.postDelayed(this, 450L)
        }
    }

    private val wakeRestartRunnable = Runnable {
        startWakeWordRecognizerSessionOnMain()
    }

    private fun isAnySpeechRecognitionAvailable(): Boolean {
        val appCtx = context.applicationContext
        val standardAvail = runCatching { SpeechRecognizer.isRecognitionAvailable(appCtx) }.getOrDefault(false)
        val onDeviceAvail = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx) }.getOrDefault(false)
        return standardAvail || onDeviceAvail
    }

    private fun createBestWakeRecognizer(): Pair<SpeechRecognizer?, Boolean> {
        val appCtx = context.applicationContext
        if (preferOnDeviceForWake &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx) }.getOrDefault(false)
        ) {
            val onDevice = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(appCtx) }.getOrNull()
            if (onDevice != null) {
                return onDevice to true
            }
        }
        val standard = runCatching { SpeechRecognizer.createSpeechRecognizer(appCtx) }.getOrNull()
        return standard to false
    }

    /**
     * Speaks Devanagari Hindi strictly on the connected Bluetooth Smart Band (non-blocking queue).
     * Never plays through the phone speaker.
     */
    fun speakDevanagariNonBlocking(devanagariText: String, flushQueue: Boolean = false) {
        val cleanText = normalizeToClearDevanagariSpeech(devanagariText)
        if (cleanText.isBlank() || AgentRuntimeState.state.value.isVoiceMuted) {
            return
        }
        bandAudioEngine.enqueueNonBlocking(
            cleanText = cleanText,
            flushQueue = flushQueue,
            languageTag = "hi-IN"
        )
    }

    /**
     * Speaks natural English or Hindi strictly on the connected Bluetooth Smart Band (non-blocking).
     */
    fun speakSmartBandTextNonBlocking(text: String, languageTag: String = "hi-IN", flushQueue: Boolean = false) {
        val cleanText = if (languageTag.startsWith("en", ignoreCase = true)) {
            text.trim().replace(Regex("[*_`~#\\[\\]<>]"), " ").replace(Regex("\\s+"), " ").trim()
        } else {
            normalizeToClearDevanagariSpeech(text)
        }
        if (cleanText.isBlank() || AgentRuntimeState.state.value.isVoiceMuted) return
        bandAudioEngine.enqueueNonBlocking(cleanText = cleanText, flushQueue = flushQueue, languageTag = languageTag)
    }

    /**
     * Suspends until all queued Smart Band voice utterances finish playing.
     */
    suspend fun awaitSpeakingComplete() {
        if (AgentRuntimeState.state.value.isVoiceMuted) return
        bandAudioEngine.awaitSpeakingComplete()
    }

    /**
     * Speaks Devanagari Hindi strictly on the Bluetooth Smart Band and suspends until complete.
     */
    suspend fun speakDevanagariAndWait(
        devanagariText: String,
        flushQueue: Boolean = false,
        languageTag: String = "hi-IN"
    ): Boolean {
        val cleanText = if (languageTag.startsWith("en", ignoreCase = true)) {
            devanagariText.trim().replace(Regex("[*_`~#\\[\\]<>]"), " ").replace(Regex("\\s+"), " ").trim()
        } else {
            normalizeToClearDevanagariSpeech(devanagariText)
        }
        if (cleanText.isBlank() || AgentRuntimeState.state.value.isVoiceMuted) {
            return false
        }
        return bandAudioEngine.speakAndWait(
            cleanText = cleanText,
            flushQueue = flushQueue,
            languageTag = languageTag
        )
    }

    fun stopSpeaking() {
        bandAudioEngine.stopAllAudioImmediately()
    }

    /**
     * Plays a synthesized cue chime strictly on the connected Bluetooth device (never phone speaker).
     */
    fun playBandToneNonBlocking(tone: BandCueTone, flushQueue: Boolean = false) {
        if (AgentRuntimeState.state.value.isVoiceMuted) return
        bandAudioEngine.enqueueToneNonBlocking(tone = tone, flushQueue = flushQueue)
    }

    suspend fun playBandToneAndWait(tone: BandCueTone, flushQueue: Boolean = false): Boolean {
        if (AgentRuntimeState.state.value.isVoiceMuted) return false
        return bandAudioEngine.playToneAndWait(tone = tone, flushQueue = flushQueue)
    }

    fun playToneAndSpeakNonBlocking(
        tone: BandCueTone,
        devanagariText: String,
        flushQueue: Boolean = false
    ) {
        if (AgentRuntimeState.state.value.isVoiceMuted) return
        val cleanText = normalizeToClearDevanagariSpeech(devanagariText)
        bandAudioEngine.enqueueNonBlocking(
            cleanText = cleanText,
            flushQueue = flushQueue,
            languageTag = "hi-IN",
            leadingTone = tone
        )
    }

    suspend fun playToneAndSpeakAndWait(
        tone: BandCueTone,
        devanagariText: String,
        flushQueue: Boolean = false
    ): Boolean {
        if (AgentRuntimeState.state.value.isVoiceMuted) return false
        val cleanText = normalizeToClearDevanagariSpeech(devanagariText)
        return bandAudioEngine.speakAndWait(
            cleanText = cleanText,
            flushQueue = flushQueue,
            languageTag = "hi-IN",
            leadingTone = tone
        )
    }

    fun preloadOfflineSpeechModelsSync(): Boolean = false

    fun refreshWakeEngineAfterOfflineModelDownload() {
        // Offline Vosk models removed; native SpeechRecognizer runs directly.
    }

    fun startHeyMindWakeWordListening(onWakeWordDetected: (inlineCommand: String) -> Unit) {
        wakeWordCallback = onWakeWordDetected
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            Log.w(TAG, "Cannot start wake word: RECORD_AUDIO permission not granted")
            isWakeWordLoopEnabled = false
            AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
            return
        }
        // Strictly keep Bluetooth SCO OFF for Phone Mic + A2DP crystal-clear Band output
        bandManager.stopBandScoMic()

        if (!isAnySpeechRecognitionAvailable()) {
            Log.w(TAG, "Cannot start wake word: SpeechRecognizer unavailable")
            isWakeWordLoopEnabled = false
            AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
            return
        }
        isWakeWordLoopEnabled = true
        isWakeWordPausedForActiveVoice = false
        consecutiveWakeErrors = 0
        mainHandler.removeCallbacks(wakeRestartRunnable)
        mainHandler.post {
            startWakeWordRecognizerSessionOnMain()
        }
    }

    fun stopHeyMindWakeWordListening() {
        isWakeWordLoopEnabled = false
        isWakeWordPausedForActiveVoice = false
        mainHandler.removeCallbacks(wakeRestartRunnable)
        mainHandler.post {
            destroyWakeWordRecognizerOnMain()
            bandManager.stopBandScoMic()
            AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
        }
    }

    /**
     * Synchronously cancels and destroys active SpeechRecognizers
     * and waits briefly for Android's Audio HAL to release the hardware mic when switching to external recorders.
     */
    suspend fun stopHeyMindWakeWordAndReleaseMic(
        hardwareSettleDelayMs: Long = 380L,
        temporaryPauseOnly: Boolean = false
    ) {
        if (temporaryPauseOnly) {
            isWakeWordPausedForActiveVoice = true
        } else {
            isWakeWordLoopEnabled = false
            isWakeWordPausedForActiveVoice = false
        }
        withContext(Dispatchers.Main) {
            mainHandler.removeCallbacks(wakeRestartRunnable)
            destroyWakeWordRecognizerOnMain()
            runCatching {
                activeSpeechRecognizer?.cancel()
                activeSpeechRecognizer?.destroy()
                activeSpeechRecognizer = null
            }
            bandManager.stopBandScoMic()
            AgentRuntimeState.update { it.copy(isWakeWordListening = false, isListeningVoice = false) }
        }
        if (hardwareSettleDelayMs > 0L) {
            delay(hardwareSettleDelayMs)
        }
    }

    fun resumeHeyMindWakeWordIfEnabled(delayMs: Long = 1000L, forceRearm: Boolean = false) {
        if (forceRearm && wakeWordCallback != null && PermissionUtils.isMicrophonePermissionGranted(context)) {
            isWakeWordLoopEnabled = true
        }
        if (!isWakeWordLoopEnabled) return
        mainHandler.post {
            resumeWakeWordAfterActiveVoiceOnMain(delayMs = delayMs)
        }
    }

    private fun pauseWakeWordForActiveVoiceOnMain() {
        if (!isWakeWordLoopEnabled) return
        isWakeWordPausedForActiveVoice = true
        mainHandler.removeCallbacks(wakeRestartRunnable)
        destroyWakeWordRecognizerOnMain()
        AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
    }

    private fun resumeWakeWordAfterActiveVoiceOnMain(delayMs: Long = 650L) {
        if (!isWakeWordLoopEnabled) return
        isWakeWordPausedForActiveVoice = false
        consecutiveWakeErrors = 0
        scheduleWakeWordRestartOnMain(delayMs)
    }

    private fun scheduleWakeWordRestartOnMain(delayMs: Long) {
        if (!isWakeWordLoopEnabled || isWakeWordPausedForActiveVoice) return
        mainHandler.removeCallbacks(wakeRestartRunnable)
        mainHandler.postDelayed(wakeRestartRunnable, delayMs)
    }

    private fun destroyWakeWordRecognizerOnMain() {
        runCatching {
            wakeWordRecognizer?.cancel()
            wakeWordRecognizer?.destroy()
        }
        wakeWordRecognizer = null
    }

    private fun startWakeWordRecognizerSessionOnMain() {
        if (!isWakeWordLoopEnabled || isWakeWordPausedForActiveVoice) return
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            isWakeWordLoopEnabled = false
            AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
            return
        }
        val live = AgentRuntimeState.state.value
        if (live.isSpeaking || live.isListeningVoice || live.isRecordingLecture || bandAudioEngine.isSpeakingNow()) {
            scheduleWakeWordRestartOnMain(700L)
            return
        }

        // Keep Bluetooth SCO OFF so A2DP stays loud and native SpeechRecognizer uses clean phone mic
        bandManager.stopBandScoMic()

        destroyWakeWordRecognizerOnMain()
        val (recognizer, usingOnDevice) = createBestWakeRecognizer()

        if (recognizer == null) {
            AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
            scheduleWakeWordRestartOnMain(1800L)
            return
        }

        wakeWordRecognizer = recognizer
        var triggeredInThisSession = false
        var pendingPartialMatchCommand: String? = null
        var pendingPartialRunnable: Runnable? = null

        fun fireHeyMindMatchNow(rawCandidate: String, inlineCommand: String) {
            if (triggeredInThisSession) return
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastWakeTriggerUptimeMs < 1200L) return
            triggeredInThisSession = true
            consecutiveWakeErrors = 0
            lastWakeTriggerUptimeMs = now
            pendingPartialRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingPartialRunnable = null
            Log.i(TAG, "Hey Mind wake word detected (onDevice=$usingOnDevice)! raw='$rawCandidate', inline='$inlineCommand'")
            pauseWakeWordForActiveVoiceOnMain()
            bandManager.stopBandScoMic()
            wakeWordCallback?.invoke(inlineCommand)
        }

        fun inspectCandidatesForHeyMind(candidates: List<String>?, isFinalResult: Boolean): Boolean {
            if (triggeredInThisSession || candidates.isNullOrEmpty()) return false
            val liveState = AgentRuntimeState.state.value
            if (liveState.isSpeaking || liveState.isListeningVoice || liveState.isRecordingLecture || bandAudioEngine.isSpeakingNow()) {
                return false
            }
            for (candidate in candidates) {
                val match = detectHeyMindWakeWord(candidate)
                if (match.detected) {
                    if (isFinalResult) {
                        fireHeyMindMatchNow(candidate, match.inlineCommand)
                        return true
                    }
                    pendingPartialMatchCommand = match.inlineCommand
                    pendingPartialRunnable?.let { mainHandler.removeCallbacks(it) }
                    val capturedCandidate = candidate
                    val runnable = Runnable {
                        val finalInline = pendingPartialMatchCommand.orEmpty()
                        fireHeyMindMatchNow(capturedCandidate, finalInline)
                    }
                    pendingPartialRunnable = runnable
                    // Fast partial confirmation (260ms) so "Hey Mind" responds snappily while still catching inline commands
                    mainHandler.postDelayed(runnable, 260L)
                    return false
                }
            }
            return false
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                consecutiveWakeErrors = 0
                AgentRuntimeState.update { it.copy(isWakeWordListening = true) }
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onPartialResults(partialResults: Bundle?) {
                val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                inspectCandidatesForHeyMind(partials, isFinalResult = false)
            }

            override fun onResults(results: Bundle?) {
                consecutiveWakeErrors = 0
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val fired = inspectCandidatesForHeyMind(matches, isFinalResult = true)
                if (!fired) {
                    val savedPartial = pendingPartialMatchCommand
                    if (savedPartial != null) {
                        fireHeyMindMatchNow("Hey Mind $savedPartial".trim(), savedPartial)
                    } else {
                        scheduleWakeWordRestartOnMain(250L)
                    }
                }
            }

            override fun onError(error: Int) {
                if (triggeredInThisSession) return
                val savedPartial = pendingPartialMatchCommand
                if (savedPartial != null) {
                    fireHeyMindMatchNow("Hey Mind $savedPartial".trim(), savedPartial)
                    return
                }
                if (error == SpeechRecognizer.ERROR_AUDIO || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                    bandManager.stopBandScoMic()
                }
                // Automatic OnDevice <-> Standard / Language fallback if OS rejects on-device or language pack
                if (usingOnDevice && (
                        error == 12 || // ERROR_LANGUAGE_NOT_SUPPORTED
                            error == 13 || // ERROR_LANGUAGE_UNAVAILABLE
                            error == 14 || // ERROR_CANNOT_CHECK_SUPPORT
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_SERVER
                        )
                ) {
                    consecutiveWakeErrors++
                    if (consecutiveWakeErrors >= 2 || error >= 12) {
                        Log.w(TAG, "OnDevice wake recognizer fallback to standard SpeechRecognizer (err=$error)")
                        preferOnDeviceForWake = false
                        consecutiveWakeErrors = 0
                        scheduleWakeWordRestartOnMain(350L)
                        return
                    }
                } else if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    consecutiveWakeErrors++
                    if (consecutiveWakeErrors >= 3 && wakeLanguageTag == "en-IN") {
                        wakeLanguageTag = "hi-IN"
                    } else if (consecutiveWakeErrors >= 6 && wakeLanguageTag == "hi-IN") {
                        wakeLanguageTag = "en-IN"
                    }
                } else {
                    consecutiveWakeErrors = 0
                }

                val restartDelay = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 280L
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                    SpeechRecognizer.ERROR_AUDIO -> (900L + (consecutiveWakeErrors.coerceAtMost(4) * 350L))
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        isWakeWordLoopEnabled = false
                        AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
                        return
                    }
                    else -> (1100L + (consecutiveWakeErrors.coerceAtMost(4) * 400L))
                }
                AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
                scheduleWakeWordRestartOnMain(restartDelay)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = buildSpeechRecognizerIntent(
            isWakeWordMode = true,
            languageTag = wakeLanguageTag,
            preferOffline = usingOnDevice
        )
        runCatching {
            recognizer.startListening(intent)
        }.onFailure { e ->
            Log.w(TAG, "Wake-word startListening failed (onDevice=$usingOnDevice): ${e.message}")
            if (usingOnDevice) preferOnDeviceForWake = false
            AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
            scheduleWakeWordRestartOnMain(1200L)
        }
    }

    private fun buildSpeechRecognizerIntent(
        isWakeWordMode: Boolean,
        languageTag: String = if (isWakeWordMode) wakeLanguageTag else "hi-IN",
        preferOffline: Boolean = false,
        isPushToTalkMode: Boolean = false
    ): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            if (isWakeWordMode) {
                // Longer silence timeout avoids rapid 1.4s teardown gaps and Google ASR background throttling
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4500L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
                        arrayListOf("en-IN", "hi-IN")
                    )
                }
            } else if (isPushToTalkMode) {
                // Keep Push-to-Talk SpeechRecognizer fallback open during natural user pauses until 2nd click
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 15000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 15000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 15000L)
            } else {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2300L)
            }
        }
    }

    suspend fun listenForUserVoiceReply(
        timeoutMs: Long = 10_500L,
        languageTag: String = "hi-IN",
        updateAgentStatusToAsking: Boolean = true
    ): String? = withContext(Dispatchers.Main) {
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            Log.w(TAG, "RECORD_AUDIO permission not granted; cannot listen")
            return@withContext null
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context.applicationContext)) {
            Log.w(TAG, "SpeechRecognizer is unavailable on this device")
            return@withContext null
        }

        val wasWakeWordEnabled = isWakeWordLoopEnabled
        if (wasWakeWordEnabled) {
            pauseWakeWordForActiveVoiceOnMain()
        }

        stopSpeaking()
        bandManager.stopBandScoMic()
        delay(180L)

        try {
            for (attempt in 0..1) {
                val deferred = CompletableDeferred<Pair<String?, Int>>()
                var latestPartialText: String? = null

                val recognizer = runCatching {
                    activeSpeechRecognizer?.cancel()
                    activeSpeechRecognizer?.destroy()
                    SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
                }.getOrNull() ?: return@withContext null

                activeSpeechRecognizer = recognizer
                AgentRuntimeState.update {
                    it.copy(
                        status = if (updateAgentStatusToAsking) AgentRunStatus.ASKING_USER_VOICE else it.status,
                        isListeningVoice = true,
                        liveStatusLine = "🎙️ सुन रहा हूँ... बोलिए",
                        activeActionBadge = "LISTENING MIC"
                    )
                }

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        Log.i(TAG, "Band/Device mic ready for voice (attempt=${attempt + 1})")
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        AgentRuntimeState.update { it.copy(isListeningVoice = false) }
                    }

                    override fun onError(error: Int) {
                        Log.w(TAG, "SpeechRecognizer error code: $error (partial=$latestPartialText)")
                        AgentRuntimeState.update { it.copy(isListeningVoice = false) }
                        if (!deferred.isCompleted) {
                            deferred.complete(latestPartialText?.takeIf { it.isNotBlank() } to error)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        AgentRuntimeState.update { it.copy(isListeningVoice = false) }
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val bestMatch = matches?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                            .ifBlank { latestPartialText.orEmpty() }
                        if (!deferred.isCompleted) {
                            deferred.complete(bestMatch.takeIf { it.isNotBlank() } to 0)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val partial = partials?.firstOrNull { !it.isNullOrBlank() }?.trim()
                        if (!partial.isNullOrBlank()) {
                            latestPartialText = partial
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val recognizerIntent = buildSpeechRecognizerIntent(
                    isWakeWordMode = false,
                    languageTag = languageTag
                )
                runCatching {
                    recognizer.startListening(recognizerIntent)
                }.onFailure { e ->
                    Log.e(TAG, "Failed to start SpeechRecognizer: ${e.message}")
                    AgentRuntimeState.update { it.copy(isListeningVoice = false) }
                    if (!deferred.isCompleted) deferred.complete(null to SpeechRecognizer.ERROR_CLIENT)
                }

                val (spokenResult, errorCode) = withTimeoutOrNull(timeoutMs) {
                    deferred.await()
                } ?: (latestPartialText to SpeechRecognizer.ERROR_SPEECH_TIMEOUT)

                runCatching {
                    recognizer.stopListening()
                    recognizer.destroy()
                }
                if (activeSpeechRecognizer === recognizer) {
                    activeSpeechRecognizer = null
                }
                AgentRuntimeState.update { it.copy(isListeningVoice = false) }

                val cleaned = spokenResult?.trim()?.takeIf { it.isNotBlank() }
                if (cleaned != null) {
                    return@withContext cleaned
                }

                val shouldRetry = attempt == 0 && (
                    errorCode == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        errorCode == SpeechRecognizer.ERROR_AUDIO ||
                        errorCode == SpeechRecognizer.ERROR_CLIENT
                    )
                if (!shouldRetry) {
                    return@withContext null
                }
                delay(300L)
            }
            null
        } finally {
            bandManager.stopBandScoMic()
            AgentRuntimeState.update { it.copy(isListeningVoice = false) }
            if (wasWakeWordEnabled) {
                resumeWakeWordAfterActiveVoiceOnMain(delayMs = 900L)
            }
        }
    }

    /**
     * Continuous Push-to-Talk Mode using Android's normal built-in SpeechRecognizer directly
     * (no offline Vosk models and no cloud re-transcription/translation).
     */
    suspend fun startContinuousPushToTalk(
        languageTag: String = "hi-IN",
        onPartialTranscript: (String) -> Unit = {}
    ): Boolean = withContext(Dispatchers.Main) {
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            Log.w(TAG, "RECORD_AUDIO permission missing for Push-to-Talk")
            return@withContext false
        }
        val hadWakeWordActive = isWakeWordLoopEnabled
        // Strictly keep Bluetooth SCO OFF so A2DP speaker (Mini boost 4) stays clean and Phone Mic works instantaneously
        bandManager.stopBandScoMic()

        mainHandler.removeCallbacks(pttRestartRunnable)
        mainHandler.removeCallbacks(pttTickerRunnable)
        releasePttMediaRecorderOnMain(deleteFile = true)

        synchronized(pttLock) {
            pttSegments.clear()
            pttCurrentPartial = ""
            pttLanguageTag = languageTag
            pttPartialCallback = onPartialTranscript
            pttStopping = false
            pttFlushDeferred = null
            pttHadVoiceEnergy = false
            pttUsingMediaRecorder = false
            pttUsingUnifiedOfflineEngine = false
            isPushToTalkActive = true
        }

        mainHandler.removeCallbacks(wakeRestartRunnable)
        destroyWakeWordRecognizerOnMain()
        runCatching {
            activeSpeechRecognizer?.cancel()
            activeSpeechRecognizer?.destroy()
            activeSpeechRecognizer = null
        }

        if (hadWakeWordActive) {
            pauseWakeWordForActiveVoiceOnMain()
            delay(60L)
        }

        val hasInternet = com.example.band.TapMindUtilityEngine.isNetworkOnline(context)
        pttPreferOfflineRecognizer = !hasInternet

        if (!isAnySpeechRecognitionAvailable()) {
            synchronized(pttLock) {
                isPushToTalkActive = false
                pttPartialCallback = null
            }
            Log.w(TAG, "SpeechRecognizer unavailable for Push-to-Talk")
            return@withContext false
        }

        AgentRuntimeState.update {
            it.copy(
                isListeningVoice = true,
                liveStatusLine = "🎙️ सुन रहा हूँ (Phone Mic)... दोबारा बटन दबाने पर भेज देगा",
                activeActionBadge = "MIC ON 🎙️"
            )
        }
        startPushToTalkChunkOnMain()
        true
    }

    private fun startPttMediaRecorderOnMain(): Boolean {
        val dir = File(context.cacheDir, "tapmind_ptt").apply { mkdirs() }
        data class PttRecProfile(
            val audioSource: Int,
            val outputFormat: Int,
            val audioEncoder: Int,
            val sampleRate: Int,
            val bitRate: Int,
            val ext: String,
            val mimeType: String
        )
        val profiles = listOf(
            PttRecProfile(
                audioSource = MediaRecorder.AudioSource.MIC,
                outputFormat = MediaRecorder.OutputFormat.MPEG_4,
                audioEncoder = MediaRecorder.AudioEncoder.AAC,
                sampleRate = 16_000,
                bitRate = 32_000,
                ext = "m4a",
                mimeType = "audio/mp4"
            ),
            PttRecProfile(
                audioSource = MediaRecorder.AudioSource.MIC,
                outputFormat = MediaRecorder.OutputFormat.MPEG_4,
                audioEncoder = MediaRecorder.AudioEncoder.AAC,
                sampleRate = 44_100,
                bitRate = 64_000,
                ext = "m4a",
                mimeType = "audio/mp4"
            ),
            PttRecProfile(
                audioSource = MediaRecorder.AudioSource.DEFAULT,
                outputFormat = MediaRecorder.OutputFormat.THREE_GPP,
                audioEncoder = MediaRecorder.AudioEncoder.AMR_NB,
                sampleRate = 8_000,
                bitRate = 12_200,
                ext = "3gp",
                mimeType = "audio/3gpp"
            )
        )

        for (profile in profiles) {
            val outFile = File(dir, "ptt_${System.currentTimeMillis()}.${profile.ext}")
            val rec = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(context.applicationContext)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
            }.getOrNull() ?: continue

            try {
                bandManager.stopBandScoMic()
                rec.setAudioSource(profile.audioSource)
                rec.setOutputFormat(profile.outputFormat)
                rec.setAudioEncoder(profile.audioEncoder)
                if (profile.outputFormat == MediaRecorder.OutputFormat.MPEG_4) {
                    rec.setAudioChannels(1)
                    rec.setAudioSamplingRate(profile.sampleRate)
                    rec.setAudioEncodingBitRate(profile.bitRate)
                }
                rec.setOutputFile(outFile.absolutePath)
                rec.prepare()
                rec.start()

                pttMediaRecorder = rec
                pttAudioFile = outFile
                pttAudioMimeType = profile.mimeType
                pttStartedAtMs = System.currentTimeMillis()
                pttHadVoiceEnergy = false
                pttUsingMediaRecorder = true
                Log.i(TAG, "Push-to-Talk continuous Phone Mic started -> ${outFile.name}")
                return true
            } catch (e: Throwable) {
                Log.w(TAG, "PTT MediaRecorder profile failed (${profile.ext}): ${e.message}")
                runCatching { rec.reset() }
                runCatching { rec.release() }
                runCatching { outFile.delete() }
            }
        }
        pttUsingMediaRecorder = false
        return false
    }

    private fun releasePttMediaRecorderOnMain(deleteFile: Boolean): Pair<File?, String> {
        val rec = pttMediaRecorder
        val file = pttAudioFile
        val mime = pttAudioMimeType
        pttMediaRecorder = null
        if (rec != null) {
            runCatching { rec.stop() }
                .onFailure { Log.w(TAG, "PTT MediaRecorder stop warning: ${it.message}") }
            runCatching { rec.reset() }
            runCatching { rec.release() }
        }
        if (deleteFile) {
            runCatching { file?.delete() }
            pttAudioFile = null
            return null to mime
        }
        pttAudioFile = null
        return file to mime
    }

    private fun buildCombinedPttTranscriptLocked(): String {
        val segs = pttSegments.toList()
        val partial = pttCurrentPartial.trim()
        return buildList {
            segs.forEach { if (it.isNotBlank()) add(it.trim()) }
            if (partial.isNotBlank()) add(partial)
        }.joinToString(" ").replace(Regex("\\s+"), " ").trim()
    }

    private fun schedulePttRestartOnMain(delayMs: Long) {
        if (!isPushToTalkActive || pttStopping || pttUsingMediaRecorder) return
        mainHandler.removeCallbacks(pttRestartRunnable)
        // Destroy existing recognizer BEFORE waiting so Google ASR binder tears down cleanly before re-creating
        runCatching {
            activeSpeechRecognizer?.cancel()
            activeSpeechRecognizer?.destroy()
            activeSpeechRecognizer = null
        }
        mainHandler.postDelayed(pttRestartRunnable, delayMs.coerceAtLeast(240L))
    }

    private fun startPushToTalkChunkOnMain() {
        if (!isPushToTalkActive || pttStopping || pttUsingMediaRecorder) return
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            isPushToTalkActive = false
            AgentRuntimeState.update { it.copy(isListeningVoice = false) }
            return
        }
        bandManager.stopBandScoMic()

        val recognizer = runCatching {
            activeSpeechRecognizer?.cancel()
            activeSpeechRecognizer?.destroy()
            activeSpeechRecognizer = null
            if (pttPreferOfflineRecognizer &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context.applicationContext) }.getOrDefault(false)
            ) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context.applicationContext)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            }
        }.getOrNull()
        if (recognizer == null) {
            schedulePttRestartOnMain(450L)
            return
        }
        activeSpeechRecognizer = recognizer
        AgentRuntimeState.update { it.copy(isListeningVoice = true) }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                AgentRuntimeState.update { it.copy(isListeningVoice = true) }
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                if (partial.isNotBlank()) {
                    val combined = synchronized(pttLock) {
                        pttCurrentPartial = partial
                        buildCombinedPttTranscriptLocked()
                    }
                    pttPartialCallback?.invoke(combined)
                }
            }

            override fun onResults(results: Bundle?) {
                val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                val combined = synchronized(pttLock) {
                    val chosen = best.ifBlank { pttCurrentPartial.trim() }
                    if (chosen.isNotBlank()) {
                        pttSegments.add(chosen)
                    }
                    pttCurrentPartial = ""
                    buildCombinedPttTranscriptLocked()
                }
                pttPartialCallback?.invoke(combined)
                val flushDef = pttFlushDeferred
                if (pttStopping && flushDef != null && !flushDef.isCompleted) {
                    flushDef.complete(Unit)
                } else if (isPushToTalkActive && !pttStopping) {
                    schedulePttRestartOnMain(260L)
                }
            }

            override fun onError(error: Int) {
                val combined = synchronized(pttLock) {
                    val partial = pttCurrentPartial.trim()
                    if (partial.isNotBlank()) {
                        pttSegments.add(partial)
                        pttCurrentPartial = ""
                    }
                    buildCombinedPttTranscriptLocked()
                }
                if (combined.isNotBlank()) {
                    pttPartialCallback?.invoke(combined)
                }
                val flushDef = pttFlushDeferred
                if (pttStopping && flushDef != null && !flushDef.isCompleted) {
                    flushDef.complete(Unit)
                    return
                }
                if (!isPushToTalkActive || pttStopping) return
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    isPushToTalkActive = false
                    AgentRuntimeState.update { it.copy(isListeningVoice = false) }
                    return
                }
                val delayMs = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 260L
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                    SpeechRecognizer.ERROR_AUDIO -> 450L
                    else -> 340L
                }
                schedulePttRestartOnMain(delayMs)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = buildSpeechRecognizerIntent(
            isWakeWordMode = false,
            languageTag = pttLanguageTag,
            preferOffline = pttPreferOfflineRecognizer,
            isPushToTalkMode = true
        )
        runCatching {
            recognizer.startListening(intent)
        }.onFailure { e ->
            Log.w(TAG, "Push-to-Talk chunk start failed: ${e.message}")
            schedulePttRestartOnMain(380L)
        }
    }

    suspend fun stopAndFlushPushToTalkCapture(): PushToTalkCaptureResult = withContext(Dispatchers.Main) {
        if (!isPushToTalkActive) return@withContext PushToTalkCaptureResult()
        mainHandler.removeCallbacks(pttRestartRunnable)
        mainHandler.removeCallbacks(pttTickerRunnable)

        if (pttUsingMediaRecorder) {
            val elapsedSec = ((System.currentTimeMillis() - pttStartedAtMs) / 1000L).toInt().coerceAtLeast(1)
            val hadEnergy = pttHadVoiceEnergy
            val (file, mime) = releasePttMediaRecorderOnMain(deleteFile = false)
            synchronized(pttLock) {
                pttSegments.clear()
                pttCurrentPartial = ""
                pttPartialCallback = null
                pttFlushDeferred = null
                pttUsingMediaRecorder = false
                pttHadVoiceEnergy = false
                isPushToTalkActive = false
                pttStopping = false
            }
            bandManager.stopBandScoMic()
            AgentRuntimeState.update { it.copy(isListeningVoice = false) }
            val validFile = file?.takeIf { it.exists() && it.length() >= 700L }
            if (validFile == null) {
                runCatching { file?.delete() }
            }
            return@withContext PushToTalkCaptureResult(
                audioFile = validFile,
                mimeType = mime,
                durationSeconds = elapsedSec,
                hadVoiceActivity = hadEnergy
            )
        }

        val flushDef = CompletableDeferred<Unit>()
        synchronized(pttLock) {
            pttStopping = true
            pttFlushDeferred = flushDef
        }
        val rec = activeSpeechRecognizer
        if (rec != null) {
            runCatching { rec.stopListening() }
            withTimeoutOrNull(140L) { flushDef.await() }
        }
        val finalTranscript = synchronized(pttLock) {
            val out = buildCombinedPttTranscriptLocked()
            pttSegments.clear()
            pttCurrentPartial = ""
            pttPartialCallback = null
            pttFlushDeferred = null
            isPushToTalkActive = false
            pttStopping = false
            out
        }
        runCatching {
            activeSpeechRecognizer?.cancel()
            activeSpeechRecognizer?.destroy()
            activeSpeechRecognizer = null
        }
        bandManager.stopBandScoMic()
        AgentRuntimeState.update { it.copy(isListeningVoice = false) }
        PushToTalkCaptureResult(transcript = finalTranscript)
    }

    suspend fun stopAndFlushPushToTalk(): String = stopAndFlushPushToTalkCapture().transcript

    fun cancelPushToTalkImmediately() {
        mainHandler.removeCallbacks(pttRestartRunnable)
        mainHandler.removeCallbacks(pttTickerRunnable)
        val wasUnified = pttUsingUnifiedOfflineEngine
        synchronized(pttLock) {
            pttSegments.clear()
            pttCurrentPartial = ""
            pttPartialCallback = null
            pttFlushDeferred?.complete(Unit)
            pttFlushDeferred = null
            isPushToTalkActive = false
            pttStopping = false
            pttUsingUnifiedOfflineEngine = false
            pttUsingMediaRecorder = false
            pttHadVoiceEnergy = false
        }
        mainHandler.post {
            releasePttMediaRecorderOnMain(deleteFile = true)
            runCatching {
                activeSpeechRecognizer?.cancel()
                activeSpeechRecognizer?.destroy()
                activeSpeechRecognizer = null
            }
            bandManager.stopBandScoMic()
            AgentRuntimeState.update { it.copy(isListeningVoice = false) }
        }
    }

    fun shutdown() {
        cancelPushToTalkImmediately()
        stopHeyMindWakeWordListening()
        runCatching {
            activeSpeechRecognizer?.cancel()
            activeSpeechRecognizer?.destroy()
            activeSpeechRecognizer = null
        }
        bandManager.stopBandScoMic()
        bandAudioEngine.shutdown()
    }

    companion object {
        private const val TAG = "TapMindVoiceCtrl"

        private val heyMindWakePhrases = listOf(
            "hey mind",
            "hey tapmind",
            "hey tap mind",
            "he mind",
            "hi mind",
            "a mind",
            "ae mind",
            "oye mind",
            "ok mind",
            "ok tapmind",
            "hay mind",
            "hey mined",
            "hey maind",
            "हे माइंड",
            "हे माईंड",
            "हे माइन्ड",
            "हेमाइंड",
            "ये माइंड",
            "ए माइंड",
            "अरे माइंड",
            "है माइंड",
            "हाय माइंड",
            "ओके माइंड",
            "हे टैपमाइंड",
            "हे टैप माइंड"
        )

        private val validShortVoiceWords = setOf(
            "hi", "ok", "no", "go", "yes", "hey", "stop", "help", "back", "home", "open", "play", "next",
            "हाँ", "हा", "हां", "नहीं", "ना", "न", "जी", "रुको", "बंद", "सुनो", "बोलो", "ठीक", "हलो", "हेलो"
        )

        private val noiseFillerWords = setOf(
            "uh", "um", "hmm", "hm", "mm", "mmm", "ah", "ahh", "oh", "eh", "shh", "tsk",
            "हम्म", "ह्म", "अह", "आह", "उम"
        )

        /**
         * Filters out background noise blips, single stray characters, punctuation-only transcripts,
         * and non-speech fillers so continuous hands-free Normal Mode only sends valid user speech to AI.
         */
        fun isValidVoiceUtterance(rawTranscript: String?): Boolean {
            val cleaned = rawTranscript.orEmpty()
                .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isBlank()) return false

            val lower = cleaned.lowercase(Locale.ROOT)
            val tokens = lower.split(' ').filter { it.isNotBlank() }
            if (tokens.isEmpty()) return false

            if (tokens.size == 1) {
                val single = tokens.first()
                if (single in noiseFillerWords) return false
                if (single in validShortVoiceWords) return true
                // Reject 1-character accidental noise blips (e.g. "a", "j", "क")
                val letterCount = single.count { it.isLetterOrDigit() }
                return letterCount >= 2
            }

            // Multi-word: reject if EVERY token is just a filler noise word
            if (tokens.all { it in noiseFillerWords }) return false
            val totalLetters = cleaned.count { it.isLetterOrDigit() }
            return totalLetters >= 2
        }

        /**
         * Detects the wakeup words "Hey Remind" / "हे रिमाइंड" / "Hey TapMind" / "Hey Mind"
         * using strict boundary matching.
         */
        fun detectHeyMindWakeWord(rawTranscript: String): HeyMindWakeWordMatch {
            val cleaned = rawTranscript
                .replace(Regex("[,!?.।;:\"]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isBlank()) return HeyMindWakeWordMatch(detected = false)

            val lower = cleaned.lowercase(Locale.ROOT)
            for (phrase in heyMindWakePhrases) {
                val isAsciiPhrase = phrase.all { it.code < 128 }
                val matchResult = if (isAsciiPhrase) {
                    Regex("(?:^|\\s)${Regex.escape(phrase)}(?:\\s|$)").find(lower)
                } else {
                    val idx = lower.indexOf(phrase)
                    if (idx >= 0) {
                        val endExclusive = idx + phrase.length
                        val validStart = idx == 0 || lower[idx - 1].isWhitespace()
                        val validEnd = endExclusive == lower.length || lower[endExclusive].isWhitespace()
                        if (validStart && validEnd) {
                            Regex(Regex.escape(phrase)).find(lower, idx)
                        } else null
                    } else null
                }
                if (matchResult != null) {
                    val afterStart = matchResult.range.last + 1
                    val afterRaw = cleaned.substring(afterStart.coerceAtMost(cleaned.length)).trim()
                    val inlineCmd = afterRaw
                        .removePrefix("-")
                        .removePrefix(":")
                        .trim()
                    return HeyMindWakeWordMatch(
                        detected = true,
                        inlineCommand = inlineCmd
                    )
                }
            }
            return HeyMindWakeWordMatch(detected = false)
        }

        private val romanToDevanagariPhoneticMap = listOf(
            "tapmind" to "टैपमाइंड",
            "chrome" to "क्रोम",
            "youtube" to "यूट्यूब",
            "whatsapp" to "व्हाट्सऐप",
            "instagram" to "इंस्टाग्राम",
            "telegram" to "टेलीग्राम",
            "settings" to "सेटिंग्स",
            "setting" to "सेटिंग",
            "search" to "सर्च",
            "open" to "ओपन",
            "click" to "क्लिक",
            "type" to "टाइप",
            "scroll" to "स्क्रॉल",
            "weather" to "मौसम",
            "temperature" to "तापमान",
            "play store" to "प्ले स्टोर",
            "google" to "गूगल",
            "gmail" to "जीमेल",
            "camera" to "कैमरा",
            "gallery" to "गैलरी",
            "photos" to "फोटोज़",
            "phone" to "फ़ोन",
            "message" to "मैसेज",
            "notification" to "नोटिफिकेशन",
            "otp" to "ओटीपी",
            "browser" to "ब्राउज़र",
            "wifi" to "वाई-फाई",
            "wi-fi" to "वाई-फाई",
            "bluetooth" to "ब्लूटूथ",
            "battery" to "बैटरी",
            "alarm" to "अलार्म",
            "clock" to "क्लॉक",
            "maps" to "मैप्स",
            "facebook" to "फेसबुक",
            "amazon" to "अमेज़न",
            "flipkart" to "फ्लिपकार्ट",
            "step" to "स्टेप",
            "task" to "टास्क",
            "complete" to "पूरा",
            "loading" to "लोडिंग",
            "wait" to "इंतज़ार",
            "permission" to "अनुमति",
            "button" to "बटन",
            "screen" to "स्क्रीन",
            "link" to "लिंक",
            "video" to "वीडियो",
            "audio" to "ऑडियो",
            "file" to "फ़ाइल",
            "document" to "डॉक्यूमेंट",
            "number" to "नंबर",
            "timer" to "टाइमर",
            "notes" to "नोट्स",
            "pdf" to "पीडीएफ",
            "band" to "बैंड",
            "speaker" to "स्पीकर"
        )

        /**
         * Cleans and normalizes spoken text into crystal-clear Devanagari Hindi for the Band TTS engine.
         */
        fun normalizeToClearDevanagariSpeech(rawText: String): String {
            var text = com.example.ui.sanitizeTextForCleanSpeech(rawText)
            if (text.isBlank()) return ""

            for ((eng, dev) in romanToDevanagariPhoneticMap) {
                text = text.replace(Regex("\\b${Regex.escape(eng)}\\b", RegexOption.IGNORE_CASE), dev)
            }
            return text.replace(Regex("\\s+"), " ").trim()
        }
    }
}
