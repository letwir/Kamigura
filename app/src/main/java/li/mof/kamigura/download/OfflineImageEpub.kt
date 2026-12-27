package li.mof.kamigura.download

import li.mof.kamigura.reader.internal.EpubSvgNamespace
import li.mof.kamigura.reader.internal.EpubXlinkNamespace
import li.mof.kamigura.reader.internal.epubHotspotReferences
import li.mof.kamigura.reader.internal.hasLayoutOnlyEpubSvgAttributes
import li.mof.kamigura.reader.internal.isLayoutOnlyEpubCss
import li.mof.kamigura.reader.internal.isLayoutOnlyEpubStyle
import li.mof.kamigura.reader.internal.isTransparentEpubHotspotRect
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.URI
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

internal const val UnsupportedOfflineEpubMessage =
    "This EPUB cannot be read offline. Only image-only manga EPUBs are supported."

internal fun unsupportedEpub(reason: String? = null): Nothing =
    throw UnsupportedOfflineFormatException(UnsupportedOfflineEpubMessage, reason)

/** One archive image per spine, including the title-page cover. Never sort or compact. */
internal fun offlineEpubImageEntries(
    zip: ZipFile,
    budget: EpubInspectionBudget = EpubInspectionBudget(zip),
): List<String> {
    val container = readEpubXml(zip, "META-INF/container.xml", budget = budget)
    val rootfiles = container.children.singleOrNull { it.name == "rootfiles" } ?: unsupportedEpub()
    val rootfile =
        rootfiles.children.firstOrNull {
            it.name == "rootfile" && it.attributes["media-type"] == "application/oebps-package+xml"
        } ?: unsupportedEpub()
    val opfPath = resolveEpubEntry("", rootfile.attributes["full-path"].orEmpty())
    val opf = readEpubXml(zip, opfPath, budget = budget)
    if (opf.name != "package") unsupportedEpub()
    val manifest = opf.children.singleOrNull { it.name == "manifest" } ?: unsupportedEpub()
    val items = manifest.children.filter { it.name == "item" }
    val byId = items.associateBy { it.attributes["id"].orEmpty() }
    if (byId.size != items.size || "" in byId) unsupportedEpub()
    val spine = opf.children.singleOrNull { it.name == "spine" } ?: unsupportedEpub()
    val references = spine.children.filter { it.name == "itemref" }
    if (references.isEmpty()) unsupportedEpub("empty-spine")
    if (references.size > MaxEpubSpineItems) unsupportedEpub("spine_too_large")
    val pagePaths =
        references.map { reference ->
            val item = byId[reference.attributes["idref"]] ?: unsupportedEpub()
            if (item.attributes["media-type"] != "application/xhtml+xml") unsupportedEpub()
            resolveEpubEntry(opfPath, item.attributes["href"].orEmpty())
        }
    return pagePaths.map { pagePath ->
        val document = readEpubXml(zip, pagePath, allowHtmlDoctype = true, budget = budget)
        if (document.name != "html") unsupportedEpub()

        fun stylesheetLinks(node: EpubXmlNode): Int =
            (
                if (node.name == "link" &&
                    "stylesheet" in node.attributes["rel"].orEmpty().split(' ')
                ) {
                    1
                } else {
                    0
                }
            ) + node.children.sumOf { stylesheetLinks(it) }
        if (stylesheetLinks(document) > 64) unsupportedEpub()
        val body = document.children.singleOrNull { it.name == "body" } ?: unsupportedEpub()
        val images = mutableListOf<String>()
        val hotspots = mutableListOf<String>()
        collectEpubImages(body, images, hotspots)
        if (images.size != 1) unsupportedEpub()
        if (hotspots.isNotEmpty()) {
            hotspots.forEach { if (resolveEpubEntry(pagePath, it) !in pagePaths) unsupportedEpub() }
            validateHotspotStyles(zip, pagePath, document, budget)
        }
        val imagePath = resolveEpubEntry(pagePath, images.single())
        val image = zip.getEntry(imagePath) ?: unsupportedEpub()
        if (image.isDirectory) unsupportedEpub()
        imagePath
    }
}

/** URI decoding precedes segment normalization so encoded traversal cannot escape the ZIP root. */
internal fun resolveEpubEntry(
    baseEntry: String,
    reference: String,
): String {
    val uri =
        try {
            URI(reference.trim().replace(" ", "%20"))
        } catch (_: Exception) {
            unsupportedEpub()
        }
    val path = uri.path.orEmpty()
    if (uri.isAbsolute || uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null ||
        path.isBlank() || path.startsWith('/') || '\\' in path || '\u0000' in path
    ) {
        unsupportedEpub()
    }
    val segments =
        baseEntry
            .substringBeforeLast('/', "")
            .split('/')
            .filter { it.isNotEmpty() }
            .toMutableList()
    for (segment in path.split('/')) {
        when (segment) {
            "", "." -> Unit

            // Only a pop below the archive root escapes; one ".." from a nested directory
            // legitimately resolves to a root-level entry (e.g. text/p.html + ../style.css).
            ".." -> if (segments.isEmpty()) unsupportedEpub() else segments.removeAt(segments.lastIndex)

            else -> segments += segment
        }
    }
    return segments.joinToString("/").takeIf { it.isNotBlank() } ?: unsupportedEpub()
}

internal data class EpubXmlNode(
    val name: String,
    val namespace: String,
    val attributes: Map<String, String>,
    val children: MutableList<EpubXmlNode> = mutableListOf(),
    val text: StringBuilder = StringBuilder(),
    var hasStylesheetInstruction: Boolean = false,
    val content: MutableList<Any> = mutableListOf(),
)

internal const val DefaultMaxEpubXmlElements = 1_000_000

/** Shared by image inspection and novel fallback; no declared ZIP sizes are trusted. */
class EpubInspectionBudget(
    private val zip: ZipFile,
    private val maxElements: Int = DefaultMaxEpubXmlElements,
    private val ensureActive: () -> Unit = {},
) {
    constructor(zip: ZipFile, ensureActive: () -> Unit) :
        this(zip, DefaultMaxEpubXmlElements, ensureActive)

    private var bytesRead = 0L
    private var elements = 0
    internal val documents = mutableMapOf<String, EpubXmlNode>()
    internal val cssTexts = mutableMapOf<String, String>()

    init {
        var count = 0
        val names = HashSet<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            checkActive()
            val entry = entries.nextElement()
            if (++count > 2048 || !names.add(entry.name)) unsupportedEpub("archive-entry-limit")
        }
    }

    fun checkActive() {
        ensureActive()
        if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
    }

    internal fun element() {
        checkActive()
        if (++elements > maxElements) unsupportedEpub("xml-element-limit")
    }

    fun read(
        path: String,
        limit: Int = 4 * 1024 * 1024,
    ): ByteArray {
        checkActive()
        val entry = zip.getEntry(path) ?: unsupportedEpub("missing-entry:$path")
        if (entry.isDirectory) unsupportedEpub("directory-entry:$path")
        return zip.getInputStream(entry).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                checkActive()
                val count = input.read(buffer, 0, minOf(buffer.size, limit - output.size() + 1))
                if (count < 0) break
                bytesRead += count
                if (output.size().toLong() + count > limit || bytesRead > 64L * 1024 * 1024) {
                    unsupportedEpub("archive-read-limit")
                }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    internal fun readCss(path: String): String {
        checkActive()
        return cssTexts.getOrPut(path) {
            read(path).toString(Charsets.UTF_8)
        }
    }
}

internal fun readEpubXml(
    zip: ZipFile,
    path: String,
    allowHtmlDoctype: Boolean = false,
    budget: EpubInspectionBudget = EpubInspectionBudget(zip),
    allowNcxDoctype: Boolean = false,
): EpubXmlNode {
    budget.documents[path]?.let { return it }
    val bytes = budget.read(path, if (allowHtmlDoctype) 2 * 1024 * 1024 else 4 * 1024 * 1024)

    fun rethrowIfCancelled(e: SAXException) {
        val visited = HashSet<Throwable>().apply { add(e) }
        val cancelled =
            generateSequence<Throwable>(e) { current ->
                val next = (current as? SAXException)?.exception ?: current.cause
                next?.takeIf { visited.add(it) }
            }.firstOrNull { it is java.util.concurrent.CancellationException }
        if (cancelled != null) throw cancelled
    }

    fun parseOnce(xmlBytes: ByteArray): EpubXmlNode {
        var root: EpubXmlNode? = null
        val stack = mutableListOf<EpubXmlNode>()
        var doctypeSeen = false
        var externalDoctypeSeen = false
        var externalDoctypeIsHtml = false
        var allowedPublicId: String? = null
        var allowedSystemId: String? = null
        var dtdResolved = false
        var dtdSkipped = false
        var hasStylesheetInstruction = false
        val handler =
            object : DefaultHandler2() {
                override fun startDTD(
                    name: String?,
                    publicId: String?,
                    systemId: String?,
                ) {
                    // SAX omits the internal-subset flag; Android's reader cannot register DeclHandler.
                    // Check the original prolog before the parser can consume any DTD declarations.
                    if (doctypeSeen || name == null) {
                        unsupportedEpub("duplicate-or-null-doctype:$path")
                    }
                    val isBareHtml =
                        allowHtmlDoctype && name.equals("html", ignoreCase = true) &&
                            publicId == null && systemId == null
                    val isAllowedHtmlExternal =
                        allowHtmlDoctype && name.equals("html", ignoreCase = true) &&
                            isAllowedXhtmlDoctype(publicId, systemId)
                    val isAllowedNcxExternal =
                        allowNcxDoctype && name == "ncx" &&
                            isAllowedNcxDoctype(publicId, systemId)
                    if ((!isBareHtml && !isAllowedHtmlExternal && !isAllowedNcxExternal) ||
                        !hasAllowedDoctype(xmlBytes, name, publicId, systemId)
                    ) {
                        unsupportedEpub("disallowed-doctype:$path")
                    }
                    doctypeSeen = true
                    if (isAllowedHtmlExternal || isAllowedNcxExternal) {
                        externalDoctypeSeen = true
                        externalDoctypeIsHtml = isAllowedHtmlExternal
                        allowedPublicId = publicId
                        allowedSystemId = systemId
                    }
                }

                override fun resolveEntity(
                    publicId: String?,
                    systemId: String?,
                ): InputSource {
                    if (externalDoctypeSeen && !dtdResolved &&
                        publicId == allowedPublicId && systemId == allowedSystemId
                    ) {
                        dtdResolved = true
                        val dtd = if (allowHtmlDoctype && externalDoctypeIsHtml) AllowedXhtmlEntitiesDtd else ""
                        return InputSource(StringReader(dtd))
                    }
                    unsupportedEpub("disallowed-entity-resolve:$path")
                }

                override fun resolveEntity(
                    name: String?,
                    publicId: String?,
                    baseURI: String?,
                    systemId: String?,
                ): InputSource {
                    if (externalDoctypeSeen && !dtdResolved &&
                        (name == "[dtd]" || name == null) &&
                        publicId == allowedPublicId && systemId == allowedSystemId
                    ) {
                        dtdResolved = true
                        val dtd = if (allowHtmlDoctype && externalDoctypeIsHtml) AllowedXhtmlEntitiesDtd else ""
                        return InputSource(StringReader(dtd))
                    }
                    unsupportedEpub("disallowed-entity-resolve:$path")
                }

                override fun skippedEntity(name: String?) {
                    if (name == "[dtd]" && externalDoctypeSeen && !dtdSkipped) {
                        dtdSkipped = true
                        return
                    }
                    if (allowHtmlDoctype && stack.isNotEmpty() && name != null) {
                        val replacement = AllowedXhtmlNamedEntities[name] ?: unsupportedEpub("disallowed-entity:$path:$name")
                        budget.checkActive()
                        val current = stack.last()
                        current.text.append(replacement)
                        current.content += replacement.toString()
                        return
                    }
                    unsupportedEpub("disallowed-skipped-entity:$path:$name")
                }

                override fun processingInstruction(
                    target: String,
                    data: String?,
                ) {
                    if (target.equals("xml-stylesheet", ignoreCase = true)) hasStylesheetInstruction = true
                }

                override fun startElement(
                    uri: String,
                    localName: String,
                    qName: String,
                    attributes: Attributes,
                ) {
                    budget.element()
                    if (stack.size >= 64 || attributes.getIndex("http://www.w3.org/XML/1998/namespace", "base") >= 0) {
                        unsupportedEpub()
                    }
                    val values =
                        (0 until attributes.length)
                            .associate {
                                attributes.getQName(it) to attributes.getValue(it)
                            }.toMutableMap()
                    attributes.getValue(EpubXlinkNamespace, "href")?.let { values["xlink:href"] = it }
                    val node = EpubXmlNode(localName, uri, values)
                    if (stack.isEmpty()) {
                        root = node
                    } else {
                        stack.last().children += node
                        stack.last().content += node
                    }
                    stack += node
                }

                override fun characters(
                    chars: CharArray,
                    start: Int,
                    length: Int,
                ) {
                    budget.checkActive()
                    stack.lastOrNull()?.let {
                        it.text.append(chars, start, length)
                        it.content += String(chars, start, length)
                    }
                }

                override fun endElement(
                    uri: String,
                    localName: String,
                    qName: String,
                ) {
                    stack.removeAt(stack.lastIndex)
                }

                override fun error(exception: org.xml.sax.SAXParseException): Unit = throw exception

                override fun fatalError(exception: org.xml.sax.SAXParseException): Unit = throw exception
            }
        val reader =
            SAXParserFactory
                .newInstance()
                .apply { isNamespaceAware = true }
                .newSAXParser()
                .xmlReader
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        try {
            reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        } catch (_: org.xml.sax.SAXNotRecognizedException) {
            // Android uses the lexical/entity guards above.
        } catch (_: org.xml.sax.SAXNotSupportedException) {
            // External entities remain disabled.
        }
        reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
        reader.contentHandler = handler
        reader.entityResolver = handler
        reader.errorHandler = handler
        reader.parse(InputSource(ByteArrayInputStream(xmlBytes)))
        return (root ?: unsupportedEpub()).also {
            it.hasStylesheetInstruction = hasStylesheetInstruction
        }
    }

    val parsed =
        try {
            parseOnce(bytes)
        } catch (e: SAXException) {
            rethrowIfCancelled(e)
            val repaired = if (allowHtmlDoctype) repairOpeningHtmlTagPlaceholders(bytes) else null
            if (repaired != null && !repaired.contentEquals(bytes)) {
                try {
                    parseOnce(repaired)
                } catch (retryError: SAXException) {
                    rethrowIfCancelled(retryError)
                    unsupportedEpub("sax-error:$path")
                }
            } else {
                unsupportedEpub("sax-error:$path")
            }
        }
    return parsed.also {
        budget.documents[path] = it
    }
}

private fun detectValidatedXmlCharset(bytes: ByteArray): Pair<java.nio.charset.Charset, String>? {
    fun byte(index: Int) = bytes.getOrNull(index)?.toInt()?.and(0xff)
    val charset =
        when {
            (byte(0) == 0xfe && byte(1) == 0xff) || (byte(0) == 0 && byte(1) == 0x3c) -> Charsets.UTF_16BE
            (byte(0) == 0xff && byte(1) == 0xfe) || (byte(0) == 0x3c && byte(1) == 0) -> Charsets.UTF_16LE
            else -> Charsets.UTF_8
        }
    val rawText = bytes.toString(charset)
    val textWithoutBom = rawText.removePrefix("\uFEFF")
    // Do not let a different declared encoding make this check and SAX see different prologs.
    if (textWithoutBom.startsWith("<?xml") && textWithoutBom.getOrNull(5)?.let { it in XmlWhitespace } == true) {
        val end = textWithoutBom.indexOf("?>")
        if (end < 0) return null
        val encoding = XmlEncoding.find(textWithoutBom.substring(0, end))?.groupValues?.get(2)
        if (encoding != null && !encoding.equals(charset.name(), ignoreCase = true) &&
            !(charset != Charsets.UTF_8 && encoding.equals("UTF-16", ignoreCase = true))
        ) {
            return null
        }
    }
    return charset to rawText
}

private fun repairOpeningHtmlTagPlaceholders(bytes: ByteArray): ByteArray? {
    val (charset, text) = detectValidatedXmlCharset(bytes) ?: return null
    var offset = if (text.startsWith("\uFEFF")) 1 else 0
    while (offset < text.length) {
        when {
            text[offset] in XmlWhitespace -> {
                offset++
            }

            text.startsWith("<!--", offset) -> {
                val end = text.indexOf("-->", offset + 4)
                if (end < 0) return null
                offset = end + 3
            }

            text.startsWith("<?", offset) -> {
                val end = text.indexOf("?>", offset + 2)
                if (end < 0) return null
                offset = end + 2
            }

            text.startsWith("<!DOCTYPE", offset) -> {
                var i = offset + "<!DOCTYPE".length
                var quote: Char? = null
                while (i < text.length) {
                    val ch = text[i]
                    if (quote != null) {
                        if (ch == quote) quote = null
                    } else {
                        when (ch) {
                            '"', '\'' -> quote = ch
                            '[' -> return null
                            '>' -> {
                                offset = i + 1
                                break
                            }
                        }
                    }
                    i++
                }
                if (i >= text.length) return null
            }

            else -> {
                break
            }
        }
    }
    if (!text.startsWith("<html", offset)) return null
    val afterName = offset + "<html".length
    if (afterName >= text.length ||
        (text[afterName] !in XmlWhitespace && text[afterName] != '>' && text[afterName] != '/')
    ) {
        return null
    }
    var i = afterName
    var quote: Char? = null
    while (i < text.length) {
        val ch = text[i]
        if (quote != null) {
            if (ch == quote) quote = null
        } else {
            when (ch) {
                '"', '\'' -> quote = ch
                '<' -> return null
                '>' -> break
            }
        }
        i++
    }
    if (i >= text.length || text[i] != '>') return null
    val tagEnd = i + 1
    val openingTag = text.substring(offset, tagEnd)
    val repairedTag = HtmlTemplatePlaceholderRegex.replace(openingTag, "$1")
    if (repairedTag == openingTag) return null
    val repairedText = text.substring(0, offset) + repairedTag + text.substring(tagEnd)
    return repairedText.toByteArray(charset)
}

private fun isAllowedXhtmlDoctype(
    publicId: String?,
    systemId: String?,
): Boolean {
    if (publicId == null) return false
    val allowedSystemIds = AllowedXhtmlDoctypes[publicId] ?: return false
    return systemId == null || systemId in allowedSystemIds
}

private fun isAllowedNcxDoctype(
    publicId: String?,
    systemId: String?,
): Boolean =
    publicId == "-//NISO//DTD ncx 2005-1//EN" &&
        (systemId == null || systemId in AllowedNcxSystemIds)

private fun hasAllowedDoctype(
    bytes: ByteArray,
    expectedName: String,
    expectedPublicId: String?,
    expectedSystemId: String?,
): Boolean {
    fun byte(index: Int) = bytes.getOrNull(index)?.toInt()?.and(0xff)
    val charset =
        when {
            (byte(0) == 0xfe && byte(1) == 0xff) || (byte(0) == 0 && byte(1) == 0x3c) -> Charsets.UTF_16BE
            (byte(0) == 0xff && byte(1) == 0xfe) || (byte(0) == 0x3c && byte(1) == 0) -> Charsets.UTF_16LE
            else -> Charsets.UTF_8
        }
    val text = bytes.toString(charset).removePrefix("\uFEFF")
    // Do not let a different declared encoding make this check and SAX see different prologs.
    if (text.startsWith("<?xml") && text.getOrNull(5)?.let { it in XmlWhitespace } == true) {
        val end = text.indexOf("?>")
        if (end < 0) return false
        val encoding = XmlEncoding.find(text.substring(0, end))?.groupValues?.get(2)
        if (encoding != null && !encoding.equals(charset.name(), ignoreCase = true) &&
            !(charset != Charsets.UTF_8 && encoding.equals("UTF-16", ignoreCase = true))
        ) {
            return false
        }
    }
    var offset = 0
    while (offset < text.length) {
        when {
            text[offset] in XmlWhitespace -> {
                offset++
            }

            text.startsWith("<!--", offset) -> {
                val end = text.indexOf("-->", offset + 4)
                if (end < 0) return false
                offset = end + 3
            }

            text.startsWith("<?", offset) -> {
                val end = text.indexOf("?>", offset + 2)
                if (end < 0) return false
                offset = end + 2
            }

            else -> {
                return matchesDoctypeDeclaration(text, offset, expectedName, expectedPublicId, expectedSystemId)
            }
        }
    }
    return false
}

private fun matchesDoctypeDeclaration(
    text: String,
    start: Int,
    expectedName: String,
    expectedPublicId: String?,
    expectedSystemId: String?,
): Boolean {
    if (!text.startsWith("<!DOCTYPE", start)) return false
    var i = start + "<!DOCTYPE".length
    val wsAfterDoctype = i
    while (i < text.length && text[i] in XmlWhitespace) i++
    if (i == wsAfterDoctype) return false

    val nameStart = i
    while (i < text.length && text[i] !in XmlWhitespace && text[i] != '>' && text[i] != '[') i++
    val parsedName = text.substring(nameStart, i)
    if (parsedName != expectedName) return false

    val wsAfterName = i
    while (i < text.length && text[i] in XmlWhitespace) i++

    if (expectedPublicId == null && expectedSystemId == null) {
        return i < text.length && text[i] == '>'
    }

    if (expectedPublicId == null || i == wsAfterName || !text.startsWith("PUBLIC", i)) return false
    i += "PUBLIC".length
    val wsAfterPublic = i
    while (i < text.length && text[i] in XmlWhitespace) i++
    if (i == wsAfterPublic || i >= text.length) return false

    fun readQuotedLiteral(): String? {
        if (i >= text.length) return null
        val quote = text[i]
        if (quote != '"' && quote != '\'') return null
        val close = text.indexOf(quote, i + 1)
        if (close < 0) return null
        val value = text.substring(i + 1, close)
        i = close + 1
        return value
    }

    val publicLiteral = readQuotedLiteral() ?: return false
    if (publicLiteral != expectedPublicId) return false

    val wsAfterPubLit = i
    while (i < text.length && text[i] in XmlWhitespace) i++

    if (expectedSystemId != null) {
        if (i == wsAfterPubLit) return false
        val systemLiteral = readQuotedLiteral() ?: return false
        if (systemLiteral != expectedSystemId) return false
        while (i < text.length && text[i] in XmlWhitespace) i++
    }

    // Internal subset '[' and any trailing tokens are strictly forbidden.
    return i < text.length && text[i] == '>'
}

internal const val MaxEpubSpineItems = 2048
private const val XmlWhitespace = " \t\r\n"
private val XmlEncoding = Regex("""\bencoding\s*=\s*(['"])(.*?)\1""")
private val HtmlTemplatePlaceholderRegex = Regex("""(["'])__[A-Za-z0-9_]+__(?=[\s/>])""")
private val AllowedXhtmlDoctypes =
    mapOf(
        "-//W3C//DTD XHTML 1.1//EN" to
            setOf(
                "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd",
                "https://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd",
            ),
        "-//W3C//DTD XHTML 1.0 Strict//EN" to
            setOf(
                "http://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd",
                "https://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd",
            ),
        "-//W3C//DTD XHTML 1.0 Transitional//EN" to
            setOf(
                "http://www.w3.org/TR/xhtml1/DTD/xhtml1-transitional.dtd",
                "https://www.w3.org/TR/xhtml1/DTD/xhtml1-transitional.dtd",
            ),
        "-//W3C//DTD XHTML 1.0 Frameset//EN" to
            setOf(
                "http://www.w3.org/TR/xhtml1/DTD/xhtml1-frameset.dtd",
                "https://www.w3.org/TR/xhtml1/DTD/xhtml1-frameset.dtd",
            ),
    )
private val AllowedNcxSystemIds =
    setOf(
        "http://www.daisy.org/z3986/2005/ncx-2005-1.dtd",
        "https://www.daisy.org/z3986/2005/ncx-2005-1.dtd",
    )
private val AllowedXhtmlNamedEntities =
    mapOf(
        "nbsp" to '\u00A0',
        "mdash" to '\u2014',
        "ndash" to '\u2013',
        "hellip" to '\u2026',
        "copy" to '\u00A9',
        "reg" to '\u00AE',
        "trade" to '\u2122',
        "lsquo" to '\u2018',
        "rsquo" to '\u2019',
        "ldquo" to '\u201C',
        "rdquo" to '\u201D',
        "laquo" to '\u00AB',
        "raquo" to '\u00BB',
        "yen" to '\u00A5',
        "middot" to '\u00B7',
        "bull" to '\u2022',
        "times" to '\u00D7',
        "divide" to '\u00F7',
        "plusmn" to '\u00B1',
        "deg" to '\u00B0',
        "sect" to '\u00A7',
        "para" to '\u00B6',
        "emsp" to '\u2003',
        "ensp" to '\u2002',
        "thinsp" to '\u2009',
        "shy" to '\u00AD',
        "zwnj" to '\u200C',
        "zwj" to '\u200D',
        "lrm" to '\u200E',
        "rlm" to '\u200F',
        "hearts" to '\u2665',
        "diams" to '\u2666',
        "clubs" to '\u2663',
        "spades" to '\u2660',
        "larr" to '\u2190',
        "uarr" to '\u2191',
        "rarr" to '\u2192',
        "darr" to '\u2193',
        "harr" to '\u2194',
    )
private val AllowedXhtmlEntitiesDtd: String =
    buildString {
        AllowedXhtmlNamedEntities.forEach { (name, ch) ->
            append("<!ENTITY ")
            append(name)
            append(" \"&#")
            append(ch.code)
            append(";\">\n")
        }
    }

private fun collectEpubImages(
    node: EpubXmlNode,
    images: MutableList<String>,
    hotspots: MutableList<String>,
    inSvg: Boolean = false,
) {
    val svg = inSvg || node.name == "svg"
    if (svg && node.name == "a") {
        collectEpubHotspot(node, hotspots)
        return
    }
    if (svg && node.name !in setOf("svg", "g", "image", "title", "desc")) unsupportedEpub()
    if (node.name in setOf("script", "iframe", "object", "embed", "canvas", "math", "video", "audio", "form")) {
        unsupportedEpub()
    }
    if (node.name == "style" || (svg && node.name in setOf("title", "desc"))) return
    if (node.text.any { !it.isWhitespace() && it != '\u200B' && it != '\uFEFF' }) unsupportedEpub()
    if (svg && (node.attributes["transform"] != null || node.attributes["clip-path"] != null || node.attributes["filter"] != null)) {
        unsupportedEpub()
    }
    when (node.name) {
        "img" -> {
            if (node.namespace != "http://www.w3.org/1999/xhtml") unsupportedEpub()
            images += node.attributes["src"].orEmpty()
        }

        "image" -> {
            if (!svg || node.namespace != EpubSvgNamespace) unsupportedEpub()
            images += (node.attributes["href"] ?: node.attributes["xlink:href"]).orEmpty()
        }
    }
    node.children.forEach { collectEpubImages(it, images, hotspots, svg) }
}

private fun collectEpubHotspot(
    link: EpubXmlNode,
    targets: MutableList<String>,
) {
    if (link.namespace != EpubSvgNamespace || link.text.any { !it.isWhitespace() } ||
        link.children.isEmpty()
    ) {
        unsupportedEpub()
    }
    val references = epubHotspotReferences(link.attributes) ?: unsupportedEpub()
    link.children.forEach { rect ->
        if (rect.name != "rect" || rect.namespace != EpubSvgNamespace || rect.children.isNotEmpty() ||
            rect.text.any { !it.isWhitespace() } || !isTransparentEpubHotspotRect(rect.attributes)
        ) {
            unsupportedEpub()
        }
    }
    targets += references
}

private fun validateHotspotStyles(
    zip: ZipFile,
    pagePath: String,
    node: EpubXmlNode,
    budget: EpubInspectionBudget,
) {
    // Only layout-only CSS is understood here. Unknown selectors/properties fail closed:
    // presentation attributes alone cannot prove transparency when CSS/inheritance can paint.
    if (node.hasStylesheetInstruction) unsupportedEpub()
    if (node.attributes["style"]?.let { !isLayoutOnlyEpubStyle(it) } == true) unsupportedEpub()
    if (node.namespace == EpubSvgNamespace && node.name in setOf("svg", "g") &&
        !hasLayoutOnlyEpubSvgAttributes(node.attributes)
    ) {
        unsupportedEpub()
    }
    if (node.name == "style") {
        if (node.children.isNotEmpty() || !isLayoutOnlyEpubCss(node.text.toString())) unsupportedEpub()
    }
    if (node.name == "link" &&
        node.attributes["rel"]
            .orEmpty()
            .split(Regex("\\s+"))
            .any { it.equals("stylesheet", ignoreCase = true) }
    ) {
        val path = resolveEpubEntry(pagePath, node.attributes["href"].orEmpty())
        if (!isLayoutOnlyEpubCss(budget.read(path).toString(Charsets.UTF_8))) unsupportedEpub()
    }
    node.children.forEach { validateHotspotStyles(zip, pagePath, it, budget) }
}
