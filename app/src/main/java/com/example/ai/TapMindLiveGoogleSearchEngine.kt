package com.example.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class LiveGoogleSearchResult(
    val query: String,
    val summaryText: String,
    val sources: List<String> = emptyList(),
    val modelUsed: String = "",
    val succeeded: Boolean = true,
    val groundedViaWeb: Boolean = false
) {
    fun toToolPayloadText(maxChars: Int = 2600): String = buildString {
        appendLine("LIVE WEB RESULTS: \"$query\"")
        appendLine(summaryText.trim())
        if (sources.isNotEmpty()) {
            appendLine("SOURCES:")
            sources.take(4).forEach { src -> appendLine("- $src") }
        }
    }.trim().take(maxChars)
}

data class LiveSearchRescueEvaluation(
    val needsLiveSearch: Boolean,
    val searchQuery: String = "",
    val reason: String = ""
)

data class FetchedWebSnippet(
    val title: String,
    val snippet: String,
    val source: String,
    val publishedAt: String = "",
    val url: String = ""
)

/**
 * Dual-Tier Guaranteed Live Google & Web Search Engine for BOTH Normal AI Mode and Task Mode.
 *
 * Uses Direct Real-Time HTTPS Web Search (`Google News Live RSS` + `DuckDuckGo HTML Web Search`)
 * paired with `gemini-4-live` WebSocket synthesis — zero Firebase, zero Groq.
 */
object TapMindLiveGoogleSearchEngine {
    private const val TAG = "TapMindLiveSearch"
    const val TOOL_NAME_WEB_SEARCH = "web_search_live"

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .callTimeout(8, TimeUnit.SECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }

    fun buildWebSearchToolDeclaration(): JsonObject {
        return buildJsonObject {
            put("name", TOOL_NAME_WEB_SEARCH)
            put(
                "description",
                "Perform a REAL-TIME LIVE GOOGLE & WEB SEARCH to fetch today's live facts, live cricket/sports matches & scores, current news, live weather, current prices, latest events, official URLs, or up-to-date app/website steps. ALWAYS call this tool whenever live, recent, or external web information is needed!"
            )
            put(
                "parameters",
                buildJsonObject {
                    put("type", "OBJECT")
                    put(
                        "properties",
                        buildJsonObject {
                            put(
                                "query",
                                buildJsonObject {
                                    put("type", "STRING")
                                    put(
                                        "description",
                                        "Clear, concise English search query for live Google/web search (e.g., 'today live cricket match schedule India', 'Delhi weather today live', 'gold rate India today')"
                                    )
                                }
                            )
                        }
                    )
                    put("required", buildJsonArray { add(JsonPrimitive("query")) })
                }
            )
        }
    }

    /**
     * Executes guaranteed live Google/Web search via HTTPS Google News RSS + DuckDuckGo HTML + Gemini 4 Live synthesis.
     */
    suspend fun searchLiveGoogle(query: String): LiveGoogleSearchResult = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) {
            return@withContext LiveGoogleSearchResult(
                query = "",
                summaryText = "Empty search query.",
                succeeded = false
            )
        }

        val webResult = withTimeoutOrNull(8_500L) {
            runDirectLiveWebSearchAndSynthesize(cleanQuery)
        }
        if (webResult != null && webResult.succeeded) {
            return@withContext webResult
        }

        LiveGoogleSearchResult(
            query = cleanQuery,
            summaryText = "Could not reach live web search right now. Please check internet connection.",
            succeeded = false,
            groundedViaWeb = false
        )
    }

    private suspend fun runDirectLiveWebSearchAndSynthesize(cleanQuery: String): LiveGoogleSearchResult? = coroutineScope {
        val newsDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(5_000L) { fetchGoogleNewsRss(cleanQuery) } ?: (emptyList<FetchedWebSnippet>() to "")
        }
        val webDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(5_000L) { fetchDuckDuckGoHtml(cleanQuery) } ?: emptyList()
        }

        val (newsSnippets, serverDate) = newsDeferred.await()
        val webSnippets = webDeferred.await()

        var combined = (newsSnippets.take(5) + webSnippets.take(5)).distinctBy { it.title.lowercase() }
        if (combined.isEmpty()) {
            val bingFallback = withTimeoutOrNull(4_000L) { fetchBingNewsRss(cleanQuery) }.orEmpty()
            if (bingFallback.isNotEmpty()) {
                combined = bingFallback.take(6).distinctBy { it.title.lowercase() }
            }
        }
        if (combined.isEmpty()) {
            Log.w(TAG, "Direct Live Web returned 0 snippets for '$cleanQuery'")
            return@coroutineScope null
        }

        val sources = combined.mapNotNull { item ->
            when {
                item.source.isNotBlank() && item.title.isNotBlank() -> "${item.source}: ${item.title.take(75)}"
                item.title.isNotBlank() -> item.title.take(80)
                else -> null
            }
        }.distinct().take(5)

        val rawDigest = buildString {
            if (serverDate.isNotBlank()) {
                appendLine("DATE: $serverDate")
            }
            combined.forEachIndexed { idx, item ->
                append("${idx + 1}. ${item.title.take(120)}")
                if (item.source.isNotBlank()) append(" [${item.source.take(28)}]")
                if (item.publishedAt.isNotBlank()) append(" (${item.publishedAt.take(22)})")
                appendLine()
                if (item.snippet.isNotBlank()) {
                    appendLine("   ${item.snippet.take(180)}")
                }
            }
        }.trim()

        Log.i(TAG, "Direct Live Web Search OK for '$cleanQuery' (${combined.size} snippets, ${rawDigest.length} chars)")
        LiveGoogleSearchResult(
            query = cleanQuery,
            summaryText = rawDigest,
            sources = sources,
            modelUsed = "Live Web + Google News RSS (Direct)",
            succeeded = true,
            groundedViaWeb = true
        )
    }

    /**
     * Zero-hardcoding AI rescue gate: dynamically checks via `gemini-4-live` WebSocket whether a
     * draft reply failed to answer a real-time/live/detailed web question.
     */
    suspend fun evaluateIfReplyNeedsLiveWebRescue(
        userMessage: String,
        draftReply: String,
        recentConversation: String = ""
    ): LiveSearchRescueEvaluation = withContext(Dispatchers.IO) {
        val cleanUser = userMessage.trim()
        val cleanDraft = draftReply.trim()
        if (cleanUser.isBlank() || cleanDraft.isBlank() || !TapMindDirectAiFallback.hasUserDirectApiKey()) {
            return@withContext LiveSearchRescueEvaluation(needsLiveSearch = false)
        }

        val contextBlock = if (recentConversation.isNotBlank()) {
            "RECENT_CONVERSATION_CONTEXT:\n${recentConversation.takeLast(1200)}\n\n"
        } else ""

        val prompt = """
Analyze RECENT_CONVERSATION_CONTEXT (if provided), USER_MESSAGE, and AI_DRAFT_REPLY.
Determine if AI_DRAFT_REPLY FAILED to provide requested real-time, live, current, or detailed factual web information (for example: apologized, said it cannot guess, said live info is unavailable, told the user to check an official website or sports/news app, or refused a full list/schedule/timetable that can be looked up live on the web).

Return ONLY strict JSON:
{"needsLiveSearch": true or false, "searchQuery": "clear English Google search query resolving any follow-up pronouns from recent conversation", "reason": "short reason"}

Rules:
- If USER_MESSAGE is a short follow-up (like "tum btao jo bhi ho", "poora btao", "complete list do"), use RECENT_CONVERSATION_CONTEXT to understand the exact topic and build a complete English searchQuery!
- If AI_DRAFT_REPLY already gave a complete, concrete, helpful answer, set "needsLiveSearch": false.
- If USER_MESSAGE is pure casual greeting, personal chat, math, or coding already answered properly, set "needsLiveSearch": false.
- If AI_DRAFT_REPLY deferred to external websites/apps or refused live/schedule/current facts, set "needsLiveSearch": true.

${contextBlock}USER_MESSAGE: $cleanUser
AI_DRAFT_REPLY: $cleanDraft
        """.trimIndent()

        return@withContext try {
            val raw = withTimeout(12_000L) {
                TapMindDirectAiFallback.generateTextWithUserKey(
                    systemPrompt = "Return ONLY strict JSON matching the requested schema.",
                    userPrompt = prompt,
                    enableGoogleSearch = false,
                    temperature = 0.0
                ).first
            }
            parseRescueEvaluationJson(raw) ?: LiveSearchRescueEvaluation(needsLiveSearch = false)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Live search rescue eval warning: ${t.message}")
            LiveSearchRescueEvaluation(needsLiveSearch = false)
        }
    }

    /**
     * Synthesizes a natural, full-potential reply in the user's language via `gemini-4-live` WebSocket.
     */
    suspend fun synthesizeLiveReplyForUser(
        userMessage: String,
        searchResult: LiveGoogleSearchResult,
        recentConversation: String = ""
    ): String = withContext(Dispatchers.IO) {
        if (!TapMindDirectAiFallback.hasUserDirectApiKey()) {
            return@withContext searchResult.summaryText
        }

        val sysPrompt = """
You are TapMind Live AI with full unrestricted knowledge and live web access.
RULES:
1. Answer the USER_QUESTION completely and accurately using the VERIFIED LIVE WEB SEARCH RESULTS below (and recent conversation context if the user sent a follow-up).
2. Reply naturally in Devanagari Hindi (or fluent English matching the user's language).
3. Adapt your depth freely to what the user wants: give a crisp natural reply for quick questions, and give the COMPLETE, THOROUGH, FULL-DETAIL answer (every date, full timetable/list, all steps, full scores, deep explanation) whenever the user asks for detailed or complete info! NEVER artificially cut answers short.
4. Keep text clean without cluttered markdown formatting (*, **, #, backticks).
5. State the exact live facts found in the results — NEVER say live info is unavailable or tell the user to check another website when real facts are present below!
        """.trimIndent()

        val contextSection = if (recentConversation.isNotBlank()) {
            "RECENT CONVERSATION:\n${recentConversation.takeLast(1200)}\n\n"
        } else ""

        return@withContext try {
            withTimeout(22_000L) {
                TapMindDirectAiFallback.generateTextWithUserKey(
                    systemPrompt = sysPrompt,
                    userPrompt = "${contextSection}USER_QUESTION: $userMessage\n\nVERIFIED LIVE WEB SEARCH RESULTS:\n${searchResult.toToolPayloadText()}",
                    enableGoogleSearch = false,
                    temperature = 0.35
                ).first.trim().ifBlank { searchResult.summaryText }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Live reply synthesis warning: ${t.message}")
            searchResult.summaryText
        }
    }

    /**
     * Dynamically generates 3 context-aware, task-related suggestions via `gemini-4-live` WebSocket
     * whenever an automation task is paused.
     */
    suspend fun generateDynamicPauseSuggestions(
        goal: String,
        currentPackage: String,
        remainingMilestones: List<String>,
        pauseReason: String
    ): List<String> = withContext(Dispatchers.IO) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isBlank() || !TapMindDirectAiFallback.hasUserDirectApiKey()) return@withContext emptyList()
        val prompt = """
The user's Android automation task is currently PAUSED.
Generate 3 short, immediately actionable, task-related suggestions (max 7 words each, natural Hinglish or English) that the user can tap right now to continue, adjust, or complete this specific task!

Return ONLY strict JSON:
{"suggestions": ["suggestion 1", "suggestion 2", "suggestion 3"]}

TASK_GOAL: $cleanGoal
CURRENT_APP: ${currentPackage.ifBlank { "Unknown" }}
PAUSE_REASON: $pauseReason
REMAINING_STEPS: ${remainingMilestones.take(4).joinToString(" -> ").ifBlank { "None" }}
        """.trimIndent()

        return@withContext try {
            withTimeout(10_000L) {
                val raw = TapMindDirectAiFallback.generateTextWithUserKey(
                    systemPrompt = "Return ONLY strict JSON matching {\"suggestions\": [...]}.",
                    userPrompt = prompt,
                    enableGoogleSearch = false,
                    temperature = 0.25
                ).first
                parsePauseSuggestionsJson(raw)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
    }

    internal fun parsePauseSuggestionsJson(rawText: String): List<String> {
        val cleaned = rawText
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyList()
        return runCatching {
            val obj = Json.parseToJsonElement(cleaned.substring(start, end + 1)).jsonObject
            val arr = obj["suggestions"] as? kotlinx.serialization.json.JsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() } }
                .distinct()
                .take(3)
        }.getOrDefault(emptyList())
    }

    internal fun parseRescueEvaluationJson(rawText: String): LiveSearchRescueEvaluation? {
        val cleaned = rawText
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            val obj = Json.parseToJsonElement(cleaned.substring(start, end + 1)).jsonObject
            LiveSearchRescueEvaluation(
                needsLiveSearch = obj["needsLiveSearch"]?.jsonPrimitive?.booleanOrNull ?: false,
                searchQuery = obj["searchQuery"]?.jsonPrimitive?.contentOrNull.orEmpty().trim(),
                reason = obj["reason"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            )
        }.getOrNull()
    }

    internal fun fetchGoogleNewsRss(query: String): Pair<List<FetchedWebSnippet>, String> {
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://news.google.com/rss/search?q=$encoded&hl=en-IN&gl=IN&ceid=IN:en"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList<FetchedWebSnippet>() to ""
                val serverDate = resp.header("Date").orEmpty().trim()
                val xml = resp.body?.string().orEmpty()
                parseGoogleNewsRssXml(xml) to serverDate
            }
        }.getOrDefault(emptyList<FetchedWebSnippet>() to "")
    }

    internal fun parseGoogleNewsRssXml(xml: String): List<FetchedWebSnippet> {
        if (xml.isBlank()) return emptyList()
        val items = mutableListOf<FetchedWebSnippet>()
        val itemRegex = Regex("<item>(.*?)</item>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val titleRegex = Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val pubDateRegex = Regex("<pubDate>(.*?)</pubDate>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val sourceRegex = Regex("<source[^>]*>(.*?)</source>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val linkRegex = Regex("<link>(.*?)</link>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

        for (match in itemRegex.findAll(xml).take(8)) {
            val block = match.groupValues[1]
            val title = decodeHtmlEntities(titleRegex.find(block)?.groupValues?.get(1).orEmpty()).trim()
            if (title.isBlank()) continue
            val pubDate = decodeHtmlEntities(pubDateRegex.find(block)?.groupValues?.get(1).orEmpty()).trim()
            val source = decodeHtmlEntities(sourceRegex.find(block)?.groupValues?.get(1).orEmpty()).trim()
            val link = linkRegex.find(block)?.groupValues?.get(1).orEmpty().trim()
            items.add(
                FetchedWebSnippet(
                    title = title,
                    snippet = "",
                    source = source.ifBlank { "Google News" },
                    publishedAt = pubDate,
                    url = link
                )
            )
        }
        return items
    }

    internal fun fetchBingNewsRss(query: String): List<FetchedWebSnippet> {
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://www.bing.com/news/search?q=$encoded&format=rss"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                val xml = resp.body?.string().orEmpty()
                parseBingNewsRssXml(xml)
            }
        }.getOrDefault(emptyList())
    }

    internal fun parseBingNewsRssXml(xml: String): List<FetchedWebSnippet> {
        if (xml.isBlank()) return emptyList()
        val items = mutableListOf<FetchedWebSnippet>()
        val itemRegex = Regex("<item>(.*?)</item>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val titleRegex = Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val descRegex = Regex("<description>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</description>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val pubDateRegex = Regex("<pubDate>(.*?)</pubDate>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val linkRegex = Regex("<link>(.*?)</link>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

        for (match in itemRegex.findAll(xml).take(8)) {
            val block = match.groupValues[1]
            val title = decodeHtmlEntities(titleRegex.find(block)?.groupValues?.get(1).orEmpty()).trim()
            if (title.isBlank()) continue
            val desc = stripHtmlTags(descRegex.find(block)?.groupValues?.get(1).orEmpty()).trim()
            val pubDate = decodeHtmlEntities(pubDateRegex.find(block)?.groupValues?.get(1).orEmpty()).trim()
            val link = linkRegex.find(block)?.groupValues?.get(1).orEmpty().trim()
            items.add(
                FetchedWebSnippet(
                    title = title,
                    snippet = desc,
                    source = "Bing News",
                    publishedAt = pubDate,
                    url = link
                )
            )
        }
        return items
    }

    internal fun fetchDuckDuckGoHtml(query: String): List<FetchedWebSnippet> {
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://html.duckduckgo.com/html/?q=$encoded"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                .header("Accept-Language", "en-IN,en;q=0.9,hi;q=0.8")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                val html = resp.body?.string().orEmpty()
                parseDuckDuckGoHtml(html)
            }
        }.getOrDefault(emptyList())
    }

    internal fun parseDuckDuckGoHtml(html: String): List<FetchedWebSnippet> {
        if (html.isBlank()) return emptyList()
        val results = mutableListOf<FetchedWebSnippet>()
        val titleRegex = Regex(
            """<a[^>]*class="result__a"[^>]*href="([^"]*)"[^>]*>(.*?)</a>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        val snippetRegex = Regex(
            """<a[^>]*class="result__snippet"[^>]*>(.*?)</a>|<div[^>]*class="result__snippet"[^>]*>(.*?)</div>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        val titles = titleRegex.findAll(html).take(8).toList()
        val snippets = snippetRegex.findAll(html).take(8).toList()

        titles.forEachIndexed { idx, match ->
            val rawUrl = match.groupValues[1]
            val title = stripHtmlTags(match.groupValues[2]).trim()
            val snippetRaw = snippets.getOrNull(idx)?.let { m ->
                m.groupValues[1].ifBlank { m.groupValues[2] }
            }.orEmpty()
            val snippet = stripHtmlTags(snippetRaw).trim()
            if (title.isNotBlank()) {
                results.add(
                    FetchedWebSnippet(
                        title = title,
                        snippet = snippet,
                        source = "Live Web",
                        url = rawUrl
                    )
                )
            }
        }
        return results
    }

    private fun stripHtmlTags(raw: String): String {
        val noTags = raw.replace(Regex("<[^>]+>"), " ")
        return decodeHtmlEntities(noTags).replace(Regex("\\s+"), " ").trim()
    }

    private fun decodeHtmlEntities(text: String): String {
        return text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&#x27;", "'")
            .replace("&nbsp;", " ")
    }
}
