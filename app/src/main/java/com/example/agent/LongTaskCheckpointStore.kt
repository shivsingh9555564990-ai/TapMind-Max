package com.example.agent

import android.content.Context
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

data class LongTaskCheckpoint(
    val activeUserCommand: String,
    val stepNum: Int = 1,
    val taskStartTimeMs: Long = System.currentTimeMillis(),
    val lastUpdatedAtMs: Long = System.currentTimeMillis(),
    val status: String = STATUS_RUNNING,
    val interruptReason: String = "",
    val milestones: List<String> = emptyList(),
    val completedMilestones: Set<Int> = emptySet(),
    val workingMemoryNotes: List<String> = emptyList(),
    val recentActionHistory: List<String> = emptyList(),
    val failedElementsBlacklist: List<String> = emptyList(),
    val expectedEndScreen: String = "",
    val lastStepVerificationSummary: String = "",
    val lastStepConfirmedSuccess: Boolean = true,
    val activeSearchQueryInSession: String = "",
    val archivedProgressDigest: String = "",
    val autoRecoveryAttemptCount: Int = 0
) {
    companion object {
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_PAUSED = "PAUSED"
        const val STATUS_INTERRUPTED = "INTERRUPTED"
    }
}

/**
 * Atomic disk-backed checkpoint store for 2-4+ hour continuous Task Mode sessions.
 * Ensures that if Android OS, Battery Saver, Bluetooth disconnect, or a crash interrupts
 * TapMindAgentService mid-task, the exact task state, completed steps, and memory survive on disk.
 */
object LongTaskCheckpointStore {
    private const val TAG = "LongTaskCheckpoint"
    private const val PREFS_NAME = "tapmind_long_task_checkpoint_prefs"
    private const val KEY_CHECKPOINT_JSON = "checkpoint_json_v1"
    private const val CHECKPOINT_FILE_NAME = "tapmind_long_task_checkpoint_v1.json"

    private val lock = Any()
    private val jsonParser = Json { ignoreUnknownKeys = true }

    private fun checkpointFile(context: Context): File =
        File(context.applicationContext.filesDir, CHECKPOINT_FILE_NAME)

    fun save(context: Context, checkpoint: LongTaskCheckpoint) {
        synchronized(lock) {
            val appCtx = context.applicationContext
            val bounded = checkpoint.copy(
                lastUpdatedAtMs = System.currentTimeMillis(),
                workingMemoryNotes = checkpoint.workingMemoryNotes.takeLast(30),
                recentActionHistory = checkpoint.recentActionHistory.takeLast(20),
                failedElementsBlacklist = checkpoint.failedElementsBlacklist.takeLast(30),
                archivedProgressDigest = checkpoint.archivedProgressDigest.takeLast(1200),
                lastStepVerificationSummary = checkpoint.lastStepVerificationSummary.take(1000)
            )
            val jsonStr = serializeCheckpoint(bounded)
            runCatching {
                val file = checkpointFile(appCtx)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(jsonStr, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(jsonStr, Charsets.UTF_8)
                    runCatching { tmp.delete() }
                }
            }.onFailure { err ->
                Log.w(TAG, "Checkpoint file write warning: ${err.message}")
            }
            runCatching {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_CHECKPOINT_JSON, jsonStr)
                    .commit()
            }
        }
    }

    fun load(context: Context): LongTaskCheckpoint? {
        synchronized(lock) {
            val appCtx = context.applicationContext
            val fromFile = runCatching {
                val f = checkpointFile(appCtx)
                if (f.exists()) f.readText(Charsets.UTF_8) else ""
            }.getOrDefault("")
            if (fromFile.isNotBlank()) {
                deserializeCheckpoint(fromFile)?.let { return it }
            }
            val fromPrefs = runCatching {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_CHECKPOINT_JSON, "")
                    .orEmpty()
            }.getOrDefault("")
            return deserializeCheckpoint(fromPrefs)
        }
    }

    fun markInterrupted(context: Context, reason: String): LongTaskCheckpoint? {
        synchronized(lock) {
            val existing = load(context) ?: return null
            val updated = existing.copy(
                status = LongTaskCheckpoint.STATUS_INTERRUPTED,
                interruptReason = reason.take(300),
                lastUpdatedAtMs = System.currentTimeMillis()
            )
            save(context, updated)
            return updated
        }
    }

    fun incrementAutoRecoveryAttempt(context: Context): LongTaskCheckpoint? {
        synchronized(lock) {
            val existing = load(context) ?: return null
            val updated = existing.copy(
                autoRecoveryAttemptCount = existing.autoRecoveryAttemptCount + 1,
                lastUpdatedAtMs = System.currentTimeMillis()
            )
            save(context, updated)
            return updated
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            val appCtx = context.applicationContext
            runCatching { checkpointFile(appCtx).delete() }
            runCatching {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_CHECKPOINT_JSON)
                    .commit()
            }
        }
    }

    fun serializeCheckpoint(cp: LongTaskCheckpoint): String {
        return buildJsonObject {
            put("activeUserCommand", cp.activeUserCommand)
            put("stepNum", cp.stepNum)
            put("taskStartTimeMs", cp.taskStartTimeMs)
            put("lastUpdatedAtMs", cp.lastUpdatedAtMs)
            put("status", cp.status)
            put("interruptReason", cp.interruptReason)
            put("milestones", buildJsonArray { cp.milestones.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("completedMilestones", buildJsonArray { cp.completedMilestones.sorted().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("workingMemoryNotes", buildJsonArray { cp.workingMemoryNotes.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("recentActionHistory", buildJsonArray { cp.recentActionHistory.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("failedElementsBlacklist", buildJsonArray { cp.failedElementsBlacklist.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("expectedEndScreen", cp.expectedEndScreen)
            put("lastStepVerificationSummary", cp.lastStepVerificationSummary)
            put("lastStepConfirmedSuccess", cp.lastStepConfirmedSuccess)
            put("activeSearchQueryInSession", cp.activeSearchQueryInSession)
            put("archivedProgressDigest", cp.archivedProgressDigest)
            put("autoRecoveryAttemptCount", cp.autoRecoveryAttemptCount)
        }.toString()
    }

    fun deserializeCheckpoint(rawJson: String): LongTaskCheckpoint? {
        if (rawJson.isBlank()) return null
        return runCatching {
            val obj = jsonParser.parseToJsonElement(rawJson).jsonObject
            val cmd = obj["activeUserCommand"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (cmd.isBlank()) return null

            fun readStringList(key: String): List<String> {
                val arr = runCatching { obj[key]?.jsonArray }.getOrNull() ?: return emptyList()
                return arr.mapNotNull { el ->
                    el.jsonPrimitive.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                }
            }

            val completedSet = runCatching {
                obj["completedMilestones"]?.jsonArray?.mapNotNull { el ->
                    el.jsonPrimitive.intOrNull?.takeIf { it >= 0 }
                }?.toSet()
            }.getOrNull().orEmpty()

            val now = System.currentTimeMillis()
            LongTaskCheckpoint(
                activeUserCommand = cmd,
                stepNum = (obj["stepNum"]?.jsonPrimitive?.intOrNull ?: 1).coerceAtLeast(1),
                taskStartTimeMs = obj["taskStartTimeMs"]?.jsonPrimitive?.longOrNull ?: now,
                lastUpdatedAtMs = obj["lastUpdatedAtMs"]?.jsonPrimitive?.longOrNull ?: now,
                status = obj["status"]?.jsonPrimitive?.contentOrNull ?: LongTaskCheckpoint.STATUS_INTERRUPTED,
                interruptReason = obj["interruptReason"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                milestones = readStringList("milestones"),
                completedMilestones = completedSet,
                workingMemoryNotes = readStringList("workingMemoryNotes"),
                recentActionHistory = readStringList("recentActionHistory"),
                failedElementsBlacklist = readStringList("failedElementsBlacklist"),
                expectedEndScreen = obj["expectedEndScreen"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                lastStepVerificationSummary = obj["lastStepVerificationSummary"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                lastStepConfirmedSuccess = obj["lastStepConfirmedSuccess"]?.jsonPrimitive?.booleanOrNull ?: true,
                activeSearchQueryInSession = obj["activeSearchQueryInSession"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                archivedProgressDigest = obj["archivedProgressDigest"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                autoRecoveryAttemptCount = obj["autoRecoveryAttemptCount"]?.jsonPrimitive?.intOrNull ?: 0
            )
        }.getOrNull()
    }
}
