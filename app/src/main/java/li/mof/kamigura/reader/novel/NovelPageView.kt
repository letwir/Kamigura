package li.mof.kamigura.reader.novel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.geometry.Rect
import androidx.core.view.ViewCompat
import li.mof.kamigura.NovelMargins
import li.mof.kamigura.NovelReadingMode
import li.mof.kamigura.PersonalToCDto
import li.mof.kamigura.download.EpubImagePixelBudget
import li.mof.kamigura.download.OfflineNovelResourceProvider
import li.mof.kamigura.normalizeKavitaBaseUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.math.abs

internal const val NovelOfflineOrigin = "https://kamigura.invalid"
internal const val NovelOfflinePathPrefix = "/offline-epub/"

private val OfflineAllowedMimeTypes = setOf(
    "text/css",
    "image/jpeg",
    "image/png",
    "image/gif",
    "image/webp",
    "image/avif",
    "image/svg+xml",
    "font/ttf",
    "font/otf",
    "font/woff",
    "font/woff2",
    "application/vnd.ms-opentype"
)

private const val OfflineSvgCsp =
    "default-src 'none'; style-src 'unsafe-inline'; img-src https://kamigura.invalid; sandbox"

internal data class NovelPosition(
    val screen: Int,
    val count: Int,
    val vertical: Boolean,
    val anchor: String,
    val location: String? = null,
    val links: List<NovelLinkRegion> = emptyList(),
    val viewportWidthPx: Int = 0,
    val viewportHeightPx: Int = 0,
    val readingMode: NovelReadingMode = NovelReadingMode.Paged,
    val scrollAtStart: Boolean = true,
    val scrollAtEnd: Boolean = true,
    val scrollOffsetPx: Float = 0f,
    val scrollMaxPx: Float = 0f,
    val stateSeq: Long = 0L
)

internal fun novelResourceAllowed(url: String, baseUrl: String, chapterId: Int): Boolean {
    val base = runCatching { normalizeKavitaBaseUrl(baseUrl).toHttpUrl() }.getOrNull() ?: return false
    val resource = runCatching { url.toHttpUrl() }.getOrNull() ?: return false
    return resource.scheme == base.scheme && resource.host == base.host && resource.port == base.port &&
        resource.username.isEmpty() && resource.password.isEmpty() &&
        resource.encodedPath.equals(base.encodedPath.trimEnd('/') + "/api/Book/$chapterId/book-resources", true)
}

internal fun offlineNovelResourceUrl(sessionToken: String, entryPath: String): String {
    require(sessionToken.isNotBlank() && '/' !in sessionToken && '\\' !in sessionToken)
    val builder = "$NovelOfflineOrigin/".toHttpUrl().newBuilder()
        .addPathSegment("offline-epub")
        .addPathSegment(sessionToken)
    for (segment in entryPath.split('/')) {
        if (segment.isNotEmpty()) builder.addPathSegment(segment)
    }
    return builder.build().toString()
}

internal fun offlineNovelEntryPath(rawUrl: String, sessionToken: String): String? {
    if (sessionToken.isBlank()) return null
    val prefix = "$NovelOfflineOrigin$NovelOfflinePathPrefix$sessionToken/"
    if (!rawUrl.startsWith(prefix)) return null
    val rawSuffix = rawUrl.removePrefix(prefix)
    if (rawSuffix.isEmpty() || rawSuffix.split('/').any { seg ->
            val decoded = runCatching { java.net.URLDecoder.decode(seg.replace("+", "%2B"), "UTF-8") }.getOrNull()
            decoded == null || decoded.isEmpty() || decoded == "." || decoded == ".." ||
                '/' in decoded || '\\' in decoded || '\u0000' in decoded
        }) return null
    val parsed = runCatching { rawUrl.toHttpUrl() }.getOrNull() ?: return null
    if (parsed.scheme != "https" || parsed.host != "kamigura.invalid" || parsed.port != 443 ||
        parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
        parsed.query != null || parsed.fragment != null) return null
    val encoded = parsed.encodedPath
    if (!encoded.startsWith("$NovelOfflinePathPrefix$sessionToken/") ||
        encoded.contains("%2f", ignoreCase = true) ||
        encoded.contains("%5c", ignoreCase = true) ||
        encoded.contains("%00", ignoreCase = true)) return null
    val segments = parsed.pathSegments
    if (segments.size < 3 || segments[0] != "offline-epub" || segments[1] != sessionToken) return null
    val entrySegments = segments.drop(2)
    if (entrySegments.any { it.isEmpty() || it == "." || it == ".." || '/' in it || '\\' in it || '\u0000' in it }) {
        return null
    }
    return entrySegments.joinToString("/")
}

internal fun offlineNovelResourceAllowed(url: String, sessionToken: String): Boolean =
    offlineNovelEntryPath(url, sessionToken) != null

private fun forbiddenResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "UTF-8",
    403,
    "Forbidden",
    mapOf(
        "X-Content-Type-Options" to "nosniff",
        "Cache-Control" to "no-store"
    ),
    ByteArrayInputStream(ByteArray(0))
)

internal fun novelDocument(fragment: String, baseUrl: String, script: String, anchor: String?, last: Boolean,
    vertical: Boolean? = null, documentId: String = "", location: String? = null,
    preferences: NovelReaderPreferences = NovelReaderPreferences(), cutout: NovelPageInsets = NovelPageInsets(),
    imageSizes: String = "{}", offline: Boolean = false, offlineCss: String = ""): String {
    val nonce = UUID.randomUUID().toString()
    val csp = if (offline) {
        "default-src 'none'; style-src 'unsafe-inline' https://kamigura.invalid; " +
            "img-src https://kamigura.invalid; font-src https://kamigura.invalid; " +
            "script-src 'nonce-$nonce'; base-uri 'none'; form-action 'none'; object-src 'none'; frame-src 'none'"
    } else {
        val base = normalizeKavitaBaseUrl(baseUrl).toHttpUrl()
        val origin = base.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().trimEnd('/')
        "default-src 'none'; style-src 'unsafe-inline' $origin; img-src $origin data:; " +
            "font-src $origin $NovelFontOrigin; script-src 'nonce-$nonce'; base-uri 'none'; form-action 'none'"
    }
    val colors = novelReaderColors(preferences.background, preferences.usePureColors)
    val offlineStyleBlock = if (offline && offlineCss.isNotBlank()) {
        val safeCss = offlineCss.replace("<", "")
        "<style id=\"novel-offline-css\">$safeCss</style>"
    } else ""
    val modeName = if (preferences.isScrollMode) "scroll" else "paged"
    return """<!doctype html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
        <meta http-equiv="Content-Security-Policy" content="$csp">
        <style>
        html,body { margin:0; padding:0; width:100%; height:100vh; background:${colors.backgroundCss}; color:${colors.textCss}; line-height:1.5; }
        #novel-viewport { position:fixed; inset:0; overflow:hidden; }
        .book-content { box-sizing:border-box; column-fill:auto; font-size:${preferences.fontSize * 0.16}px; font-family:'KamiguraBookDefault'; writing-mode:${if (preferences.vertical) "vertical-rl" else "horizontal-tb"}; }
        .book-content > div { margin:0; padding:0; }
        .book-content img,.book-content svg { max-width:100%; max-height:100%; object-fit:contain; }
        .book-content img[data-novel-pending] { opacity:0 !important; }
        #novel-viewport > .novel-image-wait { position:absolute; transform:translate(-50%,-50%);
            color:var(--novel-text-color); opacity:.45; font:14px sans-serif; pointer-events:none; }
        .book-content .visually-hidden { position:absolute !important; width:1px !important; height:1px !important;
            padding:0 !important; margin:-1px !important; overflow:hidden !important; clip:rect(0,0,0,0) !important;
            white-space:nowrap !important; border:0 !important; }
        #novel-viewport .book-content::before, #novel-viewport .book-content::after,
        #novel-viewport .book-content :not(svg):not(svg *)::before,
        #novel-viewport .book-content :not(svg):not(svg *)::after {
            color:var(--novel-text-color) !important; -webkit-text-fill-color:var(--novel-text-color) !important;
            text-decoration-color:var(--novel-text-color) !important; text-emphasis-color:var(--novel-text-color) !important;
            -webkit-text-stroke-color:var(--novel-text-color) !important;
            background-color:transparent !important; text-shadow:none !important;
        }
        </style>$offlineStyleBlock</head><body><div id="novel-viewport"><div class="book-content">$fragment</div></div>
        <script nonce="$nonce">window.novelInitialAnchor=${JSONObject.quote(anchor.orEmpty()).replace("<", "\\u003c")};window.novelOpenLast=$last;window.novelWritingMode=$vertical;window.novelReadingMode=${JSONObject.quote(modeName)};window.novelFonts=${novelFontsJson(preferences.fonts)};window.novelDocumentId=${JSONObject.quote(documentId).replace("<", "\\u003c")};window.novelInitialLocation=${JSONObject.quote(location.orEmpty()).replace("<", "\\u003c")};window.novelMargin=${preferences.margin};window.novelCutout=${cutout.json()};window.novelLineSpacing=${preferences.lineSpacing};window.novelFontSize=${preferences.fontSize};window.novelColors={background:'${colors.backgroundCss}',text:'${colors.textCss}'};
        window.novelImageSizes=${imageSizes.replace("<", "\\u003c")};
        $script</script></body></html>""".trimIndent()
}

/** Only our nonce-protected script runs. No native JavascriptInterface is exposed. */
@SuppressLint("SetJavaScriptEnabled")
internal class NovelPageView(context: Context) : WebView(context) {
    var onPosition: (NovelPosition) -> Unit = {}
    var onUserScrollPosition: (NovelPosition) -> Unit = {}
    var onRootScrollChanged: ((scrollX: Int, scrollY: Int, oldX: Int, oldY: Int) -> Unit)? = null
    var scrollTouchDelegate: ((MotionEvent) -> Boolean)? = null
    var onFailure: (String) -> Unit = {}
    @Volatile private var generation = 0
    private var reportedGeneration = 0
    private var lastAcceptedSeq = 0L
    private var illustrationQuery = 0
    @Volatile private var disposed = false
    @Volatile private var activeOfflineToken: String? = null
    private var readingMode = NovelReadingMode.Paged
    private var userScrollPending = false
    private var pendingScrollSettle: Runnable? = null
    private var lastSettledScrollOffsetPx: Float? = null
    private var colors = novelReaderColors(li.mof.kamigura.PageBackground.Paper, false)
    private val fonts = NovelFontStore(context)
    @Volatile private var allowedFonts = emptySet<String>()
    private var margin = NovelMargins.Normal.dp
    private var cutoutPixels = NovelPageInsets()
    private var pendingReflow: Runnable? = null

    val activeOfflineSessionToken: String? get() = activeOfflineToken
    val currentGeneration: Int get() = generation

    fun isOfflineResourceAllowed(url: String): Boolean =
        activeOfflineToken?.let { offlineNovelResourceAllowed(url, it) } == true

    fun notifyUserScrollGesture() {
        if (!disposed && readingMode == NovelReadingMode.Scroll) {
            userScrollPending = true
        }
    }

    init {
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.domStorageEnabled = false
        settings.setSupportZoom(false)
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(Color.rgb(250, 247, 242))
        addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) scheduleReflow()
        }
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            cutoutPixels = (ViewCompat.getRootWindowInsets(this)?.displayCutout ?: insets.displayCutout)?.let {
                NovelPageInsets(it.safeInsetLeft.toFloat(), it.safeInsetTop.toFloat(),
                    it.safeInsetRight.toFloat(), it.safeInsetBottom.toFloat())
            } ?: NovelPageInsets()
            scheduleReflow()
            insets
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ViewCompat.requestApplyInsets(this)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val delegate = scrollTouchDelegate
        if (delegate != null && readingMode == NovelReadingMode.Scroll) {
            if (delegate(event)) return true
        } else if (readingMode == NovelReadingMode.Scroll && event.actionMasked == MotionEvent.ACTION_MOVE) {
            userScrollPending = true
        }
        val handled = super.onTouchEvent(event)
        if (!disposed && readingMode == NovelReadingMode.Scroll && userScrollPending) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> scheduleUserScrollSettle(generation)
            }
        }
        return handled
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        onRootScrollChanged?.invoke(l, t, oldl, oldt)
        if (disposed || readingMode != NovelReadingMode.Scroll || !userScrollPending) return
        if (l == oldl && t == oldt) return
        scheduleUserScrollSettle(generation)
    }

    private fun clearUserScrollTracking() {
        userScrollPending = false
        lastSettledScrollOffsetPx = null
        pendingScrollSettle?.let(::removeCallbacks)
        pendingScrollSettle = null
    }

    private fun scheduleUserScrollSettle(token: Int, delayMs: Long = 150L, followUp: Int = 0) {
        pendingScrollSettle?.let(::removeCallbacks)
        val runnable = Runnable {
            if (disposed || token != generation || readingMode != NovelReadingMode.Scroll || !userScrollPending) return@Runnable
            pendingScrollSettle = null
            evaluateJavascript("window.novelDocumentId === '$token' && window.novelReader && window.novelReader.ready ? window.novelReader.state() : null") { value ->
                if (disposed || token != generation || readingMode != NovelReadingMode.Scroll || !userScrollPending || !value.startsWith("{")) {
                    if (pendingScrollSettle == null) userScrollPending = false
                    return@evaluateJavascript
                }
                var landed = false
                report(value, expectedToken = token, userInitiated = true) { position ->
                    landed = true
                    val previous = lastSettledScrollOffsetPx
                    lastSettledScrollOffsetPx = position.scrollOffsetPx
                    val moved = previous == null || abs(position.scrollOffsetPx - previous) > 0.5f
                    if (moved && followUp < MaxUserScrollSettleFollowUps && userScrollPending) {
                        if (pendingScrollSettle == null) {
                            scheduleUserScrollSettle(token, delayMs = 250L, followUp = followUp + 1)
                        }
                    } else if (pendingScrollSettle == null) {
                        userScrollPending = false
                    }
                }
                if (!landed && pendingScrollSettle == null) {
                    userScrollPending = false
                }
            }
        }
        pendingScrollSettle = runnable
        postDelayed(runnable, delayMs)
    }

    private companion object {
        const val MaxUserScrollSettleFollowUps = 8
    }

    private fun cutoutCss(): NovelPageInsets {
        val origin = IntArray(2); val window = IntArray(2)
        getLocationOnScreen(origin); rootView.getLocationOnScreen(window)
        return cutoutPixels.relativeToView(origin[0] - window[0], origin[1] - window[1],
            window[0] + rootView.width - origin[0] - width,
            window[1] + rootView.height - origin[1] - height, resources.displayMetrics.density)
    }

    private fun pageLayoutScript() = "window.novelReader.setPageLayout($margin, ${cutoutCss().json()})"

    private fun scheduleReflow() {
        pendingReflow?.let(::removeCallbacks)
        val token = generation
        pendingReflow = Runnable { if (token > 0 && !disposed) reflowAfterResize(token, width, height) }
        postDelayed(pendingReflow!!, 250)
    }

    fun setMargins(value: NovelMargins) {
        if (margin == value.dp) return
        margin = value.dp
        clearUserScrollTracking()
        scheduleReflow()
    }

    private fun reflowAfterResize(token: Int, widthPx: Int, heightPx: Int, attempt: Int = 0) {
        if (disposed || token != generation) return
        // Chromium can publish its viewport after the native layout callback, without a resize event.
        evaluateJavascript("window.novelDocumentId === '$token' && window.novelReader && window.novelReader.ready ? " +
            "(Math.abs(innerWidth - $widthPx / devicePixelRatio) <= 1 && Math.abs(innerHeight - $heightPx / devicePixelRatio) <= 1 ? " +
            "${pageLayoutScript()} : 'resize-pending') : null") { value ->
            if (disposed || token != generation) return@evaluateJavascript
            if (value.startsWith("{")) report(value, expectedToken = token)
            else if (value == "\"resize-pending\"" && attempt < 20) {
                postDelayed({ reflowAfterResize(token, widthPx, heightPx, attempt + 1) }, 100)
            }
        }
    }

    fun open(fragment: String, baseUrl: String, chapterId: Int, anchor: String?, last: Boolean, vertical: Boolean? = null,
        location: String? = null, preferences: NovelReaderPreferences = NovelReaderPreferences(),
        illustrations: NovelIllustrationCache? = null, spine: Int = 0,
        offlineProvider: OfflineNovelResourceProvider? = null, offlineCss: String = "",
        offlineSessionToken: String? = null) {
        setColors(novelReaderColors(preferences.background, preferences.usePureColors))
        margin = preferences.margin
        readingMode = preferences.readingMode
        clearUserScrollTracking()
        val token = ++generation
        lastAcceptedSeq = 0L
        val sessionToken = if (offlineProvider != null) {
            offlineSessionToken?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        } else null
        activeOfflineToken = sessionToken
        if (sessionToken != null) illustrations?.setOfflineToken(sessionToken)
        val sectionPixels = if (offlineProvider != null) EpubImagePixelBudget() else null
        val imageSizes = { if (offlineProvider != null) "{}" else illustrations?.imagesJson(spine) ?: "{}" }
        allowedFonts = novelFontIds(preferences.fonts)
        val documentBaseUrl = if (sessionToken != null) {
            "$NovelOfflineOrigin$NovelOfflinePathPrefix$sessionToken/"
        } else {
            normalizeKavitaBaseUrl(baseUrl) + "/"
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (request.isForMainFrame) {
                    return if (url == documentBaseUrl || url.startsWith("data:", ignoreCase = true) || url == "about:blank") null
                    else forbiddenResponse()
                }
                fonts.response(url, allowedFonts)?.let { return it }
                if (offlineProvider != null && sessionToken != null && sectionPixels != null) {
                    if (!request.method.equals("GET", ignoreCase = true)) return forbiddenResponse()
                    if (disposed || token != generation || activeOfflineToken != sessionToken) return forbiddenResponse()
                    val entryPath = offlineNovelEntryPath(url, sessionToken) ?: return forbiddenResponse()
                    val resource = runCatching {
                        offlineProvider.resource(entryPath, sectionPixels) {
                            if (disposed || token != generation) throw CancellationException()
                        }
                    }.getOrNull() ?: return forbiddenResponse()
                    if (resource.mimeType !in OfflineAllowedMimeTypes) return forbiddenResponse()
                    val headers = mutableMapOf(
                        "X-Content-Type-Options" to "nosniff",
                        "Cache-Control" to "no-store"
                    )
                    if (resource.mimeType == "image/svg+xml") {
                        headers["Content-Security-Policy"] = OfflineSvgCsp
                    }
                    val encoding = if (resource.mimeType == "text/css" || resource.mimeType == "image/svg+xml") "UTF-8" else null
                    return WebResourceResponse(resource.mimeType, encoding, 200, "OK", headers, ByteArrayInputStream(resource.bytes))
                }
                if (novelResourceAllowed(url, baseUrl, chapterId)) {
                    return if (request.method == "GET") illustrations?.response(spine, url) else null
                }
                return forbiddenResponse()
            }
            // A committed document can lay out while its subresources are still loading.
            override fun onPageCommitVisible(view: WebView, url: String) { awaitLayout(token, imageSizes) }
            override fun onPageFinished(view: WebView, url: String) { awaitLayout(token, imageSizes) }
        }
        val script = context.assets.open("novel-reader.js").bufferedReader().use { it.readText() }
        loadDataWithBaseURL(documentBaseUrl, novelDocument(fragment, baseUrl, script, anchor, last,
            vertical, token.toString(), location, preferences, cutoutCss(), imageSizes(),
            offline = offlineProvider != null, offlineCss = offlineCss),
            "text/html", "UTF-8", null)
    }

    /**
     * Evaluates [script] every 100 ms until [onValue] accepts the result, retrying [attempts] times.
     * Stops quietly, or calls [onGone], once [alive] turns false; calls [onTimeout] when attempts run out.
     */
    private fun pollScript(script: () -> String, attempts: Int, alive: () -> Boolean, onValue: (String) -> Boolean,
                           onTimeout: () -> Unit, onGone: () -> Unit = {}, attempt: Int = 0) {
        if (!alive()) { onGone(); return }
        evaluateJavascript(script()) { value ->
            when {
                !alive() -> onGone()
                onValue(value) -> Unit
                attempt < attempts -> postDelayed({
                    pollScript(script, attempts, alive, onValue, onTimeout, onGone, attempt + 1)
                }, 100)
                else -> onTimeout()
            }
        }
    }

    private fun awaitLayout(token: Int, imageSizes: () -> String) = pollScript(
        script = { "window.novelDocumentId === '$token' && window.novelReader && window.novelReader.ready ? ${pageLayoutScript()} : null" },
        attempts = 200,
        alive = { !disposed && token == generation && reportedGeneration != token },
        onValue = { value ->
            value.startsWith("{").also { ready ->
                if (ready) {
                    reportedGeneration = token
                    setColors(colors)
                    report(value, expectedToken = token)
                    watchIllustrations(token, 0, imageSizes)
                }
            }
        },
        onTimeout = { onFailure("Could not lay out this EPUB.") }
    )

    private fun watchIllustrations(token: Int, revision: Int, imageSizes: () -> String) {
        if (disposed || token != generation) return
        evaluateJavascript("window.novelDocumentId === '$token' ? window.novelReader.imageUpdate(${imageSizes()}, $revision) : null") { value ->
            if (disposed || token != generation || !value.startsWith("{")) return@evaluateJavascript
            val update = JSONObject(value)
            update.optJSONObject("position")?.let { report(it.toString(), expectedToken = token) }
            if (update.optBoolean("pending")) {
                postDelayed({ watchIllustrations(token, update.getInt("revision"), imageSizes) }, 150)
            }
        }
    }

    private fun report(value: String, expectedToken: Int = generation, userInitiated: Boolean = false,
                       onLanded: (NovelPosition) -> Unit = {}) {
        if (disposed || expectedToken != generation) return
        runCatching {
            val json = JSONObject(value)
            val docId = json.optString("documentId")
            if (docId.isNotEmpty() && docId != expectedToken.toString()) return
            val seq = json.optLong("stateSeq", 0L)
            if (seq > 0L) {
                if (seq <= lastAcceptedSeq) return
                lastAcceptedSeq = seq
            }
            json.toNovelPosition(width, height)
        }.onSuccess { position ->
            onPosition(position)
            if (userInitiated) onUserScrollPosition(position)
            onLanded(position)
        }.onFailure { onFailure("Could not read the EPUB position.") }
    }

    fun turn(delta: Int, onLanded: (NovelPosition) -> Unit = {}, onBoundary: (Int) -> Unit) {
        val token = generation
        clearUserScrollTracking()
        evaluateJavascript("window.novelReader.turn($delta)") { value ->
            if (disposed || token != generation) return@evaluateJavascript
            val result = runCatching { JSONObject(value) }.getOrNull() ?: return@evaluateJavascript
            if (result.has("boundary")) onBoundary(result.getInt("boundary")) else report(value, expectedToken = token, onLanded = onLanded)
        }
    }

    private fun evaluateAndReport(script: String, onLanded: (NovelPosition) -> Unit = {}) {
        val token = generation
        clearUserScrollTracking()
        evaluateJavascript(script) { value ->
            if (!disposed && token == generation) report(value, expectedToken = token, onLanded = onLanded)
        }
    }

    fun setVertical(vertical: Boolean) {
        evaluateAndReport("window.novelReader.setVertical($vertical)")
    }

    fun setReadingMode(mode: NovelReadingMode) {
        readingMode = mode
        clearUserScrollTracking()
        val token = generation
        val jsMode = if (mode == NovelReadingMode.Scroll) "scroll" else "paged"
        evaluateJavascript("window.novelDocumentId === '$token' && window.novelReader && window.novelReader.ready ? window.novelReader.setReadingMode('$jsMode') : null") { value ->
            if (!disposed && token == generation && value.startsWith("{")) report(value, expectedToken = token)
        }
    }

    fun setTypography(fontSize: Int, lineSpacing: Int) {
        evaluateAndReport("window.novelReader.setTypography(${fontSize.coerceIn(1, 1000)}, ${lineSpacing.coerceIn(1, 1000)})")
    }

    fun setFonts(settings: li.mof.kamigura.NovelSettings) {
        val token = generation
        clearUserScrollTracking()
        allowedFonts = novelFontIds(settings)
        evaluateJavascript("window.novelFontUpdate = null; window.novelReader.setFonts(${novelFontsJson(settings)})" +
            ".then(value => window.novelFontUpdate = value).catch(() => window.novelFontUpdate = {error:true})", null)
        pollScript(
            script = { "window.novelFontUpdate" },
            attempts = 200,
            alive = { !disposed && token == generation },
            onValue = { value ->
                when {
                    value.contains("\"error\"") -> { onFailure("Could not load the novel font."); true }
                    value.startsWith("{") -> { report(value, expectedToken = token); true }
                    else -> false
                }
            },
            onTimeout = { onFailure("Could not load the novel font.") }
        )
    }

    fun setColors(value: NovelReaderColors) {
        colors = value
        setBackgroundColor(value.background)
        // Paint-only update: no reflow, navigation or progress callback.
        evaluateJavascript("window.novelReader && window.novelReader.setColors('${value.backgroundCss}','${value.textCss}')", null)
    }

    fun beginSectionLoad() {
        generation++
        lastAcceptedSeq = 0L
        activeOfflineToken = null
        clearUserScrollTracking()
        stopLoading()
    }

    fun captureFrame(): Bitmap? {
        if (disposed || width <= 0 || height <= 0) return null
        return runCatching {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }
        }.getOrNull()
    }

    fun bookmarkContext(items: List<PersonalToCDto>, callback: (NovelBookmarkContext?) -> Unit) {
        val token = generation
        val paths = JSONArray(items.map { it.bookScrollId })
        evaluateJavascript("window.novelReader && window.novelReader.ready ? window.novelReader.bookmarkContext($paths) : null") { value ->
            if (disposed || token != generation) { callback(null); return@evaluateJavascript }
            callback(runCatching {
                val json = JSONObject(value)
                val visible = json.getJSONArray("visible")
                NovelBookmarkContext(json.getString("anchor"), json.getString("title"),
                    (0 until visible.length()).mapNotNull { items.getOrNull(visible.getInt(it))?.id }.toSet())
            }.getOrNull())
        }
    }

    fun jumpToBookmark(anchor: String?, callback: (String?) -> Unit) {
        val token = generation
        clearUserScrollTracking()
        evaluateJavascript("window.novelReader.jump(${JSONObject.quote(anchor.orEmpty())})") { value ->
            if (disposed || token != generation) { callback("The EPUB section changed."); return@evaluateJavascript }
            val result = runCatching { JSONObject(value) }.getOrNull()
            when {
                result == null -> callback("Could not open this reading position.")
                result.has("error") -> callback(result.getString("error"))
                else -> { report(value, expectedToken = token); callback(null) }
            }
        }
    }

    fun restoreReadingPosition(anchor: String?, location: String?, last: Boolean, onLanded: (NovelPosition) -> Unit) {
        evaluateAndReport(
            "window.novelReader.layout(${JSONObject.quote(anchor.orEmpty())}, $last, ${JSONObject.quote(location.orEmpty())})",
            onLanded
        )
    }

    fun contentsParts(parts: List<String>, callback: (Set<String>?) -> Unit) {
        val token = generation
        evaluateJavascript("window.novelReader && window.novelReader.ready ? window.novelReader.contentsParts(${JSONArray(parts)}) : null") { value ->
            if (disposed || token != generation) { callback(null); return@evaluateJavascript }
            callback(runCatching {
                val array = JSONArray(value)
                (0 until array.length()).map { array.getString(it) }.toSet()
            }.getOrNull())
        }
    }

    fun position(callback: (NovelPosition?) -> Unit) {
        val token = generation
        evaluateJavascript("window.novelReader && window.novelReader.ready ? window.novelReader.state() : null") { value ->
            if (disposed || token != generation) { callback(null); return@evaluateJavascript }
            val position = runCatching {
                val json = JSONObject(value)
                val docId = json.optString("documentId")
                if (docId.isNotEmpty() && docId != token.toString()) return@runCatching null
                json.toNovelPosition(width, height)
            }.getOrNull()
            callback(position)
        }
    }

    fun illustrationAt(point: androidx.compose.ui.geometry.Offset, callback: (String?) -> Unit) {
        val token = generation
        val query = ++illustrationQuery
        val viewportWidth = width; val viewportHeight = height
        fun current() = !disposed && token == generation && query == illustrationQuery &&
            viewportWidth == width && viewportHeight == height
        fun poll() = pollScript(
            script = { "window.novelIllustrationQuery && window.novelIllustrationQuery.id === $query ? window.novelIllustrationQuery.images : null" },
            attempts = 110,
            alive = ::current,
            onValue = { value ->
                value.startsWith("[").also { ready ->
                    if (ready) callback(runCatching {
                        novelIllustrationAt(JSONArray(value).toNovelIllustrations(), point, width, height)
                    }.getOrNull())
                }
            },
            onTimeout = { callback(null) },
            onGone = { callback(null) }
        )
        evaluateJavascript("window.novelIllustrationQuery = {id:$query}; " +
            "Promise.resolve(window.novelReader && window.novelReader.ready ? window.novelReader.prepareIllustrations() : [])" +
            ".then(images => { if (window.novelIllustrationQuery?.id === $query) window.novelIllustrationQuery.images = images; })" +
            ".catch(() => { if (window.novelIllustrationQuery?.id === $query) window.novelIllustrationQuery.images = []; })") {
            if (current()) poll() else callback(null)
        }
    }

    fun dispose() {
        disposed = true
        generation++
        activeOfflineToken = null
        clearUserScrollTracking()
        pendingReflow?.let(::removeCallbacks)
        stopLoading()
        destroy()
    }
}

private fun NovelPageInsets.json() = JSONObject().put("left", left).put("top", top)
    .put("right", right).put("bottom", bottom).toString()

private fun JSONObject.normalizedRect(): Rect? {
    val bounds = listOf("left", "top", "right", "bottom").map { getDouble(it).toFloat() }
    val (left, top, right, bottom) = bounds
    if (bounds.any { !it.isFinite() || it !in 0f..1f } || left >= right || top >= bottom) return null
    return Rect(left, top, right, bottom)
}

private fun JSONObject.toNovelPosition(width: Int, height: Int): NovelPosition {
    val items = optJSONArray("links")
    val links = (0 until (items?.length() ?: 0)).mapNotNull { index -> runCatching {
        val link = items!!.getJSONObject(index)
        val bounds = link.normalizedRect() ?: return@runCatching null
        val kamiguraPage = link.optString(KamiguraPageAttribute).takeUnless { !link.has(KamiguraPageAttribute) || link.isNull(KamiguraPageAttribute) }
        val page = kamiguraPage ?: link.optString("page").takeUnless { !link.has("page") || link.isNull("page") }
        val part = if (kamiguraPage != null) {
            link.optString(KamiguraPartAttribute).takeUnless { !link.has(KamiguraPartAttribute) || link.isNull(KamiguraPartAttribute) }
                ?: link.optString("part").takeUnless { !link.has("part") || link.isNull("part") }
        } else {
            link.optString("part").takeUnless { !link.has("part") || link.isNull("part") }
                ?: link.optString(KamiguraPartAttribute).takeUnless { !link.has(KamiguraPartAttribute) || link.isNull(KamiguraPartAttribute) }
        }
        NovelLinkRegion(bounds,
            page,
            part,
            link.optString("href").takeUnless { !link.has("href") || link.isNull("href") }, link.optBoolean("note"))
    }.getOrNull() }
    val screen = getInt("screen")
    val count = getInt("count")
    val mode = if (optString("readingMode") == "scroll") NovelReadingMode.Scroll else NovelReadingMode.Paged
    val scrollAtStart = optBoolean("scrollAtStart", screen <= 0)
    val scrollAtEnd = optBoolean("scrollAtEnd", screen >= count - 1)
    val scrollOffsetPx = optDouble("scrollOffsetPx", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f
    val scrollMaxPx = optDouble("scrollMaxPx", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f
    val stateSeq = optLong("stateSeq", 0L)
    return NovelPosition(
        screen = screen,
        count = count,
        vertical = getBoolean("vertical"),
        anchor = getString("anchor"),
        location = optString("location").takeIf { it.isNotBlank() && it != "null" },
        links = links,
        viewportWidthPx = width,
        viewportHeightPx = height,
        readingMode = mode,
        scrollAtStart = scrollAtStart,
        scrollAtEnd = scrollAtEnd,
        scrollOffsetPx = scrollOffsetPx,
        scrollMaxPx = scrollMaxPx,
        stateSeq = stateSeq
    )
}

private fun JSONArray.toNovelIllustrations(): List<NovelIllustration> = (0 until length()).mapNotNull { index -> runCatching {
        val image = getJSONObject(index)
        val bounds = image.normalizedRect() ?: return@runCatching null
        val polygon = image.optJSONArray("points")
        val points = if (polygon == null) emptyList() else (0 until polygon.length()).map { i ->
            val pair = polygon.getJSONArray(i)
            androidx.compose.ui.geometry.Offset(pair.getDouble(0).toFloat(), pair.getDouble(1).toFloat())
        }.also { vertices ->
            require(vertices.size in 3..64 && vertices.all { it.x.isFinite() && it.y.isFinite() && it.x in 0f..1f && it.y in 0f..1f })
        }
        NovelIllustration(bounds, image.getString("url"), points)
    }.getOrNull() }
