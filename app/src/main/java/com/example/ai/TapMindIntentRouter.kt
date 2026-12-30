package com.example.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

enum class AutoRouteTarget {
    TASK,
    NORMAL
}

data class IntentRouteDecision(
    val target: AutoRouteTarget,
    val reason: String,
    val modelUsed: String = "Groq ⚡"
)

/**
 * 100% AI-powered dynamic intent router running over Groq API using the user's selected model.
 */
object TapMindIntentRouter {
    private const val TAG = "TapMindIntentRouter"

    private val routerSystemPrompt = """
You are the real-time Intent Classifier for TapMind, a dual-mode Android AI Assistant.
Your ONLY job is to understand the user's genuine intent (in Hindi, Hinglish, English, or any language) and classify whether the message requires:

1. "TASK" — The user wants the AI to physically operate, control, or automate their Android smartphone screen/apps:
   - Opening apps, navigating inside apps, tapping/scrolling/typing on screen
   - Sending messages/emails/WhatsApp/SMS, placing calls, posting on social media
   - Playing media/videos/music inside phone apps (YouTube, Spotify, etc.)
   - Ordering food/products, booking cabs/tickets, filling forms, changing phone/system settings
   - Searching or performing actions inside specific installed apps or websites on the phone

2. "NORMAL" — The user wants a direct AI conversation, answer, information, or voice companion response WITHOUT controlling phone UI:
   - Asking general knowledge, live news, weather, cricket scores, prices, facts (answered via Live Google Search)
   - Studying, explanations, math, coding, writing, summaries, brainstorming, advice, motivation
   - Casual conversation, greetings, jokes, personal chat, or saving/recalling personal memories
   - Translating sentences, checking time/date/battery, or setting simple study timers/reminders

Respond ONLY with a single raw JSON object (no markdown fences, no extra text):
{"route":"TASK","reason":"<brief 4-8 word reason>"}
OR
{"route":"NORMAL","reason":"<brief 4-8 word reason>"}
    """.trimIndent()

    private val lenientJson = Json { ignoreUnknownKeys = true }

    suspend fun classifyIntent(
        userMessage: String,
        recentContext: String = ""
    ): IntentRouteDecision = withContext(Dispatchers.IO) {
        val cleanInput = userMessage.trim()
        if (cleanInput.isBlank()) {
            return@withContext IntentRouteDecision(
                target = AutoRouteTarget.NORMAL,
                reason = "Empty prompt defaulted to Normal AI",
                modelUsed = "Fallback"
            )
        }

        val prompt = buildString {
            if (recentContext.isNotBlank()) {
                appendLine("RECENT CONTEXT (for disambiguation only):")
                appendLine(recentContext.take(400))
                appendLine()
            }
            append("USER MESSAGE TO ROUTE: ")
            append(cleanInput)
        }

        if (TapMindDirectAiFallback.hasUserDirectApiKey()) {
            try {
                val (rawText, usedModel) = withTimeout(10_000L) {
                    TapMindDirectAiFallback.generateTextWithUserKey(
                        systemPrompt = routerSystemPrompt,
                        userPrompt = prompt,
                        enableGoogleSearch = false,
                        temperature = 0.0
                    )
                }
                if (rawText.isNotBlank()) {
                    val parsed = parseIntentRouteJson(rawText)
                    Log.i(TAG, "AI Routed '${cleanInput.take(50)}' -> ${parsed.target} (${parsed.reason}) via $usedModel")
                    return@withContext parsed.copy(modelUsed = usedModel)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Groq intent router warning: ${t.message}")
            }
        }

        IntentRouteDecision(
            target = AutoRouteTarget.NORMAL,
            reason = "Router defaulted to Normal Mode",
            modelUsed = AiProviderConfigStore.resolveEndpoint().selectedModel
        )
    }

    /**
     * Pure JVM-testable JSON parser for the AI classifier's response (uses kotlinx.serialization, zero org.json).
     */
    fun parseIntentRouteJson(rawResponse: String): IntentRouteDecision {
        val cleaned = rawResponse
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()

        val jsonStart = cleaned.indexOf('{')
        val jsonEnd = cleaned.lastIndexOf('}')
        if (jsonStart >= 0 && jsonEnd > jsonStart) {
            val jsonSlice = cleaned.substring(jsonStart, jsonEnd + 1)
            val parsedObj = runCatching {
                lenientJson.parseToJsonElement(jsonSlice) as? JsonObject
            }.getOrNull()

            if (parsedObj != null) {
                val routeRaw = parsedObj["route"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().uppercase()
                val reason = parsedObj["reason"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    .ifBlank { "AI semantic intent classification" }
                val target = when (routeRaw) {
                    "TASK", "AUTOMATION", "TASK_MODE" -> AutoRouteTarget.TASK
                    "NORMAL", "CHAT", "NORMAL_MODE" -> AutoRouteTarget.NORMAL
                    else -> AutoRouteTarget.NORMAL
                }
                return IntentRouteDecision(target = target, reason = reason)
            }
        }

        val upper = cleaned.uppercase()
        return if (upper == "TASK" || upper.startsWith("TASK ")) {
            IntentRouteDecision(target = AutoRouteTarget.TASK, reason = "Direct AI route token")
        } else {
            IntentRouteDecision(target = AutoRouteTarget.NORMAL, reason = "Direct AI route token")
        }
    }
}
