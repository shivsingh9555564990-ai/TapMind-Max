package com.example.ai

enum class UserAgentControlIntent {
    NONE,
    PAUSE_AGENT,
    CLOSE_AGENT
}

enum class UserVoiceReplyIntent {
    APPROVE,
    DECLINE_STEP,
    PAUSE_AGENT,
    CLOSE_AGENT,
    NEW_TASK_OR_INSTRUCTION
}

data class VoiceReplyAiEvaluation(
    val intent: UserVoiceReplyIntent,
    val spokenHindiResponse: String = "",
    val extractedCommand: String = ""
)

data class UpfrontInputFieldSpec(
    val key: String,
    val labelHindi: String,
    val placeholder: String = "",
    val currentValue: String = "",
    val fieldType: String = "TEXT" // "TEXT" or "DOCUMENT" (photo/PDF/ID/resume)
) {
    val isDocument: Boolean
        get() = fieldType.equals("DOCUMENT", ignoreCase = true) ||
            fieldType.equals("IMAGE", ignoreCase = true) ||
            fieldType.equals("PDF", ignoreCase = true) ||
            fieldType.equals("FILE", ignoreCase = true)
}

data class AgentPlanResult(
    val goalSummary: String,
    val firstSingleStep: String,
    val steps: List<String>,
    val initialActionHint: String?,
    val modelUsed: String,
    val spokenHindiIntro: String = "",
    val continuesFromPreviousState: Boolean = false,
    val cleanSearchKeywords: String = "",
    val expectedEndScreen: String = "",
    val milestones: List<String> = emptyList(),
    val isConversationalChatOnly: Boolean = false,
    val chatReplyText: String = "",
    val requestDeepAppInfo: List<String> = emptyList(),
    val requiredUserInputsUpfront: List<UpfrontInputFieldSpec> = emptyList(),
    val needsPreTaskPermission: Boolean = false,
    val preTaskPermissionQuestionHindi: String = "",
    val preTaskInfoToFetchFromPhone: String = "",
    val agentControlIntent: UserAgentControlIntent = UserAgentControlIntent.NONE,
    val initialActions: List<ChainedSubAction> = emptyList()
)

data class AlternativeSourceProposal(
    val shortButtonLabel: String,
    val spokenHindiProposal: String,
    val description: String,
    val fallbackUrl: String,
    val preferChrome: Boolean = true,
    val preferYouTube: Boolean = false
)

data class ErrorSolutionProposal(
    val errorSummary: String,
    val solutionSummary: String,
    val shortAcceptLabel: String,
    val spokenHindiErrorAndAsk: String,
    val fixActionType: AgentActionType,
    val fixElementId: Int? = null,
    val fixUrl: String? = null,
    val preferChrome: Boolean = true
)

enum class AgentActionType {
    OPEN_APP,
    OPEN_ACTIVITY,
    OPEN_URL,
    DIAL_NUMBER,
    SEND_SMS,
    SHARE_TEXT,
    CLICK,
    LONG_CLICK,
    TYPE,
    SCROLL,
    SWIPE,
    TAP_XY,
    KEY_PRESS,
    CLIPBOARD_SET,
    CLIPBOARD_GET,
    MEDIA_CONTROL,
    SYSTEM_SETTINGS,
    DEVICE_UTILITY,
    PEEK_NOTIFICATIONS,
    INSPECT_APP,
    BACK,
    HOME,
    WAIT,
    PROPOSE_ERROR_SOLUTION,
    ASK_RISKY_STEP_PERMISSION,
    ASK_USER,
    PAUSE_FOR_USER,
    HIGHLIGHT_SCREEN,
    DONE
}

data class ChainedSubAction(
    val action: AgentActionType,
    val elementId: Int? = null,
    val targetLabel: String? = null,
    val targetViewIdName: String? = null,
    val expectedScreenMarker: String? = null,
    val subAgentName: String = "",
    val spokenHindiNote: String = "",
    val text: String? = null,
    val phoneNumber: String? = null,
    val appNameOrPackage: String? = null,
    val activityName: String? = null,
    val intentAction: String? = null,
    val url: String? = null,
    val direction: String? = null,
    val scrollSteps: Int = 1,
    val scrollPixels: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    val durationMs: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val highlightShape: String? = null,
    val spotlight: Boolean = false,
    val pressEnter: Boolean = true,
    val waitAfterMs: Long = 450L,
    val waitSeconds: Int? = null,
    val waitUntilText: String? = null
)

data class AgentActionDecision(
    val screenAnalysis: String = "",
    val createdSingleStep: String = "",
    val isGoalComplete: Boolean = false,
    val completedMilestoneIndex: Int? = null,
    val updatedRemainingSteps: List<String>? = null,
    val addMilestones: List<String> = emptyList(),
    val removeMilestoneIndices: List<Int> = emptyList(),
    val planChangeReason: String = "",
    val lastStepVerified: Boolean? = null,
    val verificationNote: String = "",
    val verificationEvidence: String = "",
    val thought: String,
    val spokenHindi: String = "",
    val shouldListenForReply: Boolean = false,
    val action: AgentActionType,
    val elementId: Int? = null,
    val targetLabel: String? = null,
    val targetViewIdName: String? = null,
    val text: String? = null,
    val phoneNumber: String? = null,
    val appNameOrPackage: String? = null,
    val activityName: String? = null,
    val intentAction: String? = null,
    val url: String? = null,
    val direction: String? = null, // "DOWN", "UP", "LEFT", "RIGHT"
    val scrollSteps: Int = 1,
    val scrollPixels: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    val durationMs: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val highlightShape: String? = null,
    val spotlight: Boolean = false,
    val pressEnter: Boolean = true,
    val waitSeconds: Int? = null,
    val waitUntilText: String? = null,
    val successCriteria: String? = null,
    val chainedActions: List<ChainedSubAction> = emptyList(),
    val requestDeepAppInfo: List<String> = emptyList(),
    val extractedMemoryNote: String? = null,
    val pauseReasonHindi: String? = null,
    val detectedError: String? = null,
    val canSolveError: Boolean = true,
    val proposedSolution: String? = null,
    val riskyStepWarning: String? = null,
    val alternativeUrlIfStuck: String? = null,
    val suggestedNextTasks: List<String> = emptyList(),
    val modelUsed: String = ""
) {
    fun toActionBadge(): String {
        val batchSuffix = if (chainedActions.size > 1) " (CHAIN x${chainedActions.size})" else ""
        return when (action) {
            AgentActionType.OPEN_APP -> "OPEN APP • ${appNameOrPackage ?: ""}$batchSuffix".trim()
            AgentActionType.OPEN_ACTIVITY -> "TELEPORT • ${activityName?.substringAfterLast('.') ?: appNameOrPackage ?: ""}$batchSuffix".trim()
            AgentActionType.OPEN_URL -> "OPEN URL / SEARCH$batchSuffix"
            AgentActionType.DIAL_NUMBER -> "CALL / DIAL • ${phoneNumber ?: text ?: ""}$batchSuffix".trim()
            AgentActionType.SEND_SMS -> "SEND SMS • ${phoneNumber ?: ""}$batchSuffix".trim()
            AgentActionType.SHARE_TEXT -> "SHARE TEXT$batchSuffix"
            AgentActionType.CLICK -> (if (elementId != null) "CLICK #$elementId" else "CLICK") + batchSuffix
            AgentActionType.LONG_CLICK -> (if (elementId != null) "HOLD #$elementId" else "LONG CLICK") + batchSuffix
            AgentActionType.TYPE -> (if (elementId != null) "TYPE #$elementId" else "TYPE TEXT") + batchSuffix
            AgentActionType.SCROLL -> {
                val pxInfo = if (scrollPixels != null) " (${scrollPixels}px)" else if (scrollSteps > 1) " x$scrollSteps" else ""
                "SCROLL ${direction ?: "DOWN"}$pxInfo$batchSuffix"
            }
            AgentActionType.SWIPE -> "SWIPE (${x ?: 0},${y ?: 0})→(${x2 ?: 0},${y2 ?: 0})$batchSuffix"
            AgentActionType.TAP_XY -> "TAP (${x ?: 0}, ${y ?: 0})$batchSuffix"
            AgentActionType.KEY_PRESS -> "KEY • ${(text ?: intentAction ?: "ENTER").uppercase()}$batchSuffix"
            AgentActionType.CLIPBOARD_SET -> "CLIPBOARD COPY$batchSuffix"
            AgentActionType.CLIPBOARD_GET -> "CLIPBOARD READ$batchSuffix"
            AgentActionType.MEDIA_CONTROL -> "MEDIA • ${(text ?: intentAction ?: "PLAY_PAUSE").uppercase()}$batchSuffix"
            AgentActionType.SYSTEM_SETTINGS -> "SETTINGS • ${(text ?: appNameOrPackage ?: "MAIN").uppercase()}$batchSuffix"
            AgentActionType.DEVICE_UTILITY -> "UTILITY • ${(intentAction ?: text ?: "CHECK").uppercase()}$batchSuffix"
            AgentActionType.PEEK_NOTIFICATIONS -> "FETCH OTP / NOTIFICATIONS 🔔"
            AgentActionType.INSPECT_APP -> "DEEP APP X-RAY 🔍"
            AgentActionType.BACK -> "NAV BACK"
            AgentActionType.HOME -> "GO HOME"
            AgentActionType.WAIT -> {
                val secs = waitSeconds ?: 0
                if (secs > 0) "SMART WAIT ${secs}s ⏳" else "WAIT UI"
            }
            AgentActionType.PROPOSE_ERROR_SOLUTION -> "ERROR FIX? 🛠️"
            AgentActionType.ASK_RISKY_STEP_PERMISSION -> "PERMISSION? ⚠️"
            AgentActionType.ASK_USER -> "VOICE QUESTION 🎙️"
            AgentActionType.PAUSE_FOR_USER -> "PAUSED BY AI ⏸️"
            AgentActionType.HIGHLIGHT_SCREEN -> {
                val lbl = (targetLabel ?: text ?: elementId?.let { "#$it" } ?: "").trim().take(18)
                if (lbl.isNotBlank()) "MARK SCREEN • $lbl$batchSuffix" else "MARK SCREEN 🎯$batchSuffix"
            }
            AgentActionType.DONE -> "COMPLETED ✓"
        }
    }
}
