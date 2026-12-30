package com.example.band

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.agent.TranslatorDirection
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class SosChannel {
    SMS,
    WHATSAPP
}

data class SosContact(
    val name: String,
    val phone: String
)

enum class SosSaveStatus {
    SAVED,
    ALREADY_SAVED,
    INVALID
}

data class SosSaveOutcome(
    val status: SosSaveStatus,
    val contacts: List<SosContact>,
    val targetContact: SosContact?
)

data class ParsedTimerCommand(
    val durationSeconds: Int,
    val label: String,
    val isCancelRequest: Boolean = false
)

sealed class LocalUtilityMatch {
    data class OfflineReply(val displayText: String, val spokenHindi: String) : LocalUtilityMatch()
    data class StartTimer(val durationSeconds: Int, val label: String) : LocalUtilityMatch()
    data object CancelTimer : LocalUtilityMatch()
    data class SwitchTranslator(val direction: TranslatorDirection) : LocalUtilityMatch()
    data object TriggerSos : LocalUtilityMatch()
    data object StartLectureRecording : LocalUtilityMatch()
    data object StopLectureRecording : LocalUtilityMatch()
    data object SwitchToTaskMode : LocalUtilityMatch()
    data object SwitchToNormalMode : LocalUtilityMatch()
    data object SwitchToPlanMode : LocalUtilityMatch()
    data object SwitchToExecuteMode : LocalUtilityMatch()
    data class MusicControl(
        val action: String,
        val query: String = "",
        val offlineOnly: Boolean = false
    ) : LocalUtilityMatch()
}

data class SosDispatchResult(
    val launchedSmsComposer: Boolean,
    val guardianPhone: String,
    val guardianName: String = "",
    val channel: SosChannel = SosChannel.SMS,
    val locationLink: String?,
    val isLiveFreshLocation: Boolean = false,
    val accuracyMeters: Int? = null,
    val smsBody: String = "",
    val displaySummary: String,
    val spokenHindi: String
)

/**
 * Handles Offline Quick Utilities (Time, Date, Battery, Band Status), Study Timers,
 * Translator mode toggles, Lecture recording voice triggers, and Play-compliant Emergency SOS.
 */
object TapMindUtilityEngine {

    private const val PREFS_NAME = "tapmind_utility_prefs"
    private const val KEY_GUARDIAN_PHONE = "sos_guardian_phone"
    private const val KEY_GUARDIAN_NAME = "sos_guardian_name"
    private const val KEY_SOS_CONTACTS_JSON = "sos_contacts_json"
    private val jsonParser = Json { ignoreUnknownKeys = true }

    private val _sosContactsFlow = MutableStateFlow<List<SosContact>>(emptyList())
    val sosContactsFlow: StateFlow<List<SosContact>> = _sosContactsFlow.asStateFlow()

    internal fun normalizePhoneKey(rawPhone: String): String {
        val digitsOnly = rawPhone.filter { it.isDigit() }
        return if (digitsOnly.length > 10) {
            digitsOnly.takeLast(10)
        } else if (digitsOnly.isNotEmpty()) {
            digitsOnly
        } else {
            rawPhone.trim().lowercase(Locale.ROOT)
        }
    }

    /**
     * Sanitizes a single phone number strictly for Android `smsto:` URI (leading `+` + digits only).
     * Never returns semicolons, commas, spaces, or multiple numbers so SMS apps never show recipient errors.
     */
    internal fun sanitizeSinglePhoneNumber(rawPhone: String): String {
        val trimmed = rawPhone.trim()
        if (trimmed.isBlank()) return ""
        val firstPart = trimmed.split(',', ';', '\n').firstOrNull().orEmpty().trim()
        val hasLeadingPlus = firstPart.startsWith("+")
        val digitsOnly = firstPart.filter { it.isDigit() }
        if (digitsOnly.isBlank()) return ""
        return if (hasLeadingPlus) "+$digitsOnly" else digitsOnly
    }

    /**
     * Builds a strict single-recipient `smsto:<number>` URI string (1 contact per SOS dispatch)
     * so Google Messages and all Android OEM SMS apps open cleanly with zero recipient errors.
     */
    internal fun buildSingleRecipientSmsUriString(rawPhone: String): String {
        val clean = sanitizeSinglePhoneNumber(rawPhone)
        return if (clean.isBlank()) "smsto:" else "smsto:$clean"
    }

    /**
     * Converts a single saved phone number into pure international digits for WhatsApp `wa.me/<digits>`.
     * Automatically prepends India country code `91` when a standard 10-digit local mobile number is saved
     * without `+91`, while preserving any explicit country code (e.g. `+91`, `+1`, `+44`).
     */
    internal fun formatWhatsAppDigits(rawPhone: String): String {
        val clean = sanitizeSinglePhoneNumber(rawPhone)
        if (clean.isBlank()) return ""
        val hadPlus = clean.startsWith("+")
        val digitsOnly = clean.filter { it.isDigit() }
        if (digitsOnly.isBlank()) return ""
        if (hadPlus) return digitsOnly
        val withoutLeadingZeros = digitsOnly.trimStart('0')
        return when {
            withoutLeadingZeros.length == 10 -> "91$withoutLeadingZeros"
            withoutLeadingZeros.isNotBlank() -> withoutLeadingZeros
            else -> digitsOnly
        }
    }

    internal fun buildWhatsAppSosUrl(rawPhone: String, sosBody: String): String {
        val waDigits = formatWhatsAppDigits(rawPhone)
        val encodedText = URLEncoder.encode(sosBody, "UTF-8").replace("+", "%20")
        return "https://wa.me/$waDigits?text=$encodedText"
    }

    internal fun formatExactLocationMapsLink(latitude: Double, longitude: Double): String {
        val latStr = String.format(Locale.US, "%.6f", latitude)
        val lngStr = String.format(Locale.US, "%.6f", longitude)
        return "https://maps.google.com/?q=$latStr,$lngStr"
    }

    internal fun buildSosMessageBody(
        location: Location?,
        addressLine: String?,
        batteryPct: Int
    ): String {
        return buildString {
            append("🚨 EMERGENCY SOS! I need help immediately.")
            if (location != null) {
                val latStr = String.format(Locale.US, "%.6f", location.latitude)
                val lngStr = String.format(Locale.US, "%.6f", location.longitude)
                val mapsLink = formatExactLocationMapsLink(location.latitude, location.longitude)
                append("\n📍 Live Exact Location: $mapsLink")
                val acc = if (location.hasAccuracy() && location.accuracy > 0f) {
                    " (±${location.accuracy.toInt()}m)"
                } else {
                    ""
                }
                append("\n🧭 GPS: $latStr, $lngStr$acc")
                if (!addressLine.isNullOrBlank()) {
                    append("\n📌 Area: ${addressLine.take(120)}")
                }
            } else {
                append("\n📍 GPS Location unavailable (enable Location/GPS on phone).")
            }
            append("\n🔋 Battery: $batteryPct%")
        }
    }

    private const val PERMANENT_VAULT_DIR = "tapmind_permanent_vault"
    private const val EXTERNAL_VAULT_SUBDIR = "TapMindVault"
    private const val SOS_CONTACTS_FILE_NAME = "sos_contacts.json"

    internal fun serializeSosContacts(contacts: List<SosContact>): String {
        val items = contacts
            .filter { it.phone.isNotBlank() }
            .map { contact ->
                JsonObject(
                    mapOf(
                        "name" to JsonPrimitive(contact.name.trim().ifBlank { "Guardian" }),
                        "phone" to JsonPrimitive(contact.phone.trim())
                    )
                )
            }
        return JsonArray(items).toString()
    }

    internal fun deserializeSosContacts(rawJson: String): List<SosContact> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            val arr = jsonParser.parseToJsonElement(rawJson) as? JsonArray ?: return emptyList()
            val out = mutableListOf<SosContact>()
            for (element in arr) {
                val obj = element as? JsonObject ?: continue
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim().ifBlank { "Guardian" }
                val phone = (obj["phone"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
                if (phone.isNotBlank()) {
                    out.add(SosContact(name = name, phone = phone))
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun internalSosStorageFile(appCtx: Context): File {
        val dir = File(appCtx.filesDir, PERMANENT_VAULT_DIR).apply { mkdirs() }
        return File(dir, SOS_CONTACTS_FILE_NAME)
    }

    private fun externalSosStorageFile(appCtx: Context): File? {
        return runCatching {
            val baseDir = appCtx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: return null
            val dir = File(baseDir, EXTERNAL_VAULT_SUBDIR).apply { mkdirs() }
            File(dir, SOS_CONTACTS_FILE_NAME)
        }.getOrNull()
    }

    private fun writeTextAtomically(file: File, content: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmpFile = File(file.parentFile, "${file.name}.tmp")
            tmpFile.writeText(content, Charsets.UTF_8)
            if (!tmpFile.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                runCatching { tmpFile.delete() }
            }
        }
    }

    private fun readContactsFromFile(file: File?): List<SosContact> {
        if (file == null || !file.exists() || !file.isFile) return emptyList()
        return runCatching {
            val text = file.readText(Charsets.UTF_8)
            deserializeSosContacts(text)
        }.getOrDefault(emptyList())
    }

    fun getSosContacts(context: Context): List<SosContact> {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawJson = prefs.getString(KEY_SOS_CONTACTS_JSON, "").orEmpty().trim()
        val fromPrefs = deserializeSosContacts(rawJson)
        val internalFile = internalSosStorageFile(appCtx)
        val externalFile = externalSosStorageFile(appCtx)
        val fromInternal = readContactsFromFile(internalFile)
        val fromExternal = readContactsFromFile(externalFile)

        // Permanent phone-storage recovery: prefer non-empty file/prefs and auto-heal any empty copy
        val resolved = when {
            fromInternal.isNotEmpty() -> fromInternal
            fromExternal.isNotEmpty() -> fromExternal
            fromPrefs.isNotEmpty() -> fromPrefs
            else -> emptyList()
        }
        if (resolved.isNotEmpty()) {
            val needsHeal = fromPrefs.isEmpty() || !internalFile.exists() || (externalFile != null && !externalFile.exists())
            if (needsHeal) {
                persistSosContactsLocked(appCtx, prefs, resolved)
            }
            _sosContactsFlow.value = resolved
            return resolved
        }

        // Migrate any legacy single guardian contact cleanly into permanent phone storage
        val legacyPhone = prefs.getString(KEY_GUARDIAN_PHONE, "").orEmpty().trim()
        val legacyName = prefs.getString(KEY_GUARDIAN_NAME, "").orEmpty().trim()
        if (legacyPhone.isNotBlank()) {
            val migrated = listOf(SosContact(name = legacyName.ifBlank { "Guardian" }, phone = legacyPhone))
            persistSosContactsLocked(appCtx, prefs, migrated)
            _sosContactsFlow.value = migrated
            return migrated
        }
        _sosContactsFlow.value = emptyList()
        return emptyList()
    }

    private fun persistSosContactsLocked(
        appCtx: Context,
        prefs: android.content.SharedPreferences,
        contacts: List<SosContact>
    ) {
        val serialized = serializeSosContacts(contacts)
        val first = contacts.firstOrNull()
        // 1. Synchronous disk flush to SharedPreferences (never lost on force-stop/reboot)
        runCatching {
            prefs.edit()
                .putString(KEY_SOS_CONTACTS_JSON, serialized)
                .putString(KEY_GUARDIAN_NAME, first?.name.orEmpty())
                .putString(KEY_GUARDIAN_PHONE, first?.phone.orEmpty())
                .commit()
        }
        // 2. Permanent internal phone storage file
        writeTextAtomically(internalSosStorageFile(appCtx), serialized)
        // 3. Permanent external phone Documents storage mirror (zero storage permission required)
        externalSosStorageFile(appCtx)?.let { writeTextAtomically(it, serialized) }
        _sosContactsFlow.value = contacts
    }

    internal fun saveSosContactInMemory(
        existing: List<SosContact>,
        name: String,
        phone: String
    ): SosSaveOutcome {
        val cleanPhone = phone.trim()
        val digitCount = cleanPhone.count { it.isDigit() }
        if (cleanPhone.isBlank() || digitCount < 3) {
            return SosSaveOutcome(SosSaveStatus.INVALID, existing, null)
        }
        val cleanName = name.trim().ifBlank { "Guardian" }
        val incomingKey = normalizePhoneKey(cleanPhone)
        val existingMatch = existing.firstOrNull { normalizePhoneKey(it.phone) == incomingKey }
        if (existingMatch != null) {
            return SosSaveOutcome(SosSaveStatus.ALREADY_SAVED, existing, existingMatch)
        }
        val newContact = SosContact(name = cleanName, phone = cleanPhone)
        return SosSaveOutcome(SosSaveStatus.SAVED, existing + newContact, newContact)
    }

    internal fun removeSosContactInMemory(
        existing: List<SosContact>,
        phone: String
    ): List<SosContact> {
        val targetKey = normalizePhoneKey(phone)
        return existing.filterNot { normalizePhoneKey(it.phone) == targetKey }
    }

    fun saveSosContact(context: Context, name: String, phone: String): SosSaveOutcome {
        val appCtx = context.applicationContext
        val existing = getSosContacts(appCtx)
        val outcome = saveSosContactInMemory(existing, name, phone)
        if (outcome.status == SosSaveStatus.SAVED) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            persistSosContactsLocked(appCtx, prefs, outcome.contacts)
        }
        return outcome
    }

    internal fun promotePrimarySosContactInMemory(
        existing: List<SosContact>,
        phone: String
    ): List<SosContact> {
        val targetKey = normalizePhoneKey(phone)
        val match = existing.firstOrNull { normalizePhoneKey(it.phone) == targetKey } ?: return existing
        return listOf(match) + existing.filterNot { normalizePhoneKey(it.phone) == targetKey }
    }

    fun setPrimarySosContact(context: Context, phone: String): List<SosContact> {
        val appCtx = context.applicationContext
        val updated = promotePrimarySosContactInMemory(getSosContacts(appCtx), phone)
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        persistSosContactsLocked(appCtx, prefs, updated)
        return updated
    }

    fun removeSosContact(context: Context, phone: String): List<SosContact> {
        val appCtx = context.applicationContext
        val updated = removeSosContactInMemory(getSosContacts(appCtx), phone)
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        persistSosContactsLocked(appCtx, prefs, updated)
        return updated
    }

    internal fun findMatchingSosContactInMemory(
        existing: List<SosContact>,
        query: String
    ): SosContact? {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return existing.firstOrNull()
        val qDigits = normalizePhoneKey(trimmed)
        if (qDigits.count { it.isDigit() } >= 3) {
            existing.firstOrNull { normalizePhoneKey(it.phone) == qDigits }?.let { return it }
            existing.firstOrNull {
                val pDigits = it.phone.filter { ch -> ch.isDigit() }
                pDigits.contains(qDigits) || qDigits.contains(normalizePhoneKey(it.phone))
            }?.let { return it }
        }
        val qLower = trimmed.lowercase(Locale.ROOT)
        return existing.firstOrNull { it.name.trim().lowercase(Locale.ROOT) == qLower }
            ?: existing.firstOrNull { it.name.trim().lowercase(Locale.ROOT).contains(qLower) }
    }

    fun findSosContactByQuery(context: Context, query: String): SosContact? {
        return findMatchingSosContactInMemory(getSosContacts(context.applicationContext), query)
    }

    fun removeSosContactByQuery(context: Context, query: String): Pair<SosContact?, List<SosContact>> {
        val appCtx = context.applicationContext
        val existing = getSosContacts(appCtx)
        val target = findMatchingSosContactInMemory(existing, query) ?: return null to existing
        val updated = removeSosContact(appCtx, target.phone)
        return target to updated
    }

    fun setPrimarySosContactByQuery(context: Context, query: String): Pair<SosContact?, List<SosContact>> {
        val appCtx = context.applicationContext
        val existing = getSosContacts(appCtx)
        val target = findMatchingSosContactInMemory(existing, query) ?: return null to existing
        val updated = setPrimarySosContact(appCtx, target.phone)
        return target to updated
    }

    fun getGuardianPhone(context: Context): String {
        return getSosContacts(context).firstOrNull()?.phone.orEmpty()
    }

    fun getGuardianName(context: Context): String {
        return getSosContacts(context).firstOrNull()?.name.orEmpty()
    }

    fun saveGuardianContact(context: Context, name: String, phone: String) {
        saveSosContact(context, name, phone)
    }

    fun isNetworkOnline(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    internal fun isSwitchToTaskModeCommand(rawText: String): Boolean {
        val normalized = rawText
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isBlank()) return false

        val mentionsTaskMode = normalized.contains("task mode") ||
            normalized.contains("taskmode") ||
            normalized.contains("टास्क मोड") ||
            normalized.contains("टास्कमोड")
        if (!mentionsTaskMode) return false

        // Do not intercept informational questions about Task Mode
        if (normalized.contains("kya hai") ||
            normalized.contains("kya hota") ||
            normalized.contains("what is") ||
            normalized.contains("explain") ||
            normalized.contains("difference") ||
            normalized.contains("क्या है") ||
            normalized.contains("क्या होता")
        ) {
            return false
        }

        val hasActionCue = normalized == "task mode" ||
            normalized == "taskmode" ||
            normalized == "टास्क मोड" ||
            normalized.contains("switch") ||
            normalized.contains("jao") ||
            normalized.contains("chalo") ||
            normalized.contains("chalu") ||
            normalized.contains("start") ||
            normalized.contains("open") ||
            normalized.contains("enable") ||
            normalized.contains("activate") ||
            normalized.contains("kholo") ||
            normalized.contains("on") ||
            normalized.contains("lagao") ||
            normalized.contains("badlo") ||
            normalized.contains("karo") ||
            normalized.contains("स्विच") ||
            normalized.contains("जाओ") ||
            normalized.contains("चालू") ||
            normalized.contains("खोलो") ||
            normalized.contains("करो") ||
            normalized.contains("चलो") ||
            normalized.contains("में जाओ") ||
            normalized.contains("मे जाओ") ||
            normalized.contains("में आ") ||
            normalized.contains("मे आ")

        return hasActionCue
    }

    internal fun isSwitchToNormalModeCommand(rawText: String): Boolean {
        val normalized = rawText
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isBlank()) return false

        val mentionsNormalMode = normalized.contains("normal mode") ||
            normalized.contains("normalmode") ||
            normalized.contains("normal ai") ||
            normalized.contains("नॉर्मल मोड") ||
            normalized.contains("नार्मल मोड") ||
            normalized.contains("नॉर्मल एआई")
        if (!mentionsNormalMode) return false

        if (normalized.contains("kya hai") ||
            normalized.contains("kya hota") ||
            normalized.contains("what is") ||
            normalized.contains("explain") ||
            normalized.contains("difference") ||
            normalized.contains("क्या है")
        ) {
            return false
        }

        return normalized == "normal mode" ||
            normalized == "normal ai" ||
            normalized == "नॉर्मल मोड" ||
            normalized.contains("switch") ||
            normalized.contains("jao") ||
            normalized.contains("chalo") ||
            normalized.contains("chalu") ||
            normalized.contains("wapas") ||
            normalized.contains("vaapas") ||
            normalized.contains("back") ||
            normalized.contains("open") ||
            normalized.contains("khol") ||
            normalized.contains("karo") ||
            normalized.contains("daal") ||
            normalized.contains("dal") ||
            normalized.contains("स्विच") ||
            normalized.contains("जाओ") ||
            normalized.contains("खोल") ||
            normalized.contains("चलो") ||
            normalized.contains("करो") ||
            normalized.contains("डाल")
    }

    internal fun isSwitchToPlanModeCommand(rawText: String): Boolean {
        val normalized = rawText
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isBlank()) return false

        val mentionsPlanMode = normalized.contains("plan mode") ||
            normalized.contains("planmode") ||
            normalized.contains("planning mode") ||
            normalized.contains("प्लान मोड") ||
            normalized.contains("प्लानिंग मोड")
        if (!mentionsPlanMode) return false

        if (normalized.contains("kya hai") ||
            normalized.contains("kya hota") ||
            normalized.contains("what is") ||
            normalized.contains("explain") ||
            normalized.contains("क्या है")
        ) {
            return false
        }

        return normalized == "plan mode" ||
            normalized == "planning mode" ||
            normalized == "प्लान मोड" ||
            normalized.contains("switch") ||
            normalized.contains("jao") ||
            normalized.contains("aao") ||
            normalized.contains("wapas") ||
            normalized.contains("chalo") ||
            normalized.contains("chalu") ||
            normalized.contains("start") ||
            normalized.contains("open") ||
            normalized.contains("khol") ||
            normalized.contains("enable") ||
            normalized.contains("karo") ||
            normalized.contains("daal") ||
            normalized.contains("dal") ||
            normalized.contains("rakho") ||
            normalized.contains("स्विच") ||
            normalized.contains("जाओ") ||
            normalized.contains("आओ") ||
            normalized.contains("वापस") ||
            normalized.contains("खोल") ||
            normalized.contains("चालू") ||
            normalized.contains("करो") ||
            normalized.contains("डाल")
    }

    internal fun isSwitchToExecuteModeCommand(rawText: String): Boolean {
        val normalized = rawText
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isBlank()) return false

        val directShortcut = normalized == "execute" ||
            normalized == "execute karo" ||
            normalized == "start execution" ||
            normalized == "run tasks" ||
            normalized == "run plan" ||
            normalized == "plan execute karo" ||
            normalized == "एग्जीक्यूट करो" ||
            normalized == "एक्जीक्यूट करो"

        val mentionsExecuteMode = directShortcut ||
            normalized.contains("execute mode") ||
            normalized.contains("executemode") ||
            normalized.contains("execution mode") ||
            normalized.contains("एग्जीक्यूट मोड") ||
            normalized.contains("एक्जीक्यूट मोड") ||
            normalized.contains("एग्जिक्यूट मोड")
        if (!mentionsExecuteMode) return false

        if (normalized.contains("kya hai") ||
            normalized.contains("kya hota") ||
            normalized.contains("what is") ||
            normalized.contains("explain") ||
            normalized.contains("क्या है") ||
            normalized.contains("nahi") ||
            normalized.contains("nahin") ||
            normalized.contains("mat") ||
            normalized.contains("don't") ||
            normalized.contains("dont") ||
            normalized.contains("not now") ||
            normalized.contains("नहीं") ||
            normalized.contains("मत") ||
            normalized.contains("रुको")
        ) {
            return false
        }

        return directShortcut ||
            normalized == "execute mode" ||
            normalized == "execution mode" ||
            normalized == "एग्जीक्यूट मोड" ||
            normalized == "एक्जीक्यूट मोड" ||
            normalized.contains("switch") ||
            normalized.contains("jao") ||
            normalized.contains("chalo") ||
            normalized.contains("chalu") ||
            normalized.contains("start") ||
            normalized.contains("open") ||
            normalized.contains("khol") ||
            normalized.contains("enable") ||
            normalized.contains("karo") ||
            normalized.contains("daal") ||
            normalized.contains("dal") ||
            normalized.contains("bhej") ||
            normalized.contains("स्विच") ||
            normalized.contains("जाओ") ||
            normalized.contains("चालू") ||
            normalized.contains("करो") ||
            normalized.contains("डाल")
    }

    /**
     * Strict Plan Mode -> Execute Mode permission gate:
     * Plan Mode must NEVER auto-switch to Execute Mode when the user describes tasks, greets, or edits a plan.
     * It returns true ONLY when the user explicitly asks to switch/execute or replies affirmatively to the confirmation question.
     */
    internal fun hasExplicitPermissionToSwitchToExecute(
        rawText: String,
        hasSavedPlan: Boolean
    ): Boolean {
        val normalized = rawText
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isBlank()) return false

        val negativeOrEditCues = listOf(
            "nahi", "nahin", "mat", "ruko", "wait", "stop", "abhi nahi", "don t", "dont", "not",
            "aur", "also", "add", "change", "badlo", "edit", "modify", "update", "remove", "hatao",
            "kya hai", "kya hota", "explain", "btao", "batao",
            "नहीं", "मत", "रुको", "और", "जोड़", "बदल", "हटाओ", "क्या"
        )
        if (negativeOrEditCues.any { cue ->
                Regex("(^|\\s)${Regex.escape(cue)}(\$|\\s)").containsMatchIn(normalized)
            }
        ) {
            return false
        }

        if (isSwitchToExecuteModeCommand(rawText)) {
            return true
        }

        val words = normalized.split(" ").filter { it.isNotBlank() }
        val mentionsSwitchOrExecute = normalized.contains("switch") ||
            normalized.contains("execute") ||
            normalized.contains("execution") ||
            normalized.contains("स्विच") ||
            normalized.contains("एग्जीक्यूट") ||
            normalized.contains("एक्जीक्यूट")

        if (mentionsSwitchOrExecute && words.size <= 8) {
            val actionCues = listOf(
                "ho", "jao", "karo", "kardo", "kar do", "karwao", "karwa", "krwao", "krwa", "karva", "karvao",
                "chalo", "chalu", "chalao", "chala", "start", "run", "ab",
                "execute mode se", "execute se",
                "yes", "haan", "han", "ok", "okay", "हो", "जाओ", "करो", "कर दो", "करवाओ", "करवा दो", "चलो", "हाँ", "हां", "एग्जीक्यूट मोड से"
            )
            if (actionCues.any { normalized.contains(it) } || words.size <= 2) {
                return true
            }
        }

        if (!hasSavedPlan || words.size > 5) {
            return false
        }

        val shortConfirmations = setOf(
            "ha", "ha ji", "ha karo", "ha kardo", "ha chala do", "ha shuru karo",
            "haan", "han", "hanji", "haan ji", "haan karo", "haan kardo", "haan chala do", "haan shuru karo",
            "yes", "yep", "yeah", "ok", "okay", "ok karo", "ok start", "go ahead", "proceed",
            "start", "start karo", "shuru karo", "chalo", "chala do", "chalao", "kar do", "kardo",
            "run", "run it", "ab karo", "ab chala do", "ab shuru karo", "switch ho jao", "switch ho",
            "हाँ", "हां", "हाँ जी", "ठीक है", "चलो", "शुरू करो", "चलाओ", "चला दो", "कर दो", "स्विच हो", "स्विच हो जाओ"
        )
        return normalized in shortConfirmations
    }

    /**
     * Checks if a spoken/typed command matches an exact named Smart Band offline utility
     * (Offline Time/Date/Battery/Band Status, Timer, SOS, Recording ON/OFF, Translator toggle, or Mode Switches).
     * Never matches bare numbers like "1" or "2".
     */
    fun matchLocalUtilityCommand(context: Context, rawText: String): LocalUtilityMatch? {
        val lower = rawText
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("^[\\s\\p{Punct}।,!?\u200B\"'“”‘’]+|[\\s\\p{Punct}।,!?\u200B\"'“”‘’]+$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (lower.isBlank()) return null

        val isInfoQuestionAboutFeature = lower.contains("kya hai") ||
            lower.contains("kya hota") ||
            lower.contains("what is emergency") ||
            lower.contains("what is sos")

        // 0. Mode Switch shortcuts (fast-path works offline & online)
        if (isSwitchToExecuteModeCommand(rawText)) {
            return LocalUtilityMatch.SwitchToExecuteMode
        }
        if (isSwitchToPlanModeCommand(rawText)) {
            return LocalUtilityMatch.SwitchToPlanMode
        }
        if (isSwitchToNormalModeCommand(rawText)) {
            return LocalUtilityMatch.SwitchToNormalMode
        }
        if (isSwitchToTaskModeCommand(rawText)) {
            return LocalUtilityMatch.SwitchToTaskMode
        }

        // 1. Exact Named Emergency SOS commands
        val mentionsSos = lower.contains("emergency sos") ||
            lower == "sos" ||
            lower.contains("enable sos") ||
            lower.contains("start sos") ||
            lower.contains("sos on") ||
            lower.contains("sos bhejo") ||
            lower.contains("help sos") ||
            lower.contains("emergency on") ||
            lower.contains("enable emergency") ||
            lower.contains("एस ओ एस") ||
            lower.contains("एसओएस") ||
            lower.contains("इमरजेंसी एसओएस") ||
            lower.contains("इमरजेंसी एस ओ एस") ||
            lower.contains("एसओएस चालू") ||
            lower.contains("आपातकालीन मदद")
        if (mentionsSos &&
            !isInfoQuestionAboutFeature &&
            !lower.contains("band karo") &&
            !lower.contains("stop") &&
            !lower.contains("setting") &&
            !lower.contains("बंद")
        ) {
            return LocalUtilityMatch.TriggerSos
        }

        // 2. Audio / Lecture Recording ON & OFF commands (works with or without "lecture/class")
        val mentionsRecord = (lower.contains("recording") ||
            lower.contains("record") ||
            lower.contains("रिकॉर्डिंग") ||
            lower.contains("रिकॉर्ड")) &&
            !lower.contains("screen record") &&
            !lower.contains("call record")
        if (mentionsRecord) {
            val asksStopRecording = lower.contains("stop") ||
                lower.contains("band") ||
                lower.contains("off") ||
                lower.contains("rok") ||
                lower.contains("बंद") ||
                lower.contains("रोक") ||
                lower.contains("pdf banao") ||
                lower.contains("पीडीएफ")
            if (asksStopRecording) {
                return LocalUtilityMatch.StopLectureRecording
            }
            val asksStartRecording = lower.contains("on") ||
                lower.contains("start") ||
                lower.contains("chalu") ||
                lower.contains("shuru") ||
                lower.contains("karo") ||
                lower.contains("enable") ||
                lower.contains("चालू") ||
                lower.contains("शुरू") ||
                lower.contains("स्टार्ट") ||
                lower.contains("ऑन") ||
                lower.contains("करो")
            if (asksStartRecording) {
                return LocalUtilityMatch.StartLectureRecording
            }
        }

        // 3. Translator mode toggle
        val translatorToggle = parseTranslatorToggleCommand(lower)
        if (translatorToggle != null) {
            return LocalUtilityMatch.SwitchTranslator(translatorToggle)
        }

        // 4. Study Timer / Reminder
        val timerCmd = parseTimerCommand(rawText)
        if (timerCmd != null) {
            return if (timerCmd.isCancelRequest) {
                LocalUtilityMatch.CancelTimer
            } else {
                LocalUtilityMatch.StartTimer(timerCmd.durationSeconds, timerCmd.label)
            }
        }

        // 4b. Instant Music Transport & Offline Library Commands
        val musicMatch = parseMusicControlCommand(rawText)
        if (musicMatch != null) {
            return musicMatch
        }

        // 5. Offline Quick Utilities (Time, Date, Battery, Band Status)
        val asksTime = lower.contains("time btao") ||
            lower.contains("time batao") ||
            lower.contains("time bta") ||
            lower.contains("time bata") ||
            lower.contains("samay btao") ||
            lower.contains("samay batao") ||
            lower.contains("kitna baja") ||
            lower.contains("kitne baje") ||
            lower.contains("time kya") ||
            lower.contains("what time") ||
            lower.contains("what is the time") ||
            lower.contains("current time") ||
            lower.contains("samay kya") ||
            lower.contains("समय क्या") ||
            lower.contains("समय बता") ||
            lower.contains("टाइम बता") ||
            lower.contains("टाइम क्या") ||
            lower.contains("कितना बजा") ||
            lower.contains("कितने बजे") ||
            lower == "time" ||
            lower == "टाइम"

        val asksDate = lower.contains("date btao") ||
            lower.contains("date batao") ||
            lower.contains("date bta") ||
            lower.contains("date bata") ||
            lower.contains("tarikh btao") ||
            lower.contains("tarikh batao") ||
            lower.contains("aaj ki tarikh") ||
            lower.contains("tarikh kya") ||
            lower.contains("today's date") ||
            lower.contains("todays date") ||
            lower.contains("what date") ||
            lower.contains("what is the date") ||
            lower.contains("date kya") ||
            lower.contains("aaj kaun sa din") ||
            lower.contains("आज कौन सा दिन") ||
            lower.contains("तारीख क्या") ||
            lower.contains("तारीख बता") ||
            lower.contains("डेट बता") ||
            lower.contains("डेट क्या") ||
            lower.contains("आज की तारीख") ||
            lower == "date" ||
            lower == "तारीख"

        val asksBattery = (lower.contains("battery") || lower.contains("बैटरी") || lower.contains("charge kitna")) &&
            !lower.contains("setting") &&
            !lower.contains("saver") &&
            !lower.contains("optimization")

        val asksBandStatus = ((lower.contains("band") || lower.contains("बैंड") || lower.contains("bluetooth") || lower.contains("ब्लूटूथ")) &&
            (lower.contains("status") || lower.contains("btao") || lower.contains("batao") || lower.contains("connect") || lower.contains("कनेक्ट") || lower.contains("जुड़ा") || lower.contains("स्टेटस") || lower.contains("बता"))) &&
            !lower.contains("setting") &&
            !lower.contains("on karo") &&
            !lower.contains("off karo") &&
            !lower.contains("band karo") &&
            !lower.contains("बंद")

        if (asksTime || asksDate || asksBattery || asksBandStatus) {
            return buildOfflineStatusReport(
                context = context,
                includeTime = asksTime,
                includeDate = asksDate,
                includeBattery = asksBattery,
                includeBand = asksBandStatus
            )
        }

        return null
    }

    /**
     * Fast-path parser for direct music transport commands & explicit offline music playback
     * (works both offline & online via voice/Band button without needing an LLM round-trip).
     */
    fun parseMusicControlCommand(rawText: String): LocalUtilityMatch.MusicControl? {
        val clean = rawText.trim()
        val lower = clean.lowercase(Locale.ROOT)
        if (lower.isBlank()) return null

        val mentionsMusicWord = lower.contains("music") ||
            lower.contains("song") ||
            lower.contains("songs") ||
            lower.contains("gaana") ||
            lower.contains("gana") ||
            lower.contains("track") ||
            lower.contains("गाना") ||
            lower.contains("म्यूजिक") ||
            lower.contains("म्यूज़िक") ||
            lower.contains("सॉन्ग")
        if (!mentionsMusicWord) return null

        val asksStop = lower.contains("stop") || lower.contains("band") || lower.contains("बंद") || lower.contains("खत्म")
        val asksPause = lower.contains("pause") || lower.contains("rok") || lower.contains("roko") || lower.contains("रोक") || lower.contains("पॉज")
        val asksResume = lower.contains("resume") || lower.contains("continue") || lower.contains("unpause") ||
            lower.contains("fir se chala") || lower.contains("phir se chala") || lower.contains("फिर से चला")
        val asksNext = lower.contains("next") || lower.contains("agla") || lower.contains("अगला") || lower.contains("skip")
        val asksPrev = lower.contains("previous") || lower.contains("prev") || lower.contains("pichhla") || lower.contains("पिछला")

        return when {
            asksNext && !lower.contains("youtube") -> LocalUtilityMatch.MusicControl(action = "next_track")
            asksPrev && !lower.contains("youtube") -> LocalUtilityMatch.MusicControl(action = "previous_track")
            asksPause && !lower.contains("youtube") -> LocalUtilityMatch.MusicControl(action = "pause_music")
            asksStop && !lower.contains("youtube") -> LocalUtilityMatch.MusicControl(action = "stop_music")
            asksResume && !lower.contains("youtube") -> LocalUtilityMatch.MusicControl(action = "resume_music")
            lower.contains("offline") || lower.contains("ऑफलाइन") || lower.contains("downloaded") -> {
                if (lower.contains("list") || lower.contains("dikhao") || lower.contains("kaun") || lower.contains("लिस्ट")) {
                    LocalUtilityMatch.MusicControl(action = "list_offline_music")
                } else {
                    val offlineFiller = setOf(
                        "offline", "downloaded", "download", "saved", "local",
                        "music", "song", "songs", "gaana", "gana", "gane", "track",
                        "play", "chalao", "chala", "bajao", "baja", "lagao", "laga",
                        "sunao", "karo", "wala", "wali", "ka", "ki", "ke", "se", "me", "mein",
                        "ऑफलाइन", "गाना", "गाने", "म्यूजिक", "म्यूज़िक", "सॉन्ग", "चलाओ", "चला", "बजाओ", "लगाओ"
                    )
                    val extractedQuery = clean.split(Regex("\\s+"))
                        .filter { token ->
                            val tokNorm = token.lowercase(Locale.ROOT).trim(',', '.', '?', '!', '"', '\'')
                            tokNorm.isNotBlank() && tokNorm !in offlineFiller
                        }
                        .joinToString(" ")
                        .trim()
                    LocalUtilityMatch.MusicControl(
                        action = "play_music",
                        query = extractedQuery,
                        offlineOnly = true
                    )
                }
            }
            else -> null
        }
    }

    fun buildOfflineStatusReport(
        context: Context,
        includeTime: Boolean = true,
        includeDate: Boolean = true,
        includeBattery: Boolean = true,
        includeBand: Boolean = true
    ): LocalUtilityMatch.OfflineReply {
        val now = Date()
        val timeFmt = SimpleDateFormat("hh:mm a", Locale.US).format(now)
        val dateFmt = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale("hi", "IN")).format(now)
        val (batteryPct, isCharging) = readBatteryInfo(context)
        val bandManager = TapMindBluetoothBandManager.getInstance(context)
        val bandStatusHindi = bandManager.getConnectionStatusHindi()

        val displayParts = mutableListOf<String>()
        val spokenParts = mutableListOf<String>()

        if (includeTime) {
            displayParts.add("⏰ समय: $timeFmt")
            spokenParts.add("अभी समय $timeFmt हो रहा है।")
        }
        if (includeDate) {
            displayParts.add("📅 तारीख: $dateFmt")
            spokenParts.add("आज $dateFmt है।")
        }
        if (includeBattery) {
            val chargeText = if (isCharging) "चार्जिंग पर है" else "बैटरी पर है"
            displayParts.add("🔋 फ़ोन बैटरी: $batteryPct% ($chargeText)")
            spokenParts.add("फ़ोन की बैटरी $batteryPct प्रतिशत है और अभी $chargeText।")
        }
        if (includeBand) {
            displayParts.add("🎧 बैंड: ${bandManager.refreshState().statusSummary}")
            spokenParts.add(bandStatusHindi)
        }

        return LocalUtilityMatch.OfflineReply(
            displayText = displayParts.joinToString("\n"),
            spokenHindi = spokenParts.joinToString(" ")
        )
    }

    fun readBatteryInfo(context: Context): Pair<Int, Boolean> {
        val intent = runCatching {
            context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return pct to charging
    }

    /**
     * Parses translator toggle commands cleanly.
     */
    fun parseTranslatorToggleCommand(lowerText: String): TranslatorDirection? {
        val mentionsTranslator = lowerText.contains("translator") || lowerText.contains("translate mode") ||
            lowerText.contains("अनुवाद मोड") || lowerText.contains("ट्रांसलेटर")
        if (!mentionsTranslator) return null

        if (lowerText.contains("off") || lowerText.contains("stop") || lowerText.contains("band") || lowerText.contains("बंद")) {
            return TranslatorDirection.OFF
        }
        if ((lowerText.contains("english to hindi") || lowerText.contains("इंग्लिश से हिंदी") || lowerText.contains("अंग्रेजी से हिंदी"))) {
            return TranslatorDirection.EN_TO_HI
        }
        if ((lowerText.contains("hindi to english") || lowerText.contains("हिंदी से इंग्लिश") || lowerText.contains("हिंदी से अंग्रेजी"))) {
            return TranslatorDirection.HI_TO_EN
        }
        return TranslatorDirection.HI_TO_EN
    }

    /**
     * Parses natural Hindi/English voice study timer commands, e.g.:
     * "25 minute ka study timer lagao", "set a 10 second timer", "1 hour revision timer", "timer cancel karo".
     */
    fun parseTimerCommand(rawText: String): ParsedTimerCommand? {
        val lower = rawText.trim().lowercase(Locale.ROOT)
        val hasAlarmWord = lower.contains("alarm") || lower.contains("अलार्म")
        val hasTimerWord = lower.contains("timer") || lower.contains("टाइमर") ||
            lower.contains("countdown") || lower.contains("pomodoro") ||
            hasAlarmWord ||
            (lower.contains("reminder") && Regex("\\d+").containsMatchIn(lower))
        if (!hasTimerWord) return null

        if (lower.contains("cancel") || lower.contains("stop") || lower.contains("band") || lower.contains("बंद") || lower.contains("हटाओ")) {
            return ParsedTimerCommand(durationSeconds = 0, label = "", isCancelRequest = true)
        }

        val regex = Regex("(\\d+)\\s*(sec|secs|second|seconds|सेकंड|min|mins|minute|minutes|मिनट|hr|hrs|hour|hours|ghanta|ghante|घंटा|घंटे)")
        val match = regex.find(lower) ?: return null
        val value = match.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: return null
        val unit = match.groupValues[2]

        val seconds = when {
            unit.startsWith("sec") || unit.contains("सेकंड") -> value
            unit.startsWith("hr") || unit.startsWith("hour") || unit.startsWith("ghant") || unit.contains("घंट") -> value * 3600
            else -> value * 60
        }.coerceIn(5, 6 * 3600)

        val label = when {
            hasAlarmWord -> "TapMind Alarm"
            lower.contains("study") || lower.contains("पढ़ाई") -> "Study Timer"
            lower.contains("revision") || lower.contains("रिवीजन") -> "Revision Timer"
            lower.contains("break") || lower.contains("ब्रेक") -> "Break Timer"
            lower.contains("pomodoro") -> "Pomodoro Focus"
            else -> "TapMind Timer"
        }
        return ParsedTimerCommand(durationSeconds = seconds, label = label)
    }

    /**
     * Creates a strictly single-recipient Android SMS composer Intent (`ACTION_SENDTO` `smsto:<singleNumber>`).
     * Never packs multiple numbers or non-standard `address` extras so Google Messages & OEM SMS apps
     * open directly to that 1 recipient thread with the live GPS message prefilled, ready to tap Send.
     */
    fun buildSingleRecipientSmsIntent(
        rawPhone: String,
        sosBody: String,
        addNewTaskFlag: Boolean
    ): Intent {
        val cleanPhone = sanitizeSinglePhoneNumber(rawPhone)
        val smsUri = Uri.fromParts("smsto", cleanPhone, null)
        return Intent(Intent.ACTION_SENDTO, smsUri).apply {
            putExtra("sms_body", sosBody)
            if (addNewTaskFlag) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
    }

    fun buildWhatsAppSosIntent(
        rawPhone: String,
        sosBody: String,
        addNewTaskFlag: Boolean,
        packageName: String? = null
    ): Intent {
        val waUrl = buildWhatsAppSosUrl(rawPhone, sosBody)
        return Intent(Intent.ACTION_VIEW, Uri.parse(waUrl)).apply {
            if (!packageName.isNullOrBlank()) {
                setPackage(packageName)
            }
            if (addNewTaskFlag) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
    }

    private fun launchSingleRecipientWhatsAppComposer(
        context: Context,
        cleanPhone: String,
        sosBody: String
    ): Boolean {
        val addNewTask = context !is Activity
        // 1. Direct WhatsApp Messenger to that exact saved number with prefilled live GPS message
        val launchedMainWa = runCatching {
            context.startActivity(
                buildWhatsAppSosIntent(
                    rawPhone = cleanPhone,
                    sosBody = sosBody,
                    addNewTaskFlag = addNewTask,
                    packageName = "com.whatsapp"
                )
            )
            true
        }.getOrDefault(false)
        if (launchedMainWa) return true

        // 2. Direct WhatsApp Business to that exact saved number
        val launchedBizWa = runCatching {
            context.startActivity(
                buildWhatsAppSosIntent(
                    rawPhone = cleanPhone,
                    sosBody = sosBody,
                    addNewTaskFlag = addNewTask,
                    packageName = "com.whatsapp.w4b"
                )
            )
            true
        }.getOrDefault(false)
        if (launchedBizWa) return true

        // 3. Generic wa.me App Link / Browser handler for that exact saved number
        return runCatching {
            context.startActivity(
                buildWhatsAppSosIntent(
                    rawPhone = cleanPhone,
                    sosBody = sosBody,
                    addNewTaskFlag = addNewTask,
                    packageName = null
                )
            )
            true
        }.getOrDefault(false)
    }

    private fun launchSingleRecipientSmsComposer(
        context: Context,
        cleanPhone: String,
        sosBody: String
    ): Boolean {
        val addNewTask = context !is Activity
        val primaryIntent = buildSingleRecipientSmsIntent(
            rawPhone = cleanPhone,
            sosBody = sosBody,
            addNewTaskFlag = addNewTask
        )
        val launchedPrimary = runCatching {
            context.startActivity(primaryIntent)
            true
        }.getOrDefault(false)
        if (launchedPrimary) return true

        // Fallback 1: Standard `sms:` VIEW intent for older OEM SMS apps
        val viewSmsIntent = Intent(Intent.ACTION_VIEW, Uri.fromParts("sms", cleanPhone, null)).apply {
            putExtra("sms_body", sosBody)
            if (addNewTask) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
        val launchedView = runCatching {
            context.startActivity(viewSmsIntent)
            true
        }.getOrDefault(false)
        if (launchedView) return true

        // Fallback 2: Plain text share sheet if no SMS app exists on device (e.g. Wi-Fi tablet)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "To: $cleanPhone\n$sosBody")
            if (addNewTask) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return runCatching {
            context.startActivity(shareIntent)
            true
        }.getOrDefault(false)
    }

    /**
     * Play-policy compliant Single-Recipient Emergency SOS with Live Exact Location:
     * 1. Validates that the saved recipient number exists immediately.
     * 2. Locks a fresh real-time high-accuracy GPS/Fused location fix right now (with fast fallback).
     * 3. Formats exact 6-decimal Google Maps pin + accuracy + optional area name + battery %.
     * 4. Opens either the SMS app (`smsto:<number>`) or WhatsApp (`wa.me/<digits>?text=...`)
     *    strictly for that ONE saved contact with the full message pre-typed so pressing Send dispatches immediately.
     */
    @SuppressLint("MissingPermission")
    suspend fun dispatchEmergencySosSuspend(
        context: Context,
        targetPhoneOverride: String? = null,
        channel: SosChannel = SosChannel.SMS
    ): SosDispatchResult {
        val appCtx = context.applicationContext
        val contacts = getSosContacts(appCtx)
        val chosenContact = if (!targetPhoneOverride.isNullOrBlank()) {
            val targetKey = normalizePhoneKey(targetPhoneOverride)
            contacts.firstOrNull { normalizePhoneKey(it.phone) == targetKey }
                ?: SosContact(name = "Emergency Contact", phone = targetPhoneOverride.trim())
        } else {
            contacts.firstOrNull()
        }

        val cleanPhone = chosenContact?.let { sanitizeSinglePhoneNumber(it.phone) }.orEmpty()
        if (chosenContact == null || cleanPhone.isBlank()) {
            return SosDispatchResult(
                launchedSmsComposer = false,
                guardianPhone = "",
                guardianName = "",
                channel = channel,
                locationLink = null,
                isLiveFreshLocation = false,
                accuracyMeters = null,
                smsBody = "",
                displaySummary = "⚠️ Emergency SOS: पहले Band Hub में 1 SOS कॉन्टैक्ट नंबर सेव करें।",
                spokenHindi = "इमरजेंसी एसओएस के लिए पहले बैंड हब में एक कॉन्टैक्ट नंबर सेव करें।"
            )
        }

        val (location, isFreshFix) = getFreshExactLocationSuspend(appCtx, timeoutMs = 4200L)
        val addressLine = if (location != null) {
            resolveShortAddressLineSuspend(appCtx, location.latitude, location.longitude)
        } else {
            null
        }
        val mapsLink = location?.let { formatExactLocationMapsLink(it.latitude, it.longitude) }
        val accuracyMeters = location?.takeIf { it.hasAccuracy() && it.accuracy > 0f }?.accuracy?.toInt()
        val (batteryPct, _) = readBatteryInfo(appCtx)
        val sosBody = buildSosMessageBody(location = location, addressLine = addressLine, batteryPct = batteryPct)

        val launched = withContext(Dispatchers.Main) {
            when (channel) {
                SosChannel.SMS -> launchSingleRecipientSmsComposer(
                    context = context,
                    cleanPhone = cleanPhone,
                    sosBody = sosBody
                )
                SosChannel.WHATSAPP -> launchSingleRecipientWhatsAppComposer(
                    context = context,
                    cleanPhone = cleanPhone,
                    sosBody = sosBody
                )
            }
        }

        val locTag = when {
            location == null -> "Location permission/GPS बंद है"
            isFreshFix -> "Live Exact GPS${accuracyMeters?.let { " (±${it}m)" }.orEmpty()}"
            else -> "Last Known GPS${accuracyMeters?.let { " (±${it}m)" }.orEmpty()}"
        }
        val channelLabel = if (channel == SosChannel.WHATSAPP) "WhatsApp" else "SMS"

        val spoken = if (launched) {
            if (channel == SosChannel.WHATSAPP) {
                "इमरजेंसी एसओएस तैयार है। व्हाट्सएप पर ${chosenContact.name} के नंबर पर आपकी लाइव लोकेशन के साथ मैसेज खुल गया है, बस सेंड दबाएँ।"
            } else {
                "इमरजेंसी एसओएस तैयार है। ${chosenContact.name} के नंबर पर आपकी लाइव लोकेशन के साथ मैसेज खुल गया है, बस सेंड दबाएँ।"
            }
        } else {
            "इमरजेंसी एसओएस लोकेशन तैयार है, लेकिन इस फ़ोन में $channelLabel ऐप नहीं खुल सका।"
        }

        return SosDispatchResult(
            launchedSmsComposer = launched,
            guardianPhone = cleanPhone,
            guardianName = chosenContact.name,
            channel = channel,
            locationLink = mapsLink,
            isLiveFreshLocation = isFreshFix,
            accuracyMeters = accuracyMeters,
            smsBody = sosBody,
            displaySummary = "🚨 $channelLabel SOS → ${chosenContact.name} ($cleanPhone) • $locTag",
            spokenHindi = spoken
        )
    }

    /**
     * Synchronous wrapper (uses best last known location immediately without blocking main thread).
     * Prefer [dispatchEmergencySosSuspend] whenever called inside a coroutine for live exact GPS.
     */
    @SuppressLint("MissingPermission")
    fun dispatchEmergencySos(
        context: Context,
        targetPhoneOverride: String? = null
    ): SosDispatchResult {
        val appCtx = context.applicationContext
        val contacts = getSosContacts(appCtx)
        val chosenContact = if (!targetPhoneOverride.isNullOrBlank()) {
            val targetKey = normalizePhoneKey(targetPhoneOverride)
            contacts.firstOrNull { normalizePhoneKey(it.phone) == targetKey }
                ?: SosContact(name = "Emergency Contact", phone = targetPhoneOverride.trim())
        } else {
            contacts.firstOrNull()
        }

        val location = getBestLastKnownLocation(appCtx)
        val mapsLink = location?.let { formatExactLocationMapsLink(it.latitude, it.longitude) }
        val accuracyMeters = location?.takeIf { it.hasAccuracy() && it.accuracy > 0f }?.accuracy?.toInt()
        val (batteryPct, _) = readBatteryInfo(appCtx)
        val sosBody = buildSosMessageBody(location = location, addressLine = null, batteryPct = batteryPct)

        val cleanPhone = chosenContact?.let { sanitizeSinglePhoneNumber(it.phone) }.orEmpty()
        if (chosenContact == null || cleanPhone.isBlank()) {
            return SosDispatchResult(
                launchedSmsComposer = false,
                guardianPhone = "",
                guardianName = "",
                locationLink = mapsLink,
                isLiveFreshLocation = false,
                accuracyMeters = accuracyMeters,
                smsBody = sosBody,
                displaySummary = "⚠️ Emergency SOS: पहले Band Hub में 1 SOS कॉन्टैक्ट नंबर सेव करें।\n$sosBody",
                spokenHindi = "इमरजेंसी एसओएस के लिए पहले बैंड हब में एक कॉन्टैक्ट नंबर सेव करें।"
            )
        }

        val launched = launchSingleRecipientSmsComposer(
            context = context,
            cleanPhone = cleanPhone,
            sosBody = sosBody
        )
        val spoken = if (launched) {
            "इमरजेंसी एसओएस तैयार है। ${chosenContact.name} के लिए लोकेशन के साथ मैसेज खोल दिया गया है।"
        } else {
            "इमरजेंसी एसओएस लोकेशन तैयार है, लेकिन मैसेज ऐप नहीं खुल सका।"
        }
        return SosDispatchResult(
            launchedSmsComposer = launched,
            guardianPhone = cleanPhone,
            guardianName = chosenContact.name,
            locationLink = mapsLink,
            isLiveFreshLocation = false,
            accuracyMeters = accuracyMeters,
            smsBody = sosBody,
            displaySummary = "🚨 Emergency SOS → ${chosenContact.name} ($cleanPhone)\n$sosBody",
            spokenHindi = spoken
        )
    }

    /**
     * Fetches a LIVE, high-accuracy location fix using FusedLocationProviderClient AND Android native
     * GPS/Network LocationManager in parallel, falling back cleanly to the freshest cached fix if indoors.
     */
    @SuppressLint("MissingPermission")
    private suspend fun getFreshExactLocationSuspend(
        context: Context,
        timeoutMs: Long = 4200L
    ): Pair<Location?, Boolean> {
        val hasFine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null to false

        val freshFix = withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val fusedDeferred = async(Dispatchers.IO) {
                    requestFusedCurrentLocation(context, hasFine)
                }
                val nativeDeferred = async(Dispatchers.IO) {
                    requestNativeCurrentLocation(context, hasFine)
                }

                // Prefer Fused high-accuracy fix first (fast Wi-Fi + Cell + GPS pinpoint)
                val fused = withTimeoutOrNull(2800L) { fusedDeferred.await() }
                if (fused != null && (!fused.hasAccuracy() || fused.accuracy <= 65f)) {
                    nativeDeferred.cancel()
                    return@coroutineScope fused
                }
                val native = withTimeoutOrNull(1400L) { nativeDeferred.await() }
                pickMoreAccurateRecentLocation(fused, native)
            }
        }

        if (freshFix != null) {
            return freshFix to true
        }

        // Fallback: freshest last-known fix from Fused + LocationManager
        val fusedLast = withTimeoutOrNull(700L) { requestFusedLastKnownLocation(context) }
        val nativeLast = getBestLastKnownLocation(context)
        val bestFallback = pickMoreAccurateRecentLocation(fusedLast, nativeLast)
        return bestFallback to false
    }

    private fun pickMoreAccurateRecentLocation(a: Location?, b: Location?): Location? {
        if (a == null) return b
        if (b == null) return a
        val timeDeltaMs = a.time - b.time
        if (timeDeltaMs > 45_000L) return a
        if (timeDeltaMs < -45_000L) return b
        val accA = if (a.hasAccuracy()) a.accuracy else Float.MAX_VALUE
        val accB = if (b.hasAccuracy()) b.accuracy else Float.MAX_VALUE
        return if (accA <= accB) a else b
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFusedCurrentLocation(context: Context, hasFine: Boolean): Location? {
        val result = CompletableDeferred<Location?>()
        val cts = CancellationTokenSource()
        try {
            val client = LocationServices.getFusedLocationProviderClient(context)
            val request = CurrentLocationRequest.Builder()
                .setPriority(
                    if (hasFine) Priority.PRIORITY_HIGH_ACCURACY
                    else Priority.PRIORITY_BALANCED_POWER_ACCURACY
                )
                .setDurationMillis(3200L)
                .setMaxUpdateAgeMillis(15_000L)
                .build()
            client.getCurrentLocation(request, cts.token)
                .addOnSuccessListener { loc -> if (!result.isCompleted) result.complete(loc) }
                .addOnFailureListener { if (!result.isCompleted) result.complete(null) }
                .addOnCanceledListener { if (!result.isCompleted) result.complete(null) }
            return withTimeoutOrNull(3400L) { result.await() }
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { cts.cancel() }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFusedLastKnownLocation(context: Context): Location? {
        val result = CompletableDeferred<Location?>()
        return try {
            val client = LocationServices.getFusedLocationProviderClient(context)
            client.lastLocation
                .addOnSuccessListener { loc -> if (!result.isCompleted) result.complete(loc) }
                .addOnFailureListener { if (!result.isCompleted) result.complete(null) }
            withTimeoutOrNull(650L) { result.await() }
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestNativeCurrentLocation(context: Context, hasFine: Boolean): Location? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val provider = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false) ->
                LocationManager.FUSED_PROVIDER
            hasFine && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false) ->
                LocationManager.GPS_PROVIDER
            runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false) ->
                LocationManager.NETWORK_PROVIDER
            else -> return null
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val deferred = CompletableDeferred<Location?>()
            val cancelSignal = CancellationSignal()
            val executor = Executors.newSingleThreadExecutor()
            try {
                lm.getCurrentLocation(provider, cancelSignal, executor) { loc ->
                    if (!deferred.isCompleted) deferred.complete(loc)
                }
                return withTimeoutOrNull(3200L) { deferred.await() }
            } catch (_: Throwable) {
                return null
            } finally {
                runCatching { cancelSignal.cancel() }
                runCatching { executor.shutdownNow() }
            }
        } else {
            val deferred = CompletableDeferred<Location?>()
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (!deferred.isCompleted) deferred.complete(location)
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                override fun onProviderEnabled(provider: String) = Unit
                override fun onProviderDisabled(provider: String) = Unit
            }
            return try {
                withContext(Dispatchers.Main) {
                    @Suppress("DEPRECATION")
                    lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                }
                withTimeoutOrNull(3000L) { deferred.await() }
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { lm.removeUpdates(listener) }
            }
        }
    }

    private suspend fun resolveShortAddressLineSuspend(
        context: Context,
        latitude: Double,
        longitude: Double
    ): String? {
        if (!Geocoder.isPresent()) return null
        return withTimeoutOrNull(850L) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val geocoder = Geocoder(context, Locale.getDefault())
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val deferred = CompletableDeferred<String?>()
                        geocoder.getFromLocation(latitude, longitude, 1) { addresses ->
                            val line = addresses.firstOrNull()?.getAddressLine(0)?.trim()
                            if (!deferred.isCompleted) deferred.complete(line)
                        }
                        deferred.await()
                    } else {
                        @Suppress("DEPRECATION")
                        geocoder.getFromLocation(latitude, longitude, 1)
                            ?.firstOrNull()
                            ?.getAddressLine(0)
                            ?.trim()
                    }
                }.getOrNull()
            }
        }?.takeIf { it.isNotBlank() }
    }

    @SuppressLint("MissingPermission")
    private fun getBestLastKnownLocation(context: Context): Location? {
        val hasFine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return null
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            if (hasFine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        var best: Location? = null
        for (p in providers) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            best = pickMoreAccurateRecentLocation(best, loc)
        }
        return best
    }
}
