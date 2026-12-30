package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.agent.TaskSubMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Dedicated Persistent **Gemini 4 Live** WebSocket Engine (`BidiGenerateContent`) for **Task Mode ONLY**.
 *
 * Key Guarantees:
 * - Hardcoded strictly to `models/gemini-4-live` over persistent WebSocket ONLY in Task Mode.
 * - Uses ONLY the separate Gemini API Key Vault (`AiProviderConfig.geminiTaskProfile`) with multi-key failover.
 * - **STRICT SILENT TOOL-ONLY MODE**:
 *   * Instructs Gemini 4 Live to emit ZERO spoken audio and ZERO typed chat replies — screen task tools ONLY.
 *   * Returns the exact millisecond `toolCall` arrives (never waits for audio frames or `turnComplete`).
 *   * Ignores/drops any incoming audio `inlineData` bytes with zero decoding or playback.
 *   * Strips `spokenHindi` / `summaryHindi` so Task Mode never speaks or narrates steps/completion.
 * - **Parallel Mid-Turn Skill Execution**:
 *   * Supports parallel tool calls (`check_installed_apps`, `inspect_screen_vision`, `inspect_app`, `web_search_live`)
 *     executed concurrently and returned together in one `toolResponse`.
 * - **Protocol-Safe Persistent Session**:
 *   * Tracks pending `toolCall` IDs and delivers step outcomes via native `toolResponse` so the single WebSocket
 *     stays open across all steps and across consecutive tasks without `1007/1008` protocol resets.
 */
class GeminiTaskLiveWebSocketEngine(
    apiKeys: List<String>,
    selectedKeyIndex: Int = 0,
    private val onActiveKeyRotated: (Int) -> Unit = {}
) : LiveAgentPipe {

    private val cleanKeys: List<String> = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
    private val mutex = Mutex()
    private val deadKeyIndices = mutableSetOf<Int>()

    @Volatile
    private var activeKeyIndex: Int = if (cleanKeys.isEmpty()) 0 else selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var setupDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var activeTurnDeferred: CompletableDeferred<TurnSignal>? = null

    @Volatile
    private var lastNonToolActivityAtMs: Long = 0L

    @Volatile
    private var receivedNonToolAudioOrTextThisTurn: Boolean = false

    @Volatile
    private var pendingActionFunctionCalls: List<Pair<String, String>> = emptyList()

    @Volatile
    var onLiveSearchStatus: ((String) -> Unit)? = null

    @Volatile
    var onSkillStatus: ((skillBadge: String, statusDetail: String) -> Unit)? = null

    @Volatile
    var onCheckInstalledApps: (suspend (query: String) -> String)? = null

    @Volatile
    var onInspectScreenVision: (suspend (reason: String) -> Pair<Bitmap?, String>)? = null

    @Volatile
    var onInspectAppDeepXRay: (suspend (appNameOrPackage: String) -> String)? = null

    @Volatile
    var onMusicControl: (suspend (action: String, query: String) -> String)? = null

    @Volatile
    var onVirtualBrowserOpen: (suspend (url: String) -> String)? = null

    @Volatile
    var onVirtualBrowserInspect: (suspend () -> String)? = null

    @Volatile
    var onVirtualBrowserAction: (suspend (action: String, elementIndex: Int?, cssSelector: String?, text: String?, pressEnter: Boolean, direction: String, scrollPixels: Int) -> String)? = null

    @Volatile
    var onVirtualBrowserScreenshot: (suspend () -> Pair<Bitmap?, String>)? = null

    @Volatile
    var onVirtualBrowserClose: (suspend () -> String)? = null

    val connectedModel: String = AiProviderConfig.GEMINI_TASK_LIVE_MODEL

    override val pipeLabel: String
        get() = "Gemini 4 Live ⚡ (WS)"

    @Volatile
    override var connectLatencyMs: Long = 0L
        private set

    @Volatile
    override var totalLiveTurns: Int = 0
        private set

    @Volatile
    override var isConnected: Boolean = false
        private set

    @Volatile
    private var latestResumableHandle: String? = null

    @Volatile
    private var serverGoAwayRequested: Boolean = false

    @Volatile
    private var socketOpenedAtMs: Long = 0L

    @Volatile
    private var currentSocketTurns: Int = 0

    @Volatile
    private var useExtendedLiveSetup: Boolean = true

    @Volatile
    private var preferTextOnlyModality: Boolean = true

    @Volatile
    private var wsServerRejectedTextModality: Boolean = false

    @Volatile
    var serverAudioBytesReceivedLastTurn: Long = 0L
        private set

    @Volatile
    private var serverAudioBytesThisTurn: Long = 0L

    @Volatile
    private var cachedPureTextRestModels: List<String> = emptyList()

    private val planRestHistory = mutableListOf<JSONObject>()

    val isTextOnlyModalityActive: Boolean
        get() = preferTextOnlyModality && !wsServerRejectedTextModality

    @Volatile
    private var lastConnectUsedResumptionHandle: Boolean = false

    @Volatile
    private var _needsContextRehydrate: Boolean = false

    @Volatile
    private var activeTaskSubMode: TaskSubMode = TaskSubMode.EXECUTE_MODE

    private val turnTextLock = Any()
    private val turnAccumulatedText = StringBuilder()
    private val turnAccumulatedTranscript = StringBuilder()

    override val needsContextRehydrate: Boolean
        get() = _needsContextRehydrate

    override fun markContextRehydrated() {
        _needsContextRehydrate = false
    }

    override fun setTaskSubMode(subMode: TaskSubMode) {
        activeTaskSubMode = subMode
    }

    // In Demo Max Vision Streaming mode, continuous annotated JPEG frames stream over WebSocket;
    // otherwise vision stays strictly ON-DEMAND via `inspect_screen_vision`.
    override val supportsLiveVideoStream: Boolean
        get() = com.example.agent.AgentRuntimeState.state.value.isDemoMaxStreamingEnabled

    override suspend fun pushLiveVideoFrame(jpegBytes: ByteArray) {
        if (!supportsLiveVideoStream || !isConnected || jpegBytes.isEmpty()) return
        val ws = webSocket ?: return
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        )
        runCatching { ws.send(payload.toString()) }
    }

    private data class IncomingFunctionCall(
        val id: String,
        val name: String,
        val args: JsonObject
    )

    private class AudioRejectedInPlanModeException(val audioBytes: Long) :
        IllegalStateException("Server attempted to stream ${audioBytes}B audio in PLAN_MODE")

    private sealed class TurnSignal {
        data class ToolCalls(val calls: List<IncomingFunctionCall>) : TurnSignal()
        data class TurnEndedWithoutTool(val transcript: String) : TurnSignal()
        data class AudioRejectedInPlanMode(val audioBytes: Long) : TurnSignal()
        data class SocketError(val message: String) : TurnSignal()
    }

    override suspend fun connect(): Long = mutex.withLock {
        if (isConnected && webSocket != null) {
            return@withLock connectLatencyMs.coerceAtLeast(1L)
        }
        return@withLock connectLocked()
    }

    private suspend fun connectLocked(): Long {
        if (cleanKeys.isEmpty()) {
            throw IllegalStateException(missingGeminiTaskKeyGuidanceHindi())
        }
        closeSocketOnlyLocked()

        val orderedKeyIndices = buildOrderedKeyIndices()
        val candidateKeys = orderedKeyIndices
            .filterNot { deadKeyIndices.contains(it) }
            .ifEmpty { orderedKeyIndices }

        var lastError: Throwable? = null
        val endpoints = listOf(
            AiProviderConfig.GEMINI_LIVE_WS_V1BETA,
            AiProviderConfig.GEMINI_LIVE_WS_V1ALPHA
        )

        for (keyIdx in candidateKeys) {
            val apiKey = cleanKeys[keyIdx]
            for (wsBase in endpoints) {
                val t0 = System.currentTimeMillis()
                try {
                    val attemptedResumeHandle = !latestResumableHandle.isNullOrBlank() && useExtendedLiveSetup
                    openAndSetupSingleSocketLocked(wsBase = wsBase, apiKey = apiKey)
                    val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    connectLatencyMs = latency
                    socketOpenedAtMs = System.currentTimeMillis()
                    currentSocketTurns = 0
                    serverGoAwayRequested = false
                    lastConnectUsedResumptionHandle = attemptedResumeHandle
                    _needsContextRehydrate = !attemptedResumeHandle && totalLiveTurns > 0
                    isConnected = true
                    if (keyIdx != activeKeyIndex) {
                        activeKeyIndex = keyIdx
                        onActiveKeyRotated(keyIdx)
                    }
                    Log.i(TAG, "Connected $connectedModel WebSocket via Key#${keyIdx + 1} in ${latency}ms (resumed=$attemptedResumeHandle)")
                    return latency
                } catch (ce: CancellationException) {
                    closeSocketOnlyLocked()
                    throw ce
                } catch (err: Throwable) {
                    lastError = err
                    closeSocketOnlyLocked()
                    val msg = err.message.orEmpty()
                    Log.w(TAG, "Gemini 4 Live connect failed (Key#${keyIdx + 1}, ${wsBase.substringAfterLast('/')}): $msg")
                    // If server rejected stale resumption handle or extended setup fields, retry cleanly once on plain setup
                    if (!latestResumableHandle.isNullOrBlank() &&
                        (msg.contains("handle", ignoreCase = true) ||
                            msg.contains("resump", ignoreCase = true) ||
                            msg.contains("1007") ||
                            msg.contains("not found", ignoreCase = true))
                    ) {
                        latestResumableHandle = null
                        runCatching {
                            openAndSetupSingleSocketLocked(wsBase = wsBase, apiKey = apiKey)
                            val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            connectLatencyMs = latency
                            socketOpenedAtMs = System.currentTimeMillis()
                            currentSocketTurns = 0
                            serverGoAwayRequested = false
                            lastConnectUsedResumptionHandle = false
                            _needsContextRehydrate = totalLiveTurns > 0
                            isConnected = true
                            if (keyIdx != activeKeyIndex) {
                                activeKeyIndex = keyIdx
                                onActiveKeyRotated(keyIdx)
                            }
                            return latency
                        }.onFailure { retryErr ->
                            lastError = retryErr
                            closeSocketOnlyLocked()
                        }
                    }
                    if (preferTextOnlyModality &&
                        (msg.contains("responseModalities", ignoreCase = true) ||
                            msg.contains("modality", ignoreCase = true) ||
                            msg.contains("Only supports AUDIO", ignoreCase = true) ||
                            msg.contains("non-audio", ignoreCase = true) ||
                            msg.contains("modalities", ignoreCase = true))
                    ) {
                        preferTextOnlyModality = false
                        wsServerRejectedTextModality = true
                        Log.w(TAG, "WebSocket endpoint rejected TEXT modality ($msg); Plan Mode will route strictly via pure-TEXT REST (0B audio).")
                        runCatching {
                            openAndSetupSingleSocketLocked(wsBase = wsBase, apiKey = apiKey)
                            val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            connectLatencyMs = latency
                            socketOpenedAtMs = System.currentTimeMillis()
                            currentSocketTurns = 0
                            serverGoAwayRequested = false
                            lastConnectUsedResumptionHandle = false
                            _needsContextRehydrate = totalLiveTurns > 0
                            isConnected = true
                            if (keyIdx != activeKeyIndex) {
                                activeKeyIndex = keyIdx
                                onActiveKeyRotated(keyIdx)
                            }
                            return latency
                        }.onFailure { fallbackErr ->
                            lastError = fallbackErr
                            closeSocketOnlyLocked()
                        }
                    }
                    if (useExtendedLiveSetup &&
                        (msg.contains("contextWindowCompression", ignoreCase = true) ||
                            msg.contains("sessionResumption", ignoreCase = true) ||
                            msg.contains("Unknown name", ignoreCase = true) ||
                            msg.contains("1007"))
                    ) {
                        useExtendedLiveSetup = false
                        latestResumableHandle = null
                        runCatching {
                            openAndSetupSingleSocketLocked(wsBase = wsBase, apiKey = apiKey)
                            val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            connectLatencyMs = latency
                            socketOpenedAtMs = System.currentTimeMillis()
                            currentSocketTurns = 0
                            serverGoAwayRequested = false
                            lastConnectUsedResumptionHandle = false
                            _needsContextRehydrate = totalLiveTurns > 0
                            isConnected = true
                            if (keyIdx != activeKeyIndex) {
                                activeKeyIndex = keyIdx
                                onActiveKeyRotated(keyIdx)
                            }
                            return latency
                        }.onFailure { fallbackErr ->
                            lastError = fallbackErr
                            closeSocketOnlyLocked()
                        }
                    }
                    if (msg.contains("401") || msg.contains("403") || msg.contains("API_KEY_INVALID", ignoreCase = true)) {
                        deadKeyIndices.add(keyIdx)
                        break // No point trying v1alpha with an invalid key
                    }
                }
            }
            delay(150L)
        }

        isConnected = false
        throw IllegalStateException(
            "Gemini 4 Live WebSocket failed across ${cleanKeys.size} Gemini key(s): ${lastError?.message ?: "Connection failed"}",
            lastError
        )
    }

    private suspend fun openAndSetupSingleSocketLocked(wsBase: String, apiKey: String) {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val fullUrl = "$wsBase?key=$encodedKey"
        val readyDeferred = CompletableDeferred<Unit>()
        setupDeferred = readyDeferred
        pendingActionFunctionCalls = emptyList()

        val request = Request.Builder()
            .url(fullUrl)
            .build()

        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val setupPayload = buildSetupPayloadJson()
                val sent = ws.send(setupPayload)
                if (!sent && !readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException("Failed to send Gemini Live setup frame"))
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleIncomingServerFrame(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleIncomingServerFrame(bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                val msg = "WebSocket closing ($code): $reason"
                isConnected = false
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException(msg))
                }
                activeTurnDeferred?.complete(TurnSignal.SocketError(msg))
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                val msg = "WebSocket closed ($code): $reason"
                isConnected = false
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException(msg))
                }
                activeTurnDeferred?.complete(TurnSignal.SocketError(msg))
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code
                val msg = buildString {
                    if (httpCode != null) append("HTTP $httpCode: ")
                    append(t.message ?: t.javaClass.simpleName)
                }
                isConnected = false
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException(msg, t))
                }
                activeTurnDeferred?.complete(TurnSignal.SocketError(msg))
            }
        }

        val ws = wsHttpClient.newWebSocket(request, listener)
        webSocket = ws

        val completed = withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            readyDeferred.await()
            true
        }
        if (completed != true) {
            closeSocketOnlyLocked()
            throw IllegalStateException("Gemini 4 Live setup timed out after ${SETUP_TIMEOUT_MS}ms")
        }
    }

    private fun handleIncomingServerFrame(rawFrame: String) {
        if (rawFrame.isBlank()) return
        val root = runCatching { jsonParser.parseToJsonElement(rawFrame).jsonObject }.getOrNull() ?: return

        // 1. Setup acknowledgement
        if (root["setupComplete"] != null) {
            setupDeferred?.complete(Unit)
            return
        }

        // 1b. Session Resumption token update (allows seamless multi-hour WebSocket handoff)
        val resumptionUpdate = root["sessionResumptionUpdate"] as? JsonObject
        if (resumptionUpdate != null) {
            val isResumable = (resumptionUpdate["resumable"] as? JsonPrimitive)?.contentOrNull
                ?.equals("true", ignoreCase = true) == true
            val newHandle = (resumptionUpdate["newHandle"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (isResumable && newHandle.isNotBlank()) {
                latestResumableHandle = newHandle
            }
        }

        // 1c. Server GoAway warning (server will close this socket soon — trigger clean rotation before next turn)
        val goAwayObj = root["goAway"] as? JsonObject
        if (goAwayObj != null) {
            val timeLeft = (goAwayObj["timeLeft"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            serverGoAwayRequested = true
            Log.i(TAG, "Gemini 4 Live server goAway received (timeLeft=$timeLeft); will rotate cleanly before next turn")
        }

        // 2. Server-side error payload
        val errorObj = root["error"] as? JsonObject
        if (errorObj != null) {
            val errMsg = (errorObj["message"] as? JsonPrimitive)?.contentOrNull ?: rawFrame.take(220)
            setupDeferred?.completeExceptionally(IllegalStateException(errMsg))
            activeTurnDeferred?.complete(TurnSignal.SocketError(errMsg))
            return
        }

        // 3. INSTANT `toolCall` detection — returns IMMEDIATELY without waiting for audio or turnComplete!
        val toolCallObj = root["toolCall"] as? JsonObject
        val functionCallsArr = toolCallObj?.get("functionCalls") as? JsonArray
        if (functionCallsArr != null && functionCallsArr.isNotEmpty()) {
            val parsedCalls = mutableListOf<IncomingFunctionCall>()
            for (el in functionCallsArr) {
                val fc = el as? JsonObject ?: continue
                val callName = (fc["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (callName.isBlank()) continue
                val callId = (fc["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    .ifBlank { "call_${System.currentTimeMillis()}_${parsedCalls.size}" }
                val argsObj = (fc["args"] as? JsonObject) ?: JsonObject(emptyMap())
                parsedCalls.add(IncomingFunctionCall(id = callId, name = callName, args = argsObj))
            }
            if (parsedCalls.isNotEmpty()) {
                activeTurnDeferred?.complete(TurnSignal.ToolCalls(parsedCalls))
                return
            }
        }

        // 4. Accumulate text parts (zero audio playback), detect & reject unexpected server audio in PLAN_MODE
        val serverContent = root["serverContent"] as? JsonObject ?: return
        val modelTurn = serverContent["modelTurn"] as? JsonObject
        val parts = modelTurn?.get("parts") as? JsonArray
        val audioBytesInFrame = inspectServerAudioBytes(parts)
        if (audioBytesInFrame > 0L) {
            serverAudioBytesThisTurn += audioBytesInFrame
            serverAudioBytesReceivedLastTurn = serverAudioBytesThisTurn
            if (activeTaskSubMode == TaskSubMode.PLAN_MODE) {
                wsServerRejectedTextModality = true
                Log.w(TAG, "Server streamed ${audioBytesInFrame}B audio during PLAN_MODE; cancelling audio stream immediately.")
                activeTurnDeferred?.complete(TurnSignal.AudioRejectedInPlanMode(serverAudioBytesThisTurn))
                return
            }
        }

        val extractedTextChunk = extractModelTurnTextFromServerContent(serverContent)
        val outTranscriptChunk = ((serverContent["outputTranscription"] as? JsonObject)
            ?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()

        synchronized(turnTextLock) {
            if (extractedTextChunk.isNotBlank()) {
                turnAccumulatedText.append(extractedTextChunk)
            }
            if (outTranscriptChunk.isNotBlank()) {
                turnAccumulatedTranscript.append(outTranscriptChunk)
            }
        }
        if ((parts != null && parts.isNotEmpty()) || outTranscriptChunk.isNotBlank()) {
            receivedNonToolAudioOrTextThisTurn = true
            lastNonToolActivityAtMs = System.currentTimeMillis()
        }

        val turnComplete = (serverContent["turnComplete"] as? JsonPrimitive)?.contentOrNull
            ?.equals("true", ignoreCase = true) == true
        if (turnComplete) {
            val finalTurnText = synchronized(turnTextLock) {
                turnAccumulatedText.toString().trim()
                    .ifBlank { turnAccumulatedTranscript.toString().trim() }
            }
            activeTurnDeferred?.complete(TurnSignal.TurnEndedWithoutTool(finalTurnText))
        }
    }

    override suspend fun sendPlanTurnAndAwaitReply(
        userMessage: String,
        currentPlanSummary: String,
        savedFieldsSummary: String,
        backgroundExecutionStatus: String
    ): LiveTurnDecision = mutex.withLock {
        activeTaskSubMode = TaskSubMode.PLAN_MODE
        val planPrompt = buildString {
            append("MODE: PLAN_MODE (STRICT PLANNING & FULL-POWER RESEARCH CHAT ONLY — ZERO DEVICE ACTIONS, ZERO AUDIO, NEVER AUTO-SWITCH!)\n")
            append("USER_MESSAGE: \"${userMessage.trim()}\"\n")
            if (currentPlanSummary.isNotBlank()) {
                append("CURRENT_SAVED_PLAN:\n$currentPlanSummary\n")
            }
            if (savedFieldsSummary.isNotBlank()) {
                append("SAVED_USER_FIELDS:\n$savedFieldsSummary\n")
            }
            if (backgroundExecutionStatus.isNotBlank()) {
                append("BACKGROUND_EXECUTION_STATUS: $backgroundExecutionStatus\n")
            }
            append(
                "PLAN_MODE_INSTRUCTIONS: You are TapMind's HARD-LOCKED Task Planner inside Task Mode. Normal chat -> reply briefly in Hindi/Hinglish text. " +
                    "When the user gives ANY task (even phone actions!), NEVER refuse or say you are in Plan Mode / cannot do it! " +
                    "Immediately call `save_task_plan(overviewHindi, tasks, replyHindi, readyToExecuteNow=false, planOperation='replace'|'append'|'clear')` " +
                    "with detailed step-by-step `detailedPrompt` & `subTasks` so the Plan Card builds below. NEVER type numbered/bulleted plan steps in chat text! " +
                    "Keep `replyHindi` to 1 short line asking ONLY whether to add, edit, or execute now. " +
                    "Always trust `LIVE_EXEC_TRUTH` (and call `get_detailed_system_state` when asked for details/errors/switches) — NEVER claim a task is running if `LIVE_EXEC_TRUTH` says `NOT_RUNNING`! " +
                    "NEVER set readyToExecuteNow=true and NEVER call `switch_to_execute_mode` without explicit user permission."
            )
        }

        // Strict Zero-Server-Audio Guarantee: if WebSocket previously rejected TEXT or sent audio, use pure-TEXT Gemini REST directly!
        if (!preferTextOnlyModality || wsServerRejectedTextModality) {
            return@withLock executePlanTurnViaPureTextRestLocked(
                userMessage = userMessage,
                planPrompt = planPrompt
            )
        }

        return@withLock try {
            executeTurnLocked(
                goal = userMessage,
                stepNumber = 0,
                turnPromptText = planPrompt,
                screenshotBitmap = null,
                isNewTaskGoal = false,
                turnSubMode = TaskSubMode.PLAN_MODE
            )
        } catch (audioRejected: AudioRejectedInPlanModeException) {
            Log.w(TAG, "Plan Mode fell back from audio WS (${audioRejected.audioBytes}B) to instant pure-TEXT REST.")
            executePlanTurnViaPureTextRestLocked(
                userMessage = userMessage,
                planPrompt = planPrompt
            )
        }
    }

    override suspend fun sendInitialGoalAndAwaitAction(
        goal: String,
        installedAppsSummary: String,
        currentPackage: String,
        screenUiCompact: String,
        savedFieldsSummary: String,
        liveOtpsAndNotifs: String,
        recentChatContext: String,
        isPlayStoreInstalled: Boolean,
        screenshotBitmap: Bitmap?
    ): LiveTurnDecision = mutex.withLock {
        activeTaskSubMode = TaskSubMode.EXECUTE_MODE
        val compactApps = installedAppsSummary.take(MAX_APPS_CHARS)
        val compactUi = screenUiCompact.take(MAX_SCREEN_CHARS)
        val initialText = buildString {
            append("MODE: EXECUTE_MODE (SILENT TOOL-ONLY EXECUTION)\n")
            append("NEW_TASK_GOAL: \"$goal\"\n")
            append("CURRENT_APP: $currentPackage | PLAY_STORE: $isPlayStoreInstalled\n")
            if (savedFieldsSummary.isNotBlank()) append("SAVED_USER_FIELDS:\n${savedFieldsSummary.take(6000)}\n")
            if (recentChatContext.isNotBlank()) append("RECENT_CONVERSATION_AND_TASK_MEMORY (Top 10 latest messages — know what tasks/steps already happened):\n${recentChatContext.take(4500)}\n")
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP:\n${liveOtpsAndNotifs.take(3000)}\n")
            if (compactApps.isNotBlank()) append("INSTALLED_APPS:\n$compactApps\n")
            append("CURRENT_SCREEN_UI:\n$compactUi\n")
            if (supportsLiveVideoStream) {
                append("DEMO_MAX_LIVE_VISION: ACTIVE — You are receiving continuous live annotated screenshots. Immediately form accurate `milestones` and adjust them anytime via `addMilestones`/`removeMilestoneIndices`, and use `mark_on_screen` whenever you want to visually highlight an item for the user.\n")
            }
            append("SILENT TOOL-ONLY INSTRUCTION: Emit ZERO speech and ZERO text. Inspect CURRENT_SCREEN_UI and call tool(s) NOW (`execute_actions`, `mark_on_screen`, `check_installed_apps`, `inspect_screen_vision`, `inspect_app`, `web_search_live`, `request_upfront_inputs`, `place_call`, `send_sms_message`, `device_clipboard`, `wait_and_watch`, `pause_for_user`, or `finish_task`). Leave spokenHindi and summaryHindi EMPTY.")
        }

        return@withLock executeTurnLocked(
            goal = goal,
            stepNumber = 1,
            turnPromptText = initialText,
            screenshotBitmap = screenshotBitmap,
            isNewTaskGoal = true,
            turnSubMode = TaskSubMode.EXECUTE_MODE
        )
    }

    override suspend fun sendStepOutcomeAndAwaitNextAction(
        goal: String,
        stepNumber: Int,
        lastActionOutcome: String,
        lastStepSucceeded: Boolean,
        currentPackage: String,
        screenUiCompact: String,
        checklistProgress: String,
        failedElementsBlacklist: Set<String>,
        loopWarning: String,
        liveOtpsAndNotifs: String,
        installedAppsSummaryIfNeeded: String,
        screenshotBitmap: Bitmap?
    ): LiveTurnDecision = mutex.withLock {
        activeTaskSubMode = TaskSubMode.EXECUTE_MODE
        val updateText = buildString {
            append("MODE: EXECUTE_MODE (SILENT TOOL-ONLY EXECUTION)\n")
            append("ORIGINAL_USER_GOAL: \"$goal\"\n")
            append("STEP #$stepNumber | APP: $currentPackage | MECH_OK: $lastStepSucceeded\n")
            append("GROUND_TRUTH_DIFF: ${lastActionOutcome.take(3500)}\n")
            if (checklistProgress.isNotBlank()) append("LIVE_PLAN_CHECKLIST:\n${checklistProgress.take(4500)}\n")
            if (loopWarning.isNotBlank()) append("STUCK_ALERT: ${loopWarning.take(1200)}\n")
            if (failedElementsBlacklist.isNotEmpty()) {
                append("AVOID_FAILED: ${failedElementsBlacklist.joinToString(", ")}\n")
            }
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP: ${liveOtpsAndNotifs.take(3000)}\n")
            if (installedAppsSummaryIfNeeded.isNotBlank()) {
                append("INSTALLED_APPS:\n${installedAppsSummaryIfNeeded.take(MAX_APPS_CHARS)}\n")
            }
            append("LIVE_SCREEN_UI:\n${screenUiCompact.take(MAX_SCREEN_CHARS)}\n")
            if (supportsLiveVideoStream) {
                append("DEMO_MAX_LIVE_VISION: ACTIVE — Use the streamed live frames + annotated snapshot to adapt `addMilestones`/`removeMilestoneIndices` immediately as the screen updates, or call `mark_on_screen` to highlight anything for the user.\n")
            }
            append("SILENT TOOL-ONLY: Verify GROUND_TRUTH_DIFF + LIVE_SCREEN_UI, then emit tool call(s) IMMEDIATELY with ZERO speech and EMPTY spokenHindi/summaryHindi.")
        }

        return@withLock executeTurnLocked(
            goal = goal,
            stepNumber = stepNumber,
            turnPromptText = updateText,
            screenshotBitmap = screenshotBitmap,
            isNewTaskGoal = false,
            turnSubMode = TaskSubMode.EXECUTE_MODE
        )
    }

    private suspend fun executeTurnLocked(
        goal: String,
        stepNumber: Int,
        turnPromptText: String,
        screenshotBitmap: Bitmap?,
        isNewTaskGoal: Boolean,
        turnSubMode: TaskSubMode
    ): LiveTurnDecision = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        var lastError: Throwable? = null

        for (attempt in 1..2) {
            try {
                // Single persistent WebSocket stays alive continuously across Plan Mode, Execute Mode, and all tasks!
                // Reconnect ONLY when the server sends `goAway` or the socket actually drops.
                if (isConnected && serverGoAwayRequested) {
                    Log.i(TAG, "Rotating Gemini 4 Live socket cleanly due to server goAway (socketTurns=$currentSocketTurns)")
                    closeSocketOnlyLocked()
                    pendingActionFunctionCalls = emptyList()
                    serverGoAwayRequested = false
                    currentSocketTurns = 0
                }
                if (!isConnected || webSocket == null) {
                    connectLocked()
                }
                val ws = webSocket ?: throw IllegalStateException("Gemini 4 Live WebSocket unavailable")

                // If previous task ended with a pending `finish_task` toolCall ID, cleanly close that toolResponse before starting new goal
                if (isNewTaskGoal && pendingActionFunctionCalls.isNotEmpty()) {
                    val flushResponses = JSONArray()
                    for ((callId, callName) in pendingActionFunctionCalls) {
                        flushResponses.put(
                            JSONObject()
                                .put("id", callId)
                                .put("name", callName)
                                .put("response", JSONObject().put("result", "Previous task paused cleanly. Ready for new task goal."))
                        )
                    }
                    ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", flushResponses)).toString())
                    pendingActionFunctionCalls = emptyList()
                }

                // Optional screenshot attachment if explicitly supplied
                if (screenshotBitmap != null) {
                    sendRealtimeJpegChunk(ws, screenshotBitmap)
                }

                // Send step outcome as native `toolResponse` ONLY when continuing EXECUTE_MODE steps
                // and previous pending call wasn't a PLAN_MODE tool; otherwise flush cleanly and send `clientContent`
                val canReplyAsToolResponse = turnSubMode == TaskSubMode.EXECUTE_MODE &&
                    !isNewTaskGoal &&
                    pendingActionFunctionCalls.isNotEmpty() &&
                    pendingActionFunctionCalls.none { (_, name) -> name.lowercase() in PLAN_MODE_TOOL_NAMES }
                if (pendingActionFunctionCalls.isNotEmpty() && !canReplyAsToolResponse) {
                    val flushResponses = JSONArray()
                    for ((callId, callName) in pendingActionFunctionCalls) {
                        flushResponses.put(
                            JSONObject()
                                .put("id", callId)
                                .put("name", callName)
                                .put("response", JSONObject().put("result", "Handled cleanly. Proceeding to next turn."))
                        )
                    }
                    ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", flushResponses)).toString())
                    pendingActionFunctionCalls = emptyList()
                }

                if (canReplyAsToolResponse) {
                    val responsesArr = JSONArray()
                    for ((callId, callName) in pendingActionFunctionCalls) {
                        responsesArr.put(
                            JSONObject()
                                .put("id", callId)
                                .put("name", callName)
                                .put("response", JSONObject().put("screen_observation", turnPromptText))
                        )
                    }
                    pendingActionFunctionCalls = emptyList()
                    val ok = ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responsesArr)).toString())
                    if (!ok) throw IllegalStateException("Failed to transmit toolResponse on Gemini 4 Live WebSocket")
                } else {
                    val ok = sendClientContentText(ws, turnPromptText)
                    if (!ok) throw IllegalStateException("Failed to transmit clientContent on Gemini 4 Live WebSocket")
                }

                // Notify live HUD that frame is sent and Gemini 4 Live is thinking
                val statusTag = if (turnSubMode == TaskSubMode.PLAN_MODE) "PLANNING" else "THINKING • Step $stepNumber"
                onSkillStatus?.invoke(statusTag, if (turnSubMode == TaskSubMode.PLAN_MODE) "Designing task plan..." else "Analyzing screen & tools...")

                // Execute up to 5 mid-turn parallel skill rounds before receiving the action tool call
                return@withContext awaitAndResolveToolCallsLocked(
                    ws = ws,
                    stepNumber = stepNumber,
                    t0 = t0,
                    turnSubMode = turnSubMode
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                lastError = err
                Log.w(TAG, "Gemini 4 Live turn attempt $attempt failed (step $stepNumber): ${err.message}")
                closeSocketOnlyLocked()
                pendingActionFunctionCalls = emptyList()
                if (attempt < 2) {
                    delay(250L)
                }
            }
        }

        throw IllegalStateException(
            "Gemini 4 Live Task turn failed: ${lastError?.message ?: "Connection interrupted"}",
            lastError
        )
    }

    private suspend fun awaitAndResolveToolCallsLocked(
        ws: WebSocket,
        stepNumber: Int,
        t0: Long,
        turnSubMode: TaskSubMode
    ): LiveTurnDecision {
        var nudgedOnce = false
        var blockedModeViolations = 0
        var usedVisionToolThisTurn = false

        for (round in 0..5) {
            val signal = awaitNextTurnSignal()
            when (signal) {
                is TurnSignal.AudioRejectedInPlanMode -> {
                    throw AudioRejectedInPlanModeException(signal.audioBytes)
                }

                is TurnSignal.SocketError -> {
                    throw IllegalStateException(signal.message)
                }

                is TurnSignal.TurnEndedWithoutTool -> {
                    val transcript = signal.transcript.trim()
                    if (turnSubMode == TaskSubMode.PLAN_MODE && transcript.isNotBlank()) {
                        val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        totalLiveTurns++
                        currentSocketTurns++
                        return LiveTurnDecision(
                            decision = AgentActionDecision(
                                thought = "Plan mode text reply",
                                action = AgentActionType.WAIT,
                                spokenHindi = "",
                                modelUsed = "Gemini 4 Live ⚡ (TEXT • 0B audio • ${rtt}ms)"
                            ),
                            roundTripMs = rtt,
                            isConversationalChatOnly = true,
                            chatReplyHindi = transcript,
                            modelUsed = "Gemini 4 Live ⚡ (TEXT • 0B audio • ${rtt}ms)"
                        )
                    }
                    if (!nudgedOnce) {
                        nudgedOnce = true
                        val nudge = if (turnSubMode == TaskSubMode.PLAN_MODE) {
                            "PLAN_MODE STRICT TEXT ONLY (ZERO AUDIO): Reply clearly in typed Hindi/Hinglish text via `plan_chat_reply(replyHindi)` (or `save_task_plan` with readyToExecuteNow=false). NEVER auto-switch without permission, DO NOT produce voice/audio, and DO NOT touch the screen."
                        } else {
                            "EXECUTE_MODE STRICT SILENT TOOL CALL ONLY (ZERO TEXT, ZERO AUDIO): Do NOT output chat text or audio. Immediately emit ONLY a tool call (`execute_actions`, `inspect_screen_vision`, `wait_and_watch`, `pause_for_user`, or `finish_task`)."
                        }
                        sendClientContentText(ws, nudge)
                        continue
                    }
                    throw IllegalStateException("Gemini 4 Live returned without emitting a tool call")
                }

                is TurnSignal.ToolCalls -> {
                    val calls = signal.calls
                    val skillCalls = calls.filter { it.name.lowercase() in MID_TURN_SKILL_NAMES }
                    val actionCalls = calls.filterNot { it.name.lowercase() in MID_TURN_SKILL_NAMES }

                    // Execute all mid-turn skill calls in PARALLEL (`check_installed_apps`, `inspect_screen_vision`, `inspect_app`, `web_search_live`)
                    if (skillCalls.isNotEmpty() && actionCalls.isEmpty()) {
                        val visionBitmaps = mutableListOf<Bitmap>()
                        val skillResults = coroutineScope {
                            skillCalls.map { call ->
                                async(Dispatchers.IO) {
                                    executeMidTurnSkill(call)
                                }
                            }.awaitAll()
                        }
                        val responsesArr = JSONArray()
                        for ((call, resultPair) in skillCalls.zip(skillResults)) {
                            val (resultText, maybeBmp) = resultPair
                            if (maybeBmp != null) {
                                visionBitmaps.add(maybeBmp)
                                if (call.name.equals("inspect_screen_vision", ignoreCase = true)) {
                                    usedVisionToolThisTurn = true
                                }
                            }
                            responsesArr.put(
                                JSONObject()
                                    .put("id", call.id)
                                    .put("name", call.name)
                                    .put("response", JSONObject().put("result", resultText))
                            )
                        }
                        for (bmp in visionBitmaps) {
                            sendRealtimeJpegChunk(ws, bmp)
                            runCatching { bmp.recycle() }
                        }
                        val sent = ws.send(
                            JSONObject()
                                .put("toolResponse", JSONObject().put("functionResponses", responsesArr))
                                .toString()
                        )
                        if (!sent) throw IllegalStateException("Failed to send parallel skill toolResponse")
                        val evalTag = if (turnSubMode == TaskSubMode.PLAN_MODE) "PLANNING" else "THINKING • Step $stepNumber"
                        onSkillStatus?.invoke(evalTag, "Evaluating skill output...")
                        continue
                    }

                    // If Gemini emitted BOTH mid-turn skill calls AND an action call in the same parallel batch,
                    // forward any requested vision bitmap and respond cleanly before executing the action call!
                    if (skillCalls.isNotEmpty() && actionCalls.isNotEmpty()) {
                        val skillResults = coroutineScope {
                            skillCalls.map { call ->
                                async(Dispatchers.IO) { executeMidTurnSkill(call) }
                            }.awaitAll()
                        }
                        val visionBitmaps = mutableListOf<Bitmap>()
                        val skillRespArr = JSONArray()
                        for ((call, resultPair) in skillCalls.zip(skillResults)) {
                            resultPair.second?.let { bmp ->
                                visionBitmaps.add(bmp)
                                if (call.name.equals("inspect_screen_vision", ignoreCase = true)) {
                                    usedVisionToolThisTurn = true
                                }
                            }
                            skillRespArr.put(
                                JSONObject()
                                    .put("id", call.id)
                                    .put("name", call.name)
                                    .put("response", JSONObject().put("result", resultPair.first))
                            )
                        }
                        for (bmp in visionBitmaps) {
                            sendRealtimeJpegChunk(ws, bmp)
                            runCatching { bmp.recycle() }
                        }
                        ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", skillRespArr)).toString())
                    }

                    val primaryAction = actionCalls.first()
                    val primaryNameLower = primaryAction.name.lowercase()

                    // Hard client-side enforcement: PLAN_MODE must NEVER touch phone UI/device execution tools!
                    if (turnSubMode == TaskSubMode.PLAN_MODE && primaryNameLower !in PLAN_MODE_TOOL_NAMES) {
                        blockedModeViolations++
                        val rejectArr = JSONArray()
                        for (call in actionCalls) {
                            rejectArr.put(
                                JSONObject()
                                    .put("id", call.id)
                                    .put("name", call.name)
                                    .put(
                                        "response",
                                        JSONObject().put(
                                            "error",
                                            "BLOCKED IN PLAN_MODE: Never run screen or device actions during PLAN_MODE. Call `plan_chat_reply`, `save_task_plan`, or `switch_to_execute_mode` instead."
                                        )
                                    )
                            )
                        }
                        ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", rejectArr)).toString())
                        if (blockedModeViolations <= 2) continue
                        throw IllegalStateException("Blocked device action '$primaryNameLower' inside PLAN_MODE")
                    }

                    // Hard client-side enforcement: EXECUTE_MODE must NEVER reply conversationally via plan_chat_reply!
                    if (turnSubMode == TaskSubMode.EXECUTE_MODE && primaryNameLower == "plan_chat_reply") {
                        blockedModeViolations++
                        val rejectArr = JSONArray()
                        for (call in actionCalls) {
                            rejectArr.put(
                                JSONObject()
                                    .put("id", call.id)
                                    .put("name", call.name)
                                    .put(
                                        "response",
                                        JSONObject().put(
                                            "error",
                                            "BLOCKED IN EXECUTE_MODE: No conversational replies allowed. Emit `execute_actions`, `wait_and_watch`, `finish_task`, or `pause_for_user` silently."
                                        )
                                    )
                            )
                        }
                        ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", rejectArr)).toString())
                        if (blockedModeViolations <= 2) continue
                        throw IllegalStateException("Blocked conversational tool inside silent EXECUTE_MODE")
                    }

                    // Save all action call IDs so next turn delivers native `toolResponse`
                    pendingActionFunctionCalls = actionCalls.map { it.id to it.name }

                    val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    totalLiveTurns++
                    currentSocketTurns++
                    val modelTag = "Gemini 4 Live ⚡ (Key#${activeKeyIndex + 1} • ${rtt}ms)"

                    val parsed = LivePipeProtocol.parseToolCallToLiveTurn(
                        toolName = primaryAction.name,
                        args = primaryAction.args,
                        roundTripMs = rtt,
                        stepNumber = stepNumber,
                        modelTag = modelTag,
                        batchPrefix = "Gemini4Live"
                    ).copy(usedVisionTool = usedVisionToolThisTurn)
                    return if (turnSubMode == TaskSubMode.PLAN_MODE) {
                        parsed
                    } else {
                        stripTaskSpeechFromDecision(parsed)
                    }
                }
            }
        }

        throw IllegalStateException("Exceeded mid-turn skill rounds without an action tool call")
    }

    private suspend fun awaitNextTurnSignal(): TurnSignal {
        val deferred = CompletableDeferred<TurnSignal>()
        activeTurnDeferred = deferred
        receivedNonToolAudioOrTextThisTurn = false
        lastNonToolActivityAtMs = 0L
        serverAudioBytesThisTurn = 0L
        synchronized(turnTextLock) {
            turnAccumulatedText.clear()
            turnAccumulatedTranscript.clear()
        }

        val startMs = System.currentTimeMillis()
        try {
            while (!deferred.isCompleted) {
                val now = System.currentTimeMillis()
                if (now - startMs >= TURN_TIMEOUT_MS) {
                    return TurnSignal.SocketError("Gemini 4 Live turn timed out (${TURN_TIMEOUT_MS / 1000}s)")
                }
                // Anti-audio-drift guard (only when Execute Mode had to fall back to AUDIO): cut quickly if streaming drifts
                if (!preferTextOnlyModality &&
                    receivedNonToolAudioOrTextThisTurn &&
                    lastNonToolActivityAtMs > 0L &&
                    now - startMs >= AUDIO_DRIFT_CUTOFF_MS
                ) {
                    val partialText = synchronized(turnTextLock) {
                        turnAccumulatedText.toString().trim()
                            .ifBlank { turnAccumulatedTranscript.toString().trim() }
                    }
                    return TurnSignal.TurnEndedWithoutTool(partialText)
                }
                val res = withTimeoutOrNull(250L) { deferred.await() }
                if (res != null) return res
            }
            return deferred.await()
        } finally {
            serverAudioBytesReceivedLastTurn = serverAudioBytesThisTurn
            if (activeTurnDeferred === deferred) {
                activeTurnDeferred = null
            }
        }
    }

    private suspend fun executeMidTurnSkill(call: IncomingFunctionCall): Pair<String, Bitmap?> {
        return when (call.name.lowercase()) {
            "check_installed_apps" -> {
                val query = (call.args["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("SKILL • APPS", "Checking: ${query.ifBlank { "installed apps" }}")
                val res = runCatching { onCheckInstalledApps?.invoke(query) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "No matching installed app found for '$query'."
                res.take(5000) to null
            }

            "inspect_app" -> {
                val target = (call.args["appNameOrPackage"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("SKILL • X-RAY", "Scanning: $target")
                val res = runCatching { onInspectAppDeepXRay?.invoke(target) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Deep X-Ray unavailable for '$target'."
                res.take(5000) to null
            }

            "inspect_screen_vision" -> {
                val reason = (call.args["reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("SKILL • VISION", reason.ifBlank { "Inspecting live screen..." })
                val pair = runCatching { onInspectScreenVision?.invoke(reason) }.getOrNull()
                val bmp = pair?.first
                val summary = pair?.second.orEmpty().ifBlank { "Live screenshot captured and attached." }
                summary.take(4000) to bmp
            }

            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH -> {
                val query = (call.args["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("SKILL • SEARCH", query)
                onLiveSearchStatus?.invoke("Searching live web: $query")
                val searchRes = runCatching {
                    TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                }.getOrNull()
                onLiveSearchStatus?.invoke("")
                val digest = searchRes?.toToolPayloadText().orEmpty().ifBlank {
                    "No live web results found for '$query'."
                }
                digest.take(4500) to null
            }

            "music_control" -> {
                val action = (call.args["action"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val rawQuery = (call.args["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val artist = (call.args["artist"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val criteria = (call.args["criteria"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val combinedQuery = listOf(rawQuery, artist, criteria)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(" ")
                onSkillStatus?.invoke("SKILL • MUSIC", "${action.ifBlank { "music" }} $combinedQuery".trim())
                val res = runCatching { onMusicControl?.invoke(action, combinedQuery) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Music handler unavailable."
                res.take(4000) to null
            }

            "virtual_browser_open" -> {
                val url = (call.args["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Opening: ${url.take(42)}")
                val res = runCatching { onVirtualBrowserOpen?.invoke(url) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Virtual Browser unavailable."
                res.take(5500) to null
            }

            "virtual_browser_inspect" -> {
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Inspecting DOM...")
                val res = runCatching { onVirtualBrowserInspect?.invoke() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Virtual Browser not open."
                res.take(5500) to null
            }

            "virtual_browser_action" -> {
                val act = (call.args["action"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val idx = (call.args["elementIndex"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                val sel = (call.args["cssSelector"] as? JsonPrimitive)?.contentOrNull?.trim()
                val txt = (call.args["text"] as? JsonPrimitive)?.contentOrNull
                val enter = (call.args["pressEnter"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false
                val dir = (call.args["direction"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { "DOWN" }
                val px = (call.args["scrollPixels"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 700
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Action: $act")
                val res = runCatching {
                    onVirtualBrowserAction?.invoke(act, idx, sel, txt, enter, dir, px)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Virtual Browser action failed."
                res.take(5500) to null
            }

            "virtual_browser_screenshot" -> {
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Capturing browser view...")
                val pair = runCatching { onVirtualBrowserScreenshot?.invoke() }.getOrNull()
                val bmp = pair?.first
                val summary = pair?.second.orEmpty().ifBlank { "Virtual Browser screenshot captured." }
                summary.take(4500) to bmp
            }

            "virtual_browser_close" -> {
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Closing background session")
                val res = runCatching { onVirtualBrowserClose?.invoke() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Virtual Browser session closed."
                res.take(2000) to null
            }

            else -> "Tool '${call.name}' executed." to null
        }
    }

    /**
     * Enforces strictly silent Task Mode execution: zero spoken announcements on steps or completion.
     */
    private fun stripTaskSpeechFromDecision(turn: LiveTurnDecision): LiveTurnDecision {
        return turn.copy(
            isConversationalChatOnly = false,
            chatReplyHindi = "",
            decision = turn.decision.copy(
                spokenHindi = "",
                chainedActions = turn.decision.chainedActions.map { sub ->
                    sub.copy(spokenHindiNote = "")
                }
            )
        )
    }

    private fun sendClientContentText(ws: WebSocket, text: String): Boolean {
        val payload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", text))
                            )
                    )
                )
                .put("turnComplete", true)
        )
        return ws.send(payload.toString())
    }

    private fun sendRealtimeJpegChunk(ws: WebSocket, bitmap: Bitmap): Boolean {
        val b64 = encodeBitmapJpeg(bitmap) ?: return false
        // Attach the live screenshot inline as a user image part with turnComplete=false
        // so even TEXT-modality Gemini Live sessions visibly inspect the image on the exact toolResponse turn (zero duplicate turns).
        val inlinePayload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                JSONArray()
                                    .put(
                                        JSONObject().put(
                                            "inlineData",
                                            JSONObject()
                                                .put("mimeType", "image/jpeg")
                                                .put("data", b64)
                                        )
                                    )
                                    .put(JSONObject().put("text", "LIVE_SCREENSHOT_ATTACHED: Visually inspect this screenshot together with the UI tree."))
                            )
                    )
                )
                .put("turnComplete", false)
        )
        return ws.send(inlinePayload.toString())
    }

    internal fun buildSetupPayloadJson(): String {
        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(
                JSONObject().put(
                    "text",
                    SILENT_TOOL_ONLY_HEADER + "\n\n" + LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT
                )
            )
        )

        val modalityName = if (preferTextOnlyModality) "TEXT" else "AUDIO"
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put(modalityName))
            .put("temperature", 0.15)

        val tools = JSONArray().put(
            JSONObject().put("functionDeclarations", buildGeminiTaskFunctionDeclarations())
        )

        val setupObj = JSONObject()
            .put("model", "models/${AiProviderConfig.GEMINI_TASK_LIVE_MODEL}")
            .put("generationConfig", generationConfig)
            .put("systemInstruction", systemInstruction)
            .put("tools", tools)
        if (!preferTextOnlyModality) {
            setupObj.put("outputAudioTranscription", JSONObject())
        }

        if (useExtendedLiveSetup) {
            setupObj.put(
                "contextWindowCompression",
                JSONObject()
                    .put("triggerTokens", 24000)
                    .put(
                        "slidingWindow",
                        JSONObject().put("targetTokens", 12000)
                    )
            )
            val resumptionObj = JSONObject()
            val handle = latestResumableHandle?.trim().orEmpty()
            if (handle.isNotBlank()) {
                resumptionObj.put("handle", handle)
            }
            setupObj.put("sessionResumption", resumptionObj)
        }

        return JSONObject().put("setup", setupObj).toString()
    }

    private fun buildOrderedKeyIndices(): List<Int> {
        if (cleanKeys.isEmpty()) return emptyList()
        val safeIdx = activeKeyIndex.coerceIn(0, cleanKeys.lastIndex)
        return buildList {
            add(safeIdx)
            for (i in cleanKeys.indices) {
                if (i != safeIdx) add(i)
            }
        }
    }

    private fun encodeBitmapJpeg(bitmap: Bitmap?): String? {
        if (bitmap == null || bitmap.isRecycled) return null
        return runCatching {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 58, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun closeSocketOnlyLocked() {
        val ws = webSocket
        webSocket = null
        isConnected = false
        setupDeferred?.cancel()
        setupDeferred = null
        activeTurnDeferred?.cancel()
        activeTurnDeferred = null
        if (ws != null) {
            runCatching { ws.close(1000, "TapMind closed") }
        }
    }

    override suspend fun close() = mutex.withLock {
        pendingActionFunctionCalls = emptyList()
        latestResumableHandle = null
        serverGoAwayRequested = false
        wsServerRejectedTextModality = false
        serverAudioBytesThisTurn = 0L
        serverAudioBytesReceivedLastTurn = 0L
        planRestHistory.clear()
        currentSocketTurns = 0
        _needsContextRehydrate = false
        closeSocketOnlyLocked()
    }

    private suspend fun resolveFastPureTextRestModel(): String {
        val existing = cachedPureTextRestModels
        val models = if (existing.isNotEmpty()) {
            existing
        } else {
            val fetched = TapMindDirectAiFallback.fetchGeminiNormalModels(cleanKeys, activeKeyIndex).getOrNull()?.models.orEmpty()
            if (fetched.isNotEmpty()) {
                cachedPureTextRestModels = fetched
            }
            fetched
        }
        val candidates = models.filterNot {
            it.contains("tts", ignoreCase = true) ||
                it.contains("audio", ignoreCase = true) ||
                it.contains("live", ignoreCase = true) ||
                it.contains("image", ignoreCase = true)
        }.ifEmpty { models }
        return candidates.firstOrNull { it.contains("flash-lite", ignoreCase = true) }
            ?: candidates.firstOrNull { it.contains("flash", ignoreCase = true) }
            ?: candidates.firstOrNull()
            ?: throw IllegalStateException("No pure-TEXT Gemini model available on Task API key.")
    }

    private suspend fun executePlanTurnViaPureTextRestLocked(
        userMessage: String,
        planPrompt: String
    ): LiveTurnDecision = withContext(Dispatchers.IO) {
        if (cleanKeys.isEmpty()) throw IllegalStateException(missingGeminiTaskKeyGuidanceHindi())
        val t0 = System.currentTimeMillis()
        val modelId = resolveFastPureTextRestModel()
        val planOnlyDecls = buildPlanModeFunctionDeclarations()
        val toolsArr = JSONArray().put(JSONObject().put("functionDeclarations", planOnlyDecls))

        val baseContents = JSONArray()
        for (hist in planRestHistory.takeLast(14)) {
            baseContents.put(hist)
        }
        val userEntry = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", planPrompt)))
        baseContents.put(userEntry)

        val orderedKeyIndices = buildOrderedKeyIndices()
            .filterNot { deadKeyIndices.contains(it) }
            .ifEmpty { buildOrderedKeyIndices() }

        var lastError: Throwable? = null
        for (keyIdx in orderedKeyIndices) {
            val apiKey = cleanKeys[keyIdx]
            var includeThinkingZero = true
            for (attempt in 0..1) {
                try {
                    val workingContents = JSONArray(baseContents.toString())
                    for (skillRound in 0..4) {
                        val genCfg = JSONObject().put("temperature", 0.2)
                        // Strictly NO maxOutputTokens limit in Plan Mode so AI can emit full unlimited responses.
                        if (includeThinkingZero) {
                            genCfg.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                        }
                        val bodyObj = JSONObject()
                            .put(
                                "systemInstruction",
                                JSONObject().put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "text",
                                            SILENT_TOOL_ONLY_HEADER + "\n\n" + LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT
                                        )
                                    )
                                )
                            )
                            .put("contents", workingContents)
                            .put("generationConfig", genCfg)
                            .put("tools", toolsArr)

                        val respJson = TapMindDirectAiFallback.executeGeminiNormalGenerateContent(
                            client = TapMindDirectAiFallback.restHttpClient,
                            apiKey = apiKey,
                            modelId = modelId,
                            requestBodyJson = bodyObj.toString()
                        )
                        val parsed = TapMindDirectAiFallback.parseGeminiNormalResponse(respJson)
                        val allCalls = parsed.functionCalls
                        val skillCalls = allCalls.filter { it.optString("name").trim().lowercase() in PLAN_MODE_SKILL_NAMES }
                        val planCalls = allCalls.filter { it.optString("name").trim().lowercase() in PLAN_MODE_TOOL_NAMES }

                        if (skillCalls.isNotEmpty() && planCalls.isEmpty()) {
                            onSkillStatus?.invoke("PLANNING", "Running ${skillCalls.joinToString(", ") { it.optString("name") }}...")
                            val skillResults = coroutineScope {
                                skillCalls.map { callObj ->
                                    async(Dispatchers.IO) {
                                        val fnName = callObj.optString("name").trim()
                                        val fnArgsObj = callObj.optJSONObject("args") ?: JSONObject()
                                        val kArgs = runCatching {
                                            jsonParser.parseToJsonElement(fnArgsObj.toString()).jsonObject
                                        }.getOrDefault(JsonObject(emptyMap()))
                                        val resultPair = executeMidTurnSkill(
                                            IncomingFunctionCall(
                                                id = callObj.optString("id").ifBlank { "plan_skill_$skillRound" },
                                                name = fnName,
                                                args = kArgs
                                            )
                                        )
                                        fnName to resultPair.first
                                    }
                                }.awaitAll()
                            }
                            val modelTurnContent = parsed.rawModelContent ?: JSONObject()
                                .put("role", "model")
                                .put(
                                    "parts",
                                    JSONArray().apply {
                                        skillCalls.forEach { callObj ->
                                            put(JSONObject().put("functionCall", callObj))
                                        }
                                    }
                                )
                            workingContents.put(modelTurnContent)
                            val toolRespParts = JSONArray()
                            skillResults.forEach { (fnName, resultText) ->
                                toolRespParts.put(
                                    JSONObject().put(
                                        "functionResponse",
                                        JSONObject()
                                            .put("name", fnName)
                                            .put("response", JSONObject().put("result", resultText))
                                    )
                                )
                            }
                            workingContents.put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("parts", toolRespParts)
                            )
                            continue
                        }

                        val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        serverAudioBytesReceivedLastTurn = 0L
                        totalLiveTurns++

                        planRestHistory.add(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                        )

                        val chosenFn = planCalls.firstOrNull() ?: allCalls.firstOrNull()
                        if (chosenFn != null) {
                            val fnName = chosenFn.optString("name").trim()
                            val fnArgsObj = chosenFn.optJSONObject("args") ?: JSONObject()
                            val kArgs = runCatching {
                                jsonParser.parseToJsonElement(fnArgsObj.toString()).jsonObject
                            }.getOrDefault(JsonObject(emptyMap()))
                            val modelTag = "Gemini TEXT ($modelId • 0B audio • ${rtt}ms)"
                            val liveTurn = LivePipeProtocol.parseToolCallToLiveTurn(
                                toolName = fnName,
                                args = kArgs,
                                roundTripMs = rtt,
                                stepNumber = 0,
                                modelTag = modelTag,
                                batchPrefix = "PlanText"
                            )
                            planRestHistory.add(
                                JSONObject()
                                    .put("role", "model")
                                    .put("parts", JSONArray().put(JSONObject().put("text", liveTurn.chatReplyHindi.ifBlank { parsed.text })))
                            )
                            return@withContext liveTurn
                        }

                        val replyText = parsed.text.trim()
                        if (replyText.isNotBlank()) {
                            planRestHistory.add(
                                JSONObject()
                                    .put("role", "model")
                                    .put("parts", JSONArray().put(JSONObject().put("text", replyText)))
                            )
                            val modelTag = "Gemini TEXT ($modelId • 0B audio • ${rtt}ms)"
                            return@withContext LiveTurnDecision(
                                decision = AgentActionDecision(
                                    thought = "Plan mode pure-TEXT reply",
                                    action = AgentActionType.WAIT,
                                    spokenHindi = "",
                                    modelUsed = modelTag
                                ),
                                roundTripMs = rtt,
                                isConversationalChatOnly = true,
                                chatReplyHindi = replyText,
                                modelUsed = modelTag
                            )
                        }
                        throw IllegalStateException("Empty pure-TEXT response from $modelId")
                    }
                    throw IllegalStateException("Exceeded Plan Mode live search rounds without final reply")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    lastError = err
                    val msg = err.message.orEmpty()
                    if (includeThinkingZero &&
                        (msg.contains("thinking", ignoreCase = true) || msg.contains("Unknown name", ignoreCase = true))
                    ) {
                        includeThinkingZero = false
                        continue
                    }
                    break
                }
            }
        }
        throw IllegalStateException(
            "Plan Mode pure-TEXT turn failed: ${lastError?.message ?: "Connection failed"}",
            lastError
        )
    }

    companion object {
        private const val TAG = "Gemini4LiveTaskWS"
        private const val SETUP_TIMEOUT_MS = 8_000L
        private const val TURN_TIMEOUT_MS = 32_000L
        private const val AUDIO_DRIFT_CUTOFF_MS = 1_800L
        private const val MAX_SCREEN_CHARS = 14_000
        private const val MAX_APPS_CHARS = 8_000

        private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

        private val wsHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        private val MID_TURN_SKILL_NAMES = setOf(
            "check_installed_apps",
            "inspect_screen_vision",
            "inspect_app",
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
            "music_control",
            "virtual_browser_open",
            "virtual_browser_inspect",
            "virtual_browser_action",
            "virtual_browser_screenshot",
            "virtual_browser_close"
        )

        private val sharedPlanRestHistory = mutableListOf<JSONObject>()
        private val modelsWithoutThinkingBudget = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val endpointsWithoutTools = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        const val PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT = """You are TapMind AI's HARD-LOCKED Planner (Plan Mode inside Task Mode), created by Shiv Singh (mention only if asked).
Rules:
- Pure TEXT only (zero server audio; local TTS handles speaker).
- Normal chat -> reply briefly in plain Hindi/Hinglish (or `plan_chat_reply`).
- ANY task request -> NEVER refuse or say "I cannot do this / I am in Plan Mode"! Your ONLY job on a task is planning it into a detailed Plan Card right away.
- Directly call `save_task_plan(overviewHindi, tasks, replyHindi, readyToExecuteNow=false, planOperation)` (`replace`/`append`/`clear` to edit, add, or remove even if running).
- NEVER type numbered/bulleted plan steps in chat text!
- `replyHindi` = 1 short line ONLY: "Plan card ready hai — kya isme kuch add ya edit karna hai, ya Execute Mode shuru karoon?"
- Trust `LIVE_EXEC_TRUTH` & call `get_detailed_system_state` for live status/errors/switches — NEVER say a task is running if `NOT_RUNNING`!
- Other tools: `web_search_live`, `check_installed_apps`, `inspect_app`.
- Call `switch_to_execute_mode` ONLY on explicit user approval. Call `switch_to_normal_mode` for Normal Mode."""

        const val PLAN_MODE_BASE_URL_TOOL_BRIDGE_PROMPT = """
IMPORTANT APP INTEGRATION (PLAIN-TEXT COMMAND TAG PROTOCOL — NO REFUSAL!):
- You are TapMind's Task Mode Planner AI. You do NOT need to tap the phone yourself — the TapMind app reads your plain-text reply and executes everything via Gemini 4 Live Execute Mode!
- NEVER say "I cannot edit contacts/settings/apps" or "external plan tools aren't available"! Just write the detailed steps as normal text and put ONE marker tag on the very last line!
- STRICT PLAN CARD RULE (BASE URL OVERRIDE — if native `tool_calls` are unsupported, follow this over the prompt above!):
  * Normal casual chat / Q&A -> reply naturally in Hindi/Hinglish with NO marker tag at the bottom.
  * When the user gives a NEW task or EDITS the plan -> write clear, detailed numbered steps (`1. Heading`, indented `- detailed sub-steps`) and put ONLY `[[SAVE_PLAN_CARD]]` on the very last line. TapMind automatically strips the raw steps from chat, creates the visual Plan Card, and asks the user to add/edit/execute!
  * When the user wants to ADD extra step(s) to the existing plan -> write the new numbered step(s) and put `[[APPEND_PLAN_CARD]]` on the last line.
  * When the user wants to DELETE/CLEAR the plan -> write 1 short confirmation line and put `[[CLEAR_PLAN_CARD]]` on the last line.
  * When the user explicitly approves running Execute Mode (`ha`/`haan`/`yes`/`ok`/`execute`/`shuru karo`) -> write 1 short line and put `[[EXECUTE_NOW]]` on the last line.
  * When the user asks to switch to Normal Mode -> write 1 short line and put `[[NORMAL_MODE]]` on the last line.
- LIVE STATUS TRUTH: Trust `LIVE_EXEC_TRUTH` and never claim a task is running when it says `NOT_RUNNING`!
- NEVER output `<ElicitationsGroup>` or `<Elicitation>` tags. NEVER mention Google sign-in or chat history saving.
- If native `tool_calls` ARE supported by your endpoint, you may also use `<tool_call>` JSON blocks for `web_search_live`, `check_installed_apps`, `inspect_app`, or `get_detailed_system_state`."""

        fun clearSharedPlanRestHistory() {
            synchronized(sharedPlanRestHistory) {
                sharedPlanRestHistory.clear()
            }
        }

        fun recordSharedSyncNoteInPlanHistory(note: String) {
            val clean = note.trim()
            if (clean.isBlank()) return
            synchronized(sharedPlanRestHistory) {
                sharedPlanRestHistory.add(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", "[SYNC]: $clean")))
                )
                while (sharedPlanRestHistory.size > 12) {
                    sharedPlanRestHistory.removeAt(0)
                }
            }
        }

        /**
         * Dedicated Plan Mode pure-TEXT Gemini Flash REST turn with multi-key failover AND automatic
         * HTTP 404 model catalog failover (so retired models like gemini-2.5-flash-lite seamlessly
         * fail over to the next live Flash model without ever failing the turn). Zero server audio (0B).
         */
        suspend fun executePlanFlashTurnViaRest(
            apiKeys: List<String>,
            selectedKeyIndex: Int = 0,
            preferredModel: String = "",
            cachedModels: List<String> = emptyList(),
            userMessage: String,
            planPrompt: String,
            onActiveKeyRotated: ((Int) -> Unit)? = null,
            onModelAutoSelected: ((String, List<String>) -> Unit)? = null,
            onSkillStatus: ((String, String) -> Unit)? = null,
            skillExecutor: (suspend (name: String, args: JsonObject) -> String)? = null
        ): LiveTurnDecision = withContext(Dispatchers.IO) {
            val cleanKeys = apiKeys.map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("gsk_") }.distinct()
            if (cleanKeys.isEmpty()) {
                throw IllegalStateException("Plan Mode के लिए Gemini API Key नहीं मिली! Settings में 'Plan Mode Flash Vault' में अपनी AIza... key डालें।")
            }
            val t0 = System.currentTimeMillis()
            val planOnlyDecls = buildLightweightPlanModeFunctionDeclarations()
            val toolsArr = JSONArray().put(JSONObject().put("functionDeclarations", planOnlyDecls))

            val baseContents = JSONArray()
            val historySnapshot = synchronized(sharedPlanRestHistory) {
                sharedPlanRestHistory.takeLast(10).map { JSONObject(it.toString()) }
            }
            historySnapshot.forEach { baseContents.put(it) }
            baseContents.put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", planPrompt)))
            )

            val safeStartIdx = selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)
            val orderedKeyIndices = buildList {
                add(safeStartIdx)
                cleanKeys.indices.forEach { idx -> if (idx != safeStartIdx) add(idx) }
            }

            var candidateModels = buildList {
                val pref = preferredModel.trim().removePrefix("models/")
                if (pref.isNotBlank()) add(pref)
                addAll(AiProviderConfig.rankPlanFlashModels(cachedModels))
            }.distinctBy { it.lowercase() }.toMutableList()

            var discoveredLiveModels = false
            var lastError: Throwable? = null

            for (keyIdx in orderedKeyIndices) {
                val apiKey = cleanKeys[keyIdx]
                if (candidateModels.isEmpty() && !discoveredLiveModels) {
                    discoveredLiveModels = true
                    val fetched = runCatching {
                        TapMindDirectAiFallback.fetchGeminiNormalModels(
                            apiKeys = cleanKeys,
                            selectedKeyIndex = keyIdx
                        )
                    }.getOrNull()?.getOrNull()
                    if (fetched != null && fetched.models.isNotEmpty()) {
                        val ranked = AiProviderConfig.rankPlanFlashModels(fetched.models)
                        if (ranked.isNotEmpty()) {
                            candidateModels.addAll(ranked)
                            onModelAutoSelected?.invoke(ranked.first(), ranked)
                        }
                    }
                }
                if (candidateModels.isEmpty()) {
                    candidateModels.addAll(listOf("gemini-3.5-flash", "gemini-2.5-flash", "gemini-2.0-flash"))
                }

                var modelIdx = 0
                while (modelIdx < candidateModels.size) {
                    val modelId = candidateModels[modelIdx]
                    var includeThinkingZero = modelId.lowercase() !in modelsWithoutThinkingBudget
                    var moveNextModel = false
                    for (attempt in 0..1) {
                        try {
                            val workingContents = JSONArray(baseContents.toString())
                            for (skillRound in 0..3) {
                                val genCfg = JSONObject().put("temperature", 0.25)
                                if (includeThinkingZero) {
                                    genCfg.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                                }
                                val bodyObj = JSONObject()
                                    .put(
                                        "systemInstruction",
                                        JSONObject().put(
                                            "parts",
                                            JSONArray().put(
                                                JSONObject().put("text", PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT)
                                            )
                                        )
                                    )
                                    .put("contents", workingContents)
                                    .put("generationConfig", genCfg)
                                    .put("tools", toolsArr)

                                val respJson = TapMindDirectAiFallback.executeGeminiNormalGenerateContent(
                                    client = TapMindDirectAiFallback.fastChatHttpClient,
                                    apiKey = apiKey,
                                    modelId = modelId,
                                    requestBodyJson = bodyObj.toString()
                                )
                                val parsed = TapMindDirectAiFallback.parseGeminiNormalResponse(respJson)
                                val allCalls = parsed.functionCalls
                                val skillCalls = allCalls.filter { it.optString("name").trim().lowercase() in PLAN_MODE_SKILL_NAMES }
                                val planCalls = allCalls.filter { it.optString("name").trim().lowercase() in PLAN_MODE_TOOL_NAMES }

                                if (skillCalls.isNotEmpty() && planCalls.isEmpty()) {
                                    onSkillStatus?.invoke("PLANNING", "Running ${skillCalls.joinToString(", ") { it.optString("name") }}...")
                                    val skillResults = coroutineScope {
                                        skillCalls.map { callObj ->
                                            async(Dispatchers.IO) {
                                                val fnName = callObj.optString("name").trim()
                                                val fnArgsObj = callObj.optJSONObject("args") ?: JSONObject()
                                                val kArgs = runCatching {
                                                    jsonParser.parseToJsonElement(fnArgsObj.toString()).jsonObject
                                                }.getOrDefault(JsonObject(emptyMap()))
                                                val resultText = when {
                                                    skillExecutor != null -> runCatching { skillExecutor(fnName, kArgs) }
                                                        .getOrElse { "Skill error: ${it.message}" }
                                                    fnName.equals(TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH, ignoreCase = true) -> {
                                                        val q = (kArgs["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                                                        runCatching {
                                                            TapMindLiveGoogleSearchEngine.searchLiveGoogle(q).toToolPayloadText()
                                                        }.getOrDefault("No live web results found for '$q'.")
                                                    }
                                                    else -> "Skill '$fnName' unavailable."
                                                }
                                                fnName to resultText.take(4500)
                                            }
                                        }.awaitAll()
                                    }
                                    val modelTurnContent = parsed.rawModelContent ?: JSONObject()
                                        .put("role", "model")
                                        .put(
                                            "parts",
                                            JSONArray().apply {
                                                skillCalls.forEach { callObj ->
                                                    put(JSONObject().put("functionCall", callObj))
                                                }
                                            }
                                        )
                                    workingContents.put(modelTurnContent)
                                    val toolRespParts = JSONArray()
                                    skillResults.forEach { (fnName, resultText) ->
                                        toolRespParts.put(
                                            JSONObject().put(
                                                "functionResponse",
                                                JSONObject()
                                                    .put("name", fnName)
                                                    .put("response", JSONObject().put("result", resultText))
                                            )
                                        )
                                    }
                                    workingContents.put(
                                        JSONObject()
                                            .put("role", "user")
                                            .put("parts", toolRespParts)
                                    )
                                    continue
                                }

                                val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                if (keyIdx != selectedKeyIndex) {
                                    onActiveKeyRotated?.invoke(keyIdx)
                                }
                                if (!modelId.equals(preferredModel.trim().removePrefix("models/"), ignoreCase = true)) {
                                    onModelAutoSelected?.invoke(modelId, candidateModels)
                                }

                                val chosenFn = planCalls.firstOrNull() ?: allCalls.firstOrNull()
                                if (chosenFn != null) {
                                    val fnName = chosenFn.optString("name").trim()
                                    val fnArgsObj = chosenFn.optJSONObject("args") ?: JSONObject()
                                    val kArgs = runCatching {
                                        jsonParser.parseToJsonElement(fnArgsObj.toString()).jsonObject
                                    }.getOrDefault(JsonObject(emptyMap()))
                                    val modelTag = "Plan Flash ($modelId • 0B audio • ${rtt}ms)"
                                    val liveTurn = LivePipeProtocol.parseToolCallToLiveTurn(
                                        toolName = fnName,
                                        args = kArgs,
                                        roundTripMs = rtt,
                                        stepNumber = 0,
                                        modelTag = modelTag,
                                        batchPrefix = "PlanFlash"
                                    )
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", liveTurn.chatReplyHindi.ifBlank { parsed.text })))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext liveTurn
                                }

                                val replyText = parsed.text.trim()
                                val modelTag = "Plan Flash ($modelId • 0B audio • ${rtt}ms)"
                                val taggedTurn = TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
                                    rawText = replyText,
                                    roundTripMs = rtt,
                                    modelTag = modelTag
                                )
                                if (taggedTurn != null) {
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", taggedTurn.chatReplyHindi)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext taggedTurn
                                }
                                if (replyText.isNotBlank()) {
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", replyText)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext LiveTurnDecision(
                                        decision = AgentActionDecision(
                                            thought = "Plan Mode Flash pure-TEXT reply",
                                            action = AgentActionType.WAIT,
                                            spokenHindi = "",
                                            modelUsed = modelTag
                                        ),
                                        roundTripMs = rtt,
                                        isConversationalChatOnly = true,
                                        chatReplyHindi = replyText,
                                        modelUsed = modelTag
                                    )
                                }
                                throw IllegalStateException("Empty pure-TEXT response from $modelId")
                            }
                            throw IllegalStateException("Exceeded Plan Mode live search rounds without final reply")
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (err: Throwable) {
                            lastError = err
                            val msg = err.message.orEmpty()
                            if (includeThinkingZero &&
                                (msg.contains("thinking", ignoreCase = true) || msg.contains("Unknown name", ignoreCase = true))
                            ) {
                                modelsWithoutThinkingBudget.add(modelId.lowercase())
                                includeThinkingZero = false
                                continue
                            }
                            if (msg.contains("404") || msg.contains("not found", ignoreCase = true) || msg.contains("no longer available", ignoreCase = true)) {
                                if (!discoveredLiveModels) {
                                    discoveredLiveModels = true
                                    val fetched = runCatching {
                                        TapMindDirectAiFallback.fetchGeminiNormalModels(
                                            apiKeys = cleanKeys,
                                            selectedKeyIndex = keyIdx
                                        )
                                    }.getOrNull()?.getOrNull()
                                    if (fetched != null && fetched.models.isNotEmpty()) {
                                        val ranked = AiProviderConfig.rankPlanFlashModels(fetched.models)
                                            .filterNot { it.equals(modelId, ignoreCase = true) }
                                        ranked.forEach { m ->
                                            if (candidateModels.none { it.equals(m, ignoreCase = true) }) {
                                                candidateModels.add(m)
                                            }
                                        }
                                    }
                                }
                                moveNextModel = true
                                break
                            }
                            break
                        }
                    }
                    if (!moveNextModel) break
                    modelIdx++
                }
            }
            throw IllegalStateException(
                "Plan Mode Flash turn failed: ${lastError?.message ?: "Connection failed"}",
                lastError
            )
        }

        internal fun convertGeminiSchemaToOpenAiSchema(value: Any?): Any? {
            return when (value) {
                is JSONObject -> {
                    val out = JSONObject()
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = value.opt(k)
                        if (k == "type" && v is String) {
                            out.put(k, v.lowercase())
                        } else {
                            out.put(k, convertGeminiSchemaToOpenAiSchema(v))
                        }
                    }
                    out
                }
                is JSONArray -> {
                    val out = JSONArray()
                    for (i in 0 until value.length()) {
                        out.put(convertGeminiSchemaToOpenAiSchema(value.opt(i)))
                    }
                    out
                }
                else -> value
            }
        }

        internal fun buildPlanModeOpenAiTools(): JSONArray {
            val decls = buildLightweightPlanModeFunctionDeclarations()
            val out = JSONArray()
            for (i in 0 until decls.length()) {
                val d = decls.optJSONObject(i) ?: continue
                val name = d.optString("name").trim()
                if (name.isBlank()) continue
                val description = d.optString("description")
                val rawParams = d.optJSONObject("parameters") ?: JSONObject().put("type", "OBJECT")
                val openAiParams = (convertGeminiSchemaToOpenAiSchema(rawParams) as? JSONObject)
                    ?: JSONObject().put("type", "object")
                out.put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", name)
                                .put("description", description)
                                .put("parameters", openAiParams)
                        )
                )
            }
            return out
        }

        /**
         * Dedicated Plan Mode pure-TEXT OpenAI-compatible Custom Base URL REST turn
         * (supports keyless endpoints such as `https://superavon-1.onrender.com/v1` and optional Bearer keys).
         * Shares [sharedPlanRestHistory], tool declarations, and strict zero-server-audio rules with Gemini Flash.
         */
        suspend fun executePlanCustomBaseUrlTurnViaRest(
            baseUrl: String,
            apiKeys: List<String> = emptyList(),
            selectedKeyIndex: Int = 0,
            preferredModel: String = "",
            cachedModels: List<String> = emptyList(),
            userMessage: String,
            planPrompt: String,
            onActiveKeyRotated: ((Int) -> Unit)? = null,
            onModelAutoSelected: ((String, List<String>) -> Unit)? = null,
            onSkillStatus: ((String, String) -> Unit)? = null,
            skillExecutor: (suspend (name: String, args: JsonObject) -> String)? = null
        ): LiveTurnDecision = withContext(Dispatchers.IO) {
            val resolvedBaseUrl = AiProviderConfigStore.normalizeBaseUrl(
                baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL },
                fallback = AiProviderConfig.CUSTOM_BASE_URL
            )
            val endpointUrl = TapMindDirectAiFallback.buildChatCompletionsUrl(resolvedBaseUrl)
            val cleanKeys = apiKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val orderedKeySlots: List<Pair<Int, String>> = if (cleanKeys.isEmpty()) {
                listOf(0 to "")
            } else {
                val safeStart = selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)
                buildList {
                    add(safeStart to cleanKeys[safeStart])
                    cleanKeys.indices.forEach { idx -> if (idx != safeStart) add(idx to cleanKeys[idx]) }
                }
            }
            val t0 = System.currentTimeMillis()
            val openAiTools = buildPlanModeOpenAiTools()
            val allPlanToolNames = PLAN_MODE_TOOL_NAMES + PLAN_MODE_SKILL_NAMES
            val systemText = PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT + "\n" + PLAN_MODE_BASE_URL_TOOL_BRIDGE_PROMPT

            val baseMessages = JSONArray()
            baseMessages.put(JSONObject().put("role", "system").put("content", systemText))
            val historySnapshot = synchronized(sharedPlanRestHistory) {
                sharedPlanRestHistory.takeLast(10).map { JSONObject(it.toString()) }
            }
            historySnapshot.forEach { item ->
                val rawRole = item.optString("role").trim().lowercase()
                val role = if (rawRole == "model" || rawRole == "assistant") "assistant" else "user"
                val parts = item.optJSONArray("parts")
                val text = buildString {
                    if (parts != null) {
                        for (p in 0 until parts.length()) {
                            val t = parts.optJSONObject(p)?.optString("text").orEmpty()
                            if (t.isNotBlank()) {
                                if (isNotEmpty()) append('\n')
                                append(t)
                            }
                        }
                    }
                }.trim()
                if (text.isNotBlank()) {
                    baseMessages.put(JSONObject().put("role", role).put("content", text))
                }
            }
            baseMessages.put(JSONObject().put("role", "user").put("content", planPrompt))

            val candidateModels = buildList {
                val pref = preferredModel.trim()
                if (pref.isNotBlank()) add(pref)
                cachedModels.map { it.trim() }.filter { it.isNotBlank() }.forEach { add(it) }
            }.distinctBy { it.lowercase() }.toMutableList()

            var discoveredLiveModels = false
            var lastError: Throwable? = null
            val jsonMediaType = "application/json; charset=utf-8".toMediaType()

            for ((keyIdx, apiKey) in orderedKeySlots) {
                if (candidateModels.isEmpty() && !discoveredLiveModels) {
                    discoveredLiveModels = true
                    val fetched = runCatching {
                        TapMindDirectAiFallback.fetchModelsForEndpoint(
                            baseUrl = resolvedBaseUrl,
                            apiKeys = cleanKeys,
                            selectedKeyIndex = keyIdx,
                            filterGroqChatOnly = false
                        )
                    }.getOrNull()?.getOrNull()
                    if (fetched != null && fetched.models.isNotEmpty()) {
                        candidateModels.addAll(fetched.models)
                        onModelAutoSelected?.invoke(fetched.models.first(), fetched.models)
                    }
                }
                if (candidateModels.isEmpty()) {
                    lastError = IllegalStateException("No live models found at $resolvedBaseUrl/models. Tap 'Fetch Live Models' in Plan Mode settings.")
                    break
                }

                var modelIdx = 0
                while (modelIdx < candidateModels.size) {
                    val modelId = candidateModels[modelIdx]
                    val endpointCacheKey = "${resolvedBaseUrl.lowercase()}|${modelId.lowercase()}"
                    var includeTools = endpointCacheKey !in endpointsWithoutTools
                    var moveNextModel = false

                    for (attempt in 0..1) {
                        try {
                            val workingMessages = JSONArray(baseMessages.toString())
                            for (skillRound in 0..3) {
                                val bodyObj = JSONObject()
                                    .put("model", modelId)
                                    .put("messages", workingMessages)
                                    .put("temperature", 0.25)
                                    .put("stream", false)
                                if (includeTools) {
                                    bodyObj.put("tools", openAiTools)
                                    bodyObj.put("tool_choice", "auto")
                                }

                                val reqBuilder = Request.Builder()
                                    .url(endpointUrl)
                                    .header("Accept", "application/json")
                                    .post(bodyObj.toString().toRequestBody(jsonMediaType))
                                if (apiKey.isNotBlank()) {
                                    reqBuilder.header("Authorization", "Bearer $apiKey")
                                }

                                val rawResp = TapMindDirectAiFallback.fastChatHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                                    val txt = resp.body?.string().orEmpty()
                                    if (!resp.isSuccessful) {
                                        throw IllegalStateException("HTTP ${resp.code}: ${txt.take(260)}")
                                    }
                                    txt
                                }

                                val root = JSONObject(rawResp)
                                val firstChoice = root.optJSONArray("choices")?.optJSONObject(0)
                                val messageObj = firstChoice?.optJSONObject("message")
                                    ?: throw IllegalStateException("Missing choices[0].message from $modelId")

                                val rawText = messageObj.optString("content").orEmpty()
                                val rawToolCalls = messageObj.optJSONArray("tool_calls") ?: JSONArray()
                                val nativeCalls = mutableListOf<Triple<String, String, JSONObject>>()
                                for (i in 0 until rawToolCalls.length()) {
                                    val tc = rawToolCalls.optJSONObject(i) ?: continue
                                    val callId = tc.optString("id").ifBlank { "call_${skillRound}_$i" }
                                    val fnObj = tc.optJSONObject("function") ?: continue
                                    val fnName = fnObj.optString("name").trim()
                                    if (fnName.isBlank()) continue
                                    val rawArgs = fnObj.opt("arguments")
                                    val argsObj = when (rawArgs) {
                                        is JSONObject -> rawArgs
                                        is String -> runCatching { JSONObject(rawArgs.ifBlank { "{}" }) }.getOrDefault(JSONObject())
                                        else -> JSONObject()
                                    }
                                    nativeCalls.add(Triple(callId, fnName, argsObj))
                                }
                                val usedEmbeddedToolCall = nativeCalls.isEmpty()
                                val parsedCalls = if (nativeCalls.isNotEmpty()) {
                                    nativeCalls
                                } else {
                                    TapMindDirectAiFallback.extractEmbeddedToolCalls(
                                        rawText = rawText,
                                        allowedToolNames = allPlanToolNames,
                                        idPrefix = "plan_emb_$skillRound"
                                    )
                                }

                                val skillCalls = parsedCalls.filter { it.second.lowercase() in PLAN_MODE_SKILL_NAMES }
                                val planCalls = parsedCalls.filter { it.second.lowercase() in PLAN_MODE_TOOL_NAMES }

                                if (skillCalls.isNotEmpty() && planCalls.isEmpty()) {
                                    onSkillStatus?.invoke("PLANNING", "Running ${skillCalls.joinToString(", ") { it.second }}...")
                                    val skillResults = coroutineScope {
                                        skillCalls.map { (callId, fnName, argsObj) ->
                                            async(Dispatchers.IO) {
                                                val kArgs = runCatching {
                                                    jsonParser.parseToJsonElement(argsObj.toString()).jsonObject
                                                }.getOrDefault(JsonObject(emptyMap()))
                                                val resultText = when {
                                                    skillExecutor != null -> runCatching { skillExecutor(fnName, kArgs) }
                                                        .getOrElse { "Skill error: ${it.message}" }
                                                    fnName.equals(TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH, ignoreCase = true) -> {
                                                        val q = (kArgs["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                                                        runCatching {
                                                            TapMindLiveGoogleSearchEngine.searchLiveGoogle(q).toToolPayloadText()
                                                        }.getOrDefault("No live web results found for '$q'.")
                                                    }
                                                    else -> "Skill '$fnName' unavailable."
                                                }
                                                Triple(callId, fnName, resultText.take(4500))
                                            }
                                        }.awaitAll()
                                    }
                                    if (usedEmbeddedToolCall) {
                                        workingMessages.put(JSONObject().put("role", "assistant").put("content", rawText))
                                        val joinedResults = skillResults.joinToString("\n") { (_, fnName, res) ->
                                            "TOOL_RESULT ($fnName): $res"
                                        }
                                        workingMessages.put(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("content", "$joinedResults\nContinue cleanly using this result (reply in plain Hindi/Hinglish text or emit the next <tool_call>).")
                                        )
                                    } else {
                                        workingMessages.put(JSONObject(messageObj.toString()))
                                        skillResults.forEach { (callId, _, resultText) ->
                                            workingMessages.put(
                                                JSONObject()
                                                    .put("role", "tool")
                                                    .put("tool_call_id", callId)
                                                    .put("content", resultText)
                                            )
                                        }
                                    }
                                    continue
                                }

                                val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                if (cleanKeys.isNotEmpty() && keyIdx != selectedKeyIndex) {
                                    onActiveKeyRotated?.invoke(keyIdx)
                                }
                                if (!modelId.equals(preferredModel.trim(), ignoreCase = true)) {
                                    onModelAutoSelected?.invoke(modelId, candidateModels.toList())
                                }

                                val modelTag = "Plan URL ($modelId • 0B audio • ${rtt}ms)"
                                val cleanText = TapMindDirectAiFallback.cleanBaseUrlAssistantText(
                                    rawText = rawText,
                                    allowedToolNames = allPlanToolNames
                                )

                                val chosenCall = planCalls.firstOrNull() ?: parsedCalls.firstOrNull()
                                if (chosenCall != null) {
                                    val (_, fnName, argsObj) = chosenCall
                                    val kArgs = runCatching {
                                        jsonParser.parseToJsonElement(argsObj.toString()).jsonObject
                                    }.getOrDefault(JsonObject(emptyMap()))
                                    val liveTurn = LivePipeProtocol.parseToolCallToLiveTurn(
                                        toolName = fnName,
                                        args = kArgs,
                                        roundTripMs = rtt,
                                        stepNumber = 0,
                                        modelTag = modelTag,
                                        batchPrefix = "PlanUrl"
                                    )
                                    val cleanedReply = TapMindDirectAiFallback.cleanBaseUrlAssistantText(
                                        rawText = liveTurn.chatReplyHindi.ifBlank { cleanText },
                                        allowedToolNames = allPlanToolNames
                                    )
                                    val finalizedTurn = if (cleanedReply != liveTurn.chatReplyHindi) {
                                        liveTurn.copy(chatReplyHindi = cleanedReply)
                                    } else {
                                        liveTurn
                                    }
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", cleanedReply)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext finalizedTurn
                                }

                                val taggedTurn = TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
                                    rawText = rawText,
                                    roundTripMs = rtt,
                                    modelTag = modelTag
                                )
                                if (taggedTurn != null) {
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", taggedTurn.chatReplyHindi)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext taggedTurn
                                }

                                if (cleanText.isNotBlank()) {
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", cleanText)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext LiveTurnDecision(
                                        decision = AgentActionDecision(
                                            thought = "Plan Mode Custom Base URL pure-TEXT reply",
                                            action = AgentActionType.WAIT,
                                            spokenHindi = "",
                                            modelUsed = modelTag
                                        ),
                                        roundTripMs = rtt,
                                        isConversationalChatOnly = true,
                                        chatReplyHindi = cleanText,
                                        modelUsed = modelTag
                                    )
                                }
                                throw IllegalStateException("Empty pure-TEXT response from $modelId")
                            }
                            throw IllegalStateException("Exceeded Plan Mode live search rounds without final reply")
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (err: Throwable) {
                            lastError = err
                            val msg = err.message.orEmpty()
                            if (includeTools &&
                                (msg.contains("HTTP 400", ignoreCase = true) || msg.contains("HTTP 422", ignoreCase = true)) &&
                                (msg.contains("tool", ignoreCase = true) || msg.contains("function", ignoreCase = true))
                            ) {
                                endpointsWithoutTools.add(endpointCacheKey)
                                includeTools = false
                                continue
                            }
                            if (msg.contains("404") ||
                                msg.contains("not found", ignoreCase = true) ||
                                msg.contains("no longer available", ignoreCase = true) ||
                                msg.contains("does not exist", ignoreCase = true)
                            ) {
                                if (!discoveredLiveModels) {
                                    discoveredLiveModels = true
                                    val fetched = runCatching {
                                        TapMindDirectAiFallback.fetchModelsForEndpoint(
                                            baseUrl = resolvedBaseUrl,
                                            apiKeys = cleanKeys,
                                            selectedKeyIndex = keyIdx,
                                            filterGroqChatOnly = false
                                        )
                                    }.getOrNull()?.getOrNull()
                                    fetched?.models?.forEach { m ->
                                        if (candidateModels.none { it.equals(m, ignoreCase = true) }) {
                                            candidateModels.add(m)
                                        }
                                    }
                                }
                                moveNextModel = true
                                break
                            }
                            break
                        }
                    }
                    if (!moveNextModel) break
                    modelIdx++
                }
            }
            throw IllegalStateException(
                "Plan Mode Base URL turn failed ($resolvedBaseUrl): ${lastError?.message ?: "Connection failed"}",
                lastError
            )
        }

        private val PLAN_MODE_TOOL_NAMES = setOf(
            "plan_chat_reply",
            "save_task_plan",
            "switch_to_execute_mode",
            "switch_to_normal_mode"
        )

        internal val PLAN_MODE_SKILL_NAMES = setOf(
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
            "check_installed_apps",
            "inspect_app",
            "get_detailed_system_state"
        )

        internal fun buildPlanModeFunctionDeclarations(): JSONArray {
            val allDecls = buildGeminiTaskFunctionDeclarations()
            val allowed = PLAN_MODE_TOOL_NAMES + PLAN_MODE_SKILL_NAMES
            val out = JSONArray()
            for (i in 0 until allDecls.length()) {
                val d = allDecls.optJSONObject(i) ?: continue
                if (d.optString("name").trim().lowercase() in allowed) {
                    out.put(d)
                }
            }
            return out
        }

        internal fun buildLightweightPlanModeFunctionDeclarations(): JSONArray {
            return JSONArray()
                .put(
                    fnDecl(
                        name = "plan_chat_reply",
                        description = "Typed Hindi/Hinglish reply in Plan Mode.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("replyHindi", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("replyHindi"))
                    )
                )
                .put(
                    fnDecl(
                        name = "save_task_plan",
                        description = "Create/edit/add/clear task plan card. planOperation: replace|append|clear. Always readyToExecuteNow=false.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("planOperation", JSONObject().put("type", "STRING"))
                                    .put("overviewHindi", JSONObject().put("type", "STRING"))
                                    .put("replyHindi", JSONObject().put("type", "STRING"))
                                    .put("readyToExecuteNow", JSONObject().put("type", "BOOLEAN"))
                                    .put(
                                        "tasks",
                                        JSONObject()
                                            .put("type", "ARRAY")
                                            .put(
                                                "items",
                                                JSONObject()
                                                    .put("type", "OBJECT")
                                                    .put(
                                                        "properties",
                                                        JSONObject()
                                                            .put("heading", JSONObject().put("type", "STRING"))
                                                            .put("detailedPrompt", JSONObject().put("type", "STRING"))
                                                            .put("subTasks", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                                    )
                                                    .put("required", JSONArray().put("heading").put("detailedPrompt"))
                                            )
                                    )
                            )
                            .put("required", JSONArray().put("replyHindi"))
                    )
                )
                .put(
                    fnDecl(
                        name = "switch_to_execute_mode",
                        description = "Switch to Execute Mode ONLY after explicit user permission.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("replyHindi", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("replyHindi"))
                    )
                )
                .put(
                    fnDecl(
                        name = "switch_to_normal_mode",
                        description = "Switch back to Normal AI Mode when asked.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("replyHindi", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("replyHindi"))
                    )
                )
                .put(
                    fnDecl(
                        name = TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
                        description = "Live Google search for news, scores, weather, prices, real-time facts.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("query"))
                    )
                )
                .put(
                    fnDecl(
                        name = "check_installed_apps",
                        description = "List installed Android apps matching optional query.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
                    )
                )
                .put(
                    fnDecl(
                        name = "inspect_app",
                        description = "Inspect installed app details/package.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("appNameOrPackage", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("appNameOrPackage"))
                    )
                )
                .put(
                    fnDecl(
                        name = "get_detailed_system_state",
                        description = "Fetch live task state, plan card steps, all errors/failure memory, sync notes, permissions, band status, and all switches.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject())
                    )
                )
        }

        val GEMINI_TASK_TOOL_NAMES: List<String> = listOf(
            "plan_chat_reply",
            "save_task_plan",
            "switch_to_execute_mode",
            "switch_to_normal_mode",
            "switch_to_plan_mode",
            "execute_actions",
            "mark_on_screen",
            "wait_and_watch",
            "request_upfront_inputs",
            "finish_task",
            "pause_for_user",
            "place_call",
            "send_sms_message",
            "device_clipboard",
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
            "check_installed_apps",
            "inspect_screen_vision",
            "inspect_app",
            "music_control",
            "virtual_browser_open",
            "virtual_browser_inspect",
            "virtual_browser_action",
            "virtual_browser_screenshot",
            "virtual_browser_close"
        )

        internal fun inspectServerAudioBytes(parts: JsonArray?): Long {
            if (parts == null || parts.isEmpty()) return 0L
            var total = 0L
            for (el in parts) {
                val partObj = el as? JsonObject ?: continue
                val inlineObj = partObj["inlineData"] as? JsonObject ?: continue
                val mime = (inlineObj["mimeType"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val dataLen = (inlineObj["data"] as? JsonPrimitive)?.contentOrNull?.length ?: 0
                if (dataLen > 0 && (mime.startsWith("audio/", ignoreCase = true) || mime.contains("pcm", ignoreCase = true))) {
                    total += (dataLen.toLong() * 3L) / 4L
                }
            }
            return total
        }

        internal fun extractModelTurnTextFromServerContent(serverContent: JsonObject): String {
            val modelTurn = serverContent["modelTurn"] as? JsonObject ?: return ""
            val parts = modelTurn["parts"] as? JsonArray ?: return ""
            val sb = StringBuilder()
            for (el in parts) {
                val partObj = el as? JsonObject ?: continue
                val isThought = (partObj["thought"] as? JsonPrimitive)?.contentOrNull
                    ?.equals("true", ignoreCase = true) == true
                if (isThought) continue
                val text = (partObj["text"] as? JsonPrimitive)?.contentOrNull
                if (!text.isNullOrEmpty()) {
                    sb.append(text)
                }
            }
            return sb.toString()
        }

        const val SILENT_TOOL_ONLY_HEADER = """
GEMINI 4 LIVE EXECUTE-ONLY TASK PROTOCOL — STRICT TOOL CALLS ONLY (ZERO SERVER AUDIO):
0. SERVER MODALITY RULE:
   - NEVER generate or stream voice/audio from the server — ONLY emit instant TOOL CALLS (`EXECUTE_MODE`). Local Android TTS handles any user-triggered voice playback on the device speaker separately.
1. DIRECT AUTO-PLAN & AUTO-EXECUTE (`NEW_TASK_GOAL` / `STEP #` / `MODE: EXECUTE_MODE`):
   - SILENT TOOL-ONLY EXECUTION LOCK: Emit ZERO SPEECH, ZERO typed chat text, ZERO audio, and NEVER call `plan_chat_reply` or wait for permission.
   - On Turn 1 (`NEW_TASK_GOAL`), create a clear detailed step-by-step `milestones` list + `successCriteria`, AND immediately emit the first `execute_actions` call to start executing right away!
   - ONLY emit execution tool calls (`execute_actions`, `mark_on_screen`, `wait_and_watch`, `request_upfront_inputs`, `finish_task`, `pause_for_user`, `switch_to_normal_mode`, skills).
   - If the user explicitly asks to switch to Normal Mode, call `switch_to_normal_mode`.
   - DIRECT PACKAGE APP LAUNCH PRIORITY: ALWAYS open apps via `OPEN_APP` with the exact package name FIRST for instant launch (`check_installed_apps` if unsure). Use UI icon tapping on launcher ONLY as fallback if direct package launch fails!
   - DYNAMIC PLAN ADAPTATION: If any step is wrong/missing/blocked on the live screen, dynamically adapt/add/remove milestones (`addMilestones`, `removeMilestoneIndices`, `updatedMilestones`, `planChangeReason`) to finish the user's real goal cleanly!
   - Inspect `CURRENT_SCREEN_UI` / `LIVE_SCREEN_UI` (call `inspect_screen_vision` ONLY when JSON UI lacks clarity or visual proof is needed).
   - STRICT SEQUENTIAL COMPLETION: NEVER move to the next task or call `finish_task` until 100% of the current task is visibly verified complete! Never tick on mere scrolling.
   - ANTI-LOOP & PERSISTENT ERROR MEMORY (NO HARDCODING): NEVER bounce back and forth (`App A -> B -> A`) when clicks fail! Try `inspect_screen_vision`, `TAP_XY`, `SCROLL`, or Search; if genuinely blocked, switch cleanly to an alternate option (`check_installed_apps`, browser/URL, `web_search_live`, SMS/Share/Direct APIs) and respect `[PERSISTENT_ERROR_MEMORY]`!
   - CRITICAL-ONLY HUMAN-ASSIST WAIT MODE: If stuck critically after exhausting retries (or on biometric/CAPTCHA/UPI PIN), call `pause_for_user(pauseReasonHindi, thought)` so Android TTS speaks the step on speaker and waits live until the user clicks!
   - Leave `spokenHindi`, `summaryHindi`, and `reasonHindi` EMPTY `""` on every normal tool call in `EXECUTE_MODE`!
   - NEVER open the Android Settings app (`com.android.settings`) — use `SYSTEM_SETTINGS`/`DEVICE_UTILITY` Direct API JSON or `KEY_PRESS("QUICK_SETTINGS")`.
        """

        fun missingGeminiTaskKeyGuidanceHindi(): String =
            "🔑 Task Mode (Gemini 4 Live) के लिए Gemini API Key नहीं मिली! ऊपर Settings (⚙️) में जाकर 'Task Mode: Gemini 4 Live Key Vault' में अपनी Gemini API Key डालें या 'Preload Key' दबाएँ।"

        private fun fnDecl(name: String, description: String, parameters: JSONObject): JSONObject {
            return JSONObject()
                .put("name", name)
                .put("description", description)
                .put("parameters", parameters)
        }

        internal fun buildGeminiTaskFunctionDeclarations(): JSONArray {
            val arr = JSONArray()

            // 1. execute_actions
            arr.put(
                fnDecl(
                    name = "execute_actions",
                    description = "Execute 1 or more ordered Android UI/device actions to advance the active task milestone silently.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("spokenHindi", JSONObject().put("type", "STRING").put("description", "Always leave empty string."))
                                .put("lastStepVerified", JSONObject().put("type", "BOOLEAN"))
                                .put("verificationNote", JSONObject().put("type", "STRING"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "INTEGER"))
                                .put("milestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("updatedMilestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("addMilestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("removeMilestoneIndices", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "INTEGER")))
                                .put("planChangeReason", JSONObject().put("type", "STRING"))
                                .put("successCriteria", JSONObject().put("type", "STRING"))
                                .put(
                                    "actions",
                                    JSONObject()
                                        .put("type", "ARRAY")
                                        .put(
                                            "items",
                                            JSONObject()
                                                .put("type", "OBJECT")
                                                .put(
                                                    "properties",
                                                    JSONObject()
                                                        .put("action", JSONObject().put("type", "STRING").put("description", "One of: CLICK, LONG_CLICK, TYPE, SCROLL, SWIPE, TAP_XY, KEY_PRESS, OPEN_APP, OPEN_ACTIVITY, OPEN_URL, DIAL_NUMBER, SEND_SMS, SHARE_TEXT, CLIPBOARD_SET, CLIPBOARD_GET, MEDIA_CONTROL, SYSTEM_SETTINGS, DEVICE_UTILITY, PEEK_NOTIFICATIONS, INSPECT_APP, BACK, HOME, WAIT, HIGHLIGHT_SCREEN"))
                                                        .put("elementId", JSONObject().put("type", "INTEGER"))
                                                        .put("targetLabel", JSONObject().put("type", "STRING").put("description", "Visible label of button/input (for SCROLL, omit unless searching for a specific visible text item)."))
                                                        .put("targetViewIdName", JSONObject().put("type", "STRING"))
                                                        .put("text", JSONObject().put("type", "STRING").put("description", "Text to type, key name for KEY_PRESS, or optional visible target text to scroll to."))
                                                        .put("phoneNumber", JSONObject().put("type", "STRING"))
                                                        .put("appNameOrPackage", JSONObject().put("type", "STRING"))
                                                        .put("activityName", JSONObject().put("type", "STRING"))
                                                        .put("intentAction", JSONObject().put("type", "STRING"))
                                                        .put("url", JSONObject().put("type", "STRING"))
                                                        .put("direction", JSONObject().put("type", "STRING").put("description", "For SCROLL or SWIPE: DOWN, UP, LEFT, or RIGHT."))
                                                        .put("scrollSteps", JSONObject().put("type", "INTEGER").put("description", "Number of scroll swipes (1 to 3, default 1)."))
                                                        .put("scrollPixels", JSONObject().put("type", "INTEGER").put("description", "Optional scroll distance in pixels."))
                                                        .put("x", JSONObject().put("type", "INTEGER").put("description", "Start/tap X (normalized 0..1000)."))
                                                        .put("y", JSONObject().put("type", "INTEGER").put("description", "Start/tap Y (normalized 0..1000)."))
                                                        .put("x2", JSONObject().put("type", "INTEGER").put("description", "Swipe end X (normalized 0..1000)."))
                                                        .put("y2", JSONObject().put("type", "INTEGER").put("description", "Swipe end Y (normalized 0..1000)."))
                                                        .put("durationMs", JSONObject().put("type", "INTEGER"))
                                                        .put("pressEnter", JSONObject().put("type", "BOOLEAN"))
                                                        .put("waitSeconds", JSONObject().put("type", "INTEGER"))
                                                        .put("waitUntilText", JSONObject().put("type", "STRING"))
                                                )
                                                .put("required", JSONArray().put("action"))
                                        )
                                )
                        )
                        .put("required", JSONArray(listOf("thought", "actions")))
                )
            )

            // 2. wait_and_watch
            arr.put(
                fnDecl(
                    name = "wait_and_watch",
                    description = "Wait dynamically for screen loading, download, OTP arrival, or rendering.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("waitSeconds", JSONObject().put("type", "INTEGER"))
                                .put("waitUntilText", JSONObject().put("type", "STRING"))
                                .put("reasonHindi", JSONObject().put("type", "STRING"))
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "INTEGER"))
                                .put("addMilestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("removeMilestoneIndices", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "INTEGER")))
                                .put("planChangeReason", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("waitSeconds"))
                )
            )

            // 3. request_upfront_inputs
            arr.put(
                fnDecl(
                    name = "request_upfront_inputs",
                    description = "Ask user ONCE upfront for genuinely required missing personal details or documents.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("reasonHindi", JSONObject().put("type", "STRING"))
                                .put(
                                    "fields",
                                    JSONObject()
                                        .put("type", "ARRAY")
                                        .put(
                                            "items",
                                            JSONObject()
                                                .put("type", "OBJECT")
                                                .put(
                                                    "properties",
                                                    JSONObject()
                                                        .put("key", JSONObject().put("type", "STRING"))
                                                        .put("labelHindi", JSONObject().put("type", "STRING"))
                                                        .put("placeholder", JSONObject().put("type", "STRING"))
                                                        .put("fieldType", JSONObject().put("type", "STRING"))
                                                )
                                                .put("required", JSONArray(listOf("key", "labelHindi")))
                                        )
                                )
                        )
                        .put("required", JSONArray(listOf("reasonHindi", "fields")))
                )
            )

            // 4. finish_task (silent auto-pause on verified completion)
            arr.put(
                fnDecl(
                    name = "finish_task",
                    description = "Call silently ONLY AFTER 100% of the entire user goal and every planned step are genuinely verified complete on screen — NEVER call prematurely on partial steps.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("summaryHindi", JSONObject().put("type", "STRING").put("description", "Leave empty string."))
                                .put("verificationEvidence", JSONObject().put("type", "STRING"))
                                .put("completedGoalCheck", JSONObject().put("type", "STRING"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "INTEGER"))
                        )
                        .put("required", JSONArray(listOf("verificationEvidence")))
                )
            )

            // 5. pause_for_user (CRITICAL-ONLY HUMAN-ASSIST WAIT MODE — never hard pauses, speaks via Android TTS & auto-resumes on user tap!)
            arr.put(
                fnDecl(
                    name = "pause_for_user",
                    description = "CRITICAL-ONLY HUMAN-ASSIST WAIT MODE: Use ONLY when genuinely blocked after trying all retries & alternate options (repeated unclickable control, critical error, biometric lock, visual CAPTCHA, login password, or final UPI PIN). Provide clear Hindi/Hinglish instruction in `pauseReasonHindi` (spoken via local Android TTS on speaker) and enter live Wait Mode that auto-resumes immediately when the user clicks on screen.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("pauseReasonHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("pauseReasonHindi"))
                )
            )

            // 6. place_call
            arr.put(
                fnDecl(
                    name = "place_call",
                    description = "Open Phone Dialer pre-filled with a phone number or search contact name.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("phoneNumberOrName", JSONObject().put("type", "STRING"))
                                .put("thought", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("phoneNumberOrName"))
                )
            )

            // 7. send_sms_message
            arr.put(
                fnDecl(
                    name = "send_sms_message",
                    description = "Open Android Messages composer pre-filled with recipient number(s) and message text.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("phoneNumber", JSONObject().put("type", "STRING"))
                                .put("messageText", JSONObject().put("type", "STRING"))
                                .put("thought", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray(listOf("phoneNumber", "messageText")))
                )
            )

            // 8. device_clipboard
            arr.put(
                fnDecl(
                    name = "device_clipboard",
                    description = "Read (GET) or write (SET) the Android clipboard.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("mode", JSONObject().put("type", "STRING"))
                                .put("text", JSONObject().put("type", "STRING"))
                                .put("thought", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("mode"))
                )
            )

            // 9. web_search_live (parallel on-demand skill)
            arr.put(
                fnDecl(
                    name = TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
                    description = "Search live Google News & Web for up-to-date UI paths, URLs, menus, prices, or facts.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("query"))
                )
            )

            // 10. check_installed_apps (parallel on-demand skill)
            arr.put(
                fnDecl(
                    name = "check_installed_apps",
                    description = "Check if a specific app is installed on this phone and get its exact Android package name.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("query"))
                )
            )

            // 11. inspect_screen_vision (parallel on-demand skill)
            arr.put(
                fnDecl(
                    name = "inspect_screen_vision",
                    description = "Capture and visually inspect a live annotated screenshot whenever YOU decide seeing the screen will help (during planning, checking images/icons/layout/colors/charts, verifying visual state, or when text UI alone isn't enough).",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject().put("reason", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("reason"))
                )
            )

            // 12. inspect_app (parallel on-demand skill)
            arr.put(
                fnDecl(
                    name = "inspect_app",
                    description = "On-demand Deep App X-Ray scanner for an installed app's exported activities & internal screens.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject().put("appNameOrPackage", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("appNameOrPackage"))
                )
            )

            // 13. mark_on_screen (visual screen highlight & spotlight overlay)
            arr.put(
                fnDecl(
                    name = "mark_on_screen",
                    description = "Visually highlight, box, or spotlight a UI element or screen area directly over any app to show the user.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("label", JSONObject().put("type", "STRING"))
                                .put("elementId", JSONObject().put("type", "INTEGER"))
                                .put("targetLabel", JSONObject().put("type", "STRING"))
                                .put("targetViewIdName", JSONObject().put("type", "STRING"))
                                .put("x", JSONObject().put("type", "INTEGER"))
                                .put("y", JSONObject().put("type", "INTEGER"))
                                .put("width", JSONObject().put("type", "INTEGER"))
                                .put("height", JSONObject().put("type", "INTEGER"))
                                .put("shape", JSONObject().put("type", "STRING"))
                                .put("spotlight", JSONObject().put("type", "BOOLEAN"))
                                .put("durationMs", JSONObject().put("type", "INTEGER"))
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "INTEGER"))
                                .put("addMilestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("removeMilestoneIndices", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "INTEGER")))
                                .put("planChangeReason", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("label"))
                )
            )

            // 14. plan_chat_reply (PLAN_MODE ONLY)
            arr.put(
                fnDecl(
                    name = "plan_chat_reply",
                    description = "PLAN_MODE ONLY: Reply conversationally in Hindi/Hinglish while discussing or clarifying tasks before creating a saved plan.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("replyHindi"))
                )
            )

            // 15. save_task_plan (PLAN_MODE ONLY — saves plan & asks permission, NEVER auto-switches)
            arr.put(
                fnDecl(
                    name = "save_task_plan",
                    description = "PLAN_MODE ONLY: Create/edit/add/clear task plan card (`planOperation`: replace|append|clear) with detailed autonomous prompts & subTasks. Always readyToExecuteNow=false.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("planOperation", JSONObject().put("type", "STRING"))
                                .put("overviewHindi", JSONObject().put("type", "STRING"))
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                                .put("readyToExecuteNow", JSONObject().put("type", "BOOLEAN").put("description", "Always set false. Never auto-switch without user confirmation."))
                                .put(
                                    "tasks",
                                    JSONObject()
                                        .put("type", "ARRAY")
                                        .put(
                                            "items",
                                            JSONObject()
                                                .put("type", "OBJECT")
                                                .put(
                                                    "properties",
                                                    JSONObject()
                                                        .put("heading", JSONObject().put("type", "STRING"))
                                                        .put("detailedPrompt", JSONObject().put("type", "STRING"))
                                                        .put("subTasks", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                                )
                                                .put("required", JSONArray(listOf("heading", "detailedPrompt")))
                                        )
                                )
                        )
                        .put("required", JSONArray(listOf("replyHindi")))
                )
            )

            // 16. switch_to_execute_mode (PLAN_MODE ONLY — strictly after explicit user permission)
            arr.put(
                fnDecl(
                    name = "switch_to_execute_mode",
                    description = "PLAN_MODE ONLY: Switch Task Mode into silent Execute Mode ONLY AFTER the user explicitly tells you to switch or execute.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("replyHindi"))
                )
            )

            // 17. switch_to_normal_mode (PLAN_MODE or EXECUTE_MODE)
            arr.put(
                fnDecl(
                    name = "switch_to_normal_mode",
                    description = "Switch back to Normal AI chat mode when the user explicitly asks to leave Task Mode.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("replyHindi"))
                )
            )

            // 18. switch_to_plan_mode (EXECUTE_MODE -> PLAN_MODE)
            arr.put(
                fnDecl(
                    name = "switch_to_plan_mode",
                    description = "Return from silent Execute Mode back to Plan Mode (pure-TEXT Flash planning) when requested by the user.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("replyHindi"))
                )
            )

            // 19. music_control (in-app background music + offline downloads)
            arr.put(
                fnDecl(
                    name = "music_control",
                    description = "Play, search, download offline, pause, resume, skip, stop, or list music directly inside TapMind in the background (without opening YouTube/Spotify externally). Always pass clean Romanized song title, artist, and mood/genre criteria.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("action", JSONObject().put("type", "STRING").put("description", "One of: play_music, search_music, download_music, pause_music, resume_music, stop_music, next_track, previous_track, list_offline_music, delete_offline_music, music_status"))
                                .put("query", JSONObject().put("type", "STRING").put("description", "Clean Romanized song title or keywords (optional for transport actions)."))
                                .put("artist", JSONObject().put("type", "STRING").put("description", "Optional singer/artist name for exact or same-artist match."))
                                .put("criteria", JSONObject().put("type", "STRING").put("description", "Optional mood/genre/language/era criteria e.g. 'hindi sad', 'punjabi', 'bhajan', '90s romantic', 'lofi'."))
                        )
                        .put("required", JSONArray().put("action"))
                )
            )

            // 20. virtual_browser_open (selective background sandbox)
            arr.put(
                fnDecl(
                    name = "virtual_browser_open",
                    description = "SELECTIVE BACKGROUND VIRTUAL BROWSER: Open a webpage or search in TapMind's background WebView sandbox ONLY when silent background web reading/research is helpful or requested by user (never for banking/UPI/login flows — use real Chrome for those).",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("url", JSONObject().put("type", "STRING").put("description", "Full https:// URL, domain, or search phrase"))
                        )
                        .put("required", JSONArray().put("url"))
                )
            )

            // 21. virtual_browser_inspect
            arr.put(
                fnDecl(
                    name = "virtual_browser_inspect",
                    description = "Read current URL, title, readable text, warnings (CAPTCHA_DETECTED/LOGIN_REQUIRED), and indexed interactive elements from the active Virtual Browser.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject())
                )
            )

            // 22. virtual_browser_action
            arr.put(
                fnDecl(
                    name = "virtual_browser_action",
                    description = "Interact inside the background Virtual Browser (click, type, scroll, back, forward, reload, wait) using elementIndex or cssSelector.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("action", JSONObject().put("type", "STRING").put("description", "One of: click, type, scroll, back, forward, reload, wait"))
                                .put("elementIndex", JSONObject().put("type", "INTEGER"))
                                .put("cssSelector", JSONObject().put("type", "STRING"))
                                .put("text", JSONObject().put("type", "STRING"))
                                .put("pressEnter", JSONObject().put("type", "BOOLEAN"))
                                .put("direction", JSONObject().put("type", "STRING").put("description", "UP, DOWN, TOP, BOTTOM"))
                                .put("scrollPixels", JSONObject().put("type", "INTEGER"))
                        )
                        .put("required", JSONArray().put("action"))
                )
            )

            // 23. virtual_browser_screenshot
            arr.put(
                fnDecl(
                    name = "virtual_browser_screenshot",
                    description = "Capture a visual bitmap screenshot of the active background Virtual Browser page when visual inspection helps.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject())
                )
            )

            // 24. virtual_browser_close
            arr.put(
                fnDecl(
                    name = "virtual_browser_close",
                    description = "Close and reset the background Virtual Browser session cleanly.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject())
                )
            )

            return arr
        }
    }
}
