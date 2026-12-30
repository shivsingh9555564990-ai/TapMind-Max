package com.example.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.band.TapMindBluetoothBandManager
import com.example.ai.AgentActionType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList

data class UiElementNode(
    val id: Int,
    val label: String,
    val className: String,
    val viewIdName: String,
    val bounds: Rect,
    val isClickable: Boolean,
    val isLongClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isFocused: Boolean,
    val isActionKeywordButton: Boolean = false,
    val isBehindPopupLayer: Boolean = false,
    val windowLayerPkg: String = "",
    val scrollSliceIndex: Int = 0,
    val scrollDeltaPx: Int = 0,
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isSelected: Boolean = false,
    val nodeRef: AccessibilityNodeInfo,
    val rawText: String = "",
    val contentDesc: String = "",
    val hintText: String = "",
    val isEnabled: Boolean = true,
    val isPassword: Boolean = false,
    val roleDescription: String = "",
    val rangeText: String = "",
    val scrollActions: List<String> = emptyList(),
    val regionZone: String = "",
    val rowContext: String = ""
) {
    val centerX: Int get() = bounds.centerX()
    val centerY: Int get() = bounds.centerY()

    fun shortClassType(): String {
        val rawShort = className.substringAfterLast('.').ifBlank { "View" }
        return when (rawShort) {
            "AppCompatButton", "MaterialButton" -> "Button"
            "AppCompatImageButton" -> "ImageButton"
            "AppCompatEditText" -> "EditText"
            "AppCompatTextView" -> "TextView"
            "AppCompatCheckBox" -> "CheckBox"
            "SwitchCompat", "SwitchMaterial" -> "Switch"
            else -> rawShort
        }
    }

    fun semanticCategory(): String {
        val shortClass = className.substringAfterLast('.').lowercase()
        val lowerViewId = viewIdName.lowercase()

        if (isEditable ||
            shortClass.contains("edittext") ||
            lowerViewId.contains("url_bar") ||
            lowerViewId.contains("search_box") ||
            lowerViewId.contains("search_src_text")
        ) {
            return "INPUT"
        }

        if (shortClass.contains("button") ||
            shortClass.contains("switch") ||
            shortClass.contains("checkbox") ||
            shortClass.contains("chip") ||
            isCheckable ||
            isActionKeywordButton
        ) {
            return "BUTTON"
        }

        if (isClickable || isLongClickable) {
            return "CLICKABLE"
        }

        return "TEXT"
    }

    fun toPromptLine(isNewOnScreen: Boolean = false): String {
        val cat = semanticCategory()
        val catShort = when (cat) {
            "INPUT" -> "INP"
            "BUTTON" -> "BTN"
            "CLICKABLE" -> "CLK"
            else -> "TXT"
        }
        val maxLen = if (cat == "TEXT") 140 else 220
        val cleanLabel = label.replace("\n", " ").replace(Regex("\\s+"), " ").trim().take(maxLen)
        val idHint = if (viewIdName.isNotBlank()) " id=$viewIdName" else ""
        val stateHint = when {
            isCheckable -> if (isChecked) " [ON]" else " [OFF]"
            isSelected -> " [SEL]"
            else -> ""
        }
        val focusHint = if (isFocused) " *FOC" else ""
        val newTag = if (isNewOnScreen) " *NEW" else ""
        val layerTag = if (isBehindPopupLayer) " [BG:${windowLayerPkg.ifBlank { "app" }}]" else ""
        val scrollTag = when {
            scrollSliceIndex > 0 -> " [BELOW:+${scrollSliceIndex}]"
            scrollSliceIndex < 0 -> " [ABOVE:${scrollSliceIndex}]"
            else -> ""
        }
        val coords = if (isClickable || isEditable || isLongClickable || isActionKeywordButton || isCheckable) {
            " @($centerX,$centerY)"
        } else ""
        return "[#$id]$newTag$layerTag$scrollTag $catShort \"$cleanLabel\"$stateHint$idHint$focusHint$coords"
    }
}

data class ScreenUiSnapshot(
    val packageName: String,
    val elements: List<UiElementNode>,
    val isSensitiveScreen: Boolean,
    val sensitiveReason: String? = null,
    val isOwnTapMindAppScreen: Boolean = false,
    val totalScrollSlices: Int = 1,
    val fullPageHeightPx: Int = 0,
    val screenWidthPx: Int = 1080,
    val screenHeightPx: Int = 2400,
    val activityShortName: String = "",
    val isKeyboardVisible: Boolean = false,
    val hasDialogOverlay: Boolean = false,
    val isScreenLoading: Boolean = false
) {
    /**
     * Zero-Vision-First Trigger:
     * Screenshots are disabled by default so the agent runs purely from the compact JSON UI tree.
     * Falls back to vision ONLY when the screen has 0 elements, last step failed, or stuck >= 2 turns.
     */
    fun needsVisionScreenshot(
        lastStepFailed: Boolean = false,
        identicalScreenCount: Int = 0,
        @Suppress("UNUSED_PARAMETER") stepNum: Int = 1
    ): Boolean {
        if (isOwnTapMindAppScreen) return false
        return elements.isEmpty() || lastStepFailed || identicalScreenCount >= 2
    }

    fun toFormattedPrompt(
        previousElementLabels: Set<String> = emptySet(),
        lastActionWarning: String = "",
        lastToast: String = ""
    ): String {
        val visualOrdered = elements.sortedWith(
            compareBy<UiElementNode> { if (it.isBehindPopupLayer) 1 else 0 }
                .thenBy { it.scrollSliceIndex }
                .thenBy { it.bounds.top / 20 }
                .thenBy { it.bounds.left }
        )
        val seenKeys = HashSet<String>(visualOrdered.size)
        val cleaned = mutableListOf<UiElementNode>()
        for (el in visualOrdered) {
            val cleanLbl = el.label.replace("\n", " ").trim()
            if (cleanLbl.isBlank() && !el.isEditable && !el.isActionKeywordButton && !el.isClickable && !el.isScrollable) {
                continue
            }
            val dedupKey = "${el.isBehindPopupLayer}:${el.scrollSliceIndex}:${cleanLbl.lowercase()}:${el.centerX / 20}:${el.centerY / 20}:${el.isEditable}"
            if (seenKeys.add(dedupKey)) {
                cleaned.add(el)
            }
        }
        val finalElements = if (cleaned.isNotEmpty()) cleaned else visualOrdered

        val effectiveWarning = lastActionWarning.ifBlank {
            if (finalElements.isEmpty()) {
                "Empty/loading screen. Use OPEN_APP, OPEN_URL, WAIT, or inspect_screen_vision."
            } else {
                ""
            }
        }

        val rootJson = buildJsonObject {
            put("app", packageName)
            put("screen", "${screenWidthPx}x${screenHeightPx}")
            if (activityShortName.isNotBlank()) put("activity", activityShortName)
            if (isKeyboardVisible) put("keyboard", true)
            if (isScreenLoading) put("loading", true)
            if (hasDialogOverlay) put("has_dialog", true)
            if (lastToast.isNotBlank()) put("last_toast", lastToast.take(160))
            if (effectiveWarning.isNotBlank()) put("warning", effectiveWarning.take(180))

            val prevLower = if (previousElementLabels.isEmpty()) {
                emptySet()
            } else {
                previousElementLabels.map { it.lowercase() }.toSet()
            }
            put("elements", buildJsonArray {
                for (el in finalElements) {
                    val shortType = el.shortClassType()
                    val cleanText = el.rawText.ifBlank { el.label }
                        .replace("\n", " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(100)
                    val cleanDesc = el.contentDesc
                        .replace("\n", " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(100)
                    val cleanHint = el.hintText
                        .replace("\n", " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(60)
                    val cleanLabelLower = el.label.replace("\n", " ").trim().lowercase()
                    val sigKey = "${el.viewIdName.lowercase()}|$cleanLabelLower|${shortType.lowercase()}"
                    val isNew = prevLower.isNotEmpty() &&
                        sigKey !in prevLower &&
                        cleanLabelLower !in prevLower

                    val actions = buildList {
                        if (el.isClickable || el.isCheckable || el.isActionKeywordButton) add("click")
                        if (el.isLongClickable) add("long_click")
                        if (el.isEditable) add("type")
                        if (el.scrollActions.isNotEmpty()) {
                            addAll(el.scrollActions)
                        } else if (el.isScrollable) {
                            add("scroll")
                        }
                    }

                    val hasState = el.isCheckable ||
                        el.isSelected ||
                        !el.isEnabled ||
                        el.isFocused ||
                        el.isPassword ||
                        el.rangeText.isNotBlank()

                    add(buildJsonObject {
                        put("id", el.id)
                        val typeWithRole = if (el.roleDescription.isNotBlank() &&
                            !el.roleDescription.equals(shortType, ignoreCase = true)
                        ) {
                            "$shortType (${el.roleDescription})"
                        } else {
                            shortType
                        }
                        put("type", typeWithRole)
                        if (cleanText.isNotBlank() &&
                            !cleanText.startsWith("Icon/Button (", ignoreCase = true) &&
                            !cleanText.equals(cleanDesc, ignoreCase = false)
                        ) {
                            put("text", cleanText)
                        }
                        if (cleanDesc.isNotBlank()) {
                            put("desc", cleanDesc)
                        }
                        if (cleanHint.isNotBlank()) {
                            put("hint", cleanHint)
                        }
                        val shortResId = el.viewIdName.substringAfterLast(":id/").trim()
                        if (shortResId.isNotBlank()) {
                            put("res_id", shortResId)
                        }
                        if (actions.isNotEmpty()) {
                            put("actions", buildJsonArray { actions.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                        }
                        if (hasState) {
                            put("state", buildJsonObject {
                                if (el.isCheckable) put("checked", el.isChecked)
                                if (el.isSelected) put("selected", true)
                                if (!el.isEnabled) put("disabled", true)
                                if (el.isFocused) put("focused", true)
                                if (el.isPassword) put("pwd", true)
                                if (el.rangeText.isNotBlank()) put("range", el.rangeText)
                            })
                        }
                        put("bounds", buildJsonArray {
                            add(kotlinx.serialization.json.JsonPrimitive(el.bounds.left))
                            add(kotlinx.serialization.json.JsonPrimitive(el.bounds.top))
                            add(kotlinx.serialization.json.JsonPrimitive(el.bounds.right))
                            add(kotlinx.serialization.json.JsonPrimitive(el.bounds.bottom))
                        })
                        put("center", buildJsonArray {
                            add(kotlinx.serialization.json.JsonPrimitive(el.centerX))
                            add(kotlinx.serialization.json.JsonPrimitive(el.centerY))
                        })
                        if (el.regionZone.isNotBlank()) {
                            put("zone", el.regionZone)
                        }
                        if (el.rowContext.isNotBlank()) {
                            put("ctx", el.rowContext.take(64))
                        }
                        if (el.isBehindPopupLayer) {
                            put("layer", "bg")
                        } else if (hasDialogOverlay) {
                            put("layer", "dialog")
                        }
                        if (el.scrollSliceIndex != 0) {
                            put("scroll_slice", el.scrollSliceIndex)
                        }
                        if (isNew) {
                            put("new", true)
                        }
                    })
                }
            })
        }
        return rootJson.toString()
    }
}

data class CapturedPhoneNotification(
    val packageName: String,
    val content: String,
    val extractedOtpCodes: List<String>,
    val timestampMs: Long = System.currentTimeMillis()
)

class TapMindAccessibilityService : AccessibilityService() {

    @Volatile
    private var latestSnapshotElements: Map<Int, UiElementNode> = emptyMap()

    @Volatile
    private var lastKnownPackage: String = ""

    @Volatile
    var lastUserInteractionTimestamp: Long = 0L
        private set

    @Volatile
    private var uiEventSignal = CompletableDeferred<Unit>()

    @Volatile
    private var lastUiEventTimestampMs: Long = 0L

    private val uiEventCounter = java.util.concurrent.atomic.AtomicLong(0L)

    private val recentNotifications = CopyOnWriteArrayList<CapturedPhoneNotification>()

    @Volatile
    var latestCapturedOtp: String = ""
        private set

    @Volatile
    var latestCapturedOtpSource: String = ""
        private set

    @Volatile
    var latestCapturedOtpAtMs: Long = 0L
        private set

    @Volatile
    var latestNotificationCapturedAtMs: Long = 0L
        private set

    private var hudOverlay: OnScreenHudOverlay? = null
    private var highlightOverlay: TapMindScreenHighlightOverlay? = null

    @Volatile
    private var lastWakeKeepAliveCheckMs: Long = 0L

    @Volatile
    private var currentActivityShortName: String = ""

    @Volatile
    private var lastToastText: String = ""

    @Volatile
    private var lastToastAtMs: Long = 0L

    private val userAssistSeqCounter = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    var isHumanAssistWaitActive: Boolean = false

    @Volatile
    var lastUserAssistEventSummary: String = ""
        private set

    fun captureUserAssistInteractionSeq(): Long = userAssistSeqCounter.get()

    private fun recordHumanAssistInteractionIfWaiting(pkg: String, event: AccessibilityEvent, kind: String) {
        if (!isHumanAssistWaitActive) return
        val label = (event.text?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotBlank() } }
            ?.joinToString(" ")?.take(40)
            ?: event.contentDescription?.toString()?.trim()?.take(40))
            .orEmpty()
        val appShort = pkg.substringAfterLast('.').takeIf { it.isNotBlank() } ?: "screen"
        lastUserAssistEventSummary = if (label.isNotBlank()) {
            "$kind '$label' ($appShort)"
        } else {
            "$kind ($appShort)"
        }
        lastUserInteractionTimestamp = System.currentTimeMillis()
        userAssistSeqCounter.incrementAndGet()
    }

    private fun markUiEventArrived() {
        lastUiEventTimestampMs = android.os.SystemClock.uptimeMillis()
        uiEventCounter.incrementAndGet()
        uiEventSignal.complete(Unit)
    }

    fun captureUiEventMarker(): Long = uiEventCounter.get()

    private fun maybeEnsureBackgroundWakeWordAlive() {
        val now = System.currentTimeMillis()
        if (now - lastWakeKeepAliveCheckMs < 6000L) return
        lastWakeKeepAliveCheckMs = now
        runCatching {
            TapMindAgentService.ensureWakeWordServiceAlive(applicationContext)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        hudOverlay = OnScreenHudOverlay(this)
        highlightOverlay = TapMindScreenHighlightOverlay(this)
        _instance.value = this
        Log.i(TAG, "TapMindAccessibilityService connected and ready")
        maybeEnsureBackgroundWakeWordAlive()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotBlank() && pkg != packageName) {
            lastKnownPackage = pkg
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (pkg != packageName) {
                    markUiEventArrived()
                }
                lastUserInteractionTimestamp = System.currentTimeMillis()
                recordHumanAssistInteractionIfWaiting(pkg, event, "Scrolled")
            }
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START,
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> {
                lastUserInteractionTimestamp = System.currentTimeMillis()
                recordHumanAssistInteractionIfWaiting(pkg, event, "Touched")
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (pkg != packageName) {
                    val clsShort = event.className?.toString()?.substringAfterLast('.')?.trim().orEmpty()
                    if (clsShort.isNotBlank() &&
                        !clsShort.endsWith("FrameLayout") &&
                        !clsShort.endsWith("LinearLayout") &&
                        !clsShort.endsWith("RelativeLayout") &&
                        !clsShort.endsWith("ViewGroup")
                    ) {
                        currentActivityShortName = clsShort
                    }
                    markUiEventArrived()
                    recordHumanAssistInteractionIfWaiting(pkg, event, "Switched window")
                }
                maybeEnsureBackgroundWakeWordAlive()
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (pkg != packageName) {
                    markUiEventArrived()
                }
                recordHumanAssistInteractionIfWaiting(pkg, event, "Clicked")
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (pkg != packageName) {
                    markUiEventArrived()
                }
                recordHumanAssistInteractionIfWaiting(pkg, event, "Typed")
            }
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_SELECTED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (pkg != packageName) {
                    markUiEventArrived()
                }
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                if (pkg != packageName) {
                    val cls = event.className?.toString().orEmpty()
                    val inlineText = event.text?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotBlank() } }
                        ?.joinToString(" | ").orEmpty()
                    if ((cls.contains("Toast", ignoreCase = true) || event.parcelableData == null) && inlineText.isNotBlank()) {
                        lastToastText = inlineText.take(180)
                        lastToastAtMs = System.currentTimeMillis()
                    }
                    captureIncomingNotificationEvent(pkg, event)
                }
            }
        }
    }

    fun getRecentToastSummary(maxAgeMs: Long = 6000L): String {
        val now = System.currentTimeMillis()
        if (lastToastText.isNotBlank() && (now - lastToastAtMs) in 0L..maxAgeMs) {
            return lastToastText
        }
        val freshNotif = recentNotifications.firstOrNull { (now - it.timestampMs) in 0L..maxAgeMs }
        return freshNotif?.content?.take(140).orEmpty()
    }

    private fun captureIncomingNotificationEvent(pkg: String, event: AccessibilityEvent) {
        runCatching {
            val parts = mutableListOf<String>()
            event.text?.forEach { cs ->
                val s = cs?.toString()?.trim().orEmpty()
                if (s.isNotBlank()) parts.add(s)
            }
            val notif = event.parcelableData as? Notification
            if (notif != null) {
                val extras = notif.extras
                val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
                val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
                if (title.isNotBlank()) parts.add(title)
                if (bigText.isNotBlank()) parts.add(bigText) else if (text.isNotBlank()) parts.add(text)
                if (subText.isNotBlank()) parts.add(subText)

                // InboxStyle lines (multiple SMS/Bank/WhatsApp lines)
                extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { line ->
                    val s = line?.toString()?.trim().orEmpty()
                    if (s.isNotBlank()) parts.add(s)
                }

                // MessagingStyle bundles (Google Messages, SMS, WhatsApp, Telegram, RCS)
                @Suppress("DEPRECATION")
                val msgBundles = extras?.getParcelableArray(Notification.EXTRA_MESSAGES)
                msgBundles?.forEach { p ->
                    val b = p as? Bundle ?: return@forEach
                    val sender = b.getCharSequence("sender")?.toString()?.trim().orEmpty()
                    val msgTxt = b.getCharSequence("text")?.toString()?.trim().orEmpty()
                    if (msgTxt.isNotBlank()) {
                        parts.add(if (sender.isNotBlank()) "$sender: $msgTxt" else msgTxt)
                    }
                }
            }
            val combined = parts.distinct().joinToString(" | ").trim()
            if (combined.isNotBlank()) {
                val now = System.currentTimeMillis()
                val otps = extractOtpCodesFromText(combined)
                recentNotifications.add(
                    0,
                    CapturedPhoneNotification(
                        packageName = pkg,
                        content = combined.take(1500),
                        extractedOtpCodes = otps,
                        timestampMs = now
                    )
                )
                while (recentNotifications.size > 40) {
                    recentNotifications.removeAt(recentNotifications.lastIndex)
                }
                latestNotificationCapturedAtMs = now
                if (otps.isNotEmpty()) {
                    latestCapturedOtp = otps.first()
                    latestCapturedOtpSource = pkg.substringAfterLast('.')
                    latestCapturedOtpAtMs = now
                }
                markUiEventArrived()
                Log.i(TAG, "Captured live notification from $pkg (otps=$otps): ${combined.take(120)}")
            }
        }
    }

    /**
     * Returns the freshest captured notification or OTP that arrived AFTER `sinceMs`,
     * enabling instant auto-wake during `wait_and_watch` the exact millisecond an OTP arrives!
     */
    fun getNewestNotificationSince(sinceMs: Long): CapturedPhoneNotification? {
        return recentNotifications.firstOrNull { it.timestampMs > sinceMs }
    }

    /**
     * Live Event-Driven Unlock (race-free):
     * Uses an atomic counter + recent-event timestamp check so synchronous UI events fired
     * just before calling never get missed, while waking up immediately on the next Android UI event.
     */
    suspend fun awaitUiEventOrChangeFast(maxWaitMs: Long = 160L, sinceEventMarker: Long? = null): Boolean {
        if (sinceEventMarker != null && uiEventCounter.get() != sinceEventMarker) {
            return true
        }
        val signal = CompletableDeferred<Unit>()
        uiEventSignal = signal
        if (sinceEventMarker != null && uiEventCounter.get() != sinceEventMarker) {
            return true
        }
        return withTimeoutOrNull(maxWaitMs) {
            signal.await()
            true
        } ?: false
    }

    /**
     * Returns live summary of any recent notifications, OTPs, important incoming messages, and clipboard text
     * so the AI ALWAYS auto-fetches OTPs & important messages directly without ever asking the user!
     */
    fun getLivePhoneDataAndOtpSummary(): String {
        val now = System.currentTimeMillis()
        val clipText = runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        }.getOrNull().orEmpty()

        val recentNotifLines = recentNotifications.take(25).map { n ->
            val ageSec = ((now - n.timestampMs) / 1000L).coerceAtLeast(0L)
            val ageTag = if (ageSec < 60L) "${ageSec}s ago" else "${ageSec / 60L}m ago"
            val otpBadge = if (n.extractedOtpCodes.isNotEmpty()) " [OTP/CODE: ${n.extractedOtpCodes.joinToString(", ")}]" else ""
            "- [${n.packageName.substringAfterLast('.')} • $ageTag]$otpBadge: ${n.content}"
        }

        return buildString {
            if (latestCapturedOtp.isNotBlank() && (now - latestCapturedOtpAtMs) in 0..300_000L) {
                val otpAgeSec = ((now - latestCapturedOtpAtMs) / 1000L).coerceAtLeast(0L)
                append("🔥 LATEST AUTO-FETCHED OTP: $latestCapturedOtp (from $latestCapturedOtpSource, ${otpAgeSec}s ago) — USE DIRECTLY, DO NOT ASK USER!\n")
            }
            if (clipText.isNotBlank()) {
                val clipOtps = extractOtpCodesFromText(clipText)
                val otpTag = if (clipOtps.isNotEmpty()) " (Detected Code: ${clipOtps.joinToString()})" else ""
                append("Clipboard: \"$clipText\"$otpTag\n")
            }
            if (recentNotifLines.isNotEmpty()) {
                append("Recent Live Phone Notifications / Important Messages / OTPs:\n")
                append(recentNotifLines.joinToString("\n"))
            }
        }.trim()
    }

    /**
     * Actively opens the Android Notification Shade (`GLOBAL_ACTION_NOTIFICATIONS`),
     * reads all visible notification cards, OTP numbers, and messages, stores them in memory,
     * and closes the shade (`GLOBAL_ACTION_BACK`) so the AI returns immediately to the active screen!
     */
    suspend fun peekNotificationShadeAndExtractData(): String {
        val opened = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        if (!opened) {
            return getLivePhoneDataAndOtpSummary().ifBlank { "Could not open notification shade; no recent notifications cached." }
        }
        delay(320L)
        val shadeSnap = captureScreenSnapshot()
        val shadeTexts = shadeSnap.elements
            .map { it.label.trim() }
            .filter { it.length >= 2 }
            .distinct()
        val combinedShade = shadeTexts.joinToString(" | ")
        val foundOtps = extractOtpCodesFromText(combinedShade)
        if (combinedShade.isNotBlank()) {
            recentNotifications.add(
                0,
                CapturedPhoneNotification(
                    packageName = "NotificationShade",
                    content = combinedShade,
                    extractedOtpCodes = foundOtps
                )
            )
        }
        performGlobalAction(GLOBAL_ACTION_BACK)
        delay(180L)
        val otpPart = if (foundOtps.isNotEmpty()) "Extracted OTP/Codes: ${foundOtps.joinToString(", ")} | " else ""
        return "${otpPart}Notification Shade Contents: $combinedShade"
    }

    fun copyToPhoneClipboard(label: String, text: String) {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        }
    }

    fun getFromPhoneClipboard(): String {
        return runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        }.getOrNull().orEmpty()
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val ke = event ?: return super.onKeyEvent(event)
        if (TapMindAgentService.isSyntheticMediaControlWindowActive()) {
            return super.onKeyEvent(event)
        }
        val keyCode = ke.keyCode
        val isBandKey = keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
            keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
            keyCode == KeyEvent.KEYCODE_MEDIA_STOP ||
            keyCode == KeyEvent.KEYCODE_VOICE_ASSIST
        if (!isBandKey) {
            return super.onKeyEvent(event)
        }
        val bandConnected = runCatching {
            TapMindBluetoothBandManager.getInstance(applicationContext).refreshState().isAppUnlockedForBand
        }.getOrDefault(false)
        if (!bandConnected) {
            return super.onKeyEvent(event)
        }
        // Never hijack hardware button during an active cellular/VoIP phone call
        val audioMode = runCatching {
            (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode ?: AudioManager.MODE_NORMAL
        }.getOrDefault(AudioManager.MODE_NORMAL)
        if (audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_RINGTONE) {
            return super.onKeyEvent(event)
        }

        if (ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
            TapMindAgentService.dispatchHardwareMediaButtonClick(applicationContext)
        }
        // Swallow BOTH ACTION_DOWN and ACTION_UP so YouTube/Spotify/etc. never receive the band press
        return true
    }

    override fun onInterrupt() {
        Log.w(TAG, "TapMindAccessibilityService interrupted")
    }

    override fun onDestroy() {
        hudOverlay?.hide()
        hudOverlay = null
        highlightOverlay?.clearHighlights()
        highlightOverlay = null
        if (_instance.value === this) {
            _instance.value = null
        }
        super.onDestroy()
    }

    fun showScreenHighlights(highlights: List<ScreenHighlightSpec>, durationMs: Long = 5200L) {
        highlightOverlay?.showHighlights(highlights, durationMs)
    }

    fun flashTargetHighlight(
        rect: Rect,
        label: String = "",
        accentColor: Int = Color.rgb(0, 245, 212),
        durationMs: Long = 320L
    ) {
        highlightOverlay?.flashActionTarget(
            rectPx = RectF(rect),
            label = label,
            accentColor = accentColor,
            durationMs = durationMs
        )
    }

    fun clearScreenHighlights() {
        highlightOverlay?.clearHighlights()
    }

    fun getSnapshotElementBounds(elementId: Int): Rect? {
        return latestSnapshotElements[elementId]?.bounds?.let { Rect(it) }
    }

    fun getLastScreenshotTimestampMs(): Long = lastScreenshotSuccessAtMs

    fun showTopHudBar(
        badge: String,
        statusText: String,
        isPaused: Boolean = false,
        isListeningMic: Boolean = false,
        suggestedNextTasks: List<String> = emptyList(),
        alternativeProposalLabel: String? = null,
        onAcceptAlternative: (() -> Unit)? = null,
        onRefuseAndRetrySame: (() -> Unit)? = null,
        isFloatingSkydiveMode: Boolean = false,
        floatingReplyText: String = "",
        floatingReplySeq: Long = 0L
    ) {
        hudOverlay?.showOrUpdate(
            badge = badge,
            statusText = statusText,
            isPaused = isPaused,
            isListeningMic = isListeningMic,
            suggestedNextTasks = suggestedNextTasks,
            alternativeProposalLabel = alternativeProposalLabel,
            onAcceptAlternative = onAcceptAlternative,
            onRefuseAndRetrySame = onRefuseAndRetrySame,
            isFloatingSkydiveMode = isFloatingSkydiveMode,
            floatingReplyText = floatingReplyText,
            floatingReplySeq = floatingReplySeq
        )
    }

    fun hideTopHudBar(explicitUserClose: Boolean = false) {
        hudOverlay?.hide(explicitUserClose = explicitUserClose)
    }

    fun closeHudPreservingPermissions(explicitUserClose: Boolean = true) {
        runCatching { hudOverlay?.hide(explicitUserClose = explicitUserClose) }
    }

    fun allowHudAfterUserClose() {
        runCatching { hudOverlay?.allowShowAfterNewUserStart() }
    }

    @Volatile
    private var lastScreenshotSuccessAtMs: Long = 0L

    suspend fun captureScreenBitmap(
        maxDimPx: Int = 560,
        hideHudDuringCapture: Boolean = true,
        waitForCooldownIfNeeded: Boolean = true
    ): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null
        }
        val elapsedSinceLastMs = System.currentTimeMillis() - lastScreenshotSuccessAtMs
        if (lastScreenshotSuccessAtMs > 0L && elapsedSinceLastMs in 0L until 1050L) {
            if (!waitForCooldownIfNeeded) {
                return null
            }
            val remainingMs = (1050L - elapsedSinceLastMs).coerceIn(1L, 1050L)
            delay(remainingMs)
        }
        val hudDetachedNow = if (hideHudDuringCapture) {
            val hudHid = OnScreenHudOverlay.setAllTemporarilyHiddenForClick(true)
            val hlHid = TapMindScreenHighlightOverlay.setAllTemporarilyHidden(true)
            hudHid || hlHid
        } else {
            false
        }
        return try {
            if (hudDetachedNow) {
                delay(30L)
            }
            val deferred = CompletableDeferred<Bitmap?>()
            runCatching {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            var hwBitmap: Bitmap? = null
                            var softBitmap: Bitmap? = null
                            val buffer = screenshot.hardwareBuffer
                            try {
                                hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                softBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)

                                if (softBitmap == null) {
                                    deferred.complete(null)
                                    return
                                }

                                lastScreenshotSuccessAtMs = System.currentTimeMillis()
                                val w = softBitmap.width
                                val h = softBitmap.height
                                val maxSide = maxOf(w, h)
                                if (maxSide > maxDimPx && maxSide > 0) {
                                    val scale = maxDimPx.toFloat() / maxSide.toFloat()
                                    val targetW = (w * scale).toInt().coerceAtLeast(1)
                                    val targetH = (h * scale).toInt().coerceAtLeast(1)
                                    val scaled = Bitmap.createScaledBitmap(softBitmap, targetW, targetH, true)
                                    if (scaled !== softBitmap) {
                                        softBitmap.recycle()
                                    }
                                    deferred.complete(scaled)
                                } else {
                                    deferred.complete(softBitmap)
                                }
                            } catch (t: Throwable) {
                                Log.w(TAG, "Screenshot conversion failed: ${t.message}")
                                runCatching { softBitmap?.recycle() }
                                if (t is OutOfMemoryError) {
                                    System.gc()
                                }
                                if (!deferred.isCompleted) deferred.complete(null)
                            } finally {
                                runCatching { hwBitmap?.recycle() }
                                runCatching { buffer.close() }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "takeScreenshot failed with errorCode=$errorCode")
                            if (!deferred.isCompleted) deferred.complete(null)
                        }
                    }
                )
            }.onFailure { t ->
                Log.w(TAG, "takeScreenshot threw throwable: ${t.message}")
                if (t is OutOfMemoryError) {
                    System.gc()
                }
                if (!deferred.isCompleted) deferred.complete(null)
            }
            withTimeoutOrNull(3500L) { deferred.await() }
        } finally {
            if (hideHudDuringCapture) {
                OnScreenHudOverlay.setAllTemporarilyHiddenForClick(false)
                TapMindScreenHighlightOverlay.setAllTemporarilyHidden(false)
            }
        }
    }

    /**
     * Generates a screenshot annotated with numbered `#id` bounding boxes for ALL interactive elements
     * on the slice (100% uncut — zero `.take(95)` truncation!) plus an optional slice scroll banner.
     */
    suspend fun createAnnotatedElementsBitmap(
        rawScreenshot: Bitmap?,
        snapshot: ScreenUiSnapshot,
        sliceBannerText: String? = null
    ): Bitmap? = withContext(Dispatchers.Default) {
        if (rawScreenshot == null || rawScreenshot.isRecycled) return@withContext null
        return@withContext try {
            val annotated = rawScreenshot.copy(Bitmap.Config.ARGB_8888, true) ?: return@withContext null
            val canvas = Canvas(annotated)
            val dm = resources.displayMetrics
            val scaleX = annotated.width.toFloat() / dm.widthPixels.coerceAtLeast(1).toFloat()
            val scaleY = annotated.height.toFloat() / dm.heightPixels.coerceAtLeast(1).toFloat()

            val fontSizePx = (annotated.width * 0.022f).coerceIn(18f, 28f)
            val tagHeightPx = fontSizePx + 6f
            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 3f
            }
            val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = fontSizePx
                isFakeBoldText = true
            }

            // Annotate ALL interactive elements AND crisp short visible labels so AI can click any visible target cleanly!
            snapshot.elements.filter { el ->
                el.isClickable || el.isEditable || el.isActionKeywordButton || el.isLongClickable ||
                    (el.label.trim().length in 2..36 && el.bounds.width() >= 24 && el.bounds.height() >= 20)
            }.forEach { el ->
                val isInteractive = el.isClickable || el.isEditable || el.isActionKeywordButton || el.isLongClickable
                val left = (el.bounds.left * scaleX).coerceIn(1f, (annotated.width - 4).toFloat())
                val top = (el.bounds.top * scaleY).coerceIn(1f, (annotated.height - 4).toFloat())
                val right = (el.bounds.right * scaleX).coerceIn(left + 4f, annotated.width.toFloat())
                val bottom = (el.bounds.bottom * scaleY).coerceIn(top + 4f, annotated.height.toFloat())

                val boxColor = when {
                    el.isEditable -> Color.rgb(0, 175, 255)
                    el.isActionKeywordButton -> Color.rgb(0, 200, 83)
                    isInteractive -> Color.rgb(255, 111, 0)
                    else -> Color.rgb(168, 85, 247)
                }
                boxPaint.strokeWidth = if (isInteractive) 3f else 1.8f
                boxPaint.color = boxColor
                tagBgPaint.color = boxColor
                canvas.drawRect(RectF(left, top, right, bottom), boxPaint)

                val tagText = "#${el.id}"
                val tagWidth = textPaint.measureText(tagText) + 10f
                val tagTop = (top - tagHeightPx).coerceAtLeast(0f)
                val tagRect = RectF(left, tagTop, (left + tagWidth).coerceAtMost(annotated.width.toFloat()), tagTop + tagHeightPx)
                canvas.drawRoundRect(tagRect, 4f, 4f, tagBgPaint)
                canvas.drawText(tagText, left + 5f, tagTop + tagHeightPx - 5f, textPaint)
            }

            if (!sliceBannerText.isNullOrBlank()) {
                val bannerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = Color.argb(215, 8, 13, 26)
                }
                val bannerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 2f
                    color = Color.rgb(0, 245, 212)
                }
                val bannerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(0, 245, 212)
                    textSize = 16f
                    isFakeBoldText = true
                }
                val bannerRect = RectF(0f, 0f, annotated.width.toFloat(), 26f)
                canvas.drawRect(bannerRect, bannerPaint)
                canvas.drawLine(0f, 25f, annotated.width.toFloat(), 25f, bannerBorderPaint)
                canvas.drawText(sliceBannerText, 8f, 18f, bannerTextPaint)
            }

            annotated
        } catch (t: Throwable) {
            if (t is OutOfMemoryError) {
                System.gc()
            }
            null
        }
    }

    /**
     * Full Scrollable Page Multi-Slice Scanner (Separate Crisp Screenshots — NO Blurry Stitching!):
     * Scans dynamically across the ENTIRE scrollable page until the page naturally ends
     * (up to an OOM-safe ceiling `maxSlices = 12`), capturing each scrollable section as its own
     * crisp, full-resolution `#ID`-annotated screenshot (`List<Pair<String, Bitmap>>`) and merging 100%
     * of the uncut page elements with their exact `scrollSliceIndex` & `scrollDeltaPx`.
     *
     * Sending the full page split into multiple crisp screenshots (instead of 1 shrunken tall image)
     * lets the AI read every small button, text, and `#ID` box clearly, know exact scroll steps/pixels,
     * and click/type any `#ID` from any slice directly (auto-scroll + click in 1 step)!
     */
    suspend fun captureFullScrollablePageSnapshotAndBitmaps(
        maxSlices: Int = 12,
        sliceMaxDimPx: Int = 768
    ): Pair<ScreenUiSnapshot, List<Pair<String, Bitmap>>> {
        val hudDetachedNow = OnScreenHudOverlay.setAllTemporarilyHiddenForClick(true)
        return try {
            if (hudDetachedNow) {
                delay(30L)
            }
            val dm = resources.displayMetrics
            val screenHeightPx = dm.heightPixels.coerceAtLeast(800)
            val singleScrollStepPx = (screenHeightPx * 0.56f).toInt()

            // Slice 0: Current Live Viewport (0px scroll)
            val snap0 = captureScreenSnapshot()
            val slice0Title = "SLICE 0: CURRENT VIEWPORT (0px SCROLL)"
            val rawBmp0 = captureScreenBitmap(maxDimPx = sliceMaxDimPx, hideHudDuringCapture = false)
            val annotatedBmp0 = createAnnotatedElementsBitmap(
                rawScreenshot = rawBmp0,
                snapshot = snap0,
                sliceBannerText = slice0Title
            ) ?: rawBmp0
            if (annotatedBmp0 !== rawBmp0) {
                runCatching { rawBmp0?.recycle() }
            }

            val scrollableContainer = findLargestScrollableNode(rootInActiveWindow)
            val canScrollPage = !snap0.isOwnTapMindAppScreen &&
                snap0.elements.isNotEmpty() &&
                (scrollableContainer != null || snap0.elements.any { it.isScrollable })

            val sliceScreenshots = mutableListOf<Pair<String, Bitmap>>()
            if (annotatedBmp0 != null) {
                sliceScreenshots.add(slice0Title to annotatedBmp0)
            }

            if (!canScrollPage || maxSlices <= 1) {
                return snap0.copy(
                    totalScrollSlices = 1,
                    fullPageHeightPx = screenHeightPx
                ) to sliceScreenshots
            }

            val mergedElements = snap0.elements.toMutableList()
            var nextGlobalId = (mergedElements.maxOfOrNull { it.id } ?: 0) + 1

            val seenGlobalSignatures = mergedElements.mapTo(HashSet()) { el ->
                "${el.label.lowercase().trim()}|${el.viewIdName.lowercase()}|${el.semanticCategory()}"
            }

            var scrolledDownSlices = 0
            var previousTopLabels = snap0.elements.take(5).map { it.label }
            var previousBottomLabels = snap0.elements.takeLast(5).map { it.label }
            var anySensitive = snap0.isSensitiveScreen
            var sensitiveReason = snap0.sensitiveReason

            for (sliceIdx in 1 until maxSlices) {
                val moved = scrollOneSliceFastForFullPageScan(forwardDown = true)
                if (!moved) break
                awaitUiEventOrChangeFast(125L)

                val sliceSnap = captureScreenSnapshot()
                val currentTopLabels = sliceSnap.elements.take(5).map { it.label }
                val currentBottomLabels = sliceSnap.elements.takeLast(5).map { it.label }
                if (currentTopLabels == previousTopLabels && currentBottomLabels == previousBottomLabels) {
                    // Reached the very bottom of the scrollable page
                    break
                }
                scrolledDownSlices++
                previousTopLabels = currentTopLabels
                previousBottomLabels = currentBottomLabels
                if (sliceSnap.isSensitiveScreen) {
                    anySensitive = true
                    if (sensitiveReason == null) sensitiveReason = sliceSnap.sensitiveReason
                }

                val cumulativeDeltaPx = scrolledDownSlices * singleScrollStepPx
                val newlyDiscoveredOnThisSlice = mutableListOf<UiElementNode>()

                for (el in sliceSnap.elements) {
                    if (el.isBehindPopupLayer) continue
                    val sig = "${el.label.lowercase().trim()}|${el.viewIdName.lowercase()}|${el.semanticCategory()}"
                    val isNewElementOnPage = seenGlobalSignatures.add(sig)
                    if (isNewElementOnPage) {
                        val remapped = el.copy(
                            id = nextGlobalId++,
                            scrollSliceIndex = scrolledDownSlices,
                            scrollDeltaPx = cumulativeDeltaPx
                        )
                        mergedElements.add(remapped)
                        newlyDiscoveredOnThisSlice.add(remapped)
                    }
                }

                if (newlyDiscoveredOnThisSlice.isEmpty()) {
                    // No new elements found further down
                    break
                }

                val sliceTitle = "SLICE +$scrolledDownSlices: SCROLL DOWN x$scrolledDownSlices (+${cumulativeDeltaPx}px)"
                val rawSliceBmp = captureScreenBitmap(maxDimPx = sliceMaxDimPx, hideHudDuringCapture = false)
                if (rawSliceBmp != null) {
                    val sliceOnlySnap = sliceSnap.copy(elements = newlyDiscoveredOnThisSlice)
                    val annotatedSliceBmp = createAnnotatedElementsBitmap(
                        rawScreenshot = rawSliceBmp,
                        snapshot = sliceOnlySnap,
                        sliceBannerText = sliceTitle
                    ) ?: rawSliceBmp
                    if (annotatedSliceBmp !== rawSliceBmp) {
                        runCatching { rawSliceBmp.recycle() }
                    }
                    sliceScreenshots.add(sliceTitle to annotatedSliceBmp)
                }
            }

            // Return back UP to the exact starting viewport (Slice 0) so the live screen state is preserved
            if (scrolledDownSlices > 0) {
                for (backStep in 1..scrolledDownSlices) {
                    scrollOneSliceFastForFullPageScan(forwardDown = false)
                    awaitUiEventOrChangeFast(95L)
                }
                // Refresh live Slice-0 node references while keeping all full-page scrolled elements in latestSnapshotElements
                val restoredSnap0 = captureScreenSnapshot()
                val refreshedSlice0BySig = restoredSnap0.elements.associateBy {
                    "${it.label.lowercase().trim()}|${it.viewIdName.lowercase()}|${it.centerX / 24}|${it.centerY / 24}"
                }
                for (i in mergedElements.indices) {
                    val item = mergedElements[i]
                    if (item.scrollSliceIndex == 0) {
                        val key = "${item.label.lowercase().trim()}|${item.viewIdName.lowercase()}|${item.centerX / 24}|${item.centerY / 24}"
                        val freshMatch = refreshedSlice0BySig[key]
                        if (freshMatch != null) {
                            mergedElements[i] = item.copy(
                                bounds = freshMatch.bounds,
                                nodeRef = freshMatch.nodeRef
                            )
                        }
                    }
                }
            }

            // Store the complete full-page element map so clickElementExact / typeTextExact can auto-scroll to ANY #ID on the full page!
            latestSnapshotElements = mergedElements.associateBy { it.id }

            val totalSlicesCount = 1 + scrolledDownSlices
            val fullPageSnap = ScreenUiSnapshot(
                packageName = snap0.packageName,
                elements = mergedElements,
                isSensitiveScreen = anySensitive,
                sensitiveReason = sensitiveReason,
                isOwnTapMindAppScreen = snap0.isOwnTapMindAppScreen,
                totalScrollSlices = totalSlicesCount,
                fullPageHeightPx = screenHeightPx + (scrolledDownSlices * singleScrollStepPx)
            )

            fullPageSnap to sliceScreenshots
        } finally {
            OnScreenHudOverlay.setAllTemporarilyHiddenForClick(false)
        }
    }

    private suspend fun scrollOneSliceFastForFullPageScan(forwardDown: Boolean): Boolean {
        val scrollableNode = findLargestScrollableNode(rootInActiveWindow)
        if (scrollableNode != null) {
            val actionId = if (forwardDown) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (scrollableNode.performAction(actionId)) {
                return true
            }
        }
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val startY = if (forwardDown) h * 0.74f else h * 0.30f
        val endY = if (forwardDown) h * 0.26f else h * 0.78f
        val path = Path().apply {
            moveTo(w * 0.5f, startY)
            lineTo(w * 0.5f, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 140L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture, hideHudForGesture = false)
    }

    fun isScreenStillLoading(snapshot: ScreenUiSnapshot): Boolean {
        if (snapshot.packageName.isBlank() || snapshot.packageName == "unknown") return true
        if (snapshot.elements.isEmpty()) return true

        val pkgLower = snapshot.packageName.lowercase()
        val isLauncher = pkgLower.contains("launcher") || pkgLower.contains("trebuchet")
        val isBrowserOrWebApp = pkgLower.contains("chrome") ||
            pkgLower.contains("browser") ||
            pkgLower.contains("webview") ||
            pkgLower.contains("firefox") ||
            pkgLower.contains("edge") ||
            pkgLower.contains("opera") ||
            pkgLower.contains("brave")

        // 1. Check if an active ProgressBar or page/app loading indicator is visible on screen
        val hasActiveProgressBar = snapshot.elements.any { el ->
            val clsLower = el.className.lowercase()
            val idLower = el.viewIdName.lowercase()
            val lblLower = el.label.lowercase()
            val isProgressNode = clsLower.contains("progressbar") ||
                idLower.contains("progress") ||
                idLower.contains("loading") ||
                idLower.contains("spinner") ||
                lblLower.contains("loading") ||
                lblLower.contains("लोड हो रहा")
            if (!isProgressNode) {
                false
            } else {
                val rangeInfo = runCatching { el.nodeRef.rangeInfo }.getOrNull()
                if (rangeInfo != null && rangeInfo.max > 0f) {
                    rangeInfo.current > 0f && rangeInfo.current < rangeInfo.max
                } else {
                    true
                }
            }
        }

        if (isBrowserOrWebApp && hasActiveProgressBar) {
            return true
        }

        // 2. Browser with only toolbar/URL bar (< 5 elements) and no web content painted yet
        if (isBrowserOrWebApp && snapshot.elements.size <= 4) {
            return true
        }

        // 3. Any non-launcher app still on a blank splash / skeleton screen (<= 3 elements) or active spinner (<= 10 elements)
        if (!isLauncher && !snapshot.isOwnTapMindAppScreen && snapshot.elements.size <= 2) {
            return true
        }
        if (snapshot.elements.size <= 10 && hasActiveProgressBar) {
            return true
        }

        // 4. Explicit loading/connecting/processing text on a sparse screen
        val hasExplicitLoadingBanner = snapshot.elements.size <= 12 && snapshot.elements.any { el ->
            val l = el.label.lowercase().trim()
            l == "loading..." || l == "loading" ||
                l == "please wait..." || l == "please wait" ||
                l == "connecting..." || l == "fetching..." ||
                l == "processing..." || l == "searching..." ||
                l == "verifying..." || l == "signing in..." ||
                l == "buffering..." || l == "opening..." ||
                l.contains("लोड हो रहा है") || l.contains("कृपया प्रतीक्षा")
        }
        return hasExplicitLoadingBanner
    }

    /**
     * System-level loading barrier for Chrome, links, and apps:
     * If an app or web page is currently in a loading state (`isScreenStillLoading == true`),
     * automatically waits up to `maxWaitMs` (polling via event signals, respecting pause/stop)
     * until loading finishes AND the UI stabilizes for 2 consecutive frames before AI acts or verifies!
     */
    suspend fun awaitChromeOrAppLoadSettled(
        maxWaitMs: Long = 5200L,
        shouldAbort: () -> Boolean = { false }
    ): ScreenUiSnapshot {
        val startTime = System.currentTimeMillis()
        var snap = captureScreenSnapshot()
        var previousCount = snap.elements.size
        var previousPkg = snap.packageName
        var stableFrames = 0

        while (System.currentTimeMillis() - startTime < maxWaitMs) {
            if (shouldAbort()) return snap
            val loading = isScreenStillLoading(snap)
            if (!loading && snap.elements.isNotEmpty()) {
                if (snap.packageName == previousPkg && kotlin.math.abs(snap.elements.size - previousCount) <= 1) {
                    stableFrames++
                    // 1 settled non-loading frame after initial confirm is enough for crisp speed
                    if (stableFrames >= 1) {
                        break
                    }
                } else {
                    stableFrames = 0
                }
            } else {
                stableFrames = 0
            }
            previousCount = snap.elements.size
            previousPkg = snap.packageName
            val eventMarker = captureUiEventMarker()
            awaitUiEventOrChangeFast(105L, sinceEventMarker = eventMarker)
            if (shouldAbort()) return snap
            snap = captureScreenSnapshot()
        }
        return snap
    }

    fun captureScreenSnapshot(): ScreenUiSnapshot {
        val activeRoot = rootInActiveWindow
        val activeRootPkg = activeRoot?.packageName?.toString().orEmpty()
        val screenMetrics = resources.displayMetrics
        val screenWidth = screenMetrics.widthPixels.coerceAtLeast(1)
        val screenHeight = screenMetrics.heightPixels.coerceAtLeast(1)

        var keyboardVisible = false
        val allRoots = buildList {
            if (activeRoot != null && activeRootPkg != packageName) {
                add(activeRoot)
            }
            runCatching {
                val activeWindows = windows
                keyboardVisible = activeWindows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
                activeWindows
                    ?.filter { win ->
                        win.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                            win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    }
                    ?.sortedWith(
                        compareByDescending<AccessibilityWindowInfo> { it.isFocused || it.isActive }
                            .thenByDescending { it.layer }
                    )
                    ?.forEach { win ->
                        val r = win.root
                        val rPkg = r?.packageName?.toString().orEmpty()
                        if (r != null && rPkg.isNotBlank() && rPkg != packageName && none { it == r }) {
                            add(r)
                        }
                    }
            }
        }

        if (allRoots.isEmpty()) {
            latestSnapshotElements = emptyMap()
            val isCurrentlyInsideTapMind = activeRootPkg == packageName || activeRootPkg.isBlank()
            return ScreenUiSnapshot(
                packageName = if (isCurrentlyInsideTapMind) "tapmind_chat_screen (use OPEN_APP or OPEN_URL first)" else lastKnownPackage.ifBlank { "unknown" },
                elements = emptyList(),
                isSensitiveScreen = false,
                isOwnTapMindAppScreen = isCurrentlyInsideTapMind,
                screenWidthPx = screenWidth,
                screenHeightPx = screenHeight,
                activityShortName = currentActivityShortName,
                isKeyboardVisible = keyboardVisible
            )
        }

        val primaryRoot = allRoots.first()
        runCatching { primaryRoot.refresh() }
        val activePkg = primaryRoot.packageName?.toString().orEmpty().ifBlank { lastKnownPackage }
        val hasDialogOverlay = allRoots.size > 1
        val collected = mutableListOf<UiElementNode>()
        var nextId = 1
        var sensitiveDetected = false
        var sensitiveReason: String? = null
        var loadingDetected = false

        fun computeRegionZone(rect: Rect): String {
            val cx = rect.centerX()
            val cy = rect.centerY()
            val topBand = (screenHeight * 0.12f).toInt()
            val bottomBand = (screenHeight * 0.87f).toInt()
            val isSmallFab = rect.width() in 80..260 && rect.height() in 80..260 &&
                cy >= (screenHeight * 0.72f).toInt() && cx >= (screenWidth * 0.68f).toInt()
            if (isSmallFab) return "fab"
            return when {
                cy < topBand -> "top_bar"
                cy > bottomBand -> "bottom_bar"
                cx < screenWidth / 3 && cy < screenHeight / 2 -> "top_left"
                cx > (screenWidth * 2) / 3 && cy < screenHeight / 2 -> "top_right"
                cx < screenWidth / 3 -> "mid_left"
                cx > (screenWidth * 2) / 3 -> "mid_right"
                else -> "center"
            }
        }

        fun extractScrollDirections(node: AccessibilityNodeInfo): List<String> {
            if (!node.isScrollable && node.actionList.none {
                    it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
                        it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
            ) {
                return emptyList()
            }
            val ids = node.actionList.map { it.id }.toSet()
            val canFwd = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in ids
            val canBwd = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in ids
            val canDown = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id in ids
            val canUp = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id in ids
            val canLeft = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in ids
            val canRight = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in ids
            val out = mutableListOf<String>()
            when {
                canDown && canUp -> out.add("scroll_v_both")
                canDown -> out.add("scroll_v_down")
                canUp -> out.add("scroll_v_up")
                canFwd && canBwd -> out.add("scroll_both")
                canFwd -> out.add("scroll_down")
                canBwd -> out.add("scroll_up")
            }
            if (canLeft || canRight) {
                out.add("scroll_h")
            }
            if (out.isEmpty() && node.isScrollable) {
                out.add("scroll")
            }
            return out
        }

        fun traverse(
            node: AccessibilityNodeInfo?,
            depth: Int,
            isBehindPopup: Boolean,
            layerPkg: String,
            ancestorMergedTexts: Set<String>
        ) {
            if (node == null || depth > 80) return
            if (!node.isVisibleToUser && !isBehindPopup) return

            val rawRect = Rect()
            node.getBoundsInScreen(rawRect)
            if (rawRect.width() <= 2 || rawRect.height() <= 2) return
            if (rawRect.right <= 0 || rawRect.bottom <= 0 || rawRect.left >= screenWidth || rawRect.top >= screenHeight) {
                return
            }
            val rect = Rect(
                rawRect.left.coerceIn(0, screenWidth),
                rawRect.top.coerceIn(0, screenHeight),
                rawRect.right.coerceIn(0, screenWidth),
                rawRect.bottom.coerceIn(0, screenHeight)
            )
            if (rect.width() <= 4 || rect.height() <= 4) return

            if (node.isPassword) {
                sensitiveDetected = true
                sensitiveReason = "Password or PIN field detected on screen"
            }

            val ownText = node.text?.toString()?.trim().orEmpty()
            val ownDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val hintText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString()?.trim().orEmpty()
            } else ""
            val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                node.stateDescription?.toString()?.trim().orEmpty()
            } else ""
            val tooltipText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                node.tooltipText?.toString()?.trim().orEmpty()
            } else ""
            val roleDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                runCatching { node.extras?.getCharSequence("AccessibilityNodeInfo.roleDescription")?.toString()?.trim().orEmpty() }
                    .getOrDefault("")
            } else ""
            val rangeStr = runCatching {
                val r = node.rangeInfo ?: return@runCatching ""
                if (r.max > r.min) "${r.current.toInt()}/${r.max.toInt()}" else ""
            }.getOrDefault("")
            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
            val className = node.className?.toString().orEmpty()
            val shortClass = className.substringAfterLast('.').ifBlank { "View" }

            if (shortClass.contains("ProgressBar", ignoreCase = true) ||
                viewId.contains("loading", ignoreCase = true) ||
                viewId.contains("spinner", ignoreCase = true)
            ) {
                loadingDetected = true
            }

            val isEditable = node.isEditable ||
                className.contains("EditText", ignoreCase = true) ||
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            val directClickable = node.isClickable ||
                node.isCheckable ||
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val isLongClickable = node.isLongClickable ||
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
            val isScrollable = node.isScrollable
            val scrollActions = extractScrollDirections(node)
            val isButtonClass = shortClass.endsWith("Button", ignoreCase = true) ||
                shortClass.endsWith("Chip", ignoreCase = true)
            val effectiveClickable = directClickable || isButtonClass

            // Safe Child-Text Merging: merge ONLY non-interactive children into clickable parents so interactive icons remain separate #ids!
            val mergedChildParts = if ((effectiveClickable || isLongClickable) && ownText.isBlank() && ownDesc.isBlank()) {
                collectNonInteractiveDescendantTextParts(node, maxDepth = 4)
            } else {
                emptyList()
            }
            val aggregatedChildText = mergedChildParts.joinToString(" • ")

            val displayLabel = buildString {
                when {
                    ownText.isNotBlank() && ownDesc.isNotBlank() && !ownText.equals(ownDesc, ignoreCase = true) ->
                        append("$ownText ($ownDesc)")
                    ownText.isNotBlank() -> append(ownText)
                    ownDesc.isNotBlank() -> append(ownDesc)
                    tooltipText.isNotBlank() -> append(tooltipText)
                    stateDesc.isNotBlank() -> append(stateDesc)
                    aggregatedChildText.isNotBlank() -> append(aggregatedChildText)
                    hintText.isNotBlank() -> append("Hint: $hintText")
                    viewId.isNotBlank() -> append(viewId.replace('_', ' '))
                }
            }.trim()

            val isGenericScrollContainerOnly = isScrollable &&
                !effectiveClickable &&
                !isEditable &&
                !isLongClickable &&
                ownText.isBlank() &&
                ownDesc.isBlank()

            val isInteractiveControl = (effectiveClickable || isLongClickable) &&
                rect.width() <= (screenWidth * 0.98).toInt() &&
                rect.height() <= (screenHeight * 0.65).toInt()

            val isNonInteractiveContextText = !effectiveClickable && !isEditable && !isLongClickable &&
                (ownText.isNotBlank() || ownDesc.isNotBlank())
            val normalizedTextKey = ownText.ifBlank { ownDesc }.lowercase().trim()
            val alreadyMergedIntoClickableParent = isNonInteractiveContextText &&
                normalizedTextKey.isNotBlank() &&
                normalizedTextKey in ancestorMergedTexts

            val shouldInclude = !alreadyMergedIntoClickableParent && (
                isEditable ||
                    isButtonClass ||
                    isInteractiveControl ||
                    isGenericScrollContainerOnly ||
                    (isNonInteractiveContextText && displayLabel.isNotBlank())
                )

            if (shouldInclude) {
                val resolvedLabel = displayLabel.ifBlank {
                    when {
                        viewId.isNotBlank() -> viewId
                        isGenericScrollContainerOnly -> "Scrollable ($shortClass)"
                        else -> "Icon/Button ($shortClass)"
                    }
                }
                val labeledByText = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
                        node.labeledBy?.text?.toString()?.trim().orEmpty()
                    } else ""
                }.getOrDefault("")

                val existingIndex = collected.indexOfFirst { existing ->
                    existing.isBehindPopupLayer == isBehindPopup &&
                        existing.label.equals(resolvedLabel, ignoreCase = true) &&
                        kotlin.math.abs(existing.centerX - rect.centerX()) < 8 &&
                        kotlin.math.abs(existing.centerY - rect.centerY()) < 8 &&
                        kotlin.math.abs(existing.bounds.width() - rect.width()) < 18
                }
                if (existingIndex < 0) {
                    val assignedId = nextId++
                    collected.add(
                        UiElementNode(
                            id = assignedId,
                            label = resolvedLabel,
                            className = className,
                            viewIdName = viewId,
                            bounds = rect,
                            isClickable = effectiveClickable,
                            isLongClickable = isLongClickable,
                            isEditable = isEditable,
                            isScrollable = isScrollable,
                            isFocused = node.isFocused || node.isAccessibilityFocused,
                            isActionKeywordButton = isButtonClass,
                            isBehindPopupLayer = isBehindPopup,
                            windowLayerPkg = layerPkg,
                            isCheckable = node.isCheckable,
                            isChecked = node.isChecked,
                            isSelected = node.isSelected,
                            nodeRef = node,
                            rawText = ownText.ifBlank { aggregatedChildText },
                            contentDesc = ownDesc.ifBlank { tooltipText },
                            hintText = hintText,
                            isEnabled = node.isEnabled,
                            isPassword = node.isPassword,
                            roleDescription = roleDesc,
                            rangeText = rangeStr,
                            scrollActions = scrollActions,
                            regionZone = computeRegionZone(rect),
                            rowContext = labeledByText
                        )
                    )
                } else if (effectiveClickable && !collected[existingIndex].isClickable) {
                    val old = collected[existingIndex]
                    collected[existingIndex] = old.copy(isClickable = true, nodeRef = node)
                }
            }

            val nextAncestorMerged = if (mergedChildParts.isNotEmpty()) {
                ancestorMergedTexts + mergedChildParts.map { it.lowercase().trim() }
            } else {
                ancestorMergedTexts
            }

            for (i in 0 until node.childCount) {
                traverse(
                    node = node.getChild(i),
                    depth = depth + 1,
                    isBehindPopup = isBehindPopup,
                    layerPkg = layerPkg,
                    ancestorMergedTexts = nextAncestorMerged
                )
            }
        }

        for ((layerIdx, rootNode) in allRoots.withIndex()) {
            val layerPkg = rootNode.packageName?.toString()?.substringAfterLast('.').orEmpty()
            traverse(
                node = rootNode,
                depth = 0,
                isBehindPopup = layerIdx > 0,
                layerPkg = layerPkg,
                ancestorMergedTexts = emptySet()
            )
        }

        // Row-context enrichment: attach same-band label context to switches/checkboxes/unnamed controls
        for (i in collected.indices) {
            val el = collected[i]
            if (el.rowContext.isBlank() && (el.isCheckable || el.label.startsWith("Icon/Button") || el.label.equals(el.viewIdName, true))) {
                val siblingCtx = collected.firstOrNull { other ->
                    other.id != el.id &&
                        other.isBehindPopupLayer == el.isBehindPopupLayer &&
                        !other.isCheckable &&
                        other.label.isNotBlank() &&
                        !other.label.startsWith("Icon/Button") &&
                        kotlin.math.abs(other.centerY - el.centerY) <= 36 &&
                        other.centerX < el.bounds.left
                }?.label
                if (!siblingCtx.isNullOrBlank()) {
                    collected[i] = el.copy(rowContext = siblingCtx.take(64))
                }
            }
        }

        latestSnapshotElements = collected.associateBy { it.id }

        return ScreenUiSnapshot(
            packageName = activePkg,
            elements = collected,
            isSensitiveScreen = sensitiveDetected,
            sensitiveReason = sensitiveReason,
            isOwnTapMindAppScreen = false,
            screenWidthPx = screenWidth,
            screenHeightPx = screenHeight,
            activityShortName = currentActivityShortName,
            isKeyboardVisible = keyboardVisible,
            hasDialogOverlay = hasDialogOverlay,
            isScreenLoading = loadingDetected
        )
    }

    /**
     * Zero-Guess Sub-Agent Target Resolver with Smart Auto-Scroll:
     * Locates a Sub-Agent's target element on the live screen by `targetViewIdName`, `targetLabel`, or `targetElementId`.
     * - If `expectedScreenMarker` is specified and no matching element or screen marker exists on the screen,
     *   auto-scrolls up to 2 times if searching a menu/settings list.
     * - Never guesses or blind-taps: returns `null` if the verified target is not present on the live screen,
     *   allowing the Sub-Agent pipeline to safely abort and hand control back to the Main AI immediately!
     */
    suspend fun findOrScrollToSubAgentTarget(
        targetElementId: Int?,
        targetViewIdName: String?,
        targetLabel: String?,
        expectedScreenMarker: String? = null,
        requireEditable: Boolean = false,
        allowSameScreenIdMatch: Boolean = false
    ): UiElementNode? {
        val cleanViewId = targetViewIdName?.trim()?.substringAfterLast('/')?.lowercase().orEmpty()
        val cleanLabel = targetLabel?.trim()?.lowercase().orEmpty()
        val cleanMarker = expectedScreenMarker?.trim()?.lowercase().orEmpty()

        fun matchInSnapshot(snap: ScreenUiSnapshot, allowId: Boolean): UiElementNode? {
            val topElements = snap.elements.filter { !it.isBehindPopupLayer }
            val pool = if (topElements.isNotEmpty()) topElements else snap.elements

            // Optional screen marker verification if the Sub-Agent requires a specific page marker
            if (cleanMarker.isNotBlank() && cleanLabel.isBlank() && cleanViewId.isBlank()) {
                val markerPresent = snap.packageName.lowercase().contains(cleanMarker) ||
                    pool.any {
                        it.label.lowercase().contains(cleanMarker) ||
                            it.viewIdName.lowercase().contains(cleanMarker)
                    }
                if (!markerPresent) return null
            }

            // 1. PRIORITY: Exact Element ID match FIRST when still on the same screen!
            //    Never let a loose substring match override the AI's exact chosen `#elementId` with a different duplicate item!
            if (allowId && targetElementId != null) {
                val idNode = pool.firstOrNull { it.id == targetElementId }
                if (idNode != null) {
                    val editableOk = !requireEditable || idNode.isEditable || idNode.semanticCategory() == "INPUT" || idNode.isClickable
                    val nodeLabelLower = idNode.label.trim().lowercase()
                    val nodeViewIdLower = idNode.viewIdName.trim().lowercase()
                    val labelConsistent = cleanLabel.isBlank() ||
                        nodeLabelLower == cleanLabel ||
                        nodeLabelLower.contains(cleanLabel) ||
                        cleanLabel.contains(nodeLabelLower)
                    val viewIdConsistent = cleanViewId.isBlank() ||
                        nodeViewIdLower == cleanViewId ||
                        nodeViewIdLower.contains(cleanViewId)
                    if (editableOk && (labelConsistent || viewIdConsistent)) {
                        return idNode
                    }
                }
            }

            // 2. Combined exact View ID + Label match (disambiguates RecyclerView rows sharing identical viewId!)
            if (cleanViewId.isNotBlank() && cleanLabel.isNotBlank()) {
                pool.firstOrNull {
                    it.viewIdName.equals(cleanViewId, ignoreCase = true) &&
                        it.label.trim().equals(cleanLabel, ignoreCase = true) &&
                        (!requireEditable || it.isEditable || it.semanticCategory() == "INPUT")
                }?.let { return it }

                pool.firstOrNull {
                    it.viewIdName.equals(cleanViewId, ignoreCase = true) &&
                        it.label.lowercase().contains(cleanLabel) &&
                        (!requireEditable || it.isEditable || it.semanticCategory() == "INPUT")
                }?.let { return it }
            }

            // 3. Exact Label match (prefer interactive/editable controls over static headers!)
            if (cleanLabel.isNotBlank()) {
                pool.firstOrNull {
                    it.label.trim().equals(cleanLabel, ignoreCase = true) &&
                        (!requireEditable || it.isEditable || it.semanticCategory() == "INPUT") &&
                        (it.isClickable || it.isEditable || it.isCheckable || it.semanticCategory() != "TEXT")
                }?.let { return it }

                pool.firstOrNull {
                    it.label.trim().equals(cleanLabel, ignoreCase = true) &&
                        (!requireEditable || it.isEditable || it.semanticCategory() == "INPUT")
                }?.let { return it }
            }

            // 4. Exact View ID match (only if label wasn't contradicted or wasn't provided)
            if (cleanViewId.isNotBlank()) {
                val exactViewIdMatches = pool.filter {
                    it.viewIdName.equals(cleanViewId, ignoreCase = true) &&
                        (!requireEditable || it.isEditable || it.semanticCategory() == "INPUT")
                }
                if (exactViewIdMatches.size == 1) {
                    return exactViewIdMatches.first()
                }
                if (exactViewIdMatches.isNotEmpty() && cleanLabel.isBlank()) {
                    return exactViewIdMatches.first()
                }
            }

            // 5. Partial Label / Word-Overlap match on elements
            if (cleanLabel.isNotBlank() && cleanLabel.length >= 2) {
                pool.firstOrNull {
                    it.label.lowercase().contains(cleanLabel) &&
                        (!requireEditable || it.isEditable || it.semanticCategory() == "INPUT") &&
                        (it.isClickable || it.isEditable || it.isCheckable || it.semanticCategory() != "TEXT")
                }?.let { return it }

                pool.firstOrNull {
                    it.label.lowercase().contains(cleanLabel) &&
                        (!requireEditable || it.isEditable || it.semanticCategory() == "INPUT")
                }?.let { return it }

                val labelWords = cleanLabel.split(Regex("[\\s/•|,_-]+")).filter { it.length >= 3 }.toSet()
                if (labelWords.isNotEmpty()) {
                    pool.firstOrNull { el ->
                        (!requireEditable || el.isEditable || el.semanticCategory() == "INPUT") &&
                            labelWords.any { w -> el.label.lowercase().contains(w) }
                    }?.let { return it }
                }
            }

            // 6. Direct Element ID fallback if same screen and element still exists
            if (allowId && targetElementId != null) {
                pool.firstOrNull { it.id == targetElementId }?.let { return it }
            }

            // 7. For TYPE actions ONLY when neither elementId nor label/viewId was given
            if (requireEditable && targetElementId == null && cleanLabel.isBlank() && cleanViewId.isBlank()) {
                pool.firstOrNull { it.isEditable && it.isFocused }?.let { return it }
                pool.firstOrNull { it.isEditable || it.semanticCategory() == "INPUT" }?.let { return it }
            }

            return null
        }

        val currentSnap = captureScreenSnapshot()
        matchInSnapshot(currentSnap, allowId = allowSameScreenIdMatch)?.let { return it }

        // Do NOT blindly auto-scroll here — hand control straight back to Main AI so it inspects
        // the live screen and decides intentionally whether a single controlled scroll is needed.
        return null
    }

    private fun collectNonInteractiveDescendantTextParts(node: AccessibilityNodeInfo?, maxDepth: Int): List<String> {
        if (node == null || maxDepth < 0) return emptyList()
        val parts = mutableListOf<String>()
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (!child.isVisibleToUser) continue
            // Never swallow interactive children (avatars, ⋮ menus, subscribe/call/delete buttons)
            val childInteractive = child.isClickable ||
                child.isEditable ||
                child.isCheckable ||
                child.isLongClickable ||
                child.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_CLICK ||
                        it.id == AccessibilityNodeInfo.ACTION_SET_TEXT
                }
            if (childInteractive) continue

            val t = child.text?.toString()?.trim().orEmpty()
            val d = child.contentDescription?.toString()?.trim().orEmpty()
            if (t.isNotBlank()) parts.add(t)
            else if (d.isNotBlank()) parts.add(d)
            if (maxDepth > 0 && child.childCount > 0) {
                parts.addAll(collectNonInteractiveDescendantTextParts(child, maxDepth - 1))
            }
        }
        return parts.distinct()
    }

    /**
     * Closed-Loop Exact Click Engine:
     * - Brings off-screen or scrolled-slice targets into view.
     * - Refreshes nodeRef and verifies coordinate drift so stale scrolling nodes never click the wrong row.
     * - When `forcePhysicalTouch == false`, tries `ACTION_CLICK` first then falls back to `dispatchGesture` tap;
     *   when `forcePhysicalTouch == true`, tries unobstructed physical finger tap first then falls back to `ACTION_CLICK`.
     */
    suspend fun clickElementExact(elementId: Int, forcePhysicalTouch: Boolean = true): Boolean {
        var initialTarget = latestSnapshotElements[elementId] ?: run {
            captureScreenSnapshot()
            latestSnapshotElements[elementId]
        } ?: return false

        if (initialTarget.scrollSliceIndex != 0) {
            val broughtIntoView = scrollToBringFullPageElementIntoView(initialTarget)
            if (broughtIntoView != null) {
                initialTarget = broughtIntoView
            }
        }

        initialTarget.nodeRef.let { node ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching {
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
                }
            }
        }
        val resolvedTarget = resolveFreshTargetNodeAndHitPoint(initialTarget)
        val liveNode = resolvedTarget.first
        val tapX = resolvedTarget.second
        val tapY = resolvedTarget.third

        if (!forcePhysicalTouch && liveNode != null) {
            if (performNodeAndHierarchyActionClick(liveNode)) {
                return true
            }
        }

        val physicalTapOk = dispatchMasterPhysicalTapWithHudClearance(
            x = tapX,
            y = tapY,
            elementLabel = "[$elementId] ${initialTarget.label}"
        )
        if (physicalTapOk) {
            return true
        }

        if (liveNode != null) {
            Log.w(TAG, "MasterClick: Physical gesture was rejected on [$elementId] '${initialTarget.label}', falling back to ACTION_CLICK")
            return performNodeAndHierarchyActionClick(liveNode)
        }
        return false
    }

    private suspend fun scrollToBringFullPageElementIntoView(target: UiElementNode): UiElementNode? {
        val stepsNeeded = kotlin.math.abs(target.scrollSliceIndex).coerceIn(1, 30)
        val dir = if (target.scrollSliceIndex > 0) "DOWN" else "UP"
        Log.i(TAG, "Auto-Scrolling $dir x$stepsNeeded (${target.scrollDeltaPx}px) to bring full-page element [#${target.id} '${target.label}'] into live viewport")

        for (step in 1..stepsNeeded) {
            performScrollGesture(direction = dir, scrollSteps = 1)
            awaitUiEventOrChangeFast(140L)
            val liveSnap = captureScreenSnapshot()
            val matched = liveSnap.elements.firstOrNull { el ->
                !el.isBehindPopupLayer && (
                    (target.viewIdName.isNotBlank() && el.viewIdName.equals(target.viewIdName, ignoreCase = true) &&
                        (target.label.isBlank() || el.label.equals(target.label, ignoreCase = true))) ||
                        (target.label.isNotBlank() && el.label.trim().equals(target.label.trim(), ignoreCase = true))
                    )
            } ?: liveSnap.elements.firstOrNull { el ->
                !el.isBehindPopupLayer && target.label.length >= 3 && el.label.contains(target.label, ignoreCase = true)
            }
            if (matched != null) {
                return matched
            }
        }
        return null
    }

    /**
     * Refreshes the target AccessibilityNodeInfo and calculates the best inner visual tap point `(x, y)`.
     * Checks coordinate drift (> 45px) and label consistency so dynamic/scrolling screens never tap a wrong item.
     */
    private fun resolveFreshTargetNodeAndHitPoint(target: UiElementNode): Triple<AccessibilityNodeInfo?, Float, Float> {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        var activeNode: AccessibilityNodeInfo? = target.nodeRef
        val refreshedOk = runCatching { activeNode?.refresh() == true }.getOrDefault(false)
        val freshRect = Rect()
        val hasValidBounds = refreshedOk && activeNode != null && runCatching {
            activeNode.getBoundsInScreen(freshRect)
            freshRect.width() > 2 && freshRect.height() > 2 &&
                freshRect.centerX() in 1 until screenW &&
                freshRect.centerY() in 1 until screenH
        }.getOrDefault(false)
        val driftedTooFar = hasValidBounds && kotlin.math.hypot(
            (freshRect.centerX() - target.centerX).toDouble(),
            (freshRect.centerY() - target.centerY).toDouble()
        ) > 45.0

        if (!hasValidBounds || driftedTooFar) {
            val freshSnap = captureScreenSnapshot()
            val hasMeaningfulLabel = target.label.isNotBlank() && !target.label.startsWith("Icon/Button", ignoreCase = true)
            val bestLiveMatch = freshSnap.elements
                .filter { el ->
                    val labelMatch = hasMeaningfulLabel && el.label.equals(target.label, ignoreCase = true)
                    val viewIdMatch = target.viewIdName.isNotBlank() && el.viewIdName == target.viewIdName
                    if (hasMeaningfulLabel) {
                        labelMatch && (target.viewIdName.isBlank() || viewIdMatch)
                    } else {
                        viewIdMatch
                    }
                }
                .map { el ->
                    el to kotlin.math.hypot(
                        (el.centerX - target.centerX).toDouble(),
                        (el.centerY - target.centerY).toDouble()
                    )
                }
                .filter { (_, dist) -> dist <= 260.0 }
                .minByOrNull { it.second }
                ?.first

            if (bestLiveMatch != null) {
                activeNode = bestLiveMatch.nodeRef
                freshRect.set(bestLiveMatch.bounds)
            } else if (!hasValidBounds) {
                freshRect.set(target.bounds)
            }
        }

        val finalTapX = freshRect.exactCenterX().coerceIn(12f, (screenW - 12).toFloat())
        val finalTapY = freshRect.exactCenterY().coerceIn(12f, (screenH - 12).toFloat())
        return Triple(activeNode, finalTapX, finalTapY)
    }

    private suspend fun dispatchMasterPhysicalTapWithHudClearance(
        x: Float,
        y: Float,
        elementLabel: String
    ): Boolean {
        Log.i(TAG, "MasterClick: Dispatching crisp 52ms unobstructed physical finger tap @($x, $y) on $elementLabel")
        val marker = captureUiEventMarker()
        val tapDispatched = dispatchTapGesture(x, y, durationMs = 52L)
        if (!tapDispatched) {
            return false
        }

        awaitUiEventOrChangeFast(maxWaitMs = 65L, sinceEventMarker = marker)
        return true
    }

    private fun performNodeAndHierarchyActionClick(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        runCatching { node.refresh() }

        // 1. Check the node itself or its nearest clickable ancestor (up to 6 levels)
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            val canClick = current.isClickable ||
                current.isCheckable ||
                current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            if (canClick && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
            depth++
        }

        // 2. Check direct children if the wrapper itself delegated click handling downward
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val canClickChild = child.isClickable ||
                child.isCheckable ||
                child.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            if (canClickChild && child.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }
        return false
    }

    suspend fun longClickElementExact(elementId: Int): Boolean {
        var target = latestSnapshotElements[elementId] ?: return false
        if (target.scrollSliceIndex != 0) {
            scrollToBringFullPageElementIntoView(target)?.let { target = it }
        }
        val (liveNode, tapX, tapY) = resolveFreshTargetNodeAndHitPoint(target)
        val physicalLongOk = dispatchTapGesture(tapX, tapY, durationMs = 580L)
        if (physicalLongOk) {
            return true
        }
        return liveNode != null && liveNode.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
    }

    suspend fun longClickAtPoint(x: Float, y: Float, durationMs: Long = 580L): Boolean {
        return dispatchTapGesture(x, y, durationMs = durationMs.coerceIn(480L, 1600L))
    }

    /**
     * Exact Text Input + Clean IME Enter Trigger (Zero blind corner taps, zero double-clicks!):
     * Also auto-scrolls if `elementId` was selected from a full-page scrolled slice!
     */
    suspend fun typeTextExact(
        elementId: Int?,
        textToType: String,
        pressEnter: Boolean
    ): Boolean {
        if (latestSnapshotElements.isEmpty()) {
            captureScreenSnapshot()
        }
        var targetElement = elementId?.let { latestSnapshotElements[it] }
        if (targetElement != null && targetElement.scrollSliceIndex != 0) {
            scrollToBringFullPageElementIntoView(targetElement)?.let { targetElement = it }
        }
        var targetNode: AccessibilityNodeInfo? = targetElement?.nodeRef

        if (targetNode != null && !targetNode.isEditable &&
            !targetNode.className.toString().contains("EditText", ignoreCase = true)
        ) {
            val containerMarker = captureUiEventMarker()
            if (elementId != null) {
                clickElementExact(elementId)
            } else {
                performNodeAndHierarchyActionClick(targetNode)
            }
            awaitUiEventOrChangeFast(110L, sinceEventMarker = containerMarker)
            captureScreenSnapshot()
            // After clicking the target container, accept ONLY a genuinely focused editable field (never a random unrelated input!)
            targetNode = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: latestSnapshotElements.values.firstOrNull { it.isEditable && it.isFocused }?.nodeRef
                ?: if (latestSnapshotElements.values.count { it.isEditable } == 1) {
                    latestSnapshotElements.values.firstOrNull { it.isEditable }?.nodeRef
                } else {
                    null
                }
        }

        // Only auto-pick an editable node when AI did NOT specify an explicit elementId
        if (targetNode == null && elementId == null) {
            targetNode = findBestEditableNode()
        }

        if (targetNode == null) {
            return false
        }

        runCatching { targetNode.refresh() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            }
        }
        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (!targetNode.isFocused) {
            targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }

        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                textToType
            )
        }
        var setOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setOk && textToType.isNotEmpty()) {
            // Reliable fallback for WebView/Compose/custom inputs that ignore ACTION_SET_TEXT
            copyToPhoneClipboard("TapMind Input", textToType)
            delay(35L)
            setOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }

        if (pressEnter) {
            delay(25L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val imeSubmitted = targetNode.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                )
                if (!imeSubmitted) {
                    // Fallback: re-fetch active focused input in case setText re-created/focused an inner field
                    val refocused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    refocused?.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                    )
                }
            }
        }
        return setOk
    }

    fun getCurrentForegroundPackage(): String {
        val rootPkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        return rootPkg.ifBlank { lastKnownPackage }
    }

    private fun findBestEditableNode(): AccessibilityNodeInfo? {
        val currentElements = latestSnapshotElements.values
        val focusedEdit = currentElements.firstOrNull { it.isEditable && it.isFocused }
        if (focusedEdit != null) return focusedEdit.nodeRef

        val anyEdit = currentElements.firstOrNull { it.isEditable }
        if (anyEdit != null) return anyEdit.nodeRef

        return rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    }

    private fun findLargestScrollableNode(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        return findScrollableNodesSorted(root, preferHorizontal = false).firstOrNull()
    }

    private fun findScrollableNodesSorted(
        root: AccessibilityNodeInfo?,
        preferHorizontal: Boolean
    ): List<AccessibilityNodeInfo> {
        if (root == null) return emptyList()
        data class Candidate(val node: AccessibilityNodeInfo, val area: Int, val matchesAxis: Boolean, val hasExplicitScroll: Boolean)
        val found = mutableListOf<Candidate>()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24) return
            if (!node.isVisibleToUser) return
            val cls = node.className?.toString().orEmpty()
            val actionIds = node.actionList.map { it.id }.toSet()
            val hasExplicitScroll = node.isScrollable ||
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in actionIds ||
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in actionIds ||
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id in actionIds ||
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id in actionIds ||
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in actionIds ||
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in actionIds
            val looksScrollContainer = hasExplicitScroll ||
                cls.contains("RecyclerView", ignoreCase = true) ||
                cls.contains("ScrollView", ignoreCase = true) ||
                cls.contains("ListView", ignoreCase = true) ||
                cls.contains("WebView", ignoreCase = true) ||
                cls.contains("ViewPager", ignoreCase = true) ||
                cls.contains("NestedScrollView", ignoreCase = true)

            if (looksScrollContainer) {
                val r = Rect()
                node.getBoundsInScreen(r)
                val area = r.width().coerceAtLeast(0) * r.height().coerceAtLeast(0)
                if (r.width() > 80 && r.height() > 80 && area > 0) {
                    val isHorizClass = cls.contains("Horizontal", ignoreCase = true) ||
                        cls.contains("ViewPager", ignoreCase = true) ||
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in actionIds ||
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in actionIds
                    val isVertClass = cls.contains("Vertical", ignoreCase = true) ||
                        cls.contains("ScrollView", ignoreCase = true) && !cls.contains("Horizontal", ignoreCase = true) ||
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id in actionIds ||
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id in actionIds
                    val matchesAxis = if (preferHorizontal) isHorizClass else (isVertClass || !isHorizClass)
                    found.add(Candidate(node, area, matchesAxis, hasExplicitScroll))
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }

        walk(root, 0)
        return found
            .sortedWith(
                compareByDescending<Candidate> { it.matchesAxis }
                    .thenByDescending { it.hasExplicitScroll }
                    .thenByDescending { it.area }
            )
            .map { it.node }
    }

    private fun performDirectionalScrollActionOnNodes(
        nodes: List<AccessibilityNodeInfo>,
        dirUpper: String
    ): Boolean {
        val primaryActionId = when (dirUpper) {
            "UP" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
            "DOWN" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
            "LEFT" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
            "RIGHT" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
            else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        }
        val fallbackActionId = if (dirUpper == "UP" || dirUpper == "LEFT") {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        for (node in nodes.take(6)) {
            runCatching { node.refresh() }
            val ids = node.actionList.map { it.id }.toSet()
            if (primaryActionId in ids && runCatching { node.performAction(primaryActionId) }.getOrDefault(false)) {
                return true
            }
            if (fallbackActionId in ids && runCatching { node.performAction(fallbackActionId) }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    /**
     * AI-Controlled Reliable 4-Direction Scroll (`DOWN`, `UP`, `LEFT`, `RIGHT`):
     * - Uses a single smooth GestureDescription swipe (avoids OEM `continueStroke` cancellations on Android 12–16).
     * - Safely stays clear of edge-to-edge status & gesture navigation bars.
     * - Falls back cleanly across full-screen center swipe AND directional accessibility scroll actions on all scrollable containers.
     */
    suspend fun performScrollGesture(
        direction: String,
        scrollSteps: Int = 1,
        scrollPixels: Int? = null
    ): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(320f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(480f)
        val rawDir = direction.uppercase().trim()
        val dirUpper = when {
            rawDir.contains("UP") || rawDir == "BACKWARD" || rawDir == "TOP" -> "UP"
            rawDir.contains("LEFT") -> "LEFT"
            rawDir.contains("RIGHT") -> "RIGHT"
            else -> "DOWN"
        }
        val preferHorizontal = dirUpper == "LEFT" || dirUpper == "RIGHT"
        val stepsToRun = scrollSteps.coerceIn(1, 3)
        var anyMoved = false

        for (stepIdx in 0 until stepsToRun) {
            val activeRoot = rootInActiveWindow
            val candidates = findScrollableNodesSorted(activeRoot, preferHorizontal = preferHorizontal)
            val activeScrollable = candidates.firstOrNull()
            val containerRect = Rect().also { rect ->
                activeScrollable?.getBoundsInScreen(rect)
            }
            val hasValidContainer = containerRect.width() > 100 && containerRect.height() > 160
            val navSafeBottom = (h - 140f).coerceAtLeast(h * 0.78f)
            val statusSafeTop = 140f.coerceAtMost(h * 0.22f)
            val safeLeft = if (hasValidContainer) containerRect.left.toFloat().coerceIn(36f, w - 160f) else w * 0.12f
            val safeRight = if (hasValidContainer) containerRect.right.toFloat().coerceIn(safeLeft + 120f, w - 36f) else w * 0.88f
            val safeTop = if (hasValidContainer) containerRect.top.toFloat().coerceIn(statusSafeTop, navSafeBottom - 200f) else h * 0.20f
            val safeBottom = if (hasValidContainer) containerRect.bottom.toFloat().coerceIn(safeTop + 180f, navSafeBottom) else h * 0.80f

            val centerX = ((safeLeft + safeRight) * 0.5f).coerceIn(48f, w - 48f)
            val centerY = ((safeTop + safeBottom) * 0.5f).coerceIn(statusSafeTop + 40f, navSafeBottom - 40f)
            val viewportW = (safeRight - safeLeft).coerceAtLeast(140f)
            val viewportH = (safeBottom - safeTop).coerceAtLeast(200f)

            val spanV = minOf(
                if (scrollPixels != null && scrollPixels > 0) scrollPixels.toFloat().coerceIn(180f, viewportH * 0.78f) else viewportH * 0.68f,
                (safeBottom - safeTop - 56f).coerceAtLeast(160f)
            )
            val spanH = minOf(
                if (scrollPixels != null && scrollPixels > 0) scrollPixels.toFloat().coerceIn(140f, viewportW * 0.78f) else viewportW * 0.70f,
                (safeRight - safeLeft - 56f).coerceAtLeast(140f)
            )

            val (startX, startY, endX, endY) = when (dirUpper) {
                "UP" -> {
                    val sy = (centerY - spanV * 0.45f).coerceIn(safeTop + 28f, safeBottom - 160f)
                    val ey = (sy + spanV).coerceAtMost(safeBottom - 28f)
                    listOf(centerX, sy, centerX, ey)
                }
                "LEFT" -> {
                    // Scroll LEFT = reveal content to the right / swipe finger left OR match swipe intuition cleanly:
                    // Follow same convention as existing screen coordinates (RIGHT finger -> left content, LEFT finger -> right content).
                    val sx = (centerX + spanH * 0.45f).coerceIn(safeLeft + 140f, safeRight - 28f)
                    val ex = (sx - spanH).coerceAtLeast(safeLeft + 28f)
                    listOf(sx, centerY, ex, centerY)
                }
                "RIGHT" -> {
                    val sx = (centerX - spanH * 0.45f).coerceIn(safeLeft + 28f, safeRight - 140f)
                    val ex = (sx + spanH).coerceAtMost(safeRight - 28f)
                    listOf(sx, centerY, ex, centerY)
                }
                else -> {
                    val sy = (centerY + spanV * 0.45f).coerceIn(safeTop + 160f, safeBottom - 28f)
                    val ey = (sy - spanV).coerceAtLeast(safeTop + 28f)
                    listOf(centerX, sy, centerX, ey)
                }
            }

            val beforeFingerprint = latestSnapshotElements.values.take(30)
                .joinToString("|") { "${it.label}@${it.centerX / 16},${it.centerY / 16}" }
            val scrollMarker = captureUiEventMarker()

            // Strategy 1: Reliable single-stroke smooth drag inside detected scrollable container
            val gestureOk = dispatchZeroFlingControlledDrag(startX, startY, endX, endY)
            awaitUiEventOrChangeFast(160L, sinceEventMarker = scrollMarker)
            val afterSnap1 = captureScreenSnapshot()
            val afterFp1 = afterSnap1.elements.take(30)
                .joinToString("|") { "${it.label}@${it.centerX / 16},${it.centerY / 16}" }
            if (gestureOk && afterFp1 != beforeFingerprint) {
                anyMoved = true
                continue
            }

            // Strategy 2: Native directional Accessibility scroll actions across ALL matching scrollable nodes
            val actionMarker = captureUiEventMarker()
            val freshCandidates = findScrollableNodesSorted(rootInActiveWindow, preferHorizontal = preferHorizontal)
            val actionMoved = performDirectionalScrollActionOnNodes(freshCandidates, dirUpper)
            if (actionMoved) {
                awaitUiEventOrChangeFast(180L, sinceEventMarker = actionMarker)
                captureScreenSnapshot()
                anyMoved = true
                continue
            }

            // Strategy 3: Full-screen center swipe fallback (recovers when container bounds were stale or an inner pager swallowed the first drag)
            if (hasValidContainer) {
                val fsMarker = captureUiEventMarker()
                val fsCenterX = w * 0.5f
                val fsCenterY = h * 0.52f
                val (fsx, fsy, fex, fey) = when (dirUpper) {
                    "UP" -> listOf(fsCenterX, h * 0.28f, fsCenterX, h * 0.76f)
                    "LEFT" -> listOf(w * 0.82f, fsCenterY, w * 0.18f, fsCenterY)
                    "RIGHT" -> listOf(w * 0.18f, fsCenterY, w * 0.82f, fsCenterY)
                    else -> listOf(fsCenterX, h * 0.76f, fsCenterX, h * 0.28f)
                }
                val fsOk = dispatchCustomSwipeGesture(fsx, fsy, fex, fey, durationMs = 380L)
                awaitUiEventOrChangeFast(160L, sinceEventMarker = fsMarker)
                val afterSnap2 = captureScreenSnapshot()
                val afterFp2 = afterSnap2.elements.take(30)
                    .joinToString("|") { "${it.label}@${it.centerX / 16},${it.centerY / 16}" }
                if (fsOk && afterFp2 != beforeFingerprint) {
                    anyMoved = true
                    continue
                }
            }

            // Nothing moved on this step (likely reached end/edge of scrollable content)
            if (stepIdx > 0 || !gestureOk) break
            break
        }
        return anyMoved
    }

    suspend fun scrollToFindText(
        targetText: String,
        direction: String = "DOWN",
        maxSwipes: Int = 4
    ): UiElementNode? {
        val needle = targetText.trim()
        if (needle.isBlank()) return null

        fun matchElement(snap: ScreenUiSnapshot): UiElementNode? {
            return snap.elements.firstOrNull { el ->
                !el.isBehindPopupLayer && (
                    el.label.contains(needle, ignoreCase = true) ||
                        el.rawText.contains(needle, ignoreCase = true) ||
                        el.contentDesc.contains(needle, ignoreCase = true) ||
                        el.rowContext.contains(needle, ignoreCase = true)
                    )
            }
        }

        val initialSnap = captureScreenSnapshot()
        matchElement(initialSnap)?.let { return it }

        var lastFingerprint = initialSnap.elements.take(20).joinToString("|") { "${it.label}@${it.centerY / 16}" }
        val boundedSwipes = maxSwipes.coerceIn(1, 8)
        for (attempt in 1..boundedSwipes) {
            val moved = performScrollGesture(direction = direction, scrollSteps = 1)
            if (!moved) break
            awaitUiEventOrChangeFast(120L)
            val snap = captureScreenSnapshot()
            matchElement(snap)?.let { return it }
            val currentFingerprint = snap.elements.take(20).joinToString("|") { "${it.label}@${it.centerY / 16}" }
            if (currentFingerprint == lastFingerprint) {
                break
            }
            lastFingerprint = currentFingerprint
        }
        return null
    }

    /**
     * Dispatches a single reliable smooth drag stroke (380ms) with subtle tail hold path.
     * Avoids chained `continueStroke` calls which frequently cancel silently on Android 12–16 OEM skins.
     */
    private suspend fun dispatchZeroFlingControlledDrag(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float
    ): Boolean {
        val dm = resources.displayMetrics
        val maxW = (dm.widthPixels - 8).coerceAtLeast(16).toFloat()
        val maxH = (dm.heightPixels - 8).coerceAtLeast(16).toFloat()
        val sx = startX.coerceIn(8f, maxW)
        val sy = startY.coerceIn(8f, maxH)
        val ex = endX.coerceIn(8f, maxW)
        val ey = endY.coerceIn(8f, maxH)
        val dragPath = Path().apply {
            moveTo(sx, sy)
            // Smooth linear travel followed by slight deceleration tail inside a single stroke
            lineTo(sx + (ex - sx) * 0.92f, sy + (ey - sy) * 0.92f)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(dragPath, 0L, 420L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture, hideHudForGesture = true)
    }

    /**
     * Realistic Human Finger Tap (`durationMs = 110L` with sub-pixel finger contact vector)
     * with full WindowManager Top HUD detachment & SurfaceFlinger settle clearance so:
     * 1. Android 12–16 PermissionController & Chrome permission dialogs NEVER drop taps via `FLAG_WINDOW_IS_PARTIALLY_OBSCURED`.
     * 2. AI taps near the top of the screen NEVER hit TapMind's own Close (✖) or Pause (⏸) buttons.
     */
    suspend fun dispatchTapGesture(x: Float, y: Float, durationMs: Long = 52L): Boolean {
        val dm = resources.displayMetrics
        val safeX = x.coerceIn(10f, (dm.widthPixels - 10).toFloat())
        val safeY = y.coerceIn(10f, (dm.heightPixels - 10).toFloat())

        val path = Path().apply {
            moveTo(safeX, safeY)
            lineTo(
                (safeX + 0.5f).coerceAtMost((dm.widthPixels - 10).toFloat()),
                (safeY + 0.5f).coerceAtMost((dm.heightPixels - 10).toFloat())
            )
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture, hideHudForGesture = true)
    }

    fun performNavigateBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun performNavigateHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    suspend fun dispatchCustomSwipeGesture(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 320L
    ): Boolean {
        val dm = resources.displayMetrics
        val maxW = (dm.widthPixels - 8).coerceAtLeast(16).toFloat()
        val maxH = (dm.heightPixels - 8).coerceAtLeast(16).toFloat()
        val sx = startX.coerceIn(8f, maxW)
        val sy = startY.coerceIn(8f, maxH)
        val ex = endX.coerceIn(8f, maxW)
        val ey = endY.coerceIn(8f, maxH)
        val safeDur = durationMs.coerceIn(100L, 2500L)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDur)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture, hideHudForGesture = true)
    }

    fun performSystemGlobalKeyAction(rawKey: String): String {
        val key = rawKey.trim().uppercase()
        return when {
            key == "BACK" -> if (performGlobalAction(GLOBAL_ACTION_BACK)) "Pressed BACK" else "Failed BACK"
            key == "HOME" -> if (performGlobalAction(GLOBAL_ACTION_HOME)) "Pressed HOME" else "Failed HOME"
            key.contains("RECENT") || key.contains("OVERVIEW") || key.contains("APP_SWITCH") ->
                if (performGlobalAction(GLOBAL_ACTION_RECENTS)) "Opened Recents" else "Failed RECENTS"
            key.contains("QUICK") ->
                if (performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)) "Opened Quick Settings" else "Failed QUICK_SETTINGS"
            key.contains("DISMISS_NOTIF") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                if (performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)) "Closed Notification Shade" else "Failed DISMISS_NOTIFICATION_SHADE"
            key.contains("NOTIF") ->
                if (performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)) "Opened Notification Shade" else "Failed NOTIFICATIONS"
            key.contains("POWER") ->
                if (performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)) "Opened Power Dialog" else "Failed POWER_DIALOG"
            key.contains("SPLIT") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N ->
                if (performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)) "Toggled Split Screen" else "Failed SPLIT_SCREEN"
            key.contains("LOCK") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                if (performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)) "Locked Screen" else "Failed LOCK_SCREEN"
            key.contains("SCREENSHOT") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                if (performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)) "Captured Screenshot" else "Failed TAKE_SCREENSHOT"
            key.contains("ENTER") || key.contains("SUBMIT") || key.contains("SEARCH") || key == "GO" || key == "DONE" -> {
                val root = rootInActiveWindow
                val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                val imeOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && focused != null) {
                    focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    false
                }
                if (imeOk) {
                    "Pressed IME ENTER on focused input"
                } else {
                    "IME Enter unavailable — tap keyboard Search/Send button or use TYPE(pressEnter=true)"
                }
            }
            else -> "Unsupported key '$rawKey'"
        }
    }

    private suspend fun dispatchGestureAwait(
        gesture: GestureDescription,
        hideHudForGesture: Boolean = true
    ): Boolean {
        isAiDispatchingGesture = true
        val hudDetachedNow = if (hideHudForGesture) {
            OnScreenHudOverlay.setAllTemporarilyHiddenForClick(true) or
                TapMindScreenHighlightOverlay.setAllTemporarilyHidden(true)
        } else {
            false
        }
        return try {
            // Allow SurfaceFlinger 2 display frames to commit overlay window removal
            // so security-sensitive dialogs (Chrome & Android PermissionController) receive 100% unobstructed touches.
            if (hudDetachedNow) {
                delay(32L)
            } else if (hideHudForGesture) {
                delay(10L)
            }

            val deferred = CompletableDeferred<Boolean>()
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        lastAiGestureEndUptimeMs = android.os.SystemClock.uptimeMillis()
                        deferred.complete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        lastAiGestureEndUptimeMs = android.os.SystemClock.uptimeMillis()
                        deferred.complete(false)
                    }
                },
                null
            )
            val completedOk = if (!dispatched) {
                lastAiGestureEndUptimeMs = android.os.SystemClock.uptimeMillis()
                false
            } else {
                withTimeoutOrNull(2200L) { deferred.await() } ?: false
            }

            // Brief post-UP guard so InputDispatcher & target dialog OnClickListener commit unobstructed.
            if (hideHudForGesture && completedOk) {
                delay(38L)
            }
            completedOk
        } finally {
            lastAiGestureEndUptimeMs = android.os.SystemClock.uptimeMillis()
            isAiDispatchingGesture = false
            if (hideHudForGesture) {
                OnScreenHudOverlay.setAllTemporarilyHiddenForClick(false)
                TapMindScreenHighlightOverlay.setAllTemporarilyHidden(false)
            }
        }
    }

    companion object {
        private const val TAG = "TapMindAccessibility"

        private val _instance = MutableStateFlow<TapMindAccessibilityService?>(null)
        val instance: StateFlow<TapMindAccessibilityService?> = _instance.asStateFlow()

        @Volatile
        var isAiDispatchingGesture: Boolean = false
            private set

        @Volatile
        var lastAiGestureEndUptimeMs: Long = 0L
            private set

        /**
         * Returns true whenever AI is actively dispatching a synthetic touch/scroll gesture
         * OR within 380ms after an AI gesture completes, so `OnScreenHudOverlay` buttons
         * (`✖ Close`, `⏸ Pause`, `🎙️ Mic`) can NEVER be triggered by AI's own taps (e.g., when closing ads)!
         */
        fun isSyntheticAiTouchWindowActive(): Boolean {
            if (isAiDispatchingGesture) return true
            val elapsed = android.os.SystemClock.uptimeMillis() - lastAiGestureEndUptimeMs
            return lastAiGestureEndUptimeMs > 0L && elapsed in 0..380L
        }

        /**
         * Extracts 4 to 8 digit OTPs or verification codes (including hyphenated formats like
         * `G-482910`, `123-456`, `OTP: 591204`) from notification, SMS, or screen text.
         */
        fun extractOtpCodesFromText(text: String): List<String> {
            if (text.isBlank()) return emptyList()
            val hasOtpContext = Regex(
                "(?i)(otp|code|verif|pin|passcode|login|auth|security|one.?time|ओटीपी|कोड|सत्यापन)"
            ).containsMatchIn(text)

            val results = linkedSetOf<String>()

            // 1. Google/bank prefixed or hyphenated codes like G-482910 or 482-910
            Regex("\\b[A-Za-z]-(\\d{4,8})\\b").findAll(text).forEach { m ->
                results.add(m.groupValues[1])
            }
            if (hasOtpContext) {
                Regex("\\b(\\d{3})-(\\d{3})\\b").findAll(text).forEach { m ->
                    results.add(m.groupValues[1] + m.groupValues[2])
                }
            }

            // 2. Standard contiguous 4-8 digit codes
            Regex("\\b\\d{4,8}\\b").findAll(text).forEach { m ->
                val candidate = m.value
                val asInt = candidate.toIntOrNull()
                val looksLikeYear = candidate.length == 4 && asInt != null && asInt in 1990..2035
                if (!looksLikeYear || hasOtpContext) {
                    results.add(candidate)
                }
            }
            return results.toList()
        }
    }
}
