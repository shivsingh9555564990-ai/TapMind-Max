package com.example.music

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.PowerManager
import android.provider.OpenableColumns
import android.util.Log
import com.example.band.TapMindUtilityEngine
import com.example.data.DownloadedMusicEntity
import com.example.data.MusicDao
import com.example.data.TapMindDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

enum class MusicRepeatMode {
    OFF,
    ALL,
    ONE
}

data class MusicPlayerUiState(
    val currentTrack: TapMindMusicTrack? = null,
    val queue: List<TapMindMusicTrack> = emptyList(),
    val queueIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: MusicRepeatMode = MusicRepeatMode.OFF,
    val searchQuery: String = "",
    val isSearching: Boolean = false,
    val searchResults: List<TapMindMusicTrack> = emptyList(),
    val offlineTracks: List<TapMindMusicTrack> = emptyList(),
    val downloadProgressMap: Map<String, Int> = emptyMap(),
    val statusNotice: String = "",
    val errorMessage: String = "",
    val customMusicBaseUrl: String = "",
    val autoPausedForVoice: Boolean = false
)

data class PlayByCriteriaResult(
    val track: TapMindMusicTrack,
    val matchType: MusicMatchType,
    val criteriaSummary: String,
    val requestedQuery: String,
    val isOffline: Boolean
)

/**
 * In-App Background Music Player + Offline Download Manager + Smart Band Voice Sync.
 *
 * Design rules:
 * - Plays streams and offline local audio files cleanly inside TapMind (even with screen off).
 * - Does NOT register a competing MediaSession so `Mini boost 4` Smart Band button continues to
 *   exclusively trigger TapMind Push-to-Talk AI.
 * - Automatically pauses / ducks when user triggers PTT mic or AI speaks on Bluetooth Band, and
 *   resumes afterward only if auto-paused for voice.
 */
class TapMindMusicPlayerManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val musicDao: MusicDao by lazy { TapMindDatabase.getInstance(appContext).musicDao() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(
        MusicPlayerUiState(
            customMusicBaseUrl = prefs.getString(KEY_CUSTOM_MUSIC_BASE_URL, "").orEmpty()
        )
    )
    val uiState: StateFlow<MusicPlayerUiState> = _uiState.asStateFlow()

    private val playerLock = Any()
    private var mediaPlayer: MediaPlayer? = null
    private var progressJob: Job? = null
    private var playbackWakeLock: PowerManager.WakeLock? = null
    private var userExplicitlyPausedOrStopped: Boolean = false
    @Volatile
    private var streamErrorRetriesRemaining: Int = 0

    init {
        scope.launch {
            runCatching {
                musicDao.observeAllTracks().collect { entities ->
                    val offlineList = entities
                        .filter { entity ->
                            val f = File(entity.localFilePath)
                            f.exists() && f.length() > 4096L
                        }
                        .map { it.toTrack() }
                    _uiState.update { state ->
                        val updatedCurrent = state.currentTrack?.let { cur ->
                            offlineList.firstOrNull { it.trackId == cur.trackId } ?: cur
                        }
                        state.copy(
                            offlineTracks = offlineList,
                            currentTrack = updatedCurrent
                        )
                    }
                }
            }.onFailure { e ->
                Log.w(TAG, "Offline tracks observer error: ${e.message}")
            }
        }
    }

    fun setCustomMusicBaseUrl(rawUrl: String) {
        val clean = rawUrl.trim().trimEnd('/')
        prefs.edit().putString(KEY_CUSTOM_MUSIC_BASE_URL, clean).apply()
        _uiState.update { it.copy(customMusicBaseUrl = clean) }
    }

    private suspend fun findScoredOfflineMatches(parsed: SongCriteriaQuery): List<TapMindMusicTrack> =
        withContext(Dispatchers.IO) {
            val allValid = musicDao.getAllTracksList()
                .filter { File(it.localFilePath).let { f -> f.exists() && f.length() > 4096L } }
                .map { it.toTrack() }
            if (parsed.allQueryTokens.isEmpty() && parsed.cleanedQuery.isBlank()) {
                return@withContext allValid
            }
            allValid
                .map { track -> track to TapMindMusicCatalogClient.scoreTrackAgainstCriteria(track, parsed) }
                .filter { (_, score) -> score > 0 }
                .sortedByDescending { (_, score) -> score }
                .map { (track, _) -> track }
        }

    suspend fun searchTracks(
        query: String,
        forceOnline: Boolean = true,
        artistHint: String = "",
        criteriaHint: String = ""
    ): List<TapMindMusicTrack> {
        return searchTracksWithOutcome(
            query = query,
            forceOnline = forceOnline,
            artistHint = artistHint,
            criteriaHint = criteriaHint
        ).first
    }

    private suspend fun searchTracksWithOutcome(
        query: String,
        forceOnline: Boolean = true,
        artistHint: String = "",
        criteriaHint: String = ""
    ): Pair<List<TapMindMusicTrack>, MusicSearchOutcome?> {
        val cleanQuery = query.trim()
        val parsed = TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = cleanQuery,
            artistHint = artistHint,
            criteriaHint = criteriaHint
        )
        _uiState.update {
            it.copy(
                searchQuery = cleanQuery,
                isSearching = true,
                errorMessage = "",
                statusNotice = if (cleanQuery.isBlank() && artistHint.isBlank() && criteriaHint.isBlank()) {
                    "Indian, Bollywood & offline songs load ho rahe hain..."
                } else {
                    "Searching \"${parsed.cleanedQuery.ifBlank { cleanQuery }}\"..."
                }
            )
        }

        // 1. Offline Room library searched with tokenized criteria scoring
        val offlineMatches = findScoredOfflineMatches(parsed)

        val onlineOutcome = if (forceOnline && TapMindUtilityEngine.isNetworkOnline(appContext)) {
            TapMindMusicCatalogClient.searchTracksByCriteria(
                rawQuery = cleanQuery,
                artistHint = artistHint,
                criteriaHint = criteriaHint,
                customBaseUrl = _uiState.value.customMusicBaseUrl,
                limit = 16
            )
        } else {
            null
        }
        val onlineMatches = onlineOutcome?.tracks.orEmpty()

        // Merge with offline copy replacing identical online IDs, keeping highest-relevance matches on top
        val offlineById = offlineMatches.associateBy { it.trackId }
        val exactOffline = offlineMatches.filter {
            TapMindMusicCatalogClient.isStrongExactMatch(it, parsed)
        }
        val otherOffline = offlineMatches.filterNot { off -> exactOffline.any { it.trackId == off.trackId } }
        val merged = buildList {
            addAll(exactOffline)
            onlineMatches.forEach { online ->
                add(offlineById[online.trackId] ?: online)
            }
            otherOffline.forEach { off ->
                if (none { it.trackId == off.trackId }) {
                    add(off)
                }
            }
        }

        val notice = when {
            merged.isNotEmpty() && onlineMatches.isEmpty() && !TapMindUtilityEngine.isNetworkOnline(appContext) ->
                "Offline mode: ${offlineMatches.size} downloaded track(s) mile."
            merged.isNotEmpty() && onlineOutcome?.matchType == MusicMatchType.SAME_CRITERIA_FALLBACK ->
                "Exact track open catalog me nahi mila — same criteria (${onlineOutcome.criteriaSummary}) ke ${merged.size} tracks mile."
            merged.isNotEmpty() ->
                "Found ${merged.size} track(s) (${offlineMatches.size} offline)."
            !TapMindUtilityEngine.isNetworkOnline(appContext) ->
                "Internet band hai aur \"$cleanQuery\" offline library me nahi mila."
            else ->
                "\"$cleanQuery\" ke liye koi playable open track nahi mila."
        }

        _uiState.update {
            it.copy(
                isSearching = false,
                searchResults = merged,
                statusNotice = notice
            )
        }
        return merged to onlineOutcome
    }

    suspend fun playByQuery(query: String, preferOfflineOnly: Boolean = false): Result<TapMindMusicTrack> {
        return playByCriteria(
            query = query,
            preferOfflineOnly = preferOfflineOnly
        ).map { it.track }
    }

    suspend fun playByCriteria(
        query: String,
        artistHint: String = "",
        criteriaHint: String = "",
        preferOfflineOnly: Boolean = false
    ): Result<PlayByCriteriaResult> {
        val cleanQuery = listOf(query, artistHint, criteriaHint)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()
        val parsed = TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = query,
            artistHint = artistHint,
            criteriaHint = criteriaHint
        )

        val isOnline = TapMindUtilityEngine.isNetworkOnline(appContext)
        val offlineCandidates = findScoredOfflineMatches(parsed)
        val bestOffline = offlineCandidates.firstOrNull()
        val offlineStrongMatch = if (parsed.hasSpecificSongName) {
            TapMindMusicCatalogClient.isStrongExactMatch(bestOffline, parsed)
        } else {
            bestOffline != null
        }

        // Only play offline immediately if it strongly matches the requested song/criteria OR we cannot go online
        if (bestOffline != null && (offlineStrongMatch || preferOfflineOnly || !isOnline)) {
            val allOfflineFallback = if (offlineCandidates.isNotEmpty()) {
                offlineCandidates
            } else {
                withContext(Dispatchers.IO) {
                    musicDao.getAllTracksList()
                        .filter { File(it.localFilePath).let { f -> f.exists() && f.length() > 4096L } }
                        .map { it.toTrack() }
                }
            }
            val chosen = bestOffline
            streamErrorRetriesRemaining = 2
            playTrack(chosen, allOfflineFallback)
            val matchType = when {
                TapMindMusicCatalogClient.isStrongExactMatch(chosen, parsed) -> MusicMatchType.EXACT_MATCH
                !parsed.hasSpecificSongName -> MusicMatchType.CRITERIA_MATCH
                else -> MusicMatchType.SAME_CRITERIA_FALLBACK
            }
            return Result.success(
                PlayByCriteriaResult(
                    track = chosen,
                    matchType = matchType,
                    criteriaSummary = parsed.criteriaSummary,
                    requestedQuery = cleanQuery,
                    isOffline = true
                )
            )
        }

        if (preferOfflineOnly || !isOnline) {
            // If offline-only requested and a criteria query matched no scored track, try any offline track if query was generic
            if (cleanQuery.isBlank()) {
                val anyOffline = withContext(Dispatchers.IO) {
                    musicDao.getAllTracksList()
                        .filter { File(it.localFilePath).let { f -> f.exists() && f.length() > 4096L } }
                        .map { it.toTrack() }
                }
                if (anyOffline.isNotEmpty()) {
                    val chosen = anyOffline.first()
                    streamErrorRetriesRemaining = 2
                    playTrack(chosen, anyOffline)
                    return Result.success(
                        PlayByCriteriaResult(
                            track = chosen,
                            matchType = MusicMatchType.CRITERIA_MATCH,
                            criteriaSummary = "Offline Library",
                            requestedQuery = cleanQuery,
                            isOffline = true
                        )
                    )
                }
            }
            val msg = if (cleanQuery.isBlank()) {
                "Abhi koi offline gaana downloaded nahi hai. Online hone par download karein ya phone se audio import karein."
            } else {
                "\"$cleanQuery\" offline library me nahi mila aur internet abhi band hai."
            }
            _uiState.update { it.copy(errorMessage = msg, statusNotice = msg) }
            return Result.failure(IllegalStateException(msg))
        }

        val (found, onlineOutcome) = searchTracksWithOutcome(
            query = query,
            forceOnline = true,
            artistHint = artistHint,
            criteriaHint = criteriaHint
        )
        val first = found.firstOrNull()
            ?: return Result.failure(IllegalStateException("\"$cleanQuery\" ya uske same criteria (${parsed.criteriaSummary}) ka koi playable online track nahi mila."))

        val resolvedMatchType = when {
            TapMindMusicCatalogClient.isStrongExactMatch(first, parsed) -> MusicMatchType.EXACT_MATCH
            onlineOutcome != null -> onlineOutcome.matchType
            !parsed.hasSpecificSongName -> MusicMatchType.CRITERIA_MATCH
            else -> MusicMatchType.SAME_CRITERIA_FALLBACK
        }
        val statusOverride = when (resolvedMatchType) {
            MusicMatchType.EXACT_MATCH -> null
            MusicMatchType.CRITERIA_MATCH -> "Criteria (${parsed.criteriaSummary}): ${first.title}"
            MusicMatchType.SAME_CRITERIA_FALLBACK ->
                "Exact nahi mila — same criteria (${parsed.criteriaSummary}): ${first.title}"
        }

        streamErrorRetriesRemaining = 2
        playTrack(first, found, customLoadingNotice = statusOverride)
        return Result.success(
            PlayByCriteriaResult(
                track = first,
                matchType = resolvedMatchType,
                criteriaSummary = parsed.criteriaSummary,
                requestedQuery = cleanQuery,
                isOffline = first.isOfflineAvailable
            )
        )
    }

    suspend fun playTrack(
        track: TapMindMusicTrack,
        queueOverride: List<TapMindMusicTrack>? = null,
        customLoadingNotice: String? = null
    ) {
        userExplicitlyPausedOrStopped = false
        val effectiveQueue = when {
            !queueOverride.isNullOrEmpty() -> queueOverride
            _uiState.value.queue.any { it.trackId == track.trackId } -> _uiState.value.queue
            else -> listOf(track) + _uiState.value.offlineTracks.filterNot { it.trackId == track.trackId }
        }
        val idx = effectiveQueue.indexOfFirst { it.trackId == track.trackId }.coerceAtLeast(0)
        val resolvedTrack = withContext(Dispatchers.IO) {
            val offlineEntity = musicDao.getTrackById(track.trackId)
            if (offlineEntity != null && File(offlineEntity.localFilePath).let { it.exists() && it.length() > 4096L }) {
                musicDao.updateLastPlayed(offlineEntity.trackId, System.currentTimeMillis())
                offlineEntity.toTrack()
            } else {
                track
            }
        }

        val isLocal = resolvedTrack.isOfflineAvailable
        val sourceData = if (isLocal) resolvedTrack.localFilePath else resolvedTrack.streamUrl
        if (sourceData.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Is track ka audio source uplabdh nahi hai.") }
            return
        }

        _uiState.update {
            it.copy(
                currentTrack = resolvedTrack,
                queue = effectiveQueue,
                queueIndex = idx,
                isPlaying = false,
                isBuffering = true,
                positionMs = 0L,
                durationMs = resolvedTrack.durationSec * 1000L,
                errorMessage = "",
                autoPausedForVoice = false,
                statusNotice = customLoadingNotice ?: if (isLocal) {
                    "Offline chal raha hai: ${resolvedTrack.title}"
                } else {
                    "Loading in TapMind: ${resolvedTrack.title}..."
                }
            )
        }

        withContext(Dispatchers.IO) {
            prepareAndStartMediaPlayer(resolvedTrack, sourceData, isLocal)
        }
    }

    private fun prepareAndStartMediaPlayer(
        track: TapMindMusicTrack,
        dataSource: String,
        isLocalFile: Boolean
    ) {
        synchronized(playerLock) {
            releasePlayerLocked(clearState = false)
            acquireMusicWakeLock()
            val mp = MediaPlayer()
            try {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                mp.setDataSource(dataSource)
                mp.setOnPreparedListener { prepared ->
                    synchronized(playerLock) {
                        if (mediaPlayer !== prepared) return@setOnPreparedListener
                        runCatching { prepared.setVolume(1.0f, 1.0f) }
                        prepared.start()
                        val totalDur = runCatching { prepared.duration.toLong() }.getOrDefault(0L)
                            .takeIf { it > 0L } ?: (track.durationSec * 1000L)
                        _uiState.update {
                            it.copy(
                                isPlaying = true,
                                isBuffering = false,
                                durationMs = totalDur,
                                positionMs = 0L,
                                autoPausedForVoice = false,
                                statusNotice = if (isLocalFile) {
                                    "Offline Playing: ${track.title}"
                                } else {
                                    "Playing: ${track.title}"
                                }
                            )
                        }
                        startProgressTicker()
                    }
                }
                mp.setOnCompletionListener {
                    scope.launch {
                        handleTrackCompletion()
                    }
                }
                mp.setOnErrorListener { _, what, extra ->
                    Log.w(TAG, "MediaPlayer error what=$what extra=$extra for ${track.title}")
                    synchronized(playerLock) {
                        releasePlayerLocked(clearState = false)
                    }
                    val retriesLeft = streamErrorRetriesRemaining
                    val stNow = _uiState.value
                    val nextIdx = stNow.queueIndex + 1
                    if (!userExplicitlyPausedOrStopped &&
                        retriesLeft > 0 &&
                        nextIdx in stNow.queue.indices
                    ) {
                        streamErrorRetriesRemaining = retriesLeft - 1
                        val backupTrack = stNow.queue[nextIdx]
                        _uiState.update {
                            it.copy(
                                isPlaying = false,
                                isBuffering = true,
                                statusNotice = "Backup track try ho raha hai: ${backupTrack.title}..."
                            )
                        }
                        scope.launch {
                            playTrack(backupTrack, stNow.queue)
                        }
                    } else {
                        streamErrorRetriesRemaining = 0
                        _uiState.update {
                            it.copy(
                                isPlaying = false,
                                isBuffering = false,
                                errorMessage = "Gaana play nahi ho saka (stream error $what).",
                                statusNotice = "Stream error — doosra track try karein."
                            )
                        }
                    }
                    true
                }
                mediaPlayer = mp
                mp.prepareAsync()
            } catch (e: Throwable) {
                Log.e(TAG, "MediaPlayer setup failed: ${e.message}", e)
                runCatching { mp.release() }
                mediaPlayer = null
                releaseMusicWakeLock()
                _uiState.update {
                    it.copy(
                        isPlaying = false,
                        isBuffering = false,
                        errorMessage = e.message ?: "Music player error"
                    )
                }
            }
        }
    }

    private suspend fun handleTrackCompletion() {
        val st = _uiState.value
        if (st.repeatMode == MusicRepeatMode.ONE && st.currentTrack != null) {
            playTrack(st.currentTrack, st.queue)
            return
        }
        val moved = nextTrack(fromAutoAdvance = true)
        if (!moved) {
            synchronized(playerLock) {
                releasePlayerLocked(clearState = false)
            }
            _uiState.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    positionMs = it.durationMs,
                    statusNotice = "Queue finished"
                )
            }
        }
    }

    fun pause() {
        userExplicitlyPausedOrStopped = true
        synchronized(playerLock) {
            val mp = mediaPlayer
            if (mp != null && runCatching { mp.isPlaying }.getOrDefault(false)) {
                runCatching { mp.pause() }
            }
            progressJob?.cancel()
            releaseMusicWakeLock()
        }
        _uiState.update {
            it.copy(
                isPlaying = false,
                autoPausedForVoice = false,
                statusNotice = "Music paused"
            )
        }
    }

    fun resume() {
        userExplicitlyPausedOrStopped = false
        val st = _uiState.value
        synchronized(playerLock) {
            val mp = mediaPlayer
            if (mp != null) {
                runCatching {
                    mp.setVolume(1.0f, 1.0f)
                    mp.start()
                    acquireMusicWakeLock()
                }
                _uiState.update {
                    it.copy(
                        isPlaying = true,
                        autoPausedForVoice = false,
                        statusNotice = "Playing: ${st.currentTrack?.title ?: "Music"}"
                    )
                }
                startProgressTicker()
                return
            }
        }
        // If MediaPlayer was released earlier, reload current track cleanly
        val trackToPlay = st.currentTrack ?: st.offlineTracks.firstOrNull()
        if (trackToPlay != null) {
            scope.launch { playTrack(trackToPlay, st.queue) }
        }
    }

    fun togglePlayPause() {
        if (_uiState.value.isPlaying) pause() else resume()
    }

    fun stop() {
        userExplicitlyPausedOrStopped = true
        synchronized(playerLock) {
            releasePlayerLocked(clearState = true)
        }
        _uiState.update {
            it.copy(
                currentTrack = null,
                isPlaying = false,
                isBuffering = false,
                positionMs = 0L,
                durationMs = 0L,
                autoPausedForVoice = false,
                statusNotice = "Music stopped"
            )
        }
    }

    fun seekTo(positionMs: Long) {
        synchronized(playerLock) {
            val mp = mediaPlayer ?: return
            val clamped = positionMs.coerceAtLeast(0L).toInt()
            runCatching { mp.seekTo(clamped) }
            _uiState.update { it.copy(positionMs = clamped.toLong()) }
        }
    }

    suspend fun nextTrack(fromAutoAdvance: Boolean = false): Boolean {
        val st = _uiState.value
        val queue = st.queue.ifEmpty { st.offlineTracks }
        if (queue.isEmpty()) return false
        val nextIdx = when {
            st.shuffleEnabled && queue.size > 1 -> {
                val candidates = queue.indices.filter { it != st.queueIndex }
                candidates.random()
            }
            st.queueIndex + 1 < queue.size -> st.queueIndex + 1
            st.repeatMode == MusicRepeatMode.ALL || !fromAutoAdvance -> 0
            else -> return false
        }
        playTrack(queue[nextIdx], queue)
        return true
    }

    suspend fun previousTrack(): Boolean {
        val st = _uiState.value
        if (st.positionMs > 4000L) {
            seekTo(0L)
            return true
        }
        val queue = st.queue.ifEmpty { st.offlineTracks }
        if (queue.isEmpty()) return false
        val prevIdx = if (st.queueIndex - 1 >= 0) st.queueIndex - 1 else queue.lastIndex
        playTrack(queue[prevIdx], queue)
        return true
    }

    fun toggleShuffle() {
        _uiState.update { it.copy(shuffleEnabled = !it.shuffleEnabled) }
    }

    fun cycleRepeatMode() {
        _uiState.update {
            val next = when (it.repeatMode) {
                MusicRepeatMode.OFF -> MusicRepeatMode.ALL
                MusicRepeatMode.ALL -> MusicRepeatMode.ONE
                MusicRepeatMode.ONE -> MusicRepeatMode.OFF
            }
            it.copy(repeatMode = next)
        }
    }

    /**
     * Automatically pauses active music playback when Smart Band PTT mic opens or AI TTS begins
     * speaking so microphone capture and voice clarity stay crystal-clean.
     */
    fun pauseForVoiceInteraction() {
        if (userExplicitlyPausedOrStopped) return
        synchronized(playerLock) {
            val mp = mediaPlayer ?: return
            val currentlyPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
            if (currentlyPlaying) {
                runCatching { mp.pause() }
                progressJob?.cancel()
                _uiState.update {
                    it.copy(
                        isPlaying = false,
                        autoPausedForVoice = true
                    )
                }
            }
        }
    }

    fun resumeAfterVoiceInteractionIfAutoPaused() {
        if (userExplicitlyPausedOrStopped) return
        if (!_uiState.value.autoPausedForVoice) return
        synchronized(playerLock) {
            val mp = mediaPlayer
            if (mp != null) {
                runCatching {
                    mp.setVolume(1.0f, 1.0f)
                    mp.start()
                    acquireMusicWakeLock()
                }
                _uiState.update {
                    it.copy(
                        isPlaying = true,
                        autoPausedForVoice = false
                    )
                }
                startProgressTicker()
            } else {
                _uiState.update { it.copy(autoPausedForVoice = false) }
            }
        }
    }

    fun duckVolume(duck: Boolean) {
        synchronized(playerLock) {
            val mp = mediaPlayer ?: return
            val vol = if (duck) 0.14f else 1.0f
            runCatching { mp.setVolume(vol, vol) }
        }
    }

    suspend fun downloadTrackOffline(track: TapMindMusicTrack): Result<TapMindMusicTrack> =
        withContext(Dispatchers.IO) {
            if (track.isOfflineAvailable) {
                return@withContext Result.success(track)
            }
            val streamUrl = track.streamUrl.trim()
            if (!streamUrl.startsWith("http")) {
                return@withContext Result.failure(IllegalArgumentException("Track ka download URL missing hai."))
            }

            updateDownloadProgress(track.trackId, 1)
            val musicDir = File(appContext.filesDir, MUSIC_SUBDIR).apply { mkdirs() }
            val safeId = track.trackId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val ext = when {
                streamUrl.contains(".m4a", ignoreCase = true) -> "m4a"
                streamUrl.contains(".ogg", ignoreCase = true) -> "ogg"
                else -> "mp3"
            }
            val finalFile = File(musicDir, "${safeId}.$ext")
            val tempFile = File(musicDir, "${safeId}.$ext.tmp")

            try {
                val req = Request.Builder()
                    .url(streamUrl)
                    .header("User-Agent", "TapMind-Android/1.0")
                    .build()
                TapMindMusicCatalogClient.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Download failed (HTTP ${resp.code})")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty audio response")
                    val totalBytes = body.contentLength()
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            var copied = 0L
                            var lastPct = 1
                            while (true) {
                                val read = input.read(buf)
                                if (read == -1) break
                                output.write(buf, 0, read)
                                copied += read
                                if (totalBytes > 0) {
                                    val pct = ((copied * 100L) / totalBytes).toInt().coerceIn(1, 99)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        updateDownloadProgress(track.trackId, pct)
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                }

                if (!tempFile.exists() || tempFile.length() < 8_192L) {
                    runCatching { tempFile.delete() }
                    throw IllegalStateException("Downloaded audio file chhoti ya corrupt hai.")
                }

                if (finalFile.exists()) finalFile.delete()
                if (!tempFile.renameTo(finalFile)) {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                }

                val entity = DownloadedMusicEntity(
                    trackId = track.trackId,
                    title = track.title,
                    artist = track.artist,
                    durationSec = track.durationSec,
                    artworkUrl = track.artworkUrl,
                    streamUrl = streamUrl,
                    localFilePath = finalFile.absolutePath,
                    sourceProvider = track.sourceProvider,
                    fileSizeBytes = finalFile.length(),
                    createdAt = System.currentTimeMillis(),
                    lastPlayedAt = System.currentTimeMillis()
                )
                musicDao.upsertTrack(entity)
                clearDownloadProgress(track.trackId)

                val savedTrack = entity.toTrack()
                _uiState.update { state ->
                    val updatedCurrent = if (state.currentTrack?.trackId == savedTrack.trackId) savedTrack else state.currentTrack
                    val updatedResults = state.searchResults.map {
                        if (it.trackId == savedTrack.trackId) savedTrack else it
                    }
                    state.copy(
                        currentTrack = updatedCurrent,
                        searchResults = updatedResults,
                        statusNotice = "Offline saved: ${savedTrack.title}"
                    )
                }
                Result.success(savedTrack)
            } catch (e: Throwable) {
                runCatching { tempFile.delete() }
                clearDownloadProgress(track.trackId)
                _uiState.update {
                    it.copy(errorMessage = "Download failed: ${e.message}")
                }
                Result.failure(e)
            }
        }

    suspend fun downloadByQuery(query: String): Result<TapMindMusicTrack> {
        val current = _uiState.value.currentTrack
        if (query.isBlank() && current != null) {
            return downloadTrackOffline(current)
        }
        val clean = query.trim()
        val parsed = TapMindMusicCatalogClient.parseSongCriteria(clean)
        val offlineMatches = findScoredOfflineMatches(parsed)
        val existingOffline = offlineMatches.firstOrNull {
            !parsed.hasSpecificSongName || TapMindMusicCatalogClient.isStrongExactMatch(it, parsed)
        }
        if (existingOffline != null) {
            return Result.success(existingOffline)
        }
        val searchRes = searchTracks(clean, forceOnline = true)
        val first = searchRes.firstOrNull()
            ?: return Result.failure(IllegalStateException("\"$clean\" download ke liye nahi mila."))
        return downloadTrackOffline(first)
    }

    /**
     * Zero-permission SAF Audio Import (ActivityResultContracts.OpenDocument for audio files):
     * copies user-selected local audio file into app storage so TapMind can play it offline anytime.
     */
    suspend fun importLocalAudioFromUri(uri: Uri): Result<TapMindMusicTrack> =
        withContext(Dispatchers.IO) {
            try {
                val resolver = appContext.contentResolver
                val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) cursor.getString(idx) else null
                        } else null
                    }
                    ?.trim()
                    .orEmpty()
                    .ifBlank { "Local_Audio_${System.currentTimeMillis()}.mp3" }

                val trackId = "loc_${UUID.randomUUID().toString().take(10)}"
                val musicDir = File(appContext.filesDir, MUSIC_SUBDIR).apply { mkdirs() }
                val ext = displayName.substringAfterLast('.', "mp3").lowercase()
                    .takeIf { it in setOf("mp3", "m4a", "wav", "ogg", "aac", "flac") } ?: "mp3"
                val destFile = File(musicDir, "$trackId.$ext")

                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output)
                        output.flush()
                    }
                } ?: throw IllegalStateException("Selected audio file open nahi ho saki.")

                if (!destFile.exists() || destFile.length() < 1024L) {
                    runCatching { destFile.delete() }
                    throw IllegalStateException("Selected audio file khali hai.")
                }

                val cleanTitle = displayName.substringBeforeLast('.').ifBlank { displayName }
                val entity = DownloadedMusicEntity(
                    trackId = trackId,
                    title = cleanTitle,
                    artist = "Phone Audio Import",
                    durationSec = 0,
                    artworkUrl = "",
                    streamUrl = "",
                    localFilePath = destFile.absolutePath,
                    sourceProvider = DownloadedMusicEntity.PROVIDER_LOCAL_IMPORT,
                    fileSizeBytes = destFile.length(),
                    createdAt = System.currentTimeMillis(),
                    lastPlayedAt = System.currentTimeMillis()
                )
                musicDao.upsertTrack(entity)
                val imported = entity.toTrack()
                _uiState.update { it.copy(statusNotice = "Imported offline: $cleanTitle") }
                Result.success(imported)
            } catch (e: Throwable) {
                _uiState.update { it.copy(errorMessage = "Audio import error: ${e.message}") }
                Result.failure(e)
            }
        }

    suspend fun deleteOfflineTrack(trackId: String): Boolean = withContext(Dispatchers.IO) {
        val existing = musicDao.getTrackById(trackId) ?: return@withContext false
        runCatching { File(existing.localFilePath).delete() }
        musicDao.deleteTrackById(trackId)
        _uiState.update { state ->
            val cur = state.currentTrack
            val updatedCur = if (cur?.trackId == trackId) {
                cur.copy(localFilePath = "")
            } else {
                cur
            }
            state.copy(
                currentTrack = updatedCur,
                statusNotice = "Offline copy removed: ${existing.title}"
            )
        }
        true
    }

    suspend fun deleteOfflineTrackByQuery(query: String): DownloadedMusicEntity? = withContext(Dispatchers.IO) {
        val match = musicDao.searchOfflineTracks(query.trim()).firstOrNull() ?: return@withContext null
        deleteOfflineTrack(match.trackId)
        match
    }

    private fun startProgressTicker() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                delay(500L)
                synchronized(playerLock) {
                    val mp = mediaPlayer ?: return@launch
                    val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                    if (!playing) return@launch
                    val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L)
                    val dur = runCatching { mp.duration.toLong() }.getOrDefault(0L)
                    _uiState.update {
                        it.copy(
                            isPlaying = true,
                            positionMs = pos.coerceAtLeast(0L),
                            durationMs = if (dur > 0L) dur else it.durationMs
                        )
                    }
                }
            }
        }
    }

    private fun releasePlayerLocked(clearState: Boolean) {
        progressJob?.cancel()
        progressJob = null
        mediaPlayer?.let { mp ->
            runCatching {
                if (mp.isPlaying) mp.stop()
            }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        mediaPlayer = null
        releaseMusicWakeLock()
        if (clearState) {
            userExplicitlyPausedOrStopped = true
        }
    }

    private fun acquireMusicWakeLock() {
        runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (playbackWakeLock == null) {
                playbackWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TapMind::MusicPlaybackWakeLock")
                    .apply { setReferenceCounted(false) }
            }
            if (playbackWakeLock?.isHeld == false) {
                playbackWakeLock?.acquire(3 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseMusicWakeLock() {
        runCatching {
            if (playbackWakeLock?.isHeld == true) {
                playbackWakeLock?.release()
            }
        }
    }

    private fun updateDownloadProgress(trackId: String, progressPct: Int) {
        _uiState.update {
            it.copy(downloadProgressMap = it.downloadProgressMap + (trackId to progressPct))
        }
    }

    private fun clearDownloadProgress(trackId: String) {
        _uiState.update {
            it.copy(downloadProgressMap = it.downloadProgressMap - trackId)
        }
    }

    private fun DownloadedMusicEntity.toTrack(): TapMindMusicTrack {
        return TapMindMusicTrack(
            trackId = trackId,
            title = title,
            artist = artist,
            durationSec = durationSec,
            artworkUrl = artworkUrl,
            streamUrl = streamUrl,
            localFilePath = localFilePath,
            sourceProvider = sourceProvider,
            fileSizeBytes = fileSizeBytes
        )
    }

    companion object {
        private const val TAG = "TapMindMusicPlayer"
        private const val PREFS_NAME = "tapmind_music_prefs"
        private const val KEY_CUSTOM_MUSIC_BASE_URL = "custom_music_base_url"
        private const val MUSIC_SUBDIR = "tapmind_music"

        @Volatile
        private var INSTANCE: TapMindMusicPlayerManager? = null

        fun getInstance(context: Context): TapMindMusicPlayerManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: TapMindMusicPlayerManager(context).also { INSTANCE = it }
            }
        }

        fun formatDurationMs(ms: Long): String {
            val totalSec = (ms / 1000L).coerceAtLeast(0L)
            val mins = totalSec / 60L
            val secs = totalSec % 60L
            return String.format(java.util.Locale.US, "%d:%02d", mins, secs)
        }
    }
}
