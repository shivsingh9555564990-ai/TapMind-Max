package com.example.music

import com.example.data.DownloadedMusicEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class TapMindMusicTrack(
    val trackId: String,
    val title: String,
    val artist: String,
    val durationSec: Int = 0,
    val artworkUrl: String = "",
    val streamUrl: String = "",
    val localFilePath: String = "",
    val sourceProvider: String = DownloadedMusicEntity.PROVIDER_AUDIUS,
    val fileSizeBytes: Long = 0L,
    val criteriaTags: String = ""
) {
    val isOfflineAvailable: Boolean
        get() = localFilePath.isNotBlank() && runCatching {
            val f = java.io.File(localFilePath)
            f.exists() && f.length() > 4096L
        }.getOrDefault(false)
}

enum class MusicMatchType {
    EXACT_MATCH,
    CRITERIA_MATCH,
    SAME_CRITERIA_FALLBACK
}

data class SongCriteriaQuery(
    val rawQuery: String,
    val cleanedQuery: String,
    val songTitleTokens: List<String>,
    val allQueryTokens: List<String>,
    val artistTokens: List<String>,
    val matchedArtistPhrase: String,
    val criteriaTokens: List<String>,
    val isIndianPreferred: Boolean,
    val criteriaSummary: String
) {
    val hasSpecificSongName: Boolean
        get() = songTitleTokens.isNotEmpty()
}

data class MusicSearchOutcome(
    val tracks: List<TapMindMusicTrack>,
    val matchType: MusicMatchType,
    val parsedQuery: SongCriteriaQuery,
    val criteriaSummary: String
)

/**
 * Zero-keyless open music catalog client tuned for Indian, Hindi, Bollywood, Punjabi,
 * Bhajan/Sufi, Lofi, and Classical music alongside general search:
 * 1. Internet Archive (`https://archive.org`) — huge public catalog of full-length MP3 Indian & Hindi tracks.
 * 2. Audius decentralized discovery API (`https://api.audius.co`) — fast keyless streaming & Indian/Hindi indie/remix tracks.
 * 3. Optional user-configured Custom Music JSON Base URL (empty by default).
 *
 * Matching strategy:
 * - Always aims for the exact requested song name first (even inside multi-track Archive albums).
 * - If the exact song name is missing in open catalogs, falls back progressively along the SAME criteria
 *   (artist -> artist + mood/genre -> mood/genre + language -> Indian music seed) rather than unrelated tracks.
 */
object TapMindMusicCatalogClient {

    private const val AUDIUS_BOOTSTRAP_URL = "https://api.audius.co"
    private const val AUDIUS_APP_NAME = "TapMind"
    private const val HOST_CACHE_TTL_MS = 15 * 60 * 1000L

    private val CONVERSATIONAL_FILLER_TOKENS = setOf(
        "song", "songs", "gaana", "gana", "gane", "geet", "music", "track", "tracks",
        "audio", "mp3", "play", "playing", "chalao", "chala", "chalo", "bajao", "baja",
        "bajaiye", "lagao", "laga", "lagaiye", "sunao", "suno", "please", "pls", "plz",
        "mujhe", "mujhko", "mere", "mera", "meri", "ek", "koi", "kuch", "wala", "wali",
        "wale", "ka", "ki", "ke", "ko", "se", "par", "pe", "mein", "me", "bhi", "toh",
        "to", "zaroor", "zara", "jara", "abhi", "turant", "fatafat", "accha", "achha",
        "badhiya", "badiya", "top", "best", "good", "nice", "super", "hit", "hits",
        "collection", "jukebox", "playlist", "for", "with", "and", "the", "a", "an",
        "tapmind", "app", "andar", "karo", "krdo", "kar", "do", "de", "dena", "dijiye",
        "bina", "kisi", "youtube", "spotify", "offline", "download", "karna", "hai"
    )

    private val DEVANAGARI_TERM_REPLACEMENTS = listOf(
        "हनुमान चालीसा" to "hanuman chalisa",
        "गायत्री मंत्र" to "gayatri mantra",
        "महामृत्युंजय मंत्र" to "mahamrityunjay mantra",
        "शिव तांडव" to "shiv tandav",
        "अरिजीत सिंह" to "arijit singh",
        "अरिजीत" to "arijit singh",
        "किशोर कुमार" to "kishore kumar",
        "लता मंगेशकर" to "lata mangeshkar",
        "मोहम्मद रफी" to "mohammed rafi",
        "सोनू निगम" to "sonu nigam",
        "श्रेया घोषाल" to "shreya ghoshal",
        "कुमार सानू" to "kumar sanu",
        "जुबिन नौटियाल" to "jubin nautiyal",
        "दिलजीत दोसांझ" to "diljit dosanjh",
        "सिद्धू मूसेवाला" to "sidhu moose wala",
        "तुम ही हो" to "tum hi ho",
        "केसरिया" to "kesariya",
        "चन्ना मेरेया" to "channa mereya",
        "भजन" to "bhajan",
        "आरती" to "aarti",
        "चालीसा" to "chalisa",
        "मंत्र" to "mantra",
        "सूफी" to "sufi",
        "ग़ज़ल" to "ghazal",
        "गजल" to "ghazal",
        "कव्वाली" to "qawwali",
        "पंजाबी" to "punjabi",
        "बॉलीवुड" to "bollywood",
        "हिंदी" to "hindi",
        "हिन्दी" to "hindi",
        "रोमांटिक" to "romantic",
        "रोमांस" to "romantic",
        "सैड" to "sad",
        "उदास" to "sad",
        "दर्द" to "sad",
        "प्यार" to "love",
        "लोफी" to "lofi",
        "शास्त्रीय" to "classical",
        "क्लासिकल" to "classical",
        "बांसुरी" to "flute",
        "सितार" to "sitar",
        "तबला" to "tabla",
        "वर्कआउट" to "workout",
        "जिम" to "gym",
        "पार्टी" to "party",
        "डांस" to "dance",
        "पुराने" to "old classic",
        "नए" to "new",
        "गाना" to " ",
        "गाने" to " ",
        "गीत" to " ",
        "संगीत" to " ",
        "म्यूजिक" to " ",
        "म्यूज़िक" to " ",
        "सॉन्ग" to " ",
        "चलाओ" to " ",
        "चला" to " ",
        "बजाओ" to " ",
        "लगाओ" to " ",
        "सुनाओ" to " "
    )

    private val KNOWN_ARTISTS = listOf(
        "arijit singh", "kishore kumar", "lata mangeshkar", "mohammed rafi", "mohd rafi",
        "mukesh", "sonu nigam", "shreya ghoshal", "asha bhosle", "udit narayan",
        "alka yagnik", "kumar sanu", "atif aslam", "ar rahman", "a r rahman",
        "diljit dosanjh", "sidhu moose wala", "ap dhillon", "badshah", "honey singh",
        "yo yo honey singh", "neha kakkar", "jubin nautiyal", "darshan raval", "b praak",
        "mohit chauhan", "rahat fateh ali khan", "nusrat fateh ali khan", "jagjit singh",
        "pankaj udhas", "anuv jain", "prateek kuhad", "pritam", "vishal shekhar",
        "shankar mahadevan", "sunidhi chauhan", "armaan malik", "hariharan",
        "gulshan kumar", "anuradha paudwal", "zakir hussain", "ravi shankar",
        "hariprasad chaurasia", "bismillah khan", "bhimsen joshi", "kk",
        "arijit", "kishore", "lata", "rafi", "shreya", "diljit", "sidhu", "jubin"
    )

    private val CRITERIA_KEYWORDS = setOf(
        "indian", "india", "hindi", "bollywood", "punjabi", "bhajan", "aarti", "arti",
        "chalisa", "mantra", "devotional", "bhakti", "sufi", "ghazal", "gazal",
        "qawwali", "qawali", "desi", "hindustani", "carnatic", "sitar", "tabla",
        "bansuri", "flute", "classical", "instrumental", "romantic", "love", "sad",
        "dard", "heartbreak", "breakup", "lofi", "chill", "study", "focus", "sleep",
        "relax", "meditation", "old", "retro", "classic", "90s", "80s", "70s", "2000s",
        "party", "dance", "club", "dj", "remix", "workout", "gym", "motivation",
        "rap", "hiphop", "hip", "hop", "bhangra", "garba", "rabindra", "bhojpuri",
        "marathi", "tamil", "telugu", "kannada", "malayalam", "gujarati", "bengali",
        "english", "pop", "rock", "jazz", "acoustic", "unplugged", "mashup"
    )

    private val INDIAN_QUERY_KEYWORDS = setOf(
        "indian", "india", "hindi", "bollywood", "punjabi", "bhajan", "aarti", "arti",
        "chalisa", "mantra", "devotional", "bhakti", "sufi", "ghazal", "gazal",
        "qawwali", "qawali", "desi", "hindustani", "carnatic", "sitar", "tabla",
        "bansuri", "flute", "classical", "arijit", "kishore", "lata", "rafi", "mukesh",
        "sonu", "shreya", "asha", "udit", "alka", "kk", "atif", "rahman", "diljit",
        "sidhu", "ap", "badshah", "honey", "neha", "jubin", "darshan", "bhojpuri",
        "marathi", "tamil", "telugu", "kannada", "malayalam", "gujarati", "bengali",
        "rabindra", "garba", "bhangra", "gaana", "gana", "geet", "sangeet",
        "romantic", "sad", "lofi", "old", "retro", "90s", "80s", "70s", "tum",
        "kesariya", "channa", "mereya", "dil", "ishq", "pyar", "sanam", "zindagi",
        "jaan", "hanuman", "gayatri", "krishna", "shiv", "ram", "ganesh", "jai"
    )

    private val NEGATIVE_NON_SONG_WORDS = setOf(
        "karaoke", "tutorial", "lesson", "lecture", "audiobook", "podcast",
        "speech", "interview", "ringtone", "news", "commentary", "sermon"
    )

    internal val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Volatile
    private var cachedAudiusHosts: List<String> = emptyList()

    @Volatile
    private var cachedHostsAtMs: Long = 0L

    internal fun normalizeMusicQueryText(rawText: String): String {
        var working = rawText.trim().lowercase(Locale.ROOT)
        if (working.isBlank()) return ""
        for ((src, target) in DEVANAGARI_TERM_REPLACEMENTS) {
            if (working.contains(src)) {
                working = working.replace(src, " $target ")
            }
        }
        return working
            .replace(Regex("[\\p{Punct}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    internal fun parseSongCriteria(
        rawQuery: String,
        artistHint: String = "",
        criteriaHint: String = ""
    ): SongCriteriaQuery {
        val combinedRaw = listOf(rawQuery, artistHint, criteriaHint)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()

        val normalizedMain = normalizeMusicQueryText(rawQuery)
        val normalizedArtist = normalizeMusicQueryText(artistHint)
        val normalizedCriteria = normalizeMusicQueryText(criteriaHint)
        val normalizedCombined = listOf(normalizedMain, normalizedArtist, normalizedCriteria)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val rawTokens = normalizedCombined
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() && it !in CONVERSATIONAL_FILLER_TOKENS }
            .distinct()

        // Detect artist phrase (explicit artistHint takes priority, else match KNOWN_ARTISTS)
        val matchedArtistPhrase = when {
            normalizedArtist.isNotBlank() -> normalizedArtist
            else -> KNOWN_ARTISTS.firstOrNull { artist ->
                val pattern = Regex("(^|\\s)${Regex.escape(artist)}(\\s|$)")
                pattern.containsMatchIn(normalizedCombined)
            }.orEmpty()
        }
        val artistTokens = matchedArtistPhrase
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() && it !in CONVERSATIONAL_FILLER_TOKENS }
            .distinct()

        val criteriaTokens = buildList {
            rawTokens.filter { it in CRITERIA_KEYWORDS }.forEach { add(it) }
            normalizedCriteria.split(Regex("\\s+"))
                .filter { it.isNotBlank() && it !in CONVERSATIONAL_FILLER_TOKENS && it !in artistTokens }
                .forEach { add(it) }
        }.distinct()

        val artistAndCriteriaSet = (artistTokens + criteriaTokens).toSet()
        val songTitleTokens = rawTokens.filter { tok ->
            tok !in artistAndCriteriaSet
        }

        val cleanedParts = buildList {
            songTitleTokens.forEach { add(it) }
            artistTokens.forEach { add(it) }
            criteriaTokens.filterNot { it == "indian" || it == "hindi" }.take(2).forEach { add(it) }
            if (isEmpty() && criteriaTokens.isNotEmpty()) {
                addAll(criteriaTokens.take(4))
            }
        }.distinct()
        val cleanedQuery = cleanedParts.joinToString(" ").trim()

        val isIndian = isLikelyIndianMusicQuery(normalizedCombined) ||
            matchedArtistPhrase.isNotBlank() ||
            criteriaTokens.any { it in INDIAN_QUERY_KEYWORDS }

        val summaryParts = buildList {
            if (matchedArtistPhrase.isNotBlank()) {
                add(matchedArtistPhrase.split(" ").joinToString(" ") { w ->
                    w.replaceFirstChar { ch -> ch.uppercase(Locale.ROOT) }
                })
            }
            criteriaTokens
                .filterNot { it == "songs" || it == "song" }
                .take(3)
                .forEach { add(it.replaceFirstChar { ch -> ch.uppercase(Locale.ROOT) }) }
            if (isEmpty() && isIndian) add("Indian Hindi")
        }.distinct()

        return SongCriteriaQuery(
            rawQuery = combinedRaw,
            cleanedQuery = cleanedQuery,
            songTitleTokens = songTitleTokens,
            allQueryTokens = rawTokens,
            artistTokens = artistTokens,
            matchedArtistPhrase = matchedArtistPhrase,
            criteriaTokens = criteriaTokens,
            isIndianPreferred = isIndian,
            criteriaSummary = summaryParts.joinToString(" • ").ifBlank {
                if (cleanedQuery.isNotBlank()) cleanedQuery else "Indian Hindi"
            }
        )
    }

    internal fun buildCriteriaFallbackQueries(parsed: SongCriteriaQuery): List<String> {
        val queries = LinkedHashSet<String>()
        val primaryMood = parsed.criteriaTokens.firstOrNull {
            it !in setOf("indian", "hindi", "bollywood", "india")
        }
        val langOrStyle = when {
            "punjabi" in parsed.criteriaTokens -> "punjabi"
            "bhajan" in parsed.criteriaTokens || "aarti" in parsed.criteriaTokens ||
                "chalisa" in parsed.criteriaTokens || "mantra" in parsed.criteriaTokens ||
                "devotional" in parsed.criteriaTokens -> "bhajan"
            "ghazal" in parsed.criteriaTokens || "sufi" in parsed.criteriaTokens ||
                "qawwali" in parsed.criteriaTokens -> "ghazal sufi"
            "classical" in parsed.criteriaTokens || "sitar" in parsed.criteriaTokens ||
                "flute" in parsed.criteriaTokens || "bansuri" in parsed.criteriaTokens ||
                "tabla" in parsed.criteriaTokens -> "indian classical instrumental"
            "english" in parsed.criteriaTokens || !parsed.isIndianPreferred -> ""
            else -> "hindi bollywood"
        }

        // 1. Same Artist + Mood / Language (highest fidelity fallback when exact song title isn't found)
        if (parsed.matchedArtistPhrase.isNotBlank()) {
            if (!primaryMood.isNullOrBlank()) {
                queries.add("${parsed.matchedArtistPhrase} $primaryMood")
            }
            if (langOrStyle.isNotBlank() && !parsed.matchedArtistPhrase.contains(langOrStyle)) {
                queries.add("${parsed.matchedArtistPhrase} $langOrStyle".trim())
            }
            queries.add(parsed.matchedArtistPhrase)
        }

        // 2. Partial song title tokens (for multi-word song titles where 1 word caused 0 hits)
        if (parsed.songTitleTokens.size >= 2) {
            queries.add(parsed.songTitleTokens.take(2).joinToString(" "))
        }

        // 3. Same mood / genre + language criteria
        if (!primaryMood.isNullOrBlank()) {
            if (langOrStyle.isNotBlank()) {
                queries.add("$langOrStyle $primaryMood")
            }
            queries.add("$primaryMood song")
            if (parsed.isIndianPreferred) {
                queries.add("hindi $primaryMood")
            }
        }

        // 4. Era / Language style fallback
        if (langOrStyle.isNotBlank()) {
            queries.add("$langOrStyle song")
        }
        if (parsed.isIndianPreferred) {
            queries.add("hindi bollywood song")
        }

        // Never duplicate the already-attempted exact query
        queries.remove(parsed.cleanedQuery)
        queries.remove("")
        return queries.toList()
    }

    internal fun scoreTrackAgainstCriteria(
        track: TapMindMusicTrack,
        parsed: SongCriteriaQuery
    ): Int {
        if (parsed.allQueryTokens.isEmpty() && parsed.cleanedQuery.isBlank()) {
            return if (track.sourceProvider == DownloadedMusicEntity.PROVIDER_ARCHIVE) 20 else 10
        }
        val titleNorm = normalizeMusicQueryText(track.title)
        val artistNorm = normalizeMusicQueryText(track.artist)
        val tagsNorm = normalizeMusicQueryText(track.criteriaTags)
        val combinedNorm = "$titleNorm $artistNorm $tagsNorm".trim()

        var score = 0

        val exactSongPhrase = parsed.songTitleTokens.joinToString(" ")
        if (exactSongPhrase.isNotBlank()) {
            when {
                titleNorm == exactSongPhrase -> score += 160
                titleNorm.contains(exactSongPhrase) -> score += 125
                combinedNorm.contains(exactSongPhrase) -> score += 80
            }
        } else if (parsed.cleanedQuery.isNotBlank() && titleNorm.contains(parsed.cleanedQuery)) {
            score += 100
        }

        // Song title token coverage
        if (parsed.songTitleTokens.isNotEmpty()) {
            val matchedInTitle = parsed.songTitleTokens.count { titleNorm.contains(it) }
            val matchedAnywhere = parsed.songTitleTokens.count { combinedNorm.contains(it) }
            score += matchedInTitle * 42
            score += (matchedAnywhere - matchedInTitle).coerceAtLeast(0) * 18
            if (matchedInTitle == parsed.songTitleTokens.size) {
                score += 65
            } else if (matchedAnywhere == parsed.songTitleTokens.size) {
                score += 35
            }
        }

        // Artist match
        if (parsed.matchedArtistPhrase.isNotBlank()) {
            if (artistNorm.contains(parsed.matchedArtistPhrase) || titleNorm.contains(parsed.matchedArtistPhrase)) {
                score += 60
            } else {
                val artistHits = parsed.artistTokens.count { combinedNorm.contains(it) }
                score += artistHits * 25
            }
        }

        // Mood / Genre / Language criteria match
        if (parsed.criteriaTokens.isNotEmpty()) {
            val criteriaHits = parsed.criteriaTokens.count { tok -> combinedNorm.contains(tok) }
            score += criteriaHits * 22
        }

        // Indian boost when user asked for Indian music
        if (parsed.isIndianPreferred && isLikelyIndianMusicQuery(combinedNorm)) {
            score += 18
        }

        // Duration sanity: full songs (45s..14m) preferred over 5s clips or 60m spoken podcasts
        when (track.durationSec) {
            in 45..840 -> score += 10
            in 1..20 -> score -= 45
            in 1800..Int.MAX_VALUE -> {
                val askedLong = parsed.allQueryTokens.any { it in setOf("mix", "nonstop", "mashup", "jukebox", "lofi", "study") }
                if (!askedLong) score -= 28
            }
        }

        // Penalize karaoke/lecture/podcast/ringtone unless explicitly requested
        val wantsNegativeTerm = parsed.allQueryTokens.any { it in NEGATIVE_NON_SONG_WORDS }
        if (!wantsNegativeTerm) {
            if (NEGATIVE_NON_SONG_WORDS.any { combinedNorm.contains(it) }) {
                score -= 55
            }
        }

        return score
    }

    internal fun isStrongExactMatch(
        topTrack: TapMindMusicTrack?,
        parsed: SongCriteriaQuery
    ): Boolean {
        if (topTrack == null) return false
        if (!parsed.hasSpecificSongName) {
            return scoreTrackAgainstCriteria(topTrack, parsed) >= 35
        }
        val titleNorm = normalizeMusicQueryText(topTrack.title)
        val combinedNorm = "$titleNorm ${normalizeMusicQueryText(topTrack.artist)} ${normalizeMusicQueryText(topTrack.criteriaTags)}"
        val phrase = parsed.songTitleTokens.joinToString(" ")
        if (phrase.length >= 3 && titleNorm.contains(phrase)) return true
        val hitsInTitle = parsed.songTitleTokens.count { titleNorm.contains(it) }
        val hitsAnywhere = parsed.songTitleTokens.count { combinedNorm.contains(it) }
        return if (parsed.songTitleTokens.size == 1) {
            hitsInTitle == 1
        } else {
            hitsAnywhere == parsed.songTitleTokens.size ||
                (hitsInTitle * 2 >= parsed.songTitleTokens.size && scoreTrackAgainstCriteria(topTrack, parsed) >= 90)
        }
    }

    suspend fun searchOnlineTracks(
        query: String,
        customBaseUrl: String = "",
        limit: Int = 18
    ): List<TapMindMusicTrack> {
        return searchTracksByCriteria(
            rawQuery = query,
            customBaseUrl = customBaseUrl,
            limit = limit
        ).tracks
    }

    suspend fun searchTracksByCriteria(
        rawQuery: String,
        artistHint: String = "",
        criteriaHint: String = "",
        customBaseUrl: String = "",
        limit: Int = 18
    ): MusicSearchOutcome = withContext(Dispatchers.IO) {
        val parsed = parseSongCriteria(
            rawQuery = rawQuery,
            artistHint = artistHint,
            criteriaHint = criteriaHint
        )

        // 1. Optional Custom Music Base URL (if explicitly configured by user)
        val trimmedCustom = customBaseUrl.trim().trimEnd('/')
        if (trimmedCustom.startsWith("http://") || trimmedCustom.startsWith("https://")) {
            val customHits = runCatching {
                searchCustomEndpoint(trimmedCustom, parsed.cleanedQuery.ifBlank { rawQuery.trim() }, limit)
            }.getOrDefault(emptyList())
            if (customHits.isNotEmpty()) {
                val rankedCustom = rankAndDedupeTracks(customHits, parsed, limit)
                val exact = isStrongExactMatch(rankedCustom.firstOrNull(), parsed)
                return@withContext MusicSearchOutcome(
                    tracks = rankedCustom,
                    matchType = when {
                        exact -> MusicMatchType.EXACT_MATCH
                        !parsed.hasSpecificSongName -> MusicMatchType.CRITERIA_MATCH
                        else -> MusicMatchType.SAME_CRITERIA_FALLBACK
                    },
                    parsedQuery = parsed,
                    criteriaSummary = parsed.criteriaSummary
                )
            }
        }

        // 2. Primary Search (Exact Song + Criteria across Archive & Audius)
        val seedQuery = parsed.cleanedQuery.ifBlank { rawQuery.trim() }
        val primaryHits = fetchAndRankSingleQuery(
            queryText = seedQuery,
            parsed = parsed,
            limit = limit
        )
        val primaryTop = primaryHits.firstOrNull()
        val hasExactPrimary = isStrongExactMatch(primaryTop, parsed)
        val topScore = primaryTop?.let { scoreTrackAgainstCriteria(it, parsed) } ?: Int.MIN_VALUE

        if (primaryHits.isNotEmpty() && (hasExactPrimary || (!parsed.hasSpecificSongName && topScore >= 25))) {
            return@withContext MusicSearchOutcome(
                tracks = primaryHits,
                matchType = if (parsed.hasSpecificSongName) MusicMatchType.EXACT_MATCH else MusicMatchType.CRITERIA_MATCH,
                parsedQuery = parsed,
                criteriaSummary = parsed.criteriaSummary
            )
        }

        // 3. Progressive Same-Criteria Fallback when exact song wasn't found or scored weakly
        val fallbackPool = ArrayList<TapMindMusicTrack>()
        fallbackPool.addAll(primaryHits)
        val fallbackQueries = buildCriteriaFallbackQueries(parsed)
        for (fbQuery in fallbackQueries.take(3)) {
            val fbHits = fetchAndRankSingleQuery(
                queryText = fbQuery,
                parsed = parsed,
                limit = limit
            )
            fallbackPool.addAll(fbHits)
            val rankedSoFar = rankAndDedupeTracks(fallbackPool, parsed, limit)
            val bestSoFar = rankedSoFar.firstOrNull()
            if (isStrongExactMatch(bestSoFar, parsed)) {
                return@withContext MusicSearchOutcome(
                    tracks = rankedSoFar,
                    matchType = MusicMatchType.EXACT_MATCH,
                    parsedQuery = parsed,
                    criteriaSummary = parsed.criteriaSummary
                )
            }
            if (rankedSoFar.size >= 4 && (bestSoFar?.let { scoreTrackAgainstCriteria(it, parsed) } ?: 0) >= 25) {
                return@withContext MusicSearchOutcome(
                    tracks = rankedSoFar,
                    matchType = if (parsed.hasSpecificSongName) {
                        MusicMatchType.SAME_CRITERIA_FALLBACK
                    } else {
                        MusicMatchType.CRITERIA_MATCH
                    },
                    parsedQuery = parsed,
                    criteriaSummary = parsed.criteriaSummary
                )
            }
        }

        val finalRanked = rankAndDedupeTracks(fallbackPool, parsed, limit)
        MusicSearchOutcome(
            tracks = finalRanked,
            matchType = when {
                isStrongExactMatch(finalRanked.firstOrNull(), parsed) -> MusicMatchType.EXACT_MATCH
                !parsed.hasSpecificSongName -> MusicMatchType.CRITERIA_MATCH
                else -> MusicMatchType.SAME_CRITERIA_FALLBACK
            },
            parsedQuery = parsed,
            criteriaSummary = parsed.criteriaSummary
        )
    }

    private suspend fun fetchAndRankSingleQuery(
        queryText: String,
        parsed: SongCriteriaQuery,
        limit: Int
    ): List<TapMindMusicTrack> = coroutineScope {
        val archiveQuery = buildArchiveSearchSeedQuery(queryText)
        val audiusQuery = if (queryText.isBlank()) "hindi bollywood indian" else queryText

        val archiveDeferred = async {
            runCatching {
                searchInternetArchiveCatalog(
                    query = archiveQuery,
                    queryTokens = parsed.songTitleTokens.ifEmpty { parsed.allQueryTokens },
                    rawQueryPhrase = parsed.songTitleTokens.joinToString(" ").ifBlank { parsed.cleanedQuery },
                    limit = if (parsed.isIndianPreferred) limit.coerceAtMost(14) else 8
                )
            }.getOrDefault(emptyList())
        }
        val audiusDeferred = async {
            runCatching {
                searchAudiusCatalog(
                    query = audiusQuery,
                    limit = limit.coerceAtMost(12)
                )
            }.getOrDefault(emptyList())
        }
        val archiveHits = archiveDeferred.await()
        val audiusHits = audiusDeferred.await()
        rankAndDedupeTracks(archiveHits + audiusHits, parsed, limit)
    }

    internal fun rankAndDedupeTracks(
        tracks: List<TapMindMusicTrack>,
        parsed: SongCriteriaQuery,
        limit: Int
    ): List<TapMindMusicTrack> {
        if (tracks.isEmpty()) return emptyList()
        val sorted = tracks.sortedWith(
            compareByDescending<TapMindMusicTrack> { scoreTrackAgainstCriteria(it, parsed) }
                .thenByDescending {
                    if (parsed.isIndianPreferred && it.sourceProvider == DownloadedMusicEntity.PROVIDER_ARCHIVE) 1 else 0
                }
        )
        val seenKeys = HashSet<String>()
        val result = ArrayList<TapMindMusicTrack>(limit)
        for (track in sorted) {
            if (result.size >= limit) break
            val titleKey = track.title.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9\u0900-\u097F]+"), "")
            val dedupeKey = if (titleKey.length >= 4) titleKey else track.trackId
            if (seenKeys.add(dedupeKey)) {
                result.add(track)
            }
        }
        return result
    }

    internal fun isLikelyIndianMusicQuery(query: String): Boolean {
        val clean = query.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return true
        val tokens = clean.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        if (tokens.any { it in INDIAN_QUERY_KEYWORDS }) return true
        // Also treat Devanagari script queries as Indian music
        return clean.any { ch -> ch in '\u0900'..'\u097F' }
    }

    internal fun buildArchiveSearchSeedQuery(query: String): String {
        val clean = query.replace("\"", " ").trim()
        return if (clean.isBlank()) {
            "hindi OR bollywood OR punjabi OR bhajan OR ghazal OR indian"
        } else {
            clean
        }
    }

    internal fun buildArchiveLuceneQuery(query: String): String {
        val seed = buildArchiveSearchSeedQuery(query)
        val wrapped = "($seed)"
        return if (query.isBlank()) {
            "($wrapped AND (song OR songs OR music OR film OR album)) AND mediatype:(audio) AND (format:(\"VBR MP3\") OR format:(MP3))"
        } else {
            "$wrapped AND mediatype:(audio) AND (format:(\"VBR MP3\") OR format:(MP3))"
        }
    }

    internal fun mergeCatalogResults(
        archiveTracks: List<TapMindMusicTrack>,
        audiusTracks: List<TapMindMusicTrack>,
        prioritizeIndianArchive: Boolean,
        limit: Int
    ): List<TapMindMusicTrack> {
        val seenKeys = HashSet<String>()
        val result = ArrayList<TapMindMusicTrack>(limit)

        fun tryAdd(track: TapMindMusicTrack) {
            if (result.size >= limit) return
            val titleKey = track.title.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9\u0900-\u097F]+"), "")
            val dedupeKey = if (titleKey.length >= 4) titleKey else track.trackId
            if (seenKeys.add(dedupeKey)) {
                result.add(track)
            }
        }

        if (prioritizeIndianArchive) {
            var ai = 0
            var au = 0
            while (result.size < limit && (ai < archiveTracks.size || au < audiusTracks.size)) {
                if (ai < archiveTracks.size) tryAdd(archiveTracks[ai++])
                if (ai < archiveTracks.size) tryAdd(archiveTracks[ai++])
                if (au < audiusTracks.size) tryAdd(audiusTracks[au++])
            }
        } else {
            audiusTracks.forEach(::tryAdd)
            archiveTracks.forEach(::tryAdd)
        }
        return result
    }

    private fun discoverAudiusHosts(): List<String> {
        val now = System.currentTimeMillis()
        if (cachedAudiusHosts.isNotEmpty() && (now - cachedHostsAtMs) < HOST_CACHE_TTL_MS) {
            return cachedAudiusHosts
        }
        val req = Request.Builder()
            .url(AUDIUS_BOOTSTRAP_URL)
            .header("Accept", "application/json")
            .header("User-Agent", "TapMind-Android/1.0")
            .build()
        val body = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return cachedAudiusHosts
            resp.body?.string().orEmpty()
        }
        val parsed = parseAudiusHostDiscovery(body)
        if (parsed.isNotEmpty()) {
            cachedAudiusHosts = parsed
            cachedHostsAtMs = now
        }
        return parsed
    }

    private fun searchAudiusCatalog(query: String, limit: Int): List<TapMindMusicTrack> {
        val hosts = discoverAudiusHosts().ifEmpty {
            listOf(
                "https://discoveryprovider.audius.co",
                "https://discoveryprovider2.audius.co",
                "https://discoveryprovider3.audius.co"
            )
        }
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        for (rawHost in hosts.take(3)) {
            val host = rawHost.trim().trimEnd('/')
            val url = if (query.isBlank()) {
                "$host/v1/tracks/trending?limit=$limit&app_name=$AUDIUS_APP_NAME"
            } else {
                "$host/v1/tracks/search?query=$encodedQ&limit=$limit&app_name=$AUDIUS_APP_NAME"
            }
            val body = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .header("User-Agent", "TapMind-Android/1.0")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching ""
                    resp.body?.string().orEmpty()
                }
            }.getOrDefault("")
            if (body.isNotBlank()) {
                val tracks = parseAudiusTracksJson(body, host)
                if (tracks.isNotEmpty()) {
                    return tracks
                }
            }
        }
        return emptyList()
    }

    private suspend fun searchInternetArchiveCatalog(
        query: String,
        queryTokens: List<String> = emptyList(),
        rawQueryPhrase: String = "",
        limit: Int
    ): List<TapMindMusicTrack> =
        coroutineScope {
            val lucene = buildArchiveLuceneQuery(query)
            val encodedQ = URLEncoder.encode(lucene, "UTF-8")
            val searchUrl =
                "https://archive.org/advancedsearch.php?q=$encodedQ&fl[]=identifier,title,creator,subject&sort[]=downloads+desc&rows=${limit.coerceAtLeast(10)}&page=1&output=json"
            val searchBody = httpClient.newCall(
                Request.Builder()
                    .url(searchUrl)
                    .header("Accept", "application/json")
                    .header("User-Agent", "TapMind-Android/1.0")
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) return@coroutineScope emptyList()
                resp.body?.string().orEmpty()
            }
            val candidates = parseArchiveSearchJson(searchBody)
            if (candidates.isEmpty()) return@coroutineScope emptyList()

            val maxItemsToFetch = candidates.take(8)
            val perItemTracks = maxItemsToFetch.map { item ->
                async(Dispatchers.IO) {
                    val metaUrl = "https://archive.org/metadata/${item.identifier}/files"
                    val metaBody = runCatching {
                        httpClient.newCall(
                            Request.Builder()
                                .url(metaUrl)
                                .header("Accept", "application/json")
                                .header("User-Agent", "TapMind-Android/1.0")
                                .build()
                        ).execute().use { resp ->
                            if (!resp.isSuccessful) "" else resp.body?.string().orEmpty()
                        }
                    }.getOrDefault("")
                    val files = pickPlayableArchiveFiles(
                        rawFilesMetaJson = metaBody,
                        maxPerItem = 3,
                        queryTokens = queryTokens,
                        rawQueryPhrase = rawQueryPhrase
                    )
                    if (files.isEmpty()) return@async emptyList<TapMindMusicTrack>()
                    val encodedId = URLEncoder.encode(item.identifier, "UTF-8").replace("+", "%20")
                    files.mapIndexed { idx, pickedFile ->
                        val encodedFile = URLEncoder.encode(pickedFile.fileName, "UTF-8").replace("+", "%20")
                        val displayTitle = pickedFile.trackTitle.ifBlank {
                            if (files.size == 1 && !item.title.contains("collection", ignoreCase = true) && !item.title.contains("hits", ignoreCase = true)) {
                                item.title
                            } else {
                                formatArchiveTrackTitle(pickedFile.fileName, item.title)
                            }
                        }
                        val trackKey = if (idx == 0) {
                            "arch_${item.identifier}"
                        } else {
                            "arch_${item.identifier}_${pickedFile.fileName.hashCode()}"
                        }
                        TapMindMusicTrack(
                            trackId = trackKey,
                            title = displayTitle,
                            artist = item.creator.ifBlank { "Indian Archive" },
                            durationSec = pickedFile.durationSec,
                            artworkUrl = "https://archive.org/services/img/$encodedId",
                            streamUrl = "https://archive.org/download/$encodedId/$encodedFile",
                            sourceProvider = DownloadedMusicEntity.PROVIDER_ARCHIVE,
                            criteriaTags = item.subject
                        )
                    }
                }
            }.awaitAll().flatten()

            perItemTracks.take(limit)
        }

    private fun searchCustomEndpoint(baseUrl: String, query: String, limit: Int): List<TapMindMusicTrack> {
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val url = if (query.isBlank()) {
            "$baseUrl/trending?limit=$limit"
        } else {
            "$baseUrl/search?q=$encodedQ&limit=$limit"
        }
        val body = httpClient.newCall(
            Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "TapMind-Android/1.0")
                .build()
        ).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        return parseCustomMusicTracksJson(body)
    }

    internal data class ArchiveCandidate(
        val identifier: String,
        val title: String,
        val creator: String,
        val subject: String = ""
    )

    internal data class ArchivePickedFile(
        val fileName: String,
        val durationSec: Int,
        val trackTitle: String = ""
    )

    internal fun formatArchiveTrackTitle(fileName: String, fallbackAlbumTitle: String): String {
        val base = fileName.substringAfterLast('/')
            .substringBeforeLast('.')
            .replace("_vbr", "", ignoreCase = true)
            .replace("_64kb", "", ignoreCase = true)
            .replace(Regex("^[0-9]{1,3}[_\\-.\\s]+"), "")
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        return base.ifBlank { fallbackAlbumTitle }
    }

    internal fun parseAudiusHostDiscovery(rawJson: String): List<String> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONObject(rawJson).optJSONArray("data") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val host = arr.optString(i).trim().trimEnd('/')
                    if (host.startsWith("https://")) add(host)
                }
            }
        }.getOrDefault(emptyList())
    }

    internal fun parseAudiusTracksJson(rawJson: String, discoveryHost: String): List<TapMindMusicTrack> {
        if (rawJson.isBlank()) return emptyList()
        val host = discoveryHost.trim().trimEnd('/')
        return runCatching {
            val arr = JSONObject(rawJson).optJSONArray("data") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val title = obj.optString("title").trim()
                    if (id.isBlank() || title.isBlank()) continue
                    val artist = obj.optJSONObject("user")?.optString("name").orEmpty().trim()
                        .ifBlank { "Independent Artist" }
                    val duration = obj.optInt("duration", 0).coerceAtLeast(0)
                    val artObj = obj.optJSONObject("artwork")
                    val artwork = artObj?.optString("480x480")?.takeIf { it.startsWith("http") }
                        ?: artObj?.optString("150x150")?.takeIf { it.startsWith("http") }
                        ?: ""
                    val genre = obj.optString("genre").trim()
                    val mood = obj.optString("mood").trim()
                    val tags = obj.optString("tags").trim()
                    val criteriaTags = listOf(genre, mood, tags)
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                    val streamUrl = "$host/v1/tracks/$id/stream?app_name=$AUDIUS_APP_NAME"
                    add(
                        TapMindMusicTrack(
                            trackId = "aud_$id",
                            title = title,
                            artist = artist,
                            durationSec = duration,
                            artworkUrl = artwork,
                            streamUrl = streamUrl,
                            sourceProvider = DownloadedMusicEntity.PROVIDER_AUDIUS,
                            criteriaTags = criteriaTags
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    internal fun parseArchiveSearchJson(rawJson: String): List<ArchiveCandidate> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            val docs = JSONObject(rawJson)
                .optJSONObject("response")
                ?.optJSONArray("docs") ?: return emptyList()
            buildList {
                for (i in 0 until docs.length()) {
                    val obj = docs.optJSONObject(i) ?: continue
                    val identifier = obj.optString("identifier").trim()
                    val title = obj.optString("title").trim()
                    if (identifier.isBlank() || title.isBlank()) continue
                    val creatorRaw = obj.opt("creator")
                    val creator = if (creatorRaw is JSONArray) {
                        creatorRaw.optString(0).trim()
                    } else if (creatorRaw is String) {
                        creatorRaw.trim()
                    } else {
                        ""
                    }
                    val subjectRaw = obj.opt("subject")
                    val subject = if (subjectRaw is JSONArray) {
                        (0 until subjectRaw.length())
                            .joinToString(" ") { idx -> subjectRaw.optString(idx).trim() }
                            .trim()
                    } else if (subjectRaw is String) {
                        subjectRaw.trim()
                    } else {
                        ""
                    }
                    add(
                        ArchiveCandidate(
                            identifier = identifier,
                            title = title,
                            creator = creator,
                            subject = subject
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    internal fun pickPlayableArchiveFile(rawFilesMetaJson: String): ArchivePickedFile? {
        return pickPlayableArchiveFiles(rawFilesMetaJson, maxPerItem = 1).firstOrNull()
    }

    internal fun pickPlayableArchiveFiles(
        rawFilesMetaJson: String,
        maxPerItem: Int = 3,
        queryTokens: List<String> = emptyList(),
        rawQueryPhrase: String = ""
    ): List<ArchivePickedFile> {
        if (rawFilesMetaJson.isBlank() || maxPerItem <= 0) return emptyList()
        return runCatching {
            val arr = JSONObject(rawFilesMetaJson).optJSONArray("result") ?: return emptyList()
            val primaryMp3 = mutableListOf<ArchivePickedFile>()
            val lowBitrateMp3 = mutableListOf<ArchivePickedFile>()
            val fallbackAudio = mutableListOf<ArchivePickedFile>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name").trim()
                if (name.isBlank()) continue
                val lower = name.lowercase(Locale.ROOT)
                val dur = obj.optString("length").toDoubleOrNull()?.toInt()?.coerceAtLeast(0) ?: 0
                val metaTitle = obj.optString("title").trim()
                val item = ArchivePickedFile(
                    fileName = name,
                    durationSec = dur,
                    trackTitle = metaTitle
                )
                when {
                    lower.endsWith(".mp3") && !lower.contains("_64kb") -> primaryMp3.add(item)
                    lower.endsWith(".mp3") -> lowBitrateMp3.add(item)
                    lower.endsWith(".m4a") || lower.endsWith(".ogg") -> fallbackAudio.add(item)
                    else -> Unit
                }
            }
            val ordered = when {
                primaryMp3.isNotEmpty() -> primaryMp3
                lowBitrateMp3.isNotEmpty() -> lowBitrateMp3
                else -> fallbackAudio
            }
            val normPhrase = normalizeMusicQueryText(rawQueryPhrase)
            val normTokens = queryTokens.map { it.lowercase(Locale.ROOT) }.filter { it.isNotBlank() }
            val ranked = if (normTokens.isNotEmpty() || normPhrase.isNotBlank()) {
                ordered.sortedByDescending { picked ->
                    val label = normalizeMusicQueryText(
                        "${picked.trackTitle} ${formatArchiveTrackTitle(picked.fileName, "")}"
                    )
                    var s = 0
                    if (normPhrase.isNotBlank() && label.contains(normPhrase)) s += 120
                    s += normTokens.count { tok -> label.contains(tok) } * 30
                    if (picked.durationSec in 45..900) s += 5
                    s
                }
            } else {
                ordered
            }
            ranked.take(maxPerItem)
        }.getOrDefault(emptyList())
    }

    internal fun parseCustomMusicTracksJson(rawJson: String): List<TapMindMusicTrack> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            val root = JSONObject(rawJson)
            val arr = root.optJSONArray("tracks")
                ?: root.optJSONArray("data")
                ?: root.optJSONArray("results")
                ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val title = obj.optString("title").trim()
                    val streamUrl = obj.optString("streamUrl").ifBlank { obj.optString("url") }.trim()
                    if (title.isBlank() || !streamUrl.startsWith("http")) continue
                    val id = obj.optString("id").ifBlank { "cust_${streamUrl.hashCode()}" }
                    val artist = obj.optString("artist").trim().ifBlank { "Unknown Artist" }
                    val duration = obj.optInt("durationSec", obj.optInt("duration", 0)).coerceAtLeast(0)
                    val artwork = obj.optString("artworkUrl").ifBlank { obj.optString("artwork") }.trim()
                    val tags = obj.optString("genre").ifBlank { obj.optString("tags") }.trim()
                    add(
                        TapMindMusicTrack(
                            trackId = id,
                            title = title,
                            artist = artist,
                            durationSec = duration,
                            artworkUrl = artwork,
                            streamUrl = streamUrl,
                            sourceProvider = DownloadedMusicEntity.PROVIDER_CUSTOM,
                            criteriaTags = tags
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
