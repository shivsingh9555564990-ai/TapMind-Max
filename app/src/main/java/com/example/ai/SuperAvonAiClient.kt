package com.example.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * Lightweight coordinator & utility helper for TapMind (100% Groq API with dynamic model selection).
 */
object SuperAvonAiClient {
    private val excludedModelKeywords = listOf(
        "embed",
        "whisper",
        "tts",
        "guard",
        "prompt-guard",
        "safeguard",
        "playai",
        "orpheus",
        "dall-e",
        "moderation",
        "audio",
        "imagen",
        "rerank",
        "flux",
        "sdxl",
        "video",
        "distil-whisper"
    )

    fun invalidateModelCache() {
        // Dynamic selection always reads live-fetched models from AiProviderConfigStore.
    }

    suspend fun discoverAndSelectBestModel(@Suppress("UNUSED_PARAMETER") forceRefresh: Boolean = false): String =
        TapMindDirectAiFallback.resolveActiveNormalEndpointModelOrFetchLive()

    suspend fun fetchAvailableModelsForConfig(
        config: AiProviderConfig,
        targetMode: AiProviderMode = config.mode
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        when (targetMode) {
            AiProviderMode.CUSTOM_BASE_URL -> {
                val baseUrl = AiProviderConfigStore.normalizeBaseUrl(
                    config.customBaseUrlProfile.baseUrl,
                    fallback = AiProviderConfig.CUSTOM_BASE_URL
                )
                TapMindDirectAiFallback.fetchModelsForEndpoint(
                    baseUrl = baseUrl,
                    apiKeys = config.customBaseUrlProfile.apiKeys,
                    selectedKeyIndex = config.customBaseUrlProfile.selectedKeyIndex,
                    filterGroqChatOnly = false
                ).map { it.models }
            }
            AiProviderMode.GEMINI_API -> {
                TapMindDirectAiFallback.fetchGeminiNormalModels(
                    apiKeys = config.geminiNormalProfile.apiKeys,
                    selectedKeyIndex = config.geminiNormalProfile.selectedKeyIndex
                ).map { it.models }
            }
            AiProviderMode.GEMINI_PLAN_MODE -> {
                TapMindDirectAiFallback.fetchGeminiNormalModels(
                    apiKeys = config.geminiPlanProfile.apiKeys,
                    selectedKeyIndex = config.geminiPlanProfile.selectedKeyIndex
                ).map { AiProviderConfig.rankPlanFlashModels(it.models) }
            }
            AiProviderMode.GROQ_API,
            AiProviderMode.GEMINI_TASK_LIVE -> {
                val keys = config.groqProfile.apiKeys
                TapMindDirectAiFallback.fetchGroqModels(
                    apiKeys = keys,
                    selectedKeyIndex = config.groqProfile.selectedKeyIndex
                ).map { it.models }
            }
        }
    }

    internal fun rankModels(rawModels: List<String>): List<String> {
        return rawModels
            .map { it.trim() }
            .filter { modelId ->
                if (modelId.isBlank()) return@filter false
                val lower = modelId.lowercase()
                excludedModelKeywords.none { excluded -> lower.contains(excluded) }
            }
            .distinct()
            .sorted()
    }

    suspend fun interpretUserVoiceReplyWithAi(
        questionAsked: String,
        userSpokenReply: String,
        currentTaskGoal: String = ""
    ): VoiceReplyAiEvaluation {
        val sysPrompt = """
            You are TapMind AI's real-time voice intent interpreter.
            Understand the user's spoken reply in context (without rigid keyword guessing):
            - "APPROVE": User is granting permission / agreeing to proceed with the asked step.
            - "DECLINE_STEP": User is declining this specific step or saying not to do this risky action.
            - "PAUSE_AGENT": User is explicitly telling TapMind AI to pause its current task.
            - "CLOSE_AGENT": **ONLY** when the user explicitly addresses TapMind/AI itself to shut down (e.g., "TapMind close karo", "TapMind band karo", "Hey Mind close", "khud band ho jao", "close yourself", "AI band karo"). **NEVER** return "CLOSE_AGENT" for generic "band karo", "ads band karo", "app close karo", etc.!
            - "NEW_TASK_OR_INSTRUCTION": User is giving a phone task command or instruction.
            Respond ONLY with valid JSON:
            {
              "intent": "APPROVE | DECLINE_STEP | PAUSE_AGENT | CLOSE_AGENT | NEW_TASK_OR_INSTRUCTION",
              "spokenHindiResponse": "100% शुद्ध देवनागरी हिंदी में छोटा जवाब",
              "extractedCommand": "User's task command if NEW_TASK_OR_INSTRUCTION"
            }
        """.trimIndent()
        val usrPrompt = """
            Question Asked by TapMind: "$questionAsked"
            Active Task Goal: "${currentTaskGoal.ifBlank { "None (Wakeup / Standby)" }}"
            User Spoken Reply: "$userSpokenReply"
        """.trimIndent()

        return try {
            val (raw, _) = withTimeout(12_000L) {
                TapMindDirectAiFallback.generateTextWithUserKey(
                    systemPrompt = sysPrompt,
                    userPrompt = usrPrompt,
                    enableGoogleSearch = false,
                    temperature = 0.0
                )
            }
            val json = extractJsonObject(raw)
            val intentRaw = json.optString("intent", "NEW_TASK_OR_INSTRUCTION").uppercase().trim()
            val rawParsedIntent = runCatching { UserVoiceReplyIntent.valueOf(intentRaw) }
                .getOrDefault(UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION)
            val parsedIntent = if (rawParsedIntent == UserVoiceReplyIntent.CLOSE_AGENT &&
                !isExplicitSelfCloseTapMindCommand(userSpokenReply)
            ) {
                UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION
            } else {
                rawParsedIntent
            }
            VoiceReplyAiEvaluation(
                intent = parsedIntent,
                spokenHindiResponse = json.optString("spokenHindiResponse").trim(),
                extractedCommand = json.optString("extractedCommand").trim().ifBlank { userSpokenReply }
            )
        } catch (_: Throwable) {
            VoiceReplyAiEvaluation(
                intent = UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION,
                spokenHindiResponse = "",
                extractedCommand = userSpokenReply
            )
        }
    }

    internal fun buildDefaultNextTaskSuggestions(
        goal: String,
        currentPackage: String,
        remainingMilestones: List<String> = emptyList(),
        searchKeywords: String = ""
    ): List<String> {
        val cleanGoal = goal.trim().removePrefix("🎙️").trim()
        val cleanKeywords = searchKeywords.trim()
        val appShortName = currentPackage.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        val result = linkedSetOf<String>()

        remainingMilestones
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(2)
            .forEach { milestone ->
                val shortMs = if (milestone.length > 44) milestone.take(41) + "..." else milestone
                result.add("आगे बढ़ें: $shortMs")
            }

        if (cleanGoal.isNotBlank() && !cleanGoal.startsWith("Ready", ignoreCase = true)) {
            val shortGoal = if (cleanGoal.length > 36) cleanGoal.take(33) + "..." else cleanGoal
            result.add("टास्क पूरा करो: $shortGoal")
            if (cleanKeywords.isNotBlank()) {
                result.add("'$cleanKeywords' फिर से सर्च करके आगे बढ़ो")
            } else {
                result.add("स्क्रीन स्क्रॉल करके '$shortGoal' ढूँढो")
            }
            if (appShortName.isNotBlank() &&
                !currentPackage.contains("tapmind", ignoreCase = true) &&
                !currentPackage.contains("example", ignoreCase = true)
            ) {
                result.add("$appShortName में दूसरे तरीके से '$shortGoal' पूरा करो")
            } else {
                result.add("दूसरे तरीके से '$shortGoal' पूरा करो")
            }
        } else {
            result.add("पिछला टास्क वहीं से जारी रखो")
            result.add("स्क्रीन स्क्रॉल करके अगला ऑप्शन चुनें")
            result.add("होम स्क्रीन पर जाकर नया टास्क शुरू करो")
        }

        return result.take(3)
    }

    fun isExplicitSelfCloseTapMindCommand(rawText: String): Boolean {
        val cleaned = rawText
            .lowercase()
            .replace(Regex("[,!?.।;:\"'()]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isBlank()) return false

        val selfAddressTokens = listOf(
            "tapmind",
            "tap mind",
            "टैपमाइंड",
            "टैप माइंड",
            "hey mind",
            "हे माइंड",
            "assistant",
            "असिस्टेंट",
            "yourself",
            "khud ko",
            "khudko",
            "khud",
            "खुद को",
            "खुद",
            "apne aap",
            "अपने आप",
            "ai",
            "एआई",
            "mind",
            "माइंड"
        )
        val hasSelfAddress = selfAddressTokens.any { token ->
            if (token.all { it.isLetter() && it.code < 128 }) {
                Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(cleaned)
            } else {
                cleaned.contains(token)
            }
        }
        if (!hasSelfAddress) return false

        val closeActionTokens = listOf(
            "close",
            "band",
            "बंद",
            "shut down",
            "shutdown",
            "turn off",
            "power off",
            "exit",
            "kill",
            "off karo",
            "off ho",
            "बंद हो",
            "खत्म करो",
            "हटा दो",
            "band kar",
            "band ho"
        )
        val hasCloseVerb = closeActionTokens.any { token ->
            if (token.all { it.isLetter() && it.code < 128 }) {
                Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(cleaned)
            } else {
                cleaned.contains(token)
            }
        }
        if (!hasCloseVerb) return false

        val externalTargetTokens = listOf(
            "ad", "ads", "एड", "एड्स", "ऐड", "ऐड्स",
            "popup", "pop up", "पॉपअप",
            "chrome", "क्रोम", "youtube", "यूट्यूब", "whatsapp", "व्हाट्सऐप",
            "instagram", "इंस्टाग्राम", "facebook", "फेसबुक", "settings", "सेटिंग्स",
            "alarm", "अलार्म", "wifi", "wi-fi", "वाई-फाई", "bluetooth", "ब्लूटूथ",
            "video", "वीडियो", "song", "गाना", "music", "म्यूजिक",
            "tab", "टैब", "window", "विंडो", "notification", "नोटिफिकेशन",
            "flashlight", "torch", "टॉर्च", "hotspot", "हॉटस्पॉट", "data", "डेटा"
        )
        val targetsExternalScreenThing = externalTargetTokens.any { token ->
            if (token.all { it.isLetter() && it.code < 128 }) {
                Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(cleaned)
            } else {
                cleaned.contains(token)
            }
        }
        return !targetsExternalScreenThing
    }

    internal fun extractJsonString(raw: String): String {
        val trimmed = raw.trim()
        val firstBrace = trimmed.indexOf('{')
        val lastBrace = trimmed.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return trimmed.substring(firstBrace, lastBrace + 1)
        }
        return trimmed
    }

    internal fun extractJsonObject(raw: String): JSONObject {
        return JSONObject(extractJsonString(raw))
    }
}
