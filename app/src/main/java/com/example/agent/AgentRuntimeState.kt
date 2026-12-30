package com.example.agent

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.example.ai.UpfrontInputFieldSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class AgentRunStatus {
    IDLE,
    PLANNING,
    AWAITING_UPFRONT_INPUTS,
    RUNNING,
    ASKING_USER_VOICE,
    PAUSED,
    COMPLETED,
    ERROR
}

enum class TapMindAppMode(val title: String, val subtitle: String) {
    AUTO_MODE("Auto AI", "AI Auto-Detect Task vs Normal"),
    TASK_MODE("Task Mode", "Mobile Automation Agent"),
    NORMAL_MODE("Normal AI", "Voice-First Groq AI ⚡")
}

enum class TaskSubMode(val title: String, val shortHint: String) {
    PLAN_MODE("Plan Mode", "Baat karke step-by-step plan banayein (No phone action)"),
    EXECUTE_MODE("Execute Mode", "Silent 100% Autonomous Tool-Only Execution")
}

enum class TaskPlanStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED
}

data class TaskSubStepItem(
    val title: String,
    val isCompleted: Boolean = false
)

data class TaskPlanHeadingItem(
    val id: Int,
    val heading: String,
    val detailedPrompt: String,
    val subTasks: List<TaskSubStepItem> = emptyList(),
    val status: TaskPlanStatus = TaskPlanStatus.PENDING
)

enum class BandActivationMode(val title: String, val shortHint: String) {
    WAKE_WORD("Wake Word", "\"Hey Mind\""),
    BAND_BUTTON("1-Click Button", "Mini boost 4 Push-to-Talk"),
    ALWAYS_ON_LIVE("Always-On Live", "Continuous Voice")
}

enum class TranslatorDirection(val label: String) {
    OFF("Off"),
    HI_TO_EN("Hindi → English"),
    EN_TO_HI("English → Hindi")
}

enum class LectureMicSource(val label: String) {
    BAND_MIC("Smart Band Mic"),
    PHONE_MIC("Phone Mic")
}

enum class OfflineVoiceLanguage(val code: String, val label: String) {
    HINDI("hi", "हिन्दी (Devanagari)"),
    ENGLISH_IN("en-in", "English / Hinglish")
}

enum class OfflineSpeechEngineStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    READY,
    ERROR
}

data class SavedDocumentRecord(
    val key: String,
    val labelHindi: String,
    val displayName: String,
    val mimeType: String = "*/*",
    val localFilePath: String = "",
    val backupFilePath: String = "",
    val savedAtMs: Long = System.currentTimeMillis()
)

enum class AppNavigationTarget {
    TASK_AGENT,
    NORMAL_AI,
    NOTES_PDF,
    BAND_HUB,
    SETTINGS
}

data class PendingDocumentPickRequest(
    val key: String,
    val labelHindi: String,
    val requestId: Long = System.currentTimeMillis()
)

data class PendingNavigationRequest(
    val target: AppNavigationTarget,
    val requestId: Long = System.currentTimeMillis()
)

data class PendingUpfrontInputPrompt(
    val taskCommand: String,
    val promptTitleHindi: String,
    val fields: List<UpfrontInputFieldSpec>
)

data class AgentLiveState(
    val status: AgentRunStatus = AgentRunStatus.IDLE,
    val activeGoal: String = "",
    val currentStep: Int = 0,
    val maxSteps: Int = 16,
    val liveStatusLine: String = "TapMind Ready • Normal Live AI Open",
    val activeActionBadge: String = "IDLE",
    val activeModel: String = "Base URL Auto",
    val isVoiceMuted: Boolean = false,
    val isSpeaking: Boolean = false,
    val isListeningVoice: Boolean = false,
    val isHeyMindWakeWordEnabled: Boolean = false,
    val isWakeWordListening: Boolean = false,
    val lastSpokenDevanagari: String = "",
    val pendingUpfrontInputs: PendingUpfrontInputPrompt? = null,
    val savedUserFields: Map<String, String> = emptyMap(),
    val savedDocuments: Map<String, SavedDocumentRecord> = emptyMap(),
    val isTaskCompletedPaused: Boolean = false,
    val pendingUnlockTaskCommand: String? = null,
    val activeAppMode: TapMindAppMode = TapMindAppMode.NORMAL_MODE,
    val isAutoIntentRoutingEnabled: Boolean = false,
    val lastAutoRouteDecision: String = "",
    val activationMode: BandActivationMode = BandActivationMode.BAND_BUTTON,
    val translatorMode: TranslatorDirection = TranslatorDirection.OFF,
    val activeTimerLabel: String = "",
    val activeTimerRemainingSec: Int = 0,
    val isAlarmRinging: Boolean = false,
    val ringingAlarmLabel: String = "",
    val isRecordingLecture: Boolean = false,
    val lectureRecordingSeconds: Int = 0,
    val isProcessingLecturePdf: Boolean = false,
    val lectureMicSource: LectureMicSource = LectureMicSource.PHONE_MIC,
    val isNormalAiResponding: Boolean = false,
    val isNormalLiveWsConnected: Boolean = false,
    val isNormalLiveWsConnecting: Boolean = false,
    val isNormalLiveVoiceLoopActive: Boolean = false,
    val normalLiveWsModel: String = "",
    val normalLiveWsLatencyMs: Long = 0L,
    val normalLivePartialTranscript: String = "",
    val isTaskLiveWsConnected: Boolean = false,
    val isTaskLiveWsConnecting: Boolean = false,
    val isTaskLiveVoiceLoopActive: Boolean = false,
    val taskLiveWsModel: String = "",
    val taskLiveWsLatencyMs: Long = 0L,
    val liveGoogleSearchStatus: String = "",
    val lastBandAudioBlockedNotice: String = "",
    val lastBandHubFeedback: String = "",
    val isFloatingSkydiveActive: Boolean = false,
    val isFloatingListeningGlow: Boolean = false,
    val floatingReplyText: String = "",
    val floatingReplySeq: Long = 0L,
    val floatingStatusSummary: String = "",
    val isFloatingTtsModeEnabled: Boolean = false,
    val isDemoMaxStreamingEnabled: Boolean = false,
    val isScreenHighlighterEnabled: Boolean = true,
    val demoMaxLiveFramesSentCount: Int = 0,
    val activeScreenHighlightLabel: String = "",
    val offlineSpeechStatus: OfflineSpeechEngineStatus = OfflineSpeechEngineStatus.NOT_INSTALLED,
    val offlineSpeechDownloadPct: Int = 0,
    val offlineSpeechActiveLang: OfflineVoiceLanguage = OfflineVoiceLanguage.HINDI,
    val offlineSpeechStatusText: String = "Offline voice engine initializing...",
    val taskSubMode: TaskSubMode = TaskSubMode.EXECUTE_MODE,
    val taskPlanOverview: String = "",
    val taskPlanItems: List<TaskPlanHeadingItem> = emptyList(),
    val activePlanItemIndex: Int = -1,
    val queuedPlanBatchesCount: Int = 0,
    val lastTaskError: String = ""
) {
    val isActiveOrPaused: Boolean
        get() = status == AgentRunStatus.PLANNING ||
            status == AgentRunStatus.AWAITING_UPFRONT_INPUTS ||
            status == AgentRunStatus.RUNNING ||
            status == AgentRunStatus.ASKING_USER_VOICE ||
            status == AgentRunStatus.PAUSED
}

object AgentRuntimeState {
    private const val PREFS_NAME = "tapmind_upfront_user_vault"
    private const val KEY_VAULT_JSON = "saved_user_fields_json"
    private const val KEY_DOCUMENTS_JSON = "saved_documents_vault_json"
    private const val KEY_WAKE_WORD_ENABLED = "hey_mind_wake_word_enabled"
    private const val KEY_APP_MODE = "tapmind_active_app_mode_v2"
    private const val KEY_AUTO_INTENT_ROUTING = "tapmind_auto_intent_routing"
    private const val KEY_ACTIVATION_MODE = "tapmind_band_activation_mode"
    private const val KEY_TRANSLATOR_MODE = "tapmind_translator_mode"
    private const val KEY_LECTURE_MIC_SOURCE = "tapmind_lecture_mic_source"
    private const val KEY_FLOATING_TTS_MODE = "tapmind_floating_tts_mode_enabled"
    private const val KEY_DEMO_MAX_STREAMING = "tapmind_demo_max_vision_streaming"
    private const val KEY_SCREEN_HIGHLIGHTER_ENABLED = "tapmind_screen_highlighter_enabled"
    private const val KEY_OFFLINE_VOICE_LANG = "tapmind_offline_voice_lang"
    private const val KEY_TASK_SUB_MODE = "tapmind_task_sub_mode"

    private val vaultJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _state = MutableStateFlow(AgentLiveState())
    val state: StateFlow<AgentLiveState> = _state.asStateFlow()

    private val _pendingDocumentPickRequest = MutableStateFlow<PendingDocumentPickRequest?>(null)
    val pendingDocumentPickRequest: StateFlow<PendingDocumentPickRequest?> = _pendingDocumentPickRequest.asStateFlow()

    private val _pendingNavigationRequest = MutableStateFlow<PendingNavigationRequest?>(null)
    val pendingNavigationRequest: StateFlow<PendingNavigationRequest?> = _pendingNavigationRequest.asStateFlow()

    fun requestDocumentPickFromPhone(key: String, labelHindi: String) {
        val cleanLabel = labelHindi.trim().ifBlank { "Saved Document" }
        val cleanKey = key.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_]+"), "_")
            .trim('_')
            .ifBlank {
                cleanLabel.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')
                    .ifBlank { "doc_${System.currentTimeMillis()}" }
            }
        _pendingDocumentPickRequest.value = PendingDocumentPickRequest(
            key = cleanKey,
            labelHindi = cleanLabel
        )
    }

    fun clearPendingDocumentPickRequest() {
        _pendingDocumentPickRequest.value = null
    }

    fun requestUiNavigation(target: AppNavigationTarget) {
        _pendingNavigationRequest.value = PendingNavigationRequest(target = target)
    }

    fun clearPendingUiNavigation() {
        _pendingNavigationRequest.value = null
    }

    @Volatile
    private var vaultLoaded = false

    private const val DOC_VAULT_INTERNAL_DIR = "tapmind_doc_vault"
    private const val DOC_VAULT_EXTERNAL_SUBDIR = "TapMindVault/Documents"
    private const val DOC_MANIFEST_FILE_NAME = "documents_manifest.json"

    private fun internalDocManifestFile(appCtx: Context): File {
        val dir = File(appCtx.filesDir, DOC_VAULT_INTERNAL_DIR).apply { mkdirs() }
        return File(dir, DOC_MANIFEST_FILE_NAME)
    }

    private fun externalDocVaultDir(appCtx: Context): File? {
        return runCatching {
            val baseDir = appCtx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: return null
            File(baseDir, DOC_VAULT_EXTERNAL_SUBDIR).apply { mkdirs() }
        }.getOrNull()
    }

    private fun externalDocManifestFile(appCtx: Context): File? {
        return runCatching {
            val baseDir = appCtx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: return null
            val dir = File(baseDir, "TapMindVault").apply { mkdirs() }
            File(dir, DOC_MANIFEST_FILE_NAME)
        }.getOrNull()
    }

    private fun writeTextAtomically(file: File, content: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }

    private fun exportDocumentCopyToPublicDocuments(
        appCtx: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val resolver = appCtx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/TapMind")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val itemUri = resolver.insert(collection, values) ?: return
            resolver.openOutputStream(itemUri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            }
            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(itemUri, doneValues, null, null)
        }
    }

    private fun persistDocumentsAndFieldsLocked(
        appCtx: Context,
        docs: Map<String, SavedDocumentRecord>,
        fields: Map<String, String>
    ) {
        val docsJson = serializeDocumentsMap(docs)
        runCatching {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val fieldsObj = JSONObject()
            fields.forEach { (k, v) -> fieldsObj.put(k, v) }
            prefs.edit()
                .putString(KEY_DOCUMENTS_JSON, docsJson)
                .putString(KEY_VAULT_JSON, fieldsObj.toString())
                .commit()
        }
        writeTextAtomically(internalDocManifestFile(appCtx), docsJson)
        externalDocManifestFile(appCtx)?.let { writeTextAtomically(it, docsJson) }
    }

    fun serializeDocumentsMap(docs: Map<String, SavedDocumentRecord>): String {
        val entries = docs.entries.associate { (k, rec) ->
            k to JsonObject(
                mapOf(
                    "key" to JsonPrimitive(rec.key),
                    "labelHindi" to JsonPrimitive(rec.labelHindi),
                    "displayName" to JsonPrimitive(rec.displayName),
                    "mimeType" to JsonPrimitive(rec.mimeType),
                    "localFilePath" to JsonPrimitive(rec.localFilePath),
                    "backupFilePath" to JsonPrimitive(rec.backupFilePath),
                    "savedAtMs" to JsonPrimitive(rec.savedAtMs)
                )
            )
        }
        return JsonObject(entries).toString()
    }

    fun deserializeDocumentsMap(rawJson: String): Map<String, SavedDocumentRecord> {
        if (rawJson.isBlank()) return emptyMap()
        return runCatching {
            val root = vaultJson.parseToJsonElement(rawJson) as? JsonObject ?: return emptyMap()
            val result = linkedMapOf<String, SavedDocumentRecord>()
            for ((k, el) in root) {
                val obj = el as? JsonObject ?: continue
                val key = (obj["key"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: k
                val labelHindi = (obj["labelHindi"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val displayName = (obj["displayName"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val mimeType = (obj["mimeType"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "*/*" }
                val localFilePath = (obj["localFilePath"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val backupFilePath = (obj["backupFilePath"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val savedAtMs = (obj["savedAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L
                if (key.isNotBlank() && displayName.isNotBlank()) {
                    result[key] = SavedDocumentRecord(
                        key = key,
                        labelHindi = labelHindi.ifBlank { displayName },
                        displayName = displayName,
                        mimeType = mimeType,
                        localFilePath = localFilePath,
                        backupFilePath = backupFilePath,
                        savedAtMs = savedAtMs
                    )
                }
            }
            result
        }.getOrDefault(emptyMap())
    }

    fun ensureVaultLoaded(context: Context) {
        if (vaultLoaded) return
        synchronized(this) {
            if (vaultLoaded) return
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_VAULT_JSON, "{}").orEmpty()
            val rawDocs = prefs.getString(KEY_DOCUMENTS_JSON, "{}").orEmpty()
            val wakeWordOn = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false)
            val savedAppMode = runCatching {
                TapMindAppMode.valueOf(prefs.getString(KEY_APP_MODE, TapMindAppMode.NORMAL_MODE.name).orEmpty())
            }.getOrDefault(TapMindAppMode.NORMAL_MODE).let { mode ->
                if (mode == TapMindAppMode.AUTO_MODE) TapMindAppMode.NORMAL_MODE else mode
            }
            val savedActivation = runCatching {
                BandActivationMode.valueOf(prefs.getString(KEY_ACTIVATION_MODE, BandActivationMode.BAND_BUTTON.name).orEmpty())
            }.getOrDefault(BandActivationMode.BAND_BUTTON)
            val savedTranslator = runCatching {
                TranslatorDirection.valueOf(prefs.getString(KEY_TRANSLATOR_MODE, TranslatorDirection.OFF.name).orEmpty())
            }.getOrDefault(TranslatorDirection.OFF)
            val savedLectureMic = runCatching {
                LectureMicSource.valueOf(prefs.getString(KEY_LECTURE_MIC_SOURCE, LectureMicSource.BAND_MIC.name).orEmpty())
            }.getOrDefault(LectureMicSource.BAND_MIC)
            val savedFloatingTts = prefs.getBoolean(KEY_FLOATING_TTS_MODE, false)
            val savedDemoMaxStreaming = prefs.getBoolean(KEY_DEMO_MAX_STREAMING, false)
            val savedScreenHighlighter = prefs.getBoolean(KEY_SCREEN_HIGHLIGHTER_ENABLED, true)
            val savedOfflineLang = runCatching {
                OfflineVoiceLanguage.valueOf(prefs.getString(KEY_OFFLINE_VOICE_LANG, OfflineVoiceLanguage.HINDI.name).orEmpty())
            }.getOrDefault(OfflineVoiceLanguage.HINDI)
            val savedTaskSubMode = TaskSubMode.EXECUTE_MODE
            if (prefs.getString(KEY_TASK_SUB_MODE, "") != TaskSubMode.EXECUTE_MODE.name) {
                prefs.edit().putString(KEY_TASK_SUB_MODE, TaskSubMode.EXECUTE_MODE.name).apply()
            }
            prefs.edit()
                .remove("tapmind_task_mode_testing_bypass")
                .remove("tapmind_normal_mode_testing_bypass")
                .remove("tapmind_deepx_testing_bypass")
                .apply()

            val map = linkedMapOf<String, String>()
            runCatching {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k).trim()
                    if (k.isNotBlank() && v.isNotBlank()) {
                        map[k] = v
                    }
                }
            }

            // Auto-recover saved documents from internal or external phone storage manifest if prefs were ever cleared
            val internalManifestFile = internalDocManifestFile(appCtx)
            val externalManifestFile = externalDocManifestFile(appCtx)
            val fromPrefs = deserializeDocumentsMap(rawDocs)
            val fromInternal = runCatching {
                if (internalManifestFile.exists()) deserializeDocumentsMap(internalManifestFile.readText(Charsets.UTF_8)) else emptyMap()
            }.getOrDefault(emptyMap())
            val fromExternal = runCatching {
                if (externalManifestFile != null && externalManifestFile.exists()) {
                    deserializeDocumentsMap(externalManifestFile.readText(Charsets.UTF_8))
                } else {
                    emptyMap()
                }
            }.getOrDefault(emptyMap())

            val recoveredRaw = when {
                fromInternal.isNotEmpty() -> fromInternal
                fromExternal.isNotEmpty() -> fromExternal
                else -> fromPrefs
            }

            // Self-heal missing primary/backup file copies without ever auto-deleting user's saved document records
            var healedAny = (fromPrefs.isEmpty() && recoveredRaw.isNotEmpty()) ||
                (recoveredRaw.isNotEmpty() && !internalManifestFile.exists()) ||
                (recoveredRaw.isNotEmpty() && externalManifestFile != null && !externalManifestFile.exists())
            val extDir = externalDocVaultDir(appCtx)
            val intDir = File(appCtx.filesDir, DOC_VAULT_INTERNAL_DIR).apply { mkdirs() }
            val loadedDocs = linkedMapOf<String, SavedDocumentRecord>()
            recoveredRaw.forEach { (k, rec) ->
                val localFile = rec.localFilePath.takeIf { it.isNotBlank() }?.let { File(it) }
                val backupFile = rec.backupFilePath.takeIf { it.isNotBlank() }?.let { File(it) }
                    ?: extDir?.let { dir ->
                        localFile?.name?.let { name -> File(dir, name) }
                    }

                var finalLocalPath = rec.localFilePath
                var finalBackupPath = backupFile?.absolutePath.orEmpty()

                if (localFile != null && !localFile.exists() && backupFile != null && backupFile.exists()) {
                    val restored = runCatching {
                        val dest = File(intDir, backupFile.name)
                        backupFile.copyTo(dest, overwrite = true)
                        dest.absolutePath
                    }.getOrNull()
                    if (!restored.isNullOrBlank()) {
                        finalLocalPath = restored
                        healedAny = true
                    } else {
                        finalLocalPath = backupFile.absolutePath
                        healedAny = true
                    }
                } else if (localFile != null && localFile.exists() && backupFile != null && !backupFile.exists()) {
                    runCatching {
                        backupFile.parentFile?.mkdirs()
                        localFile.copyTo(backupFile, overwrite = true)
                        finalBackupPath = backupFile.absolutePath
                        healedAny = true
                    }
                }

                val healedRecord = rec.copy(
                    localFilePath = finalLocalPath,
                    backupFilePath = finalBackupPath
                )
                loadedDocs[k] = healedRecord
                if (!map.containsKey(k)) {
                    map[k] = "SAVED_DOCUMENT: ${healedRecord.displayName} (${healedRecord.mimeType}) | file=${healedRecord.localFilePath}"
                    healedAny = true
                }
            }

            if (healedAny && loadedDocs.isNotEmpty()) {
                persistDocumentsAndFieldsLocked(appCtx, loadedDocs, map)
            }

            _state.value = _state.value.copy(
                savedUserFields = map,
                savedDocuments = loadedDocs,
                isHeyMindWakeWordEnabled = wakeWordOn,
                isAutoIntentRoutingEnabled = false,
                activeAppMode = savedAppMode,
                activationMode = savedActivation,
                translatorMode = savedTranslator,
                lectureMicSource = savedLectureMic,
                isFloatingTtsModeEnabled = savedFloatingTts,
                isDemoMaxStreamingEnabled = savedDemoMaxStreaming,
                isScreenHighlighterEnabled = savedScreenHighlighter,
                offlineSpeechActiveLang = savedOfflineLang,
                taskSubMode = savedTaskSubMode
            )
            vaultLoaded = true
        }
    }

    fun setActiveAppMode(context: Context, mode: TapMindAppMode) {
        ensureVaultLoaded(context)
        val normalizedMode = if (mode == TapMindAppMode.AUTO_MODE) TapMindAppMode.NORMAL_MODE else mode
        _state.value = _state.value.copy(activeAppMode = normalizedMode)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_APP_MODE, normalizedMode.name)
                .apply()
        }
    }

    fun setTaskSubMode(context: Context, subMode: TaskSubMode) {
        ensureVaultLoaded(context)
        _state.value = _state.value.copy(taskSubMode = subMode)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TASK_SUB_MODE, subMode.name)
                .apply()
        }
    }

    fun setTaskPlanItems(overview: String, items: List<TaskPlanHeadingItem>) {
        val normalized = items.mapIndexed { idx, item ->
            item.copy(id = idx + 1)
        }
        _state.value = _state.value.copy(
            taskPlanOverview = overview.trim(),
            taskPlanItems = normalized,
            activePlanItemIndex = if (normalized.isNotEmpty()) 0 else -1
        )
    }

    fun markTaskPlanItemRunning(index: Int) {
        val current = _state.value.taskPlanItems
        if (index !in current.indices) return
        val updated = current.mapIndexed { idx, item ->
            when {
                idx < index && item.status == TaskPlanStatus.RUNNING -> item.copy(status = TaskPlanStatus.COMPLETED)
                idx == index -> item.copy(status = TaskPlanStatus.RUNNING)
                else -> item
            }
        }
        _state.value = _state.value.copy(
            taskPlanItems = updated,
            activePlanItemIndex = index
        )
    }

    fun markTaskPlanItemCompleted(index: Int) {
        val current = _state.value.taskPlanItems
        if (index !in current.indices) return
        val updated = current.mapIndexed { idx, item ->
            if (idx == index) {
                item.copy(
                    status = TaskPlanStatus.COMPLETED,
                    subTasks = item.subTasks.map { it.copy(isCompleted = true) }
                )
            } else {
                item
            }
        }
        _state.value = _state.value.copy(taskPlanItems = updated)
    }

    fun markTaskPlanItemFailed(index: Int) {
        val current = _state.value.taskPlanItems
        if (index !in current.indices) return
        val updated = current.mapIndexed { idx, item ->
            if (idx == index) item.copy(status = TaskPlanStatus.FAILED) else item
        }
        _state.value = _state.value.copy(taskPlanItems = updated)
    }

    fun updateTaskPlanItemSubSteps(index: Int, completedSubStepsCount: Int) {
        val current = _state.value.taskPlanItems
        if (index !in current.indices) return
        val updated = current.mapIndexed { idx, item ->
            if (idx == index && item.subTasks.isNotEmpty()) {
                item.copy(
                    subTasks = item.subTasks.mapIndexed { sIdx, sub ->
                        if (sIdx < completedSubStepsCount) sub.copy(isCompleted = true) else sub
                    }
                )
            } else {
                item
            }
        }
        _state.value = _state.value.copy(taskPlanItems = updated)
    }

    fun appendTaskPlanItems(overviewIfBlank: String, extraItems: List<TaskPlanHeadingItem>): List<TaskPlanHeadingItem> {
        if (extraItems.isEmpty()) return _state.value.taskPlanItems
        val existing = _state.value.taskPlanItems
        val combined = (existing + extraItems).mapIndexed { idx, item ->
            item.copy(id = idx + 1)
        }
        val nextOverview = _state.value.taskPlanOverview.ifBlank { overviewIfBlank.trim() }
        val nextActive = if (_state.value.activePlanItemIndex in combined.indices) {
            _state.value.activePlanItemIndex
        } else {
            combined.indexOfFirst { it.status == TaskPlanStatus.RUNNING || it.status == TaskPlanStatus.PENDING }
                .takeIf { it >= 0 } ?: 0
        }
        _state.value = _state.value.copy(
            taskPlanOverview = nextOverview,
            taskPlanItems = combined,
            activePlanItemIndex = nextActive
        )
        return combined
    }

    fun clearTaskPlanItems() {
        _state.value = _state.value.copy(
            taskPlanOverview = "",
            taskPlanItems = emptyList(),
            activePlanItemIndex = -1
        )
    }

    fun setLastTaskError(errorText: String) {
        _state.value = _state.value.copy(lastTaskError = errorText.trim().take(280))
    }

    fun setQueuedPlanBatchesCount(count: Int) {
        _state.value = _state.value.copy(queuedPlanBatchesCount = count.coerceAtLeast(0))
    }

    fun setAutoIntentRoutingEnabled(context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        ensureVaultLoaded(context)
        _state.value = _state.value.copy(isAutoIntentRoutingEnabled = false)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_INTENT_ROUTING, false)
                .apply()
        }
    }

    fun setActivationMode(context: Context, mode: BandActivationMode) {
        ensureVaultLoaded(context)
        val wakeWordEnabled = mode == BandActivationMode.WAKE_WORD
        _state.value = _state.value.copy(
            activationMode = mode,
            isHeyMindWakeWordEnabled = wakeWordEnabled,
            isWakeWordListening = if (wakeWordEnabled) _state.value.isWakeWordListening else false
        )
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ACTIVATION_MODE, mode.name)
                .putBoolean(KEY_WAKE_WORD_ENABLED, wakeWordEnabled)
                .apply()
        }
    }

    fun setTranslatorMode(context: Context, mode: TranslatorDirection) {
        ensureVaultLoaded(context)
        _state.value = _state.value.copy(translatorMode = mode)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TRANSLATOR_MODE, mode.name)
                .apply()
        }
    }

    fun setLectureMicSource(context: Context, source: LectureMicSource) {
        ensureVaultLoaded(context)
        _state.value = _state.value.copy(lectureMicSource = source)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LECTURE_MIC_SOURCE, source.name)
                .apply()
        }
    }

    fun setFloatingTtsModeEnabled(context: Context, enabled: Boolean) {
        ensureVaultLoaded(context)
        _state.value = _state.value.copy(isFloatingTtsModeEnabled = enabled)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_FLOATING_TTS_MODE, enabled)
                .apply()
        }
    }

    fun setDemoMaxStreamingEnabled(context: Context, enabled: Boolean) {
        ensureVaultLoaded(context)
        _state.value = _state.value.copy(
            isDemoMaxStreamingEnabled = enabled,
            demoMaxLiveFramesSentCount = if (!enabled) 0 else _state.value.demoMaxLiveFramesSentCount
        )
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DEMO_MAX_STREAMING, enabled)
                .apply()
        }
    }

    fun setScreenHighlighterEnabled(context: Context, enabled: Boolean) {
        ensureVaultLoaded(context)
        _state.value = _state.value.copy(
            isScreenHighlighterEnabled = enabled,
            activeScreenHighlightLabel = if (!enabled) "" else _state.value.activeScreenHighlightLabel
        )
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SCREEN_HIGHLIGHTER_ENABLED, enabled)
                .apply()
        }
    }

    fun setOfflineVoiceLanguage(context: Context, language: OfflineVoiceLanguage) {
        ensureVaultLoaded(context)
        _state.value = _state.value.copy(offlineSpeechActiveLang = language)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_OFFLINE_VOICE_LANG, language.name)
                .apply()
        }
    }

    fun setHeyMindWakeWordEnabled(context: Context, enabled: Boolean): Boolean {
        ensureVaultLoaded(context)
        val nextActivation = if (enabled) {
            BandActivationMode.WAKE_WORD
        } else if (_state.value.activationMode == BandActivationMode.WAKE_WORD) {
            BandActivationMode.BAND_BUTTON
        } else {
            _state.value.activationMode
        }
        _state.value = _state.value.copy(
            isHeyMindWakeWordEnabled = enabled,
            activationMode = nextActivation,
            isWakeWordListening = if (enabled) _state.value.isWakeWordListening else false
        )
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_WAKE_WORD_ENABLED, enabled)
                .putString(KEY_ACTIVATION_MODE, nextActivation.name)
                .apply()
        }
        return enabled
    }

    fun toggleHeyMindWakeWord(context: Context): Boolean {
        ensureVaultLoaded(context)
        return setHeyMindWakeWordEnabled(context, !_state.value.isHeyMindWakeWordEnabled)
    }

    fun saveUserFieldsToVault(context: Context, newFields: Map<String, String>) {
        ensureVaultLoaded(context)
        val merged = linkedMapOf<String, String>()
        merged.putAll(_state.value.savedUserFields)
        newFields.forEach { (k, v) ->
            val cleanK = k.trim()
            val cleanV = v.trim()
            if (cleanK.isNotBlank() && cleanV.isNotBlank()) {
                merged[cleanK] = cleanV
            }
        }
        _state.value = _state.value.copy(savedUserFields = merged)
        runCatching {
            val obj = JSONObject()
            merged.forEach { (k, v) -> obj.put(k, v) }
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_VAULT_JSON, obj.toString())
                .apply()
        }
    }

    fun saveDocumentToVaultFromUri(
        context: Context,
        key: String,
        labelHindi: String,
        uri: Uri
    ): SavedDocumentRecord? {
        ensureVaultLoaded(context)
        val appCtx = context.applicationContext
        val cleanKey = key.trim().lowercase().replace(Regex("[^a-z0-9_]+"), "_").ifBlank {
            "doc_${System.currentTimeMillis()}"
        }
        val resolver = appCtx.contentResolver
        val mimeType = runCatching { resolver.getType(uri) }.getOrNull().orEmpty().ifBlank { "application/octet-stream" }
        var displayName = "document_${System.currentTimeMillis()}"
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)?.trim().orEmpty()
                        if (name.isNotBlank()) displayName = name
                    }
                }
            }
        }
        val vaultDir = File(appCtx.filesDir, DOC_VAULT_INTERNAL_DIR).apply { mkdirs() }
        val safeFileName = "${cleanKey}_${displayName.replace(Regex("[^A-Za-z0-9._-]+"), "_")}"
        val destFile = File(vaultDir, safeFileName)
        val copied = runCatching {
            resolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
                true
            } ?: false
        }.getOrDefault(false)
        if (!copied || !destFile.exists()) return null

        // Mirror permanent backup copy to phone external Documents storage (zero storage permission required)
        val backupFilePath = runCatching {
            val extDir = externalDocVaultDir(appCtx) ?: return@runCatching ""
            val backupFile = File(extDir, safeFileName)
            destFile.copyTo(backupFile, overwrite = true)
            backupFile.absolutePath
        }.getOrDefault("")

        // Also export a user-visible permanent copy to Phone Storage -> Documents/TapMind (Android 10+)
        exportDocumentCopyToPublicDocuments(
            appCtx = appCtx,
            sourceFile = destFile,
            displayName = safeFileName,
            mimeType = mimeType
        )

        val record = SavedDocumentRecord(
            key = cleanKey,
            labelHindi = labelHindi.trim().ifBlank { displayName },
            displayName = displayName,
            mimeType = mimeType,
            localFilePath = destFile.absolutePath,
            backupFilePath = backupFilePath,
            savedAtMs = System.currentTimeMillis()
        )
        val mergedDocs = linkedMapOf<String, SavedDocumentRecord>()
        mergedDocs.putAll(_state.value.savedDocuments)
        mergedDocs[cleanKey] = record

        val mergedFields = linkedMapOf<String, String>()
        mergedFields.putAll(_state.value.savedUserFields)
        mergedFields[cleanKey] = "SAVED_DOCUMENT: ${record.displayName} (${record.mimeType}) | file=${record.localFilePath}"

        _state.value = _state.value.copy(
            savedDocuments = mergedDocs,
            savedUserFields = mergedFields
        )
        persistDocumentsAndFieldsLocked(appCtx, mergedDocs, mergedFields)
        return record
    }

    fun removeDocumentFromVault(context: Context, key: String) {
        ensureVaultLoaded(context)
        val appCtx = context.applicationContext
        val trimmedKey = key.trim()
        val matchedKey = _state.value.savedDocuments.keys.firstOrNull {
            it.equals(trimmedKey, ignoreCase = true)
        } ?: trimmedKey
        val existing = _state.value.savedDocuments[matchedKey]
        if (existing != null) {
            if (existing.localFilePath.isNotBlank()) {
                runCatching { File(existing.localFilePath).delete() }
            }
            if (existing.backupFilePath.isNotBlank()) {
                runCatching { File(existing.backupFilePath).delete() }
            }
        }
        val updatedDocs = _state.value.savedDocuments - matchedKey
        val updatedFields = _state.value.savedUserFields - matchedKey
        _state.value = _state.value.copy(
            savedDocuments = updatedDocs,
            savedUserFields = updatedFields
        )
        persistDocumentsAndFieldsLocked(appCtx, updatedDocs, updatedFields)
    }

    fun removeSavedUserField(context: Context, keyOrQuery: String): String? {
        ensureVaultLoaded(context)
        val appCtx = context.applicationContext
        val q = keyOrQuery.trim().lowercase(Locale.ROOT)
        val matchedKey = _state.value.savedUserFields.keys.firstOrNull { it.lowercase(Locale.ROOT) == q }
            ?: _state.value.savedUserFields.keys.firstOrNull { it.lowercase(Locale.ROOT).contains(q) }
            ?: return null
        val updatedFields = _state.value.savedUserFields - matchedKey
        _state.value = _state.value.copy(savedUserFields = updatedFields)
        persistDocumentsAndFieldsLocked(appCtx, _state.value.savedDocuments, updatedFields)
        return matchedKey
    }

    fun findDocumentByQuery(context: Context, query: String): SavedDocumentRecord? {
        ensureVaultLoaded(context)
        val docs = _state.value.savedDocuments.values.toList()
        if (docs.isEmpty()) return null
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isBlank()) return docs.maxByOrNull { it.savedAtMs }
        return docs.firstOrNull { it.key.lowercase(Locale.ROOT) == q }
            ?: docs.firstOrNull { it.labelHindi.lowercase(Locale.ROOT) == q }
            ?: docs.firstOrNull {
                it.key.lowercase(Locale.ROOT).contains(q) ||
                    it.labelHindi.lowercase(Locale.ROOT).contains(q) ||
                    it.displayName.lowercase(Locale.ROOT).contains(q)
            }
    }

    fun saveTextDocumentToVault(
        context: Context,
        key: String,
        labelHindi: String,
        content: String,
        extension: String = "txt"
    ): SavedDocumentRecord? {
        ensureVaultLoaded(context)
        val cleanText = content.trim()
        if (cleanText.isBlank()) return null
        val appCtx = context.applicationContext
        val safeLabel = labelHindi.trim().ifBlank { "TapMind Document" }
        val cleanKey = key.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_]+"), "_")
            .trim('_')
            .ifBlank {
                safeLabel.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')
                    .ifBlank { "doc_${System.currentTimeMillis()}" }
            }
        val safeExt = extension.trim().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "").ifBlank { "txt" }
        val displayName = "${cleanKey}.$safeExt"
        val mime = when (safeExt) {
            "md" -> "text/markdown"
            "json" -> "application/json"
            else -> "text/plain"
        }

        val internalDir = File(appCtx.filesDir, DOC_VAULT_INTERNAL_DIR).apply { mkdirs() }
        val targetFile = File(internalDir, "${cleanKey}_$displayName")
        val backupFile = externalDocVaultDir(appCtx)?.let { File(it, "${cleanKey}_$displayName") }

        return runCatching {
            targetFile.writeText(cleanText, Charsets.UTF_8)
            if (backupFile != null) {
                runCatching { backupFile.writeText(cleanText, Charsets.UTF_8) }
            }
            val record = SavedDocumentRecord(
                key = cleanKey,
                labelHindi = safeLabel,
                displayName = displayName,
                mimeType = mime,
                localFilePath = targetFile.absolutePath,
                backupFilePath = backupFile?.takeIf { it.exists() }?.absolutePath.orEmpty(),
                savedAtMs = System.currentTimeMillis()
            )
            val mergedDocs = _state.value.savedDocuments + (cleanKey to record)
            val mergedFields = _state.value.savedUserFields + (cleanKey to "${record.labelHindi} (${record.displayName})")
            _state.value = _state.value.copy(
                savedDocuments = mergedDocs,
                savedUserFields = mergedFields
            )
            persistDocumentsAndFieldsLocked(appCtx, mergedDocs, mergedFields)
            record
        }.getOrNull()
    }

    private fun resolveExistingDocFile(doc: SavedDocumentRecord): File? {
        val primary = doc.localFilePath.takeIf { it.isNotBlank() }?.let { File(it) }
        val backup = doc.backupFilePath.takeIf { it.isNotBlank() }?.let { File(it) }
        return when {
            primary != null && primary.exists() -> primary
            backup != null && backup.exists() -> backup
            else -> null
        }
    }

    fun openSavedDocumentExternally(context: Context, query: String): Pair<Boolean, String> {
        val doc = findDocumentByQuery(context, query)
            ?: return false to "Document Vault me '$query' naam ka koi document nahi mila."
        val file = resolveExistingDocFile(doc)
            ?: return false to "'${doc.labelHindi}' ki file phone storage par missing hai."
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull() ?: return false to "FileProvider URI generate nahi ho saka."
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, doc.mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching {
            context.startActivity(
                Intent.createChooser(viewIntent, "Open ${doc.labelHindi}").apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        }.getOrDefault(false)
        return if (launched) {
            true to "📄 '${doc.labelHindi}' (${doc.displayName}) open kar diya gaya hai."
        } else {
            false to "Is file type (${doc.mimeType}) ko kholne wala app device par nahi mila."
        }
    }

    /**
     * Releases/Exports a vaulted document out to public Downloads/TapMind AND opens the system Share Sheet
     * so user can save a public copy or send to WhatsApp/Email/Drive cleanly.
     */
    fun releaseOrShareSavedDocument(context: Context, query: String): Pair<Boolean, String> {
        val doc = findDocumentByQuery(context, query)
            ?: return false to "Document Vault me '$query' naam ka koi document nahi mila."
        val file = resolveExistingDocFile(doc)
            ?: return false to "'${doc.labelHindi}' ki file phone storage par missing hai."

        var exportedDownloadPath = ""
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, doc.displayName)
                    put(MediaStore.Downloads.MIME_TYPE, doc.mimeType.ifBlank { "application/octet-stream" })
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TapMind")
                }
                val resolver = context.contentResolver
                val outUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (outUri != null) {
                    resolver.openOutputStream(outUri)?.use { out ->
                        file.inputStream().use { input -> input.copyTo(out) }
                    }
                    exportedDownloadPath = "Downloads/TapMind/${doc.displayName}"
                }
            }
        }

        val shareUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()
        val launchedShare = if (shareUri != null) {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = doc.mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, shareUri)
                putExtra(Intent.EXTRA_SUBJECT, doc.labelHindi)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                context.startActivity(
                    Intent.createChooser(shareIntent, "Release / Share ${doc.labelHindi}").apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                true
            }.getOrDefault(false)
        } else {
            false
        }

        return when {
            exportedDownloadPath.isNotBlank() && launchedShare ->
                true to "📤 '${doc.labelHindi}' ko '$exportedDownloadPath' me release/export kar diya aur Share sheet bhi khol di gayi."
            exportedDownloadPath.isNotBlank() ->
                true to "📤 '${doc.labelHindi}' ko '$exportedDownloadPath' me release/export kar diya gaya."
            launchedShare ->
                true to "📤 '${doc.labelHindi}' ke liye Share sheet khol di gayi hai."
            else ->
                false to "'${doc.labelHindi}' ko release/share nahi kiya ja saka."
        }
    }

    fun getSavedUserFieldsFormatted(): String {
        val fields = _state.value.savedUserFields
        val docs = _state.value.savedDocuments
        if (fields.isEmpty() && docs.isEmpty()) return ""
        return buildString {
            if (fields.isNotEmpty()) {
                fields.entries.forEach { (k, v) ->
                    append("- $k: $v\n")
                }
            }
            if (docs.isNotEmpty()) {
                append("SAVED_DOCUMENTS_VAULT (Already saved permanently — NEVER ask user again for these!):\n")
                docs.values.forEach { d ->
                    append("- [${d.key}] ${d.labelHindi}: \"${d.displayName}\" (${d.mimeType}) -> ${d.localFilePath}\n")
                }
            }
        }.trim()
    }

    private val planExecuteSyncNotes = mutableListOf<String>()

    fun appendPlanExecuteSyncNote(note: String) {
        val clean = note.trim()
        if (clean.isBlank()) return
        synchronized(planExecuteSyncNotes) {
            planExecuteSyncNotes.add(clean)
            while (planExecuteSyncNotes.size > 24) {
                planExecuteSyncNotes.removeAt(0)
            }
        }
    }

    fun getPlanExecuteSyncNotesFormatted(maxNotes: Int = 8): String {
        val snapshot = synchronized(planExecuteSyncNotes) {
            planExecuteSyncNotes.takeLast(maxNotes.coerceAtLeast(1))
        }
        return if (snapshot.isEmpty()) "" else snapshot.joinToString("\n") { "- $it" }
    }

    fun clearPlanExecuteSyncNotes() {
        synchronized(planExecuteSyncNotes) {
            planExecuteSyncNotes.clear()
        }
    }

    fun update(transform: (AgentLiveState) -> AgentLiveState) {
        _state.value = transform(_state.value)
    }

    fun toggleVoiceMute(): Boolean {
        val nextMuted = !_state.value.isVoiceMuted
        _state.value = _state.value.copy(isVoiceMuted = nextMuted)
        return nextMuted
    }

    fun resetToIdle(
        message: String = "TapMind Agent Ready",
        clearFloatingMode: Boolean = false
    ) {
        _state.value = _state.value.copy(
            status = AgentRunStatus.IDLE,
            currentStep = 0,
            liveStatusLine = message,
            activeActionBadge = "IDLE",
            isSpeaking = false,
            isListeningVoice = false,
            isFloatingListeningGlow = false,
            pendingUpfrontInputs = null,
            isTaskCompletedPaused = false,
            isFloatingSkydiveActive = if (clearFloatingMode) false else _state.value.isFloatingSkydiveActive,
            floatingReplyText = if (clearFloatingMode) "" else _state.value.floatingReplyText,
            floatingStatusSummary = if (clearFloatingMode) "" else _state.value.floatingStatusSummary
        )
    }
}
