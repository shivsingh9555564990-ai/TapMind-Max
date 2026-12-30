package com.example.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URLEncoder

data class VirtualBrowserUiState(
    val isActive: Boolean = false,
    val isLoading: Boolean = false,
    val currentUrl: String = "",
    val pageTitle: String = "",
    val progressPct: Int = 0,
    val lastActionSummary: String = "",
    val statusWarning: String = "",
    val historyCanGoBack: Boolean = false,
    val stepCount: Int = 0,
    val liveViewVisible: Boolean = false
)

data class VirtualBrowserStepResult(
    val success: Boolean,
    val url: String,
    val title: String,
    val warning: String,
    val summaryJson: String
)

/**
 * Hardened Selective Background Virtual Browser (`WebView`) for Task Mode.
 *
 * Security & network rules:
 * - Runs on user's own device SIM/Wi-Fi IP with clean mobile Chrome User-Agent (no `; wv` tag).
 * - Strictly HTTP/HTTPS only (`allowFileAccess = false`, `allowContentAccess = false`).
 * - Can run silently headless in the background OR be attached live to the "Watch Live" sheet
 *   without losing DOM/cookie/scroll state.
 */
class TapMindVirtualBrowserManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _uiState = MutableStateFlow(VirtualBrowserUiState())
    val uiState: StateFlow<VirtualBrowserUiState> = _uiState.asStateFlow()

    private var webView: WebView? = null
    private var attachedContainer: FrameLayout? = null
    private var activeLoadWaiter: CompletableDeferred<Boolean>? = null

    fun setLiveViewerOpen(open: Boolean) {
        _uiState.update { it.copy(liveViewVisible = open) }
    }

    suspend fun openUrl(rawUrl: String, waitUntilLoadedMs: Long = 12_000L): VirtualBrowserStepResult =
        withContext(Dispatchers.Main) {
            val targetUrl = normalizeRequestedUrl(rawUrl)
                ?: return@withContext VirtualBrowserStepResult(
                    success = false,
                    url = "",
                    title = "",
                    warning = "INVALID_URL",
                    summaryJson = JSONObject()
                        .put("status", "error")
                        .put("message", "Invalid or unsupported URL scheme (only http/https allowed).")
                        .toString()
                )

            val wv = ensureWebViewOnMain()
            val waiter = CompletableDeferred<Boolean>()
            activeLoadWaiter?.complete(false)
            activeLoadWaiter = waiter

            _uiState.update {
                it.copy(
                    isActive = true,
                    isLoading = true,
                    currentUrl = targetUrl,
                    progressPct = 10,
                    statusWarning = "",
                    lastActionSummary = "Opening $targetUrl...",
                    stepCount = it.stepCount + 1
                )
            }
            wv.loadUrl(targetUrl)

            withTimeoutOrNull(waitUntilLoadedMs.coerceIn(3_000L, 25_000L)) {
                waiter.await()
            }
            // Give JS/SPAs brief settle time
            delay(500L)
            inspectDomSnapshotOnMain(wv, actionNote = "Opened $targetUrl")
        }

    suspend fun inspectDomSnapshot(): VirtualBrowserStepResult = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext VirtualBrowserStepResult(
            success = false,
            url = "",
            title = "",
            warning = "NOT_OPEN",
            summaryJson = JSONObject()
                .put("status", "error")
                .put("message", "Virtual Browser abhi open nahi hai. Pehle virtual_browser_open(url) call karein.")
                .toString()
        )
        inspectDomSnapshotOnMain(wv, actionNote = "Inspected DOM")
    }

    suspend fun performAction(
        action: String,
        elementIndex: Int? = null,
        cssSelector: String? = null,
        text: String? = null,
        pressEnter: Boolean = false,
        direction: String = "DOWN",
        scrollPixels: Int = 700
    ): VirtualBrowserStepResult = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext VirtualBrowserStepResult(
            success = false,
            url = "",
            title = "",
            warning = "NOT_OPEN",
            summaryJson = JSONObject()
                .put("status", "error")
                .put("message", "Virtual Browser active nahi hai. Pehle virtual_browser_open(url) call karein.")
                .toString()
        )

        val act = action.trim().lowercase()
        val waiter = CompletableDeferred<Boolean>()
        var navTriggered = false
        var actionSummary = "Action: $act"

        when (act) {
            "back" -> {
                if (wv.canGoBack()) {
                    activeLoadWaiter = waiter
                    navTriggered = true
                    wv.goBack()
                    actionSummary = "Navigated back"
                } else {
                    actionSummary = "Cannot go back (already at start)"
                }
            }
            "forward" -> {
                if (wv.canGoForward()) {
                    activeLoadWaiter = waiter
                    navTriggered = true
                    wv.goForward()
                    actionSummary = "Navigated forward"
                } else {
                    actionSummary = "Cannot go forward"
                }
            }
            "reload", "refresh" -> {
                activeLoadWaiter = waiter
                navTriggered = true
                wv.reload()
                actionSummary = "Reloaded page"
            }
            "wait" -> {
                val waitMs = scrollPixels.coerceIn(500, 8_000).toLong()
                delay(waitMs)
                actionSummary = "Waited ${waitMs}ms"
            }
            "scroll" -> {
                val dir = direction.trim().uppercase()
                val px = scrollPixels.coerceIn(150, 4000)
                val script = when (dir) {
                    "UP" -> "window.scrollBy({top: -$px, behavior: 'instant'}); 'SCROLLED_UP';"
                    "TOP" -> "window.scrollTo({top: 0, behavior: 'instant'}); 'SCROLLED_TOP';"
                    "BOTTOM" -> "window.scrollTo({top: document.body.scrollHeight, behavior: 'instant'}); 'SCROLLED_BOTTOM';"
                    else -> "window.scrollBy({top: $px, behavior: 'instant'}); 'SCROLLED_DOWN';"
                }
                evalJsSuspend(wv, script)
                actionSummary = "Scrolled $dir (${px}px)"
                delay(350L)
            }
            "click" -> {
                val idxVal = elementIndex ?: -1
                val escapedSel = JSONObject.quote(cssSelector.orEmpty())
                val script = """
                    (function() {
                        var el = null;
                        if ($idxVal >= 0) el = document.querySelector('[data-tm-idx="$idxVal"]');
                        if (!el && $escapedSel) el = document.querySelector($escapedSel);
                        if (!el) return JSON.stringify({ok:false, msg:'Element not found'});
                        el.scrollIntoView({block:'center', inline:'center'});
                        el.focus();
                        el.click();
                        return JSON.stringify({ok:true, tag:el.tagName, label:(el.innerText||el.value||el.getAttribute('aria-label')||'').trim().slice(0,80)});
                    })();
                """.trimIndent()
                activeLoadWaiter = waiter
                val res = evalJsSuspend(wv, script)
                navTriggered = true
                actionSummary = "Clicked element: $res"
            }
            "type", "input", "fill" -> {
                val idxVal = elementIndex ?: -1
                val escapedSel = JSONObject.quote(cssSelector.orEmpty())
                val escapedText = JSONObject.quote(text.orEmpty())
                val enterFlag = if (pressEnter) "true" else "false"
                val script = """
                    (function() {
                        var el = null;
                        if ($idxVal >= 0) el = document.querySelector('[data-tm-idx="$idxVal"]');
                        if (!el && $escapedSel) el = document.querySelector($escapedSel);
                        if (!el) return JSON.stringify({ok:false, msg:'Input element not found'});
                        el.scrollIntoView({block:'center'});
                        el.focus();
                        var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                        var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                        if (setter && setter.set) {
                            setter.set.call(el, $escapedText);
                        } else {
                            el.value = $escapedText;
                        }
                        el.dispatchEvent(new Event('input', {bubbles:true}));
                        el.dispatchEvent(new Event('change', {bubbles:true}));
                        if ($enterFlag) {
                            el.dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
                            el.dispatchEvent(new KeyboardEvent('keypress', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
                            el.dispatchEvent(new KeyboardEvent('keyup', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
                            if (el.form && typeof el.form.submit === 'function') {
                                el.form.requestSubmit ? el.form.requestSubmit() : el.form.submit();
                            }
                        }
                        return JSON.stringify({ok:true, tag:el.tagName});
                    })();
                """.trimIndent()
                activeLoadWaiter = waiter
                val res = evalJsSuspend(wv, script)
                navTriggered = pressEnter
                actionSummary = "Typed text (${text.orEmpty().take(32)}): $res"
            }
            else -> {
                return@withContext VirtualBrowserStepResult(
                    success = false,
                    url = wv.url.orEmpty(),
                    title = wv.title.orEmpty(),
                    warning = "",
                    summaryJson = JSONObject()
                        .put("status", "error")
                        .put("message", "Unknown virtual_browser_action: $action")
                        .toString()
                )
            }
        }

        if (navTriggered) {
            withTimeoutOrNull(4_500L) {
                waiter.await()
            }
            delay(500L)
        }
        _uiState.update { it.copy(stepCount = it.stepCount + 1, lastActionSummary = actionSummary) }
        inspectDomSnapshotOnMain(wv, actionNote = actionSummary)
    }

    suspend fun captureScreenshotBitmap(maxWidthPx: Int = 720): Pair<Bitmap?, String> =
        withContext(Dispatchers.Main) {
            val wv = webView ?: return@withContext (null to "Virtual Browser active nahi hai.")
            val targetW = if (wv.width > 0) wv.width else 1080
            val targetH = if (wv.height > 0) wv.height else 1920
            if (wv.width == 0 || wv.height == 0) {
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(targetH, View.MeasureSpec.EXACTLY)
                )
                wv.layout(0, 0, targetW, targetH)
            }
            val rawBmp = runCatching {
                Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888).also { bmp ->
                    val canvas = Canvas(bmp)
                    wv.draw(canvas)
                }
            }.getOrNull()

            val scaledBmp = if (rawBmp != null && rawBmp.width > maxWidthPx) {
                val ratio = maxWidthPx.toFloat() / rawBmp.width.toFloat()
                val scaledH = (rawBmp.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(rawBmp, maxWidthPx, scaledH, true).also {
                    if (it !== rawBmp) rawBmp.recycle()
                }
            } else {
                rawBmp
            }

            val snap = inspectDomSnapshotOnMain(wv, actionNote = "Captured Virtual Browser screenshot")
            scaledBmp to snap.summaryJson
        }

    fun attachToLiveContainer(container: FrameLayout) {
        mainHandler.post {
            val wv = ensureWebViewOnMain()
            (wv.parent as? ViewGroup)?.let { parent ->
                if (parent !== container) {
                    parent.removeView(wv)
                }
            }
            if (wv.parent !== container) {
                container.addView(
                    wv,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            attachedContainer = container
            _uiState.update { it.copy(liveViewVisible = true) }
        }
    }

    fun detachLiveContainer(container: FrameLayout) {
        mainHandler.post {
            val wv = webView ?: return@post
            if (wv.parent === container) {
                container.removeView(wv)
            }
            if (attachedContainer === container) {
                attachedContainer = null
            }
            _uiState.update { it.copy(liveViewVisible = false) }
        }
    }

    fun goBackFromUi() {
        mainHandler.post {
            webView?.takeIf { it.canGoBack() }?.goBack()
        }
    }

    fun reloadFromUi() {
        mainHandler.post {
            webView?.reload()
        }
    }

    fun closeSession() {
        mainHandler.post {
            activeLoadWaiter?.complete(false)
            activeLoadWaiter = null
            webView?.let { wv ->
                runCatching { wv.stopLoading() }
                runCatching { wv.loadUrl("about:blank") }
                runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
                runCatching { wv.clearHistory() }
                runCatching { wv.destroy() }
            }
            webView = null
            attachedContainer = null
            _uiState.value = VirtualBrowserUiState()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebViewOnMain(): WebView {
        webView?.let { return it }

        val wv = WebView(appContext).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                val cleanUa = userAgentString.replace("; wv", "")
                if (cleanUa.isNotBlank()) {
                    userAgentString = cleanUa
                }
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    _uiState.update {
                        it.copy(
                            progressPct = newProgress,
                            isLoading = newProgress in 1..99
                        )
                    }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    val clean = title.orEmpty().trim()
                    if (clean.isNotBlank() && clean != "about:blank") {
                        _uiState.update { it.copy(pageTitle = clean) }
                    }
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url?.toString().orEmpty()
                    val scheme = request?.url?.scheme?.lowercase().orEmpty()
                    // Reject non-HTTP(S) schemes cleanly for sandbox safety
                    return !(scheme == "http" || scheme == "https" || url == "about:blank")
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    _uiState.update {
                        it.copy(
                            isActive = true,
                            isLoading = true,
                            currentUrl = url.orEmpty().ifBlank { it.currentUrl },
                            historyCanGoBack = view?.canGoBack() == true
                        )
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    val cleanUrl = url.orEmpty()
                    if (cleanUrl != "about:blank") {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                progressPct = 100,
                                currentUrl = cleanUrl.ifBlank { it.currentUrl },
                                pageTitle = view?.title.orEmpty().ifBlank { it.pageTitle },
                                historyCanGoBack = view?.canGoBack() == true
                            )
                        }
                    }
                    activeLoadWaiter?.let { waiter ->
                        if (!waiter.isCompleted) waiter.complete(true)
                    }
                }
            }

            // Default virtual viewport sizing when running headless
            measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1080, 1920)
        }
        webView = wv
        return wv
    }

    private suspend fun inspectDomSnapshotOnMain(wv: WebView, actionNote: String): VirtualBrowserStepResult {
        val rawJsonStr = evalJsSuspend(wv, DOM_INSPECT_JS)
        val parsed = runCatching { JSONObject(rawJsonStr) }.getOrNull()
        val url = parsed?.optString("url").orEmpty().ifBlank { wv.url.orEmpty() }
        val title = parsed?.optString("title").orEmpty().ifBlank { wv.title.orEmpty() }
        val warning = parsed?.optString("warning").orEmpty()

        _uiState.update {
            it.copy(
                isActive = true,
                currentUrl = url,
                pageTitle = title,
                statusWarning = warning,
                historyCanGoBack = wv.canGoBack(),
                lastActionSummary = actionNote
            )
        }

        val outJson = JSONObject().apply {
            put("status", "ok")
            put("actionNote", actionNote)
            put("url", url)
            put("title", title)
            put("canGoBack", wv.canGoBack())
            if (warning.isNotBlank()) put("warning", warning)
            if (parsed != null) {
                put("scroll", parsed.optJSONObject("scroll") ?: JSONObject())
                put("readableText", parsed.optString("readableText"))
                put("elements", parsed.optJSONArray("elements") ?: org.json.JSONArray())
            }
        }
        return VirtualBrowserStepResult(
            success = true,
            url = url,
            title = title,
            warning = warning,
            summaryJson = outJson.toString()
        )
    }

    private suspend fun evalJsSuspend(wv: WebView, script: String): String {
        val deferred = CompletableDeferred<String>()
        wv.evaluateJavascript(script) { raw ->
            val decoded = decodeJsStringResult(raw)
            if (!deferred.isCompleted) deferred.complete(decoded)
        }
        return withTimeoutOrNull(4_000L) { deferred.await() } ?: "{}"
    }

    companion object {
        @Volatile
        private var INSTANCE: TapMindVirtualBrowserManager? = null

        fun getInstance(context: Context): TapMindVirtualBrowserManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: TapMindVirtualBrowserManager(context).also { INSTANCE = it }
            }
        }

        internal fun normalizeRequestedUrl(rawInput: String): String? {
            val clean = rawInput.trim()
            if (clean.isBlank()) return null
            val lower = clean.lowercase()
            if (lower.startsWith("javascript:") ||
                lower.startsWith("file:") ||
                lower.startsWith("content:") ||
                lower.startsWith("intent:")
            ) {
                return null
            }
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                return clean
            }
            // Domain-like input without scheme (e.g. wikipedia.org/wiki/India)
            if (!clean.contains(' ') && clean.contains('.')) {
                return "https://$clean"
            }
            // Fallback search query in safe search engine
            val encoded = URLEncoder.encode(clean, "UTF-8")
            return "https://duckduckgo.com/?q=$encoded"
        }

        internal fun decodeJsStringResult(raw: String?): String {
            if (raw.isNullOrBlank() || raw == "null") return ""
            return if (raw.startsWith("\"") && raw.endsWith("\"")) {
                runCatching {
                    JSONObject("{\"v\":$raw}").optString("v")
                }.getOrDefault(raw)
            } else {
                raw
            }
        }

        private val DOM_INSPECT_JS = """
            (function() {
                try {
                    var url = window.location.href || '';
                    var title = document.title || '';
                    var bodyText = (document.body ? (document.body.innerText || '') : '')
                        .replace(/\s+/g, ' ')
                        .trim();
                    var lowerBody = (title + ' ' + bodyText.slice(0, 1800)).toLowerCase();
                    var warning = '';
                    if (lowerBody.indexOf('verify you are human') !== -1 ||
                        lowerBody.indexOf('unusual traffic') !== -1 ||
                        document.querySelector('iframe[src*="recaptcha"], iframe[src*="hcaptcha"], #cf-challenge-running')) {
                        warning = 'CAPTCHA_DETECTED';
                    } else if (document.querySelector('input[type="password"]')) {
                        warning = 'LOGIN_REQUIRED';
                    }
                    var nodes = document.querySelectorAll('a[href], button, input:not([type="hidden"]), textarea, select, [role="button"], [role="link"]');
                    var elems = [];
                    var idx = 0;
                    for (var i = 0; i < nodes.length && elems.length < 40; i++) {
                        var el = nodes[i];
                        var rect = el.getBoundingClientRect();
                        if (rect.width <= 0 || rect.height <= 0) continue;
                        el.setAttribute('data-tm-idx', String(idx));
                        var lbl = (el.innerText || el.value || el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || '').replace(/\s+/g, ' ').trim();
                        if (!lbl && el.tagName !== 'INPUT' && el.tagName !== 'TEXTAREA' && el.tagName !== 'SELECT') {
                            idx++;
                            continue;
                        }
                        var obj = {
                            idx: idx,
                            tag: el.tagName.toLowerCase(),
                            label: lbl.slice(0, 90)
                        };
                        if (el.type) obj.type = String(el.type).toLowerCase();
                        if (el.tagName === 'A' && el.href) obj.href = String(el.href).slice(0, 120);
                        if ((el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') && el.value) obj.value = String(el.value).slice(0, 60);
                        elems.push(obj);
                        idx++;
                    }
                    return JSON.stringify({
                        url: url,
                        title: title,
                        warning: warning,
                        scroll: {
                            y: Math.round(window.scrollY || 0),
                            max: Math.round((document.documentElement ? document.documentElement.scrollHeight : 0) || 0),
                            vh: Math.round(window.innerHeight || 0)
                        },
                        readableText: bodyText.slice(0, 3500),
                        elements: elems
                    });
                } catch (e) {
                    return JSON.stringify({url: window.location.href || '', title: document.title || '', warning: '', readableText: '', elements: []});
                }
            })();
        """.trimIndent()
    }
}
