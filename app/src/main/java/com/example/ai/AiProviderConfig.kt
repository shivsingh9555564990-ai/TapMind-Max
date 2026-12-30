package com.example.ai

import android.content.Context
import com.example.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Multi-Provider Dual-Routed AI Architecture:
 * - [GEMINI_TASK_LIVE]: Dedicated EXCLUSIVELY to Task Mode over persistent WebSocket
 *   with hardcoded `gemini-4-live` (Silent Tool-Only execution) and its own Gemini Task Key Vault.
 * - [GROQ_API]: Normal AI Mode & Smart Notes PDF with ZERO hardcoded models (`GET /openai/v1/models`).
 * - [GEMINI_API]: Normal AI Mode via official Gemini REST (`v1beta/models`) with ZERO hardcoded models.
 * - [CUSTOM_BASE_URL]: Normal AI Mode & Floating Orb via custom OpenAI-compatible Base URL.
 */
enum class AiProviderMode(val displayName: String) {
    GROQ_API("Groq API ⚡"),
    GEMINI_API("Gemini AI ⚡"),
    CUSTOM_BASE_URL("SuperAvon URL ⚡"),
    GEMINI_TASK_LIVE("Gemini 4 Live (Task)"),
    GEMINI_PLAN_MODE("Gemini Plan Flash")
}

enum class PlanModeProviderType(val displayLabel: String) {
    GEMINI_FLASH("Gemini Flash"),
    CUSTOM_BASE_URL("My Base URL")
}

data class ProviderProfileConfig(
    val apiKeys: List<String> = emptyList(),
    val selectedKeyIndex: Int = 0,
    val selectedModel: String = "",
    val cachedFetchedModels: List<String> = emptyList(),
    val baseUrl: String = ""
) {
    fun primaryApiKey(): String = orderedKeysForFailover().firstOrNull().orEmpty()

    /**
     * Returns non-blank keys ordered with the user's selected primary key FIRST,
     * followed by all remaining backup keys in sequence for seamless automatic failover.
     */
    fun orderedKeysForFailover(): List<String> {
        val trimmed = apiKeys.map { it.trim() }
        if (trimmed.isEmpty()) return emptyList()
        val safeIdx = selectedKeyIndex.coerceIn(0, trimmed.lastIndex)
        val primary = trimmed[safeIdx].takeIf { it.isNotBlank() }
        val backups = trimmed.mapIndexedNotNull { idx, key ->
            if (idx != safeIdx && key.isNotBlank()) key else null
        }
        return buildList {
            if (primary != null) add(primary)
            addAll(backups)
        }.distinct()
    }

    /**
     * Same as [orderedKeysForFailover], but returns Pairs of `(originalSlotIndex, apiKey)`
     * on the cleaned key list so runtime key rotation updates `selectedKeyIndex` accurately.
     */
    fun orderedIndexedKeysForFailover(forGeminiTask: Boolean = false): List<Pair<Int, String>> {
        val clean = sanitizedForPersistence(forGeminiTask = forGeminiTask)
        if (clean.apiKeys.isEmpty()) return emptyList()
        val safeIdx = clean.selectedKeyIndex.coerceIn(0, clean.apiKeys.lastIndex)
        return buildList {
            add(safeIdx to clean.apiKeys[safeIdx])
            clean.apiKeys.forEachIndexed { idx, key ->
                if (idx != safeIdx) add(idx to key)
            }
        }
    }

    fun sanitizedForPersistence(
        forGeminiTask: Boolean = false,
        allowGeminiModels: Boolean = false,
        forGeminiNormal: Boolean = false
    ): ProviderProfileConfig {
        val rawSelectedKey = apiKeys.getOrNull(selectedKeyIndex)?.trim().orEmpty()
        val nonBlankDistinct = apiKeys
            .map { it.trim() }
            .filter { key ->
                if (key.isBlank()) return@filter false
                when {
                    forGeminiTask || forGeminiNormal -> !key.startsWith("gsk_")
                    allowGeminiModels -> true
                    else -> !isLegacyGeminiKey(key)
                }
            }
            .distinct()
        val resolvedIdx = when {
            nonBlankDistinct.isEmpty() -> 0
            rawSelectedKey.isNotBlank() -> {
                val matched = nonBlankDistinct.indexOf(rawSelectedKey)
                if (matched >= 0) matched else selectedKeyIndex.coerceIn(0, nonBlankDistinct.lastIndex)
            }
            else -> selectedKeyIndex.coerceIn(0, nonBlankDistinct.lastIndex)
        }

        if (forGeminiTask) {
            return copy(
                apiKeys = nonBlankDistinct,
                selectedKeyIndex = resolvedIdx,
                selectedModel = AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
                cachedFetchedModels = listOf(AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
            )
        }

        val allowGemini = allowGeminiModels || forGeminiNormal
        val cleanCached = cachedFetchedModels
            .map { it.trim().removePrefix("models/") }
            .filter { it.isNotBlank() && (allowGemini || !it.startsWith("gemini-", ignoreCase = true)) }
            .distinct()
        val rawModel = selectedModel.trim().removePrefix("models/")
        val resolvedModel = when {
            rawModel.isNotBlank() && (allowGemini || !rawModel.startsWith("gemini-", ignoreCase = true)) -> rawModel
            cleanCached.isNotEmpty() -> cleanCached.first()
            else -> ""
        }
        return copy(
            apiKeys = nonBlankDistinct,
            selectedKeyIndex = resolvedIdx,
            selectedModel = resolvedModel,
            cachedFetchedModels = cleanCached
        )
    }

    companion object {
        internal fun isLegacyGeminiKey(key: String): Boolean {
            val k = key.trim()
            return k.startsWith("AIza") || k.startsWith("AQ.")
        }
    }
}

data class AiProviderConfig(
    val mode: AiProviderMode = AiProviderMode.GROQ_API,
    val groqProfile: ProviderProfileConfig = ProviderProfileConfig(baseUrl = GROQ_BASE_URL),
    val geminiNormalProfile: ProviderProfileConfig = ProviderProfileConfig(baseUrl = GEMINI_REST_BASE_URL),
    val customBaseUrlProfile: ProviderProfileConfig = ProviderProfileConfig(baseUrl = CUSTOM_BASE_URL),
    val geminiTaskProfile: ProviderProfileConfig = ProviderProfileConfig(
        selectedModel = GEMINI_TASK_LIVE_MODEL,
        cachedFetchedModels = listOf(GEMINI_TASK_LIVE_MODEL)
    ),
    val geminiPlanProfile: ProviderProfileConfig = ProviderProfileConfig(
        baseUrl = GEMINI_REST_BASE_URL
    ),
    val planModeProviderType: PlanModeProviderType = PlanModeProviderType.GEMINI_FLASH,
    val planCustomBaseUrlProfile: ProviderProfileConfig = ProviderProfileConfig(
        baseUrl = CUSTOM_BASE_URL
    )
) {
    val universalApiKey: String
        get() = activeProfile().primaryApiKey()

    val selectedModel: String
        get() = activeProfile().selectedModel.trim()

    val taskGeminiApiKey: String
        get() = geminiTaskProfile.primaryApiKey()

    val planGeminiApiKey: String
        get() = geminiPlanProfile.primaryApiKey()

    fun activeProfile(): ProviderProfileConfig = when (mode) {
        AiProviderMode.GEMINI_API -> geminiNormalProfile
        AiProviderMode.CUSTOM_BASE_URL -> customBaseUrlProfile
        AiProviderMode.GROQ_API,
        AiProviderMode.GEMINI_TASK_LIVE,
        AiProviderMode.GEMINI_PLAN_MODE -> groqProfile
    }

    fun profileFor(targetMode: AiProviderMode): ProviderProfileConfig = when (targetMode) {
        AiProviderMode.GEMINI_TASK_LIVE -> geminiTaskProfile
        AiProviderMode.GEMINI_PLAN_MODE -> geminiPlanProfile
        AiProviderMode.GEMINI_API -> geminiNormalProfile
        AiProviderMode.CUSTOM_BASE_URL -> customBaseUrlProfile
        AiProviderMode.GROQ_API -> groqProfile
    }

    fun withProfile(targetMode: AiProviderMode, profile: ProviderProfileConfig): AiProviderConfig = when (targetMode) {
        AiProviderMode.GEMINI_TASK_LIVE -> copy(geminiTaskProfile = profile)
        AiProviderMode.GEMINI_PLAN_MODE -> copy(geminiPlanProfile = profile)
        AiProviderMode.GEMINI_API -> copy(mode = AiProviderMode.GEMINI_API, geminiNormalProfile = profile)
        AiProviderMode.CUSTOM_BASE_URL -> copy(mode = AiProviderMode.CUSTOM_BASE_URL, customBaseUrlProfile = profile)
        AiProviderMode.GROQ_API -> copy(mode = AiProviderMode.GROQ_API, groqProfile = profile)
    }

    fun shortBadgeLabel(): String = when (mode) {
        AiProviderMode.GEMINI_API -> "Gemini ⚡ ${shortModelDisplayName(selectedModel)}"
        AiProviderMode.CUSTOM_BASE_URL -> "SuperAvon ⚡ ${shortModelDisplayName(selectedModel)}"
        AiProviderMode.GROQ_API,
        AiProviderMode.GEMINI_TASK_LIVE,
        AiProviderMode.GEMINI_PLAN_MODE -> "Groq ⚡ ${shortModelDisplayName(selectedModel)}"
    }

    fun taskBadgeLabel(): String = "Gemini 4 Live ⚡"

    fun planBadgeLabel(): String {
        return if (planModeProviderType == PlanModeProviderType.CUSTOM_BASE_URL) {
            val chosen = planCustomBaseUrlProfile.selectedModel.trim()
                .ifBlank { planCustomBaseUrlProfile.cachedFetchedModels.firstOrNull().orEmpty().trim() }
            if (chosen.isNotBlank()) "URL ⚡ ${shortModelDisplayName(chosen)}" else "Base URL ⚡"
        } else {
            val chosen = geminiPlanProfile.selectedModel.trim()
                .ifBlank { geminiPlanProfile.cachedFetchedModels.firstOrNull().orEmpty().trim() }
            if (chosen.isNotBlank()) shortModelDisplayName(chosen) else "Auto Flash"
        }
    }

    companion object {
        const val GROQ_BASE_URL = "https://api.groq.com/openai/v1"
        const val GEMINI_REST_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val CUSTOM_BASE_URL = "https://superavon-1.onrender.com/v1"
        const val GEMINI_TASK_LIVE_MODEL = "gemini-4-live"
        const val GEMINI_LIVE_WS_V1BETA =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val GEMINI_LIVE_WS_V1ALPHA =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent"

        private val EXCLUDED_PLAN_TOKENS = listOf(
            "tts", "audio", "live", "image", "imagen", "veo", "embedding"
        )

        /**
         * Ranks live Gemini models for pure-TEXT Plan Mode, prioritizing newest non-lite Flash models
         * (3.5 -> 3.0 -> 2.5 -> 2.0 -> other flash -> other non-lite -> lite) while excluding media/live models.
         */
        fun rankPlanFlashModels(rawModels: List<String>): List<String> {
            return rawModels
                .map { it.trim().removePrefix("models/") }
                .filter { model ->
                    if (model.isBlank()) return@filter false
                    val lower = model.lowercase()
                    EXCLUDED_PLAN_TOKENS.none { token -> lower.contains(token) }
                }
                .distinctBy { it.lowercase() }
                .sortedWith(
                    compareBy<String> { model ->
                        val lower = model.lowercase()
                        val isFlash = lower.contains("flash")
                        val isLite = lower.contains("lite")
                        when {
                            isFlash && !isLite && lower.contains("3.5") -> 0
                            isFlash && !isLite && (lower.contains("3.0") || lower.contains("-3-")) -> 1
                            isFlash && !isLite && lower.contains("2.5") -> 2
                            isFlash && !isLite && lower.contains("2.0") -> 3
                            isFlash && !isLite -> 4
                            !isLite -> 5
                            else -> 6
                        }
                    }.thenBy { it.lowercase() }
                )
        }

        fun shortModelDisplayName(modelId: String): String {
            val clean = modelId.trim()
            if (clean.isBlank()) return "Fetch Live Model"
            return clean.substringAfterLast('/')
        }
    }
}

data class ResolvedProviderEndpoint(
    val mode: AiProviderMode = AiProviderMode.GROQ_API,
    val useGroqApi: Boolean = true,
    val providerLabel: String = "Groq API ⚡",
    val baseUrl: String = AiProviderConfig.GROQ_BASE_URL,
    val apiKey: String,
    val apiKeys: List<String> = emptyList(),
    val selectedKeyIndex: Int = 0,
    val selectedModel: String = ""
) {
    val primaryApiKey: String
        get() = apiKey
}

object AiProviderConfigStore {
    private const val PREFS_NAME = "tapmind_ai_provider_prefs"
    private const val KEY_PROFILES_JSON_V4 = "provider_profiles_groq_v4_json"
    private const val KEY_MODE = "provider_mode"
    private const val KEY_LEGACY_API_KEY = "universal_api_key"
    private const val KEY_LAST_SEEDED_BUILD_GROQ = "last_seeded_build_groq"
    private const val KEY_LAST_SEEDED_BUILD_GEMINI = "last_seeded_build_gemini"
    private const val KEY_LAST_SEEDED_BUILD_PLAN_GEMINI = "last_seeded_build_plan_gemini"
    private const val GROQ_KEY_PLACEHOLDER = "YOUR_GROQ_API_KEY"
    private const val GEMINI_KEY_PLACEHOLDER = "YOUR_GEMINI_API_KEY"

    @Volatile
    private var isInitialized = false

    private val _config = MutableStateFlow(createDefaultInitialConfig())
    val config: StateFlow<AiProviderConfig> = _config.asStateFlow()

    fun configuredBuildGroqApiKey(): String {
        val raw = runCatching { BuildConfig.GROQ_API_KEY }.getOrDefault("").trim()
        return if (raw.isBlank() || raw.equals(GROQ_KEY_PLACEHOLDER, ignoreCase = true)) {
            ""
        } else {
            raw
        }
    }

    fun configuredBuildGeminiApiKey(): String {
        val raw = runCatching { BuildConfig.GEMINI_API_KEY }.getOrDefault("").trim()
        return if (raw.isBlank() || raw.equals(GEMINI_KEY_PLACEHOLDER, ignoreCase = true)) {
            ""
        } else {
            raw
        }
    }

    internal fun createDefaultInitialConfig(): AiProviderConfig {
        val buildGroq = configuredBuildGroqApiKey()
        val buildGemini = configuredBuildGeminiApiKey()
        return AiProviderConfig(
            mode = AiProviderMode.GROQ_API,
            groqProfile = ProviderProfileConfig(
                apiKeys = listOfNotNull(buildGroq.takeIf { it.isNotBlank() }),
                selectedKeyIndex = 0,
                selectedModel = "",
                cachedFetchedModels = emptyList(),
                baseUrl = AiProviderConfig.GROQ_BASE_URL
            ),
            geminiNormalProfile = ProviderProfileConfig(
                apiKeys = emptyList(),
                selectedKeyIndex = 0,
                selectedModel = "",
                cachedFetchedModels = emptyList(),
                baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
            ),
            customBaseUrlProfile = ProviderProfileConfig(
                apiKeys = emptyList(),
                selectedKeyIndex = 0,
                selectedModel = "",
                cachedFetchedModels = emptyList(),
                baseUrl = AiProviderConfig.CUSTOM_BASE_URL
            ),
            geminiTaskProfile = ProviderProfileConfig(
                apiKeys = listOfNotNull(buildGemini.takeIf { it.isNotBlank() }),
                selectedKeyIndex = 0,
                selectedModel = AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
                cachedFetchedModels = listOf(AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
            ),
            geminiPlanProfile = ProviderProfileConfig(
                apiKeys = listOfNotNull(buildGemini.takeIf { it.isNotBlank() }),
                selectedKeyIndex = 0,
                selectedModel = "",
                cachedFetchedModels = emptyList(),
                baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
            ),
            planModeProviderType = PlanModeProviderType.GEMINI_FLASH,
            planCustomBaseUrlProfile = ProviderProfileConfig(
                apiKeys = emptyList(),
                selectedKeyIndex = 0,
                selectedModel = "",
                cachedFetchedModels = emptyList(),
                baseUrl = AiProviderConfig.CUSTOM_BASE_URL
            )
        )
    }

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        if (isInitialized) return
        synchronized(this) {
            if (isInitialized) return
            appContext = context.applicationContext
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val buildGroqKey = configuredBuildGroqApiKey()
            val buildGeminiKey = configuredBuildGeminiApiKey()

            val rawJson = prefs.getString(KEY_PROFILES_JSON_V4, "").orEmpty().trim()
            val parsed = if (rawJson.isNotBlank()) {
                deserializeConfig(rawJson)
            } else {
                null
            }

            var loadedConfig = if (parsed != null) {
                parsed
            } else {
                val legacyRawKey = prefs.getString(KEY_LEGACY_API_KEY, "").orEmpty().trim()
                val legacyGroq = legacyRawKey.takeIf { it.startsWith("gsk_") }.orEmpty()
                val legacyGemini = legacyRawKey.takeIf { ProviderProfileConfig.isLegacyGeminiKey(it) }.orEmpty()

                val initialGroqKeys = buildList {
                    if (buildGroqKey.isNotBlank()) add(buildGroqKey)
                    if (legacyGroq.isNotBlank()) add(legacyGroq)
                }.distinct()

                val initialGeminiKeys = buildList {
                    if (buildGeminiKey.isNotBlank()) add(buildGeminiKey)
                    if (legacyGemini.isNotBlank()) add(legacyGemini)
                }.distinct()

                AiProviderConfig(
                    mode = AiProviderMode.GROQ_API,
                    groqProfile = ProviderProfileConfig(
                        apiKeys = initialGroqKeys,
                        selectedKeyIndex = 0,
                        selectedModel = "",
                        cachedFetchedModels = emptyList(),
                        baseUrl = AiProviderConfig.GROQ_BASE_URL
                    ),
                    geminiNormalProfile = ProviderProfileConfig(
                        apiKeys = emptyList(),
                        selectedKeyIndex = 0,
                        selectedModel = "",
                        cachedFetchedModels = emptyList(),
                        baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
                    ),
                    customBaseUrlProfile = ProviderProfileConfig(
                        apiKeys = emptyList(),
                        selectedKeyIndex = 0,
                        selectedModel = "",
                        cachedFetchedModels = emptyList(),
                        baseUrl = AiProviderConfig.CUSTOM_BASE_URL
                    ),
                    geminiTaskProfile = ProviderProfileConfig(
                        apiKeys = initialGeminiKeys,
                        selectedKeyIndex = 0,
                        selectedModel = AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
                        cachedFetchedModels = listOf(AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
                    ),
                    geminiPlanProfile = ProviderProfileConfig(
                        apiKeys = initialGeminiKeys,
                        selectedKeyIndex = 0,
                        selectedModel = "",
                        cachedFetchedModels = emptyList(),
                        baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
                    )
                )
            }

            val lastSeededGroq = prefs.getString(KEY_LAST_SEEDED_BUILD_GROQ, "").orEmpty()
            if (buildGroqKey.isNotBlank() &&
                (loadedConfig.groqProfile.apiKeys.isEmpty() || buildGroqKey != lastSeededGroq || parsed == null)
            ) {
                val isKeyUpgrade = lastSeededGroq.isNotBlank() && buildGroqKey != lastSeededGroq
                val updatedGroqKeys = (
                    listOf(buildGroqKey) +
                        loadedConfig.groqProfile.apiKeys.filter {
                            it != buildGroqKey && (!isKeyUpgrade || it != lastSeededGroq)
                        }
                ).distinct()
                loadedConfig = loadedConfig.copy(
                    mode = if (parsed == null) AiProviderMode.GROQ_API else loadedConfig.mode,
                    groqProfile = loadedConfig.groqProfile.copy(
                        apiKeys = updatedGroqKeys,
                        selectedKeyIndex = 0
                    )
                )
            }

            val lastSeededGemini = prefs.getString(KEY_LAST_SEEDED_BUILD_GEMINI, "").orEmpty()
            if (buildGeminiKey.isNotBlank() &&
                (loadedConfig.geminiTaskProfile.apiKeys.isEmpty() || buildGeminiKey != lastSeededGemini || parsed == null)
            ) {
                val isKeyUpgrade = lastSeededGemini.isNotBlank() && buildGeminiKey != lastSeededGemini
                val updatedGeminiKeys = (
                    listOf(buildGeminiKey) +
                        loadedConfig.geminiTaskProfile.apiKeys.filter {
                            it != buildGeminiKey && (!isKeyUpgrade || it != lastSeededGemini)
                        }
                ).distinct()
                loadedConfig = loadedConfig.copy(
                    geminiTaskProfile = loadedConfig.geminiTaskProfile.copy(
                        apiKeys = updatedGeminiKeys,
                        selectedKeyIndex = 0,
                        selectedModel = AiProviderConfig.GEMINI_TASK_LIVE_MODEL
                    )
                )
            }

            val lastSeededPlanGemini = prefs.getString(KEY_LAST_SEEDED_BUILD_PLAN_GEMINI, "").orEmpty()
            if (buildGeminiKey.isNotBlank() &&
                (loadedConfig.geminiPlanProfile.apiKeys.isEmpty() || buildGeminiKey != lastSeededPlanGemini || parsed == null)
            ) {
                val isKeyUpgrade = lastSeededPlanGemini.isNotBlank() && buildGeminiKey != lastSeededPlanGemini
                val updatedPlanKeys = (
                    listOf(buildGeminiKey) +
                        loadedConfig.geminiPlanProfile.apiKeys.filter {
                            it != buildGeminiKey && (!isKeyUpgrade || it != lastSeededPlanGemini)
                        }
                ).distinct()
                loadedConfig = loadedConfig.copy(
                    geminiPlanProfile = loadedConfig.geminiPlanProfile.copy(
                        apiKeys = updatedPlanKeys,
                        selectedKeyIndex = 0,
                        baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
                    )
                )
            }

            val sanitized = sanitizeConfig(loadedConfig)
            _config.value = sanitized
            prefs.edit()
                .putString(KEY_PROFILES_JSON_V4, serializeConfig(sanitized))
                .putString(KEY_MODE, sanitized.mode.name)
                .putString(KEY_LAST_SEEDED_BUILD_GROQ, buildGroqKey)
                .putString(KEY_LAST_SEEDED_BUILD_GEMINI, buildGeminiKey)
                .putString(KEY_LAST_SEEDED_BUILD_PLAN_GEMINI, buildGeminiKey)
                .apply()

            isInitialized = true
        }
    }

    fun updateAndSave(
        context: Context,
        newConfig: AiProviderConfig,
        synchronousCommit: Boolean = false
    ) {
        synchronized(this) {
            appContext = context.applicationContext
            val sanitized = sanitizeConfig(newConfig)
            _config.value = sanitized
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit()
                .putString(KEY_PROFILES_JSON_V4, serializeConfig(sanitized))
                .putString(KEY_MODE, sanitized.mode.name)
            if (synchronousCommit) {
                editor.commit()
            } else {
                editor.apply()
            }
        }
    }

    /**
     * Updates cached live models for [targetMode] without EVER clobbering `mode` or an
     * already-chosen non-blank `selectedModel`.
     */
    fun updateFetchedModelsCacheSafely(
        context: Context,
        targetMode: AiProviderMode,
        fetchedModels: List<String>,
        activeKeyIndex: Int? = null,
        preferredSelectedModelIfBlank: String? = null
    ) {
        synchronized(this) {
            appContext = context.applicationContext
            val currentCfg = _config.value
            val existingProfile = currentCfg.profileFor(targetMode)
            val existingSelected = existingProfile.selectedModel.trim()
            val cleanFetched = if (targetMode == AiProviderMode.GEMINI_PLAN_MODE) {
                AiProviderConfig.rankPlanFlashModels(fetchedModels)
            } else {
                fetchedModels.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            }
            val resolvedSelected = if (
                (targetMode == AiProviderMode.GEMINI_API || targetMode == AiProviderMode.GEMINI_PLAN_MODE) &&
                cleanFetched.isNotEmpty()
            ) {
                existingSelected.takeIf { it.isNotBlank() && cleanFetched.contains(it) }
                    ?: preferredSelectedModelIfBlank?.trim()?.takeIf { it.isNotBlank() && cleanFetched.contains(it) }
                    ?: cleanFetched.first()
            } else {
                existingSelected.ifBlank {
                    preferredSelectedModelIfBlank?.trim()?.takeIf { it.isNotBlank() }
                        ?: cleanFetched.firstOrNull().orEmpty()
                }
            }
            val mergedModels = if (resolvedSelected.isNotBlank() && cleanFetched.none { it == resolvedSelected }) {
                if (targetMode == AiProviderMode.GEMINI_PLAN_MODE) {
                    AiProviderConfig.rankPlanFlashModels(listOf(resolvedSelected) + cleanFetched)
                } else {
                    listOf(resolvedSelected) + cleanFetched
                }
            } else {
                cleanFetched.ifEmpty { existingProfile.cachedFetchedModels }
            }
            val updatedProfile = existingProfile.copy(
                cachedFetchedModels = mergedModels,
                selectedModel = resolvedSelected,
                selectedKeyIndex = activeKeyIndex ?: existingProfile.selectedKeyIndex
            )
            val nextCfg = when (targetMode) {
                AiProviderMode.GEMINI_API -> currentCfg.copy(geminiNormalProfile = updatedProfile)
                AiProviderMode.GEMINI_PLAN_MODE -> currentCfg.copy(geminiPlanProfile = updatedProfile)
                AiProviderMode.CUSTOM_BASE_URL -> currentCfg.copy(customBaseUrlProfile = updatedProfile)
                AiProviderMode.GROQ_API -> currentCfg.copy(groqProfile = updatedProfile)
                AiProviderMode.GEMINI_TASK_LIVE -> currentCfg.copy(geminiTaskProfile = updatedProfile)
            }
            updateAndSave(context, nextCfg, synchronousCommit = true)
        }
    }

    fun updateInMemoryOnly(
        fetchedModels: List<String>? = null,
        selectedModel: String? = null,
        selectedKeyIndex: Int? = null,
        targetMode: AiProviderMode? = null
    ) {
        val currentCfg = _config.value
        val activeTarget = when (val m = targetMode ?: currentCfg.mode) {
            AiProviderMode.GEMINI_TASK_LIVE -> AiProviderMode.GROQ_API
            else -> m
        }
        val existingProfile = currentCfg.profileFor(activeTarget)
        val mergedModels = fetchedModels ?: existingProfile.cachedFetchedModels
        val candidateModel = selectedModel?.trim()?.takeIf { it.isNotBlank() }
            ?: existingProfile.selectedModel.trim().takeIf { it.isNotBlank() }
            ?: ""
        val nextModel = when {
            activeTarget == AiProviderMode.CUSTOM_BASE_URL && candidateModel.isNotBlank() -> candidateModel
            candidateModel.isNotBlank() && (mergedModels.isEmpty() || mergedModels.contains(candidateModel)) -> candidateModel
            mergedModels.isNotEmpty() -> mergedModels.first()
            else -> candidateModel
        }
        val updatedProfile = existingProfile.copy(
            cachedFetchedModels = mergedModels,
            selectedModel = nextModel,
            selectedKeyIndex = selectedKeyIndex ?: existingProfile.selectedKeyIndex
        )
        val updated = when (activeTarget) {
            AiProviderMode.GEMINI_API -> currentCfg.copy(geminiNormalProfile = updatedProfile)
            AiProviderMode.GEMINI_PLAN_MODE -> currentCfg.copy(geminiPlanProfile = updatedProfile)
            AiProviderMode.CUSTOM_BASE_URL -> currentCfg.copy(customBaseUrlProfile = updatedProfile)
            AiProviderMode.GROQ_API,
            AiProviderMode.GEMINI_TASK_LIVE -> currentCfg.copy(groqProfile = updatedProfile)
        }
        val sanitized = sanitizeConfig(updated)
        _config.value = sanitized
        appContext?.let { ctx ->
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_PROFILES_JSON_V4, serializeConfig(sanitized))
                .putString(KEY_MODE, sanitized.mode.name)
                .apply()
        }
    }

    fun updateProfileCacheAndSave(
        context: Context,
        targetMode: AiProviderMode = AiProviderMode.GROQ_API,
        fetchedModels: List<String>? = null,
        selectedModel: String? = null,
        selectedKeyIndex: Int? = null
    ) {
        appContext = context.applicationContext
        val currentCfg = _config.value
        val existingProfile = currentCfg.profileFor(targetMode)

        if (targetMode == AiProviderMode.GEMINI_TASK_LIVE) {
            val updatedGemini = existingProfile.copy(
                selectedKeyIndex = selectedKeyIndex ?: existingProfile.selectedKeyIndex,
                selectedModel = AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
                cachedFetchedModels = listOf(AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
            )
            updateAndSave(context, currentCfg.withProfile(AiProviderMode.GEMINI_TASK_LIVE, updatedGemini))
            return
        }

        val mergedModels = fetchedModels ?: existingProfile.cachedFetchedModels
        val candidateModel = selectedModel?.trim()?.takeIf { it.isNotBlank() }
            ?: existingProfile.selectedModel.trim().takeIf { it.isNotBlank() }
            ?: ""
        val nextModel = when {
            targetMode == AiProviderMode.CUSTOM_BASE_URL && candidateModel.isNotBlank() -> candidateModel
            candidateModel.isNotBlank() && (mergedModels.isEmpty() || mergedModels.contains(candidateModel)) -> candidateModel
            mergedModels.isNotEmpty() -> mergedModels.first()
            else -> candidateModel
        }

        val updatedProfile = existingProfile.copy(
            cachedFetchedModels = mergedModels,
            selectedKeyIndex = selectedKeyIndex ?: existingProfile.selectedKeyIndex,
            selectedModel = nextModel
        )
        val preservedCfg = when (targetMode) {
            AiProviderMode.GEMINI_API -> currentCfg.copy(geminiNormalProfile = updatedProfile)
            AiProviderMode.GEMINI_PLAN_MODE -> currentCfg.copy(geminiPlanProfile = updatedProfile)
            AiProviderMode.CUSTOM_BASE_URL -> currentCfg.copy(customBaseUrlProfile = updatedProfile)
            AiProviderMode.GROQ_API -> currentCfg.copy(groqProfile = updatedProfile)
            AiProviderMode.GEMINI_TASK_LIVE -> currentCfg.copy(geminiTaskProfile = updatedProfile)
        }
        updateAndSave(context, preservedCfg)
    }

    /**
     * Restores the preloaded build GROQ_API_KEY (from AI Studio Secrets / GitHub Secrets)
     * into Groq Vault Slot #1 without touching Task Mode's Gemini key vault.
     */
    fun reloadPreloadedKey(context: Context): Result<AiProviderConfig> {
        val buildGroqKey = configuredBuildGroqApiKey()
        if (buildGroqKey.isBlank()) {
            return Result.failure(
                IllegalStateException(
                    "Preloaded Groq key not configured in Secrets yet — add GROQ_API_KEY in AI Studio Secrets panel (or paste your gsk_... key above)."
                )
            )
        }
        val currentCfg = _config.value
        val existingOthers = currentCfg.groqProfile.apiKeys
            .map { it.trim() }
            .filter { it.isNotBlank() && it != buildGroqKey && !ProviderProfileConfig.isLegacyGeminiKey(it) }
        val mergedKeys = listOf(buildGroqKey) + existingOthers
        val updated = currentCfg.copy(
            mode = AiProviderMode.GROQ_API,
            groqProfile = currentCfg.groqProfile.copy(
                apiKeys = mergedKeys,
                selectedKeyIndex = 0
            )
        )
        updateAndSave(context, updated)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_SEEDED_BUILD_GROQ, buildGroqKey)
            .apply()
        return Result.success(_config.value)
    }

    /**
     * Restores the preloaded build GEMINI_API_KEY (from AI Studio Secrets / GitHub Secrets)
     * into Task Mode's Gemini 4 Live Vault Slot #1 without touching Groq settings.
     */
    fun reloadPreloadedGeminiKey(context: Context): Result<AiProviderConfig> {
        val buildGeminiKey = configuredBuildGeminiApiKey()
        if (buildGeminiKey.isBlank()) {
            return Result.failure(
                IllegalStateException(
                    "Preloaded Gemini key not configured in Secrets yet — add GEMINI_API_KEY in AI Studio Secrets panel (or paste your Gemini key directly in Task Mode Vault above)."
                )
            )
        }
        val currentCfg = _config.value
        val existingOthers = currentCfg.geminiTaskProfile.apiKeys
            .map { it.trim() }
            .filter { it.isNotBlank() && it != buildGeminiKey && !it.startsWith("gsk_") }
        val mergedKeys = listOf(buildGeminiKey) + existingOthers
        val updated = currentCfg.copy(
            geminiTaskProfile = currentCfg.geminiTaskProfile.copy(
                apiKeys = mergedKeys,
                selectedKeyIndex = 0,
                selectedModel = AiProviderConfig.GEMINI_TASK_LIVE_MODEL
            )
        )
        updateAndSave(context, updated)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_SEEDED_BUILD_GEMINI, buildGeminiKey)
            .apply()
        return Result.success(_config.value)
    }

    /**
     * Restores the preloaded build GEMINI_API_KEY into Plan Mode's Flash Vault Slot #1.
     */
    fun reloadPreloadedPlanGeminiKey(context: Context): Result<AiProviderConfig> {
        val buildGeminiKey = configuredBuildGeminiApiKey()
        if (buildGeminiKey.isBlank()) {
            return Result.failure(
                IllegalStateException(
                    "Preloaded Gemini key not configured in Secrets yet — add GEMINI_API_KEY in AI Studio Secrets panel (or paste your Gemini key in Plan Mode Vault)."
                )
            )
        }
        val currentCfg = _config.value
        val existingOthers = currentCfg.geminiPlanProfile.apiKeys
            .map { it.trim() }
            .filter { it.isNotBlank() && it != buildGeminiKey && !it.startsWith("gsk_") }
        val mergedKeys = listOf(buildGeminiKey) + existingOthers
        val updated = currentCfg.copy(
            geminiPlanProfile = currentCfg.geminiPlanProfile.copy(
                apiKeys = mergedKeys,
                selectedKeyIndex = 0,
                baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
            )
        )
        updateAndSave(context, updated)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_SEEDED_BUILD_PLAN_GEMINI, buildGeminiKey)
            .apply()
        return Result.success(_config.value)
    }

    /**
     * Restores the preloaded build GEMINI_API_KEY into Normal AI Gemini Vault Slot #1.
     */
    fun reloadPreloadedGeminiNormalKey(context: Context): Result<AiProviderConfig> {
        val buildGeminiKey = configuredBuildGeminiApiKey()
        if (buildGeminiKey.isBlank()) {
            return Result.failure(
                IllegalStateException(
                    "Preloaded Gemini key not configured in Secrets yet — add GEMINI_API_KEY in AI Studio Secrets panel."
                )
            )
        }
        val currentCfg = _config.value
        val existingOthers = currentCfg.geminiNormalProfile.apiKeys
            .map { it.trim() }
            .filter { it.isNotBlank() && it != buildGeminiKey && !it.startsWith("gsk_") }
        val mergedKeys = listOf(buildGeminiKey) + existingOthers
        val updated = currentCfg.copy(
            mode = AiProviderMode.GEMINI_API,
            geminiNormalProfile = currentCfg.geminiNormalProfile.copy(
                apiKeys = mergedKeys,
                selectedKeyIndex = 0,
                baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
            )
        )
        updateAndSave(context, updated)
        return Result.success(_config.value)
    }

    fun current(): AiProviderConfig = _config.value

    internal fun sanitizeConfig(cfg: AiProviderConfig): AiProviderConfig {
        val safeMode = when (cfg.mode) {
            AiProviderMode.GEMINI_API -> AiProviderMode.GEMINI_API
            AiProviderMode.CUSTOM_BASE_URL -> AiProviderMode.CUSTOM_BASE_URL
            AiProviderMode.GROQ_API,
            AiProviderMode.GEMINI_TASK_LIVE,
            AiProviderMode.GEMINI_PLAN_MODE -> AiProviderMode.GROQ_API
        }
        val cleanCustom = cfg.customBaseUrlProfile
            .sanitizedForPersistence(forGeminiTask = false, allowGeminiModels = true)
            .let { prof ->
                prof.copy(
                    baseUrl = normalizeBaseUrl(
                        prof.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL },
                        fallback = AiProviderConfig.CUSTOM_BASE_URL
                    )
                )
            }
        val cleanGeminiNormal = cfg.geminiNormalProfile
            .sanitizedForPersistence(forGeminiTask = false, allowGeminiModels = true, forGeminiNormal = true)
            .copy(baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL)
        val cleanGeminiPlan = cfg.geminiPlanProfile
            .sanitizedForPersistence(forGeminiTask = false, allowGeminiModels = true, forGeminiNormal = true)
            .copy(baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL)
        val cleanPlanCustom = cfg.planCustomBaseUrlProfile
            .sanitizedForPersistence(forGeminiTask = false, allowGeminiModels = true)
            .let { prof ->
                prof.copy(
                    baseUrl = normalizeBaseUrl(
                        prof.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL },
                        fallback = AiProviderConfig.CUSTOM_BASE_URL
                    )
                )
            }
        val cleanGroq = cfg.groqProfile
            .sanitizedForPersistence(forGeminiTask = false)
            .copy(baseUrl = AiProviderConfig.GROQ_BASE_URL)
        return AiProviderConfig(
            mode = safeMode,
            groqProfile = cleanGroq,
            geminiNormalProfile = cleanGeminiNormal,
            customBaseUrlProfile = cleanCustom,
            geminiTaskProfile = cfg.geminiTaskProfile.sanitizedForPersistence(forGeminiTask = true),
            geminiPlanProfile = cleanGeminiPlan,
            planModeProviderType = cfg.planModeProviderType,
            planCustomBaseUrlProfile = cleanPlanCustom
        )
    }

    private val configJsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    internal fun serializeConfig(cfg: AiProviderConfig): String {
        val sanitized = sanitizeConfig(cfg)
        val g = sanitized.groqProfile
        val gemNorm = sanitized.geminiNormalProfile
        val gemPlan = sanitized.geminiPlanProfile
        val planCustom = sanitized.planCustomBaseUrlProfile
        val custom = sanitized.customBaseUrlProfile
        val gem = sanitized.geminiTaskProfile
        val groqJson = buildJsonObject {
            put("apiKeys", buildJsonArray { g.apiKeys.forEach { add(JsonPrimitive(it)) } })
            put("selectedKeyIndex", g.selectedKeyIndex)
            put("selectedModel", g.selectedModel)
            put("cachedFetchedModels", buildJsonArray { g.cachedFetchedModels.forEach { add(JsonPrimitive(it)) } })
        }
        val geminiNormalJson = buildJsonObject {
            put("apiKeys", buildJsonArray { gemNorm.apiKeys.forEach { add(JsonPrimitive(it)) } })
            put("selectedKeyIndex", gemNorm.selectedKeyIndex)
            put("selectedModel", gemNorm.selectedModel)
            put("cachedFetchedModels", buildJsonArray { gemNorm.cachedFetchedModels.forEach { add(JsonPrimitive(it)) } })
        }
        val geminiPlanJson = buildJsonObject {
            put("apiKeys", buildJsonArray { gemPlan.apiKeys.forEach { add(JsonPrimitive(it)) } })
            put("selectedKeyIndex", gemPlan.selectedKeyIndex)
            put("selectedModel", gemPlan.selectedModel)
            put("cachedFetchedModels", buildJsonArray { gemPlan.cachedFetchedModels.forEach { add(JsonPrimitive(it)) } })
        }
        val planCustomJson = buildJsonObject {
            put("baseUrl", planCustom.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL })
            put("apiKeys", buildJsonArray { planCustom.apiKeys.forEach { add(JsonPrimitive(it)) } })
            put("selectedKeyIndex", planCustom.selectedKeyIndex)
            put("selectedModel", planCustom.selectedModel)
            put("cachedFetchedModels", buildJsonArray { planCustom.cachedFetchedModels.forEach { add(JsonPrimitive(it)) } })
        }
        val customJson = buildJsonObject {
            put("baseUrl", custom.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL })
            put("apiKeys", buildJsonArray { custom.apiKeys.forEach { add(JsonPrimitive(it)) } })
            put("selectedKeyIndex", custom.selectedKeyIndex)
            put("selectedModel", custom.selectedModel)
            put("cachedFetchedModels", buildJsonArray { custom.cachedFetchedModels.forEach { add(JsonPrimitive(it)) } })
        }
        val geminiJson = buildJsonObject {
            put("apiKeys", buildJsonArray { gem.apiKeys.forEach { add(JsonPrimitive(it)) } })
            put("selectedKeyIndex", gem.selectedKeyIndex)
            put("selectedModel", AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
        }
        return buildJsonObject {
            put("mode", sanitized.mode.name)
            put("planModeProviderType", sanitized.planModeProviderType.name)
            put("groqProfile", groqJson)
            put("geminiNormalProfile", geminiNormalJson)
            put("geminiPlanProfile", geminiPlanJson)
            put("planCustomBaseUrlProfile", planCustomJson)
            put("customBaseUrlProfile", customJson)
            put("geminiTaskProfile", geminiJson)
        }.toString()
    }

    internal fun deserializeConfig(rawJson: String): AiProviderConfig? {
        return runCatching {
            val root = configJsonParser.parseToJsonElement(rawJson).jsonObject
            val groqObj = root["groqProfile"] as? JsonObject ?: return null
            val groqKeys = (groqObj["apiKeys"] as? JsonArray)
                ?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()
                        ?.takeIf { s -> s.isNotBlank() && !ProviderProfileConfig.isLegacyGeminiKey(s) }
                }
                ?.distinct()
                .orEmpty()
            val groqSelIdx = (groqObj["selectedKeyIndex"] as? JsonPrimitive)?.intOrNull ?: 0
            val clampedGroqIdx = if (groqKeys.isEmpty()) 0 else groqSelIdx.coerceIn(0, groqKeys.lastIndex)
            val cachedModels = (groqObj["cachedFetchedModels"] as? JsonArray)
                ?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()
                        ?.takeIf { m -> m.isNotBlank() && !m.startsWith("gemini-", ignoreCase = true) }
                }
                ?.distinct()
                .orEmpty()
            val rawModel = (groqObj["selectedModel"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val resolvedModel = rawModel
                .takeIf { it.isNotBlank() && !it.startsWith("gemini-", ignoreCase = true) }
                ?: cachedModels.firstOrNull()
                ?: ""

            val gemNormObj = root["geminiNormalProfile"] as? JsonObject
            val gemNormKeys = (gemNormObj?.get("apiKeys") as? JsonArray)
                ?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()
                        ?.takeIf { s -> s.isNotBlank() && !s.startsWith("gsk_") }
                }
                ?.distinct()
                .orEmpty()
            val gemNormSelIdx = (gemNormObj?.get("selectedKeyIndex") as? JsonPrimitive)?.intOrNull ?: 0
            val clampedGemNormIdx = if (gemNormKeys.isEmpty()) 0 else gemNormSelIdx.coerceIn(0, gemNormKeys.lastIndex)
            val gemNormCachedModels = (gemNormObj?.get("cachedFetchedModels") as? JsonArray)
                ?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()?.removePrefix("models/")?.takeIf { m -> m.isNotBlank() }
                }
                ?.distinct()
                .orEmpty()
            val gemNormRawModel = (gemNormObj?.get("selectedModel") as? JsonPrimitive)?.contentOrNull
                ?.trim()
                ?.removePrefix("models/")
                .orEmpty()
            val gemNormResolvedModel = gemNormRawModel
                .takeIf { it.isNotBlank() }
                ?: gemNormCachedModels.firstOrNull()
                ?: ""

            val gemPlanObj = root["geminiPlanProfile"] as? JsonObject
            val gemPlanKeys = (gemPlanObj?.get("apiKeys") as? JsonArray)
                ?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()
                        ?.takeIf { s -> s.isNotBlank() && !s.startsWith("gsk_") }
                }
                ?.distinct()
                .orEmpty()
            val gemPlanSelIdx = (gemPlanObj?.get("selectedKeyIndex") as? JsonPrimitive)?.intOrNull ?: 0
            val clampedGemPlanIdx = if (gemPlanKeys.isEmpty()) 0 else gemPlanSelIdx.coerceIn(0, gemPlanKeys.lastIndex)
            val gemPlanCachedModels = (gemPlanObj?.get("cachedFetchedModels") as? JsonArray)
                ?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()?.removePrefix("models/")?.takeIf { m -> m.isNotBlank() }
                }
                ?.distinct()
                .orEmpty()
            val gemPlanRawModel = (gemPlanObj?.get("selectedModel") as? JsonPrimitive)?.contentOrNull
                ?.trim()
                ?.removePrefix("models/")
                .orEmpty()
            val gemPlanResolvedModel = gemPlanRawModel
                .takeIf { it.isNotBlank() }
                ?: gemPlanCachedModels.firstOrNull()
                ?: ""

            val customObj = root["customBaseUrlProfile"] as? JsonObject
            val customBaseUrl = (customObj?.get("baseUrl") as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let { normalizeBaseUrl(it, fallback = AiProviderConfig.CUSTOM_BASE_URL) }
                ?: AiProviderConfig.CUSTOM_BASE_URL
            val customKeys = (customObj?.get("apiKeys") as? JsonArray)
                ?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() }
                }
                ?.distinct()
                .orEmpty()
            val customSelIdx = (customObj?.get("selectedKeyIndex") as? JsonPrimitive)?.intOrNull ?: 0
            val clampedCustomIdx = if (customKeys.isEmpty()) 0 else customSelIdx.coerceIn(0, customKeys.lastIndex)
            val customCachedModels = (customObj?.get("cachedFetchedModels") as? JsonArray)
                ?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { m -> m.isNotBlank() }
                }
                ?.distinct()
                .orEmpty()
            val customRawModel = (customObj?.get("selectedModel") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val customResolvedModel = customRawModel
                .takeIf { it.isNotBlank() }
                ?: customCachedModels.firstOrNull()
                ?: ""

            val geminiObj = root["geminiTaskProfile"] as? JsonObject
            val geminiKeys = (geminiObj?.get("apiKeys") as? JsonArray)
                ?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()
                        ?.takeIf { s -> s.isNotBlank() && !s.startsWith("gsk_") }
                }
                ?.distinct()
                .orEmpty()
            val geminiSelIdx = (geminiObj?.get("selectedKeyIndex") as? JsonPrimitive)?.intOrNull ?: 0
            val clampedGeminiIdx = if (geminiKeys.isEmpty()) 0 else geminiSelIdx.coerceIn(0, geminiKeys.lastIndex)

            val savedModeStr = (root["mode"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val resolvedMode = when (savedModeStr) {
                AiProviderMode.GEMINI_API.name -> AiProviderMode.GEMINI_API
                AiProviderMode.CUSTOM_BASE_URL.name -> AiProviderMode.CUSTOM_BASE_URL
                else -> AiProviderMode.GROQ_API
            }

            val planCustomObj = root["planCustomBaseUrlProfile"] as? JsonObject
            val planCustomBaseUrl = (planCustomObj?.get("baseUrl") as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let { normalizeBaseUrl(it, fallback = AiProviderConfig.CUSTOM_BASE_URL) }
                ?: AiProviderConfig.CUSTOM_BASE_URL
            val planCustomKeys = (planCustomObj?.get("apiKeys") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() } }
                ?.distinct()
                .orEmpty()
            val planCustomSelIdx = (planCustomObj?.get("selectedKeyIndex") as? JsonPrimitive)?.intOrNull ?: 0
            val clampedPlanCustomIdx = if (planCustomKeys.isEmpty()) 0 else planCustomSelIdx.coerceIn(0, planCustomKeys.lastIndex)
            val planCustomCachedModels = (planCustomObj?.get("cachedFetchedModels") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { m -> m.isNotBlank() } }
                ?.distinct()
                .orEmpty()
            val planCustomRawModel = (planCustomObj?.get("selectedModel") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val planCustomResolvedModel = planCustomRawModel
                .takeIf { it.isNotBlank() }
                ?: planCustomCachedModels.firstOrNull()
                ?: ""

            val savedPlanProviderStr = (root["planModeProviderType"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val resolvedPlanProviderType = if (savedPlanProviderStr == PlanModeProviderType.CUSTOM_BASE_URL.name) {
                PlanModeProviderType.CUSTOM_BASE_URL
            } else {
                PlanModeProviderType.GEMINI_FLASH
            }

            AiProviderConfig(
                mode = resolvedMode,
                groqProfile = ProviderProfileConfig(
                    apiKeys = groqKeys,
                    selectedKeyIndex = clampedGroqIdx,
                    selectedModel = resolvedModel,
                    cachedFetchedModels = cachedModels,
                    baseUrl = AiProviderConfig.GROQ_BASE_URL
                ),
                geminiNormalProfile = ProviderProfileConfig(
                    apiKeys = gemNormKeys,
                    selectedKeyIndex = clampedGemNormIdx,
                    selectedModel = gemNormResolvedModel,
                    cachedFetchedModels = gemNormCachedModels,
                    baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
                ),
                customBaseUrlProfile = ProviderProfileConfig(
                    apiKeys = customKeys,
                    selectedKeyIndex = clampedCustomIdx,
                    selectedModel = customResolvedModel,
                    cachedFetchedModels = customCachedModels,
                    baseUrl = customBaseUrl
                ),
                geminiTaskProfile = ProviderProfileConfig(
                    apiKeys = geminiKeys,
                    selectedKeyIndex = clampedGeminiIdx,
                    selectedModel = AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
                    cachedFetchedModels = listOf(AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
                ),
                geminiPlanProfile = ProviderProfileConfig(
                    apiKeys = gemPlanKeys,
                    selectedKeyIndex = clampedGemPlanIdx,
                    selectedModel = gemPlanResolvedModel,
                    cachedFetchedModels = gemPlanCachedModels,
                    baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
                ),
                planModeProviderType = resolvedPlanProviderType,
                planCustomBaseUrlProfile = ProviderProfileConfig(
                    apiKeys = planCustomKeys,
                    selectedKeyIndex = clampedPlanCustomIdx,
                    selectedModel = planCustomResolvedModel,
                    cachedFetchedModels = planCustomCachedModels,
                    baseUrl = planCustomBaseUrl
                )
            )
        }.getOrNull()
    }

    fun normalizeBaseUrl(rawUrl: String, fallback: String = AiProviderConfig.GROQ_BASE_URL): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        return if (trimmed.isBlank()) fallback else trimmed
    }

    fun detectProviderLabel(cfg: AiProviderConfig): String = resolveEndpoint(cfg).providerLabel

    /**
     * Resolves the active endpoint for Normal AI Mode & Floating Orb (Groq API, Gemini REST API, or Custom Base URL).
     */
    fun resolveEndpoint(cfg: AiProviderConfig = _config.value): ResolvedProviderEndpoint {
        if (cfg.mode == AiProviderMode.GEMINI_API) {
            val profile = cfg.geminiNormalProfile.sanitizedForPersistence(
                forGeminiTask = false,
                allowGeminiModels = true,
                forGeminiNormal = true
            )
            val orderedKeys = profile.orderedKeysForFailover()
            val primaryKey = orderedKeys.firstOrNull().orEmpty()
            val chosenModel = profile.selectedModel.trim()
            return ResolvedProviderEndpoint(
                mode = AiProviderMode.GEMINI_API,
                useGroqApi = false,
                providerLabel = "Gemini ⚡ ${AiProviderConfig.shortModelDisplayName(chosenModel)}",
                baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL,
                apiKey = primaryKey,
                apiKeys = profile.apiKeys,
                selectedKeyIndex = profile.selectedKeyIndex,
                selectedModel = chosenModel
            )
        }
        if (cfg.mode == AiProviderMode.CUSTOM_BASE_URL) {
            val profile = cfg.customBaseUrlProfile.sanitizedForPersistence(
                forGeminiTask = false,
                allowGeminiModels = true
            )
            val orderedKeys = profile.orderedKeysForFailover()
            val primaryKey = orderedKeys.firstOrNull().orEmpty()
            val chosenModel = profile.selectedModel.trim()
            val baseUrl = normalizeBaseUrl(
                profile.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL },
                fallback = AiProviderConfig.CUSTOM_BASE_URL
            )
            return ResolvedProviderEndpoint(
                mode = AiProviderMode.CUSTOM_BASE_URL,
                useGroqApi = false,
                providerLabel = "SuperAvon ⚡ ${AiProviderConfig.shortModelDisplayName(chosenModel)}",
                baseUrl = baseUrl,
                apiKey = primaryKey,
                apiKeys = profile.apiKeys,
                selectedKeyIndex = profile.selectedKeyIndex,
                selectedModel = chosenModel
            )
        }
        val profile = cfg.groqProfile.sanitizedForPersistence(forGeminiTask = false)
        val orderedKeys = profile.orderedKeysForFailover()
        val primaryKey = orderedKeys.firstOrNull().orEmpty()
        val chosenModel = profile.selectedModel.trim()
        return ResolvedProviderEndpoint(
            mode = AiProviderMode.GROQ_API,
            useGroqApi = true,
            providerLabel = "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(chosenModel)}",
            baseUrl = AiProviderConfig.GROQ_BASE_URL,
            apiKey = primaryKey,
            apiKeys = profile.apiKeys,
            selectedKeyIndex = profile.selectedKeyIndex,
            selectedModel = chosenModel
        )
    }

    /**
     * Resolves the dedicated Task Mode Gemini 4 Live WebSocket endpoint using ONLY the Gemini Key Vault.
     */
    fun resolveTaskGeminiEndpoint(cfg: AiProviderConfig = _config.value): ResolvedProviderEndpoint {
        val profile = cfg.geminiTaskProfile.sanitizedForPersistence(forGeminiTask = true)
        val orderedKeys = profile.orderedKeysForFailover()
        val primaryKey = orderedKeys.firstOrNull().orEmpty()
        return ResolvedProviderEndpoint(
            mode = AiProviderMode.GEMINI_TASK_LIVE,
            useGroqApi = false,
            providerLabel = "Gemini 4 Live ⚡",
            baseUrl = AiProviderConfig.GEMINI_LIVE_WS_V1BETA,
            apiKey = primaryKey,
            apiKeys = profile.apiKeys,
            selectedKeyIndex = profile.selectedKeyIndex,
            selectedModel = AiProviderConfig.GEMINI_TASK_LIVE_MODEL
        )
    }

    /**
     * Resolves the dedicated Plan Mode Gemini Flash pure-TEXT REST endpoint using its isolated Plan Key Vault.
     * Falls back to Execute Vault key only if Plan Vault has zero keys configured.
     */
    fun resolvePlanGeminiEndpoint(cfg: AiProviderConfig = _config.value): ResolvedProviderEndpoint {
        val rawPlan = cfg.geminiPlanProfile.sanitizedForPersistence(
            forGeminiTask = false,
            allowGeminiModels = true,
            forGeminiNormal = true
        )
        val effectiveKeys = if (rawPlan.apiKeys.isNotEmpty()) {
            rawPlan.apiKeys
        } else {
            cfg.geminiTaskProfile.sanitizedForPersistence(forGeminiTask = true).apiKeys
        }
        val effectiveIdx = if (effectiveKeys.isEmpty()) 0 else rawPlan.selectedKeyIndex.coerceIn(0, effectiveKeys.lastIndex)
        val effectiveProfile = rawPlan.copy(apiKeys = effectiveKeys, selectedKeyIndex = effectiveIdx)
        val primaryKey = effectiveProfile.orderedKeysForFailover().firstOrNull().orEmpty()
        val chosenModel = rawPlan.selectedModel.trim()
            .ifBlank { AiProviderConfig.rankPlanFlashModels(rawPlan.cachedFetchedModels).firstOrNull().orEmpty() }
        return ResolvedProviderEndpoint(
            mode = AiProviderMode.GEMINI_PLAN_MODE,
            useGroqApi = false,
            providerLabel = "Plan Flash ⚡ ${AiProviderConfig.shortModelDisplayName(chosenModel)}",
            baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL,
            apiKey = primaryKey,
            apiKeys = effectiveKeys,
            selectedKeyIndex = effectiveIdx,
            selectedModel = chosenModel
        )
    }

    /**
     * Updates cached live models for Plan Mode's Custom Base URL without touching Normal Mode or Flash vault.
     */
    fun updatePlanCustomModelsCacheSafely(
        context: Context,
        fetchedModels: List<String>,
        baseUrl: String? = null,
        activeKeyIndex: Int? = null,
        preferredSelectedModelIfBlank: String? = null
    ) {
        synchronized(this) {
            appContext = context.applicationContext
            val currentCfg = _config.value
            val existingProfile = currentCfg.planCustomBaseUrlProfile
            val cleanFetched = fetchedModels.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val existingSelected = existingProfile.selectedModel.trim()
            val resolvedSelected = existingSelected.takeIf { it.isNotBlank() && (cleanFetched.isEmpty() || cleanFetched.contains(it)) }
                ?: preferredSelectedModelIfBlank?.trim()?.takeIf { it.isNotBlank() }
                ?: cleanFetched.firstOrNull().orEmpty()
            val mergedModels = if (resolvedSelected.isNotBlank() && cleanFetched.none { it == resolvedSelected }) {
                listOf(resolvedSelected) + cleanFetched
            } else {
                cleanFetched.ifEmpty { existingProfile.cachedFetchedModels }
            }
            val updatedProfile = existingProfile.copy(
                baseUrl = normalizeBaseUrl(
                    baseUrl?.trim().takeUnless { it.isNullOrBlank() } ?: existingProfile.baseUrl,
                    fallback = AiProviderConfig.CUSTOM_BASE_URL
                ),
                cachedFetchedModels = mergedModels,
                selectedModel = resolvedSelected,
                selectedKeyIndex = activeKeyIndex ?: existingProfile.selectedKeyIndex
            )
            updateAndSave(
                context = context,
                newConfig = currentCfg.copy(planCustomBaseUrlProfile = updatedProfile),
                synchronousCommit = true
            )
        }
    }

    /**
     * Resolves Plan Mode's dedicated OpenAI-compatible Custom Base URL endpoint (always preloaded with [AiProviderConfig.CUSTOM_BASE_URL]).
     */
    fun resolvePlanCustomBaseUrlEndpoint(cfg: AiProviderConfig = _config.value): ResolvedProviderEndpoint {
        val raw = cfg.planCustomBaseUrlProfile.sanitizedForPersistence(
            forGeminiTask = false,
            allowGeminiModels = true
        )
        val baseUrl = normalizeBaseUrl(
            raw.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL },
            fallback = AiProviderConfig.CUSTOM_BASE_URL
        )
        val orderedKeys = raw.orderedKeysForFailover()
        val primaryKey = orderedKeys.firstOrNull().orEmpty()
        val chosenModel = raw.selectedModel.trim()
            .ifBlank { raw.cachedFetchedModels.firstOrNull().orEmpty().trim() }
        return ResolvedProviderEndpoint(
            mode = AiProviderMode.CUSTOM_BASE_URL,
            useGroqApi = false,
            providerLabel = "Plan URL ⚡ ${AiProviderConfig.shortModelDisplayName(chosenModel)}",
            baseUrl = baseUrl,
            apiKey = primaryKey,
            apiKeys = raw.apiKeys,
            selectedKeyIndex = raw.selectedKeyIndex,
            selectedModel = chosenModel
        )
    }
}
