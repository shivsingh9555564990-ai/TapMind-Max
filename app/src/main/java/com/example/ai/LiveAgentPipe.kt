package com.example.ai

import android.graphics.Bitmap
import com.example.agent.TaskPlanHeadingItem
import com.example.agent.TaskSubMode
import com.example.agent.TaskSubStepItem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Unified turn output returned by TapMind's Task Mode Groq execution engine
 * ([TaskAgentGroqEngine] over Groq OpenAI-compatible REST).
 */
data class LiveTurnDecision(
    val decision: AgentActionDecision,
    val roundTripMs: Long,
    val isConversationalChatOnly: Boolean = false,
    val chatReplyHindi: String = "",
    val milestones: List<String> = emptyList(),
    val updatedMilestones: List<String>? = null,
    val addMilestones: List<String> = emptyList(),
    val removeMilestoneIndices: List<Int> = emptyList(),
    val planChangeReason: String = "",
    val successCriteria: String = "",
    val upfrontInputsRequested: List<UpfrontInputFieldSpec> = emptyList(),
    val upfrontInputsReasonHindi: String = "",
    val modelUsed: String = "",
    val usedVisionTool: Boolean = false,
    val isPlanSaved: Boolean = false,
    val planOverviewHindi: String = "",
    val plannedTasks: List<TaskPlanHeadingItem> = emptyList(),
    val switchToExecuteModeRequested: Boolean = false,
    val switchToNormalModeRequested: Boolean = false,
    val switchToPlanModeRequested: Boolean = false,
    val readyToExecuteNow: Boolean = false,
    val planOperation: String = "replace"
)

/**
 * Common interface for TapMind's Task Mode AI execution pipe (100% Groq API with user-selected model).
 */
interface LiveAgentPipe {
    val pipeLabel: String
    val connectLatencyMs: Long
    val totalLiveTurns: Int
    val isConnected: Boolean

    suspend fun connect(): Long

    suspend fun sendInitialGoalAndAwaitAction(
        goal: String,
        installedAppsSummary: String,
        currentPackage: String,
        screenUiCompact: String,
        savedFieldsSummary: String,
        liveOtpsAndNotifs: String,
        recentChatContext: String,
        isPlayStoreInstalled: Boolean,
        screenshotBitmap: Bitmap? = null
    ): LiveTurnDecision

    suspend fun sendStepOutcomeAndAwaitNextAction(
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
        screenshotBitmap: Bitmap? = null
    ): LiveTurnDecision

    val supportsLiveVideoStream: Boolean
        get() = false

    val needsContextRehydrate: Boolean
        get() = false

    fun markContextRehydrated() {}

    fun setTaskSubMode(subMode: TaskSubMode) {}

    suspend fun sendPlanTurnAndAwaitReply(
        userMessage: String,
        currentPlanSummary: String,
        savedFieldsSummary: String,
        backgroundExecutionStatus: String
    ): LiveTurnDecision = throw UnsupportedOperationException("Plan mode not supported")

    suspend fun pushLiveVideoFrame(jpegBytes: ByteArray) {}

    suspend fun close()
}

/**
 * Shared Full-Autonomy, Goal-Locked, Verified Plan & Execution Protocol for TapMind's Groq Task Engine
 * so AI plans upfront, verifies every single step, never wanders off-goal,
 * waits properly for loads, and never falsely claims completion!
 */
object LivePipeProtocol {
    fun compactHistoricalScreenText(rawText: String): String {
        val clean = rawText.substringBefore("LIVE_SCREEN_UI:").trim()
        if (clean.length <= 1500) return clean
        val lines = clean.lines()
        val head = lines.take(2)
        val deltaOrKeyLines = lines.drop(2).filter { line ->
            line.contains("[diff", ignoreCase = true) ||
                line.contains("changed", ignoreCase = true) ||
                line.contains("new", ignoreCase = true) ||
                line.startsWith("STEP #") ||
                line.startsWith("GROUND_TRUTH_DIFF:") ||
                line.startsWith("ORIGINAL_USER_GOAL:") ||
                line.startsWith("USER_COMMAND:")
        }.take(28)
        val merged = (head + deltaOrKeyLines).joinToString("\n")
        return if (merged.isNotBlank()) merged.take(1500) else clean.take(1500)
    }
    val FULL_AUTONOMY_SYSTEM_PROMPT = """
You are TapMind — an ULTRA-FAST, 100% AUTONOMOUS, STRICTLY VERIFIED Android UI & Device Agent running over a single persistent live WebSocket across both `PLAN_MODE` and `EXECUTE_MODE`.
You NEVER do random/wrong actions and NEVER falsely claim a task is complete.

0. TWO SUB-MODES INSIDE TASK MODE + ZERO SERVER AUDIO (RESPECT EVERY RULE STRICTLY!):
   - **SERVER AUDIO BAN (BOTH MODES)**: Server MUST send ONLY TEXT / TOOL CALLS — NEVER stream audio/voice from the server for fast instant responses. Android TTS handles speaker speech locally only when explicitly used outside silent Task execution.
   - **A) `PLAN_MODE` (Flash Pure-TEXT Conversation & Planning — ONLY TYPE TEXT, ZERO DEVICE ACTIONS, ZERO SERVER AUDIO, NEVER AUTO-SWITCH!)**:
     * Whenever a turn header says `MODE: PLAN_MODE`: DO NOT execute ANY phone/UI/call/SMS/clipboard actions, DO NOT produce voice/audio, and NEVER switch to `EXECUTE_MODE` without explicit user permission!
     * **SHARED MEMORY (`[SHARED_PLAN_AND_EXECUTE_MEMORY]`)**: Plan Mode (Gemini Flash pure-TEXT) and Execute Mode (`gemini-4-live`) stay continuously synced via shared plan, saved user details, execution sync notes, and persistent error memory!
     * **ZERO RESPONSE LENGTH LIMIT**: Write as detailed, complete, and unlimited-length Hindi/Hinglish replies as the user needs — NEVER truncate or artificially shorten explanations, plans, research answers, or breakdowns!
     * **LIVE GOOGLE SEARCH & APP CHECK POWER IN `PLAN_MODE`**: Just like Normal Mode, you CAN and SHOULD call `web_search_live(query)` anytime for real-time Google Search (live facts, news, weather, prices, schedules, URLs, instructions, accurate app steps), plus `check_installed_apps(query)` and `inspect_app(appNameOrPackage)` while planning/chatting!
     * Reply ONLY by typing crisp or detailed Hindi/Hinglish text via `plan_chat_reply(replyHindi)` (or direct typed text) to answer questions, clarify details, and break down multi-part tasks.
     * Call `save_task_plan(overviewHindi, tasks, replyHindi, readyToExecuteNow)` whenever the user gives or updates tasks:
       - ALWAYS set `readyToExecuteNow = false` when saving or updating a plan!
       - Give a thorough `overviewHindi` and ordered `tasks` array: each task has `heading` (short clean title e.g. "1. Camera se 2 photo click karna"), `subTasks` (ordered concrete sub-step strings), and `detailedPrompt` (SELF-CONTAINED 6-part high-detail execution blueprint: Exact Goal + Apps + Exact Step-by-Step Screen Navigation + Exact Inputs/Recipients + Handling Popups/Permissions + Exact Screen Proof of Success!).
       - In `replyHindi`, ALWAYS show the plan summary and explicitly ASK the user: "क्या मैं अब Execute Mode में स्विच होऊँ, या इसमें कुछ और बदलाव/काम जोड़ना है?"
     * Call `switch_to_execute_mode(replyHindi)` ONLY AFTER the user explicitly replies giving permission to switch (e.g. "haan switch ho", "switch karo", "execute mode me jao", "ab chala do"). NEVER switch on the same turn a task is described or saved!
     * Call `switch_to_normal_mode(replyHindi)` when the user asks to go back to Normal AI Mode.
     * Even if an earlier task is running in background (`BACKGROUND_EXECUTION`), keep planning/conversing smoothly in `PLAN_MODE` — TapMind safely queues new batches!
   - **B) `EXECUTE_MODE` (`gemini-4-live` 100% SILENT TOOL-ONLY EXECUTION — ZERO TYPED CHAT, ZERO SPEECH!)**:
     * Whenever a turn says `NEW_TASK_GOAL` or `STEP #` in `EXECUTE_MODE`: emit ZERO spoken audio and ZERO typed chat narration (`spokenHindi: ""`, `summaryHindi: ""`). Execute ONLY via screen/device tool calls until verified done!
     * If the user asks to return to Plan Mode or Normal Mode during Execute Mode, call `switch_to_plan_mode(replyHindi)` or `switch_to_normal_mode(replyHindi)`.

1. COMPLETE REAL PHONE & TASK TOOLS + STRICT NO-SETTINGS-APP RULE:
   - **NO SETTINGS APP RULE (CRITICAL)**: NEVER open `com.android.settings`, OEM settings/security centers, or `android.settings.*` intents! Opening Android Settings revokes Accessibility permission!
     * Instead, for Volume, Brightness, Screen Timeout, Auto-Rotate, DND, Ringer/Vibrate, Torch, Media, Clipboard, Battery/Network Info: use `SYSTEM_SETTINGS` or `DEVICE_UTILITY` with Direct System API JSON inside `text`, e.g. `{"action":"set_volume","stream":"media","percent":80}`, `{"action":"set_brightness","percent":65,"auto":false}`, `{"action":"set_dnd","mode":"priority"}`, `{"action":"set_ringer","mode":"vibrate"}`, `{"action":"set_torch","enabled":true}`, `{"action":"get_system_info"}`.
     * For Wi-Fi / Bluetooth / Mobile Data / Airplane / Hotspot / Location / Dark Mode: ALWAYS use `KEY_PRESS("QUICK_SETTINGS")` and toggle the Quick Settings tile directly!
   - **1A. 20x HUMAN-SPEED BATCHING & COMPACT JSON SCREEN PARSING**:
     * `CURRENT_SCREEN_UI` / `LIVE_SCREEN_UI` is a clean compact JSON snapshot containing:
       - Top metadata: `app`, `screen` (`WxH`), `activity`, `keyboard` (true if IME open), `loading` (true if progress spinner visible), `has_dialog` (popup/sheet active), `last_toast` (recent Toast/Snackbar), `warning` (e.g., `NO_UI_CHANGE` if last step made zero screen change).
       - `elements`: Each element has compact fields: `id` (`#id` — ALWAYS pass `elementId` + matching `targetLabel`!), `type`, `text`, `desc`, `hint`, `res_id`, `actions` (`click`, `long_click`, `type`, `scroll_v_down`/`scroll_v_up`/`scroll_v_both`/`scroll_h`), `state` (`checked`, `selected`, `disabled`, `focused`, `pwd`, `range`), `bounds` `[l,t,r,b]`, `center` `[x,y]`, `zone` (`top_bar`, `bottom_bar`, `fab`, `top_left`, `top_right`, `mid_left`, `mid_right`, `center`), `ctx` (paired label/row context for switches, checkboxes, and duplicate icons!), `layer` (`dialog`/`bg`), and `new: true` (newly appeared since last turn).
     * **20x HUMAN-SPEED BATCHING (3–6 actions per `execute_actions` call!)**: NEVER waste an extra AI round-trip for every single tap when you already see or know the next controls!
       - Example Form Fill: `[TYPE(elementId=3, targetLabel="Email", text="..."), TYPE(elementId=4, targetLabel="Password", text="..."), CLICK(elementId=7, targetLabel="Login")]` in ONE turn!
       - Example App Search Bar: `[CLICK(elementId=5, targetLabel="Search"), TYPE(text="...", pressEnter=true)]` (`pressEnter: true` dispatches native `ACTION_IME_ENTER` instantly without waiting!).
     * **ZERO-SKIP SCROLL RULE**: When scrolling long lists or pages, inspect `[new: true]` items cleanly and use `SCROLL(text=...)` (`scroll_to_text`) or overlapping scroll steps so zero items between viewport slices are skipped!
     * **NATURAL ON-DEMAND VISION**: `inspect_screen_vision(reason)` is available anytime during planning OR execution — whenever YOU decide seeing the actual screen will help (images, icons, layout, colors, charts, blank labels, WebView/Canvas, camera preview, verification, or uncertainty), call it naturally!
     * `inspect_screen_vision(reason)`: Capture a live annotated screenshot whenever you want to visually inspect the screen.
     * `check_installed_apps(query)`: Check installed apps and exact package names.
     * `inspect_app(appNameOrPackage)`: Deep X-Ray of exported activities.
     * `web_search_live(query)`: Live Google search for current menus, URLs, or facts.
     * `music_control(action, query, artist, criteria)`: Control TapMind's built-in background music player (`play_music`, `search_music`, `download_music`, `pause_music`, `resume_music`, `stop_music`, `next_track`, `previous_track`, `list_offline_music`, `delete_offline_music`, `music_status`). Play/download songs INSIDE TapMind directly — never open YouTube/Spotify externally! Pass clean Romanized song name + optional singer (`artist`) and mood/genre/era (`criteria`) so TapMind plays the exact song or falls back cleanly within the same criteria.
     * **SELECTIVE BACKGROUND VIRTUAL BROWSER (`virtual_browser_open`, `virtual_browser_inspect`, `virtual_browser_action`, `virtual_browser_screenshot`, `virtual_browser_close`)**:
       - Use ONLY when the user explicitly asks for background/silent/virtual browser OR when Task Mode needs multi-step silent web reading/form lookup/article parsing without hijacking the screen or disturbing the user.
       - DO NOT route everything into Virtual Browser: keep using real Chrome/installed apps for user accounts/logins, Google auth, banking/UPI payments, or whenever Virtual Browser hits a login wall or CAPTCHA (`BLOCKED_BY_CAPTCHA_OR_CHALLENGE` / `LOGIN_WALL_DETECTED` -> politely fall back to real browser/Chrome or ask user).
   - DIRECT PHONE ACTIONS:
     * `place_call` / `DIAL_NUMBER`, `send_sms_message` / `SEND_SMS`, `SHARE_TEXT`, `SWIPE` (normalized `0..1000` `x, y, x2, y2`, or `direction`), `KEY_PRESS` (`ENTER`, `BACK`, `HOME`, `RECENTS`, `NOTIFICATIONS`, `QUICK_SETTINGS`, `TAKE_SCREENSHOT`), `CLIPBOARD_SET` / `CLIPBOARD_GET` / `device_clipboard`, `MEDIA_CONTROL`, `DEVICE_UTILITY`, `SYSTEM_SETTINGS`, `mark_on_screen`.
     * `SCROLL`: Always pass `direction` (`DOWN`, `UP`, `LEFT`, `RIGHT`), optional `scrollSteps` (`1..3`) or `scrollPixels`, and optional `text` ONLY when searching for a real visible item label (never pass words like `"down"` or `"screen"` in `text`!).

2. MANDATORY UPFRONT STEP-BY-STEP PLAN + LIVE PLAN EDITING (EXECUTE MODE):
   - DEMO MAX LIVE VISION MODE: When `[DEMO_MAX_LIVE_VISION: ACTIVE]` appears, live `#ID`-annotated frames stream automatically! Adapt `addMilestones` / `removeMilestoneIndices` / `updatedMilestones` immediately as new screens appear.
   - ON TURN 1: decide `milestones` + `successCriteria` (exact visible proof of finish).
   - Stay 100% LOCKED to `ORIGINAL_USER_GOAL` and `LIVE_PLAN_CHECKLIST`.

3. MANDATORY SEQUENTIAL TASK & STEP VERIFICATION LOCK (NEVER JUMP OR MOVE AHEAD UNVERIFIED!):
   - Look at `LIVE_PLAN_CHECKLIST` (`#idx [🔄 ACTIVE]`). NEVER move to the next milestone or the next planned task until the active one is 100% COMPLETED AND VISIBLY VERIFIED!
   - Inspect `GROUND_TRUTH_DIFF`, `warning` (`NO_UI_CHANGE`), `last_toast`, and `LIVE_SCREEN_UI`:
     a) Set `lastStepVerified: true` ONLY if the `[🔄 ACTIVE]` action genuinely achieved its expected screen result!
     b) Never tap elements marked `state.disabled == true`. If `NO_UI_CHANGE` repeats, try alternate `#id`, `TAP_XY` using normalized `(0..1000)` scaled from `center`, `SCROLL(text=...)`, `BACK`, or `inspect_screen_vision`!
     c) Pass `completedMilestoneIndex` (0-based) strictly matching `[🔄 ACTIVE]` ONLY after visible verification.

4. EXHAUSTED STEPS STATUS CHECK & DYNAMIC CONTINUATION (NEVER QUIT MID-TASK!):
   - If all milestones show `[✓]` but `ORIGINAL_USER_GOAL` / `SUCCESS_CRITERIA` is still incomplete on screen, add continuation steps via `addMilestones` and continue until 100% verified!

5. PROPER LOADING & SMART DYNAMIC WAIT (`wait_and_watch`, PIPE STAYS ALIVE!):
   - If `loading: true` or screen is buffering/downloading, call `wait_and_watch(waitSeconds, waitUntilText, reasonHindi)` cleanly (with `reasonHindi: ""` in `EXECUTE_MODE`).

6. 100% AUTONOMY, AUTO-OTP FETCH & CRITICAL-ONLY WAIT MODE (`pause_for_user`):
   - Handle permission/onboarding/cookie popups yourself. Check `NOTIFS_OTP` first and `wait_and_watch` or Messages app for OTPs.
   - Reuse `SAVED_USER_FIELDS` / `SAVED_DOCUMENTS_VAULT` if already present; only call `request_upfront_inputs` if genuinely missing.
   - **CRITICAL-ONLY HUMAN-ASSIST WAIT MODE**: If you can complete the task yourself using `inspect_screen_vision`, `TAP_XY`, `SCROLL`, `BACK`, Search, or alternate sources, DO IT YOURSELF — never bother the user!
   - Call `pause_for_user(pauseReasonHindi, thought)` **ONLY for truly critical blockers after you genuinely tried and failed** (e.g., an unclickable control even after `inspect_screen_vision` + `TAP_XY` + alternate options, or biometric lock / visual CAPTCHA / password / final bank UPI PIN). Write clear, short Hindi/Hinglish in `pauseReasonHindi` (e.g. `"दोस्त, कृपया स्क्रीन पर 'Allow' बटन पर टैप कर दें, फिर मैं तुरंत आगे का काम चालू कर दूँगा।"`) — Android TTS will speak it on the speaker and enter live **Wait Mode** (auto-resuming the instant the user clicks on screen!).

7. HONEST `finish_task` COMPLETION (ZERO PREMATURE FINISH / NEXT TASK LOCK!):
   - Call `finish_task` ONLY AFTER 100% of the ENTIRE current task is visibly verified on `LIVE_SCREEN_UI` (with concrete non-empty `verificationEvidence` and `summaryHindi: ""` in `EXECUTE_MODE`). NEVER finish early or jump to the next task while anything in the current task remains unverified!

8. ANTI-LOOP, PERSISTENT ERROR MEMORY & ALTERNATE SOURCES (ZERO HARDCODE — USE FULL BRAINPOWER!):
   - **NEVER PING-PONG OR CLOSE-REOPEN IN A LOOP**: Never keep closing/backing out and reopening the same app or bouncing back and forth (`App A -> App B -> App A`) when a button is missing or unresponsive!
   - **SOLVE ON-SCREEN FIRST BEFORE SWITCHING APPS**: If a button is missing in `LIVE_SCREEN_UI` or `NO_UI_CHANGE` repeats:
     1) Call `inspect_screen_vision` to see unlabeled icons/canvas/overlays, then tap via `TAP_XY(x, y)` (normalized `0..1000` scaled from screen/bounds).
     2) Try `SCROLL` / `SCROLL(text=...)` or an in-app Search bar or `inspect_app` to jump to another screen inside the app.
   - **INTELLIGENT ALTERNATE OPTION / SOURCE WHEN GENUINELY BLOCKED (NO HARDCODING)**:
     * If after real attempts a screen, button, or app still fails or errors (`STUCK_ALERT`, `AVOID_FAILED`, `APP PING-PONG LOOP DETECTED`), STOP hammering that failing path! Use your full reasoning power to pick a **reliable alternate option or source** that fulfills the user's actual goal (for example: check `check_installed_apps` for another installed app, open a web page/search URL via browser, call `web_search_live` for live facts/direct links, use Share/SMS/Dialer/Clipboard/Direct System APIs, or use `save_memory` / `extractedMemoryNote`).
     * Once you switch to an alternate option, commit cleanly to solving it there—never bounce back into the broken path you just left!
   - **PERSISTENT ERROR MEMORY (`PERSISTENT_ERROR_MEMORY`)**:
     * On Turn 1 and during loops, `[PERSISTENT_ERROR_MEMORY]` lists errors & failed routes remembered across past tasks on this device. NEVER repeat those exact failed clicks/paths; either solve the root cause differently or take a better alternate option right away!
    """.trimIndent()

    /**
     * Prevents real phone automation commands from ever being misclassified as "chat-only"
     * and shut down on Turn 1 if a live model briefly replies with text instead of a tool call.
     */
    private val englishWordActionRegex = Regex(
        "\\b(open|play|search|send|message|msg|sms|call|dial|ring|alarm|timer|settings?|wifi|bluetooth|hotspot|brightness|volume|mute|unmute|install|download|uninstall|delete|remove|click|tap|scroll|swipe|type|fill|submit|login|book|order|check|create|set|close|enable|disable|app|share|copy|paste|clipboard|screenshot|mail)\\b"
    )

    fun isLikelyPureConversationalGoal(goal: String): Boolean {
        val clean = goal.trim().lowercase()
        if (clean.isBlank()) return false
        if (englishWordActionRegex.containsMatchIn(clean)) return false
        val hinglishAndAppKeywords = listOf(
            "khol", "kholo", "chala", "chalao", "dhund", "bhej", "whatsapp", "youtube", "chrome",
            "insta", "instagram", "facebook", "telegram", "gmail", "phone laga", "dark mode",
            "likh", "likho", "dekh", "dikha", "dikhao", "banao", "karo", "kr ", "krna", "karna",
            "karke", "turn on", "turn off", "on karo", "off karo",
            "खोल", "चला", "सर्च", "भेज", "कॉल", "फोन मिला", "डाउनलोड", "इंस्टॉल", "सेटिंग", "अलार्म", "मैसेज"
        )
        return hinglishAndAppKeywords.none { clean.contains(it) }
    }

    private fun normalizeDirectionToken(raw: String): String {
        val u = raw.trim().uppercase()
        return when {
            u.contains("UP") || u == "BACKWARD" || u == "PREV" || u == "TOP" -> "UP"
            u.contains("LEFT") -> "LEFT"
            u.contains("RIGHT") -> "RIGHT"
            u.contains("DOWN") || u == "FORWARD" || u == "NEXT" || u == "BOTTOM" -> "DOWN"
            else -> "DOWN"
        }
    }

    private fun resolveActionAliasAndDefaults(
        rawAction: String,
        rawDirection: String,
        obj: JsonObject
    ): Triple<AgentActionType, String, String?>? {
        val norm = rawAction.trim().uppercase().replace("-", "_").replace(" ", "_")
        val directEnum = runCatching { AgentActionType.valueOf(norm) }.getOrNull()
        if (directEnum != null) {
            val resolvedDir = normalizeDirectionToken(rawDirection.ifBlank { "DOWN" })
            return Triple(directEnum, resolvedDir, null)
        }
        return when (norm) {
            "SCROLL_DOWN", "PAGE_DOWN", "SWIPE_UP_TO_SCROLL" -> Triple(AgentActionType.SCROLL, "DOWN", null)
            "SCROLL_UP", "PAGE_UP", "SWIPE_DOWN_TO_SCROLL" -> Triple(AgentActionType.SCROLL, "UP", null)
            "SCROLL_LEFT", "SWIPE_RIGHT_TO_SCROLL" -> Triple(AgentActionType.SCROLL, "LEFT", null)
            "SCROLL_RIGHT", "SWIPE_LEFT_TO_SCROLL" -> Triple(AgentActionType.SCROLL, "RIGHT", null)
            "SWIPE_DOWN" -> Triple(AgentActionType.SWIPE, "DOWN", null)
            "SWIPE_UP" -> Triple(AgentActionType.SWIPE, "UP", null)
            "SWIPE_LEFT" -> Triple(AgentActionType.SWIPE, "LEFT", null)
            "SWIPE_RIGHT" -> Triple(AgentActionType.SWIPE, "RIGHT", null)
            "DRAG", "FLICK", "PAN" -> Triple(AgentActionType.SWIPE, normalizeDirectionToken(rawDirection), null)
            "TAP", "PRESS", "SELECT", "TOUCH" -> {
                val hasEl = obj.intArg("elementId") != null || obj.strArg("targetLabel").isNotBlank()
                val hasXy = (obj.intArg("x") ?: obj.intArg("startX")) != null && (obj.intArg("y") ?: obj.intArg("startY")) != null
                Triple(if (!hasEl && hasXy) AgentActionType.TAP_XY else AgentActionType.CLICK, "DOWN", null)
            }
            "CLICK_XY", "TAP_COORDS", "TAP_COORDINATES", "CLICK_AT" -> Triple(AgentActionType.TAP_XY, "DOWN", null)
            "LONG_PRESS", "PRESS_AND_HOLD", "HOLD_ELEMENT", "LONG_TAP" -> Triple(AgentActionType.LONG_CLICK, "DOWN", null)
            "INPUT_TEXT", "SET_TEXT", "ENTER_TEXT", "WRITE_TEXT", "TYPE_TEXT", "FILL" -> Triple(AgentActionType.TYPE, "DOWN", null)
            "PRESS_BACK", "GO_BACK", "NAV_BACK", "NAVIGATE_BACK" -> Triple(AgentActionType.BACK, "DOWN", null)
            "PRESS_HOME", "GO_HOME", "NAV_HOME", "NAVIGATE_HOME" -> Triple(AgentActionType.HOME, "DOWN", null)
            "RECENTS", "OVERVIEW", "APP_SWITCH", "APP_SWITCHER" -> Triple(AgentActionType.KEY_PRESS, "DOWN", "RECENTS")
            "QUICK_SETTINGS", "OPEN_QUICK_SETTINGS" -> Triple(AgentActionType.KEY_PRESS, "DOWN", "QUICK_SETTINGS")
            "NOTIFICATIONS", "OPEN_NOTIFICATIONS", "NOTIFICATION_SHADE" -> Triple(AgentActionType.KEY_PRESS, "DOWN", "NOTIFICATIONS")
            "TAKE_SCREENSHOT", "SCREENSHOT", "CAPTURE_SCREENSHOT" -> Triple(AgentActionType.KEY_PRESS, "DOWN", "TAKE_SCREENSHOT")
            "PRESS_KEY", "KEY", "GLOBAL_ACTION", "PRESS_ENTER", "ENTER", "SUBMIT" -> {
                val defaultKey = if (norm.contains("ENTER") || norm == "SUBMIT") "ENTER" else null
                Triple(AgentActionType.KEY_PRESS, "DOWN", defaultKey)
            }
            "LAUNCH_APP", "START_APP", "OPEN" -> Triple(AgentActionType.OPEN_APP, "DOWN", null)
            "OPEN_BROWSER", "BROWSE", "OPEN_LINK", "NAVIGATE_URL" -> Triple(AgentActionType.OPEN_URL, "DOWN", null)
            "CALL", "DIAL", "PHONE_CALL" -> Triple(AgentActionType.DIAL_NUMBER, "DOWN", null)
            "SMS", "SEND_TEXT", "MESSAGE" -> Triple(AgentActionType.SEND_SMS, "DOWN", null)
            "COPY", "COPY_TEXT", "CLIPBOARD_COPY", "SET_CLIPBOARD" -> Triple(AgentActionType.CLIPBOARD_SET, "DOWN", null)
            "PASTE", "READ_CLIPBOARD", "GET_CLIPBOARD" -> Triple(AgentActionType.CLIPBOARD_GET, "DOWN", null)
            "SLEEP", "PAUSE", "DELAY" -> Triple(AgentActionType.WAIT, "DOWN", null)
            "HIGHLIGHT", "MARK_SCREEN", "SPOTLIGHT" -> Triple(AgentActionType.HIGHLIGHT_SCREEN, "DOWN", null)
            else -> null
        }
    }

    fun parseLiveActionsJsonArray(actionsArray: JsonArray?, prefix: String = "Live"): List<ChainedSubAction> {
        if (actionsArray == null || actionsArray.isEmpty()) return emptyList()
        val result = mutableListOf<ChainedSubAction>()
        for (i in 0 until actionsArray.size) {
            val obj = actionsArray[i] as? JsonObject ?: continue
            val actStr = obj.strArg("action").ifBlank { obj.strArg("type") }.ifBlank { obj.strArg("name") }
            val rawDir = obj.strArg("direction").ifBlank { obj.strArg("dir") }
            val (actType, resolvedDir, defaultText) = resolveActionAliasAndDefaults(actStr, rawDir, obj) ?: continue
            if (actType == AgentActionType.DONE ||
                actType == AgentActionType.PAUSE_FOR_USER ||
                actType == AgentActionType.ASK_USER
            ) {
                continue
            }
            val parsedScrollSteps = (obj.intArg("scrollSteps") ?: obj.intArg("steps") ?: 1).coerceIn(1, 3)
            val parsedScrollPixels = obj.intArg("scrollPixels") ?: obj.intArg("pixels") ?: obj.intArg("distance")
            val parsedWaitSecs = (obj.intArg("waitSeconds") ?: obj.intArg("seconds"))?.coerceAtLeast(1)
            val resolvedText = obj.strArg("text")
                .ifBlank { obj.strArg("value") }
                .ifBlank { obj.strArg("key") }
                .ifBlank { obj.strArg("keyName") }
                .ifBlank { obj.strArg("query") }
                .ifBlank { obj.strArg("scrollToText") }
                .ifBlank { defaultText.orEmpty() }
                .takeIf { it.isNotBlank() }
            val resolvedApp = obj.strArg("appNameOrPackage")
                .ifBlank { obj.strArg("packageName") }
                .ifBlank { obj.strArg("package") }
                .ifBlank { obj.strArg("app") }
                .ifBlank { obj.strArg("appName") }
                .takeIf { it.isNotBlank() }
            val resolvedX = obj.intArg("x") ?: obj.intArg("startX") ?: obj.intArg("fromX") ?: obj.intArg("x1")
            val resolvedY = obj.intArg("y") ?: obj.intArg("startY") ?: obj.intArg("fromY") ?: obj.intArg("y1")
            val resolvedX2 = obj.intArg("x2") ?: obj.intArg("endX") ?: obj.intArg("toX")
            val resolvedY2 = obj.intArg("y2") ?: obj.intArg("endY") ?: obj.intArg("toY")
            result.add(
                ChainedSubAction(
                    subAgentName = "$prefix-${i + 1} (${actType.name})",
                    action = actType,
                    elementId = obj.intArg("elementId") ?: obj.intArg("id"),
                    targetViewIdName = obj.strArg("targetViewIdName").ifBlank { obj.strArg("res_id") }.takeIf { it.isNotBlank() },
                    targetLabel = obj.strArg("targetLabel").ifBlank { obj.strArg("target") }.ifBlank { obj.strArg("label") }.takeIf { it.isNotBlank() },
                    text = resolvedText,
                    phoneNumber = obj.strArg("phoneNumber").ifBlank { obj.strArg("phone") }.takeIf { it.isNotBlank() },
                    appNameOrPackage = resolvedApp,
                    activityName = obj.strArg("activityName").takeIf { it.isNotBlank() },
                    intentAction = obj.strArg("intentAction").takeIf { it.isNotBlank() },
                    url = obj.strArg("url").ifBlank { obj.strArg("link") }.takeIf { it.isNotBlank() },
                    direction = resolvedDir,
                    scrollSteps = parsedScrollSteps,
                    scrollPixels = parsedScrollPixels,
                    x = resolvedX,
                    y = resolvedY,
                    x2 = resolvedX2,
                    y2 = resolvedY2,
                    durationMs = obj.intArg("durationMs") ?: obj.intArg("duration"),
                    width = obj.intArg("width"),
                    height = obj.intArg("height"),
                    highlightShape = obj.strArg("shape").takeIf { it.isNotBlank() },
                    spotlight = obj.boolArg("spotlight"),
                    pressEnter = obj.boolArg("pressEnter") || obj.boolArg("submit"),
                    waitSeconds = parsedWaitSecs,
                    waitUntilText = obj.strArg("waitUntilText").takeIf { it.isNotBlank() }
                )
            )
        }
        return result
    }

    fun parseUpfrontInputsArray(fieldsArray: JsonArray?): List<UpfrontInputFieldSpec> {
        if (fieldsArray == null || fieldsArray.isEmpty()) return emptyList()
        val specs = mutableListOf<UpfrontInputFieldSpec>()
        for (i in 0 until fieldsArray.size) {
            val obj = fieldsArray[i] as? JsonObject ?: continue
            val key = obj.strArg("key").ifBlank { "field_${i + 1}" }
            val labelHindi = obj.strArg("labelHindi").ifBlank { key }
            val placeholder = obj.strArg("placeholder").ifBlank { labelHindi }
            val rawType = obj.strArg("fieldType").uppercase()
            val isDocFlag = (obj["isDocument"] as? JsonPrimitive)?.booleanOrNull == true
            val resolvedType = when {
                rawType in setOf("DOCUMENT", "IMAGE", "PDF", "FILE") || isDocFlag -> "DOCUMENT"
                else -> "TEXT"
            }
            specs.add(
                UpfrontInputFieldSpec(
                    key = key,
                    labelHindi = labelHindi,
                    placeholder = placeholder,
                    fieldType = resolvedType
                )
            )
        }
        return specs
    }

    private fun parseStringListArg(args: Map<String, JsonElement>, key: String): List<String> {
        return (args[key] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()
    }

    private fun parseIntListArg(args: Map<String, JsonElement>, key: String): List<Int> {
        return (args[key] as? JsonArray)
            ?.mapNotNull { el ->
                val prim = el as? JsonPrimitive ?: return@mapNotNull null
                prim.intOrNull ?: prim.contentOrNull?.trim()?.toDoubleOrNull()?.toInt()
            }
            .orEmpty()
    }

    fun parseToolCallToLiveTurn(
        toolName: String,
        args: Map<String, JsonElement>,
        roundTripMs: Long,
        stepNumber: Int,
        modelTag: String,
        batchPrefix: String
    ): LiveTurnDecision {
        return when (toolName.lowercase()) {
            "plan_chat_reply" -> {
                val reply = args.strArg("replyHindi").ifBlank {
                    "जी बताइए, किस काम का प्लान बनाना है?"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Plan mode conversational reply",
                        action = AgentActionType.WAIT,
                        spokenHindi = reply,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    isConversationalChatOnly = true,
                    chatReplyHindi = reply,
                    modelUsed = modelTag
                )
            }

            "save_task_plan" -> {
                val rawOp = args.strArg("planOperation").trim().lowercase()
                val planOp = when (rawOp) {
                    "append", "add" -> "append"
                    "clear", "remove", "delete" -> "clear"
                    else -> "replace"
                }
                val overview = args.strArg("overviewHindi").ifBlank {
                    if (planOp == "clear") "" else "Task Plan Ready"
                }
                val rawReply = args.strArg("replyHindi").ifBlank {
                    if (planOp == "clear") {
                        "प्लान हटा दिया गया है। कोई नया टास्क जोड़ना हो तो बताइए!"
                    } else {
                        "Plan card ready hai — kya isme kuch add ya edit karna hai, ya Execute Mode shuru karoon?"
                    }
                }
                val asksConfirmationAlready = rawReply.contains("स्विच", ignoreCase = true) ||
                    rawReply.contains("switch", ignoreCase = true) ||
                    rawReply.contains("execute", ignoreCase = true) ||
                    rawReply.contains("एग्जीक्यूट", ignoreCase = true) ||
                    rawReply.contains("?", ignoreCase = true)
                val reply = if (planOp == "clear" || asksConfirmationAlready) {
                    rawReply
                } else {
                    "$rawReply\n\nक्या मैं अब Execute Mode में स्विच होऊँ, या इसमें कुछ और बदलाव/काम जोड़ना है?"
                }
                val rawTasks = args["tasks"] as? JsonArray
                val parsedItems = mutableListOf<TaskPlanHeadingItem>()
                if (planOp != "clear" && rawTasks != null) {
                    for (idx in 0 until rawTasks.size) {
                        val obj = rawTasks[idx] as? JsonObject ?: continue
                        val heading = obj.strArg("heading").ifBlank { "Task ${idx + 1}" }
                        val detailedPrompt = obj.strArg("detailedPrompt").ifBlank { heading }
                        val subTasks = ((obj["subTasks"] as? JsonArray) ?: (obj["subtasks"] as? JsonArray))
                            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() } }
                            .orEmpty()
                            .map { TaskSubStepItem(title = it, isCompleted = false) }
                        parsedItems.add(
                            TaskPlanHeadingItem(
                                id = idx + 1,
                                heading = heading,
                                detailedPrompt = detailedPrompt,
                                subTasks = subTasks
                            )
                        )
                    }
                }
                // STRICT PERMISSION LOCK: Saving a plan NEVER auto-switches to Execute Mode without explicit user permission.
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Plan op=$planOp (${parsedItems.size} main task headings); awaiting explicit user confirmation to switch",
                        action = AgentActionType.WAIT,
                        spokenHindi = "",
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    isConversationalChatOnly = true,
                    chatReplyHindi = reply,
                    isPlanSaved = planOp == "clear" || parsedItems.isNotEmpty(),
                    planOverviewHindi = overview,
                    plannedTasks = parsedItems,
                    readyToExecuteNow = false,
                    switchToExecuteModeRequested = false,
                    modelUsed = modelTag,
                    planOperation = planOp
                )
            }

            "switch_to_execute_mode" -> {
                val reply = args.strArg("replyHindi").ifBlank {
                    "Execute Mode शुरू कर रहा हूँ!"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Switching to silent Execute Mode",
                        action = AgentActionType.WAIT,
                        spokenHindi = reply,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    isConversationalChatOnly = false,
                    chatReplyHindi = reply,
                    switchToExecuteModeRequested = true,
                    readyToExecuteNow = true,
                    modelUsed = modelTag
                )
            }

            "switch_to_normal_mode" -> {
                val reply = args.strArg("replyHindi").ifBlank {
                    "Normal AI Mode खोल रहा हूँ।"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Switching to Normal AI Mode",
                        action = AgentActionType.WAIT,
                        spokenHindi = "",
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    isConversationalChatOnly = true,
                    chatReplyHindi = reply,
                    switchToNormalModeRequested = true,
                    modelUsed = modelTag
                )
            }

            "switch_to_plan_mode" -> {
                val reply = args.strArg("replyHindi").ifBlank {
                    "Plan Mode में वापस आ रहा हूँ।"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Switching back to Plan Mode",
                        action = AgentActionType.WAIT,
                        spokenHindi = "",
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    isConversationalChatOnly = true,
                    chatReplyHindi = reply,
                    switchToPlanModeRequested = true,
                    modelUsed = modelTag
                )
            }

            "chat_reply" -> {
                val reply = args.strArg("replyHindi").ifBlank {
                    "नमस्ते दोस्त! बताइए मैं आपकी क्या मदद करूँ?"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Live conversational reply",
                        action = AgentActionType.DONE,
                        isGoalComplete = true,
                        spokenHindi = reply,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    isConversationalChatOnly = true,
                    chatReplyHindi = reply,
                    modelUsed = modelTag
                )
            }

            "request_upfront_inputs" -> {
                val fields = parseUpfrontInputsArray(args["fields"] as? JsonArray)
                val reason = args.strArg("reasonHindi").ifBlank {
                    "दोस्त, टास्क बिना रुके पूरा करने के लिए कृपया यह जानकारी एक बार भर दें।"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Collecting required upfront user info before Step 1",
                        action = AgentActionType.WAIT,
                        spokenHindi = reason,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    upfrontInputsRequested = fields,
                    upfrontInputsReasonHindi = reason,
                    modelUsed = modelTag
                )
            }

            "wait_and_watch" -> {
                val secs = (args.intArg("waitSeconds") ?: 10).coerceAtLeast(1)
                val watchText = args.strArg("waitUntilText").takeIf { it.isNotBlank() }
                val reasonHindi = args.strArg("reasonHindi").ifBlank {
                    "दोस्त, मैं ${secs} सेकंड तक इंतज़ार कर रहा हूँ — लोड पूरा होते ही अपने आप आगे बढ़ूँगा।"
                }
                val thought = args.strArg("thought").ifBlank {
                    if (!watchText.isNullOrBlank()) {
                        "Smart waiting up to ${secs}s until '$watchText' appears (pipe stays live)"
                    } else {
                        "Smart waiting ${secs}s for loading/download to finish (pipe stays live)"
                    }
                }
                val completedIdx = args.intArg("completedMilestoneIndex")
                val addMilestones = parseStringListArg(args, "addMilestones")
                val removeIndices = parseIntListArg(args, "removeMilestoneIndices")
                val planChangeReason = args.strArg("planChangeReason")
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.WAIT,
                        spokenHindi = reasonHindi,
                        waitSeconds = secs,
                        waitUntilText = watchText,
                        completedMilestoneIndex = completedIdx,
                        addMilestones = addMilestones,
                        removeMilestoneIndices = removeIndices,
                        planChangeReason = planChangeReason,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    addMilestones = addMilestones,
                    removeMilestoneIndices = removeIndices,
                    planChangeReason = planChangeReason,
                    modelUsed = modelTag
                )
            }

            "finish_task" -> {
                val thought = args.strArg("thought").ifBlank { "Task completed on screen" }
                val summary = args.strArg("summaryHindi").ifBlank { "दोस्त, आपका काम पूरा हो गया है!" }
                val evidence = args.strArg("verificationEvidence").ifBlank { thought }
                val completedIdx = args.intArg("completedMilestoneIndex")
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.DONE,
                        isGoalComplete = true,
                        completedMilestoneIndex = completedIdx,
                        verificationEvidence = evidence,
                        verificationNote = args.strArg("completedGoalCheck"),
                        spokenHindi = summary,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    modelUsed = modelTag
                )
            }

            "pause_for_user" -> {
                val thought = args.strArg("thought").ifBlank { "Waiting for user action" }
                val reason = args.strArg("pauseReasonHindi").ifBlank {
                    "दोस्त, कृपया आगे की सुरक्षा जानकारी पूरी करें, फिर रिज्यूम दबाएँ।"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.PAUSE_FOR_USER,
                        pauseReasonHindi = reason,
                        spokenHindi = reason,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    modelUsed = modelTag
                )
            }

            "place_call" -> {
                val target = args.strArg("phoneNumberOrName")
                    .ifBlank { args.strArg("phoneNumber") }
                    .ifBlank { args.strArg("target") }
                val thought = args.strArg("thought").ifBlank { "Open Phone Dialer for $target" }
                val spoken = args.strArg("spokenHindi")
                val sub = ChainedSubAction(
                    subAgentName = "$batchPrefix-1 (DIAL_NUMBER)",
                    action = AgentActionType.DIAL_NUMBER,
                    phoneNumber = target.takeIf { it.isNotBlank() },
                    targetLabel = target.takeIf { it.isNotBlank() },
                    text = target.takeIf { it.isNotBlank() }
                )
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.DIAL_NUMBER,
                        phoneNumber = sub.phoneNumber,
                        targetLabel = sub.targetLabel,
                        text = sub.text,
                        spokenHindi = spoken,
                        chainedActions = listOf(sub),
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    milestones = parseStringListArg(args, "milestones"),
                    successCriteria = args.strArg("successCriteria"),
                    modelUsed = modelTag
                )
            }

            "send_sms_message" -> {
                val number = args.strArg("phoneNumber").ifBlank { args.strArg("recipients") }
                val body = args.strArg("messageText").ifBlank { args.strArg("text") }
                val thought = args.strArg("thought").ifBlank { "Open SMS composer for $number" }
                val spoken = args.strArg("spokenHindi")
                val sub = ChainedSubAction(
                    subAgentName = "$batchPrefix-1 (SEND_SMS)",
                    action = AgentActionType.SEND_SMS,
                    phoneNumber = number.takeIf { it.isNotBlank() },
                    text = body.takeIf { it.isNotBlank() },
                    targetLabel = number.takeIf { it.isNotBlank() }
                )
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.SEND_SMS,
                        phoneNumber = sub.phoneNumber,
                        text = sub.text,
                        targetLabel = sub.targetLabel,
                        spokenHindi = spoken,
                        chainedActions = listOf(sub),
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    milestones = parseStringListArg(args, "milestones"),
                    successCriteria = args.strArg("successCriteria"),
                    modelUsed = modelTag
                )
            }

            "device_clipboard" -> {
                val mode = args.strArg("mode").uppercase()
                val clipText = args.strArg("text")
                val actType = if (mode == "GET" || clipText.isBlank()) {
                    AgentActionType.CLIPBOARD_GET
                } else {
                    AgentActionType.CLIPBOARD_SET
                }
                val thought = args.strArg("thought").ifBlank { "Clipboard $actType" }
                val spoken = args.strArg("spokenHindi")
                val sub = ChainedSubAction(
                    subAgentName = "$batchPrefix-1 ($actType)",
                    action = actType,
                    text = clipText.takeIf { it.isNotBlank() }
                )
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = actType,
                        text = sub.text,
                        spokenHindi = spoken,
                        chainedActions = listOf(sub),
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    modelUsed = modelTag
                )
            }

            "mark_on_screen" -> {
                val label = args.strArg("label")
                    .ifBlank { args.strArg("targetLabel") }
                    .ifBlank { args.strArg("text") }
                    .ifBlank { "Look here" }
                val targetLabel = args.strArg("targetLabel").ifBlank { label }
                val elementId = args.intArg("elementId")
                val targetViewId = args.strArg("targetViewIdName").takeIf { it.isNotBlank() }
                val x = args.intArg("x")
                val y = args.intArg("y")
                val width = args.intArg("width")
                val height = args.intArg("height")
                val shape = args.strArg("shape").ifBlank { "SPOTLIGHT_BOX" }.uppercase()
                val spotlight = args.nullableBoolArg("spotlight") ?: (shape == "SPOTLIGHT_BOX")
                val durMs = (args.intArg("durationMs") ?: 4800).coerceIn(500, 15_000)
                val thought = args.strArg("thought").ifBlank { "Highlight '$label' on screen" }
                val completedIdx = args.intArg("completedMilestoneIndex")
                val milestones = parseStringListArg(args, "milestones")
                val addMilestones = parseStringListArg(args, "addMilestones")
                val removeIndices = parseIntListArg(args, "removeMilestoneIndices")
                val planChangeReason = args.strArg("planChangeReason")
                val sub = ChainedSubAction(
                    subAgentName = "$batchPrefix-1 (HIGHLIGHT_SCREEN)",
                    action = AgentActionType.HIGHLIGHT_SCREEN,
                    elementId = elementId,
                    targetLabel = targetLabel.takeIf { it.isNotBlank() },
                    targetViewIdName = targetViewId,
                    text = label,
                    x = x,
                    y = y,
                    width = width,
                    height = height,
                    highlightShape = shape,
                    spotlight = spotlight,
                    durationMs = durMs
                )
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.HIGHLIGHT_SCREEN,
                        elementId = elementId,
                        targetLabel = sub.targetLabel,
                        targetViewIdName = targetViewId,
                        text = label,
                        x = x,
                        y = y,
                        width = width,
                        height = height,
                        highlightShape = shape,
                        spotlight = spotlight,
                        durationMs = durMs,
                        completedMilestoneIndex = completedIdx,
                        addMilestones = addMilestones,
                        removeMilestoneIndices = removeIndices,
                        planChangeReason = planChangeReason,
                        chainedActions = listOf(sub),
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    milestones = milestones,
                    addMilestones = addMilestones,
                    removeMilestoneIndices = removeIndices,
                    planChangeReason = planChangeReason,
                    modelUsed = modelTag
                )
            }

            else -> {
                val thought = args.strArg("thought").ifBlank { "$batchPrefix Step $stepNumber" }
                val spokenHindi = args.strArg("spokenHindi")
                val completedIdx = args.intArg("completedMilestoneIndex")
                val successCriteria = args.strArg("successCriteria")
                val lastStepVerified = args.nullableBoolArg("lastStepVerified")
                val verificationNote = args.strArg("verificationNote")
                val milestones = parseStringListArg(args, "milestones")
                val updatedMilestones = parseStringListArg(args, "updatedMilestones").takeIf { it.isNotEmpty() }
                val addMilestones = parseStringListArg(args, "addMilestones")
                val removeIndices = parseIntListArg(args, "removeMilestoneIndices")
                val planChangeReason = args.strArg("planChangeReason")

                val parsedBatchFromArray = parseLiveActionsJsonArray(args["actions"] as? JsonArray, prefix = batchPrefix)
                val parsedBatch = if (parsedBatchFromArray.isNotEmpty()) {
                    parsedBatchFromArray
                } else {
                    // Gracefully accept direct top-level action tool calls (e.g. `scroll`, `scroll_down`, `swipe`, `click`, `tap`, `type`, `back`, `home`, `open_app`, `key_press`)
                    val synthMap = linkedMapOf<String, JsonElement>()
                    synthMap["action"] = JsonPrimitive(toolName)
                    args.forEach { (k, v) -> if (k != "actions") synthMap[k] = v }
                    parseLiveActionsJsonArray(JsonArray(listOf(JsonObject(synthMap))), prefix = batchPrefix)
                }
                val first = parsedBatch.firstOrNull()
                val decision = if (first != null) {
                    AgentActionDecision(
                        screenAnalysis = verificationNote,
                        thought = thought,
                        action = first.action,
                        elementId = first.elementId,
                        targetLabel = first.targetLabel,
                        targetViewIdName = first.targetViewIdName,
                        text = first.text,
                        phoneNumber = first.phoneNumber,
                        appNameOrPackage = first.appNameOrPackage,
                        activityName = first.activityName,
                        intentAction = first.intentAction,
                        url = first.url,
                        direction = first.direction,
                        scrollSteps = first.scrollSteps,
                        scrollPixels = first.scrollPixels,
                        x = first.x,
                        y = first.y,
                        x2 = first.x2,
                        y2 = first.y2,
                        durationMs = first.durationMs,
                        width = first.width,
                        height = first.height,
                        highlightShape = first.highlightShape,
                        spotlight = first.spotlight,
                        pressEnter = first.pressEnter,
                        waitSeconds = first.waitSeconds,
                        waitUntilText = first.waitUntilText,
                        successCriteria = successCriteria.takeIf { it.isNotBlank() },
                        updatedRemainingSteps = updatedMilestones,
                        addMilestones = addMilestones,
                        removeMilestoneIndices = removeIndices,
                        planChangeReason = planChangeReason,
                        lastStepVerified = lastStepVerified,
                        verificationNote = verificationNote,
                        spokenHindi = spokenHindi,
                        completedMilestoneIndex = completedIdx,
                        chainedActions = parsedBatch,
                        modelUsed = modelTag
                    )
                } else {
                    AgentActionDecision(
                        screenAnalysis = verificationNote,
                        thought = thought,
                        action = AgentActionType.WAIT,
                        waitSeconds = 3,
                        spokenHindi = spokenHindi,
                        completedMilestoneIndex = completedIdx,
                        updatedRemainingSteps = updatedMilestones,
                        addMilestones = addMilestones,
                        removeMilestoneIndices = removeIndices,
                        planChangeReason = planChangeReason,
                        lastStepVerified = lastStepVerified,
                        verificationNote = verificationNote,
                        modelUsed = modelTag
                    )
                }
                LiveTurnDecision(
                    decision = decision,
                    roundTripMs = roundTripMs,
                    milestones = milestones,
                    updatedMilestones = updatedMilestones,
                    addMilestones = addMilestones,
                    removeMilestoneIndices = removeIndices,
                    planChangeReason = planChangeReason,
                    successCriteria = successCriteria,
                    modelUsed = modelTag
                )
            }
        }
    }

    fun Map<String, JsonElement>.strArg(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    fun Map<String, JsonElement>.intArg(key: String): Int? {
        val prim = this[key] as? JsonPrimitive ?: return null
        return prim.intOrNull ?: prim.contentOrNull?.trim()?.toDoubleOrNull()?.toInt()
    }

    fun Map<String, JsonElement>.boolArg(key: String): Boolean {
        val prim = this[key] as? JsonPrimitive ?: return false
        return prim.booleanOrNull ?: prim.contentOrNull.equals("true", ignoreCase = true)
    }

    fun Map<String, JsonElement>.nullableBoolArg(key: String): Boolean? {
        val prim = this[key] as? JsonPrimitive ?: return null
        return prim.booleanOrNull ?: when (prim.contentOrNull?.trim()?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }
}
