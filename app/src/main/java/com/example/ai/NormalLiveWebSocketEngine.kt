package com.example.ai

import android.content.Context
import android.util.Log
import com.example.agent.TranslatorDirection
import com.example.data.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class NormalLiveConnectInfo(
    val connected: Boolean,
    val modelName: String,
    val latencyMs: Long,
    val googleSearchEnabled: Boolean,
    val fallbackNote: String = ""
)

/**
 * Dedicated Non-Streaming Groq REST Engine for **Normal AI Mode**.
 *
 * Strictly optimized for instant real-mobile speed:
 * - Uses STRICTLY the user's dynamically selected Groq model (`AiProviderConfigStore.resolveEndpoint().selectedModel`).
 * - ZERO Gemini, ZERO WebSocket, ZERO streaming, ZERO audio modality downloads, ZERO hidden 2nd rescue call!
 * - Function calling (`web_search_live`, `app_control`, `save_memory`, `phone_utility`) with real in-app execution.
 * - Full complete response delivered in one shot.
 */
class NormalLiveWebSocketEngine(
    @Suppress("UNUSED_PARAMETER") private val context: Context,
    private val chatRepository: ChatRepository
) {
    private val sessionMutex = Mutex()
    private val turnMutex = Mutex()

    @Volatile
    private var activeModelName: String = AiProviderConfigStore.resolveEndpoint().selectedModel

    @Volatile
    private var activeGoogleSearchEnabled: Boolean = true

    @Volatile
    private var lastConnectLatencyMs: Long = 0L

    @Volatile
    private var isConnectedFlag: Boolean = false

    @Volatile
    private var activeTurnUsedGoogleSearch: Boolean = false

    @Volatile
    private var activeTurnSearchSucceeded: Boolean = false

    @Volatile
    var onLiveSearchStatus: ((String) -> Unit)? = null

    @Volatile
    var onPhoneUtilityCall: (suspend (action: String, minutes: Int?, label: String?, direction: String?) -> String)? = null

    @Volatile
    var onAppControlCall: (suspend (category: String, action: String, params: JSONObject) -> String)? = null

    @Volatile
    var onSaveMemoryCall: (suspend (key: String, value: String) -> Unit)? = null

    val isConnected: Boolean
        get() = isConnectedFlag

    val connectedModel: String
        get() = activeModelName

    val connectLatencyMs: Long
        get() = lastConnectLatencyMs

    val isGoogleSearchActive: Boolean
        get() = activeGoogleSearchEnabled

    private fun buildSystemPrompt(
        memoryContext: String,
        recentHistory: String,
        isFloatingOverlayTurn: Boolean = false,
        activeRunningTaskContext: String = "",
        isCustomBaseUrl: Boolean = false
    ): String {
        return buildString {
            appendLine("You are TapMind, created by Shiv Singh (mention only if asked) — fast Indian personal AI assistant.")
            if (isFloatingOverlayTurn) {
                appendLine("Reply in 1-2 short plain sentences (text only).")
            } else {
                appendLine("Reply clearly in Devanagari Hindi (or user's English/Hinglish), no markdown (*, #, backticks).")
            }
            if (isCustomBaseUrl) {
                appendLine("APP: Real tools are active inside TapMind. Never say you cannot control the phone, never mention sign-in or <ElicitationsGroup>. If native tool_calls is unavailable, emit `<tool_call>{\"name\":\"TOOL\",\"arguments\":{...}}</tool_call>`.")
            }
            appendLine("TOOLS (never fake actions without calling):")
            appendLine("- `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)`: live news, scores, weather, prices, facts.")
            appendLine("- `app_control(category, action, ...)`: recording, notes_pdf, sos, documents, band, memory_fields, music (play_music, search_music, download_music, pause_music, resume_music, stop_music, next_track, previous_track, list_offline_music, delete_offline_music, music_status), mode_nav (dispatch_to_task_mode, update_running_task, switch_to_task_mode, switch_to_normal_mode, open_app_tab, switch_translator, set_activation_mode, set_wake_word, new_normal_chat), direct_system (`direct_system_api` JSON: volume/brightness/dnd/ringer/torch/media/clipboard/info — never open Settings app), screen_highlight, utility (time/date/battery/timer/stop_alarm).")
            appendLine("MUSIC RULE (STRICT): Whenever user asks to play/download/find ANY song, singer, bhajan, mood, or genre, ALWAYS call `app_control(category=\"music\", action=\"play_music\", query=\"<clean Romanized song title/keywords>\", artist=\"<optional singer>\", criteria=\"<optional mood/genre/era/language e.g. hindi sad, punjabi, bhajan, 90s romantic, lofi>\")` inside TapMind — NEVER dispatch music to YouTube/Task Mode unless user explicitly asks for YouTube app! Report the exact track returned by the tool.")
            appendLine("- `save_memory(key, value)`: save lasting user facts.")
            appendLine("TASK HANDOFF: For phone app automation (WhatsApp, Chrome, calls, messages, WiFi/BT, or explicit YouTube), call `app_control(category=\"mode_nav\", action=\"dispatch_to_task_mode\", content=<goal, app, details>, label=<short title>)` — Gemini 4 Live executes it directly.")
            if (activeRunningTaskContext.isNotBlank()) {
                appendLine("RUNNING_TASK: ${activeRunningTaskContext.take(180)}")
            }
            if (memoryContext.isNotBlank()) {
                appendLine("MEMORIES:\n${memoryContext.take(700)}")
            }
            if (recentHistory.isNotBlank()) {
                appendLine("RECENT:\n${recentHistory.take(1400)}")
            }
        }
    }

    private fun buildOpenAiToolsArray(): JSONArray = buildNormalAiToolsJsonArray()

    /**
     * Marks Normal Mode (Groq Non-Streaming REST with user's selected model) ready immediately.
     */
    suspend fun connect(
        @Suppress("UNUSED_PARAMETER") forceReconnect: Boolean = false,
        @Suppress("UNUSED_PARAMETER") forceLiveWebSocket: Boolean = false
    ): NormalLiveConnectInfo = withContext(Dispatchers.IO) {
        sessionMutex.withLock {
            val endpoint = AiProviderConfigStore.resolveEndpoint()
            activeModelName = endpoint.selectedModel
            activeGoogleSearchEnabled = true

            if (endpoint.mode == AiProviderMode.GROQ_API && endpoint.apiKeys.isEmpty()) {
                isConnectedFlag = false
                return@withLock NormalLiveConnectInfo(
                    connected = false,
                    modelName = activeModelName,
                    latencyMs = 0L,
                    googleSearchEnabled = true,
                    fallbackNote = TapMindDirectAiFallback.missingSetupGuidanceHindi()
                )
            }
            if (endpoint.mode == AiProviderMode.GEMINI_API && endpoint.apiKeys.isEmpty()) {
                isConnectedFlag = false
                return@withLock NormalLiveConnectInfo(
                    connected = false,
                    modelName = activeModelName,
                    latencyMs = 0L,
                    googleSearchEnabled = true,
                    fallbackNote = TapMindDirectAiFallback.missingGeminiNormalSetupGuidanceHindi()
                )
            }

            val resolvedLiveModel = runCatching {
                TapMindDirectAiFallback.resolveActiveNormalEndpointModelOrFetchLive()
            }.getOrDefault(endpoint.selectedModel)
            activeModelName = resolvedLiveModel
            isConnectedFlag = true
            lastConnectLatencyMs = 1L
            return@withLock NormalLiveConnectInfo(
                connected = true,
                modelName = activeModelName,
                latencyMs = 1L,
                googleSearchEnabled = true
            )
        }
    }

    private fun providerDisplayName(mode: AiProviderMode): String = when (mode) {
        AiProviderMode.GEMINI_API -> "Gemini AI"
        AiProviderMode.CUSTOM_BASE_URL -> "SuperAvon"
        AiProviderMode.GROQ_API,
        AiProviderMode.GEMINI_TASK_LIVE,
        AiProviderMode.GEMINI_PLAN_MODE -> "Groq"
    }

    /**
     * Sends a single non-streaming request using the user's selected live model
     * (Groq API, Gemini REST API, or Custom Base URL) and returns the complete response.
     */
    suspend fun sendTurnAndAwaitReply(
        userMessage: String,
        translatorDirection: TranslatorDirection = TranslatorDirection.OFF,
        isFloatingOverlayTurn: Boolean = false,
        activeRunningTaskContext: String = "",
        onPartialText: (String) -> Unit = {}
    ): NormalAiTurnResult = withContext(Dispatchers.IO) {
        val cleanInput = userMessage.trim()
        val endpointNow = AiProviderConfigStore.resolveEndpoint()
        val providerTag = providerDisplayName(endpointNow.mode)
        if (cleanInput.isBlank()) {
            return@withContext NormalAiTurnResult(
                displayText = "कृपया कुछ बोलिए या लिखिए।",
                spokenText = "कृपया कुछ बोलिए या लिखिए।",
                modelUsed = "$providerTag ⚡ ${AiProviderConfig.shortModelDisplayName(endpointNow.selectedModel)}"
            )
        }

        turnMutex.withLock {
            val endpoint = AiProviderConfigStore.resolveEndpoint()
            val activeProviderName = providerDisplayName(endpoint.mode)
            if (endpoint.mode == AiProviderMode.GROQ_API && endpoint.apiKeys.isEmpty()) {
                throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
            }
            if (endpoint.mode == AiProviderMode.GEMINI_API && endpoint.apiKeys.isEmpty()) {
                throw IllegalStateException(TapMindDirectAiFallback.missingGeminiNormalSetupGuidanceHindi())
            }

            val orderedKeys: List<String> = if (endpoint.apiKeys.isEmpty()) {
                listOf("")
            } else {
                val activeIdx = endpoint.selectedKeyIndex.coerceIn(0, endpoint.apiKeys.lastIndex)
                buildList {
                    add(endpoint.apiKeys[activeIdx])
                    endpoint.apiKeys.forEachIndexed { idx, k -> if (idx != activeIdx) add(k) }
                }
            }

            var modelId = TapMindDirectAiFallback.resolveActiveNormalEndpointModelOrFetchLive()
            var recoveredUnavailableModel = false
            activeModelName = modelId
            activeTurnUsedGoogleSearch = false
            activeTurnSearchSucceeded = false

            val isTranslator = translatorDirection != TranslatorDirection.OFF
            val systemPrompt = if (isTranslator) {
                when (translatorDirection) {
                    TranslatorDirection.HI_TO_EN ->
                        "You are a fast voice translator. Translate the user's text strictly into natural English. Output ONLY the clean translation with zero extra notes or markdown."
                    TranslatorDirection.EN_TO_HI ->
                        "You are a fast voice translator. Translate the user's text strictly into natural Devanagari Hindi. Output ONLY the clean translation with zero extra notes or markdown."
                    TranslatorDirection.OFF -> ""
                }
            } else {
                val memoryContext = runCatching { chatRepository.getFormattedPersonalMemories(12) }.getOrDefault("")
                val recentHistory = runCatching { chatRepository.getRecentNormalConversationForAi(10) }.getOrDefault("")
                buildSystemPrompt(
                    memoryContext = memoryContext,
                    recentHistory = recentHistory,
                    isFloatingOverlayTurn = isFloatingOverlayTurn,
                    activeRunningTaskContext = activeRunningTaskContext,
                    isCustomBaseUrl = endpoint.mode == AiProviderMode.CUSTOM_BASE_URL
                )
            }

            val toolsArray = if (isTranslator) null else buildOpenAiToolsArray()
            val temperature = if (isTranslator) 0.2 else 0.45

            if (endpoint.mode == AiProviderMode.GEMINI_API) {
                return@withLock executeGeminiNormalTurn(
                    cleanInput = cleanInput,
                    orderedKeys = orderedKeys,
                    initialModelId = modelId,
                    systemPrompt = systemPrompt,
                    openAiToolsArray = toolsArray,
                    temperature = temperature,
                    isTranslator = isTranslator,
                    translatorDirection = translatorDirection,
                    activeProviderName = activeProviderName,
                    onPartialText = onPartialText
                )
            }

            var lastErr: Throwable? = null
            for (apiKey in orderedKeys) {
                val t0 = System.currentTimeMillis()
                try {
                    val messages = JSONArray().apply {
                        if (systemPrompt.isNotBlank()) {
                            put(JSONObject().put("role", "system").put("content", systemPrompt))
                        }
                        put(JSONObject().put("role", "user").put("content", cleanInput))
                    }

                    var finalRawText = ""
                    val endpointToolsKey = "${endpoint.baseUrl.lowercase()}|${modelId.lowercase()}"
                    var allowTools = toolsArray != null && endpointToolsKey !in normalEndpointsWithoutTools
                    var includeTemperature = true
                    var lastSearchRes: LiveGoogleSearchResult? = null
                    var compactSearchRetried = false
                    val searchToolMessageIndices = mutableListOf<Int>()

                    for (round in 0..3) {
                        val reqBody = JSONObject().apply {
                            put("model", modelId)
                            put("messages", messages)
                            if (includeTemperature) {
                                put("temperature", temperature)
                            }
                            put("stream", false)
                            if (allowTools && toolsArray != null) {
                                put("tools", toolsArray)
                                put("tool_choice", "auto")
                            }
                        }

                        val respJson = try {
                            TapMindDirectAiFallback.executeGroqChatCompletion(
                                client = TapMindDirectAiFallback.fastChatHttpClient,
                                apiKey = apiKey,
                                requestBodyJson = reqBody.toString(),
                                baseUrl = endpoint.baseUrl
                            )
                        } catch (httpErr: TapMindDirectAiFallback.GroqHttpException) {
                            // On Groq API, auto-recover stale/decommissioned models; on Custom Base URL, keep user's exact selected model intact.
                            if (endpoint.mode == AiProviderMode.GROQ_API &&
                                TapMindDirectAiFallback.isModelUnavailableError(httpErr) &&
                                !recoveredUnavailableModel
                            ) {
                                val replacement = TapMindDirectAiFallback.recoverLiveModelAfterModelNotFound(
                                    apiKey = apiKey,
                                    failedModelId = modelId,
                                    baseUrl = endpoint.baseUrl
                                )
                                if (!replacement.isNullOrBlank()) {
                                    modelId = replacement
                                    activeModelName = replacement
                                    recoveredUnavailableModel = true
                                    com.example.agent.AgentRuntimeState.update {
                                        it.copy(activeModel = AiProviderConfigStore.current().shortBadgeLabel())
                                    }
                                    continue
                                }
                            }
                            // If a model rejects tool_use_failed / tool_choice / OpenAI tools schema, retry cleanly without tools
                            if (allowTools &&
                                (httpErr.statusCode == 422 ||
                                    (endpoint.mode == AiProviderMode.CUSTOM_BASE_URL &&
                                        httpErr.statusCode in setOf(400, 422, 500, 502, 503)) ||
                                    (httpErr.statusCode == 400 &&
                                        (httpErr.rawBody.contains("tool", ignoreCase = true) ||
                                            httpErr.rawBody.contains("function", ignoreCase = true))))
                            ) {
                                Log.w(TAG, "$activeProviderName model $modelId rejected tool call (HTTP ${httpErr.statusCode}); retrying cleanly without tools")
                                if (endpoint.mode == AiProviderMode.CUSTOM_BASE_URL) {
                                    normalEndpointsWithoutTools.add(endpointToolsKey)
                                }
                                allowTools = false
                                continue
                            }
                            // Some reasoning models/proxies on Custom Base URL reject custom temperature values
                            if (endpoint.mode == AiProviderMode.CUSTOM_BASE_URL &&
                                !allowTools &&
                                includeTemperature &&
                                httpErr.statusCode == 400
                            ) {
                                Log.w(TAG, "$activeProviderName model $modelId rejected temperature (HTTP 400); retrying cleanly without temperature")
                                includeTemperature = false
                                continue
                            }
                            if ((httpErr.statusCode == 413 || httpErr.statusCode == 429) &&
                                lastSearchRes != null && lastSearchRes.succeeded
                            ) {
                                if (!compactSearchRetried) {
                                    compactSearchRetried = true
                                    allowTools = false
                                    val compactPayload = JSONObject()
                                        .put("status", "ok")
                                        .put("query", lastSearchRes.query)
                                        .put("results", lastSearchRes.toToolPayloadText(1300))
                                        .toString()
                                    for (idx in searchToolMessageIndices) {
                                        messages.optJSONObject(idx)?.put("content", compactPayload)
                                    }
                                    continue
                                }
                                finalRawText = lastSearchRes.summaryText
                                break
                            }
                            throw httpErr
                        } catch (ioErr: IOException) {
                            if (lastSearchRes != null && lastSearchRes.succeeded) {
                                if (!compactSearchRetried) {
                                    Log.w(TAG, "Groq timed out after live search (${ioErr.message}); retrying with compact 1300-char snippets")
                                    compactSearchRetried = true
                                    allowTools = false
                                    val compactPayload = JSONObject()
                                        .put("status", "ok")
                                        .put("query", lastSearchRes.query)
                                        .put("results", lastSearchRes.toToolPayloadText(1300))
                                        .toString()
                                    for (idx in searchToolMessageIndices) {
                                        messages.optJSONObject(idx)?.put("content", compactPayload)
                                    }
                                    continue
                                }
                                Log.w(TAG, "Groq retry still timed out; returning grounded live search summary directly")
                                finalRawText = lastSearchRes.summaryText
                                break
                            }
                            throw ioErr
                        }

                        val parsed = TapMindDirectAiFallback.parseGroqChatResponse(respJson)
                        val embeddedCalls = if (parsed.toolCalls.isEmpty() && !isTranslator) {
                            TapMindDirectAiFallback.extractEmbeddedToolCalls(
                                rawText = parsed.text,
                                allowedToolNames = NORMAL_EMBEDDED_TOOL_NAMES,
                                idPrefix = "normal_emb_$round"
                            )
                        } else {
                            emptyList()
                        }
                        val usedEmbeddedTools = parsed.toolCalls.isEmpty() && embeddedCalls.isNotEmpty()
                        val effectiveToolCalls: List<JSONObject> = if (parsed.toolCalls.isNotEmpty()) {
                            parsed.toolCalls
                        } else {
                            embeddedCalls.map { (callId, fnName, argsObj) ->
                                JSONObject()
                                    .put("id", callId)
                                    .put(
                                        "function",
                                        JSONObject()
                                            .put("name", fnName)
                                            .put("arguments", argsObj.toString())
                                    )
                            }
                        }

                        if (effectiveToolCalls.isNotEmpty() && round < 3) {
                            if (usedEmbeddedTools) {
                                messages.put(JSONObject().put("role", "assistant").put("content", parsed.text))
                            } else if (parsed.rawAssistantMessage != null) {
                                messages.put(parsed.rawAssistantMessage)
                            }
                            var ranWebSearchThisRound = false
                            val embeddedResultsBatch = mutableListOf<String>()
                            for (tc in effectiveToolCalls) {
                                val callId = tc.optString("id").ifBlank { "normal_call_$round" }
                                val fnObj = tc.optJSONObject("function")
                                val callName = fnObj?.optString("name").orEmpty()
                                val argsObj = runCatching {
                                    JSONObject(fnObj?.optString("arguments").orEmpty().ifBlank { "{}" })
                                }.getOrDefault(JSONObject())

                                val toolResultJson = when {
                                    callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                        callName == "google_search" -> {
                                        val query = argsObj.optString("query").trim().ifBlank { cleanInput }
                                        activeTurnUsedGoogleSearch = true
                                        ranWebSearchThisRound = true
                                        onLiveSearchStatus?.invoke("🌐 Live Google Search: $query...")
                                        runCatching { onPartialText("🌐 Google Search कर रहा हूँ: \"$query\"...") }
                                        val searchRes = withTimeoutOrNull(9_500L) {
                                            TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                                        } ?: LiveGoogleSearchResult(
                                            query = query,
                                            summaryText = "Live Google search timed out after 9.5 seconds.",
                                            succeeded = false,
                                            groundedViaWeb = false
                                        )
                                        lastSearchRes = searchRes
                                        activeTurnSearchSucceeded = searchRes.succeeded && searchRes.groundedViaWeb
                                        onLiveSearchStatus?.invoke("")
                                        JSONObject()
                                            .put("status", if (searchRes.succeeded) "ok" else "error")
                                            .put("query", query)
                                            .put("results", searchRes.toToolPayloadText(maxChars = 2500))
                                            .toString()
                                    }

                                    callName == "app_control" -> {
                                        val category = argsObj.optString("category").trim()
                                        val actionName = argsObj.optString("action").trim()
                                        val outcome = runCatching {
                                            onAppControlCall?.invoke(category, actionName, argsObj)
                                                ?: JSONObject()
                                                    .put("status", "error")
                                                    .put("message", "App control handler unavailable")
                                                    .toString()
                                        }.getOrElse { err ->
                                            JSONObject()
                                                .put("status", "error")
                                                .put("message", "Error: ${err.message ?: "Unknown"}")
                                                .toString()
                                        }
                                        if (outcome.trimStart().startsWith("{")) {
                                            outcome
                                        } else {
                                            JSONObject()
                                                .put("status", "ok")
                                                .put("category", category)
                                                .put("action", actionName)
                                                .put("result", outcome)
                                                .toString()
                                        }
                                    }

                                    callName == "phone_utility" -> {
                                        val utilAction = argsObj.optString("action").trim()
                                        val minutesArg = argsObj.takeIf { it.has("minutes") && !it.isNull("minutes") }
                                            ?.optInt("minutes")
                                        val labelArg = argsObj.optString("label").trim().takeIf { it.isNotBlank() }
                                        val dirArg = argsObj.optString("direction").trim().takeIf { it.isNotBlank() }
                                        val utilOutcome = runCatching {
                                            onPhoneUtilityCall?.invoke(utilAction, minutesArg, labelArg, dirArg)
                                                ?: "Utility handler unavailable"
                                        }.getOrElse { "Error: ${it.message}" }
                                        JSONObject()
                                            .put("status", "ok")
                                            .put("action", utilAction)
                                            .put("result", utilOutcome)
                                            .toString()
                                    }

                                    callName == "save_memory" -> {
                                        val memKey = argsObj.optString("key").trim()
                                        val memVal = argsObj.optString("value").trim()
                                        if (memKey.isNotBlank() && memVal.isNotBlank()) {
                                            runCatching { onSaveMemoryCall?.invoke(memKey, memVal) }
                                        }
                                        JSONObject()
                                            .put("status", "saved")
                                            .put("key", memKey)
                                            .put("value", memVal)
                                            .toString()
                                    }

                                    callName == "music_control" ||
                                        callName in setOf(
                                            "play_music", "search_music", "download_music",
                                            "pause_music", "resume_music", "stop_music",
                                            "next_track", "previous_track", "list_offline_music",
                                            "delete_offline_music", "music_status"
                                        ) -> {
                                        val actionName = if (callName == "music_control") {
                                            argsObj.optString("action").trim().ifBlank { "play_music" }
                                        } else {
                                            callName
                                        }
                                        val outcome = runCatching {
                                            onAppControlCall?.invoke("music", actionName, argsObj)
                                                ?: JSONObject().put("status", "error").put("message", "Music handler unavailable").toString()
                                        }.getOrElse { err ->
                                            JSONObject().put("status", "error").put("message", "Error: ${err.message ?: "Unknown"}").toString()
                                        }
                                        if (outcome.trimStart().startsWith("{")) outcome else JSONObject().put("status", "ok").put("result", outcome).toString()
                                    }

                                    else -> JSONObject().put("status", "unsupported_tool").toString()
                                }

                                if (usedEmbeddedTools) {
                                    embeddedResultsBatch.add("TOOL_RESULT ($callName): $toolResultJson")
                                } else {
                                    val msgIndex = messages.length()
                                    messages.put(
                                        JSONObject()
                                            .put("role", "tool")
                                            .put("tool_call_id", callId)
                                            .put("content", toolResultJson)
                                    )
                                    if (callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                        callName == "google_search"
                                    ) {
                                        searchToolMessageIndices.add(msgIndex)
                                    }
                                }
                            }
                            if (usedEmbeddedTools && embeddedResultsBatch.isNotEmpty()) {
                                messages.put(
                                    JSONObject()
                                        .put("role", "user")
                                        .put("content", embeddedResultsBatch.joinToString("\n") + "\nContinue and answer cleanly in plain text.")
                                )
                            }
                            if (ranWebSearchThisRound) {
                                allowTools = false
                            }
                            continue
                        }

                        finalRawText = TapMindDirectAiFallback.cleanBaseUrlAssistantText(
                            rawText = parsed.text,
                            allowedToolNames = NORMAL_EMBEDDED_TOOL_NAMES
                        )
                        break
                    }

                    if (finalRawText.isBlank()) {
                        if (lastSearchRes != null && lastSearchRes.succeeded && lastSearchRes.summaryText.isNotBlank()) {
                            finalRawText = lastSearchRes.summaryText
                        } else {
                            throw IOException("Empty response from $activeProviderName ($modelId)")
                        }
                    }

                    lastConnectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    isConnectedFlag = true

                    if (isTranslator) {
                        val cleanTranslation = finalRawText.trim()
                        val spokenLang = if (translatorDirection == TranslatorDirection.HI_TO_EN) "en-IN" else "hi-IN"
                        return@withContext NormalAiTurnResult(
                            displayText = "🌐 ${translatorDirection.label}\n$cleanTranslation",
                            spokenText = cleanTranslation,
                            spokenLanguageTag = spokenLang,
                            modelUsed = "$activeProviderName ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} • Translator"
                        )
                    }

                    return@withContext finalizeSingleShotReply(finalRawText, modelId, activeProviderName)
                } catch (ce: CancellationException) {
                    onLiveSearchStatus?.invoke("")
                    throw ce
                } catch (t: Throwable) {
                    onLiveSearchStatus?.invoke("")
                    lastErr = t
                    Log.w(TAG, "Normal Mode $activeProviderName ($modelId) turn failed: ${t.message}")
                }
            }

            throw IllegalStateException(
                "$activeProviderName ($modelId) error: ${lastErr?.message ?: "Connection failed"}",
                lastErr
            )
        }
    }

    private suspend fun executeNormalToolCall(
        callName: String,
        argsObj: JSONObject,
        cleanInput: String,
        onPartialText: (String) -> Unit
    ): Pair<String, LiveGoogleSearchResult?> {
        return when {
            callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                callName == "google_search" -> {
                val query = argsObj.optString("query").trim().ifBlank { cleanInput }
                activeTurnUsedGoogleSearch = true
                onLiveSearchStatus?.invoke("🌐 Live Google Search: $query...")
                runCatching { onPartialText("🌐 Google Search कर रहा हूँ: \"$query\"...") }
                val searchRes = withTimeoutOrNull(9_500L) {
                    TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                } ?: LiveGoogleSearchResult(
                    query = query,
                    summaryText = "Live Google search timed out after 9.5 seconds.",
                    succeeded = false,
                    groundedViaWeb = false
                )
                activeTurnSearchSucceeded = searchRes.succeeded && searchRes.groundedViaWeb
                onLiveSearchStatus?.invoke("")
                val payload = JSONObject()
                    .put("status", if (searchRes.succeeded) "ok" else "error")
                    .put("query", query)
                    .put("results", searchRes.toToolPayloadText(maxChars = 2500))
                    .toString()
                payload to searchRes
            }

            callName == "app_control" -> {
                val category = argsObj.optString("category").trim()
                val actionName = argsObj.optString("action").trim()
                val outcome = runCatching {
                    onAppControlCall?.invoke(category, actionName, argsObj)
                        ?: JSONObject()
                            .put("status", "error")
                            .put("message", "App control handler unavailable")
                            .toString()
                }.getOrElse { err ->
                    JSONObject()
                        .put("status", "error")
                        .put("message", "Error: ${err.message ?: "Unknown"}")
                        .toString()
                }
                val formatted = if (outcome.trimStart().startsWith("{")) {
                    outcome
                } else {
                    JSONObject()
                        .put("status", "ok")
                        .put("category", category)
                        .put("action", actionName)
                        .put("result", outcome)
                        .toString()
                }
                formatted to null
            }

            callName == "phone_utility" -> {
                val utilAction = argsObj.optString("action").trim()
                val minutesArg = argsObj.takeIf { it.has("minutes") && !it.isNull("minutes") }
                    ?.optInt("minutes")
                val labelArg = argsObj.optString("label").trim().takeIf { it.isNotBlank() }
                val dirArg = argsObj.optString("direction").trim().takeIf { it.isNotBlank() }
                val utilOutcome = runCatching {
                    onPhoneUtilityCall?.invoke(utilAction, minutesArg, labelArg, dirArg)
                        ?: "Utility handler unavailable"
                }.getOrElse { "Error: ${it.message}" }
                val formatted = JSONObject()
                    .put("status", "ok")
                    .put("action", utilAction)
                    .put("result", utilOutcome)
                    .toString()
                formatted to null
            }

            callName == "save_memory" -> {
                val memKey = argsObj.optString("key").trim()
                val memVal = argsObj.optString("value").trim()
                if (memKey.isNotBlank() && memVal.isNotBlank()) {
                    runCatching { onSaveMemoryCall?.invoke(memKey, memVal) }
                }
                val formatted = JSONObject()
                    .put("status", "saved")
                    .put("key", memKey)
                    .put("value", memVal)
                    .toString()
                formatted to null
            }

            callName == "music_control" ||
                callName in setOf(
                    "play_music", "search_music", "download_music",
                    "pause_music", "resume_music", "stop_music",
                    "next_track", "previous_track", "list_offline_music",
                    "delete_offline_music", "music_status"
                ) -> {
                val actionName = if (callName == "music_control") {
                    argsObj.optString("action").trim().ifBlank { "play_music" }
                } else {
                    callName
                }
                val outcome = runCatching {
                    onAppControlCall?.invoke("music", actionName, argsObj)
                        ?: JSONObject().put("status", "error").put("message", "Music handler unavailable").toString()
                }.getOrElse { err ->
                    JSONObject().put("status", "error").put("message", "Error: ${err.message ?: "Unknown"}").toString()
                }
                val formatted = if (outcome.trimStart().startsWith("{")) {
                    outcome
                } else {
                    JSONObject()
                        .put("status", "ok")
                        .put("category", "music")
                        .put("action", actionName)
                        .put("result", outcome)
                        .toString()
                }
                formatted to null
            }

            else -> JSONObject().put("status", "unsupported_tool").toString() to null
        }
    }

    private suspend fun executeGeminiNormalTurn(
        cleanInput: String,
        orderedKeys: List<String>,
        initialModelId: String,
        systemPrompt: String,
        openAiToolsArray: JSONArray?,
        temperature: Double,
        isTranslator: Boolean,
        translatorDirection: TranslatorDirection,
        activeProviderName: String,
        onPartialText: (String) -> Unit
    ): NormalAiTurnResult {
        var modelId = initialModelId
        var recoveredUnavailableModel = false
        val geminiTools = openAiToolsArray?.let {
            TapMindDirectAiFallback.convertOpenAiToolsToGeminiTools(it)
        }
        var lastErr: Throwable? = null

        for (apiKey in orderedKeys) {
            val t0 = System.currentTimeMillis()
            try {
                val contents = JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", cleanInput)))
                )
                var finalRawText = ""
                var allowTools = geminiTools != null
                var lastSearchRes: LiveGoogleSearchResult? = null

                for (round in 0..3) {
                    val reqBody = JSONObject().apply {
                        if (systemPrompt.isNotBlank()) {
                            put(
                                "systemInstruction",
                                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                            )
                        }
                        put("contents", contents)
                        put("generationConfig", JSONObject().put("temperature", temperature))
                        if (allowTools && geminiTools != null) {
                            put("tools", geminiTools)
                        }
                    }

                    val respJson = try {
                        TapMindDirectAiFallback.executeGeminiNormalGenerateContent(
                            client = TapMindDirectAiFallback.fastChatHttpClient,
                            apiKey = apiKey,
                            modelId = modelId,
                            requestBodyJson = reqBody.toString()
                        )
                    } catch (httpErr: TapMindDirectAiFallback.GroqHttpException) {
                        if (TapMindDirectAiFallback.isModelUnavailableError(httpErr) && !recoveredUnavailableModel) {
                            val fetched = TapMindDirectAiFallback.fetchGeminiNormalModels(listOf(apiKey), 0).getOrNull()
                            val replacement = fetched?.models?.firstOrNull { !it.equals(modelId, ignoreCase = true) }
                                ?: fetched?.models?.firstOrNull()
                            if (!replacement.isNullOrBlank()) {
                                modelId = replacement
                                activeModelName = replacement
                                recoveredUnavailableModel = true
                                AiProviderConfigStore.updateInMemoryOnly(
                                    fetchedModels = fetched?.models.orEmpty(),
                                    selectedModel = replacement,
                                    targetMode = AiProviderMode.GEMINI_API
                                )
                                com.example.agent.AgentRuntimeState.update {
                                    it.copy(activeModel = AiProviderConfigStore.current().shortBadgeLabel())
                                }
                                continue
                            }
                        }
                        if (allowTools &&
                            httpErr.statusCode == 400 &&
                            (httpErr.rawBody.contains("tool", ignoreCase = true) ||
                                httpErr.rawBody.contains("function", ignoreCase = true) ||
                                httpErr.rawBody.contains("declaration", ignoreCase = true))
                        ) {
                            Log.w(TAG, "$activeProviderName model $modelId rejected tool schema; retrying cleanly without tools")
                            allowTools = false
                            continue
                        }
                        if ((httpErr.statusCode == 413 || httpErr.statusCode == 429) &&
                            lastSearchRes != null && lastSearchRes.succeeded
                        ) {
                            finalRawText = lastSearchRes.summaryText
                            break
                        }
                        throw httpErr
                    } catch (ioErr: IOException) {
                        if (lastSearchRes != null && lastSearchRes.succeeded) {
                            finalRawText = lastSearchRes.summaryText
                            break
                        }
                        throw ioErr
                    }

                    val parsed = TapMindDirectAiFallback.parseGeminiNormalResponse(respJson)
                    if (parsed.functionCalls.isNotEmpty() && round < 3) {
                        if (parsed.rawModelContent != null) {
                            // Preserve exact model Content (including thoughtSignature) for multi-turn functionResponse!
                            contents.put(parsed.rawModelContent)
                        }
                        val responseParts = JSONArray()
                        var ranWebSearchThisRound = false
                        for (fc in parsed.functionCalls) {
                            val callName = fc.optString("name").trim()
                            val argsObj = fc.optJSONObject("args") ?: JSONObject()
                            val (toolPayloadStr, searchRes) = executeNormalToolCall(
                                callName = callName,
                                argsObj = argsObj,
                                cleanInput = cleanInput,
                                onPartialText = onPartialText
                            )
                            if (searchRes != null) {
                                lastSearchRes = searchRes
                                ranWebSearchThisRound = true
                            }
                            val responseObj = runCatching { JSONObject(toolPayloadStr) }
                                .getOrElse { JSONObject().put("result", toolPayloadStr) }
                            responseParts.put(
                                JSONObject().put(
                                    "functionResponse",
                                    JSONObject()
                                        .put("name", callName)
                                        .put("response", responseObj)
                                )
                            )
                        }
                        contents.put(JSONObject().put("role", "user").put("parts", responseParts))
                        if (ranWebSearchThisRound) {
                            allowTools = false
                        }
                        continue
                    }

                    finalRawText = parsed.text
                    break
                }

                if (finalRawText.isBlank()) {
                    if (lastSearchRes != null && lastSearchRes.succeeded && lastSearchRes.summaryText.isNotBlank()) {
                        finalRawText = lastSearchRes.summaryText
                    } else {
                        throw IOException("Empty response from $activeProviderName ($modelId)")
                    }
                }

                lastConnectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                isConnectedFlag = true

                if (isTranslator) {
                    val cleanTranslation = finalRawText.trim()
                    val spokenLang = if (translatorDirection == TranslatorDirection.HI_TO_EN) "en-IN" else "hi-IN"
                    return NormalAiTurnResult(
                        displayText = "🌐 ${translatorDirection.label}\n$cleanTranslation",
                        spokenText = cleanTranslation,
                        spokenLanguageTag = spokenLang,
                        modelUsed = "$activeProviderName ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} • Translator"
                    )
                }

                return finalizeSingleShotReply(finalRawText, modelId, activeProviderName)
            } catch (ce: CancellationException) {
                onLiveSearchStatus?.invoke("")
                throw ce
            } catch (t: Throwable) {
                onLiveSearchStatus?.invoke("")
                lastErr = t
                Log.w(TAG, "Normal Mode $activeProviderName ($modelId) turn failed: ${t.message}")
            }
        }

        throw IllegalStateException(
            "$activeProviderName ($modelId) error: ${lastErr?.message ?: "Connection failed"}",
            lastErr
        )
    }

    private suspend fun finalizeSingleShotReply(
        rawReply: String,
        modelId: String,
        providerName: String = "Groq"
    ): NormalAiTurnResult {
        val (cleanedReply, extractedMemories) = TapMindNormalAiEngine.extractAndStripMemoryDirectives(rawReply)
        for ((k, v) in extractedMemories) {
            runCatching {
                chatRepository.savePersonalMemory(factKey = k, factValue = v, category = "Normal AI")
            }
        }

        val finalReply = cleanedReply.ifBlank { rawReply }.trim()
        val spokenLang = if (isPredominantlyAsciiEnglish(finalReply)) "en-IN" else "hi-IN"
        val searchTag = if (activeTurnSearchSucceeded) " • 🌐 Live Search ✓" else ""

        return NormalAiTurnResult(
            displayText = finalReply,
            spokenText = finalReply,
            spokenLanguageTag = spokenLang,
            savedMemories = extractedMemories,
            modelUsed = "$providerName ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)}$searchTag",
            usedLiveSearch = activeTurnSearchSucceeded
        )
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        sessionMutex.withLock {
            isConnectedFlag = false
            onLiveSearchStatus?.invoke("")
            Log.i(TAG, "Normal Mode Groq session closed.")
        }
    }

    fun disconnectAsync() {
        isConnectedFlag = false
        onLiveSearchStatus?.invoke("")
    }

    fun destroy() {
        isConnectedFlag = false
        onLiveSearchStatus?.invoke("")
    }

    companion object {
        private const val TAG = "NormalGroqEngine"
        private val normalEndpointsWithoutTools = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        internal val NORMAL_EMBEDDED_TOOL_NAMES = setOf(
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
            "google_search",
            "app_control",
            "phone_utility",
            "save_memory"
        )

        internal val APP_CONTROL_CATEGORIES = listOf(
            "recording",
            "notes_pdf",
            "sos",
            "documents",
            "band",
            "memory_fields",
            "mode_nav",
            "direct_system",
            "screen_highlight",
            "music",
            "utility"
        )

        internal val APP_CONTROL_ACTIONS = listOf(
            // recording
            "start_recording", "stop_recording_make_pdf", "get_recording_status", "set_lecture_mic",
            // notes_pdf
            "list_notes_pdfs", "open_note_pdf", "share_note_pdf", "delete_note_pdf", "read_note_aloud",
            // sos
            "list_sos_contacts", "save_sos_contact", "delete_sos_contact", "set_primary_sos_contact", "trigger_sos",
            // documents
            "list_documents", "save_text_document", "pick_document_from_phone", "open_document", "release_or_share_document", "delete_document",
            // band
            "band_status", "list_paired_bands", "connect_band", "disconnect_band", "bind_band", "unbind_band", "set_hardware_lock", "test_band_audio", "mute_voice", "unmute_voice",
            // memory_fields
            "list_memories", "save_memory", "delete_memory", "list_saved_fields", "save_user_field", "delete_user_field",
            // music (in-app player + offline downloads)
            "play_music", "search_music", "download_music", "pause_music", "resume_music", "stop_music", "next_track", "previous_track", "list_offline_music", "delete_offline_music", "music_status",
            // mode_nav
            "dispatch_to_task_mode", "update_running_task",
            "switch_to_task_mode", "switch_to_normal_mode", "switch_to_plan_mode", "switch_to_execute_mode",
            "open_app_tab", "switch_translator", "set_activation_mode", "set_wake_word", "new_normal_chat",
            // direct_system
            "direct_system_api",
            // screen_highlight
            "inspect_current_screen", "highlight_on_screen", "clear_screen_highlight",
            // utility
            "get_time_date_battery_band", "set_study_timer", "cancel_study_timer", "stop_alarm"
        )

        internal fun buildNormalAiToolsJsonArray(): JSONArray {
            val allAppControlActions = APP_CONTROL_ACTIONS

            return JSONArray()
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
                                .put(
                                    "description",
                                    "Search live Google News & Web for real-time facts, matches, scores, schedules, weather, news, or prices."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject().put(
                                                "query",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("description", "Complete English search query")
                                            )
                                        )
                                        .put("required", JSONArray().put("query"))
                                )
                        )
                )
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "app_control")
                                .put(
                                    "description",
                                    "Run real TapMind features (recording, notes_pdf, sos, documents, band, memory_fields, music, mode_nav, direct_system, screen_highlight, utility)."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put(
                                                    "category",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put("enum", JSONArray(APP_CONTROL_CATEGORIES))
                                                )
                                                .put(
                                                    "action",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put("enum", JSONArray(allAppControlActions))
                                                )
                                                .put("query", JSONObject().put("type", "string").put("description", "Clean title/keywords"))
                                                .put("artist", JSONObject().put("type", "string"))
                                                .put("criteria", JSONObject().put("type", "string").put("description", "Mood/genre/lang"))
                                                .put("name", JSONObject().put("type", "string"))
                                                .put("phone", JSONObject().put("type", "string"))
                                                .put("key", JSONObject().put("type", "string"))
                                                .put("label", JSONObject().put("type", "string"))
                                                .put(
                                                    "content",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put("description", "Task blueprint, direct_system JSON, or note/memory text.")
                                                )
                                                .put("extension", JSONObject().put("type", "string"))
                                                .put("channel", JSONObject().put("type", "string"))
                                                .put("mic_source", JSONObject().put("type", "string"))
                                                .put("direction", JSONObject().put("type", "string"))
                                                .put("mode", JSONObject().put("type", "string"))
                                                .put("target_tab", JSONObject().put("type", "string"))
                                                .put("minutes", JSONObject().put("type", "integer"))
                                                .put("enabled", JSONObject().put("type", "boolean"))
                                                .put("x", JSONObject().put("type", "integer"))
                                                .put("y", JSONObject().put("type", "integer"))
                                                .put("width", JSONObject().put("type", "integer"))
                                                .put("height", JSONObject().put("type", "integer"))
                                                .put("shape", JSONObject().put("type", "string"))
                                                .put("spotlight", JSONObject().put("type", "boolean"))
                                                .put("duration_ms", JSONObject().put("type", "integer"))
                                        )
                                        .put("required", JSONArray(listOf("category", "action")))
                                )
                        )
                )
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "phone_utility")
                                .put(
                                    "description",
                                    "Run phone/band utilities: get_time_date_battery_band, set_study_timer, cancel_study_timer, stop_alarm, trigger_sos, switch_translator, start_lecture_recording, stop_lecture_recording."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put(
                                                    "action",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put(
                                                            "enum",
                                                            JSONArray(
                                                                listOf(
                                                                    "get_time_date_battery_band",
                                                                    "set_study_timer",
                                                                    "cancel_study_timer",
                                                                    "stop_alarm",
                                                                    "trigger_sos",
                                                                    "switch_translator",
                                                                    "start_lecture_recording",
                                                                    "stop_lecture_recording"
                                                                )
                                                            )
                                                        )
                                                )
                                                .put("minutes", JSONObject().put("type", "integer"))
                                                .put("label", JSONObject().put("type", "string"))
                                                .put("direction", JSONObject().put("type", "string"))
                                        )
                                        .put("required", JSONArray().put("action"))
                                )
                        )
                )
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "save_memory")
                                .put(
                                    "description",
                                    "Save a lasting personal user fact (name, exam, goal, city, preference) to long-term memory."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put("key", JSONObject().put("type", "string"))
                                                .put("value", JSONObject().put("type", "string"))
                                        )
                                        .put("required", JSONArray(listOf("key", "value")))
                                )
                        )
                )
        }

        private fun isPredominantlyAsciiEnglish(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            if (letters.isEmpty()) return false
            val devanagariCount = letters.count { it in '\u0900'..'\u097F' }
            return devanagariCount == 0
        }
    }
}
