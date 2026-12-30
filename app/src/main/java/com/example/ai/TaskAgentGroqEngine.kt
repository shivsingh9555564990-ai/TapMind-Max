package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Ultra-Fast 100% Groq REST Engine for **Task Mode** (implements [LiveAgentPipe]).
 *
 * Key features:
 * - ZERO Gemini, ZERO WebSocket, ZERO AUDIO downloads, ZERO 1 FPS video spam!
 * - Uses STRICTLY the user's dynamically selected Groq model (`preferredModel` from Settings — NO hardcoded model lock!).
 * - HTTP/2 Keep-Alive pooled connection with fail-fast mobile timeouts + multi-key automatic failover.
 * - Full 13-tool OpenAI-compatible function calling including on-demand skills:
 *   `inspect_screen_vision`, `check_installed_apps`, `inspect_app`, `web_search_live`,
 *   `execute_actions`, `wait_and_watch`, `request_upfront_inputs`, `finish_task`,
 *   `pause_for_user`, `chat_reply`, `place_call`, `send_sms_message`, `device_clipboard`.
 * - Smart Vision Bridge: When AI invokes `inspect_screen_vision`, attaches the JPEG screenshot directly if the
 *   selected model supports vision; if the selected model is text-only and rejects image_url, automatically runs
 *   a 1-shot visual description using Groq's vision model (`meta-llama/llama-4-scout-17b-16e-instruct`) and feeds
 *   the visual analysis straight back to the user's selected model!
 */
class TaskAgentGroqEngine(
    apiKeys: List<String>,
    selectedKeyIndex: Int = 0,
    preferredModel: String = AiProviderConfigStore.resolveEndpoint().selectedModel,
    private val onActiveKeyRotated: (Int) -> Unit = {}
) : LiveAgentPipe {

    private val cleanKeys: List<String> = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
    private val mutex = Mutex()
    private val deadKeyIndices = mutableSetOf<Int>()

    private data class CompactTurnMemory(
        val userObservation: String,
        val assistantSummary: String
    )

    private val recentTurns = ArrayDeque<CompactTurnMemory>()

    @Volatile
    private var activeKeyIndex: Int = if (cleanKeys.isEmpty()) 0 else selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)

    @Volatile
    private var activeWorkingModel: String = preferredModel.trim()

    val connectedModel: String
        get() = activeWorkingModel

    @Volatile
    var onLiveSearchStatus: ((String) -> Unit)? = null

    @Volatile
    var onCheckInstalledApps: (suspend (query: String) -> String)? = null

    @Volatile
    var onInspectScreenVision: (suspend (reason: String) -> Pair<Bitmap?, String>)? = null

    @Volatile
    var onInspectAppDeepXRay: (suspend (appNameOrPackage: String) -> String)? = null

    override val pipeLabel: String
        get() = "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(activeWorkingModel)}"

    @Volatile
    override var connectLatencyMs: Long = 0L
        private set

    @Volatile
    override var totalLiveTurns: Int = 0
        private set

    @Volatile
    override var isConnected: Boolean = false
        private set

    // Vision is strictly ON-DEMAND via `inspect_screen_vision` — ZERO 1 FPS video spam!
    override val supportsLiveVideoStream: Boolean = false

    override suspend fun pushLiveVideoFrame(jpegBytes: ByteArray) {
        // Intentionally disabled; vision is captured strictly on demand when AI calls `inspect_screen_vision`.
    }

    override suspend fun connect(): Long = mutex.withLock {
        if (cleanKeys.isEmpty()) {
            throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
        }
        activeWorkingModel = TapMindDirectAiFallback.resolveActiveGroqModelOrFetchLive()
        deadKeyIndices.clear()
        isConnected = true
        connectLatencyMs = 1L
        return@withLock connectLatencyMs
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
        recentTurns.clear()
        val compactApps = installedAppsSummary.take(MAX_APPS_CHARS)
        val compactUi = screenUiCompact.take(MAX_SCREEN_CHARS)
        val isLightweightChatTurn = compactUi.isBlank() && compactApps.isBlank() && screenshotBitmap == null
        val initialText = if (isLightweightChatTurn) {
            buildString {
                append("USER_COMMAND: \"$goal\"\n")
                if (recentChatContext.isNotBlank()) append("RECENT_CHAT:\n${recentChatContext.take(4000)}\n")
                append("INSTRUCTION: Answer naturally & quickly in clean Hindi/Hinglish/English using `chat_reply(replyHindi)` (or call `web_search_live(query)` first if live news/facts are needed). Do NOT create UI milestones for normal chat.")
            }
        } else {
            buildString {
                append("USER_COMMAND: \"$goal\"\n")
                append("CURRENT_APP: $currentPackage | PLAY_STORE: $isPlayStoreInstalled\n")
                if (recentChatContext.isNotBlank()) append("RECENT_CHAT:\n${recentChatContext.take(4000)}\n")
                if (savedFieldsSummary.isNotBlank()) append("SAVED_USER_FIELDS:\n${savedFieldsSummary.take(8000)}\n")
                if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP:\n${liveOtpsAndNotifs.take(4000)}\n")
                if (compactApps.isNotBlank()) append("INSTALLED_APPS:\n$compactApps\n")
                append("CURRENT_SCREEN_UI:\n$compactUi\n")
                append("INSTRUCTION: Call ONE tool right now: chat_reply | request_upfront_inputs | check_installed_apps | inspect_screen_vision | inspect_app | execute_actions (include ordered `milestones` + `successCriteria` for multi-step UI tasks) | place_call | send_sms_message | device_clipboard | web_search_live | wait_and_watch.")
            }
        }

        return@withLock executeGroqTaskTurnLocked(
            goal = goal,
            stepNumber = 1,
            currentObservationText = initialText,
            screenshotBitmap = screenshotBitmap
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
        val updateText = buildString {
            append("ORIGINAL_USER_GOAL: \"$goal\"\n")
            append("STEP #$stepNumber | APP: $currentPackage | MECH_OK: $lastStepSucceeded\n")
            append("GROUND_TRUTH_DIFF: ${lastActionOutcome.take(4000)}\n")
            if (checklistProgress.isNotBlank()) append("LIVE_PLAN_CHECKLIST:\n${checklistProgress.take(6000)}\n")
            if (loopWarning.isNotBlank()) append("STUCK_ALERT: ${loopWarning.take(1500)}\n")
            if (failedElementsBlacklist.isNotEmpty()) {
                append("AVOID_FAILED: ${failedElementsBlacklist.joinToString(", ")}\n")
            }
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP: ${liveOtpsAndNotifs.take(4000)}\n")
            if (installedAppsSummaryIfNeeded.isNotBlank()) {
                append("INSTALLED_APPS:\n${installedAppsSummaryIfNeeded.take(MAX_APPS_CHARS)}\n")
            }
            append("LIVE_SCREEN_UI:\n${screenUiCompact.take(MAX_SCREEN_CHARS)}\n")
            append("VERIFY FIRST: Check GROUND_TRUTH_DIFF + LIVE_SCREEN_UI, set lastStepVerified + verificationNote, mark completedMilestoneIndex only if visibly done, freely addMilestones/removeMilestoneIndices, or finish_task only with visible verificationEvidence.")
        }

        return@withLock executeGroqTaskTurnLocked(
            goal = goal,
            stepNumber = stepNumber,
            currentObservationText = updateText,
            screenshotBitmap = screenshotBitmap
        )
    }

    private suspend fun executeGroqTaskTurnLocked(
        goal: String,
        stepNumber: Int,
        currentObservationText: String,
        screenshotBitmap: Bitmap?
    ): LiveTurnDecision = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        var lastErr: Throwable? = null

        val liveEndpointModel = TapMindDirectAiFallback.resolveActiveGroqModelOrFetchLive()
        activeWorkingModel = liveEndpointModel
        var modelId = activeWorkingModel
        var recoveredUnavailableModel = false

        val orderedKeyIndices = buildOrderedKeyIndices()
        if (orderedKeyIndices.isEmpty()) {
            throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
        }

        val candidateKeys = orderedKeyIndices
            .filterNot { deadKeyIndices.contains(it) }
            .ifEmpty { orderedKeyIndices }

        for (keyIdx in candidateKeys) {
            val apiKey = cleanKeys[keyIdx]
            var retrySameKeyWithRecoveredModel = true
            while (retrySameKeyWithRecoveredModel) {
                retrySameKeyWithRecoveredModel = false
                try {
                    val decision = runSingleKeyGroqTurn(
                        apiKey = apiKey,
                        modelId = modelId,
                        keyIdx = keyIdx,
                        goal = goal,
                        stepNumber = stepNumber,
                        currentObservationText = currentObservationText,
                        screenshotBitmap = screenshotBitmap,
                        t0 = t0
                    )
                    if (keyIdx != activeKeyIndex) {
                        activeKeyIndex = keyIdx
                        onActiveKeyRotated(keyIdx)
                    }
                    isConnected = true
                    recordTurnMemory(currentObservationText, decision)
                    return@withContext decision
                } catch (ce: CancellationException) {
                    throw ce
                } catch (httpErr: TapMindDirectAiFallback.GroqHttpException) {
                    lastErr = httpErr
                    if (TapMindDirectAiFallback.isModelUnavailableError(httpErr) && !recoveredUnavailableModel) {
                        val replacement = TapMindDirectAiFallback.recoverLiveModelAfterModelNotFound(apiKey, modelId)
                        if (!replacement.isNullOrBlank()) {
                            modelId = replacement
                            activeWorkingModel = replacement
                            recoveredUnavailableModel = true
                            com.example.agent.AgentRuntimeState.update {
                                it.copy(activeModel = AiProviderConfigStore.current().shortBadgeLabel())
                            }
                            retrySameKeyWithRecoveredModel = true
                            continue
                        }
                    }
                    if (httpErr.statusCode == 401 || httpErr.statusCode == 403) {
                        deadKeyIndices.add(keyIdx)
                    }
                    Log.w(TAG, "Task Mode Groq ($modelId) failed on Key#${keyIdx + 1}: ${httpErr.message}")
                    delay(200L)
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Task Mode Groq ($modelId) failed on Key#${keyIdx + 1}: ${t.message}")
                    delay(200L)
                }
            }
        }

        isConnected = false
        throw IllegalStateException(
            "Task Mode Groq ($modelId) failed across ${cleanKeys.size} key(s): ${lastErr?.message ?: "Connection error"}",
            lastErr
        )
    }

    private suspend fun runSingleKeyGroqTurn(
        apiKey: String,
        modelId: String,
        keyIdx: Int,
        goal: String,
        stepNumber: Int,
        currentObservationText: String,
        screenshotBitmap: Bitmap?,
        t0: Long
    ): LiveTurnDecision {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT))

        // Inject compact recent turns so Step 15 is as fast as Step 1!
        for (mem in recentTurns) {
            messages.put(JSONObject().put("role", "user").put("content", mem.userObservation))
            messages.put(JSONObject().put("role", "assistant").put("content", mem.assistantSummary))
        }

        // Attach screenshot ONLY if explicitly provided AND model supports vision
        val b64Img = if (screenshotBitmap != null && isVisionCapableGroqModel(modelId)) {
            encodeBitmapJpeg(screenshotBitmap)
        } else null

        if (!b64Img.isNullOrBlank()) {
            messages.put(
                JSONObject()
                    .put("role", "user")
                    .put(
                        "content",
                        JSONArray()
                            .put(JSONObject().put("type", "text").put("text", currentObservationText))
                            .put(
                                JSONObject()
                                    .put("type", "image_url")
                                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64Img"))
                            )
                    )
            )
        } else {
            messages.put(JSONObject().put("role", "user").put("content", currentObservationText))
        }

        val toolsArray = buildTaskOpenAiToolsArray()
        var allowTools = true
        var nudged = false

        // Up to 5 mid-turn skill rounds (e.g., check_installed_apps -> inspect_screen_vision -> web_search_live -> execute_actions)
        for (round in 0..5) {
            val reqBody = JSONObject().apply {
                put("model", modelId)
                put("messages", messages)
                put("temperature", 0.25)
                put("stream", false)
                if (allowTools) {
                    put("tools", toolsArray)
                    put("tool_choice", "auto")
                }
            }

            val respJson = try {
                TapMindDirectAiFallback.executeGroqChatCompletion(
                    client = TapMindDirectAiFallback.restHttpClient,
                    apiKey = apiKey,
                    requestBodyJson = reqBody.toString()
                )
            } catch (httpErr: TapMindDirectAiFallback.GroqHttpException) {
                // Recovery #1: If Groq returns tool_use_failed with failed_generation containing usable JSON, parse it!
                if (httpErr.statusCode == 400 && httpErr.rawBody.contains("tool_use_failed", ignoreCase = true)) {
                    val failedGen = runCatching {
                        JSONObject(httpErr.rawBody).optJSONObject("error")?.optString("failed_generation").orEmpty()
                    }.getOrDefault("")
                    val rttNow = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    val tagNow = "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} (Key#${keyIdx + 1} • ${rttNow}ms)"
                    val rescued = tryParseInlineJsonResponse(failedGen, rttNow, stepNumber, tagNow)
                    if (rescued != null) {
                        totalLiveTurns++
                        return rescued
                    }
                    // Retry once with strict JSON-only fallback if tool call XML formatting failed on this model
                    if (allowTools) {
                        allowTools = false
                        messages.put(
                            JSONObject()
                                .put("role", "user")
                                .put(
                                    "content",
                                    "Respond ONLY with a single raw JSON object for your next action, e.g. " +
                                        "{\"actions\":[{\"action\":\"CLICK\",\"elementId\":1,\"targetLabel\":\"...\"}],\"thought\":\"...\",\"spokenHindi\":\"...\"} " +
                                        "or {\"replyHindi\":\"...\"} or {\"waitSeconds\":5,\"waitUntilText\":\"...\",\"reasonHindi\":\"...\"}."
                                )
                        )
                        continue
                    }
                }
                // Recovery #2: If selected model doesn't support OpenAI tools at all
                if (httpErr.statusCode == 400 && allowTools &&
                    (httpErr.rawBody.contains("tools", ignoreCase = true) ||
                        httpErr.rawBody.contains("function", ignoreCase = true))
                ) {
                    allowTools = false
                    messages.put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "content",
                                "Respond ONLY with a single raw JSON object: either " +
                                    "{\"actions\":[{\"action\":\"OPEN_APP|CLICK|TYPE|SCROLL|TAP_XY|BACK|HOME|WAIT\",\"elementId\":1,\"targetLabel\":\"...\",\"text\":\"...\",\"appNameOrPackage\":\"...\"}],\"thought\":\"...\",\"spokenHindi\":\"...\",\"milestones\":[...]} " +
                                    "or {\"replyHindi\":\"...\"} or {\"summaryHindi\":\"...\",\"verificationEvidence\":\"...\",\"isGoalComplete\":true}."
                            )
                    )
                    continue
                }
                throw httpErr
            }

            val parsed = TapMindDirectAiFallback.parseGroqChatResponse(respJson)

            if (parsed.toolCalls.isNotEmpty()) {
                val firstTc = parsed.toolCalls.first()
                val fnObj = firstTc.optJSONObject("function")
                val fnName = fnObj?.optString("name").orEmpty()
                val rawArgs = fnObj?.optString("arguments").orEmpty().ifBlank { "{}" }
                val argsMap = runCatching {
                    jsonParser.parseToJsonElement(rawArgs).jsonObject
                }.getOrElse { JsonObject(emptyMap()) }

                // Check if ALL tool calls in this message are in-turn info/skill lookups
                val isSkillLookup = isMidTurnSkillTool(fnName)
                if (isSkillLookup && round < 5) {
                    if (parsed.rawAssistantMessage != null) {
                        messages.put(parsed.rawAssistantMessage)
                    }
                    var attachedVisionImageDataUrl: String? = null
                    for (tc in parsed.toolCalls) {
                        val callId = tc.optString("id").ifBlank { "task_skill_${stepNumber}_$round" }
                        val tcFn = tc.optJSONObject("function")
                        val tcName = tcFn?.optString("name").orEmpty()
                        val tcArgsStr = tcFn?.optString("arguments").orEmpty().ifBlank { "{}" }
                        val tcArgs = runCatching { JSONObject(tcArgsStr) }.getOrDefault(JSONObject())

                        val (toolResultStr, visionUrl) = executeMidTurnSkill(
                            apiKey = apiKey,
                            selectedModel = modelId,
                            fnName = tcName,
                            args = tcArgs,
                            goal = goal
                        )
                        if (!visionUrl.isNullOrBlank()) {
                            attachedVisionImageDataUrl = visionUrl
                        }
                        messages.put(
                            JSONObject()
                                .put("role", "tool")
                                .put("tool_call_id", callId)
                                .put("content", toolResultStr)
                        )
                    }

                    // If selected model natively supports vision and we captured a screenshot, pass image_url cleanly
                    if (!attachedVisionImageDataUrl.isNullOrBlank() && isVisionCapableGroqModel(modelId)) {
                        messages.put(
                            JSONObject()
                                .put("role", "user")
                                .put(
                                    "content",
                                    JSONArray()
                                        .put(JSONObject().put("type", "text").put("text", "Here is the on-demand screenshot you requested. Now call your next action tool."))
                                        .put(
                                            JSONObject()
                                                .put("type", "image_url")
                                                .put("image_url", JSONObject().put("url", attachedVisionImageDataUrl))
                                        )
                                )
                        )
                    }
                    continue
                }

                // Action / terminal tool call -> return LiveTurnDecision immediately!
                totalLiveTurns++
                val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                val modelTag = "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} (Key#${keyIdx + 1} • ${rtt}ms)"
                return LivePipeProtocol.parseToolCallToLiveTurn(
                    toolName = fnName,
                    args = argsMap,
                    roundTripMs = rtt,
                    stepNumber = stepNumber,
                    modelTag = modelTag,
                    batchPrefix = "GroqTask"
                )
            }

            // No tool_calls returned — try inline JSON parse or handle pure chat / single nudge
            val combined = parsed.text
            val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val modelTag = "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} (Key#${keyIdx + 1} • ${rtt}ms)"

            val inlineTurn = tryParseInlineJsonResponse(combined, rtt, stepNumber, modelTag)
            if (inlineTurn != null) {
                totalLiveTurns++
                return inlineTurn
            }

            if (stepNumber == 1 && combined.isNotBlank() && LivePipeProtocol.isLikelyPureConversationalGoal(goal)) {
                totalLiveTurns++
                return LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Groq conversational reply",
                        action = AgentActionType.DONE,
                        isGoalComplete = true,
                        spokenHindi = combined,
                        modelUsed = modelTag
                    ),
                    roundTripMs = rtt,
                    isConversationalChatOnly = true,
                    chatReplyHindi = combined,
                    modelUsed = modelTag
                )
            }

            if (!nudged && round < 5) {
                nudged = true
                if (combined.isNotBlank()) {
                    messages.put(JSONObject().put("role", "assistant").put("content", combined))
                }
                val nudgeMsg = if (stepNumber <= 1) {
                    "Do NOT reply with plain text only! Call `execute_actions`, `check_installed_apps`, `inspect_screen_vision`, `web_search_live`, `wait_and_watch`, `request_upfront_inputs`, or `chat_reply` NOW."
                } else {
                    "Do NOT reply with plain text only! Based on the latest step observation, call `execute_actions`, `inspect_screen_vision`, `web_search_live`, `wait_and_watch`, `pause_for_user`, or `finish_task` NOW."
                }
                messages.put(JSONObject().put("role", "user").put("content", nudgeMsg))
                continue
            }

            totalLiveTurns++
            return if (stepNumber == 1 && combined.isNotBlank() && LivePipeProtocol.isLikelyPureConversationalGoal(goal)) {
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Groq reply",
                        action = AgentActionType.DONE,
                        isGoalComplete = true,
                        spokenHindi = combined,
                        modelUsed = modelTag
                    ),
                    roundTripMs = rtt,
                    isConversationalChatOnly = true,
                    chatReplyHindi = combined,
                    modelUsed = modelTag
                )
            } else {
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = combined.ifBlank { "Re-observing screen to continue active step" },
                        action = AgentActionType.WAIT,
                        waitSeconds = 1,
                        modelUsed = modelTag
                    ),
                    roundTripMs = rtt,
                    modelUsed = modelTag
                )
            }
        }

        val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        val modelTag = "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} (Key#${keyIdx + 1} • ${rtt}ms)"
        return LiveTurnDecision(
            decision = AgentActionDecision(
                thought = "Re-observing screen to continue active step",
                action = AgentActionType.WAIT,
                waitSeconds = 1,
                modelUsed = modelTag
            ),
            roundTripMs = rtt,
            modelUsed = modelTag
        )
    }

    private fun isMidTurnSkillTool(fnName: String): Boolean {
        val lower = fnName.lowercase()
        return lower == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
            lower == "google_search" ||
            lower == "check_installed_apps" ||
            lower == "inspect_screen_vision" ||
            lower == "inspect_app"
    }

    private suspend fun executeMidTurnSkill(
        apiKey: String,
        selectedModel: String,
        fnName: String,
        args: JSONObject,
        goal: String
    ): Pair<String, String?> {
        val lower = fnName.lowercase()
        return when {
            lower == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH || lower == "google_search" -> {
                val query = args.optString("query").trim().ifBlank { goal }
                onLiveSearchStatus?.invoke("🌐 Live Google Search: $query...")
                val searchRes = TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                onLiveSearchStatus?.invoke("")
                JSONObject()
                    .put("status", if (searchRes.succeeded) "ok" else "error")
                    .put("query", query)
                    .put("results", searchRes.toToolPayloadText())
                    .toString() to null
            }

            lower == "check_installed_apps" -> {
                val query = args.optString("query").trim()
                val lookupResult = runCatching {
                    onCheckInstalledApps?.invoke(query) ?: "App lookup handler unavailable."
                }.getOrElse { "Lookup error: ${it.message}" }
                JSONObject()
                    .put("status", "ok")
                    .put("query", query)
                    .put("result", lookupResult)
                    .toString() to null
            }

            lower == "inspect_app" -> {
                val targetApp = args.optString("appNameOrPackage").trim()
                val xrayResult = runCatching {
                    onInspectAppDeepXRay?.invoke(targetApp) ?: "App X-Ray unavailable."
                }.getOrElse { "X-Ray error: ${it.message}" }
                JSONObject()
                    .put("status", "ok")
                    .put("app", targetApp)
                    .put("xray", xrayResult)
                    .toString() to null
            }

            lower == "inspect_screen_vision" -> {
                val reason = args.optString("reason").trim()
                onLiveSearchStatus?.invoke("👁️ Vision Skill: स्क्रीन देख रहा हूँ...")
                val (visionBmp, visionSummary) = runCatching {
                    onInspectScreenVision?.invoke(reason) ?: (null to "Vision capture unavailable.")
                }.getOrElse { null to "Vision error: ${it.message}" }
                onLiveSearchStatus?.invoke("")

                try {
                    val visionB64 = encodeBitmapJpeg(visionBmp)
                    if (visionB64.isNullOrBlank()) {
                        JSONObject()
                            .put("status", "text_only")
                            .put("note", visionSummary)
                            .toString() to null
                    } else if (isVisionCapableGroqModel(selectedModel)) {
                        // Selected model natively accepts image_url!
                        JSONObject()
                            .put("status", "screenshot_attached")
                            .put("note", visionSummary)
                            .toString() to "data:image/jpeg;base64,$visionB64"
                    } else {
                        // Selected model is text-only: run fast Groq Vision Bridge helper and return rich visual coordinates/description!
                        val visualAnalysis = describeScreenshotWithGroqVisionHelper(
                            apiKey = apiKey,
                            b64Jpeg = visionB64,
                            reason = reason,
                            goal = goal
                        )
                        JSONObject()
                            .put("status", "visual_analysis_ready")
                            .put("note", visionSummary)
                            .put("visualDescription", visualAnalysis)
                            .toString() to null
                    }
                } finally {
                    runCatching { visionBmp?.recycle() }
                }
            }

            else -> JSONObject().put("status", "unsupported_skill").toString() to null
        }
    }

    private fun describeScreenshotWithGroqVisionHelper(
        apiKey: String,
        b64Jpeg: String,
        reason: String,
        goal: String
    ): String {
        val visionPrompt = buildString {
            appendLine("Describe this Android phone screenshot precisely for an automation agent.")
            appendLine("User goal: $goal")
            if (reason.isNotBlank()) appendLine("Specific thing to inspect: $reason")
            appendLine("List all visible icons, unlabeled buttons, popups, thumbnails, and their approximate normalized (x, y) coordinates from 0 to 1000 (top-left=0,0; bottom-right=1000,1000). Be crisp and accurate.")
        }
        val liveVisionModel = AiProviderConfigStore.current().groqProfile.cachedFetchedModels
            .firstOrNull { isVisionCapableGroqModel(it) }
            ?: return "No vision-capable model available in live Groq models list; rely on Accessibility UI tree."

        val body = JSONObject()
            .put("model", liveVisionModel)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "content",
                            JSONArray()
                                .put(JSONObject().put("type", "text").put("text", visionPrompt))
                                .put(
                                    JSONObject()
                                        .put("type", "image_url")
                                        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64Jpeg"))
                                )
                        )
                )
            )
            .put("temperature", 0.1)
            .put("stream", false)

        return runCatching {
            val resp = TapMindDirectAiFallback.executeGroqChatCompletion(
                client = TapMindDirectAiFallback.restHttpClient,
                apiKey = apiKey,
                requestBodyJson = body.toString()
            )
            TapMindDirectAiFallback.parseGroqChatResponse(resp).text.ifBlank {
                "Vision inspection completed with no extra visual overlay details."
            }
        }.getOrElse { err ->
            "Vision helper unavailable (${err.message}); rely on Accessibility UI tree."
        }
    }

    private fun recordTurnMemory(rawObservation: String, decision: LiveTurnDecision) {
        val compactObs = LivePipeProtocol.compactHistoricalScreenText(rawObservation)
        val summary = buildString {
            append("Action=${decision.decision.action.name}")
            decision.decision.targetLabel?.takeIf { it.isNotBlank() }?.let { append(" target='$it'") }
            decision.decision.appNameOrPackage?.takeIf { it.isNotBlank() }?.let { append(" app='$it'") }
            if (decision.decision.thought.isNotBlank()) {
                append(" | ${decision.decision.thought.take(220)}")
            }
        }
        recentTurns.addLast(CompactTurnMemory(compactObs, summary))
        while (recentTurns.size > MAX_HISTORY_TURNS) {
            recentTurns.removeFirst()
        }
    }

    private fun tryParseInlineJsonResponse(
        textReply: String,
        rtt: Long,
        stepNumber: Int,
        modelTag: String
    ): LiveTurnDecision? {
        if (!textReply.contains("{") || !textReply.contains("}")) return null
        val cleaned = SuperAvonAiClient.extractJsonString(textReply)
        val parsedObj = runCatching { jsonParser.parseToJsonElement(cleaned).jsonObject }.getOrNull() ?: return null
        if (parsedObj["waitSeconds"] != null) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "wait_and_watch",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GroqTask"
            )
        }
        if (parsedObj["actions"] is JsonArray) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "execute_actions",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GroqTask"
            )
        }
        if (parsedObj["fields"] is JsonArray) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "request_upfront_inputs",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GroqTask"
            )
        }
        if (parsedObj["summaryHindi"] != null && parsedObj["actions"] == null) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "finish_task",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GroqTask"
            )
        }
        if (parsedObj["replyHindi"] != null && parsedObj["actions"] == null) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "chat_reply",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GroqTask"
            )
        }
        return null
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
            bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()
    }

    override suspend fun close() = mutex.withLock {
        recentTurns.clear()
        isConnected = false
    }

    companion object {
        private const val TAG = "TaskAgentGroqEngine"
        private const val MAX_SCREEN_CHARS = 18_000
        private const val MAX_APPS_CHARS = 8_000
        private const val MAX_HISTORY_TURNS = 5

        private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

        val TASK_TOOL_NAMES: List<String> = listOf(
            "execute_actions",
            "wait_and_watch",
            "request_upfront_inputs",
            "finish_task",
            "pause_for_user",
            "chat_reply",
            "place_call",
            "send_sms_message",
            "device_clipboard",
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
            "check_installed_apps",
            "inspect_screen_vision",
            "inspect_app"
        )

        fun isVisionCapableGroqModel(modelId: String): Boolean {
            val lower = modelId.lowercase()
            return lower.contains("llama-4-scout") ||
                lower.contains("llama-4-maverick") ||
                lower.contains("vision")
        }

        private fun fnTool(name: String, description: String, parameters: JSONObject): JSONObject {
            return JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", name)
                        .put("description", description)
                        .put("parameters", parameters)
                )
        }

        internal fun buildTaskOpenAiToolsArray(): JSONArray {
            val arr = JSONArray()

            // 1. execute_actions
            arr.put(
                fnTool(
                    name = "execute_actions",
                    description = "Execute 1 or more ordered Android UI/device actions to advance the active task milestone.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("thought", JSONObject().put("type", "string").put("description", "Brief reasoning"))
                                .put("spokenHindi", JSONObject().put("type", "string").put("description", "Short natural Hindi status"))
                                .put("lastStepVerified", JSONObject().put("type", "boolean"))
                                .put("verificationNote", JSONObject().put("type", "string"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "integer"))
                                .put("successCriteria", JSONObject().put("type", "string"))
                                .put("planChangeReason", JSONObject().put("type", "string"))
                                .put("milestones", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                                .put("updatedMilestones", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                                .put("addMilestones", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                                .put("removeMilestoneIndices", JSONObject().put("type", "array").put("items", JSONObject().put("type", "integer")))
                                .put(
                                    "actions",
                                    JSONObject()
                                        .put("type", "array")
                                        .put(
                                            "items",
                                            JSONObject()
                                                .put("type", "object")
                                                .put(
                                                    "properties",
                                                    JSONObject()
                                                        .put("action", JSONObject().put("type", "string").put("description", "OPEN_APP|CLICK|LONG_CLICK|TYPE|SCROLL|SWIPE|TAP_XY|KEY_PRESS|OPEN_URL|OPEN_ACTIVITY|DIAL_NUMBER|SEND_SMS|SHARE_TEXT|CLIPBOARD_SET|CLIPBOARD_GET|MEDIA_CONTROL|SYSTEM_SETTINGS|DEVICE_UTILITY|PEEK_NOTIFICATIONS|INSPECT_APP|BACK|HOME|WAIT"))
                                                        .put("elementId", JSONObject().put("type", "integer"))
                                                        .put("targetLabel", JSONObject().put("type", "string"))
                                                        .put("targetViewIdName", JSONObject().put("type", "string"))
                                                        .put("text", JSONObject().put("type", "string"))
                                                        .put("phoneNumber", JSONObject().put("type", "string"))
                                                        .put("appNameOrPackage", JSONObject().put("type", "string"))
                                                        .put("activityName", JSONObject().put("type", "string"))
                                                        .put("intentAction", JSONObject().put("type", "string"))
                                                        .put("url", JSONObject().put("type", "string"))
                                                        .put("direction", JSONObject().put("type", "string"))
                                                        .put("scrollSteps", JSONObject().put("type", "integer"))
                                                        .put("x", JSONObject().put("type", "integer"))
                                                        .put("y", JSONObject().put("type", "integer"))
                                                        .put("x2", JSONObject().put("type", "integer"))
                                                        .put("y2", JSONObject().put("type", "integer"))
                                                        .put("durationMs", JSONObject().put("type", "integer"))
                                                        .put("pressEnter", JSONObject().put("type", "boolean"))
                                                        .put("waitSeconds", JSONObject().put("type", "integer"))
                                                        .put("waitUntilText", JSONObject().put("type", "string"))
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
                fnTool(
                    name = "wait_and_watch",
                    description = "Wait while screen loads, downloads, buffers, or awaits OTP. Auto-wakes early when waitUntilText appears.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("waitSeconds", JSONObject().put("type", "integer"))
                                .put("waitUntilText", JSONObject().put("type", "string"))
                                .put("reasonHindi", JSONObject().put("type", "string"))
                                .put("thought", JSONObject().put("type", "string"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "integer"))
                                .put("addMilestones", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                                .put("removeMilestoneIndices", JSONObject().put("type", "array").put("items", JSONObject().put("type", "integer")))
                                .put("planChangeReason", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray().put("waitSeconds"))
                )
            )

            // 3. request_upfront_inputs
            arr.put(
                fnTool(
                    name = "request_upfront_inputs",
                    description = "Ask user ONCE upfront for genuinely required missing personal details or documents (saved permanently).",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("reasonHindi", JSONObject().put("type", "string"))
                                .put(
                                    "fields",
                                    JSONObject()
                                        .put("type", "array")
                                        .put(
                                            "items",
                                            JSONObject()
                                                .put("type", "object")
                                                .put(
                                                    "properties",
                                                    JSONObject()
                                                        .put("key", JSONObject().put("type", "string"))
                                                        .put("labelHindi", JSONObject().put("type", "string"))
                                                        .put("placeholder", JSONObject().put("type", "string"))
                                                        .put("fieldType", JSONObject().put("type", "string"))
                                                )
                                                .put("required", JSONArray(listOf("key", "labelHindi")))
                                        )
                                )
                        )
                        .put("required", JSONArray(listOf("reasonHindi", "fields")))
                )
            )

            // 4. finish_task
            arr.put(
                fnTool(
                    name = "finish_task",
                    description = "Call ONLY when the user's goal is genuinely verified complete on screen.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("thought", JSONObject().put("type", "string"))
                                .put("summaryHindi", JSONObject().put("type", "string"))
                                .put("verificationEvidence", JSONObject().put("type", "string"))
                                .put("completedGoalCheck", JSONObject().put("type", "string"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "integer"))
                        )
                        .put("required", JSONArray(listOf("summaryHindi", "verificationEvidence")))
                )
            )

            // 5. pause_for_user
            arr.put(
                fnTool(
                    name = "pause_for_user",
                    description = "Pause strictly for biometric lock, visual CAPTCHA, or final UPI PIN payment.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("thought", JSONObject().put("type", "string"))
                                .put("pauseReasonHindi", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray().put("pauseReasonHindi"))
                )
            )

            // 6. chat_reply
            arr.put(
                fnTool(
                    name = "chat_reply",
                    description = "Reply directly in Hindi/Hinglish/English for general chat or questions that do not need phone UI control.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("replyHindi", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray().put("replyHindi"))
                )
            )

            // 7. place_call
            arr.put(
                fnTool(
                    name = "place_call",
                    description = "Open Phone Dialer pre-filled with a phone number or search contact name.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("phoneNumberOrName", JSONObject().put("type", "string"))
                                .put("thought", JSONObject().put("type", "string"))
                                .put("spokenHindi", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray().put("phoneNumberOrName"))
                )
            )

            // 8. send_sms_message
            arr.put(
                fnTool(
                    name = "send_sms_message",
                    description = "Open Android Messages composer pre-filled with recipient number(s) and message text.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("phoneNumber", JSONObject().put("type", "string"))
                                .put("messageText", JSONObject().put("type", "string"))
                                .put("thought", JSONObject().put("type", "string"))
                                .put("spokenHindi", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray(listOf("phoneNumber", "messageText")))
                )
            )

            // 9. device_clipboard
            arr.put(
                fnTool(
                    name = "device_clipboard",
                    description = "Read (GET) or write (SET) the Android clipboard.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("mode", JSONObject().put("type", "string").put("enum", JSONArray(listOf("GET", "SET"))))
                                .put("text", JSONObject().put("type", "string"))
                                .put("thought", JSONObject().put("type", "string"))
                                .put("spokenHindi", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray().put("mode"))
                )
            )

            // 10. web_search_live (On-demand mid-turn skill)
            arr.put(
                fnTool(
                    name = TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
                    description = "Search live Google News & Web for up-to-date facts, URLs, menus, prices, schedules, or news.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("query", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray().put("query"))
                )
            )

            // 11. check_installed_apps (On-demand mid-turn skill)
            arr.put(
                fnTool(
                    name = "check_installed_apps",
                    description = "Check if a specific app is installed on this phone and get its exact Android package name. Pass an app name like 'whatsapp' or 'all'.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("query", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray().put("query"))
                )
            )

            // 12. inspect_screen_vision (On-demand mid-turn skill)
            arr.put(
                fnTool(
                    name = "inspect_screen_vision",
                    description = "Capture and visually inspect a screenshot ONLY when UI text tree is insufficient (icon-only buttons, images, maps, charts, visual CAPTCHA, blank Canvas/WebView).",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("reason", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray().put("reason"))
                )
            )

            // 13. inspect_app (On-demand mid-turn Deep App X-Ray skill)
            arr.put(
                fnTool(
                    name = "inspect_app",
                    description = "On-demand Deep App X-Ray scanner: inspects an installed app's exported activities & internal screens ONLY when specifically needed.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("appNameOrPackage", JSONObject().put("type", "string"))
                        )
                        .put("required", JSONArray().put("appNameOrPackage"))
                )
            )

            return arr
        }
    }
}
