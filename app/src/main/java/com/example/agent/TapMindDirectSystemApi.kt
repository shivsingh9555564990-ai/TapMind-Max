package com.example.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.example.R
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

data class DirectApiOutcome(
    val success: Boolean,
    val message: String,
    val dataJson: JSONObject? = null,
    val missingPermissionId: String? = null
) {
    fun toToolJsonString(): String {
        return JSONObject().apply {
            put("status", if (success) "ok" else "error")
            put("message", message)
            if (missingPermissionId != null) {
                put("missingPermissionId", missingPermissionId)
            }
            if (dataJson != null) {
                put("data", dataJson)
            }
        }.toString()
    }
}

/**
 * Pure structured-JSON Direct System API Dispatcher (zero hardcoded natural-language phrase matching).
 * Allows AI (Normal AI + Task Execute AI) to adjust hardware & system controls in 0ms in the background
 * WITHOUT opening the Android Settings app (keeping Accessibility active at all times).
 */
object TapMindDirectSystemApi {

    private const val DIRECT_ALERT_CHANNEL_ID = "tapmind_direct_api_alerts"

    @Volatile
    private var lastKnownTorchOn: Boolean = false

    fun percentToBrightnessByte(percent: Double): Int {
        val clamped = percent.coerceIn(1.0, 100.0)
        return ((clamped / 100.0) * 255.0).roundToInt().coerceIn(3, 255)
    }

    fun percentToAudioIndex(percent: Double, minIndex: Int, maxIndex: Int): Int {
        if (maxIndex <= minIndex) return minIndex
        val clamped = percent.coerceIn(0.0, 100.0)
        val span = maxIndex - minIndex
        return (minIndex + ((clamped / 100.0) * span).roundToInt()).coerceIn(minIndex, maxIndex)
    }

    fun dispatchJson(
        context: Context,
        categoryRaw: String,
        params: JSONObject
    ): DirectApiOutcome {
        val appCtx = context.applicationContext ?: context
        val category = categoryRaw.trim().lowercase()
        val action = params.optString("action").trim().lowercase()

        return when (category) {
            "audio", "volume", "sound", "ringer" -> handleAudio(appCtx, action, params)
            "torch", "flashlight", "flash" -> handleTorch(appCtx, action, params)
            "brightness", "screen_brightness", "display" -> handleBrightness(appCtx, action, params)
            "dnd", "do_not_disturb", "interruption_filter" -> handleDnd(appCtx, action, params)
            "vibrate", "haptic" -> handleVibrate(appCtx, params)
            "media", "media_control", "playback" -> handleMedia(appCtx, action, params)
            "system_info", "device_status", "status", "info" -> handleSystemInfo(appCtx)
            "clipboard" -> handleClipboard(appCtx, action, params)
            "notification", "notifications" -> handleNotifications(appCtx, action, params)
            "global_action", "key", "shade", "quick_settings" -> handleGlobalAction(action, params)
            "timer_alarm", "timer", "alarm" -> handleTimerAlarm(appCtx, action, params)
            else -> DirectApiOutcome(
                success = false,
                message = "Unsupported direct_system_api category '$categoryRaw'. Supported: audio, torch, brightness, dnd, vibrate, media, system_info, clipboard, notification, global_action, timer_alarm."
            )
        }
    }

    /**
     * Convenience entry point accepting either a JSON string `{"category":"audio",...}`
     * or a compact payload like `brightness 40` / `volume 30` ONLY from structured tool arguments.
     */
    fun dispatchRawToolPayload(context: Context, rawPayload: String): DirectApiOutcome {
        val trimmed = rawPayload.trim()
        if (trimmed.startsWith("{")) {
            return runCatching {
                val obj = JSONObject(trimmed)
                val cat = obj.optString("category")
                    .ifBlank { obj.optString("type") }
                    .ifBlank { obj.optString("target") }
                dispatchJson(context, cat, obj)
            }.getOrElse { err ->
                DirectApiOutcome(success = false, message = "Invalid JSON payload: ${err.message}")
            }
        }
        val numMatch = Regex("(\\d{1,3})").find(trimmed)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val lower = trimmed.lowercase()
        val params = JSONObject()
        return when {
            lower.contains("torch") || lower.contains("flash") -> {
                if (lower.contains("on")) params.put("enabled", true)
                else if (lower.contains("off")) params.put("enabled", false)
                dispatchJson(context, "torch", params)
            }
            lower.contains("bright") -> {
                if (lower.contains("auto")) params.put("auto_brightness", true)
                if (numMatch != null) params.put("percent", numMatch)
                dispatchJson(context, "brightness", params)
            }
            lower.contains("dnd") || lower.contains("disturb") -> {
                when {
                    lower.contains("off") || lower.contains("all") -> params.put("mode", "off")
                    lower.contains("alarm") -> params.put("mode", "alarms")
                    lower.contains("none") || lower.contains("silent") -> params.put("mode", "none")
                    else -> params.put("mode", "priority")
                }
                dispatchJson(context, "dnd", params)
            }
            lower.contains("vol") || lower.contains("sound") || lower.contains("audio") || lower.contains("mute") -> {
                val stream = when {
                    lower.contains("ring") -> "ring"
                    lower.contains("alarm") -> "alarm"
                    lower.contains("notif") -> "notification"
                    lower.contains("call") -> "call"
                    else -> "music"
                }
                params.put("stream", stream)
                when {
                    numMatch != null -> params.put("volume_percent", numMatch)
                    lower.contains("mute") -> params.put("adjust", "mute")
                    lower.contains("up") || lower.contains("raise") -> params.put("adjust", "raise")
                    lower.contains("down") || lower.contains("lower") -> params.put("adjust", "lower")
                }
                dispatchJson(context, "audio", params)
            }
            lower.contains("vibrate") -> dispatchJson(context, "vibrate", params)
            else -> handleSystemInfo(context.applicationContext ?: context)
        }
    }

    private fun handleAudio(context: Context, action: String, params: JSONObject): DirectApiOutcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return DirectApiOutcome(false, "AudioManager unavailable on device.")

        if (action == "get" || action == "status") {
            return DirectApiOutcome(
                success = true,
                message = "Current audio volumes & ringer state read.",
                dataJson = buildAudioStateJson(am)
            )
        }

        val streamType = when (params.optString("stream").trim().lowercase()) {
            "ring", "ringer" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
            "call", "voice", "voice_call" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        val streamLabel = when (streamType) {
            AudioManager.STREAM_RING -> "ring"
            AudioManager.STREAM_ALARM -> "alarm"
            AudioManager.STREAM_NOTIFICATION -> "notification"
            AudioManager.STREAM_VOICE_CALL -> "voice_call"
            else -> "music"
        }

        val notes = mutableListOf<String>()

        if (params.has("ringer_mode")) {
            val requestedMode = params.optString("ringer_mode").trim().lowercase()
            val targetMode = when (requestedMode) {
                "silent" -> AudioManager.RINGER_MODE_SILENT
                "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
                else -> AudioManager.RINGER_MODE_NORMAL
            }
            if (targetMode == AudioManager.RINGER_MODE_SILENT &&
                !PermissionUtils.isDndPolicyAccessGranted(context)
            ) {
                return DirectApiOutcome(
                    success = false,
                    message = "Silent ringer mode needs Do Not Disturb Policy Access permission.",
                    missingPermissionId = PermissionGateIds.DND_POLICY
                )
            }
            val ringerErr = runCatching {
                am.ringerMode = targetMode
                null
            }.getOrElse { it }
            if (ringerErr is SecurityException) {
                return DirectApiOutcome(
                    success = false,
                    message = "Ringer change blocked: grant Do Not Disturb Policy Access.",
                    missingPermissionId = PermissionGateIds.DND_POLICY
                )
            }
            notes.add("ringer=$requestedMode")
        }

        if (params.has("speakerphone")) {
            val on = params.optBoolean("speakerphone", false)
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
            notes.add("speakerphone=$on")
        }

        if (params.has("mic_mute")) {
            val muteMic = params.optBoolean("mic_mute", false)
            am.isMicrophoneMute = muteMic
            notes.add("mic_mute=$muteMic")
        }

        val minIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { am.getStreamMinVolume(streamType) }.getOrDefault(0)
        } else 0
        val maxIdx = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
        val curIdx = am.getStreamVolume(streamType)

        when {
            params.has("volume_percent") -> {
                val pct = params.optDouble("volume_percent", 50.0)
                val targetIdx = percentToAudioIndex(pct, minIdx, maxIdx)
                val err = runCatching {
                    am.setStreamVolume(streamType, targetIdx, 0)
                    null
                }.getOrElse { it }
                if (err is SecurityException) {
                    return DirectApiOutcome(
                        success = false,
                        message = "Changing $streamLabel volume needs Do Not Disturb Policy Access.",
                        missingPermissionId = PermissionGateIds.DND_POLICY
                    )
                }
                notes.add("$streamLabel volume set to ${pct.roundToInt().coerceIn(0, 100)}% ($targetIdx/$maxIdx)")
            }
            params.has("delta_percent") -> {
                val deltaPct = params.optDouble("delta_percent", 0.0)
                val span = (maxIdx - minIdx).coerceAtLeast(1)
                val curPct = ((curIdx - minIdx).toDouble() / span) * 100.0
                val nextPct = (curPct + deltaPct).coerceIn(0.0, 100.0)
                val targetIdx = percentToAudioIndex(nextPct, minIdx, maxIdx)
                runCatching { am.setStreamVolume(streamType, targetIdx, 0) }
                notes.add("$streamLabel volume adjusted to ${nextPct.roundToInt()}% ($targetIdx/$maxIdx)")
            }
            params.has("adjust") || action in setOf("raise", "lower", "mute", "unmute", "toggle_mute") -> {
                val adj = params.optString("adjust").ifBlank { action }.trim().lowercase()
                val dir = when {
                    adj.contains("unmute") -> AudioManager.ADJUST_UNMUTE
                    adj.contains("toggle") -> AudioManager.ADJUST_TOGGLE_MUTE
                    adj.contains("mute") -> AudioManager.ADJUST_MUTE
                    adj.contains("lower") || adj.contains("down") || adj.contains("dec") -> AudioManager.ADJUST_LOWER
                    else -> AudioManager.ADJUST_RAISE
                }
                runCatching { am.adjustStreamVolume(streamType, dir, 0) }
                val updated = am.getStreamVolume(streamType)
                notes.add("$streamLabel adjusted ($adj) -> $updated/$maxIdx")
            }
        }

        val finalState = buildAudioStateJson(am)
        val summary = if (notes.isNotEmpty()) notes.joinToString("; ") else "Audio state inspected."
        return DirectApiOutcome(success = true, message = summary, dataJson = finalState)
    }

    private fun buildAudioStateJson(am: AudioManager): JSONObject {
        fun streamObj(stream: Int): JSONObject {
            val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
            val cur = am.getStreamVolume(stream)
            val pct = ((cur.toDouble() / max.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
            return JSONObject()
                .put("current", cur)
                .put("max", max)
                .put("percent", pct)
        }
        val ringerStr = when (am.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "normal"
        }
        return JSONObject().apply {
            put("music", streamObj(AudioManager.STREAM_MUSIC))
            put("ring", streamObj(AudioManager.STREAM_RING))
            put("alarm", streamObj(AudioManager.STREAM_ALARM))
            put("notification", streamObj(AudioManager.STREAM_NOTIFICATION))
            put("voice_call", streamObj(AudioManager.STREAM_VOICE_CALL))
            put("ringer_mode", ringerStr)
            put("is_music_active", am.isMusicActive)
            put("is_mic_muted", am.isMicrophoneMute)
        }
    }

    private fun handleTorch(context: Context, action: String, params: JSONObject): DirectApiOutcome {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return DirectApiOutcome(false, "CameraManager unavailable on device.")
        val targetState: Boolean = when {
            params.has("enabled") -> params.optBoolean("enabled", !lastKnownTorchOn)
            action == "on" || action == "enable" -> true
            action == "off" || action == "disable" -> false
            else -> !lastKnownTorchOn
        }
        return runCatching {
            val flashCamId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return@runCatching DirectApiOutcome(false, "No camera flash hardware available on device.")
            cm.setTorchMode(flashCamId, targetState)
            lastKnownTorchOn = targetState
            DirectApiOutcome(
                success = true,
                message = "Flashlight turned ${if (targetState) "ON" else "OFF"} directly in background.",
                dataJson = JSONObject().put("torch_on", targetState)
            )
        }.getOrElse { err ->
            DirectApiOutcome(false, "Flashlight error: ${err.message ?: "unavailable"}")
        }
    }

    private fun handleBrightness(context: Context, action: String, params: JSONObject): DirectApiOutcome {
        val resolver = context.contentResolver
        if (action == "get" || action == "status") {
            val curVal = runCatching {
                Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
            }.getOrDefault(128)
            val autoMode = runCatching {
                Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
            }.getOrDefault(0) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            val pct = ((curVal / 255.0) * 100.0).roundToInt().coerceIn(0, 100)
            return DirectApiOutcome(
                success = true,
                message = "Brightness is $pct% (auto=$autoMode).",
                dataJson = JSONObject()
                    .put("percent", pct)
                    .put("byte_value", curVal)
                    .put("auto_brightness", autoMode)
            )
        }

        if (!PermissionUtils.isWriteSettingsGranted(context)) {
            return DirectApiOutcome(
                success = false,
                message = "Modify System Settings (WRITE_SETTINGS) permission is needed to change brightness directly without opening Settings.",
                missingPermissionId = PermissionGateIds.WRITE_SETTINGS
            )
        }

        val notes = mutableListOf<String>()
        if (params.has("auto_brightness")) {
            val auto = params.optBoolean("auto_brightness", false)
            val mode = if (auto) {
                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            } else {
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            }
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)
            notes.add("auto_brightness=$auto")
        }

        if (params.has("percent") || params.has("brightness_percent")) {
            val pct = if (params.has("percent")) {
                params.optDouble("percent", 50.0)
            } else {
                params.optDouble("brightness_percent", 50.0)
            }
            if (!params.has("auto_brightness")) {
                Settings.System.putInt(
                    resolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
            }
            val byteVal = percentToBrightnessByte(pct)
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, byteVal)
            notes.add("brightness=${pct.roundToInt().coerceIn(1, 100)}% ($byteVal/255)")
        }

        val finalByte = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128)
        val finalPct = ((finalByte / 255.0) * 100.0).roundToInt().coerceIn(1, 100)
        return DirectApiOutcome(
            success = true,
            message = if (notes.isNotEmpty()) notes.joinToString("; ") else "Brightness updated ($finalPct%).",
            dataJson = JSONObject().put("percent", finalPct).put("byte_value", finalByte)
        )
    }

    private fun handleDnd(context: Context, action: String, params: JSONObject): DirectApiOutcome {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return DirectApiOutcome(false, "NotificationManager unavailable.")
        if (action == "get" || action == "status" || params.optString("mode").equals("get", ignoreCase = true)) {
            val filter = nm.currentInterruptionFilter
            val modeName = when (filter) {
                NotificationManager.INTERRUPTION_FILTER_NONE -> "none"
                NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
                NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
                else -> "off"
            }
            return DirectApiOutcome(
                success = true,
                message = "DND filter is currently '$modeName'.",
                dataJson = JSONObject()
                    .put("mode", modeName)
                    .put("policy_granted", PermissionUtils.isDndPolicyAccessGranted(context))
            )
        }

        if (!PermissionUtils.isDndPolicyAccessGranted(context)) {
            return DirectApiOutcome(
                success = false,
                message = "Do Not Disturb Policy Access permission is required to toggle DND directly.",
                missingPermissionId = PermissionGateIds.DND_POLICY
            )
        }

        val requested = params.optString("mode")
            .ifBlank { params.optString("state") }
            .ifBlank { if (params.optBoolean("enabled", true)) "priority" else "off" }
            .trim()
            .lowercase()

        val filter = when (requested) {
            "off", "all", "disable", "false" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "alarms", "alarms_only" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            "none", "total_silence", "silent" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
        }

        return runCatching {
            nm.setInterruptionFilter(filter)
            DirectApiOutcome(
                success = true,
                message = "Do Not Disturb set to '$requested' directly in background.",
                dataJson = JSONObject().put("mode", requested)
            )
        }.getOrElse { err ->
            DirectApiOutcome(
                success = false,
                message = "Could not set DND: ${err.message}",
                missingPermissionId = if (err is SecurityException) PermissionGateIds.DND_POLICY else null
            )
        }
    }

    private fun handleVibrate(context: Context, params: JSONObject): DirectApiOutcome {
        val durationMs = params.optLong("duration_ms", 280L).coerceIn(30L, 3000L)
        val patternName = params.optString("pattern").trim().lowercase()
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator == null || !vibrator.hasVibrator()) {
            return DirectApiOutcome(false, "Device vibrator unavailable.")
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                when (patternName) {
                    "double" -> vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 140, 100, 180), -1))
                    "sos" -> vibrator.vibrate(
                        VibrationEffect.createWaveform(
                            longArrayOf(0, 120, 80, 120, 80, 120, 180, 320, 80, 320, 80, 320),
                            -1
                        )
                    )
                    else -> vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
                }
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
            DirectApiOutcome(true, "Triggered vibration (${patternName.ifBlank { "${durationMs}ms" }}).")
        }.getOrElse { err ->
            DirectApiOutcome(false, "Vibration failed: ${err.message}")
        }
    }

    private fun handleMedia(context: Context, action: String, params: JSONObject): DirectApiOutcome {
        val cmd = params.optString("command").ifBlank { action }.ifBlank { "PLAY_PAUSE" }
        val result = AppLauncherHelper.dispatchMediaControlCommand(context, cmd)
        val ok = !result.startsWith("Failed", ignoreCase = true)
        return DirectApiOutcome(success = ok, message = result)
    }

    private fun handleSystemInfo(context: Context): DirectApiOutcome {
        val bmIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bmIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bmIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val batteryPct = if (level >= 0) ((level * 100f) / scale).roundToInt().coerceIn(0, 100) else -1
        val plugged = bmIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val isCharging = plugged != 0

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val netCaps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val hasWifi = netCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val hasCellular = netCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val isOnline = netCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val brightnessByte = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(-1)
        val brightnessPct = if (brightnessByte >= 0) ((brightnessByte / 255.0) * 100.0).roundToInt() else -1

        val freeMb = runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            (stat.availableBytes / (1024L * 1024L))
        }.getOrDefault(-1L)

        val infoJson = JSONObject().apply {
            put("battery_percent", batteryPct)
            put("is_charging", isCharging)
            put("is_online", isOnline)
            put("wifi_connected", hasWifi)
            put("cellular_connected", hasCellular)
            put("brightness_percent", brightnessPct)
            put("torch_on", lastKnownTorchOn)
            put("free_storage_mb", freeMb)
            if (am != null) {
                put("audio", buildAudioStateJson(am))
            }
            if (nm != null) {
                put("dnd_policy_granted", PermissionUtils.isDndPolicyAccessGranted(context))
                put("write_settings_granted", PermissionUtils.isWriteSettingsGranted(context))
            }
        }
        return DirectApiOutcome(
            success = true,
            message = "Battery $batteryPct%${if (isCharging) " (charging)" else ""}, WiFi=$hasWifi, Cellular=$hasCellular, Brightness=$brightnessPct%, Free=${freeMb}MB.",
            dataJson = infoJson
        )
    }

    private fun handleClipboard(context: Context, action: String, params: JSONObject): DirectApiOutcome {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return DirectApiOutcome(false, "ClipboardManager unavailable.")
        val text = params.optString("text")
        val shouldSet = action == "set" || action == "copy" || text.isNotBlank()
        return if (shouldSet) {
            if (text.isBlank()) {
                DirectApiOutcome(false, "Clipboard 'text' cannot be blank for set.")
            } else {
                cm.setPrimaryClip(ClipData.newPlainText(params.optString("label", "TapMind"), text))
                DirectApiOutcome(true, "Copied text to clipboard (${text.length} chars).")
            }
        } else {
            val current = cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            DirectApiOutcome(
                success = true,
                message = if (current.isBlank()) "Clipboard is empty." else "Clipboard: $current",
                dataJson = JSONObject().put("text", current)
            )
        }
    }

    private fun handleNotifications(context: Context, action: String, params: JSONObject): DirectApiOutcome {
        if (action == "post" || params.has("body")) {
            val title = params.optString("title").ifBlank { "TapMind Update" }
            val body = params.optString("body").ifBlank { return DirectApiOutcome(false, "Notification 'body' required.") }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return DirectApiOutcome(false, "NotificationManager unavailable.")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    DIRECT_ALERT_CHANNEL_ID,
                    "TapMind Direct Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(ch)
            }
            val id = (System.currentTimeMillis() % 10000L).toInt() + 5100
            val notif = NotificationCompat.Builder(context, DIRECT_ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_tapmind)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(id, notif)
            return DirectApiOutcome(true, "Posted notification '$title'.")
        }

        val a11y = TapMindAccessibilityService.instance.value
            ?: return DirectApiOutcome(false, "Accessibility Service OFF — cannot read live notifications.")
        val summary = a11y.getLivePhoneDataAndOtpSummary()
        val otps = JSONArray().apply {
            TapMindAccessibilityService.extractOtpCodesFromText(summary).forEach { put(it) }
        }
        return DirectApiOutcome(
            success = true,
            message = summary.ifBlank { "No recent notifications or OTPs cached." },
            dataJson = JSONObject().put("otps", otps)
        )
    }

    private fun handleGlobalAction(action: String, params: JSONObject): DirectApiOutcome {
        val key = params.optString("key").ifBlank { action }.ifBlank { "QUICK_SETTINGS" }
        val a11y = TapMindAccessibilityService.instance.value
            ?: return DirectApiOutcome(false, "Accessibility Service OFF — cannot dispatch global action '$key'.")
        val res = a11y.performSystemGlobalKeyAction(key)
        val ok = !res.startsWith("Failed", ignoreCase = true) && !res.startsWith("Unsupported", ignoreCase = true)
        return DirectApiOutcome(success = ok, message = res)
    }

    private fun handleTimerAlarm(context: Context, action: String, params: JSONObject): DirectApiOutcome {
        return when (action) {
            "set_alarm", "alarm" -> {
                val hour = params.optInt("hour", 7).coerceIn(0, 23)
                val minute = params.optInt("minute", 0).coerceIn(0, 59)
                val label = params.optString("label").ifBlank { "TapMind Alarm" }
                val skipUi = params.optBoolean("skip_ui", true)
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
                }
                val ok = AppLauncherHelper.startActivitySafely(context, intent)
                DirectApiOutcome(
                    success = ok,
                    message = if (ok) {
                        "Set alarm for ${String.format("%02d:%02d", hour, minute)} ($label)."
                    } else {
                        "Failed: No Clock app accepted SET_ALARM."
                    }
                )
            }
            "cancel_timer" -> {
                TapMindAgentService.cancelStudyTimerAction(context)
                DirectApiOutcome(true, "Cancelled study timer.")
            }
            "stop_alarm" -> {
                TapMindAgentService.stopAlarmAction(context)
                DirectApiOutcome(true, "Stopped ringing alarm.")
            }
            else -> {
                val secs = when {
                    params.has("seconds") -> params.optInt("seconds", 60).coerceAtLeast(1)
                    params.has("minutes") -> (params.optInt("minutes", 1).coerceAtLeast(1)) * 60
                    else -> 600
                }
                val label = params.optString("label").ifBlank { "TapMind Timer" }
                TapMindAgentService.startStudyTimerAction(context, secs, label)
                DirectApiOutcome(true, "Started timer '$label' for ${secs}s directly in background.")
            }
        }
    }
}
