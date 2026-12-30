package com.example.ui

import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest

data class ExtractedChatImage(
    val url: String,
    val altText: String = "",
    val caption: String = "",
    val isMarkdownImage: Boolean = false,
    val isHtmlImageTag: Boolean = false,
    val isRenderableUrl: Boolean = true
)

private val MARKDOWN_IMAGE_REGEX = Regex("""!\[([^\]\n]*)]\(\s*(https?://[^)\s]+|data:image/[^)\s]+)\s*\)""", RegexOption.IGNORE_CASE)
private val MARKDOWN_LINK_REGEX = Regex("""\[([^\]\n]+)]\(\s*https?://[^)\s]+\s*\)""", RegexOption.IGNORE_CASE)
private val HTML_IMAGE_TAG_REGEX = Regex("""<\s*(?:Image|img)\b([^>]*)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val HTML_ATTR_REGEX = Regex("""\b(src|alt|caption)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>/]+))""", RegexOption.IGNORE_CASE)
private val STANDALONE_URL_REGEX = Regex("""https?://[^\s<>()\[\]"']+""", RegexOption.IGNORE_CASE)
private val DATA_IMAGE_URI_REGEX = Regex("""data:image/[a-zA-Z0-9+.\-]+;base64,[A-Za-z0-9+/=]+""", RegexOption.IGNORE_CASE)
private val IMAGE_EXT_REGEX = Regex("""\.(png|jpe?g|webp|gif|bmp|avif|svg)(?:$|[?#])""", RegexOption.IGNORE_CASE)
private val IMAGE_QUERY_HINT_REGEX = Regex("""[?&](format|fm|ext|output|type)=(png|jpe?g|webp|gif|bmp|avif)(?:&|$)""", RegexOption.IGNORE_CASE)

private val HIGHLIGHT_PALETTE = listOf(
    Color(0xFF38BDF8), // Sky Cyan
    Color(0xFF34D399), // Emerald Green
    Color(0xFFFBBF24), // Warm Amber
    Color(0xFFA78BFA), // Soft Lavender
    Color(0xFFFB7185), // Coral Rose
    Color(0xFF2DD4BF)  // Crisp Teal
)

private fun trimTrailingUrlPunctuation(rawUrl: String): String {
    var url = rawUrl.trim()
    while (url.isNotEmpty() && url.last() in charArrayOf('.', ',', ';', ':', '!', '?', ']', '}', '>', '"', '\'')) {
        url = url.dropLast(1)
    }
    return url
}

private fun isDirectRenderableImageRef(raw: String): Boolean {
    return raw.startsWith("http://", ignoreCase = true) ||
        raw.startsWith("https://", ignoreCase = true) ||
        raw.startsWith("data:image/", ignoreCase = true)
}

/**
 * Dynamically extracts image links and `<Image .../>` / `<img .../>` tags sent by any Base URL / AI model.
 * Never uses hardcoded domains.
 * Internal non-URL tags (e.g. `src="image_agent_tag_123"`) are kept with `isRenderableUrl = false`
 * so the UI can show a clean caption card instead of dumping raw XML/code text.
 */
fun extractImageUrlsFromText(text: String): List<ExtractedChatImage> {
    if (text.isBlank()) return emptyList()
    val results = mutableListOf<ExtractedChatImage>()
    val seenKeys = linkedSetOf<String>()

    // 1. Markdown images: ![alt](https://... or data:image/...)
    MARKDOWN_IMAGE_REGEX.findAll(text).forEach { match ->
        val alt = match.groupValues[1].trim()
        val url = trimTrailingUrlPunctuation(match.groupValues[2])
        if (isDirectRenderableImageRef(url) && seenKeys.add(url)) {
            results.add(
                ExtractedChatImage(
                    url = url,
                    altText = alt,
                    isMarkdownImage = true,
                    isRenderableUrl = true
                )
            )
        }
    }

    // 2. HTML/XML <Image alt="..." caption="..." src="..."/> or <img .../>
    HTML_IMAGE_TAG_REGEX.findAll(text).forEach { match ->
        val attrBlock = match.groupValues[1]
        var src = ""
        var alt = ""
        var caption = ""
        HTML_ATTR_REGEX.findAll(attrBlock).forEach { attrMatch ->
            val key = attrMatch.groupValues[1].lowercase()
            val value = attrMatch.groupValues[2].ifEmpty {
                attrMatch.groupValues[3].ifEmpty { attrMatch.groupValues[4] }
            }.trim()
            when (key) {
                "src" -> src = trimTrailingUrlPunctuation(value)
                "alt" -> alt = value
                "caption" -> caption = value
            }
        }
        val key = src.ifBlank { "${alt}|${caption}" }
        if (key.isNotBlank() && seenKeys.add(key)) {
            results.add(
                ExtractedChatImage(
                    url = src,
                    altText = alt,
                    caption = caption,
                    isHtmlImageTag = true,
                    isRenderableUrl = isDirectRenderableImageRef(src)
                )
            )
        }
    }

    // 3. Inline base64 data URIs
    DATA_IMAGE_URI_REGEX.findAll(text).forEach { match ->
        val uri = match.value.trim()
        if (seenKeys.add(uri)) {
            results.add(
                ExtractedChatImage(
                    url = uri,
                    isRenderableUrl = true
                )
            )
        }
    }

    // 4. Standalone http(s) image URLs
    STANDALONE_URL_REGEX.findAll(text).forEach { match ->
        val url = trimTrailingUrlPunctuation(match.value)
        val looksLikeImage = IMAGE_EXT_REGEX.containsMatchIn(url) ||
            IMAGE_QUERY_HINT_REGEX.containsMatchIn(url)
        if (looksLikeImage && seenKeys.add(url)) {
            results.add(
                ExtractedChatImage(
                    url = url,
                    isRenderableUrl = true
                )
            )
        }
    }

    return results
}

/**
 * Strips raw `![alt](url)`, `<Image .../>`, `<img .../>`, and inline base64 data URIs
 * from displayed chat text once extracted into dedicated cards.
 */
fun stripRenderedMarkdownImages(text: String): String {
    if (text.isBlank()) return text
    return text
        .replace(MARKDOWN_IMAGE_REGEX, "")
        .replace(HTML_IMAGE_TAG_REGEX, "")
        .replace(DATA_IMAGE_URI_REGEX, "")
        .replace(Regex("""\n{3,}"""), "\n\n")
        .trim()
}

/**
 * Cleans AI text strictly for natural TTS speech playback:
 * Removes code blocks, `<Image .../>`/HTML tags, markdown image/link syntax, URLs,
 * internal tag IDs (`image_agent_tag_*`), emojis/pictographs, stray markdown symbols,
 * and excessive commas/punctuation so TTS reads ONLY clean spoken words.
 */
fun sanitizeTextForCleanSpeech(raw: String): String {
    if (raw.isBlank()) return ""
    var text = raw
        // Code blocks & inline code
        .replace(Regex("""```[\s\S]*?```"""), " ")
        .replace(Regex("""`[^`]*`"""), " ")
        // Markdown images removed entirely; markdown links keep only human label
        .replace(MARKDOWN_IMAGE_REGEX, " ")
        .replace(MARKDOWN_LINK_REGEX, "$1")
        // ALL XML/HTML tags (including multi-line <Image alt="..." src="..."/>)
        .replace(HTML_IMAGE_TAG_REGEX, " ")
        .replace(Regex("""<[^>]+>"""), " ")
        // Bracketed command tags like [[SAVE_PLAN_CARD]]
        .replace(Regex("""\[\[[^\]]*]]"""), " ")
        // Data URIs & URLs (http/https/www/bare path URLs)
        .replace(DATA_IMAGE_URI_REGEX, " ")
        .replace(Regex("""https?://\S+""", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("""\bwww\.\S+""", RegexOption.IGNORE_CASE), " ")
        // Internal tag tokens like image_agent_tag_7200925669203039055
        .replace(Regex("""\b[a-z]+(?:_[a-z0-9]+){2,}\b""", RegexOption.IGNORE_CASE), " ")
        // Emojis, pictographs, variation selectors, ZWJ, decorative symbols
        .replace(Regex("""[\p{So}\p{Cs}\p{Cf}]"""), " ")
        .replace(Regex("""[\u2600-\u27BF\uFE00-\uFE0F\u200D]"""), " ")
        // Markdown & stray code punctuation
        .replace(Regex("""[*_~#{}()\[\]|\\/"'=+@^<>]+"""), " ")
        // Clean bullet markers & dashes
        .replace(Regex("""[•▪▸►◆◇●○■□→←↑↓⚡🔥✨✅❌⚠️🎙️🧠📋]+"""), " ")
        .replace(Regex("""\s*-\s*"""), " ")
        // Collapse repeated commas/punctuation and strip orphan commas
        .replace(Regex(""",\s*,+"""), ",")
        .replace(Regex("""\s+,"""), ",")
        .replace(Regex("""^[\s,.:;!?]+"""), "")
        .replace(Regex("""\s+"""), " ")
        .replace(Regex("""[,;:]+$"""), "")
        .trim()
    return text
}

/**
 * Strips raw markdown symbols (`**`, `###`, `` ` ``) and highlights key/main words in AI replies
 * using distinct vibrant colors rotating across the message for effortless readability.
 */
fun buildHighlightedReplyAnnotatedString(rawText: String): AnnotatedString {
    if (rawText.isBlank()) return AnnotatedString("")
    var colorIdx = 0
    fun nextColor(): Color = HIGHLIGHT_PALETTE[(colorIdx++) % HIGHLIGHT_PALETTE.size]

    val normalizedLines = rawText.lines().map { line ->
        val trimmed = line.trimStart()
        val isHeading = trimmed.startsWith("#")
        val cleaned = trimmed.replaceFirst(Regex("""^#{1,6}\s*"""), "")
        isHeading to cleaned
    }

    val tokenRegex = Regex("""(\*\*[^*\n]+\*\*|"[^"\n]{2,48}"|`[^`\n]+`|\b\d{1,2}:\d{2}(?:\s?(?:AM|PM))?\b|\b₹\s?\d[\d,.]*\b|\b\d+(?:\.\d+)?%\b|\b\d{2,}\b|\b[A-Z][A-Za-z0-9]{2,}\b)""")

    return buildAnnotatedString {
        normalizedLines.forEachIndexed { lineIdx, (isHeading, lineText) ->
            if (lineIdx > 0) append("\n")
            if (isHeading && lineText.isNotBlank()) {
                val cleanHeading = lineText.replace("**", "").replace("`", "")
                val start = length
                append(cleanHeading)
                addStyle(
                    SpanStyle(
                        color = nextColor(),
                        fontWeight = FontWeight.Bold
                    ),
                    start,
                    length
                )
            } else {
                var cursor = 0
                tokenRegex.findAll(lineText).forEach { match ->
                    if (match.range.first > cursor) {
                        append(lineText.substring(cursor, match.range.first))
                    }
                    val token = match.value
                    val isBold = token.startsWith("**") && token.endsWith("**")
                    val isCode = token.startsWith("`") && token.endsWith("`")
                    val cleanToken = when {
                        isBold -> token.removePrefix("**").removeSuffix("**")
                        isCode -> token.removePrefix("`").removeSuffix("`")
                        else -> token
                    }
                    // Highlight every main token with rotating colors (keep sentence-start filler plain unless bold/quoted/number)
                    val isPlainSentenceStart = match.range.first == 0 && !isBold && !isCode && !token.startsWith("\"") &&
                        token.first().isUpperCase() && token.drop(1).all { it.isLowerCase() }
                    if (isPlainSentenceStart) {
                        append(cleanToken)
                    } else {
                        val start = length
                        append(cleanToken)
                        val color = nextColor()
                        addStyle(
                            SpanStyle(
                                color = color,
                                fontWeight = if (isBold || isCode || token.startsWith("\"")) FontWeight.Bold else FontWeight.SemiBold,
                                background = if (isBold || isCode) color.copy(alpha = 0.14f) else Color.Transparent
                            ),
                            start,
                            length
                        )
                    }
                    cursor = match.range.last + 1
                }
                if (cursor < lineText.length) {
                    append(lineText.substring(cursor))
                }
            }
        }
    }
}

private fun decodeDataImageBytes(dataUri: String): ByteArray? {
    val commaIdx = dataUri.indexOf(',')
    if (commaIdx <= 0 || commaIdx >= dataUri.lastIndex) return null
    val base64Part = dataUri.substring(commaIdx + 1)
    return runCatching { Base64.decode(base64Part, Base64.DEFAULT) }.getOrNull()
}

@Composable
fun ChatMessageImageCards(
    images: List<ExtractedChatImage>,
    modifier: Modifier = Modifier
) {
    if (images.isEmpty()) return
    val context = LocalContext.current
    var previewImage by remember { mutableStateOf<ExtractedChatImage?>(null) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        images.forEachIndexed { idx, image ->
            if (!image.isRenderableUrl) {
                // Server sent an internal tag (e.g. image_agent_tag_...) rather than a real HTTP/base64 image URL.
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("chat_image_placeholder_card_$idx")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Image,
                            contentDescription = "Image tag received",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = image.caption.ifBlank { image.altText.ifBlank { "Photo Attached" } },
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = image.altText.ifBlank { "Server ne direct photo URL ke bajay internal image tag bheja." },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else {
                var loadFailed by remember(image.url) { mutableStateOf(false) }
                if (!loadFailed) {
                    val dataModel: Any = remember(image.url) {
                        if (image.url.startsWith("data:image/", ignoreCase = true)) {
                            decodeDataImageBytes(image.url) ?: image.url
                        } else {
                            image.url
                        }
                    }
                    val request = remember(dataModel, context) {
                        ImageRequest.Builder(context)
                            .data(dataModel)
                            .crossfade(true)
                            .build()
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { previewImage = image }
                            .testTag("chat_image_card_$idx")
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            SubcomposeAsyncImage(
                                model = request,
                                contentDescription = image.caption.ifBlank { image.altText.ifBlank { "Shared image" } },
                                contentScale = ContentScale.FillWidth,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 110.dp, max = 380.dp),
                                loading = {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 140.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(26.dp),
                                            strokeWidth = 2.5.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                },
                                error = {
                                    if (image.isMarkdownImage || image.isHtmlImageTag) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(12.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.BrokenImage,
                                                contentDescription = "Image load failed",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(20.dp)
                                            )
                                            Text(
                                                text = image.caption.ifBlank { image.altText.ifBlank { "Image load nahi ho payi" } },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    } else {
                                        // Hide silently if a standalone URL is not actually an image
                                        loadFailed = true
                                    }
                                }
                            )
                            val label = image.caption.ifBlank { image.altText }
                            if (label.isNotBlank()) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val selected = previewImage
    if (selected != null && selected.isRenderableUrl) {
        val dataModel: Any = remember(selected.url) {
            if (selected.url.startsWith("data:image/", ignoreCase = true)) {
                decodeDataImageBytes(selected.url) ?: selected.url
            } else {
                selected.url
            }
        }
        Dialog(
            onDismissRequest = { previewImage = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f))
                    .clickable { previewImage = null }
            ) {
                SubcomposeAsyncImage(
                    model = remember(dataModel, context) {
                        ImageRequest.Builder(context)
                            .data(dataModel)
                            .crossfade(true)
                            .build()
                    },
                    contentDescription = selected.caption.ifBlank { selected.altText.ifBlank { "Full image preview" } },
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 8.dp, vertical = 64.dp),
                    loading = {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = Color.White)
                        }
                    }
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 12.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (selected.url.startsWith("http", ignoreCase = true)) {
                        IconButton(
                            onClick = {
                                runCatching {
                                    val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(selected.url)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(viewIntent)
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                                .testTag("chat_image_open_browser_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.OpenInBrowser,
                                contentDescription = "Open image link",
                                tint = Color.White,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    } else {
                        Box(modifier = Modifier.size(48.dp))
                    }
                    IconButton(
                        onClick = { previewImage = null },
                        modifier = Modifier
                            .size(48.dp)
                            .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                            .testTag("chat_image_close_preview_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close preview",
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        }
    }
}
