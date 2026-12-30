package com.example.band

import com.example.ai.AgentActionType

/**
 * 0ms Instant Single-Click Button Router (Double/Triple tap delays removed completely):
 * Every non-bounced press invokes [onSingleTap] immediately on the spot.
 * [bounceDebounceMs] suppresses only sub-110ms electrical switch bounce.
 */
class BandButtonTapRouter(
    @Suppress("UNUSED_PARAMETER") private val tapWindowMs: Long = 0L,
    private val bounceDebounceMs: Long = 110L,
    @Suppress("UNUSED_PARAMETER") private val scheduleFlush: (delayMs: Long, action: () -> Unit) -> Unit = { _, _ -> },
    private val cancelPendingFlush: () -> Unit = {},
    private val onSingleTap: () -> Unit,
    @Suppress("UNUSED_PARAMETER") private val onDoubleTap: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") private val onTripleTap: () -> Unit = {}
) {
    @Volatile
    private var lastAcceptedTapMs: Long = 0L

    @Synchronized
    fun registerTap(nowMs: Long = System.currentTimeMillis()): Int {
        if (lastAcceptedTapMs > 0L && (nowMs - lastAcceptedTapMs) in 0 until bounceDebounceMs) {
            return 0
        }
        lastAcceptedTapMs = nowMs
        cancelPendingFlush()
        onSingleTap()
        return 1
    }

    @Synchronized
    fun reset() {
        lastAcceptedTapMs = 0L
        cancelPendingFlush()
    }
}

/**
 * Dynamically builds concise Hindi spoken updates from REAL verified tool executions and
 * real screen diffs (installed app label, real typed search query, real clicked button label).
 * Zero hardcoded app names and zero fixed step-count limits.
 */
object DynamicTaskStepVoiceBuilder {

    private const val MAX_LABEL_CHARS = 38
    private val noiseOnlyRegex = Regex("^[\\s\\p{Punct}\\d_]+$")
    private val trailingSymbolsRegex = Regex("[*_`~#\\[\\]<>|]+")

    private fun cleanShortLabel(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val cleaned = raw
            .replace(trailingSymbolsRegex, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.length < 2 || noiseOnlyRegex.matches(cleaned)) return ""
        return if (cleaned.length > MAX_LABEL_CHARS) {
            cleaned.take(MAX_LABEL_CHARS).substringBeforeLast(' ').ifBlank { cleaned.take(MAX_LABEL_CHARS) }
        } else {
            cleaned
        }
    }

    fun buildStartAnnouncement(rawGoal: String): String {
        val goal = cleanShortLabel(rawGoal)
        return if (goal.isNotBlank()) {
            "काम शुरू कर रहा हूँ, $goal।"
        } else {
            "काम शुरू कर रहा हूँ।"
        }
    }

    /**
     * Generates a short Hindi update for EVERY meaningful verified action using live device/UI facts.
     * Skips only empty waits, unchanged scrolls, and identical back-to-back repeats.
     */
    fun buildVerifiedStepAnnouncement(
        action: AgentActionType,
        afterAppDisplayLabel: String?,
        beforePackage: String?,
        afterPackage: String?,
        targetElementLabel: String?,
        typedText: String?,
        isSearchSubmit: Boolean,
        newlyAppearedLabels: List<String> = emptyList(),
        lastSpokenStepLine: String? = null
    ): String? {
        val pkgChanged = !afterPackage.isNullOrBlank() &&
            !beforePackage.isNullOrBlank() &&
            afterPackage != beforePackage
        val cleanApp = cleanShortLabel(afterAppDisplayLabel)
        val cleanTarget = cleanShortLabel(targetElementLabel)
        val cleanTyped = cleanShortLabel(typedText)

        val candidate: String? = when (action) {
            AgentActionType.OPEN_APP,
            AgentActionType.OPEN_ACTIVITY,
            AgentActionType.OPEN_URL -> {
                when {
                    cleanApp.isNotBlank() -> "$cleanApp खुल चुका है।"
                    cleanTarget.isNotBlank() -> "$cleanTarget खुल चुका है।"
                    else -> "नया ऐप खुल चुका है।"
                }
            }
            AgentActionType.TYPE -> {
                when {
                    cleanTyped.isNotBlank() && isSearchSubmit -> "$cleanTyped सर्च हो रहा है।"
                    cleanTyped.isNotBlank() -> "$cleanTyped टाइप कर दिया है।"
                    else -> "टेक्स्ट दर्ज कर दिया है।"
                }
            }
            AgentActionType.CLICK,
            AgentActionType.TAP_XY,
            AgentActionType.LONG_CLICK -> {
                when {
                    pkgChanged && cleanApp.isNotBlank() -> "$cleanApp खुल चुका है।"
                    cleanTarget.isNotBlank() -> "$cleanTarget पर क्लिक किया।"
                    newlyAppearedLabels.isNotEmpty() -> {
                        val firstNew = cleanShortLabel(newlyAppearedLabels.firstOrNull())
                        if (firstNew.isNotBlank()) "$firstNew खुल गया है।" else null
                    }
                    else -> null
                }
            }
            AgentActionType.DIAL_NUMBER -> "कॉल स्क्रीन खोल दी है।"
            AgentActionType.SEND_SMS -> "मैसेज स्क्रीन खोल दी है।"
            AgentActionType.SHARE_TEXT -> "शेयर स्क्रीन खोल दी है।"
            AgentActionType.MEDIA_CONTROL -> "मीडिया कंट्रोल लागू किया।"
            AgentActionType.CLIPBOARD_SET -> "क्लिपबोर्ड में कॉपी कर दिया।"
            AgentActionType.CLIPBOARD_GET,
            AgentActionType.PEEK_NOTIFICATIONS,
            AgentActionType.INSPECT_APP,
            AgentActionType.DEVICE_UTILITY -> if (pkgChanged && cleanApp.isNotBlank()) "$cleanApp खुल चुका है।" else null
            AgentActionType.KEY_PRESS -> if (cleanTarget.isNotBlank()) "$cleanTarget दबाया।" else null
            AgentActionType.SCROLL,
            AgentActionType.SWIPE -> {
                if (pkgChanged && cleanApp.isNotBlank()) "$cleanApp खुल चुका है।" else null
            }
            AgentActionType.BACK -> {
                if (pkgChanged && cleanApp.isNotBlank()) "$cleanApp पर वापस आ गए।" else "पीछे आ गए।"
            }
            AgentActionType.HOME -> "होम स्क्रीन पर आ गए।"
            AgentActionType.SYSTEM_SETTINGS -> "सेटिंग खोल दी है।"
            AgentActionType.HIGHLIGHT_SCREEN -> if (cleanTarget.isNotBlank()) "स्क्रीन पर $cleanTarget दिखाया।" else "स्क्रीन पर हाइलाइट किया।"
            AgentActionType.WAIT,
            AgentActionType.DONE,
            AgentActionType.PAUSE_FOR_USER,
            AgentActionType.ASK_USER,
            AgentActionType.PROPOSE_ERROR_SOLUTION,
            AgentActionType.ASK_RISKY_STEP_PERMISSION -> null
        }

        val normalizedCandidate = candidate?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (!lastSpokenStepLine.isNullOrBlank() &&
            normalizedCandidate.equals(lastSpokenStepLine.trim(), ignoreCase = true)
        ) {
            return null
        }
        return normalizedCandidate
    }

    fun buildFinalDoneAnnouncement(
        rawGoal: String,
        verificationEvidence: String,
        fallbackHindi: String
    ): String {
        val cleanGoal = cleanShortLabel(rawGoal)
        val cleanFallback = cleanShortLabel(fallbackHindi)
        val cleanEvidence = cleanShortLabel(verificationEvidence)
        return when {
            cleanFallback.isNotBlank() && !cleanFallback.equals("Task Complete", ignoreCase = true) -> {
                "$cleanFallback आप देख सकते हैं।"
            }
            cleanGoal.isNotBlank() -> {
                "$cleanGoal पूरा हो चुका है, आप देख सकते हैं।"
            }
            cleanEvidence.isNotBlank() -> {
                "$cleanEvidence पूरा हो गया है, आप देख सकते हैं।"
            }
            else -> "काम पूरा हो चुका है, आप देख सकते हैं।"
        }
    }
}
