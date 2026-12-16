package com.newoether.agora.tool

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

/**
 * One persistent, agent-driven WebView shared by every model/provider in Agora.
 *
 * Design inspired by AndCode's guest browser (MIT), written fresh: instead of driving the
 * WebView over the devtools socket from a guest runtime, the tools evaluate JavaScript in
 * the page and address interactive elements by a stable index assigned at snapshot time,
 * so any tool-calling model — strong or weak — can click and type reliably.
 *
 * The WebView lives offscreen (measured/laid out at phone size) until a UI surface attaches
 * it via [attachTo]/[detach]. All access is serialized on the main thread; no polling loops
 * except bounded waits for page load / selector appearance.
 */
/**
 * User toggle for browser file downloads. Default OFF: the model gets no download
 * tools and page-initiated downloads are refused until the user enables this in
 * Settings > Web Search > Browser downloads. Browsing/click/scrape are unaffected.
 */
object BrowserDownloadsPref {
    private const val PREFS = "agora_browser"
    private const val KEY = "downloads_enabled"

    fun isEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, enabled).apply()
    }
}

object BrowserController {

    private var webView: WebView? = null
    private var pageLoading = false
    private var loadWaiters = mutableListOf<kotlin.coroutines.Continuation<Unit>>()

    /** Current URL/title, updated by the client callbacks. */
    @Volatile var currentUrl: String = ""
        private set
    @Volatile var currentTitle: String = ""
        private set

    val isOpen: Boolean get() = webView != null

    /**
     * True while the user has taken over the live browser. Agent tools are paused
     * (they return "user has control") until the user hands control back.
     */
    private val _userControl = MutableStateFlow(false)
    val userControl: StateFlow<Boolean> = _userControl.asStateFlow()
    fun setUserControl(value: Boolean) {
        _userControl.value = value
        setStatus(if (value) "You have control — agent paused" else "Agent has control")
    }

    /** One-line description of what the agent is doing right now, for the live view. */
    private val _status = MutableStateFlow("Idle")
    val status: StateFlow<String> = _status.asStateFlow()
    fun setStatus(value: String) { _status.value = value }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(context: Context): WebView {
        webView?.let { return it }
        val app = context.applicationContext
        val wv = WebView(app)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            // A real mobile Chrome UA keeps sites serving their mobile, tappable layouts.
            userAgentString = userAgentString.replace("; wv", "")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                currentTitle = title.orEmpty()
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                pageLoading = true
                currentUrl = url.orEmpty()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoading = false
                currentUrl = url.orEmpty()
                currentTitle = view?.title.orEmpty()
                val waiters = loadWaiters
                loadWaiters = mutableListOf()
                waiters.forEach { it.resume(Unit) }
            }
        }
        // Page-initiated downloads land in the same capped store as browser_download.
        wv.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            if (!BrowserDownloadsPref.isEnabled(app)) return@setDownloadListener
            Thread {
                runCatching { downloadBlocking(app, url, null, contentDisposition, mimeType) }
            }.start()
        }
        // Offscreen layout at a phone viewport so pages render (and screenshots work)
        // before any UI attaches the view.
        val width = 1080
        val height = 1920
        wv.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        wv.layout(0, 0, width, height)
        webView = wv
        return wv
    }

    /** Attach the shared WebView into a UI container (user takeover surface). */
    suspend fun attachTo(context: Context, container: android.view.ViewGroup) {
        withContext(Dispatchers.Main) {
            val wv = ensureWebView(context)
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            container.addView(
                wv,
                android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
    }

    /** Detach from UI, keeping the page/session alive offscreen. */
    suspend fun detach() {
        withContext(Dispatchers.Main) {
            val wv = webView ?: return@withContext
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            wv.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            )
            wv.layout(0, 0, 1080, 1920)
        }
    }

    private suspend fun awaitLoad(timeoutMs: Long) {
        if (!pageLoading) return
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Unit> { cont ->
                loadWaiters.add(cont)
                cont.invokeOnCancellation { loadWaiters.remove(cont) }
            }
        }
    }

    /** Evaluate JS on the main thread; returns the raw JSON-encoded result string. */
    private suspend fun eval(context: Context, script: String): String? =
        withContext(Dispatchers.Main) {
            val wv = ensureWebView(context)
            suspendCancellableCoroutine { cont ->
                wv.evaluateJavascript(script) { value ->
                    if (cont.isActive) cont.resume(value)
                }
            }
        }

    /** JS returns a JSON string; evaluateJavascript wraps it in quotes — unwrap once. */
    private fun unwrap(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            JSONObject("{\"v\":$raw}").optString("v").ifBlank { null }
        } catch (_: Exception) {
            raw
        }
    }

    suspend fun open(context: Context, url: String): String {
        val target = normalizeUrl(url)
        setStatus("Opening $target")
        withContext(Dispatchers.Main) {
            val wv = ensureWebView(context)
            pageLoading = true
            wv.loadUrl(target)
        }
        awaitLoad(30_000)
        settle()
        return snapshot(context)
    }

    suspend fun back(context: Context): String {
        setStatus("Going back")
        withContext(Dispatchers.Main) {
            val wv = ensureWebView(context)
            if (wv.canGoBack()) {
                pageLoading = true
                wv.goBack()
            }
        }
        awaitLoad(15_000)
        settle()
        return snapshot(context)
    }

    suspend fun forward(context: Context): String {
        setStatus("Going forward")
        withContext(Dispatchers.Main) {
            val wv = ensureWebView(context)
            if (wv.canGoForward()) {
                pageLoading = true
                wv.goForward()
            }
        }
        awaitLoad(15_000)
        settle()
        return snapshot(context)
    }

    suspend fun reload(context: Context): String {
        setStatus("Reloading page")
        withContext(Dispatchers.Main) {
            val wv = ensureWebView(context)
            pageLoading = true
            wv.reload()
        }
        awaitLoad(30_000)
        settle()
        return snapshot(context)
    }

    /** Brief idle wait so JS-rendered pages paint before we snapshot. */
    private suspend fun settle() {
        delay(600)
        awaitLoad(5_000)
    }

    suspend fun snapshot(context: Context, maxTextChars: Int = 6_000): String {
        if (!isOpen) return "Browser is not open yet. Call browser_open with a URL first."
        val raw = eval(context, SNAPSHOT_JS)
        val jsonText = unwrap(raw)
            ?: return "Page is still loading or empty. URL: $currentUrl — try browser_wait, then browser_snapshot."
        return try {
            val obj = JSONObject(jsonText)
            val sb = StringBuilder()
            sb.append("URL: ").append(obj.optString("url")).append('\n')
            sb.append("Title: ").append(obj.optString("title")).append('\n')
            val elements = obj.optJSONArray("elements")
            if (elements != null && elements.length() > 0) {
                sb.append("\nInteractive elements (use the [index] with browser_click / browser_type):\n")
                for (i in 0 until elements.length()) {
                    val el = elements.getJSONObject(i)
                    sb.append('[').append(el.optInt("i")).append("] ")
                        .append(el.optString("kind"))
                    val label = el.optString("label")
                    if (label.isNotBlank()) sb.append(" \"").append(label).append('"')
                    val extra = el.optString("extra")
                    if (extra.isNotBlank()) sb.append(" (").append(extra).append(')')
                    sb.append('\n')
                }
            } else {
                sb.append("\nNo interactive elements found on this page.\n")
            }
            val text = obj.optString("text").trim()
            if (text.isNotBlank()) {
                sb.append("\nPage text:\n").append(text.take(maxTextChars))
                if (text.length > maxTextChars) sb.append("\n…(truncated; scroll or read again for more)")
            }
            sb.toString()
        } catch (e: Exception) {
            "Could not read page structure (${e.message}). URL: $currentUrl"
        }
    }

    suspend fun readText(context: Context, maxChars: Int = 12_000): String {
        if (!isOpen) return "Browser is not open yet. Call browser_open with a URL first."
        val raw = eval(context, READ_JS)
        val text = unwrap(raw)?.trim().orEmpty()
        if (text.isBlank()) return "No readable text on this page. URL: $currentUrl"
        return "URL: $currentUrl\nTitle: $currentTitle\n\n" + text.take(maxChars) +
            if (text.length > maxChars) "\n…(truncated)" else ""
    }

    suspend fun click(context: Context, index: Int?, text: String?, selector: String?): String {
        if (!isOpen) return "Browser is not open yet. Call browser_open with a URL first."
        val script = when {
            index != null -> clickByIndexJs(index)
            !selector.isNullOrBlank() -> clickBySelectorJs(selector)
            !text.isNullOrBlank() -> clickByTextJs(text)
            else -> return "browser_click needs one of: index (from browser_snapshot), text, or selector."
        }
        setStatus("Clicking…")
        val result = unwrap(eval(context, script))
        if (result == null || result.startsWith("not-found")) {
            return "Element not found (${result ?: "no result"}). Call browser_snapshot to see current elements and their indexes."
        }
        // A click may navigate; wait for that load, otherwise just settle.
        delay(400)
        awaitLoad(20_000)
        settle()
        return "Clicked: $result\n\n" + snapshot(context)
    }

    suspend fun type(
        context: Context,
        index: Int?,
        selector: String?,
        text: String,
        submit: Boolean,
    ): String {
        if (!isOpen) return "Browser is not open yet. Call browser_open with a URL first."
        val script = when {
            index != null -> typeByIndexJs(index, text, submit)
            !selector.isNullOrBlank() -> typeBySelectorJs(selector, text, submit)
            else -> return "browser_type needs index (from browser_snapshot) or selector, plus text."
        }
        setStatus("Typing…")
        val result = unwrap(eval(context, script))
        if (result == null || result.startsWith("not-found")) {
            return "Field not found (${result ?: "no result"}). Call browser_snapshot to see current fields and their indexes."
        }
        delay(400)
        awaitLoad(20_000)
        settle()
        return "Typed into: $result${if (submit) " (submitted)" else ""}\n\n" + snapshot(context)
    }

    suspend fun scroll(context: Context, direction: String, amount: Int?): String {
        if (!isOpen) return "Browser is not open yet. Call browser_open with a URL first."
        val px = (amount ?: 800).coerceIn(100, 5_000)
        val dy = when (direction.lowercase()) {
            "up" -> -px
            "top" -> Int.MIN_VALUE / 2
            "bottom" -> Int.MAX_VALUE / 2
            else -> px
        }
        setStatus("Scrolling " + direction.lowercase())
        eval(context, "window.scrollBy(0, $dy); 'ok'")
        delay(500)
        return snapshot(context)
    }

    suspend fun waitFor(context: Context, seconds: Int?, selector: String?): String {
        if (!isOpen) return "Browser is not open yet. Call browser_open with a URL first."
        if (!selector.isNullOrBlank()) {
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline) {
                val found = unwrap(eval(context, "document.querySelector(${JSONObject.quote(selector)}) ? 'yes' : 'no'"))
                if (found == "yes") break
                delay(300)
            }
        } else {
            delay(((seconds ?: 2).coerceIn(1, 30)) * 1_000L)
            awaitLoad(10_000)
        }
        settle()
        return snapshot(context)
    }

    /** PNG bytes of the current viewport, or null if the browser is not open. */
    suspend fun screenshotPng(context: Context): ByteArray? = withContext(Dispatchers.Main) {
        val wv = webView ?: return@withContext null
        val width = if (wv.width > 0) wv.width else 1080
        val height = if (wv.height > 0) wv.height else 1920
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        wv.draw(canvas)
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        out.toByteArray()
    }



    /**
     * Fill the saved login for this site from the credential vault. The username and
     * password are written straight into the page fields; they are never returned to
     * the model (only success/failure), never logged, and the fill is refused unless
     * the current page is on the credential's own site.
     */
    suspend fun fillLogin(context: Context, site: String?, submit: Boolean): String {
        if (!isOpen) return "Browser is not open yet. Call browser_open with a URL first."
        val entry = CredentialVault.findForPage(context, site, currentUrl)
            ?: return "No saved login in the vault matches the current page " +
                "($currentUrl). Ask the user to add one in the browser vault " +
                "(browser screen > Vault), or to log in themselves via takeover. " +
                "Do not ask the user to paste credentials into chat."
        setStatus("Filling saved login for ${entry.site}")
        val script = """
            (function() {
              $CURSOR_JS
              var pw = document.querySelector('input[type="password"]');
              if (!pw) return 'no-password-field';
              var inputs = Array.prototype.slice.call(
                document.querySelectorAll('input:not([type="hidden"]):not([type="submit"])' +
                  ':not([type="button"]):not([type="checkbox"]):not([type="radio"])'));
              var pwIndex = inputs.indexOf(pw);
              var user = null;
              for (var i = pwIndex - 1; i >= 0; i--) {
                var t = (inputs[i].type || 'text').toLowerCase();
                if (t === 'text' || t === 'email' || t === 'tel' || t === 'search' || t === '') {
                  user = inputs[i]; break;
                }
              }
              function setVal(el, value) {
                el.scrollIntoView({block: 'center'});
                el.focus();
                var setter = Object.getOwnPropertyDescriptor(
                  window.HTMLInputElement.prototype, 'value');
                if (setter && setter.set) setter.set.call(el, value); else el.value = value;
                el.dispatchEvent(new Event('input', {bubbles: true}));
                el.dispatchEvent(new Event('change', {bubbles: true}));
              }
              if (user) setVal(user, ${JSONObject.quote(entry.username)});
              setVal(pw, ${JSONObject.quote(entry.password)});
              var r = pw.getBoundingClientRect();
              agoraCursor(r.left + Math.min(24, r.width / 2), r.top + r.height / 2);
              if ($submit) {
                var form = pw.form;
                var btn = form && form.querySelector(
                  'button[type="submit"], input[type="submit"], button:not([type])');
                if (btn) btn.click();
                else if (form) { if (form.requestSubmit) form.requestSubmit(); else form.submit(); }
              }
              return 'ok';
            })()
        """.trimIndent()
        val result = unwrap(eval(context, script))
        if (result != "ok") {
            return "Saved login for ${entry.site} exists, but no password field was " +
                "found on this page. Open the site's sign-in page first, then retry."
        }
        delay(600)
        awaitLoad(20_000)
        settle()
        return "Filled the saved login for ${entry.site}" +
            (if (submit) " and submitted" else "") +
            ". Credentials were not shown.\n\n" + snapshot(context)
    }

    // --- Downloads: capped, app-specific storage ---

    /** Total cap for browser downloads on the user's phone storage. */
    const val DOWNLOAD_CAP_BYTES: Long = 200L * 1024 * 1024

    fun downloadDir(context: Context): File =
        File(context.applicationContext.filesDir, "browser-downloads").apply { mkdirs() }

    fun downloadsUsedBytes(context: Context): Long =
        downloadDir(context).listFiles()?.sumOf { it.length() } ?: 0L

    fun listDownloads(context: Context): String {
        val files = downloadDir(context).listFiles()?.sortedByDescending { it.lastModified() }
            .orEmpty()
        val usedMb = downloadsUsedBytes(context) / (1024.0 * 1024)
        val capMb = DOWNLOAD_CAP_BYTES / (1024 * 1024)
        if (files.isEmpty()) {
            return "No browser downloads yet. Storage: 0 MB of $capMb MB cap."
        }
        val sb = StringBuilder(
            "Browser downloads (${files.size}), using %.1f MB of %d MB cap:\n".format(usedMb, capMb),
        )
        files.forEach { f ->
            sb.append("- ").append(f.name)
                .append(" (%.2f MB)\n".format(f.length() / (1024.0 * 1024)))
        }
        sb.append("Delete with browser_download_delete(name).")
        return sb.toString()
    }

    fun deleteDownload(context: Context, name: String): String {
        val dir = downloadDir(context)
        val file = File(dir, File(name).name)
        if (!file.exists()) return "No download named '$name'. " + listDownloads(context)
        val sizeMb = file.length() / (1024.0 * 1024)
        return if (file.delete()) {
            "Deleted ${file.name} (%.2f MB freed).\n".format(sizeMb) + listDownloads(context)
        } else {
            "Could not delete ${file.name}."
        }
    }

    /**
     * Download [url] into capped app storage. Rejects up front when the announced size
     * would exceed the cap, and aborts mid-stream if the real size does. Returns a
     * human/model-readable result including where the file landed.
     */
    suspend fun download(context: Context, url: String, filename: String?): String {
        if (!BrowserDownloadsPref.isEnabled(context)) {
            return "Downloads are disabled by the user (Settings > Web Search > " +
                "Browser downloads). Browsing, clicking and reading pages still work."
        }
        return withContext(Dispatchers.IO) {
            runCatching { downloadBlocking(context, normalizeUrl(url), filename, null, null) }
                .getOrElse { "Download failed: ${it.message ?: it.javaClass.simpleName}" }
        }
    }

    private fun downloadBlocking(
        context: Context,
        url: String,
        filename: String?,
        contentDisposition: String?,
        mimeType: String?,
    ): String {
        val dir = downloadDir(context)
        val used = downloadsUsedBytes(context)
        if (used >= DOWNLOAD_CAP_BYTES) {
            return "Download rejected: browser download storage is full " +
                "(${used / (1024 * 1024)} MB of ${DOWNLOAD_CAP_BYTES / (1024 * 1024)} MB cap). " +
                "Delete old files with browser_download_delete first."
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) AgoraBrowser")
            CookieManager.getInstance().getCookie(url)?.let {
                setRequestProperty("Cookie", it)
            }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) return "Download failed: HTTP $code for $url"
            val announced = conn.contentLengthLong
            if (announced > 0 && used + announced > DOWNLOAD_CAP_BYTES) {
                return "Download rejected: file is ${announced / (1024 * 1024)} MB but only " +
                    "${(DOWNLOAD_CAP_BYTES - used) / (1024 * 1024)} MB of the " +
                    "${DOWNLOAD_CAP_BYTES / (1024 * 1024)} MB cap is free. " +
                    "Delete old downloads first."
            }
            val name = sanitizeFilename(
                filename
                    ?: filenameFromDisposition(contentDisposition ?: conn.getHeaderField("Content-Disposition"))
                    ?: URL(url).path.substringAfterLast('/').ifBlank { "download" },
            )
            var dest = File(dir, name)
            var n = 1
            while (dest.exists()) {
                val base = name.substringBeforeLast('.', name)
                val ext = name.substringAfterLast('.', "")
                dest = File(dir, if (ext.isBlank()) "$base-$n" else "$base-$n.$ext")
                n++
            }
            var written = 0L
            conn.inputStream.use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        if (used + written > DOWNLOAD_CAP_BYTES) {
                            output.close()
                            dest.delete()
                            return "Download aborted: exceeded the " +
                                "${DOWNLOAD_CAP_BYTES / (1024 * 1024)} MB storage cap. " +
                                "Partial file deleted."
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
            val type = mimeType ?: conn.contentType ?: "unknown type"
            return "Downloaded ${dest.name} (%.2f MB, %s) to app storage: %s\n".format(
                written / (1024.0 * 1024), type, dest.absolutePath,
            ) + listDownloads(context)
        } finally {
            conn.disconnect()
        }
    }

    private fun filenameFromDisposition(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val match = Regex("""filename\*?=(?:UTF-8'')?"?([^";]+)"?""").find(disposition)
        return match?.groupValues?.get(1)?.trim()
    }

    private fun sanitizeFilename(name: String): String =
        File(name).name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "download" }

    /**
     * Fetch a URL's readable text without navigating the browser (scrape). Sends the
     * browser's cookies, so logged-in pages work. HTML is reduced to text + links.
     */
    suspend fun fetchText(context: Context, url: String, maxChars: Int = 12_000): String =
        withContext(Dispatchers.IO) {
            val target = normalizeUrl(url)
            runCatching {
                val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) AgoraBrowser")
                    CookieManager.getInstance().getCookie(target)?.let {
                        setRequestProperty("Cookie", it)
                    }
                }
                try {
                    val code = conn.responseCode
                    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
                    val type = conn.contentType.orEmpty()
                    val text = if (type.contains("html", ignoreCase = true) ||
                        body.trimStart().startsWith("<")
                    ) {
                        htmlToText(body)
                    } else {
                        body
                    }.trim()
                    "Fetched $target (HTTP $code, $type)\n\n" + text.take(maxChars) +
                        if (text.length > maxChars) "\n…(truncated)" else ""
                } finally {
                    conn.disconnect()
                }
            }.getOrElse { "Fetch failed: ${it.message ?: it.javaClass.simpleName}" }
        }

    private fun htmlToText(html: String): String {
        var text = html
            .replace(Regex("(?is)<script.*?</script>"), " ")
            .replace(Regex("(?is)<style.*?</style>"), " ")
            .replace(Regex("(?is)<noscript.*?</noscript>"), " ")
        // Keep links visible as "label (url)" so the model can follow them.
        text = Regex("""(?is)<a\s[^>]*href="([^"]+)"[^>]*>(.*?)</a>""").replace(text) { m ->
            val label = m.groupValues[2].replace(Regex("<[^>]+>"), "").trim()
            if (label.isBlank()) m.groupValues[1] else "$label (${m.groupValues[1]})"
        }
        text = text
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(p|div|li|h[1-6]|tr|section|article)>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
        text = text
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
        return text.lines().map { it.trim() }.filter { it.isNotBlank() }
            .joinToString("\n").replace(Regex("\n{3,}"), "\n\n")
    }

    private fun normalizeUrl(url: String): String {
        val trimmed = url.trim()
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
            else -> "https://duckduckgo.com/?q=" +
                java.net.URLEncoder.encode(trimmed, Charsets.UTF_8.name())
        }
    }

    // --- JavaScript payloads. Each returns a JSON string (or plain status string). ---

    private val SNAPSHOT_JS = """
        (function() {
          var els = [];
          var nodes = document.querySelectorAll(
            'a[href], button, input, textarea, select, [role="button"], [role="link"], [onclick], summary'
          );
          var idx = 0;
          nodes.forEach(function(el) {
            var r = el.getBoundingClientRect();
            var style = window.getComputedStyle(el);
            if (style.display === 'none' || style.visibility === 'hidden') return;
            if (r.width === 0 && r.height === 0) return;
            el.setAttribute('data-agora-idx', String(idx));
            var kind = el.tagName.toLowerCase();
            if (kind === 'input') kind = 'input:' + (el.type || 'text');
            var label = (el.innerText || (el.type === 'password' ? '' : el.value) || el.getAttribute('aria-label') ||
                         el.placeholder || el.title || '').trim().replace(/\s+/g, ' ').slice(0, 80);
            var extra = '';
            if (el.tagName === 'A' && el.href) extra = el.href.slice(0, 120);
            else if (el.placeholder) extra = 'placeholder: ' + el.placeholder.slice(0, 60);
            else if (kind === 'input:password') extra = el.value ? 'value: •••••••• (hidden)' : 'password field';
            else if (el.value && kind.indexOf('input') === 0) extra = 'value: ' + String(el.value).slice(0, 60);
            els.push({i: idx, kind: kind, label: label, extra: extra});
            idx++;
            if (idx >= 120) return;
          });
          var text = '';
          if (document.body) {
            var clone = document.body.cloneNode(true);
            clone.querySelectorAll('script, style, noscript, svg').forEach(function(n) { n.remove(); });
            text = (clone.innerText || '').replace(/\n{3,}/g, '\n\n').trim().slice(0, 20000);
          }
          return JSON.stringify({
            url: location.href, title: document.title, elements: els, text: text
          });
        })()
    """.trimIndent()

    private val READ_JS = """
        (function() {
          if (!document.body) return '';
          var clone = document.body.cloneNode(true);
          clone.querySelectorAll('script, style, noscript, svg, nav, footer, header').forEach(function(n) { n.remove(); });
          var main = clone.querySelector('article, main, [role="main"]') || clone;
          return (main.innerText || '').replace(/\n{3,}/g, '\n\n').trim().slice(0, 40000);
        })()
    """.trimIndent()


    /**
     * In-page agent cursor: a dot + expanding ring at the point the agent acts, so the
     * user watching the live view sees exactly where it clicked/typed. Pure DOM overlay,
     * removed after ~1.4s. [x]/[y] are viewport CSS pixels.
     */
    private val CURSOR_JS = """
        function agoraCursor(x, y) {
          var old = document.getElementById('agora-agent-cursor');
          if (old) old.remove();
          var d = document.createElement('div');
          d.id = 'agora-agent-cursor';
          d.style.cssText = 'position:fixed;left:' + x + 'px;top:' + y + 'px;' +
            'width:14px;height:14px;margin:-7px 0 0 -7px;border-radius:50%;' +
            'background:rgba(37,99,235,.9);border:2px solid #fff;z-index:2147483647;' +
            'pointer-events:none;box-shadow:0 0 0 0 rgba(37,99,235,.55);' +
            'transition:box-shadow .9s ease-out,opacity .4s ease-in .9s;';
          document.documentElement.appendChild(d);
          requestAnimationFrame(function() {
            d.style.boxShadow = '0 0 0 26px rgba(37,99,235,0)';
            d.style.opacity = '0';
          });
          setTimeout(function() { d.remove(); }, 1400);
        }
    """.trimIndent()

    private fun clickJs(targetExpr: String): String = """
        (function() {
          $CURSOR_JS
          var el = $targetExpr;
          if (!el) return 'not-found';
          el.scrollIntoView({block: 'center'});
          var r = el.getBoundingClientRect();
          agoraCursor(r.left + r.width / 2, r.top + r.height / 2);
          var label = (el.innerText || el.value || el.getAttribute('aria-label') || el.tagName)
            .trim().replace(/\s+/g, ' ').slice(0, 80);
          el.focus && el.focus();
          ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click'].forEach(function(type) {
            el.dispatchEvent(new MouseEvent(type, {bubbles: true, cancelable: true, view: window}));
          });
          if (el.tagName === 'A' && el.href && !el.getAttribute('onclick')) {
            // Some SPA links only react to a real click(); the dispatched events above
            // usually suffice, and a hard navigation here would break SPA routing.
          }
          return 'ok: ' + el.tagName.toLowerCase() + ' "' + label + '"';
        })()
    """.trimIndent()

    private fun clickByIndexJs(index: Int): String =
        clickJs("document.querySelector('[data-agora-idx=\"$index\"]')")

    private fun clickBySelectorJs(selector: String): String =
        clickJs("document.querySelector(${JSONObject.quote(selector)})")

    private fun clickByTextJs(text: String): String = clickJs(
        """
        (function() {
          var want = ${JSONObject.quote(text)}.toLowerCase();
          var nodes = document.querySelectorAll('a, button, [role="button"], [role="link"], input[type="submit"], input[type="button"], summary, label');
          var partial = null;
          for (var i = 0; i < nodes.length; i++) {
            var t = (nodes[i].innerText || nodes[i].value || '').trim().toLowerCase();
            if (t === want) return nodes[i];
            if (!partial && t.indexOf(want) !== -1) partial = nodes[i];
          }
          return partial;
        })()
        """.trimIndent()
    )

    private fun typeJs(targetExpr: String, text: String, submit: Boolean): String = """
        (function() {
          $CURSOR_JS
          var el = $targetExpr;
          if (!el) return 'not-found';
          el.scrollIntoView({block: 'center'});
          var r = el.getBoundingClientRect();
          agoraCursor(r.left + Math.min(24, r.width / 2), r.top + r.height / 2);
          el.focus();
          var value = ${JSONObject.quote(text)};
          var proto = el.tagName === 'TEXTAREA'
            ? window.HTMLTextAreaElement.prototype
            : window.HTMLInputElement.prototype;
          var setter = Object.getOwnPropertyDescriptor(proto, 'value');
          if (setter && setter.set) setter.set.call(el, value); else el.value = value;
          el.dispatchEvent(new Event('input', {bubbles: true}));
          el.dispatchEvent(new Event('change', {bubbles: true}));
          var label = (el.getAttribute('aria-label') || el.placeholder || el.name || el.tagName)
            .slice(0, 80);
          if ($submit) {
            ['keydown', 'keypress', 'keyup'].forEach(function(type) {
              el.dispatchEvent(new KeyboardEvent(type, {
                bubbles: true, cancelable: true, key: 'Enter', code: 'Enter', keyCode: 13
              }));
            });
            if (el.form) {
              if (el.form.requestSubmit) el.form.requestSubmit(); else el.form.submit();
            }
          }
          return 'ok: ' + el.tagName.toLowerCase() + ' "' + label + '"';
        })()
    """.trimIndent()

    private fun typeByIndexJs(index: Int, text: String, submit: Boolean): String =
        typeJs("document.querySelector('[data-agora-idx=\"$index\"]')", text, submit)

    private fun typeBySelectorJs(selector: String, text: String, submit: Boolean): String =
        typeJs("document.querySelector(${JSONObject.quote(selector)})", text, submit)
}
