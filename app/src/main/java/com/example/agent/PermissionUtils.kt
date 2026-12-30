package com.example.agent

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object PermissionGateIds {
    const val MICROPHONE = "microphone"
    const val BLUETOOTH = "bluetooth"
    const val NOTIFICATIONS = "notifications"
    const val LOCATION = "location"
    const val ACCESSIBILITY = "accessibility"
    const val OVERLAY = "overlay"
    const val BATTERY = "battery"
    const val ASSISTANT = "assistant"
    const val WRITE_SETTINGS = "write_settings"
    const val DND_POLICY = "dnd_policy"
}

data class PermissionStatusReport(
    val isAccessibilityEnabled: Boolean,
    val isNotificationEnabled: Boolean,
    val isMicrophoneEnabled: Boolean,
    val isDefaultAssistantEnabled: Boolean,
    val isBluetoothEnabled: Boolean = true,
    val isLocationEnabled: Boolean = false,
    val isOverlayEnabled: Boolean = false,
    val isBatteryOptimizationIgnored: Boolean = false,
    val isWriteSettingsEnabled: Boolean = false,
    val isDndPolicyEnabled: Boolean = false
) {
    val allCoreGranted: Boolean
        get() = isAccessibilityEnabled && isNotificationEnabled && isMicrophoneEnabled

    val allGranted: Boolean
        get() = allCoreGranted && isDefaultAssistantEnabled && (isAccessibilityEnabled || isOverlayEnabled)

    val allRequiredPermissionsGranted: Boolean
        get() = isMicrophoneEnabled &&
            isBluetoothEnabled &&
            isNotificationEnabled &&
            isLocationEnabled &&
            isAccessibilityEnabled &&
            isOverlayEnabled &&
            isBatteryOptimizationIgnored &&
            isDefaultAssistantEnabled

    val allDirectApiPermissionsGranted: Boolean
        get() = isWriteSettingsEnabled && isDndPolicyEnabled

    val missingPermissionIds: Set<String>
        get() = buildSet {
            if (!isMicrophoneEnabled) add(PermissionGateIds.MICROPHONE)
            if (!isBluetoothEnabled) add(PermissionGateIds.BLUETOOTH)
            if (!isNotificationEnabled) add(PermissionGateIds.NOTIFICATIONS)
            if (!isLocationEnabled) add(PermissionGateIds.LOCATION)
            if (!isAccessibilityEnabled) add(PermissionGateIds.ACCESSIBILITY)
            if (!isOverlayEnabled) add(PermissionGateIds.OVERLAY)
            if (!isBatteryOptimizationIgnored) add(PermissionGateIds.BATTERY)
            if (!isDefaultAssistantEnabled) add(PermissionGateIds.ASSISTANT)
        }

    val missingDirectApiPermissionIds: Set<String>
        get() = buildSet {
            if (!isWriteSettingsEnabled) add(PermissionGateIds.WRITE_SETTINGS)
            if (!isDndPolicyEnabled) add(PermissionGateIds.DND_POLICY)
        }

    fun isGateSatisfied(skippedPermissionIds: Set<String>): Boolean =
        missingPermissionIds.all { it in skippedPermissionIds }

    val totalRequiredPermissionsCount: Int
        get() = 8

    val grantedRequiredPermissionsCount: Int
        get() = listOf(
            isMicrophoneEnabled,
            isBluetoothEnabled,
            isNotificationEnabled,
            isLocationEnabled,
            isAccessibilityEnabled,
            isOverlayEnabled,
            isBatteryOptimizationIgnored,
            isDefaultAssistantEnabled
        ).count { it }

    val missingRequiredPermissionsCount: Int
        get() = totalRequiredPermissionsCount - grantedRequiredPermissionsCount
}

object PermissionUtils {

    fun checkAllPermissions(context: Context): PermissionStatusReport {
        val appCtx = context.applicationContext ?: context
        val accessibilityOn = isAccessibilityServiceEnabled(appCtx)
        val notificationOn = isNotificationPermissionGranted(appCtx)
        val micOn = isMicrophonePermissionGranted(appCtx)
        val assistantOn = isDefaultAssistantEnabled(appCtx)
        val bluetoothOn = isBluetoothPermissionGranted(appCtx)
        val locationOn = isLocationPermissionGranted(appCtx)
        val overlayOn = isOverlayPermissionGranted(appCtx)
        val batteryUnrestricted = isBatteryOptimizationIgnored(appCtx)
        val writeSettingsOn = isWriteSettingsGranted(appCtx)
        val dndPolicyOn = isDndPolicyAccessGranted(appCtx)
        return PermissionStatusReport(
            isAccessibilityEnabled = accessibilityOn,
            isNotificationEnabled = notificationOn,
            isMicrophoneEnabled = micOn,
            isDefaultAssistantEnabled = assistantOn,
            isBluetoothEnabled = bluetoothOn,
            isLocationEnabled = locationOn,
            isOverlayEnabled = overlayOn,
            isBatteryOptimizationIgnored = batteryUnrestricted,
            isWriteSettingsEnabled = writeSettingsOn,
            isDndPolicyEnabled = dndPolicyOn
        )
    }

    fun isWriteSettingsGranted(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { Settings.System.canWrite(appCtx) }.getOrDefault(false)
        } else {
            true
        }
    }

    fun isDndPolicyAccessGranted(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            runCatching { nm?.isNotificationPolicyAccessGranted == true }.getOrDefault(false)
        } else {
            true
        }
    }

    fun buildWriteSettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    fun buildDndPolicySettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    fun openWriteSettingsDirect(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = buildWriteSettingsIntent(context)
            runCatching { context.startActivity(intent) }
                .onFailure { openAppDetailsSettings(context) }
        } else {
            openAppDetailsSettings(context)
        }
    }

    fun openDndPolicySettingsDirect(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = buildDndPolicySettingsIntent(context)
            runCatching { context.startActivity(intent) }
                .onFailure { openAppDetailsSettings(context) }
        } else {
            openAppDetailsSettings(context)
        }
    }

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = appCtx.getSystemService(PowerManager::class.java)
                ?: appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            runCatching { pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true }.getOrDefault(false)
        } else {
            true
        }
    }

    fun openBatteryOptimizationSettingsDirect(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+ has per-app "App battery usage" directly inside App Info (avoids confusing global "Not optimized" list)
            openAppDetailsSettings(context)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
                .onFailure { openAppDetailsSettings(context) }
        } else {
            openAppDetailsSettings(context)
        }
    }

    fun isOverlayPermissionGranted(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (runCatching { Settings.canDrawOverlays(appCtx) }.getOrDefault(false)) {
                return true
            }
            if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                return false
            }
            // Android 8–15 quirk: Settings.canDrawOverlays() can lag immediately after granting in Settings while AppOps is already MODE_ALLOWED
            runCatching {
                val appOps = appCtx.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                    ?: return@runCatching false
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    appOps.unsafeCheckOpNoThrow(
                        AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                        Process.myUid(),
                        appCtx.packageName
                    )
                } else {
                    appOps.checkOpNoThrow(
                        AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                        Process.myUid(),
                        appCtx.packageName
                    )
                }
                mode == AppOpsManager.MODE_ALLOWED
            }.getOrDefault(false)
        } else {
            true
        }
    }

    fun isBluetoothPermissionGranted(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isLocationPermissionGranted(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val fine = ContextCompat.checkSelfPermission(
            appCtx,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            appCtx,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        if (TapMindAccessibilityService.instance.value != null) {
            return true
        }
        val expectedComponent = ComponentName(appCtx, TapMindAccessibilityService::class.java)
        val managerEnabled = runCatching {
            val am = appCtx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            val enabledList = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .orEmpty()
            enabledList.any { info ->
                val svcInfo = info.resolveInfo?.serviceInfo ?: return@any false
                svcInfo.packageName == expectedComponent.packageName &&
                    svcInfo.name == expectedComponent.className
            }
        }.getOrDefault(false)
        if (managerEnabled) return true

        val enabledServices = runCatching {
            Settings.Secure.getString(
                appCtx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()

        return enabledServices.split(':')
            .mapNotNull { ComponentName.unflattenFromString(it.trim()) }
            .any {
                it.packageName.equals(expectedComponent.packageName, ignoreCase = true) &&
                    it.className.equals(expectedComponent.className, ignoreCase = true)
            }
    }

    fun isNotificationPermissionGranted(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED ||
                runCatching { NotificationManagerCompat.from(appCtx).areNotificationsEnabled() }.getOrDefault(false)
        } else {
            runCatching { NotificationManagerCompat.from(appCtx).areNotificationsEnabled() }.getOrDefault(true)
        }
    }

    fun isMicrophonePermissionGranted(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return ContextCompat.checkSelfPermission(
            appCtx,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isDefaultAssistantEnabled(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = appCtx.getSystemService(RoleManager::class.java)
            if (roleManager != null &&
                roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT) &&
                roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)
            ) {
                return true
            }
        }
        val currentAssistant = runCatching {
            Settings.Secure.getString(appCtx.contentResolver, "assistant")
        }.getOrNull().orEmpty()
        val currentVoiceService = runCatching {
            Settings.Secure.getString(appCtx.contentResolver, "voice_interaction_service")
        }.getOrNull().orEmpty()
        return currentAssistant.contains(appCtx.packageName, ignoreCase = true) ||
            currentVoiceService.contains(appCtx.packageName, ignoreCase = true)
    }

    fun createAssistantRoleRequestIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                return roleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
            }
        }
        return null
    }

    fun openBluetoothSettingsDirect(context: Context) {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { openAppDetailsSettings(context) }
    }

    fun openDefaultAssistantSettingsDirect(context: Context) {
        val voiceInputIntent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val defaultAppsIntent = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(voiceInputIntent)
        }.onFailure {
            runCatching {
                context.startActivity(defaultAppsIntent)
            }.onFailure {
                openAppDetailsSettings(context)
            }
        }
    }

    fun openAccessibilitySettingsDirect(context: Context) {
        val componentName = ComponentName(context, TapMindAccessibilityService::class.java).flattenToString()
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val bundle = Bundle()
            bundle.putString(":settings:fragment_args_key", componentName)
            putExtra(":settings:fragment_args_key", componentName)
            putExtra(":settings:show_fragment_args", bundle)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
    }

    fun openNotificationSettingsDirect(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            openAppDetailsSettings(context)
        }
    }

    fun openOverlaySettingsDirect(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
                .onFailure { openAppDetailsSettings(context) }
        } else {
            openAppDetailsSettings(context)
        }
    }

    fun getMissingLectureRecordingPermissions(
        context: Context,
        micSource: LectureMicSource
    ): List<String> {
        val missing = mutableListOf<String>()
        if (!isMicrophonePermissionGranted(context)) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !isNotificationPermissionGranted(context)
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            micSource == LectureMicSource.BAND_MIC &&
            !isBluetoothPermissionGranted(context)
        ) {
            missing.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        return missing
    }

    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
