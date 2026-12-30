package com.example.agent

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

data class LearnedFailureEntry(
    val packageName: String,
    val note: String,
    val occurrences: Int = 1,
    val lastSeenAtMs: Long = System.currentTimeMillis()
)

data class AppPingPongReport(
    val detected: Boolean,
    val bouncedPackages: List<String>,
    val summary: String
)

/**
 * Dynamic, ZERO-hardcode Error & Route Memory Store + App Ping-Pong Loop Detector.
 *
 * - Records real runtime errors / unresponsive routes / close-reopen ping-pong loops
 *   into persistent storage so TapMind remembers past failed paths across steps & tasks.
 * - Never hardcodes app-specific workarounds; gives the AI factual failure history so it
 *   can solve issues directly or pick an alternate source with full intelligence.
 */
object TapMindErrorMemoryStore {
    private const val PREFS_NAME = "tapmind_learned_error_memory_prefs"
    private const val KEY_ENTRIES_JSON = "learned_error_entries_v1"
    private const val MAX_PERSISTED_ENTRIES = 24
    private const val MAX_SUMMARY_ENTRIES = 8

    private val lock = Any()
    private val jsonParser = Json { ignoreUnknownKeys = true }

    private val ignoredSystemPackages = setOf(
        "com.example",
        "com.example.tapmind",
        "com.android.systemui"
    )

    fun recordTransition(
        trail: MutableList<String>,
        packageName: String
    ) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isBlank() || cleanPkg in ignoredSystemPackages) return
        if (trail.lastOrNull() != cleanPkg) {
            trail.add(cleanPkg)
            while (trail.size > 18) {
                trail.removeAt(0)
            }
        }
    }

    /**
     * Detects open-close-reopen or A -> B -> A ping-pong loops in recent package transitions.
     * Example: `["com.youtube", "com.launcher", "com.youtube"]` or
     * `["com.youtube", "com.chrome", "com.youtube", "com.chrome"]`.
     */
    fun detectAppPingPongLoop(
        trail: List<String>,
        currentPackage: String
    ): AppPingPongReport {
        val cleanCurrent = currentPackage.trim()
        val recent = trail.takeLast(7)
        if (recent.size < 3 || cleanCurrent.isBlank() || cleanCurrent in ignoredSystemPackages) {
            return AppPingPongReport(detected = false, bouncedPackages = emptyList(), summary = "")
        }

        val currentOccurrences = recent.count { it == cleanCurrent }
        val lastFour = recent.takeLast(4)
        val hasAbabOscillation = lastFour.size == 4 &&
            lastFour[0] == lastFour[2] &&
            lastFour[1] == lastFour[3] &&
            lastFour[0] != lastFour[1]

        val lastThree = recent.takeLast(3)
        val hasImmediateReopen = lastThree.size == 3 &&
            lastThree[0] == cleanCurrent &&
            lastThree[2] == cleanCurrent &&
            lastThree[1] != cleanCurrent

        val repeatedCountInWindow = recent.groupingBy { it }.eachCount()
            .filterValues { it >= 2 }
            .keys
            .toList()

        val detected = hasAbabOscillation || (hasImmediateReopen && currentOccurrences >= 2) ||
            (currentOccurrences >= 3)

        if (!detected) {
            return AppPingPongReport(detected = false, bouncedPackages = emptyList(), summary = "")
        }

        val pathStr = recent.joinToString(" -> ") { it.substringAfterLast('.') }
        val summary = "APP PING-PONG LOOP DETECTED ($pathStr): You closed/switched away from " +
            "${cleanCurrent.substringAfterLast('.')} and bounced back $currentOccurrences times!"
        return AppPingPongReport(
            detected = true,
            bouncedPackages = repeatedCountInWindow,
            summary = summary
        )
    }

    fun recordFailure(
        context: Context,
        packageName: String,
        failureNote: String
    ) {
        val cleanPkg = packageName.trim()
        val cleanNote = failureNote.trim().take(180)
        if (cleanPkg.isBlank() || cleanNote.isBlank() || cleanPkg in ignoredSystemPackages) return

        synchronized(lock) {
            val existing = loadInternalLocked(context).toMutableList()
            val normNote = cleanNote.lowercase()
            val matchIdx = existing.indexOfFirst {
                it.packageName == cleanPkg &&
                    (it.note.lowercase() == normNote || it.note.lowercase().take(48) == normNote.take(48))
            }
            val now = System.currentTimeMillis()
            if (matchIdx >= 0) {
                val prev = existing[matchIdx]
                existing[matchIdx] = prev.copy(
                    note = cleanNote,
                    occurrences = prev.occurrences + 1,
                    lastSeenAtMs = now
                )
            } else {
                existing.add(
                    LearnedFailureEntry(
                        packageName = cleanPkg,
                        note = cleanNote,
                        occurrences = 1,
                        lastSeenAtMs = now
                    )
                )
            }
            val bounded = existing
                .sortedByDescending { it.lastSeenAtMs }
                .take(MAX_PERSISTED_ENTRIES)
            saveInternalLocked(context, bounded)
        }
    }

    fun loadRecentFailures(context: Context): List<LearnedFailureEntry> {
        synchronized(lock) {
            return loadInternalLocked(context)
        }
    }

    fun formatMemorySummaryForAi(context: Context): String {
        val entries = loadRecentFailures(context).take(MAX_SUMMARY_ENTRIES)
        if (entries.isEmpty()) return ""
        return buildString {
            append("[PERSISTENT_ERROR_MEMORY — Learned from previous task errors on this device]:\n")
            entries.forEach { entry ->
                append("- ${entry.packageName} (x${entry.occurrences}): ${entry.note}\n")
            }
            append("Use this memory wisely: solve root cause or choose a reliable alternate option instead of repeating the same error.")
        }.trim()
    }

    fun clearAll(context: Context) {
        synchronized(lock) {
            saveInternalLocked(context, emptyList())
        }
    }

    internal fun serializeEntries(entries: List<LearnedFailureEntry>): String {
        val arr = entries.map { entry ->
            JsonObject(
                mapOf(
                    "pkg" to JsonPrimitive(entry.packageName),
                    "note" to JsonPrimitive(entry.note),
                    "count" to JsonPrimitive(entry.occurrences),
                    "ts" to JsonPrimitive(entry.lastSeenAtMs)
                )
            )
        }
        return JsonArray(arr).toString()
    }

    internal fun deserializeEntries(rawJson: String): List<LearnedFailureEntry> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            val arr = jsonParser.parseToJsonElement(rawJson) as? JsonArray ?: return emptyList()
            arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val pkg = (obj["pkg"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val note = (obj["note"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (pkg.isBlank() || note.isBlank()) return@mapNotNull null
                LearnedFailureEntry(
                    packageName = pkg,
                    note = note,
                    occurrences = ((obj["count"] as? JsonPrimitive)?.intOrNull ?: 1).coerceAtLeast(1),
                    lastSeenAtMs = (obj["ts"] as? JsonPrimitive)?.longOrNull ?: System.currentTimeMillis()
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun loadInternalLocked(context: Context): List<LearnedFailureEntry> {
        val raw = runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ENTRIES_JSON, "")
                .orEmpty()
        }.getOrDefault("")
        return deserializeEntries(raw)
    }

    private fun saveInternalLocked(context: Context, entries: List<LearnedFailureEntry>) {
        val json = serializeEntries(entries)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENTRIES_JSON, json)
                .commit()
        }
    }
}
