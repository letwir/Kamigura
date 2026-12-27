package li.mof.kamigura.download

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.serialization.Serializable
import li.mof.kamigura.BookChapterItemDto
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.zip.ZipFile

/** Persistable handle, not a live ZIP or WebView. Page numbers are zero-based spine indices. */
@Serializable
data class OfflineNovelBook(
    val archivePath: String,
    val spinePaths: List<String>,
    val tocEntries: List<BookChapterItemDto> = emptyList(),
    val coverEntryPath: String? = null,
    val serverPageMapVerified: Boolean = false,
)

data class OfflineNovelResource(
    val bytes: ByteArray,
    val mimeType: String,
)

data class OfflineNovelSection(
    val html: String,
    val css: String,
)

internal object OfflineNovelEpub {
    fun inspect(
        zip: ZipFile,
        file: File,
        expectedPageCount: Int = 0,
        budget: EpubInspectionBudget = EpubInspectionBudget(zip),
    ): OfflineNovelBook {
        val container = readEpubXml(zip, "META-INF/container.xml", budget = budget)
        val rootfile =
            container.children.firstOrNull { it.name == "rootfiles" }?.children?.firstOrNull {
                it.name == "rootfile" && it.attributes["media-type"] == "application/oebps-package+xml"
            } ?: unsupportedEpub()
        val opfPath = resolveEpubEntry("", rootfile.attributes["full-path"].orEmpty())
        val opf = readEpubXml(zip, opfPath, budget = budget)
        if (opf.name != "package") unsupportedEpub()
        val items =
            opf.children
                .singleOrNull { it.name == "manifest" }
                ?.children
                ?.filter { it.name == "item" } ?: unsupportedEpub()
        val byId = items.associateBy { it.attributes["id"].orEmpty() }
        if (byId.size != items.size || "" in byId) unsupportedEpub()
        val spine = opf.children.singleOrNull { it.name == "spine" } ?: unsupportedEpub()
        val references = spine.children.filter { it.name == "itemref" }
        if (references.isEmpty()) unsupportedEpub("empty-spine")
        if (references.size > MaxEpubSpineItems) unsupportedEpub("spine_too_large")
        val paths =
            references.map {
                val item = byId[it.attributes["idref"]] ?: unsupportedEpub("missing-spine-item")
                val mediaType =
                    item.attributes["media-type"]
                        .orEmpty()
                        .substringBefore(';')
                        .trim()
                        .lowercase(java.util.Locale.ROOT)
                if (mediaType !in SpineHtmlMediaTypes) unsupportedEpub("unsupported-spine-media-type:$mediaType")
                resolveEpubEntry(opfPath, item.attributes["href"].orEmpty()).also { path ->
                    if (zip.getEntry(path)?.isDirectory != false) unsupportedEpub("missing-or-dir-spine:$path")
                }
            }
        val coverId =
            opf.children
                .firstOrNull { it.name == "metadata" }
                ?.children
                ?.firstOrNull {
                    it.name == "meta" && it.attributes["name"] == "cover"
                }?.attributes
                ?.get("content")
        val cover =
            items.firstOrNull { "cover-image" in it.attributes["properties"].orEmpty().split(' ') }
                ?: byId[coverId]
        val coverPath =
            cover?.let { item ->
                val coverMediaType =
                    item.attributes["media-type"]
                        .orEmpty()
                        .substringBefore(';')
                        .trim()
                        .lowercase(java.util.Locale.ROOT)
                val href = item.attributes["href"].orEmpty()
                val extension =
                    href
                        .substringBefore('#')
                        .substringBefore('?')
                        .substringAfterLast('.', "")
                        .lowercase(java.util.Locale.ROOT)
                if (coverMediaType.startsWith("image/") && extension in CoverImageExtensions) {
                    resolveEpubEntry(opfPath, href)
                } else {
                    null
                }
            }
        var book =
            OfflineNovelBook(
                file.absolutePath,
                paths,
                coverEntryPath = coverPath,
                serverPageMapVerified = expectedPageCount > 0 && expectedPageCount == paths.size,
            )
        val nav = items.firstOrNull { "nav" in it.attributes["properties"].orEmpty().split(' ') }
        val toc =
            nav
                ?.let {
                    val path = resolveEpubEntry(opfPath, it.attributes["href"].orEmpty())
                    val doc = readEpubXml(zip, path, true, budget)
                    val node =
                        doc.descendants().firstOrNull { n ->
                            n.name == "nav" &&
                                n.attributes.entries.any { (key, value) -> key.substringAfter(':') == "type" && "toc" in value.split(' ') }
                        }
                    node?.let { n -> navItems(n.children, path, paths) }
                }.orEmpty()
                .ifEmpty {
                    val ncx =
                        byId[spine.attributes["toc"]] ?: items.firstOrNull {
                            it.attributes["media-type"] == "application/x-dtbncx+xml"
                        }
                    ncx
                        ?.let {
                            val path = resolveEpubEntry(opfPath, it.attributes["href"].orEmpty())
                            val doc = readEpubXml(zip, path, budget = budget, allowNcxDoctype = true)
                            doc.children.firstOrNull { n -> n.name == "navMap" }?.let { n -> ncxItems(n, path, paths) }
                        }.orEmpty()
                }
        book = book.copy(tocEntries = toc)
        // Inspect every section now; fallback cannot restart the byte or XML budget.
        // Sections share one admitted-resource set and sanitized CSS cache: a stylesheet or
        // font linked by every section is validated once instead of re-read against the budget.
        val provider = OfflineNovelResourceProvider(book)
        val admitted = HashSet<String>()
        val cssCache = CssSanitizeCache()
        val inspectedPaths = HashSet<String>()
        paths.indices.forEach { index ->
            if (inspectedPaths.add(paths[index])) {
                provider.section(zip, index, budget, admitted = admitted, cssCache = cssCache)
            }
        }
        coverPath?.takeIf { it !in admitted }?.let { provider.resource(zip, it, budget, EpubImagePixelBudget()) }
        return book
    }

    private fun navItems(
        nodes: List<EpubXmlNode>,
        path: String,
        spine: List<String>,
    ): List<BookChapterItemDto> =
        nodes.flatMap { node ->
            if (node.name == "li") {
                val link = node.children.firstOrNull { it.name == "a" || it.name == "span" }
                val target = link?.attributes?.get("href")?.let { internalTarget(path, it, spine) }
                val children = navItems(node.children.filter { it !== link }, path, spine)
                if (target != null) {
                    listOf(BookChapterItemDto(link?.plainText().orEmpty().trim(), target.second, target.first, children))
                } else {
                    children
                }
            } else {
                navItems(node.children, path, spine)
            }
        }

    private fun ncxItems(
        node: EpubXmlNode,
        path: String,
        spine: List<String>,
    ): List<BookChapterItemDto> =
        node.children.filter { it.name == "navPoint" }.flatMap { point ->
            val children = ncxItems(point, path, spine)
            val target =
                point.children
                    .firstOrNull { it.name == "content" }
                    ?.attributes
                    ?.get("src")
                    ?.let { internalTarget(path, it, spine) }
            if (target == null) {
                children
            } else {
                listOf(
                    BookChapterItemDto(
                        point.children
                            .firstOrNull { it.name == "navLabel" }
                            ?.plainText()
                            .orEmpty()
                            .trim(),
                        target.second,
                        target.first,
                        children,
                    ),
                )
            }
        }
}

private fun EpubXmlNode.descendants(): Sequence<EpubXmlNode> =
    sequence {
        yield(this@descendants)
        children.forEach { yieldAll(it.descendants()) }
    }

private fun EpubXmlNode.plainText(): String =
    content.joinToString("") {
        if (it is EpubXmlNode) it.plainText() else it.toString()
    }

private fun escapeEpub(value: String): String =
    value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

private fun internalTarget(
    base: String,
    href: String,
    spine: List<String>,
): Pair<Int, String>? =
    try {
        val uri = URI(href)
        if (uri.isAbsolute || uri.rawAuthority != null || uri.rawQuery != null) {
            null
        } else {
            val path = if (uri.rawPath.isNullOrEmpty()) base else resolveEpubEntry(base, uri.rawPath)
            val page = spine.indexOf(path)
            if (page < 0) null else page to uri.fragment.orEmpty()
        }
    } catch (_: Exception) {
        null
    }

/** One tracker per spine section, including resources subsequently intercepted by the renderer. */
class EpubImagePixelBudget {
    private var pixels = 0L
    private val admitted = HashSet<String>()

    @Synchronized fun charge(
        key: String,
        width: Int,
        height: Int,
    ) {
        if (width <= 0 || height <= 0) unsupportedEpub()
        val add = width.toLong() * height
        if (add <= 0L || add > 16_000_000L) unsupportedEpub()
        if (key in admitted) return
        if (pixels + add > 64_000_000L) unsupportedEpub()
        admitted.add(key)
        pixels += add
    }
}

/** Never decode full-size untrusted bitmaps before bounds admission. */
object OfflineEpubImageAdmission {
    fun sampleSize(
        width: Int,
        height: Int,
    ): Int {
        if (width <= 0 || height <= 0) unsupportedEpub()
        var sample = 1
        while (((width.toLong() + sample - 1) / sample) * ((height.toLong() + sample - 1) / sample) > 16_000_000) sample *= 2
        return sample
    }

    fun admit(
        bytes: ByteArray,
        key: String,
        pixels: EpubImagePixelBudget,
    ): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) unsupportedEpub()
        val sample = sampleSize(bounds.outWidth, bounds.outHeight)
        if (sample == 1) {
            pixels.charge(key, bounds.outWidth, bounds.outHeight)
            return bytes
        }
        val bitmap =
            BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: unsupportedEpub()
        return try {
            pixels.charge(key, bitmap.width, bitmap.height)
            ByteArrayOutputStream().use {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) unsupportedEpub()
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}

private val SpineHtmlMediaTypes = setOf("application/xhtml+xml", "text/html")
private val CoverImageExtensions = setOf("svg", "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif")
private const val MaxSectionCssChars = 4 * 1024 * 1024
private const val MaxCssCacheChars = 16 * 1024 * 1024
private const val MaxCssSelectorsPerRule = 256
private val ForbiddenCssValueRegex = Regex("(?i)(expression|javascript|vbscript|data:|https?:|filter|behavior|binding)")
private val SafeCssSelectorRegex = Regex("[a-zA-Z0-9_ .#,:*+~>()\\[\\]=\"'|^-]+")
private val CssUrlStartRegex = Regex("(?i)url\\(")
private val CssUrlRegex = Regex("(?i)url\\(\\s*(['\"]?)([^)'\"\\r\\n]*)\\1\\s*\\)")
private val FontFaceStyleRegex = Regex("(?i)^(normal|italic|oblique(\\s+-?\\d+(\\.\\d+)?deg(\\s+-?\\d+(\\.\\d+)?deg)?)?)$")
private val FontFaceWeightRegex = Regex("(?i)^(normal|bold|\\d{1,4}(\\s+\\d{1,4})?)$")
private val FontFaceDisplayValues = setOf("auto", "block", "swap", "fallback", "optional")
private val FontFaceSrcItemRegex =
    Regex(
        """(?i)^url\(\s*(?:"([^"\\<>]+)"|'([^'\\<>]+)'|([^'"()\s\\<>]+))\s*\)(?:\s+format\(\s*(?:"(woff2|woff|truetype|opentype)"|'(woff2|woff|truetype|opentype)'|(woff2|woff|truetype|opentype))\s*\))?$""",
    )

private fun stripCssComments(text: String): String {
    var open = text.indexOf("/*")
    if (open < 0) return text
    val out = StringBuilder(text.length)
    var pos = 0
    while (open >= 0) {
        out.append(text, pos, open)
        val close = text.indexOf("*/", open + 2)
        if (close < 0) return out.toString()
        out.append(' ')
        pos = close + 2
        open = text.indexOf("/*", pos)
    }
    out.append(text, pos, text.length)
    return out.toString()
}

private fun hasBalancedQuotes(text: String): Boolean {
    var quote: Char? = null
    for (ch in text) {
        if (quote == null) {
            if (ch == '\'' || ch == '"') quote = ch
        } else if (ch == quote) {
            quote = null
        }
    }
    return quote == null
}

/** Pure allowlisted CSS; no escaped identifiers, imports, filters or active/remote URLs survive. */
fun sanitizeOfflineEpubCss(
    css: String,
    resourceUrl: (String) -> String? = { null },
): String = sanitizeOfflineEpubCssInternal(css, failOnLimit = false, resourceUrl = resourceUrl)

private fun sanitizeOfflineEpubCssInternal(
    css: String,
    failOnLimit: Boolean,
    resourceUrl: (String) -> String?,
): String {
    val clean = stripCssComments(css.removePrefix("\uFEFF")).substringBefore("/*")

    fun skipQuoted(
        text: String,
        start: Int,
    ): Int {
        val quote = text[start]
        var i = start + 1
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\\') {
                i += 2
            } else if (ch == quote) {
                return i + 1
            } else {
                i++
            }
        }
        return text.length
    }

    fun skipBlock(
        text: String,
        start: Int,
    ): Int {
        var depth = 0
        var i = start
        while (i < text.length) {
            when (text[i]) {
                '\'', '"' -> {
                    i = skipQuoted(text, i)
                }

                '{' -> {
                    depth++
                    i++
                }

                '}' -> {
                    depth--
                    i++
                    if (depth == 0) return i
                }

                else -> {
                    i++
                }
            }
        }
        return -1
    }

    fun splitTopLevel(
        text: String,
        delimiter: Char,
    ): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        var parenDepth = 0
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '\'', '"' -> {
                    i = skipQuoted(text, i)
                }

                '(' -> {
                    parenDepth++
                    i++
                }

                ')' -> {
                    if (parenDepth > 0) parenDepth--
                    i++
                }

                delimiter -> {
                    if (parenDepth == 0) {
                        parts += text.substring(start, i)
                        start = i + 1
                    }
                    i++
                }

                else -> {
                    i++
                }
            }
        }
        parts += text.substring(start)
        return parts
    }

    fun resolveSafeUrl(rawPath: String): String? {
        if ('\\' in rawPath || '<' in rawPath || '>' in rawPath || ForbiddenCssValueRegex.containsMatchIn(rawPath)) return null
        val resolved =
            try {
                resourceUrl(rawPath)
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: return null
        if (resolved.isEmpty() || '\\' in resolved || '<' in resolved || '>' in resolved ||
            '"' in resolved || '\'' in resolved || resolved.any { it.code < 32 }
        ) {
            return null
        }
        return resolved
    }

    fun declarations(text: String): String =
        splitTopLevel(text, ';')
            .mapNotNull { declaration ->
                if ('\\' in declaration || '<' in declaration || '>' in declaration || '@' in declaration ||
                    "/*" in declaration || "*/" in declaration || !hasBalancedQuotes(declaration)
                ) {
                    return@mapNotNull null
                }
                val colon = declaration.indexOf(':')
                if (colon < 0) return@mapNotNull null
                val property = declaration.substring(0, colon).trim().lowercase(java.util.Locale.ROOT)
                var value = declaration.substring(colon + 1).trim()
                if (property !in EpubCssProperties || value.isEmpty() ||
                    ForbiddenCssValueRegex.containsMatchIn(value)
                ) {
                    return@mapNotNull null
                }
                val urlCount = CssUrlStartRegex.findAll(value).count()
                if (urlCount > 1) return@mapNotNull null
                if (urlCount == 1) {
                    var matched = false
                    var rejected = false
                    value =
                        CssUrlRegex.replace(value) {
                            matched = true
                            val resolved = resolveSafeUrl(it.groupValues[2].trim())
                            if (resolved == null) {
                                rejected = true
                                ""
                            } else {
                                "url(\"${escapeEpub(resolved)}\")"
                            }
                        }
                    if (!matched || rejected) return@mapNotNull null
                }
                if (value.any { it == '{' || it == '}' || it.code < 32 } ||
                    CssUrlStartRegex.findAll(value).count() > 1
                ) {
                    null
                } else {
                    "$property:$value"
                }
            }.joinToString(";")

    fun fontFaceDeclarations(text: String): String? {
        if ('{' in text || '}' in text) return null
        var hasSrc = false
        val out =
            splitTopLevel(text, ';').mapNotNull { declaration ->
                if ('\\' in declaration || '<' in declaration || '>' in declaration || '@' in declaration ||
                    "/*" in declaration || "*/" in declaration || !hasBalancedQuotes(declaration)
                ) {
                    return@mapNotNull null
                }
                val colon = declaration.indexOf(':')
                if (colon < 0) return@mapNotNull null
                val property = declaration.substring(0, colon).trim().lowercase(java.util.Locale.ROOT)
                val value = declaration.substring(colon + 1).trim()
                if (value.isEmpty() || value.any { it == '{' || it == '}' || it.code < 32 }) return@mapNotNull null
                when (property) {
                    "font-family" -> {
                        if ('(' in value || ')' in value || ';' in value ||
                            !hasBalancedQuotes(value) ||
                            ForbiddenCssValueRegex.containsMatchIn(value)
                        ) {
                            null
                        } else {
                            "font-family:$value"
                        }
                    }

                    "font-style" -> {
                        value.takeIf { FontFaceStyleRegex.matches(it) }?.let { "font-style:$it" }
                    }

                    "font-weight" -> {
                        value.takeIf { FontFaceWeightRegex.matches(it) }?.let { "font-weight:$it" }
                    }

                    "font-display" -> {
                        value
                            .lowercase(java.util.Locale.ROOT)
                            .takeIf { it in FontFaceDisplayValues }
                            ?.let { "font-display:$it" }
                    }

                    "src" -> {
                        val sources =
                            splitTopLevel(value, ',').mapNotNull { item ->
                                val trimmed = item.trim()
                                val match = FontFaceSrcItemRegex.matchEntire(trimmed) ?: return@mapNotNull null
                                val rawPath =
                                    (match.groupValues[1].ifEmpty { match.groupValues[2] }.ifEmpty { match.groupValues[3] }).trim()
                                val resolved = resolveSafeUrl(rawPath) ?: return@mapNotNull null
                                val fmt =
                                    (match.groupValues[4].ifEmpty { match.groupValues[5] }.ifEmpty { match.groupValues[6] })
                                        .lowercase(java.util.Locale.ROOT)
                                if (fmt.isEmpty()) {
                                    "url(\"${escapeEpub(resolved)}\")"
                                } else {
                                    "url(\"${escapeEpub(resolved)}\") format(\"$fmt\")"
                                }
                            }
                        if (sources.isEmpty()) {
                            null
                        } else {
                            hasSrc = true
                            "src:${sources.joinToString(",")}"
                        }
                    }

                    else -> {
                        null
                    }
                }
            }
        return if (hasSrc && out.isNotEmpty()) out.joinToString(";") else null
    }

    if ('{' !in clean && '}' !in clean && '@' !in clean) {
        val inline = declarations(clean)
        if (inline.length > MaxSectionCssChars) {
            if (failOnLimit) unsupportedEpub("css-size-limit")
            return ""
        }
        return inline
    }

    val rules = StringBuilder()

    fun appendRule(rule: String): Boolean {
        val separator = if (rules.isEmpty()) 0 else 1
        if (rules.length.toLong() + separator + rule.length > MaxSectionCssChars) {
            if (failOnLimit) unsupportedEpub("css-size-limit")
            return false
        }
        if (separator > 0) rules.append('\n')
        rules.append(rule)
        return true
    }

    var i = 0
    while (i < clean.length) {
        while (i < clean.length && clean[i].isWhitespace()) i++
        if (i >= clean.length) break
        if (clean[i] == '@') {
            val kwStart = i + 1
            var kwEnd = kwStart
            while (kwEnd < clean.length && (clean[kwEnd].isLetterOrDigit() || clean[kwEnd] == '-')) kwEnd++
            val keyword = clean.substring(kwStart, kwEnd).lowercase(java.util.Locale.ROOT)
            var j = kwEnd
            while (j < clean.length && clean[j] != ';' && clean[j] != '{') {
                j = if (clean[j] == '\'' || clean[j] == '"') skipQuoted(clean, j) else j + 1
            }
            if (j >= clean.length) break
            if (clean[j] == ';') {
                // Skip statement at-rules (@charset, @namespace, @import, etc.).
                i = j + 1
            } else {
                val prelude = clean.substring(kwEnd, j).trim()
                val blockEnd = skipBlock(clean, j)
                if (blockEnd < 0) break
                if (keyword == "font-face" && prelude.isEmpty() && blockEnd > j + 1 && clean[blockEnd - 1] == '}') {
                    val body = fontFaceDeclarations(clean.substring(j + 1, blockEnd - 1))
                    if (body != null && !appendRule("@font-face{$body}")) break
                }
                i = blockEnd
            }
        } else {
            val start = i
            var j = i
            while (j < clean.length && clean[j] != '{' && clean[j] != ';' && clean[j] != '}') {
                j = if (clean[j] == '\'' || clean[j] == '"') skipQuoted(clean, j) else j + 1
            }
            if (j >= clean.length) break
            if (clean[j] != '{') {
                i = j + 1
                continue
            }
            val blockEnd = skipBlock(clean, j)
            if (blockEnd < 0 || blockEnd <= j + 1 || clean[blockEnd - 1] != '}') break
            val selector = clean.substring(start, j).trim().replace(Regex("\\s+"), " ")
            val body = clean.substring(j + 1, blockEnd - 1)
            if ('\\' !in selector && '<' !in selector && '@' !in selector &&
                '{' !in body && '}' !in body && SafeCssSelectorRegex.matches(selector)
            ) {
                val scopedSelector = scopeOfflineEpubCssSelector(selector)
                if (scopedSelector != null) {
                    val sanitized = declarations(body)
                    if (sanitized.isNotBlank() && !appendRule("$scopedSelector{$sanitized}")) break
                }
            }
            i = blockEnd
        }
    }
    return rules.toString()
}

private fun isCssIdentChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-'

private fun scopeOfflineEpubCssSelector(selector: String): String? {
    if ("/*" in selector || "*/" in selector) return null
    val rawItems = mutableListOf<String>()
    var start = 0
    var parenDepth = 0
    var bracketDepth = 0
    var quote: Char? = null
    var i = 0
    while (i < selector.length) {
        val ch = selector[i]
        if (quote != null) {
            if (ch == quote) quote = null
            i++
            continue
        }
        when (ch) {
            '\'', '"' -> quote = ch
            '(' -> parenDepth++
            ')' -> {
                if (parenDepth == 0) return null
                parenDepth--
            }
            '[' -> bracketDepth++
            ']' -> {
                if (bracketDepth == 0) return null
                bracketDepth--
            }
            ',' -> {
                if (parenDepth == 0 && bracketDepth == 0) {
                    if (rawItems.size >= MaxCssSelectorsPerRule) return null
                    rawItems += selector.substring(start, i)
                    start = i + 1
                }
            }
        }
        i++
    }
    if (quote != null || parenDepth != 0 || bracketDepth != 0) return null
    if (rawItems.size >= MaxCssSelectorsPerRule) return null
    rawItems += selector.substring(start)

    fun consumeCompoundSuffix(
        text: String,
        from: Int,
    ): Int {
        var pos = from
        var pDepth = 0
        var bDepth = 0
        var q: Char? = null
        while (pos < text.length) {
            val ch = text[pos]
            if (q != null) {
                if (ch == q) q = null
                pos++
                continue
            }
            if (pDepth == 0 && bDepth == 0 && (ch.isWhitespace() || ch == '>' || ch == '+' || ch == '~')) {
                break
            }
            when (ch) {
                '\'', '"' -> q = ch
                '(' -> pDepth++
                ')' -> if (pDepth > 0) pDepth--
                '[' -> bDepth++
                ']' -> if (bDepth > 0) bDepth--
            }
            pos++
        }
        return pos
    }

    fun matchesKeywordAt(
        text: String,
        index: Int,
        keyword: String,
    ): Boolean =
        text.regionMatches(index, keyword, 0, keyword.length, ignoreCase = true) &&
            (index + keyword.length == text.length || !isCssIdentChar(text[index + keyword.length]))

    val scopedItems =
        rawItems.mapNotNull { raw ->
            val item = raw.trim()
            if (item.isEmpty()) return@mapNotNull null
            if (item.first() in setOf('>', '+', '~') || item.last() in setOf('>', '+', '~')) return@mapNotNull null

            val rootKeywordLen =
                when {
                    matchesKeywordAt(item, 0, "html") -> 4
                    matchesKeywordAt(item, 0, ":root") -> 5
                    else -> 0
                }
            if (rootKeywordLen > 0) {
                val q1End = consumeCompoundSuffix(item, rootKeywordLen)
                val q1 = item.substring(rootKeywordLen, q1End)
                var pos = q1End
                while (pos < item.length && item[pos].isWhitespace()) pos++
                val hadWhitespace = pos > q1End
                val hasChildCombinator = pos < item.length && item[pos] == '>'
                if (hasChildCombinator) {
                    pos++
                    while (pos < item.length && item[pos].isWhitespace()) pos++
                }
                if ((hasChildCombinator || (hadWhitespace && pos < item.length && item[pos] !in setOf('+', '~'))) &&
                    matchesKeywordAt(item, pos, "body")
                ) {
                    val rest = item.substring(pos + 4)
                    ".book-content > div$q1 > div$rest"
                } else {
                    val rest = item.substring(rootKeywordLen)
                    ".book-content > div$rest"
                }
            } else if (matchesKeywordAt(item, 0, "body")) {
                val rest = item.substring(4)
                ".book-content > div > div$rest"
            } else {
                ".book-content $item"
            }
        }
    return scopedItems.takeIf { it.isNotEmpty() }?.joinToString(", ")
}

private val EpubCssProperties =
    setOf(
        "writing-mode",
        "-webkit-writing-mode",
        "text-orientation",
        "direction",
        "font-family",
        "font-size",
        "font-style",
        "font-weight",
        "font-variant",
        "line-height",
        "letter-spacing",
        "word-spacing",
        "text-align",
        "text-indent",
        "text-decoration",
        "text-transform",
        "white-space",
        "word-break",
        "overflow-wrap",
        "color",
        "background-color",
        "margin",
        "margin-top",
        "margin-bottom",
        "margin-left",
        "margin-right",
        "padding",
        "padding-top",
        "padding-bottom",
        "padding-left",
        "padding-right",
        "width",
        "height",
        "max-width",
        "max-height",
        "min-width",
        "min-height",
        "display",
        "vertical-align",
        "border",
        "border-width",
        "border-style",
        "border-color",
        "border-collapse",
        "border-spacing",
        "list-style-type",
        "list-style-position",
        "break-before",
        "break-after",
        "page-break-before",
        "page-break-after",
        "ruby-position",
        "float",
        "clear",
        "object-fit",
        "opacity",
    )

private val ReservedNovelElementIds = setOf("novel-viewport", "novel-slot-fonts")

/** SVG is serialized through exactly the same allowlist for inline and standalone resources. */
internal fun sanitizeEpubSvg(
    root: EpubXmlNode,
    resolve: (String) -> String?,
): String {
    var elements = 0

    fun validate(
        node: EpubXmlNode,
        depth: Int,
    ) {
        if (++elements > 2000 || depth > 32) unsupportedEpub()
        node.children.forEach { validate(it, depth + 1) }
    }
    validate(root, 1)
    val tags =
        setOf("svg", "g", "image", "rect", "circle", "ellipse", "line", "polyline", "polygon", "path", "text", "tspan", "title", "desc")
    val attributes =
        setOf(
            "x",
            "y",
            "x1",
            "y1",
            "x2",
            "y2",
            "cx",
            "cy",
            "r",
            "rx",
            "ry",
            "width",
            "height",
            "viewBox",
            "preserveAspectRatio",
            "d",
            "points",
            "fill",
            "stroke",
            "stroke-width",
            "stroke-linecap",
            "stroke-linejoin",
            "fill-rule",
            "opacity",
            "fill-opacity",
            "stroke-opacity",
            "transform",
            "font-size",
            "text-anchor",
            "dx",
            "dy",
        )

    fun render(
        node: EpubXmlNode,
        depth: Int,
    ): String {
        if (node.name !in tags) return ""
        val attrs =
            node.attributes
                .mapNotNull { (key, value) ->
                    when {
                        node.name == "image" && key in setOf("href", "xlink:href") -> {
                            resolve(value)?.let { "href=\"${escapeEpub(it)}\"" }
                        }

                        key in attributes && !Regex("(?i)(url\\s*\\(|[\\\\<>]|javascript:|vbscript:|data:|https?:)").containsMatchIn(value) -> {
                            "$key=\"${escapeEpub(value)}\""
                        }

                        else -> {
                            null
                        }
                    }
                }.joinToString(" ")
        val body =
            node.content.joinToString("") {
                if (it is EpubXmlNode) render(it, depth + 1) else escapeEpub(it.toString())
            }
        return "<${node.name}${if (node.name == "svg") " xmlns=\"http://www.w3.org/2000/svg\"" else ""} $attrs>$body</${node.name}>"
    }
    return render(root, 1)
}

internal class CssSanitizeCache(
    private val maxTotalChars: Int = MaxCssCacheChars,
) {
    private val entries = HashMap<String, String>()
    private var totalChars = 0

    fun getOrCompute(
        key: String,
        compute: () -> String,
    ): String {
        entries[key]?.let { return it }
        val computed = compute()
        if (totalChars.toLong() + computed.length <= maxTotalChars) {
            entries[key] = computed
            totalChars += computed.length
        }
        return computed
    }
}

/** Callers must serve only these bytes, never raw ZIP contents. External schemes are never admitted. */
class OfflineNovelResourceProvider(
    val book: OfflineNovelBook,
) {
    fun section(
        index: Int,
        resourceUrl: (String) -> String = { it },
        ensureActive: () -> Unit = {},
    ): OfflineNovelSection = ZipFile(book.archivePath).use { section(it, index, EpubInspectionBudget(it, ensureActive), resourceUrl) }

    internal fun section(
        zip: ZipFile,
        index: Int,
        budget: EpubInspectionBudget,
        resourceUrl: (String) -> String = { it },
        admitted: MutableSet<String> = HashSet(),
        cssCache: CssSanitizeCache = CssSanitizeCache(),
    ): OfflineNovelSection {
        val path = book.spinePaths.getOrNull(index) ?: unsupportedEpub()
        val document = readEpubXml(zip, path, true, budget)
        if (document.name != "html") unsupportedEpub()
        val pixels = EpubImagePixelBudget()

        fun resolve(reference: String): String? {
            val entry =
                try {
                    resolveEpubEntry(path, reference)
                } catch (_: UnsupportedOfflineFormatException) {
                    return null
                }
            val zipEntry = zip.getEntry(entry) ?: return null
            if (zipEntry.isDirectory) unsupportedEpub("directory-resource:$entry")
            if (entry !in admitted) {
                resource(zip, entry, budget, pixels)
                admitted.add(entry)
            }
            return resourceUrl(entry)
        }
        var cssLinks = 0
        val seenCssPaths = HashSet<String>()
        val css = StringBuilder()
        var totalCssChars = 0

        fun chargeCss(chars: Int) {
            if (chars <= 0) return
            if (totalCssChars.toLong() + chars > MaxSectionCssChars) unsupportedEpub("section-css-limit")
            totalCssChars += chars
        }

        fun appendCss(chunk: String) {
            if (chunk.isEmpty()) return
            chargeCss(chunk.length + 1)
            css.append(chunk).append('\n')
        }

        document.children.firstOrNull { it.name == "head" }?.children?.forEach {
            when (it.name) {
                "style" -> {
                    appendCss(sanitizeOfflineEpubCssInternal(it.plainText(), failOnLimit = true, resourceUrl = ::resolve))
                }

                "link" -> {
                    if (it.attributes["rel"]
                            .orEmpty()
                            .split(Regex("\\s+"))
                            .any { rel -> rel.equals("stylesheet", ignoreCase = true) }
                    ) {
                        if (++cssLinks > 64) unsupportedEpub("too-many-stylesheets")
                        val cssPath = resolveEpubEntry(path, it.attributes["href"].orEmpty())
                        val cssEntry = zip.getEntry(cssPath) ?: return@forEach
                        if (cssEntry.isDirectory) unsupportedEpub("directory-stylesheet:$cssPath")
                        if (!seenCssPaths.add(cssPath)) return@forEach
                        val sanitized =
                            cssCache.getOrCompute(cssPath) {
                                sanitizeOfflineEpubCssInternal(budget.readCss(cssPath), failOnLimit = true) { ref ->
                                    val entry = resolveEpubEntry(cssPath, ref)
                                    val resEntry = zip.getEntry(entry) ?: return@sanitizeOfflineEpubCssInternal null
                                    if (resEntry.isDirectory) unsupportedEpub("directory-css-resource:$entry")
                                    if (entry !in admitted) {
                                        resource(zip, entry, budget, pixels)
                                        admitted.add(entry)
                                    }
                                    resourceUrl(entry)
                                }
                            }
                        appendCss(sanitized)
                    }
                }
            }
        }
        val blocked =
            setOf(
                "script",
                "iframe",
                "object",
                "embed",
                "applet",
                "base",
                "meta",
                "form",
                "foreignobject",
                "input",
                "button",
                "textarea",
                "select",
                "video",
                "audio",
                "canvas",
                "math",
                "link",
            )
        val safe =
            setOf(
                "div",
                "span",
                "p",
                "a",
                "img",
                "br",
                "hr",
                "h1",
                "h2",
                "h3",
                "h4",
                "h5",
                "h6",
                "section",
                "article",
                "aside",
                "header",
                "footer",
                "nav",
                "blockquote",
                "pre",
                "code",
                "em",
                "strong",
                "b",
                "i",
                "u",
                "s",
                "small",
                "sup",
                "sub",
                "ruby",
                "rt",
                "rp",
                "rb",
                "rtc",
                "ul",
                "ol",
                "li",
                "dl",
                "dt",
                "dd",
                "table",
                "thead",
                "tbody",
                "tfoot",
                "tr",
                "td",
                "th",
                "caption",
                "colgroup",
                "col",
                "figure",
                "figcaption",
                "main",
                "address",
                "q",
                "cite",
                "abbr",
                "time",
                "wbr",
            )

        fun attrs(node: EpubXmlNode): String =
            node.attributes
                .mapNotNull { (key, value) ->
                    when {
                        key == "id" -> {
                            value
                                .takeUnless { it.trim().lowercase(java.util.Locale.ROOT) in ReservedNovelElementIds }
                                ?.let { "id=\"${escapeEpub(it)}\"" }
                        }

                        key in setOf("class", "dir", "lang", "xml:lang", "title", "alt", "width", "height", "colspan", "rowspan") -> {
                            "${if (key == "xml:lang") "lang" else key}=\"${escapeEpub(value)}\""
                        }

                        key == "style" -> {
                            "style=\"${escapeEpub(sanitizeOfflineEpubCss(value, ::resolve))}\""
                        }

                        key == "src" && node.name == "img" -> {
                            resolve(value)?.let { "src=\"${escapeEpub(it)}\"" }
                        }

                        key == "href" && node.name == "a" -> {
                            internalTarget(path, value, book.spinePaths)?.let {
                                "data-kamigura-page=\"${it.first}\" data-kamigura-part=\"${escapeEpub(it.second)}\""
                            }
                        }

                        else -> {
                            null
                        }
                    }
                }.joinToString(" ")

        fun render(node: EpubXmlNode): String {
            budget.checkActive()
            if (node.name.lowercase() in blocked) return ""
            if (node.name == "svg") return sanitizeEpubSvg(node, ::resolve)
            if (node.name == "style") {
                val sanitized = sanitizeOfflineEpubCssInternal(node.plainText(), failOnLimit = true, resourceUrl = ::resolve)
                chargeCss(sanitized.length)
                return "<style>$sanitized</style>"
            }
            val body = node.content.joinToString("") { if (it is EpubXmlNode) render(it) else escapeEpub(it.toString()) }
            if (node.name !in safe) return body
            return "<${node.name} ${attrs(node)}>$body</${node.name}>"
        }
        val body = document.children.singleOrNull { it.name == "body" } ?: unsupportedEpub()
        val html = "<div ${attrs(document)}><div ${attrs(body)}>${body.content.joinToString("") {
            if (it is EpubXmlNode) render(it) else escapeEpub(it.toString())
        }}</div></div>"
        return OfflineNovelSection(html, css.toString())
    }

    fun resource(
        path: String,
        pixels: EpubImagePixelBudget = EpubImagePixelBudget(),
        ensureActive: () -> Unit = {},
    ): OfflineNovelResource =
        ZipFile(book.archivePath).use {
            resource(it, resolveEpubEntry("", path), EpubInspectionBudget(it, ensureActive), pixels)
        }

    internal fun resource(
        zip: ZipFile,
        path: String,
        budget: EpubInspectionBudget,
        pixels: EpubImagePixelBudget,
    ): OfflineNovelResource {
        budget.checkActive()
        val extension = path.substringAfterLast('.').lowercase()
        return when (extension) {
            "svg" -> {
                val node = readEpubXml(zip, path, budget = budget)
                if (node.name != "svg") unsupportedEpub()
                OfflineNovelResource(
                    sanitizeEpubSvg(node) { reference ->
                        // Standalone SVG is self-contained: nested external resources are not fetched.
                        try {
                            resolveEpubEntry(path, reference)
                        } catch (_: UnsupportedOfflineFormatException) {
                            // strip invalid/external href
                        }
                        null
                    }.toByteArray(),
                    "image/svg+xml",
                )
            }

            "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif" -> {
                val bytes = OfflineEpubImageAdmission.admit(budget.read(path, 24 * 1024 * 1024), path, pixels)
                val mime =
                    if (bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()) {
                        "image/png"
                    } else {
                        when (extension) {
                            "jpg", "jpeg" -> "image/jpeg";
                            else -> "image/$extension"
                        }
                    }
                OfflineNovelResource(bytes, mime)
            }

            "woff", "woff2", "ttf", "otf" -> {
                OfflineNovelResource(
                    budget.read(path, 16 * 1024 * 1024),
                    when (extension) {
                        "ttf" -> "font/ttf";
                        "otf" -> "font/otf";
                        else -> "font/$extension"
                    },
                )
            }

            "css" -> {
                OfflineNovelResource(sanitizeOfflineEpubCss(budget.read(path).toString(Charsets.UTF_8)).toByteArray(), "text/css")
            }

            else -> {
                unsupportedEpub()
            }
        }
    }
}
