package com.example.agent

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent

object AppLauncherHelper {
    private const val TAG = "AppLauncherHelper"
    @Volatile
    private var lastTorchEnabled: Boolean = false

    private val BLOCKED_SETTINGS_PACKAGES = setOf(
        "com.android.settings",
        "com.samsung.android.settings",
        "com.miui.securitycenter",
        "com.coloros.safecenter",
        "com.oplus.safecenter",
        "com.vivo.permissionmanager",
        "com.huawei.systemmanager"
    )

    fun isBlockedSettingsTarget(raw: String?): Boolean {
        val lower = raw?.trim()?.lowercase().orEmpty()
        if (lower.isBlank()) return false
        val nameOnly = lower.substringBefore("(").trim()
        val pkgInside = if (lower.contains("(") && lower.contains(")")) {
            lower.substringAfterLast("(").substringBefore(")").trim()
        } else {
            lower
        }
        return nameOnly == "settings" ||
            nameOnly == "setting" ||
            nameOnly == "सेटिंग" ||
            nameOnly == "सेटिंग्स" ||
            nameOnly == "accessibility" ||
            nameOnly == "एक्सेसिबिलिटी" ||
            pkgInside in BLOCKED_SETTINGS_PACKAGES ||
            lower in BLOCKED_SETTINGS_PACKAGES ||
            lower.startsWith("com.android.settings")
    }

    fun isBlockedSettingsIntent(intentAction: String?): Boolean {
        val lower = intentAction?.trim()?.lowercase().orEmpty()
        return lower.startsWith("android.settings.") || lower.contains(".settings.")
    }

    fun toggleFlashlight(context: Context, enable: Boolean? = null): String {
        return runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return "Failed: CameraManager unavailable"
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val lensFacing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && lensFacing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "Failed: No flashlight hardware found"
            val targetState = enable ?: !lastTorchEnabled
            cm.setTorchMode(cameraId, targetState)
            lastTorchEnabled = targetState
            if (targetState) "Flashlight turned ON directly (no Settings opened)" else "Flashlight turned OFF directly (no Settings opened)"
        }.getOrElse { err ->
            "Failed to toggle flashlight directly: ${err.message}"
        }
    }

    // Canonical alias map for common English, Hinglish, and Devanagari app names
    private val commonAppPackages = mapOf(
        "youtube" to "com.google.android.youtube",
        "yt" to "com.google.android.youtube",
        "यूट्यूब" to "com.google.android.youtube",
        "युटुब" to "com.google.android.youtube",
        "youtube music" to "com.google.android.apps.youtube.music",
        "yt music" to "com.google.android.apps.youtube.music",
        "youtube studio" to "com.google.android.apps.youtube.creator",
        "yt studio" to "com.google.android.apps.youtube.creator",
        "chrome" to "com.android.chrome",
        "browser" to "com.android.chrome",
        "क्रोम" to "com.android.chrome",
        "ब्राउज़र" to "com.android.chrome",
        "google" to "com.google.android.googlequicksearchbox",
        "गूगल" to "com.google.android.googlequicksearchbox",
        "settings" to "com.android.settings",
        "setting" to "com.android.settings",
        "सेटिंग" to "com.android.settings",
        "सेटिंग्स" to "com.android.settings",
        "maps" to "com.google.android.apps.maps",
        "google maps" to "com.google.android.apps.maps",
        "मैप्स" to "com.google.android.apps.maps",
        "gmail" to "com.google.android.gm",
        "जीमेल" to "com.google.android.gm",
        "play store" to "com.android.vending",
        "google play store" to "com.android.vending",
        "playstore" to "com.android.vending",
        "प्ले स्टोर" to "com.android.vending",
        "whatsapp" to "com.whatsapp",
        "व्हाट्सएप" to "com.whatsapp",
        "whatsapp business" to "com.whatsapp.w4b",
        "wa business" to "com.whatsapp.w4b",
        "instagram" to "com.instagram.android",
        "insta" to "com.instagram.android",
        "इंस्टाग्राम" to "com.instagram.android",
        "facebook" to "com.facebook.katana",
        "fb" to "com.facebook.katana",
        "telegram" to "org.telegram.messenger",
        "spotify" to "com.spotify.music",
        "clock" to "com.google.android.deskclock",
        "alarm" to "com.google.android.deskclock",
        "calculator" to "com.google.android.calculator",
        "contacts" to "com.google.android.contacts",
        "phone" to "com.google.android.dialer",
        "dialer" to "com.google.android.dialer",
        "messages" to "com.google.android.apps.messaging",
        "photos" to "com.google.android.apps.photos",
        "gallery" to "com.google.android.apps.photos",
        "files" to "com.google.android.documentsui"
    )

    @Volatile
    private var packageMonitorRegistered = false

    @Volatile
    private var lastPackageChangeTimestamp = 0L

    @Volatile
    private var cachedFullAppsSummary: String? = null

    @Volatile
    private var cachedSnapshotTimestamp = 0L

    private fun ensurePackageChangeReceiverRegistered(context: Context) {
        if (packageMonitorRegistered) return
        synchronized(this) {
            if (packageMonitorRegistered) return
            runCatching {
                val appCtx = context.applicationContext
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addAction(Intent.ACTION_PACKAGE_CHANGED)
                    addDataScheme("package")
                }
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        lastPackageChangeTimestamp = System.currentTimeMillis()
                        cachedFullAppsSummary = null
                        Log.i(TAG, "Package change detected (${intent?.action}) — invalidated app list cache for auto-update")
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    appCtx.registerReceiver(receiver, filter)
                }
                packageMonitorRegistered = true
            }
        }
    }

    private fun bestLaunchContext(fallback: Context): Context {
        return TapMindAccessibilityService.instance.value ?: fallback
    }

    private fun canResolveIntent(context: Context, intent: Intent): Boolean {
        val pm = context.packageManager
        val resolved = runCatching { pm.resolveActivity(intent, 0) }.getOrNull()
        if (resolved != null) return true
        val list = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        return list.isNotEmpty()
    }

    internal fun startActivitySafely(context: Context, intent: Intent): Boolean {
        if (!canResolveIntent(context, intent)) {
            return false
        }
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        )
        val primaryCtx = bestLaunchContext(context)
        if (runCatching { primaryCtx.startActivity(intent); true }.getOrDefault(false)) {
            return true
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.onFailure { e ->
            Log.w(TAG, "startActivitySafely failed for $intent: ${e.message}")
        }.getOrDefault(false)
    }

    fun cleanAppNameQuery(raw: String): String {
        return raw.trim()
    }

    /**
     * Auto-Updated 100% Phone Installed Apps List (ZERO 45-app truncation, ZERO fake fallback list!):
     * Automatically refreshes whenever any app is installed, uninstalled, or updated,
     * and returns ALL launchable apps on the device with both display name and package name.
     */
    fun getInstalledAppsSummary(context: Context, forceRefresh: Boolean = false): String {
        ensurePackageChangeReceiverRegistered(context)
        val now = System.currentTimeMillis()
        val cached = cachedFullAppsSummary
        if (!forceRefresh &&
            cached != null &&
            cachedSnapshotTimestamp >= lastPackageChangeTimestamp &&
            (now - cachedSnapshotTimestamp) < 15_000L
        ) {
            return cached
        }

        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = runCatching {
            pm.queryIntentActivities(mainIntent, 0)
        }.getOrDefault(emptyList())

        val allEntries = resolveInfos.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isBlank() || pkg == context.packageName) return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrNull().orEmpty()
            val cleanLabel = label.ifBlank { pkg.substringAfterLast('.') }
            "$cleanLabel ($pkg)"
        }.distinct().sortedBy { it.lowercase() }

        val freshSummary = if (allEntries.isEmpty()) {
            "(No external launcher packages returned by PackageManager)"
        } else {
            allEntries.joinToString(", ")
        }
        cachedFullAppsSummary = freshSummary
        cachedSnapshotTimestamp = now
        return freshSummary
    }

    /**
     * Ultra-fast ON-DEMAND Installed App Lookup Skill (`check_installed_apps(query)`):
     * Lets AI query whether a specific app (or category/keyword) is installed on the phone and retrieve
     * its exact package name in ~1ms WITHOUT uploading 150-250 installed apps on every turn!
     */
    fun queryInstalledApps(context: Context, rawQuery: String): String {
        ensurePackageChangeReceiverRegistered(context)
        val q = rawQuery.trim()
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = runCatching {
            pm.queryIntentActivities(mainIntent, 0)
        }.getOrDefault(emptyList())

        val allApps = resolveInfos.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isBlank() || pkg == context.packageName) return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrNull().orEmpty()
                .ifBlank { pkg.substringAfterLast('.') }
            label to pkg
        }.distinctBy { it.second }.sortedBy { it.first.lowercase() }

        if (q.isBlank() || q.equals("all", ignoreCase = true) || q.equals("list", ignoreCase = true)) {
            val preview = allApps.take(45).joinToString(", ") { "${it.first} (${it.second})" }
            val extra = if (allApps.size > 45) " ... (+${allApps.size - 45} more; pass a specific app name to filter)" else ""
            return "INSTALLED_APPS (${allApps.size} total): $preview$extra"
        }

        val qLower = q.lowercase()
        val aliasPkg = commonAppPackages[qLower]
        val tokens = qLower.split(Regex("[\\s,;/]+")).filter { it.length >= 2 }

        val matches = allApps.filter { (label, pkg) ->
            val l = label.lowercase()
            val p = pkg.lowercase()
            (aliasPkg != null && p == aliasPkg) ||
                l.contains(qLower) ||
                p.contains(qLower) ||
                (tokens.isNotEmpty() && tokens.any { t -> l.contains(t) || p.contains(t) })
        }.take(15)

        return if (matches.isNotEmpty()) {
            "INSTALLED_MATCHES for '$q': " + matches.joinToString(", ") { "${it.first} (${it.second})" }
        } else {
            val aliasNote = if (aliasPkg != null) " (expected package: $aliasPkg)" else ""
            "NOT_INSTALLED: No installed app matching '$q'$aliasNote found on this phone. You can install it via Play Store or use Chrome/browser."
        }
    }

    /**
     * ON-DEMAND DEEP APP X-RAY & ZERO-CLICK APK MENU-TREE SCANNER:
     * Triggered ONLY for the specific app name(s) or package(s) requested by the AI (`requestDeepAppInfo` or `INSPECT_APP`).
     * Without clicking a single button on screen, inspects the installed APK via `PackageManager` + `getResourcesForApplication`:
     * - Exact package name, label, and version
     * - 3-Level Internal Screen & Menu Tree (Level 1: Settings/Main -> Level 2: Privacy/Account/Chats/Notifications -> Level 3: Inner Options like Read Receipts, Last Seen, Phone Input, OTP, Security)
     * - Real APK Resource View IDs (`R.id.*`) & Localized Option Labels (`R.string.*`) so Sub-Agents know 100% exact targets without guessing
     * - Exported internal Activities & Direct Intent actions (`OPEN_ACTIVITY` teleportation routes)
     */
    fun getDeepAppXRayInfo(context: Context, requestedAppsOrPackages: List<String>): String {
        val cleanRequests = requestedAppsOrPackages.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanRequests.isEmpty()) return ""

        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val launcherApps = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())

        return cleanRequests.mapNotNull { query ->
            val targetPkg = resolveExpectedPackage(query) ?: run {
                val qLower = query.lowercase()
                launcherApps.firstOrNull { info ->
                    val lbl = runCatching { info.loadLabel(pm).toString().trim().lowercase() }.getOrDefault("")
                    val pkg = info.activityInfo?.packageName?.lowercase().orEmpty()
                    lbl == qLower || pkg == qLower || lbl.contains(qLower) || pkg.contains(qLower)
                }?.activityInfo?.packageName
            }

            if (targetPkg.isNullOrBlank()) {
                "• Deep X-Ray for '$query': NOT INSTALLED on this phone."
            } else {
                val pkgInfo = runCatching {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(targetPkg, PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA)
                }.getOrNull()

                if (pkgInfo == null) {
                    "• Deep X-Ray for '$query' ($targetPkg): Package not installed."
                } else {
                    val appLabel = runCatching {
                        pkgInfo.applicationInfo?.let { pm.getApplicationLabel(it).toString().trim() }
                    }.getOrNull().orEmpty().ifBlank { query }
                    val version = pkgInfo.versionName ?: "unknown"

                    val allActivities = pkgInfo.activities
                        ?.filter { it.enabled }
                        ?.mapNotNull { it.name }
                        ?.distinct()
                        .orEmpty()

                    val exportedActivities = pkgInfo.activities
                        ?.filter { it.exported && it.enabled }
                        ?.mapNotNull { it.name }
                        ?.distinct()
                        .orEmpty()

                    // Categorize all APK Activities into a 3-Level Internal Menu & Screen Tree (uncut)
                    val level1TopScreens = allActivities.filter { name ->
                        val s = name.substringAfterLast('.').lowercase()
                        s.contains("settings") || s.contains("main") || s.contains("home") ||
                            s.contains("search") || s.contains("login") || s.contains("register") ||
                            s.contains("registration") || s.contains("welcome") || s.contains("eula")
                    }.map { it.substringAfterLast('.') }.distinct()

                    val level2SubMenus = allActivities.filter { name ->
                        val s = name.substringAfterLast('.').lowercase()
                        s.contains("privacy") || s.contains("account") || s.contains("chat") ||
                            s.contains("notification") || s.contains("storage") || s.contains("datausage") ||
                            s.contains("security") || s.contains("profile") || s.contains("backup") ||
                            s.contains("help") || s.contains("language") || s.contains("permission")
                    }.map { it.substringAfterLast('.') }.distinct()

                    val level3DeepOptions = allActivities.filter { name ->
                        val s = name.substringAfterLast('.').lowercase()
                        s.contains("lastseen") || s.contains("readreceipt") || s.contains("twostep") ||
                            s.contains("applock") || s.contains("fingerprint") || s.contains("biometric") ||
                            s.contains("block") || s.contains("wallpaper") || s.contains("theme") ||
                            s.contains("phone") || s.contains("verify") || s.contains("otp") ||
                            s.contains("sms") || s.contains("password") || s.contains("passkey") ||
                            s.contains("status") || s.contains("about") || s.contains("timer")
                    }.map { it.substringAfterLast('.') }.distinct()

                    val (verifiedResourceViewIds, verifiedLocalizedMenuLabels) =
                        probeApkResourcesForMenuTree(pm, targetPkg)

                    val supportsActionSearch = canResolveIntent(
                        context,
                        Intent(Intent.ACTION_SEARCH).apply { setPackage(targetPkg) }
                    )
                    val supportsActionSend = canResolveIntent(
                        context,
                        Intent(Intent.ACTION_SEND).apply {
                            setPackage(targetPkg)
                            type = "text/plain"
                        }
                    )
                    val supportsViewWeb = canResolveIntent(
                        context,
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com")).apply {
                            setPackage(targetPkg)
                        }
                    )

                    val capabilities = buildList {
                        if (supportsActionSearch) add("Direct ACTION_SEARCH")
                        if (supportsActionSend) add("Direct ACTION_SEND (text/share)")
                        if (supportsViewWeb) add("Direct URL ACTION_VIEW")
                    }.ifEmpty { listOf("Standard Launcher + Exported Activities") }

                    buildString {
                        append("• Deep APK X-Ray & 3-Level Menu Tree [$appLabel | package=$targetPkg | v$version]:\n")
                        append("  - Direct Capabilities: ${capabilities.joinToString(", ")}\n")
                        if (level1TopScreens.isNotEmpty()) {
                            append("  - Level 1 (Main & Settings Screens): ${level1TopScreens.joinToString(", ")}\n")
                        }
                        if (level2SubMenus.isNotEmpty()) {
                            append("  - Level 2 (Inside Settings / Sub-Menus): ${level2SubMenus.joinToString(", ")}\n")
                        }
                        if (level3DeepOptions.isNotEmpty()) {
                            append("  - Level 3 (Inner Options & Input Pages): ${level3DeepOptions.joinToString(", ")}\n")
                        }
                        if (verifiedResourceViewIds.isNotEmpty()) {
                            append("  - Verified APK Internal View IDs (R.id.* for Sub-Agents): ${verifiedResourceViewIds.joinToString(", ")}\n")
                        }
                        if (verifiedLocalizedMenuLabels.isNotEmpty()) {
                            append("  - Verified APK Menu Option Labels (R.string.*): ${verifiedLocalizedMenuLabels.joinToString(", ")}\n")
                        }
                        if (exportedActivities.isNotEmpty()) {
                            append("  - Exported Teleport Screens (OPEN_ACTIVITY): ${exportedActivities.joinToString(", ")}")
                        }
                    }.trim()
                }
            }
        }.joinToString("\n")
    }

    /**
     * Probes the installed APK's compiled resource table (`resources.arsc`) without root or opening the app
     * to discover real internal View IDs (`R.id.*`) and localized Menu/Option strings (`R.string.*`).
     */
    private fun probeApkResourcesForMenuTree(
        pm: PackageManager,
        targetPkg: String
    ): Pair<List<String>, List<String>> {
        val appRes = runCatching { pm.getResourcesForApplication(targetPkg) }.getOrNull()
            ?: return emptyList<String>() to emptyList()

        val candidateViewIdKeys = listOf(
            "settings", "menu_settings", "action_settings", "privacy", "account", "chats",
            "notifications", "storage", "security", "help", "profile", "avatar",
            "read_receipts", "last_seen", "fingerprint", "app_lock", "two_step_verification",
            "registration_phone", "phone_number", "phone", "country_code", "verify_sms_code_input",
            "otp", "code", "next", "next_button", "continue_button", "eula_accept", "agree_button",
            "allow", "permission_allow_button", "search", "search_src_text", "search_box", "url_bar",
            "menuitem_search", "fab", "send", "entry"
        )

        val candidateStringKeys = listOf(
            "settings", "settings_privacy", "settings_account", "settings_chat", "settings_notifications",
            "settings_data_usage", "settings_security", "settings_help", "privacy_settings",
            " privacy", "account", "chats", "notifications", "storage_and_data",
            "read_receipts", "last_seen", "profile_photo", "about", "status", "groups",
            "blocked_contacts", "fingerprint_lock", "app_language", "two_step_verification",
            "register_phone_your_number", "enter_phone_number", "next", "agree_and_continue", "continue_text"
        )

        val foundViewIds = mutableListOf<String>()
        for (idKey in candidateViewIdKeys) {
            val resId = runCatching { appRes.getIdentifier(idKey, "id", targetPkg) }.getOrDefault(0)
            if (resId != 0) {
                foundViewIds.add(idKey)
            }
        }

        val foundStrings = mutableListOf<String>()
        for (strKey in candidateStringKeys) {
            val cleanKey = strKey.trim()
            val resId = runCatching { appRes.getIdentifier(cleanKey, "string", targetPkg) }.getOrDefault(0)
            if (resId != 0) {
                val localizedVal = runCatching { appRes.getString(resId).trim() }.getOrNull()
                if (!localizedVal.isNullOrBlank() && localizedVal.length <= 45) {
                    foundStrings.add("\"$localizedVal\" ($cleanKey)")
                }
            }
        }

        return foundViewIds.distinct() to foundStrings.distinct()
    }

    /**
     * Direct Screen / Activity / Intent Teleportation (`OPEN_ACTIVITY`):
     * Launches a specific internal exported Activity or direct Intent (`ACTION_SEARCH`, `ACTION_SEND`, `Settings.*`, or URI)
     * in 1 step (0.2s) without navigating through intermediate screens.
     */
    fun launchDirectActivityOrIntent(
        context: Context,
        appNameOrPackage: String?,
        activityName: String?,
        intentAction: String?,
        queryOrText: String?,
        dataUri: String?
    ): String {
        val resolvedPkg = appNameOrPackage?.takeIf { it.isNotBlank() }?.let {
            resolveExpectedPackage(it) ?: findInstalledPackageByName(context, it) ?: it.trim()
        }

        // STRICT GUARD: Never open Android Settings app from AI (prevents Accessibility auto-off)
        if (isBlockedSettingsTarget(appNameOrPackage) ||
            isBlockedSettingsTarget(resolvedPkg) ||
            isBlockedSettingsIntent(intentAction)
        ) {
            return "Blocked: Opening Settings app is disabled to keep Accessibility ON. Use KEY_PRESS('QUICK_SETTINGS'), MEDIA_CONTROL, or DEVICE_UTILITY('torch_on'/'torch_off') instead."
        }

        // 1. Direct explicit ComponentName launch (Package + Exported Activity)
        if (!resolvedPkg.isNullOrBlank() && !activityName.isNullOrBlank()) {
            val fullActivity = if (activityName.startsWith(".")) {
                "$resolvedPkg$activityName"
            } else {
                activityName.trim()
            }
            val compIntent = Intent(intentAction?.takeIf { it.isNotBlank() } ?: Intent.ACTION_MAIN).apply {
                component = ComponentName(resolvedPkg, fullActivity)
                if (!dataUri.isNullOrBlank()) {
                    data = Uri.parse(dataUri)
                }
                if (!queryOrText.isNullOrBlank()) {
                    putExtra("query", queryOrText)
                    putExtra(Intent.EXTRA_TEXT, queryOrText)
                }
            }
            if (startActivitySafely(context, compIntent)) {
                return "Teleported directly to $resolvedPkg/$fullActivity"
            }
        }

        // 2. Direct Intent Action (e.g., ACTION_SEARCH, ACTION_DELETE, etc.)
        if (!intentAction.isNullOrBlank()) {
            val actionIntent = Intent(intentAction.trim()).apply {
                if (!resolvedPkg.isNullOrBlank()) {
                    setPackage(resolvedPkg)
                }
                if (!dataUri.isNullOrBlank()) {
                    data = Uri.parse(dataUri)
                }
                if (!queryOrText.isNullOrBlank()) {
                    putExtra("query", queryOrText)
                    putExtra(Intent.EXTRA_TEXT, queryOrText)
                }
            }
            if (startActivitySafely(context, actionIntent)) {
                return "Launched direct intent '$intentAction' (${resolvedPkg ?: "system"})"
            }
        }

        // 3. Fallback to standard app launch ONLY if no explicit activity/intent was requested, or clearly report that direct activity failed
        if (!appNameOrPackage.isNullOrBlank() && launchAppByNameOrPackage(context, appNameOrPackage)) {
            return if (!activityName.isNullOrBlank() || !intentAction.isNullOrBlank()) {
                "Direct activity '${activityName ?: intentAction}' unavailable — opened main app '$appNameOrPackage' instead (navigate on screen)"
            } else {
                "Launched $appNameOrPackage"
            }
        }

        return "Failed to launch direct activity/intent (${appNameOrPackage ?: ""} / ${activityName ?: intentAction ?: ""})"
    }

    private fun findInstalledPackageByName(context: Context, nameOrPackage: String): String? {
        val clean = nameOrPackage.trim().substringBefore("(").trim().lowercase()
        if (clean.isBlank()) return null
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())
        return apps.firstOrNull { info ->
            val label = runCatching { info.loadLabel(pm).toString().trim().lowercase() }.getOrDefault("")
            val pkg = info.activityInfo?.packageName?.lowercase().orEmpty()
            label == clean || pkg == clean
        }?.activityInfo?.packageName ?: apps.firstOrNull { info ->
            val label = runCatching { info.loadLabel(pm).toString().trim().lowercase() }.getOrDefault("")
            clean.length >= 3 && (label.startsWith(clean) || containsWholeAlias(label, clean))
        }?.activityInfo?.packageName
    }

    fun resolveExpectedPackage(nameOrPackage: String): String? {
        val rawLower = nameOrPackage.trim().lowercase()
        if (rawLower.isBlank()) return null

        // 1. Check if input contains package in parentheses like "WhatsApp (com.whatsapp)"
        if (rawLower.contains("(") && rawLower.contains(")")) {
            val insideParens = rawLower.substringAfterLast("(").substringBefore(")").trim()
            if (insideParens.contains(".") && !insideParens.contains(" ")) {
                return insideParens
            }
        }

        // 2. If input is already a valid package name (contains dot, no spaces), return it directly
        if (rawLower.contains('.') && !rawLower.contains(' ')) {
            return rawLower
        }

        // 3. Exact match only against canonical alias map (never hijack multi-word names like "YouTube Music" or "Google Settings"!)
        val strippedLabel = rawLower.substringBefore("(").trim()
        return commonAppPackages[rawLower] ?: commonAppPackages[strippedLabel]
    }

    fun isBrowserPackage(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return lower.contains("chrome") ||
            lower.contains("browser") ||
            lower.contains("webview") ||
            lower.contains("firefox") ||
            lower.contains("brave") ||
            lower.contains("opera") ||
            lower.contains("edge")
    }

    fun isTargetAppAlreadyOpen(currentForegroundPackage: String, targetNameOrPackage: String): Boolean {
        if (currentForegroundPackage.isBlank()) return false
        val cleaned = targetNameOrPackage.trim()
        if (currentForegroundPackage.equals(cleaned, ignoreCase = true)) {
            return true
        }
        val expected = resolveExpectedPackage(targetNameOrPackage)
        if (expected != null && currentForegroundPackage.equals(expected, ignoreCase = true)) {
            return true
        }
        return false
    }

    fun isPackageInstalled(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val pm = context.packageManager
        val launchIntent = runCatching { pm.getLaunchIntentForPackage(packageName) }.getOrNull()
        if (launchIntent != null) return true
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setPackage(packageName)
        }
        val activities = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())
        return activities.isNotEmpty()
    }

    fun isPlayStoreInstalled(context: Context): Boolean {
        return isPackageInstalled(context, "com.android.vending")
    }

    internal fun containsWholeAlias(textLower: String, aliasLower: String): Boolean {
        if (aliasLower.isBlank()) return false
        val pattern = Regex("(^|[\\s.,!?\"'])${Regex.escape(aliasLower)}($|[\\s.,!?\"'])")
        return pattern.containsMatchIn(textLower)
    }

    fun launchAppByNameOrPackage(context: Context, nameOrPackage: String): Boolean {
        val rawQuery = nameOrPackage.trim()
        if (rawQuery.isBlank()) return false
        val lowerRaw = rawQuery.lowercase()
        val cleanNameOnly = lowerRaw.substringBefore("(").trim()

        // Guard: Never treat TapMind itself as an external app target
        if (lowerRaw == context.packageName.lowercase() || lowerRaw == "tapmind" || lowerRaw == "टैपमाइंड") {
            return false
        }

        // STRICT GUARD: Never open Android Settings app from AI (prevents Accessibility auto-off)
        if (isBlockedSettingsTarget(rawQuery)) {
            Log.w(TAG, "Blocked AI attempt to open Settings app: '$rawQuery'")
            return false
        }

        if (cleanNameOnly == "camera" || cleanNameOnly == "कैमरा") {
            val camIntent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            if (startActivitySafely(context, camIntent)) {
                return true
            }
        }

        val pm = context.packageManager

        // 1. If query explicitly includes a package in parentheses "App (com.pkg)" or is a direct package name "com.pkg", launch that exact package FIRST
        val explicitPkg = when {
            lowerRaw.contains("(") && lowerRaw.contains(")") -> {
                lowerRaw.substringAfterLast("(").substringBefore(")").trim().takeIf { it.contains(".") && !it.contains(" ") }
            }
            lowerRaw.contains(".") && !lowerRaw.contains(" ") -> lowerRaw
            else -> null
        }
        if (explicitPkg != null && explicitPkg != context.packageName.lowercase()) {
            if (launchPackageDirectOrByComponent(context, explicitPkg)) {
                Log.i(TAG, "Launched explicit package '$explicitPkg' for query '$rawQuery'")
                return true
            }
        }

        // 2. Check exact canonical alias map (instant O(1) package launch before full launcher scan)
        val mappedPkg = resolveExpectedPackage(rawQuery)
        if (mappedPkg != null && mappedPkg != context.packageName && mappedPkg != explicitPkg) {
            if (launchPackageDirectOrByComponent(context, mappedPkg)) {
                Log.i(TAG, "Launched canonical package '$mappedPkg' directly for query '$rawQuery'")
                return true
            }
        }

        // 3. Search REAL installed launcher activities by EXACT label or package match
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())
            .filter { it.activityInfo?.packageName != context.packageName }

        val exactInstalledMatch = apps.firstOrNull { info ->
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault("")
            val pkg = info.activityInfo?.packageName.orEmpty()
            label.equals(rawQuery, ignoreCase = true) ||
                label.equals(cleanNameOnly, ignoreCase = true) ||
                pkg.equals(rawQuery, ignoreCase = true)
        }
        if (exactInstalledMatch != null) {
            val pkg = exactInstalledMatch.activityInfo.packageName
            val activityName = exactInstalledMatch.activityInfo.name
            if (launchPackageDirectOrByComponent(context, pkg, activityName)) {
                Log.i(TAG, "Launched exact installed app '$pkg/$activityName' for query '$rawQuery'")
                return true
            }
        }

        // 4. Ranked smart match across installed apps (whole-word and prefix priority, sorted by closest label length)
        if (cleanNameOnly.length >= 2) {
            val rankedCandidate = apps.mapNotNull { info ->
                val label = runCatching { info.loadLabel(pm).toString().trim().lowercase() }.getOrDefault("")
                val pkg = info.activityInfo?.packageName?.lowercase().orEmpty()
                val pkgTail = pkg.substringAfterLast('.')
                val score = when {
                    label == cleanNameOnly -> 1000
                    containsWholeAlias(label, cleanNameOnly) && label.startsWith(cleanNameOnly) -> 500 - label.length
                    containsWholeAlias(label, cleanNameOnly) -> 400 - label.length
                    cleanNameOnly.length >= 3 && label.startsWith(cleanNameOnly) -> 300 - label.length
                    cleanNameOnly.length >= 3 && pkgTail == cleanNameOnly -> 250
                    cleanNameOnly.length >= 4 && label.contains(cleanNameOnly) -> 150 - label.length
                    cleanNameOnly.length >= 4 && !cleanNameOnly.contains(' ') && pkgTail.contains(cleanNameOnly) -> 80
                    else -> -1
                }
                if (score > 0) info to score else null
            }.maxByOrNull { it.second }?.first

            if (rankedCandidate != null) {
                val pkg = rankedCandidate.activityInfo.packageName
                val activityName = rankedCandidate.activityInfo.name
                if (launchPackageDirectOrByComponent(context, pkg, activityName)) {
                    Log.i(TAG, "Launched ranked installed app '$pkg/$activityName' for query '$rawQuery'")
                    return true
                }
            }
        }

        return false
    }

    private fun launchPackageDirectOrByComponent(
        context: Context,
        packageName: String,
        explicitActivityName: String? = null
    ): Boolean {
        if (isBlockedSettingsTarget(packageName)) {
            Log.w(TAG, "Blocked direct package launch for Settings: '$packageName'")
            return false
        }
        val pm = context.packageManager

        val launchIntent = runCatching { pm.getLaunchIntentForPackage(packageName) }.getOrNull()
        if (launchIntent != null && startActivitySafely(context, launchIntent)) {
            return true
        }

        if (!explicitActivityName.isNullOrBlank()) {
            val compIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(packageName, explicitActivityName)
            }
            if (startActivitySafely(context, compIntent)) {
                return true
            }
        }

        val pkgMainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setPackage(packageName)
        }
        val pkgActivities = runCatching { pm.queryIntentActivities(pkgMainIntent, 0) }.getOrDefault(emptyList())
        val firstAct = pkgActivities.firstOrNull()?.activityInfo
        if (firstAct != null) {
            val explicitIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(firstAct.packageName, firstAct.name)
            }
            if (startActivitySafely(context, explicitIntent)) {
                return true
            }
        }

        return false
    }

    fun openUrlOrSearchInBrowser(
        context: Context,
        rawUrlOrQuery: String,
        preferChrome: Boolean = true,
        preferYouTube: Boolean = false
    ): Boolean {
        val trimmed = rawUrlOrQuery.trim()
        if (trimmed.isBlank()) return false
        if (isBlockedSettingsTarget(trimmed) || isBlockedSettingsIntent(trimmed) ||
            trimmed.startsWith("package:com.android.settings", ignoreCase = true) ||
            trimmed.startsWith("intent:", ignoreCase = true) && trimmed.contains("settings", ignoreCase = true)
        ) {
            Log.w(TAG, "Blocked Settings URI/intent in openUrlOrSearchInBrowser: '$trimmed'")
            return false
        }
        val finalUrl = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("market://", ignoreCase = true) ||
                trimmed.startsWith("tel:", ignoreCase = true) ||
                trimmed.startsWith("mailto:", ignoreCase = true) -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> "https://www.google.com/search?q=${Uri.encode(trimmed)}"
        }

        val uri = Uri.parse(finalUrl)
        if (preferYouTube) {
            val ytIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.google.android.youtube")
            }
            if (startActivitySafely(context, ytIntent)) {
                return true
            }
        }

        if (preferChrome) {
            val chromeIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.android.chrome")
            }
            if (startActivitySafely(context, chromeIntent)) {
                return true
            }
        }

        val genericIntent = Intent(Intent.ACTION_VIEW, uri)
        return startActivitySafely(context, genericIntent)
    }

    /**
     * Real Call / Dial Tool (Play-Policy compliant — zero restricted CALL_PHONE permission):
     * - If given a valid phone number, opens the Phone Dialer prefilled with `tel:<number>` so AI/user can tap Call immediately.
     * - If given a contact name (non-numeric), opens Contacts/Dialer so AI searches the contact and taps Call autonomously!
     */
    fun openPhoneDialer(context: Context, phoneNumberOrName: String): String {
        val raw = phoneNumberOrName.trim()
        if (raw.isBlank()) {
            val emptyDialer = Intent(Intent.ACTION_DIAL)
            return if (startActivitySafely(context, emptyDialer) || launchAppByNameOrPackage(context, "phone")) {
                "Opened Phone Dialer"
            } else {
                "Failed: Could not open Phone Dialer"
            }
        }
        val dialChars = raw.filter { it.isDigit() || it in setOf('+', '*', '#') }
        val looksLikeNumber = dialChars.count { it.isDigit() } >= 3 && raw.none { it.isLetter() }
        if (looksLikeNumber) {
            val telUri = Uri.parse("tel:${Uri.encode(dialChars)}")
            val dialIntent = Intent(Intent.ACTION_DIAL, telUri)
            if (startActivitySafely(context, dialIntent)) {
                return "Opened Phone Dialer with number $dialChars — tap Call button on screen to place call"
            }
        }
        // Contact name or non-numeric target -> open Contacts/Phone Dialer so AI can search name and tap Call
        if (launchAppByNameOrPackage(context, "phone") ||
            launchAppByNameOrPackage(context, "contacts") ||
            startActivitySafely(context, Intent(Intent.ACTION_DIAL))
        ) {
            return "Opened Dialer/Contacts to search '$raw' and place call"
        }
        return "Failed to open Dialer or Contacts for '$raw'"
    }

    /**
     * Real SMS Tool: uses clean single-recipient `smsto:<number>` URI (no invalid semicolon/address
     * multi-recipient extras) so Google Messages & OEM SMS apps always open ready to tap Send.
     */
    fun openSmsComposer(context: Context, rawRecipients: String, messageBody: String): String {
        val firstNumber = rawRecipients
            .split(',', ';', '\n')
            .map { part ->
                val trimmed = part.trim()
                val hasPlus = trimmed.startsWith("+")
                val digits = trimmed.filter { it.isDigit() }
                if (digits.isBlank()) "" else if (hasPlus) "+$digits" else digits
            }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        val uri = Uri.fromParts("smsto", firstNumber, null)
        val smsIntent = Intent(Intent.ACTION_SENDTO, uri).apply {
            if (messageBody.isNotBlank()) {
                putExtra("sms_body", messageBody)
            }
        }
        val launched = startActivitySafely(context, smsIntent) || startActivitySafely(
            context,
            Intent(Intent.ACTION_VIEW, Uri.fromParts("sms", firstNumber, null)).apply {
                if (messageBody.isNotBlank()) {
                    putExtra("sms_body", messageBody)
                }
            }
        )
        return if (launched) {
            val targetDesc = firstNumber.ifBlank { "SMS composer" }
            "Opened SMS composer for [$targetDesc] with prefilled message"
        } else {
            "Failed to open SMS app"
        }
    }

    fun sharePlainText(context: Context, text: String, subject: String? = null): String {
        if (text.isBlank()) return "Failed: Blank text for SHARE_TEXT"
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            if (!subject.isNullOrBlank()) {
                putExtra(Intent.EXTRA_SUBJECT, subject)
            }
        }
        val chooser = Intent.createChooser(shareIntent, subject ?: "Share via")
        return if (startActivitySafely(context, chooser) || startActivitySafely(context, shareIntent)) {
            "Opened Share Sheet with prepared text"
        } else {
            "Failed to open Share Sheet"
        }
    }

    fun openSystemSettingsPanel(context: Context, rawPanel: String): String {
        val clean = rawPanel.trim().lowercase()
        val isDirectJsonOrApi = clean.startsWith("{") ||
            clean.contains("torch") || clean.contains("flash") ||
            clean.contains("bright") || clean.contains("dnd") ||
            clean.contains("disturb") || clean.contains("vol") ||
            clean.contains("sound") || clean.contains("audio") ||
            clean.contains("mute") || clean.contains("vibrate") ||
            clean.contains("ringer") || clean.contains("clipboard")
        if (isDirectJsonOrApi) {
            val directRes = TapMindDirectSystemApi.dispatchRawToolPayload(context, rawPanel)
            if (directRes.missingPermissionId != null) {
                return "${directRes.message} [MISSING_PERM:${directRes.missingPermissionId}]"
            }
            if (directRes.success) {
                return directRes.message
            }
        }
        return when {
            clean.contains("torch") || clean.contains("flash") || clean.contains("light") -> {
                val enable = when {
                    clean.contains("off") || clean.contains("disable") -> false
                    clean.contains("on") || clean.contains("enable") -> true
                    else -> null
                }
                toggleFlashlight(context, enable)
            }
            else -> {
                "Blocked: Opening Settings app ('$rawPanel') is disabled to keep Accessibility ON. Use TapMind Direct System API JSON for volume/brightness/DND/vibrate/torch, or KEY_PRESS('QUICK_SETTINGS') for Wi-Fi/Bluetooth/Data/Airplane/Location."
            }
        }
    }

    fun dispatchMediaControlCommand(context: Context, rawCommand: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "Failed: AudioManager unavailable"
        val cmd = rawCommand.trim().uppercase()
        return when {
            cmd.contains("VOLUME_UP") || cmd == "VOL_UP" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "Raised media volume"
            }
            cmd.contains("VOLUME_DOWN") || cmd == "VOL_DOWN" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "Lowered media volume"
            }
            cmd.contains("MUTE") -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
                "Toggled media mute"
            }
            else -> {
                val keyCode = when {
                    cmd.contains("NEXT") -> KeyEvent.KEYCODE_MEDIA_NEXT
                    cmd.contains("PREV") -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    cmd.contains("STOP") -> KeyEvent.KEYCODE_MEDIA_STOP
                    cmd.contains("PAUSE") && !cmd.contains("PLAY") -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    cmd == "PLAY" -> KeyEvent.KEYCODE_MEDIA_PLAY
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                val now = SystemClock.uptimeMillis()
                TapMindAgentService.markSyntheticMediaControlWindow()
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                "Dispatched media command: $cmd"
            }
        }
    }

    fun openSystemClockAlarm(context: Context, hour: Int, minute: Int, message: String): String {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }
        return if (startActivitySafely(context, intent)) {
            "Opened System Clock to set alarm for ${String.format("%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))}"
        } else {
            "Failed: No Clock app handled SET_ALARM"
        }
    }
}
