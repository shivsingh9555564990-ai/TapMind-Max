package com.example.ai

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class GroqFetchModelsResult(
    val models: List<String>,
    val activeKeyIndex: Int,
    val latencyMs: Long
)

/**
 * Unified 100% Groq REST Runner (Zero Gemini, Zero WebSocket!):
 * - **Live Model Discovery**: `GET https://api.groq.com/openai/v1/models`
 * - **Chat / Tools / Intent Routing**: `POST https://api.groq.com/openai/v1/chat/completions`
 *   using STRICTLY the user's selected Groq model (`AiProviderConfigStore.resolveEndpoint().selectedModel`).
 * - **Smart Notes PDF Audio Analysis**:
 *   1) `POST https://api.groq.com/openai/v1/audio/transcriptions` (Groq Whisper `whisper-large-v3-turbo` / `whisper-large-v3`)
 *   2) `POST https://api.groq.com/openai/v1/chat/completions` with the user's selected Groq model to craft structured Notes JSON!
 */
object TapMindDirectAiFallback {
    private const val TAG = "TapMindGroqRunner"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val THINK_TAG_REGEX = Regex("<think>[\\s\\S]*?</think>\\s*", RegexOption.IGNORE_CASE)
    private val ELICITATIONS_GROUP_REGEX = Regex("<ElicitationsGroup\\b[\\s\\S]*?</ElicitationsGroup>\\s*", RegexOption.IGNORE_CASE)
    private val STRAY_ELICITATION_TAG_REGEX = Regex("</?Elicitations?(?:Group)?\\b[^>]*>\\s*", RegexOption.IGNORE_CASE)
    private val TOOL_CALL_BLOCK_REGEX = Regex("<tool_call>\\s*([\\s\\S]*?)\\s*</tool_call>", RegexOption.IGNORE_CASE)
    private val FENCED_JSON_BLOCK_REGEX = Regex("```(?:json)?\\s*(\\{[\\s\\S]*?\\})\\s*```", RegexOption.IGNORE_CASE)
    private val PLAN_COMMAND_TAG_REGEX = Regex(
        "`?\\[\\[\\s*(SAVE_PLAN_CARD|APPEND_PLAN_CARD|CLEAR_PLAN_CARD|EXECUTE_NOW|NORMAL_MODE)\\s*\\]\\]`?",
        RegexOption.IGNORE_CASE
    )
    private val MAIN_STEP_LINE_REGEX = Regex(
        "^\\s*(?:#{1,4}\\s*)?(?:\\*\\*)?(?:(?:task|step)\\s*)?(\\d{1,2})[\\.)\\]:-]+\\s*(.+?)\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val SUB_BULLET_LINE_REGEX = Regex(
        "^\\s*(?:[-*•–—]|\\d+\\.\\d+[\\.)]?)\\s+(.+?)\\s*$"
    )

    internal val restHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(65, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .callTimeout(75, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    internal val fastChatHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(28, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(38, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    internal val pdfRestHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(3, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .callTimeout(240, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun isFirebaseReady(@Suppress("UNUSED_PARAMETER") context: Context? = null): Boolean = false

    fun hasUserDirectApiKey(): Boolean {
        val current = AiProviderConfigStore.current()
        return current.mode == AiProviderMode.CUSTOM_BASE_URL ||
            current.activeProfile().orderedKeysForFailover().isNotEmpty()
    }

    fun shouldPreferDirectUserKey(@Suppress("UNUSED_PARAMETER") context: Context? = null): Boolean = true

    fun missingSetupGuidanceHindi(): String =
        "🔑 Groq API Key सेव नहीं है। Settings (⚙️) में अपनी Groq Key (gsk_...) डालें — TapMind तुरंत चलेगा!"

    fun missingGeminiNormalSetupGuidanceHindi(): String =
        "🔑 Gemini Normal AI Key सेव नहीं है। Settings (⚙️) में Gemini AI चुनकर अपनी Gemini Key (AIza...) डालें — लाइव मॉडल्स तुरंत लोड हो जाएंगे!"

    internal fun buildGeminiModelsListUrl(apiKey: String): String {
        val encoded = java.net.URLEncoder.encode(apiKey.trim(), "UTF-8")
        return "${AiProviderConfig.GEMINI_REST_BASE_URL}/models?key=$encoded"
    }

    internal fun buildGeminiGenerateContentUrl(modelId: String, apiKey: String): String {
        val cleanModel = modelId.trim().removePrefix("models/")
        val encoded = java.net.URLEncoder.encode(apiKey.trim(), "UTF-8")
        return "${AiProviderConfig.GEMINI_REST_BASE_URL}/models/$cleanModel:generateContent?key=$encoded"
    }

    internal fun buildChatCompletionsUrl(baseUrl: String = AiProviderConfig.GROQ_BASE_URL): String {
        val clean = baseUrl.trim().trimEnd('/').ifBlank { AiProviderConfig.GROQ_BASE_URL }
        return if (clean.endsWith("/chat/completions", ignoreCase = true)) clean else "$clean/chat/completions"
    }

    internal fun buildModelsUrl(baseUrl: String = AiProviderConfig.GROQ_BASE_URL): String {
        val clean = baseUrl.trim().trimEnd('/').ifBlank { AiProviderConfig.GROQ_BASE_URL }
        return when {
            clean.endsWith("/models", ignoreCase = true) -> clean
            clean.endsWith("/chat/completions", ignoreCase = true) ->
                clean.removeSuffix("/chat/completions") + "/models"
            else -> "$clean/models"
        }
    }

    internal fun buildAudioTranscriptionsUrl(): String = "${AiProviderConfig.GROQ_BASE_URL}/audio/transcriptions"

    internal fun stripReasoningThinkTags(raw: String): String {
        var cleaned = THINK_TAG_REGEX.replace(raw, "")
        cleaned = ELICITATIONS_GROUP_REGEX.replace(cleaned, "")
        cleaned = STRAY_ELICITATION_TAG_REGEX.replace(cleaned, "")
        return cleaned.trim()
    }

    internal fun extractEmbeddedToolCalls(
        rawText: String,
        allowedToolNames: Set<String>,
        idPrefix: String = "embedded"
    ): List<Triple<String, String, JSONObject>> {
        if (rawText.isBlank() || allowedToolNames.isEmpty()) return emptyList()
        val allowedLower = allowedToolNames.map { it.trim().lowercase() }.toSet()
        val results = mutableListOf<Triple<String, String, JSONObject>>()

        fun tryParseToolJson(jsonCandidate: String, idx: Int): Boolean {
            val trimmed = jsonCandidate.trim()
            if (!trimmed.startsWith("{")) return false
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return false
            val rawName = obj.optString("name")
                .ifBlank { obj.optString("tool") }
                .ifBlank { obj.optString("function") }
                .trim()
            if (rawName.isBlank() || rawName.lowercase() !in allowedLower) return false
            val rawArgs = when {
                obj.has("arguments") -> obj.opt("arguments")
                obj.has("args") -> obj.opt("args")
                obj.has("parameters") -> obj.opt("parameters")
                else -> JSONObject()
            }
            val argsObj = when (rawArgs) {
                is JSONObject -> rawArgs
                is String -> runCatching { JSONObject(rawArgs.ifBlank { "{}" }) }.getOrDefault(JSONObject())
                else -> JSONObject()
            }
            results.add(Triple("${idPrefix}_$idx", rawName, argsObj))
            return true
        }

        // 1) Explicit <tool_call>{...}</tool_call> tags
        var matchIdx = 0
        for (match in TOOL_CALL_BLOCK_REGEX.findAll(rawText)) {
            if (tryParseToolJson(match.groupValues[1], matchIdx)) matchIdx++
        }
        if (results.isNotEmpty()) return results

        // 2) Fenced ```json { ... } ``` blocks matching an allowed tool name
        for (match in FENCED_JSON_BLOCK_REGEX.findAll(rawText)) {
            if (tryParseToolJson(match.groupValues[1], matchIdx)) matchIdx++
        }
        if (results.isNotEmpty()) return results

        // 3) Bare JSON object when entire cleaned reply is just a tool call JSON
        val stripped = stripReasoningThinkTags(rawText)
        if (stripped.startsWith("{") && stripped.endsWith("}")) {
            tryParseToolJson(stripped, 0)
        }
        return results
    }

    internal fun cleanBaseUrlAssistantText(
        rawText: String,
        allowedToolNames: Set<String> = emptySet()
    ): String {
        var cleaned = stripReasoningThinkTags(rawText)
        cleaned = TOOL_CALL_BLOCK_REGEX.replace(cleaned, "")
        if (allowedToolNames.isNotEmpty()) {
            val allowedLower = allowedToolNames.map { it.trim().lowercase() }.toSet()
            cleaned = FENCED_JSON_BLOCK_REGEX.replace(cleaned) { match ->
                val obj = runCatching { JSONObject(match.groupValues[1].trim()) }.getOrNull()
                val rawName = obj?.let {
                    it.optString("name")
                        .ifBlank { it.optString("tool") }
                        .ifBlank { it.optString("function") }
                        .trim()
                        .lowercase()
                }.orEmpty()
                if (rawName in allowedLower) "" else match.value
            }
            val trimmedNow = cleaned.trim()
            if (trimmedNow.startsWith("{") && trimmedNow.endsWith("}")) {
                val obj = runCatching { JSONObject(trimmedNow) }.getOrNull()
                val rawName = obj?.let {
                    it.optString("name")
                        .ifBlank { it.optString("tool") }
                        .ifBlank { it.optString("function") }
                        .trim()
                        .lowercase()
                }.orEmpty()
                if (rawName in allowedLower) cleaned = ""
            }
        }
        cleaned = PLAN_COMMAND_TAG_REGEX.replace(cleaned, "")
        return cleaned.replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun cleanPlanLineMarkdown(raw: String): String {
        return raw
            .replace(Regex("^#{1,6}\\s*"), "")
            .replace("**", "")
            .replace("__", "")
            .replace("`", "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd(':', '-')
            .trim()
    }

    private fun parsePlainTextStepsIntoPlanItems(bodyText: String): List<com.example.agent.TaskPlanHeadingItem> {
        val lines = bodyText.lines()
        val parsed = mutableListOf<com.example.agent.TaskPlanHeadingItem>()

        var currentHeading = ""
        val currentDetails = mutableListOf<String>()
        val currentSubs = mutableListOf<String>()

        fun flushCurrent() {
            val h = cleanPlanLineMarkdown(currentHeading)
            if (h.isBlank()) return
            val detailCombined = buildString {
                append(h)
                val extraLines = currentDetails.map { cleanPlanLineMarkdown(it) }.filter { it.isNotBlank() }
                if (extraLines.isNotEmpty()) {
                    append(": ")
                    append(extraLines.joinToString(". "))
                } else if (currentSubs.isNotEmpty()) {
                    append(": ")
                    append(currentSubs.joinToString(" -> "))
                }
            }.trim()
            parsed.add(
                com.example.agent.TaskPlanHeadingItem(
                    id = parsed.size + 1,
                    heading = h.take(120),
                    detailedPrompt = detailCombined.ifBlank { h },
                    subTasks = currentSubs
                        .map { cleanPlanLineMarkdown(it) }
                        .filter { it.isNotBlank() }
                        .distinct()
                        .map { com.example.agent.TaskSubStepItem(title = it.take(140), isCompleted = false) }
                )
            )
            currentHeading = ""
            currentDetails.clear()
            currentSubs.clear()
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isBlank()) continue
            val mainMatch = MAIN_STEP_LINE_REGEX.matchEntire(rawLine)
            if (mainMatch != null) {
                flushCurrent()
                currentHeading = mainMatch.groupValues[2]
                continue
            }
            val subMatch = SUB_BULLET_LINE_REGEX.matchEntire(rawLine)
            if (subMatch != null) {
                val bulletText = cleanPlanLineMarkdown(subMatch.groupValues[1])
                if (bulletText.isNotBlank()) {
                    if (currentHeading.isBlank()) {
                        currentHeading = bulletText
                    } else {
                        currentSubs.add(bulletText)
                        currentDetails.add(bulletText)
                    }
                }
                continue
            }
            val cleanedLine = cleanPlanLineMarkdown(line)
            if (cleanedLine.isBlank()) continue
            // If no numbered heading has started yet, skip short preamble headers like "### Plan:" and keep real content
            if (currentHeading.isBlank()) {
                val isShortHeader = line.startsWith("#") || cleanedLine.length <= 40 && rawLine.trimEnd().endsWith(":")
                if (!isShortHeader) {
                    currentHeading = cleanedLine
                }
            } else {
                currentDetails.add(cleanedLine)
                if (currentSubs.size < 6 && cleanedLine.length in 6..120) {
                    currentSubs.add(cleanedLine)
                }
            }
        }
        flushCurrent()

        if (parsed.isEmpty()) {
            val fallbackText = cleanPlanLineMarkdown(bodyText)
            if (fallbackText.isNotBlank()) {
                val firstSentence = fallbackText.substringBefore('\n').substringBefore('.').trim()
                parsed.add(
                    com.example.agent.TaskPlanHeadingItem(
                        id = 1,
                        heading = firstSentence.ifBlank { fallbackText }.take(90),
                        detailedPrompt = fallbackText,
                        subTasks = emptyList()
                    )
                )
            }
        }
        return parsed
    }

    /**
     * Converts a Base URL / plain-text AI reply containing an explicit bottom command marker tag
     * (`[[SAVE_PLAN_CARD]]`, `[[APPEND_PLAN_CARD]]`, `[[CLEAR_PLAN_CARD]]`, `[[EXECUTE_NOW]]`, `[[NORMAL_MODE]]`)
     * into a structured [LiveTurnDecision] with ZERO hardcoding.
     * Returns `null` when NO marker tag is present so normal chat messages pass through untouched.
     */
    internal fun parsePlainTextPlanCommandTag(
        rawText: String,
        roundTripMs: Long,
        modelTag: String
    ): LiveTurnDecision? {
        val stripped = stripReasoningThinkTags(rawText)
        val tagMatches = PLAN_COMMAND_TAG_REGEX.findAll(stripped).toList()
        if (tagMatches.isEmpty()) return null

        val lastTag = tagMatches.last().groupValues[1].uppercase()
        val bodyWithoutTags = PLAN_COMMAND_TAG_REGEX.replace(stripped, "")
            .let { TOOL_CALL_BLOCK_REGEX.replace(it, "") }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()

        return when (lastTag) {
            "EXECUTE_NOW" -> LiveTurnDecision(
                decision = AgentActionDecision(
                    thought = "Bottom command tag [[EXECUTE_NOW]] received",
                    action = AgentActionType.WAIT,
                    spokenHindi = "",
                    modelUsed = modelTag
                ),
                roundTripMs = roundTripMs,
                isConversationalChatOnly = true,
                chatReplyHindi = cleanPlanLineMarkdown(bodyWithoutTags).ifBlank { "Execute Mode shuru kar raha hoon." },
                switchToExecuteModeRequested = true,
                modelUsed = modelTag
            )
            "NORMAL_MODE" -> LiveTurnDecision(
                decision = AgentActionDecision(
                    thought = "Bottom command tag [[NORMAL_MODE]] received",
                    action = AgentActionType.WAIT,
                    spokenHindi = "",
                    modelUsed = modelTag
                ),
                roundTripMs = roundTripMs,
                isConversationalChatOnly = true,
                chatReplyHindi = cleanPlanLineMarkdown(bodyWithoutTags).ifBlank { "Normal Mode khol raha hoon." },
                switchToNormalModeRequested = true,
                modelUsed = modelTag
            )
            "CLEAR_PLAN_CARD" -> LiveTurnDecision(
                decision = AgentActionDecision(
                    thought = "Bottom command tag [[CLEAR_PLAN_CARD]] received",
                    action = AgentActionType.WAIT,
                    spokenHindi = "",
                    modelUsed = modelTag
                ),
                roundTripMs = roundTripMs,
                isConversationalChatOnly = true,
                chatReplyHindi = cleanPlanLineMarkdown(bodyWithoutTags).ifBlank { "Plan card hata diya hai. Naya task batana ho to boliye!" },
                isPlanSaved = true,
                planOverviewHindi = "",
                plannedTasks = emptyList(),
                planOperation = "clear",
                modelUsed = modelTag
            )
            "APPEND_PLAN_CARD", "SAVE_PLAN_CARD" -> {
                val items = parsePlainTextStepsIntoPlanItems(bodyWithoutTags)
                if (items.isEmpty()) return null
                val isAppend = lastTag == "APPEND_PLAN_CARD"
                val overview = items.first().heading.take(70)
                val shortAsk = if (isAppend) {
                    "Plan card mein ${items.size} task add ho gaye — kya aur kuch add ya edit karna hai, ya Execute Mode shuru karoon?"
                } else {
                    "Plan card ready hai (${items.size} steps) — kya isme kuch add ya edit karna hai, ya Execute Mode shuru karoon?"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Bottom command tag [[$lastTag]] converted ${items.size} AI steps into Plan Card",
                        action = AgentActionType.WAIT,
                        spokenHindi = "",
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    isConversationalChatOnly = true,
                    chatReplyHindi = shortAsk,
                    isPlanSaved = true,
                    planOverviewHindi = overview,
                    plannedTasks = items,
                    readyToExecuteNow = false,
                    switchToExecuteModeRequested = false,
                    planOperation = if (isAppend) "append" else "replace",
                    modelUsed = modelTag
                )
            }
            else -> null
        }
    }

    private val pureJson = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile
    private var cachedLiveWhisperModels: List<String> = emptyList()

    internal fun parseAllActiveGroqModelIds(rawJson: String): List<String> {
        val trimmed = rawJson.trim()
        if (trimmed.isBlank()) return emptyList()
        val data = if (trimmed.startsWith("[")) {
            runCatching { pureJson.parseToJsonElement(trimmed) as? JsonArray }.getOrNull()
        } else {
            val root = runCatching { pureJson.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return emptyList()
            (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray)
        } ?: return emptyList()
        val rawIds = mutableListOf<String>()
        for (el in data) {
            if (el is JsonPrimitive) {
                el.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.let { rawIds.add(it) }
                continue
            }
            val item = el as? JsonObject ?: continue
            val active = (item["active"] as? JsonPrimitive)?.booleanOrNull ?: true
            if (!active) continue
            val id = ((item["id"] as? JsonPrimitive)?.contentOrNull
                ?: (item["model"] as? JsonPrimitive)?.contentOrNull
                ?: (item["name"] as? JsonPrimitive)?.contentOrNull)
                ?.trim()
                .orEmpty()
            if (id.isNotBlank()) rawIds.add(id)
        }
        return rawIds.distinct()
    }

    internal fun parseGroqModelsResponse(rawJson: String): List<String> {
        val allIds = parseAllActiveGroqModelIds(rawJson)
        val whisperIds = allIds.filter { it.contains("whisper", ignoreCase = true) }.sorted()
        if (whisperIds.isNotEmpty()) {
            cachedLiveWhisperModels = whisperIds
        }
        return SuperAvonAiClient.rankModels(allIds)
    }

    internal fun parseEndpointModelsResponse(
        rawJson: String,
        filterGroqChatOnly: Boolean
    ): List<String> {
        if (filterGroqChatOnly) return parseGroqModelsResponse(rawJson)
        return parseAllActiveGroqModelIds(rawJson)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
    }

    /**
     * Parses live `GET https://generativelanguage.googleapis.com/v1beta/models` response.
     * Filters strictly for models that support `generateContent` and strips `models/` prefix.
     * Zero hardcoded model names!
     */
    internal fun parseGeminiModelsResponse(rawJson: String): List<String> {
        val trimmed = rawJson.trim()
        if (trimmed.isBlank()) return emptyList()
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
        val modelsArr = root.optJSONArray("models") ?: root.optJSONArray("data") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until modelsArr.length()) {
            val item = modelsArr.optJSONObject(i) ?: continue
            val rawName = item.optString("name").ifBlank { item.optString("id") }.trim()
            val cleanId = rawName.removePrefix("models/").trim()
            if (cleanId.isBlank()) continue
            val methodsArr = item.optJSONArray("supportedGenerationMethods")
            if (methodsArr != null && methodsArr.length() > 0) {
                var supportsGenerateContent = false
                for (m in 0 until methodsArr.length()) {
                    if (methodsArr.optString(m).equals("generateContent", ignoreCase = true)) {
                        supportsGenerateContent = true
                        break
                    }
                }
                if (!supportsGenerateContent) continue
            }
            val lower = cleanId.lowercase()
            if (lower.contains("embedding") || lower.contains("aqa") || lower.contains("imagen")) {
                continue
            }
            result.add(cleanId)
        }
        return result.distinct().sorted()
    }

    internal fun isModelUnavailableError(httpErr: GroqHttpException): Boolean {
        if (httpErr.statusCode == 404) return true
        val combined = "${httpErr.message} ${httpErr.rawBody}".lowercase()
        return combined.contains("model_not_found") ||
            combined.contains("model_decommissioned") ||
            combined.contains("does not exist or you do not have access") ||
            combined.contains("has been decommissioned")
    }

    /**
     * When Groq returns HTTP 404 / model_not_found for a stale saved model ID, fetches the key's
     * live available models from `GET /openai/v1/models`, selects a live working model, persists it,
     * and returns the replacement model ID for immediate transparent retry.
     */
    suspend fun recoverLiveModelAfterModelNotFound(
        apiKey: String,
        failedModelId: String,
        baseUrl: String = AiProviderConfig.GROQ_BASE_URL
    ): String? = withContext(Dispatchers.IO) {
        val keys = if (apiKey.isBlank()) emptyList() else listOf(apiKey)
        val isGroq = baseUrl.trim().trimEnd('/').equals(AiProviderConfig.GROQ_BASE_URL, ignoreCase = true)
        val fetched = fetchModelsForEndpoint(
            baseUrl = baseUrl,
            apiKeys = keys,
            selectedKeyIndex = 0,
            filterGroqChatOnly = isGroq
        ).getOrNull() ?: return@withContext null
        val replacement = fetched.models.firstOrNull { !it.equals(failedModelId, ignoreCase = true) }
            ?: fetched.models.firstOrNull()
            ?: return@withContext null
        val targetMode = if (isGroq) {
            AiProviderMode.GROQ_API
        } else {
            AiProviderConfigStore.current().mode
        }
        AiProviderConfigStore.updateInMemoryOnly(
            fetchedModels = fetched.models,
            selectedModel = replacement,
            targetMode = targetMode
        )
        Log.w(TAG, "Recovered from unavailable model '$failedModelId' -> live model '$replacement'")
        replacement
    }

    internal fun pickDefaultGroqModel(
        availableModels: List<String>,
        explicitSelection: String
    ): String {
        val trimmedSel = explicitSelection.trim()
        if (trimmedSel.isNotBlank() && (availableModels.isEmpty() || availableModels.contains(trimmedSel))) {
            return trimmedSel
        }
        val preferred120B = availableModels.firstOrNull {
            it.equals("openai/gpt-oss-120b", ignoreCase = true)
        }
        return preferred120B ?: availableModels.firstOrNull().orEmpty()
    }

    /**
     * Resolves the active model for Normal AI & Floating Orb (Groq API, Gemini REST API, or Custom Base URL),
     * fetching live models when needed (zero hardcoded Normal AI models).
     */
    suspend fun resolveActiveNormalEndpointModelOrFetchLive(): String = withContext(Dispatchers.IO) {
        val currentCfg = AiProviderConfigStore.current()
        val endpoint = AiProviderConfigStore.resolveEndpoint(currentCfg)
        if (endpoint.mode == AiProviderMode.CUSTOM_BASE_URL && endpoint.selectedModel.isNotBlank()) {
            return@withContext endpoint.selectedModel
        }
        val cached = currentCfg.profileFor(endpoint.mode).cachedFetchedModels
        if (endpoint.selectedModel.isNotBlank() &&
            (cached.isEmpty() || cached.contains(endpoint.selectedModel))
        ) {
            return@withContext endpoint.selectedModel
        }
        if (cached.isNotEmpty()) {
            val chosenCached = when (endpoint.mode) {
                AiProviderMode.CUSTOM_BASE_URL,
                AiProviderMode.GEMINI_API,
                AiProviderMode.GEMINI_PLAN_MODE -> endpoint.selectedModel.ifBlank { cached.first() }
                AiProviderMode.GROQ_API,
                AiProviderMode.GEMINI_TASK_LIVE -> pickDefaultGroqModel(cached, endpoint.selectedModel)
            }
            AiProviderConfigStore.updateInMemoryOnly(
                fetchedModels = cached,
                selectedModel = chosenCached,
                targetMode = endpoint.mode
            )
            return@withContext chosenCached
        }
        if (endpoint.mode == AiProviderMode.GROQ_API && endpoint.apiKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }
        if (endpoint.mode == AiProviderMode.GEMINI_API && endpoint.apiKeys.isEmpty()) {
            throw IllegalStateException(missingGeminiNormalSetupGuidanceHindi())
        }
        val fetched = if (endpoint.mode == AiProviderMode.GEMINI_API) {
            fetchGeminiNormalModels(
                apiKeys = endpoint.apiKeys,
                selectedKeyIndex = endpoint.selectedKeyIndex
            )
        } else {
            fetchModelsForEndpoint(
                baseUrl = endpoint.baseUrl,
                apiKeys = endpoint.apiKeys,
                selectedKeyIndex = endpoint.selectedKeyIndex,
                filterGroqChatOnly = (endpoint.mode == AiProviderMode.GROQ_API)
            )
        }.getOrElse { err ->
            throw IllegalStateException(
                "Live models fetch failed (${endpoint.baseUrl}): ${err.message ?: "Check API key or internet"}",
                err
            )
        }
        val chosenLive = (
            when (endpoint.mode) {
                AiProviderMode.CUSTOM_BASE_URL,
                AiProviderMode.GEMINI_API,
                AiProviderMode.GEMINI_PLAN_MODE -> endpoint.selectedModel.ifBlank { fetched.models.firstOrNull().orEmpty() }
                AiProviderMode.GROQ_API,
                AiProviderMode.GEMINI_TASK_LIVE -> pickDefaultGroqModel(fetched.models, endpoint.selectedModel)
            }
        )
            .takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No live chat models available at ${endpoint.baseUrl}.")
        AiProviderConfigStore.updateInMemoryOnly(
            fetchedModels = fetched.models,
            selectedModel = chosenLive,
            selectedKeyIndex = fetched.activeKeyIndex,
            targetMode = endpoint.mode
        )
        return@withContext chosenLive
    }

    /**
     * Resolves the user's selected live Groq model. If none is selected yet (or the cached live list
     * shows the saved model is no longer available), fetches live available models directly from
     * `GET /openai/v1/models` with the active API key and picks `openai/gpt-oss-120b` by default if available.
     */
    suspend fun resolveActiveGroqModelOrFetchLive(): String = withContext(Dispatchers.IO) {
        val currentCfg = AiProviderConfigStore.current()
        val groqProfile = currentCfg.groqProfile.sanitizedForPersistence(forGeminiTask = false)
        val cached = groqProfile.cachedFetchedModels
        val selectedModel = groqProfile.selectedModel.trim()
        if (selectedModel.isNotBlank() &&
            (cached.isEmpty() || cached.contains(selectedModel))
        ) {
            return@withContext selectedModel
        }
        if (cached.isNotEmpty()) {
            val chosenCached = pickDefaultGroqModel(cached, selectedModel)
            AiProviderConfigStore.updateInMemoryOnly(
                fetchedModels = cached,
                selectedModel = chosenCached,
                targetMode = AiProviderMode.GROQ_API
            )
            return@withContext chosenCached
        }
        val keys = groqProfile.apiKeys
        if (keys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }
        val fetched = fetchGroqModels(
            apiKeys = keys,
            selectedKeyIndex = groqProfile.selectedKeyIndex
        ).getOrElse { err ->
            throw IllegalStateException(
                "Groq live models fetch failed: ${err.message ?: "Check Groq API key in Settings (⚙️)"}",
                err
            )
        }
        val chosenLive = pickDefaultGroqModel(fetched.models, selectedModel)
            .takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No live chat models available on this Groq API key.")
        AiProviderConfigStore.updateInMemoryOnly(
            fetchedModels = fetched.models,
            selectedModel = chosenLive,
            selectedKeyIndex = fetched.activeKeyIndex,
            targetMode = AiProviderMode.GROQ_API
        )
        return@withContext chosenLive
    }

    /**
     * Fetches live available Groq models from `GET /openai/v1/models` with multi-key failover.
     */
    suspend fun fetchGroqModels(
        apiKeys: List<String>,
        selectedKeyIndex: Int = 0
    ): Result<GroqFetchModelsResult> {
        val cleaned = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
        if (cleaned.isEmpty()) {
            return Result.failure(IllegalStateException(missingSetupGuidanceHindi()))
        }
        return fetchModelsForEndpoint(
            baseUrl = AiProviderConfig.GROQ_BASE_URL,
            apiKeys = cleaned,
            selectedKeyIndex = selectedKeyIndex
        )
    }

    /**
     * Fetches live available models from `<baseUrl>/models` (supports both keyless Custom Base URL and keyed endpoints).
     */
    suspend fun fetchModelsForEndpoint(
        baseUrl: String,
        apiKeys: List<String> = emptyList(),
        selectedKeyIndex: Int = 0,
        filterGroqChatOnly: Boolean = true
    ): Result<GroqFetchModelsResult> = withContext(Dispatchers.IO) {
        val cleaned = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
        val ordered: List<Pair<Int, String>> = if (cleaned.isEmpty()) {
            listOf(0 to "")
        } else {
            val safeIdx = selectedKeyIndex.coerceIn(0, cleaned.lastIndex)
            buildList {
                add(safeIdx to cleaned[safeIdx])
                cleaned.forEachIndexed { idx, k -> if (idx != safeIdx) add(idx to k) }
            }
        }
        val modelsUrl = buildModelsUrl(baseUrl)
        var lastErr: Throwable? = null
        for ((slotIdx, key) in ordered) {
            currentCoroutineContext().ensureActive()
            val t0 = System.currentTimeMillis()
            try {
                val reqBuilder = Request.Builder()
                    .url(modelsUrl)
                    .header("Accept", "application/json")
                    .get()
                if (key.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer $key")
                }

                restHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractGroqErrorMessage(rawBody)
                        throw IOException("HTTP ${resp.code}: ${errMsg.ifBlank { rawBody.take(160) }}")
                    }
                    val models = parseEndpointModelsResponse(rawBody, filterGroqChatOnly = filterGroqChatOnly)
                    if (models.isEmpty()) {
                        throw IOException("No chat models returned from $modelsUrl")
                    }
                    val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    return@withContext Result.success(
                        GroqFetchModelsResult(
                            models = models,
                            activeKeyIndex = slotIdx,
                            latencyMs = latency
                        )
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "/models fetch failed at $modelsUrl (slot#${slotIdx + 1}): ${t.message}")
            }
        }
        Result.failure(lastErr ?: IOException("Failed to fetch models from $modelsUrl"))
    }

    /**
     * Fetches live available Gemini `generateContent` models directly from
     * `GET https://generativelanguage.googleapis.com/v1beta/models?key=<apiKey>` with multi-key failover.
     */
    suspend fun fetchGeminiNormalModels(
        apiKeys: List<String>,
        selectedKeyIndex: Int = 0
    ): Result<GroqFetchModelsResult> = withContext(Dispatchers.IO) {
        val cleaned = apiKeys.map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("gsk_") }
        if (cleaned.isEmpty()) {
            return@withContext Result.failure(IllegalStateException(missingGeminiNormalSetupGuidanceHindi()))
        }
        val safeIdx = selectedKeyIndex.coerceIn(0, cleaned.lastIndex)
        val ordered = buildList {
            add(safeIdx to cleaned[safeIdx])
            cleaned.forEachIndexed { idx, k -> if (idx != safeIdx) add(idx to k) }
        }
        var lastErr: Throwable? = null
        for ((slotIdx, key) in ordered) {
            currentCoroutineContext().ensureActive()
            val t0 = System.currentTimeMillis()
            val url = buildGeminiModelsListUrl(key)
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                restHttpClient.newCall(req).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractGroqErrorMessage(rawBody)
                        throw IOException("HTTP ${resp.code}: ${errMsg.ifBlank { rawBody.take(160) }}")
                    }
                    val models = parseGeminiModelsResponse(rawBody)
                    if (models.isEmpty()) {
                        throw IOException("No generateContent models returned by Gemini API.")
                    }
                    val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    return@withContext Result.success(
                        GroqFetchModelsResult(
                            models = models,
                            activeKeyIndex = slotIdx,
                            latencyMs = latency
                        )
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "Gemini v1beta/models fetch failed (slot#${slotIdx + 1}): ${t.message}")
            }
        }
        Result.failure(lastErr ?: IOException("Failed to fetch live Gemini models"))
    }

    internal fun extractGroqErrorMessage(rawBody: String): String {
        return runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")
    }

    internal fun parseChatCompletionPayload(rawBody: String): JSONObject {
        val trimmed = rawBody.trim().trimStart('\uFEFF')
        if (trimmed.isBlank()) {
            throw IOException("Empty response body from AI server")
        }
        if (trimmed.startsWith("{")) {
            return JSONObject(trimmed)
        }
        if (trimmed.startsWith("data:", ignoreCase = true) || trimmed.contains("\ndata:", ignoreCase = true)) {
            val contentBuf = StringBuilder()
            val toolCallDeltas = linkedMapOf<Int, JSONObject>()
            var lastChunkObj: JSONObject? = null
            for (line in trimmed.lineSequence()) {
                val cleanLine = line.trim()
                if (!cleanLine.startsWith("data:", ignoreCase = true)) continue
                val payload = cleanLine.removePrefix("data:").removePrefix("DATA:").trim()
                if (payload.isBlank() || payload == "[DONE]") continue
                val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                lastChunkObj = chunk
                val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: continue
                val msg = choice.optJSONObject("message")
                if (msg != null) {
                    val mContent = msg.optString("content").orEmpty()
                    if (mContent.isNotEmpty()) contentBuf.append(mContent)
                }
                val delta = choice.optJSONObject("delta")
                if (delta != null) {
                    val dContent = delta.optString("content").orEmpty()
                    if (dContent.isNotEmpty()) contentBuf.append(dContent)
                    val tcArr = delta.optJSONArray("tool_calls")
                    if (tcArr != null) {
                        for (i in 0 until tcArr.length()) {
                            val tcDelta = tcArr.optJSONObject(i) ?: continue
                            val idx = tcDelta.optInt("index", i)
                            val acc = toolCallDeltas.getOrPut(idx) {
                                JSONObject()
                                    .put("type", "function")
                                    .put("function", JSONObject().put("name", "").put("arguments", ""))
                            }
                            val idStr = tcDelta.optString("id")
                            if (idStr.isNotBlank()) acc.put("id", idStr)
                            val fnDelta = tcDelta.optJSONObject("function")
                            if (fnDelta != null) {
                                val accFn = acc.getJSONObject("function")
                                val fnName = fnDelta.optString("name")
                                if (fnName.isNotBlank()) {
                                    accFn.put("name", accFn.optString("name") + fnName)
                                }
                                val fnArgs = fnDelta.optString("arguments")
                                if (fnArgs.isNotEmpty()) {
                                    accFn.put("arguments", accFn.optString("arguments") + fnArgs)
                                }
                            }
                        }
                    }
                }
            }
            if (contentBuf.isNotEmpty() || toolCallDeltas.isNotEmpty()) {
                val msgObj = JSONObject()
                    .put("role", "assistant")
                    .put("content", contentBuf.toString())
                if (toolCallDeltas.isNotEmpty()) {
                    msgObj.put("tool_calls", JSONArray().apply {
                        toolCallDeltas.values.forEach { put(it) }
                    })
                }
                return JSONObject().put(
                    "choices",
                    JSONArray().put(JSONObject().put("index", 0).put("message", msgObj))
                )
            }
            if (lastChunkObj != null) return lastChunkObj
        }
        return JSONObject(trimmed)
    }

    internal fun executeGroqChatCompletion(
        client: OkHttpClient,
        apiKey: String,
        requestBodyJson: String,
        baseUrl: String = AiProviderConfig.GROQ_BASE_URL
    ): JSONObject {
        val reqBuilder = Request.Builder()
            .url(buildChatCompletionsUrl(baseUrl))
            .header("Content-Type", "application/json")
            .post(requestBodyJson.toRequestBody(JSON_MEDIA_TYPE))
        val cleanKey = apiKey.trim()
        if (cleanKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $cleanKey")
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val rawBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = extractGroqErrorMessage(rawBody)
                throw GroqHttpException(
                    statusCode = resp.code,
                    rawBody = rawBody,
                    message = "HTTP ${resp.code}${if (errMsg.isNotBlank()) ": ${errMsg.take(220)}" else ": ${rawBody.take(180)}"}"
                )
            }
            return parseChatCompletionPayload(rawBody)
        }
    }

    class GroqHttpException(
        val statusCode: Int,
        val rawBody: String,
        message: String
    ) : IOException(message)

    internal data class ParsedGroqChoice(
        val text: String,
        val toolCalls: List<JSONObject>,
        val rawAssistantMessage: JSONObject?
    )

    internal fun parseGroqChatResponse(root: JSONObject): ParsedGroqChoice {
        val choices = root.optJSONArray("choices")
        val firstChoice = choices?.optJSONObject(0)
        val message = firstChoice?.optJSONObject("message") ?: firstChoice?.optJSONObject("delta")
        val rawContent = when {
            message != null && !message.isNull("content") -> {
                val contentVal = message.opt("content")
                when (contentVal) {
                    is JSONArray -> buildString {
                        for (i in 0 until contentVal.length()) {
                            val part = contentVal.opt(i)
                            when (part) {
                                is JSONObject -> append(part.optString("text").ifBlank { part.optString("content") })
                                is String -> append(part)
                            }
                        }
                    }
                    is String -> contentVal
                    else -> message.optString("content").orEmpty()
                }
            }
            firstChoice != null && !firstChoice.isNull("text") -> firstChoice.optString("text").orEmpty()
            else -> ""
        }.ifBlank {
            message?.optString("reasoning_content").orEmpty()
        }
        val cleanText = stripReasoningThinkTags(rawContent)
        val calls = mutableListOf<JSONObject>()
        val tcArr = message?.optJSONArray("tool_calls")
        if (tcArr != null) {
            for (i in 0 until tcArr.length()) {
                val tc = tcArr.optJSONObject(i) ?: continue
                calls.add(tc)
            }
        }
        return ParsedGroqChoice(
            text = cleanText,
            toolCalls = calls,
            rawAssistantMessage = message
        )
    }

    internal data class ParsedGeminiNormalResponse(
        val text: String,
        val functionCalls: List<JSONObject>,
        val rawModelContent: JSONObject?
    )

    internal fun executeGeminiNormalGenerateContent(
        client: OkHttpClient,
        apiKey: String,
        modelId: String,
        requestBodyJson: String
    ): JSONObject {
        val url = buildGeminiGenerateContentUrl(modelId = modelId, apiKey = apiKey)
        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(requestBodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(req).execute().use { resp ->
            val rawBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = extractGroqErrorMessage(rawBody)
                throw GroqHttpException(
                    statusCode = resp.code,
                    rawBody = rawBody,
                    message = "HTTP ${resp.code}${if (errMsg.isNotBlank()) ": ${errMsg.take(220)}" else ": ${rawBody.take(180)}"}"
                )
            }
            val trimmed = rawBody.trim().trimStart('\uFEFF')
            if (trimmed.isBlank()) throw IOException("Empty response body from Gemini API")
            return JSONObject(trimmed)
        }
    }

    internal fun parseGeminiNormalResponse(root: JSONObject): ParsedGeminiNormalResponse {
        val firstCandidate = root.optJSONArray("candidates")?.optJSONObject(0)
        val contentObj = firstCandidate?.optJSONObject("content")
        val parts = contentObj?.optJSONArray("parts")
        val visibleText = StringBuilder()
        val anyTextFallback = StringBuilder()
        val calls = mutableListOf<JSONObject>()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val fnCall = part.optJSONObject("functionCall")
                if (fnCall != null) {
                    calls.add(fnCall)
                }
                val partText = part.optString("text")
                if (partText.isNotBlank()) {
                    anyTextFallback.append(partText)
                    if (!part.optBoolean("thought", false)) {
                        visibleText.append(partText)
                    }
                }
            }
        }
        val cleanText = stripReasoningThinkTags(
            visibleText.toString().ifBlank { anyTextFallback.toString() }
        )
        return ParsedGeminiNormalResponse(
            text = cleanText,
            functionCalls = calls,
            rawModelContent = contentObj
        )
    }

    internal fun convertOpenAiToolsToGeminiTools(openAiTools: JSONArray): JSONArray {
        val decls = JSONArray()
        for (i in 0 until openAiTools.length()) {
            val item = openAiTools.optJSONObject(i) ?: continue
            val fn = item.optJSONObject("function") ?: continue
            val name = fn.optString("name").trim()
            if (name.isBlank()) continue
            val decl = JSONObject()
                .put("name", name)
                .put("description", fn.optString("description"))
            val params = fn.optJSONObject("parameters")
            if (params != null) {
                decl.put("parameters", JSONObject(params.toString()))
            }
            decls.put(decl)
        }
        return JSONArray().put(JSONObject().put("functionDeclarations", decls))
    }

    private suspend fun generateTextWithGeminiNormal(
        systemPrompt: String,
        userPrompt: String,
        enableGoogleSearch: Boolean,
        temperature: Double
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val geminiKeys = AiProviderConfigStore.current().geminiNormalProfile.orderedKeysForFailover()
        if (geminiKeys.isEmpty()) {
            throw IllegalStateException(missingGeminiNormalSetupGuidanceHindi())
        }

        var modelId = resolveActiveNormalEndpointModelOrFetchLive()
        var recoveredUnavailableModel = false
        val geminiTools = if (enableGoogleSearch) {
            val openAiSearchTool = JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
                            .put(
                                "description",
                                "Search live Google News & Web for current facts, schedules, scores, news, weather, or prices."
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
            convertOpenAiToolsToGeminiTools(openAiSearchTool)
        } else null

        var lastError: Throwable? = null
        for (key in geminiKeys) {
            currentCoroutineContext().ensureActive()
            try {
                val contents = JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                )
                var allowTools = geminiTools != null
                for (round in 0..3) {
                    val bodyObj = JSONObject().apply {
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
                        executeGeminiNormalGenerateContent(
                            client = restHttpClient,
                            apiKey = key,
                            modelId = modelId,
                            requestBodyJson = bodyObj.toString()
                        )
                    } catch (httpErr: GroqHttpException) {
                        if (isModelUnavailableError(httpErr) && !recoveredUnavailableModel) {
                            val fetched = fetchGeminiNormalModels(listOf(key), 0).getOrNull()
                            val replacement = fetched?.models?.firstOrNull { !it.equals(modelId, ignoreCase = true) }
                                ?: fetched?.models?.firstOrNull()
                            if (!replacement.isNullOrBlank()) {
                                modelId = replacement
                                recoveredUnavailableModel = true
                                AiProviderConfigStore.updateInMemoryOnly(
                                    fetchedModels = fetched?.models.orEmpty(),
                                    selectedModel = replacement,
                                    targetMode = AiProviderMode.GEMINI_API
                                )
                                continue
                            }
                        }
                        if (httpErr.statusCode == 400 && allowTools &&
                            (httpErr.rawBody.contains("tool", ignoreCase = true) ||
                                httpErr.rawBody.contains("function", ignoreCase = true))
                        ) {
                            allowTools = false
                            continue
                        }
                        throw httpErr
                    }

                    val parsed = parseGeminiNormalResponse(respJson)
                    if (parsed.functionCalls.isNotEmpty() && round < 2) {
                        if (parsed.rawModelContent != null) {
                            contents.put(parsed.rawModelContent)
                        }
                        val responseParts = JSONArray()
                        for (fc in parsed.functionCalls) {
                            val fnName = fc.optString("name").trim()
                            val argsObj = fc.optJSONObject("args") ?: JSONObject()
                            val toolPayloadObj = if (fnName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                fnName == "google_search"
                            ) {
                                val query = argsObj.optString("query").trim().ifBlank { userPrompt }
                                val searchRes = withTimeoutOrNull(9_500L) {
                                    TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                                } ?: LiveGoogleSearchResult(
                                    query = query,
                                    summaryText = "Live search timed out quickly; answer clearly or note offline issue.",
                                    succeeded = false
                                )
                                allowTools = false
                                JSONObject()
                                    .put("status", if (searchRes.succeeded) "ok" else "error")
                                    .put("query", query)
                                    .put("results", searchRes.toToolPayloadText(maxChars = 2400))
                            } else {
                                JSONObject().put("status", "unsupported_tool")
                            }
                            responseParts.put(
                                JSONObject().put(
                                    "functionResponse",
                                    JSONObject()
                                        .put("name", fnName)
                                        .put("response", toolPayloadObj)
                                )
                            )
                        }
                        contents.put(JSONObject().put("role", "user").put("parts", responseParts))
                        continue
                    }

                    if (parsed.text.isNotBlank()) {
                        return@withContext parsed.text to "Gemini ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)}"
                    }
                    throw IOException("Empty response from Gemini ($modelId)")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "Gemini ($modelId) text failed: ${t.message}")
            }
        }
        throw lastError ?: IOException("Gemini ($modelId) request failed")
    }

    /**
     * Generates a complete non-streaming text response using the active Normal AI provider
     * (Gemini Normal REST, Custom Base URL, or Groq `/chat/completions`).
     */
    suspend fun generateTextWithUserKey(
        systemPrompt: String,
        userPrompt: String,
        enableGoogleSearch: Boolean = true,
        temperature: Double = 0.35
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val activeEndpoint = AiProviderConfigStore.resolveEndpoint()
        if (activeEndpoint.mode == AiProviderMode.GEMINI_API) {
            return@withContext generateTextWithGeminiNormal(
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                enableGoogleSearch = enableGoogleSearch,
                temperature = temperature
            )
        }

        val useCustom = activeEndpoint.mode == AiProviderMode.CUSTOM_BASE_URL
        val requestKeys: List<String> = if (useCustom) {
            activeEndpoint.apiKeys.ifEmpty { listOf("") }
        } else {
            val groqKeys = AiProviderConfigStore.current().groqProfile.orderedKeysForFailover()
            if (groqKeys.isEmpty()) {
                throw IllegalStateException(missingSetupGuidanceHindi())
            }
            groqKeys
        }
        val targetBaseUrl = if (useCustom) activeEndpoint.baseUrl else AiProviderConfig.GROQ_BASE_URL
        val providerPrefix = if (useCustom) "SuperAvon ⚡" else "Groq ⚡"

        var modelId = if (useCustom) {
            resolveActiveNormalEndpointModelOrFetchLive()
        } else {
            resolveActiveGroqModelOrFetchLive()
        }
        var recoveredUnavailableModel = false
        val toolsArray = if (enableGoogleSearch) {
            JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
                            .put(
                                "description",
                                "Search live Google News & Web for current facts, schedules, scores, news, weather, or prices."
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
        } else null

        var lastError: Throwable? = null
        for (key in requestKeys) {
            currentCoroutineContext().ensureActive()
            try {
                val messages = JSONArray().apply {
                    if (systemPrompt.isNotBlank()) {
                        put(JSONObject().put("role", "system").put("content", systemPrompt))
                    }
                    put(JSONObject().put("role", "user").put("content", userPrompt))
                }

                var allowTools = toolsArray != null
                for (round in 0..3) {
                    val bodyObj = JSONObject().apply {
                        put("model", modelId)
                        put("messages", messages)
                        put("temperature", temperature)
                        put("stream", false)
                        if (allowTools && toolsArray != null) {
                            put("tools", toolsArray)
                            put("tool_choice", "auto")
                        }
                    }

                    val respJson = try {
                        executeGroqChatCompletion(
                            client = restHttpClient,
                            apiKey = key,
                            requestBodyJson = bodyObj.toString(),
                            baseUrl = targetBaseUrl
                        )
                    } catch (httpErr: GroqHttpException) {
                        if (!useCustom && isModelUnavailableError(httpErr) && !recoveredUnavailableModel) {
                            val replacement = recoverLiveModelAfterModelNotFound(key, modelId)
                            if (!replacement.isNullOrBlank()) {
                                modelId = replacement
                                recoveredUnavailableModel = true
                                continue
                            }
                        }
                        if (httpErr.statusCode == 400 && allowTools &&
                            (httpErr.rawBody.contains("tool", ignoreCase = true) ||
                                httpErr.rawBody.contains("function", ignoreCase = true))
                        ) {
                            allowTools = false
                            continue
                        }
                        throw httpErr
                    }

                    val parsed = parseGroqChatResponse(respJson)
                    if (parsed.toolCalls.isNotEmpty() && round < 2) {
                        if (parsed.rawAssistantMessage != null) {
                            messages.put(parsed.rawAssistantMessage)
                        }
                        for (tc in parsed.toolCalls) {
                            val callId = tc.optString("id").ifBlank { "call_$round" }
                            val fnObj = tc.optJSONObject("function")
                            val fnName = fnObj?.optString("name").orEmpty()
                            val argsObj = runCatching {
                                JSONObject(fnObj?.optString("arguments").orEmpty().ifBlank { "{}" })
                            }.getOrDefault(JSONObject())

                            val toolContent = if (fnName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                fnName == "google_search"
                            ) {
                                val query = argsObj.optString("query").trim().ifBlank { userPrompt }
                                val searchRes = withTimeoutOrNull(9_500L) {
                                    TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                                } ?: LiveGoogleSearchResult(
                                    query = query,
                                    summaryText = "Live search timed out quickly; answer clearly or note offline issue.",
                                    succeeded = false
                                )
                                allowTools = false
                                JSONObject()
                                    .put("status", if (searchRes.succeeded) "ok" else "error")
                                    .put("query", query)
                                    .put("results", searchRes.toToolPayloadText(maxChars = 2400))
                                    .toString()
                            } else {
                                JSONObject().put("status", "unsupported_tool").toString()
                            }

                            messages.put(
                                JSONObject()
                                    .put("role", "tool")
                                    .put("tool_call_id", callId)
                                    .put("content", toolContent)
                            )
                        }
                        continue
                    }

                    if (parsed.text.isNotBlank()) {
                        return@withContext parsed.text to "$providerPrefix ${AiProviderConfig.shortModelDisplayName(modelId)}"
                    }
                    throw IOException("Empty response from $providerPrefix ($modelId)")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "Groq ($modelId) text failed: ${t.message}")
            }
        }
        throw lastError ?: IOException("Groq ($modelId) request failed")
    }

    private fun extensionForAudioMime(mimeType: String): String = when {
        mimeType.contains("mp3", ignoreCase = true) || mimeType.contains("mpeg", ignoreCase = true) -> "mp3"
        mimeType.contains("wav", ignoreCase = true) -> "wav"
        mimeType.contains("ogg", ignoreCase = true) -> "ogg"
        mimeType.contains("webm", ignoreCase = true) -> "webm"
        mimeType.contains("flac", ignoreCase = true) -> "flac"
        else -> "m4a"
    }

    private fun fetchLiveWhisperModelsSync(apiKey: String): List<String> {
        if (cachedLiveWhisperModels.isNotEmpty()) return cachedLiveWhisperModels
        val req = Request.Builder()
            .url(buildModelsUrl())
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Accept", "application/json")
            .get()
            .build()
        restHttpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw GroqHttpException(
                    statusCode = resp.code,
                    rawBody = raw,
                    message = "HTTP ${resp.code}: ${extractGroqErrorMessage(raw).ifBlank { raw.take(160) }}"
                )
            }
            val allIds = parseAllActiveGroqModelIds(raw)
            val whisperIds = allIds.filter { it.contains("whisper", ignoreCase = true) }
                .sortedWith(compareByDescending<String> { it.contains("turbo", ignoreCase = true) }.thenBy { it })
            cachedLiveWhisperModels = whisperIds
            return whisperIds
        }
    }

    private suspend fun transcribeAudioFileWithGroqWhisper(
        apiKey: String,
        audioFile: File,
        mimeType: String
    ): String {
        val ext = extensionForAudioMime(mimeType)
        val audioMediaType = mimeType.ifBlank { "audio/mp4" }.toMediaType()
        val whisperModels = fetchLiveWhisperModelsSync(apiKey)
        if (whisperModels.isEmpty()) {
            throw IOException("No live Whisper transcription model available on this Groq API key.")
        }
        var lastErr: Throwable? = null
        for (whisperModel in whisperModels) {
            for (attempt in 0..1) {
                try {
                    val multipart = MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart(
                            "file",
                            "lecture_recording.$ext",
                            audioFile.asRequestBody(audioMediaType)
                        )
                        .addFormDataPart("model", whisperModel)
                        .addFormDataPart("response_format", "text")
                        .addFormDataPart("temperature", "0")
                        .build()

                    val req = Request.Builder()
                        .url(buildAudioTranscriptionsUrl())
                        .header("Authorization", "Bearer ${apiKey.trim()}")
                        .post(multipart)
                        .build()

                    pdfRestHttpClient.newCall(req).execute().use { resp ->
                        val rawBody = resp.body?.string().orEmpty().trim()
                        if (!resp.isSuccessful) {
                            val retryAfterSec = resp.header("retry-after")?.toLongOrNull()?.coerceIn(1L, 12L)
                            val errMsg = extractGroqErrorMessage(rawBody)
                            val err = GroqHttpException(
                                statusCode = resp.code,
                                rawBody = rawBody,
                                message = "Whisper HTTP ${resp.code}: ${errMsg.ifBlank { rawBody.take(180) }}"
                            )
                            if (resp.code == 429 && attempt == 0) {
                                delay((retryAfterSec ?: 2L) * 1000L)
                                throw err
                            }
                            throw err
                        }
                        if (rawBody.isNotBlank()) {
                            return rawBody
                        }
                        throw IOException("Empty transcript returned by $whisperModel")
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Groq Whisper ($whisperModel attempt ${attempt + 1}) failed: ${t.message}")
                    if (t is GroqHttpException && (t.statusCode == 401 || t.statusCode == 403)) {
                        throw t
                    }
                    if (t !is GroqHttpException || t.statusCode != 429) {
                        break
                    }
                }
            }
        }
        throw lastErr ?: IOException("Groq Whisper transcription failed")
    }

    /**
     * Transcribes a single audio file/chunk directly via disk-streaming multipart upload (ZERO OOM)
     * using live Groq Whisper with multi-key failover & rate-limit retry.
     */
    suspend fun transcribeAudioFileWithUserKey(
        audioFile: File,
        mimeType: String
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val groqKeys = AiProviderConfigStore.current().groqProfile.orderedKeysForFailover()
        if (groqKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }
        var lastErr: Throwable? = null
        for (key in groqKeys) {
            currentCoroutineContext().ensureActive()
            try {
                val transcript = transcribeAudioFileWithGroqWhisper(
                    apiKey = key,
                    audioFile = audioFile,
                    mimeType = mimeType
                )
                val usedWhisper = cachedLiveWhisperModels.firstOrNull().orEmpty().ifBlank { "whisper" }
                return@withContext transcript to usedWhisper
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "Groq Whisper key failover: ${t.message}")
            }
        }
        throw IllegalStateException(
            "Audio transcription failed on Groq Whisper: ${lastErr?.message ?: "Check Groq API key"}"
        )
    }

    fun hasAnyAudioTranscriptionKey(): Boolean {
        val cfg = AiProviderConfigStore.current()
        return cfg.groqProfile.orderedKeysForFailover().isNotEmpty() ||
            cfg.geminiNormalProfile.orderedKeysForFailover().isNotEmpty() ||
            cfg.geminiTaskProfile.orderedKeysForFailover().isNotEmpty()
    }

    internal fun buildGeminiAudioTranscriptionBodyJson(
        audioBase64: String,
        mimeType: String,
        languageTag: String = "hi-IN"
    ): String {
        val langHint = if (languageTag.startsWith("en", ignoreCase = true)) {
            "English or Hindi"
        } else {
            "Hindi (Devanagari) or English"
        }
        val promptText =
            "Listen carefully to this voice recording and transcribe ONLY the exact words spoken by the user in $langHint. " +
                "If the user spoke only a single digit ('1' or '2' / 'ek' or 'do' / 'one' or 'two'), return just '1' or '2'. " +
                "Do NOT add explanations, labels, or quotes. If completely silent or noise only, return empty string."
        return JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray()
                                .put(JSONObject().put("text", promptText))
                                .put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject()
                                            .put("mimeType", mimeType.ifBlank { "audio/mp4" })
                                            .put("data", audioBase64)
                                    )
                                )
                        )
                )
            )
            .put("generationConfig", JSONObject().put("temperature", 0.0))
            .toString()
    }

    private suspend fun transcribeAudioFileWithGemini(
        audioFile: File,
        mimeType: String,
        languageTag: String = "hi-IN"
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val cfg = AiProviderConfigStore.current()
        val geminiKeys = cfg.geminiNormalProfile.orderedKeysForFailover()
            .ifEmpty { cfg.geminiTaskProfile.orderedKeysForFailover() }
        if (geminiKeys.isEmpty()) {
            throw IllegalStateException(missingGeminiNormalSetupGuidanceHindi())
        }
        var modelId = cfg.geminiNormalProfile.selectedModel.trim()
        if (modelId.isBlank()) {
            val fetched = fetchGeminiNormalModels(geminiKeys, 0).getOrNull()
            modelId = fetched?.models?.firstOrNull {
                it.contains("flash", ignoreCase = true)
            } ?: fetched?.models?.firstOrNull().orEmpty()
        }
        if (modelId.isBlank()) {
            throw IllegalStateException("No live Gemini model available for audio transcription.")
        }

        val audioBytes = audioFile.readBytes()
        val audioB64 = Base64.encodeToString(audioBytes, Base64.NO_WRAP)
        val reqBody = buildGeminiAudioTranscriptionBodyJson(
            audioBase64 = audioB64,
            mimeType = mimeType,
            languageTag = languageTag
        )
        var recoveredUnavailable = false
        var lastErr: Throwable? = null
        for (key in geminiKeys) {
            currentCoroutineContext().ensureActive()
            for (attempt in 0..1) {
                try {
                    val respJson = try {
                        executeGeminiNormalGenerateContent(
                            client = pdfRestHttpClient,
                            apiKey = key,
                            modelId = modelId,
                            requestBodyJson = reqBody
                        )
                    } catch (httpErr: GroqHttpException) {
                        if (isModelUnavailableError(httpErr) && !recoveredUnavailable) {
                            val fetched = fetchGeminiNormalModels(listOf(key), 0).getOrNull()
                            val replacement = fetched?.models?.firstOrNull { !it.equals(modelId, ignoreCase = true) }
                                ?: fetched?.models?.firstOrNull()
                            if (!replacement.isNullOrBlank()) {
                                modelId = replacement
                                recoveredUnavailable = true
                                continue
                            }
                        }
                        if (httpErr.statusCode == 429 && attempt == 0) {
                            delay(1_500L)
                            continue
                        }
                        throw httpErr
                    }
                    val parsed = parseGeminiNormalResponse(respJson)
                    return@withContext parsed.text.trim() to "Gemini ${AiProviderConfig.shortModelDisplayName(modelId)}"
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Gemini audio transcription failed ($modelId): ${t.message}")
                    if (t is GroqHttpException && (t.statusCode == 401 || t.statusCode == 403)) {
                        break
                    }
                    break
                }
            }
        }
        throw IllegalStateException("Audio transcription failed on Gemini: ${lastErr?.message ?: "Check Gemini API key"}")
    }

    /**
     * Transcribes Push-to-Talk audio seamlessly across Groq Whisper and Gemini REST audio input
     * so voice capture works regardless of which Normal Mode AI provider the user selected.
     */
    suspend fun transcribePushToTalkAudioFile(
        audioFile: File,
        mimeType: String,
        languageTag: String = "hi-IN"
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val cfg = AiProviderConfigStore.current()
        val hasGroq = cfg.groqProfile.orderedKeysForFailover().isNotEmpty()
        val hasGemini = cfg.geminiNormalProfile.orderedKeysForFailover().isNotEmpty() ||
            cfg.geminiTaskProfile.orderedKeysForFailover().isNotEmpty()

        val preferGeminiFirst = cfg.mode == AiProviderMode.GEMINI_API && hasGemini
        val attempts: List<suspend () -> Pair<String, String>> = buildList {
            if (preferGeminiFirst) {
                add { transcribeAudioFileWithGemini(audioFile, mimeType, languageTag) }
                if (hasGroq) add { transcribeAudioFileWithUserKey(audioFile, mimeType) }
            } else {
                if (hasGroq) add { transcribeAudioFileWithUserKey(audioFile, mimeType) }
                if (hasGemini) add { transcribeAudioFileWithGemini(audioFile, mimeType, languageTag) }
            }
        }
        if (attempts.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }
        var lastErr: Throwable? = null
        for (attempt in attempts) {
            currentCoroutineContext().ensureActive()
            try {
                val res = attempt()
                return@withContext res
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "Push-to-Talk transcription attempt failed, trying fallback: ${t.message}")
            }
        }
        throw lastErr ?: IllegalStateException("Voice transcription failed")
    }

    /**
     * Synthesizes structured Notes JSON from text/transcript via `pdfRestHttpClient` (240s timeout)
     * with automatic 404 model recovery & 429 rate-limit retry/failover.
     */
    suspend fun synthesizeNotesChunkWithUserKey(
        systemPrompt: String,
        userContent: String,
        temperature: Double = 0.25
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val groqKeys = AiProviderConfigStore.current().groqProfile.orderedKeysForFailover()
        if (groqKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }
        var modelId = resolveActiveGroqModelOrFetchLive()
        var recoveredUnavailable = false
        var lastErr: Throwable? = null

        for (key in groqKeys) {
            currentCoroutineContext().ensureActive()
            for (attempt in 0..1) {
                try {
                    val messages = JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", userContent))

                    val bodyObj = JSONObject()
                        .put("model", modelId)
                        .put("messages", messages)
                        .put("temperature", temperature)
                        .put("stream", false)

                    val respJson = try {
                        executeGroqChatCompletion(
                            client = pdfRestHttpClient,
                            apiKey = key,
                            requestBodyJson = bodyObj.toString()
                        )
                    } catch (httpErr: GroqHttpException) {
                        if (isModelUnavailableError(httpErr) && !recoveredUnavailable) {
                            val replacement = recoverLiveModelAfterModelNotFound(key, modelId)
                            if (!replacement.isNullOrBlank()) {
                                modelId = replacement
                                recoveredUnavailable = true
                                continue
                            }
                        }
                        if (httpErr.statusCode == 429 && attempt == 0) {
                            delay(2_200L)
                            continue
                        }
                        throw httpErr
                    }

                    val parsed = parseGroqChatResponse(respJson)
                    if (parsed.text.isNotBlank()) {
                        return@withContext parsed.text to "Groq Whisper + ${AiProviderConfig.shortModelDisplayName(modelId)}"
                    }
                    throw IOException("Empty Notes PDF response from Groq ($modelId)")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Groq Notes synthesis failed ($modelId): ${t.message}")
                    break
                }
            }
        }
        throw lastErr ?: IOException("Notes PDF synthesis failed on Groq ($modelId)")
    }

    /**
     * Backward-compatible audio-to-notes entry point delegating to disk-streaming Whisper + Groq synthesis.
     */
    suspend fun analyzeAudioWithUserKey(
        audioBytes: ByteArray,
        mimeType: String,
        prompt: String
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val ext = extensionForAudioMime(mimeType)
        val tmpFile = File.createTempFile("tapmind_audio_", ".$ext")
        try {
            tmpFile.writeBytes(audioBytes)
            val (transcript, _) = transcribeAudioFileWithUserKey(tmpFile, mimeType)
            return@withContext synthesizeNotesChunkWithUserKey(
                systemPrompt = prompt,
                userContent = "FULL VERBATIM AUDIO TRANSCRIPT:\n\n$transcript\n\nReturn ONLY the valid JSON object with complete, high-value notes."
            )
        } finally {
            runCatching { tmpFile.delete() }
        }
    }
}
