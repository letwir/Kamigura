package li.mof.kamigura.download

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import li.mof.kamigura.KavitaSession
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineNovelEpubTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun archive(entries: Map<String, String>): File = temporary.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { out -> entries.forEach { (path, text) ->
            out.putNextEntry(ZipEntry(path)); out.write(text.toByteArray()); out.closeEntry()
        } }
    }
    private fun epub(body: String = "<p>One <em>two</em> three.</p>", head: String = "",
                     extra: Map<String, String> = emptyMap(), manifest: String = "", spine: String = "",
                     metadata: String = "", htmlAttrs: String = "", bodyAttrs: String = ""): File = archive(linkedMapOf(
        "mimetype" to "application/epub+zip",
        "META-INF/container.xml" to "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OPS/book.opf'/></rootfiles></container>",
        "OPS/book.opf" to "<package><metadata>$metadata</metadata><manifest><item id='one' href='one.xhtml' media-type='application/xhtml+xml'/><item id='two' href='two.xhtml' media-type='application/xhtml+xml'/>$manifest</manifest><spine$spine><itemref idref='two'/><itemref idref='one'/></spine></package>",
        "OPS/one.xhtml" to "<html xmlns='http://www.w3.org/1999/xhtml' $htmlAttrs><head>$head</head><body $bodyAttrs>$body</body></html>",
        "OPS/two.xhtml" to "<!DOCTYPE html><html xmlns='http://www.w3.org/1999/xhtml'><head/><body><p>Second</p></body></html>"
    ) + extra)
    private fun inspect(file: File, expected: Int = 0): OfflineNovelBook = ZipFile(file).use {
        OfflineNovelEpub.inspect(it, file, expected)
    }
    private fun unsupported(block: () -> Unit) {
        try { block(); fail("Expected fail-closed EPUB rejection") } catch (_: UnsupportedOfflineFormatException) { }
    }

    @Test fun preservesSpineOrderMixedTextAndFailsClosedPageMapping() {
        val file = epub()
        val book = inspect(file)
        assertEquals(listOf("OPS/two.xhtml", "OPS/one.xhtml"), book.spinePaths)
        assertFalse(book.serverPageMapVerified)
        assertFalse(inspect(file, 3).serverPageMapVerified)
        assertTrue(inspect(file, 2).serverPageMapVerified)
        val section = OfflineNovelResourceProvider(book).section(1)
        assertTrue(section.html.contains("One <em >two</em> three."))
    }
    @Test fun epub3NestedTocResolvesPagesAndDecodedAnchors() {
        val file = epub(manifest = "<item id='nav' href='nav.xhtml' media-type='application/xhtml+xml' properties='nav'/>",
            extra = mapOf("OPS/nav.xhtml" to "<html xmlns:epub='http://www.idpf.org/2007/ops'><body><nav epub:type='toc'><ol><li><a href='two.xhtml#start'>Second</a><ol><li><a href='one.xhtml#A%20B'>First</a></li></ol></li></ol></nav></body></html>"))
        val toc = inspect(file).tocEntries.single()
        assertEquals("Second", toc.title); assertEquals(0, toc.page); assertEquals("start", toc.part)
        assertEquals(1, toc.children.single().page); assertEquals("A B", toc.children.single().part)
    }
    @Test fun epub2NcxFallbackAndCoverMetadata() {
        val file = epub(manifest = "<item id='ncx' href='toc.ncx' media-type='application/x-dtbncx+xml'/><item id='cover' href='cover.svg' media-type='image/svg+xml'/>",
            metadata = "<meta name='cover' content='cover'/>", spine = " toc='ncx'", extra = mapOf(
                "OPS/toc.ncx" to "<ncx><navMap><navPoint><navLabel><text>Chapter</text></navLabel><content src='one.xhtml#p'/></navPoint></navMap></ncx>",
                "OPS/cover.svg" to "<svg xmlns='http://www.w3.org/2000/svg'><rect width='10' height='20'/></svg>"))
        val book = inspect(file)
        assertEquals("OPS/cover.svg", book.coverEntryPath)
        assertEquals(1, book.tocEntries.single().page)
    }
    @Test fun epub3CoverPropertyWins() {
        val file = epub(manifest = "<item id='cover' href='c.svg' media-type='image/svg+xml' properties='cover-image'/>",
            extra = mapOf("OPS/c.svg" to "<svg/>"))
        assertEquals("OPS/c.svg", inspect(file).coverEntryPath)
    }
    @Test fun stripsActiveHtmlAndRewritesOnlyInternalSpineLinks() {
        val file = epub(body = "<script>alert(1)</script><iframe>BAD</iframe><form><input/></form><object/><embed/><applet/><base/><meta/><foreignObject>BAD</foreignObject><p onclick='evil()'>Safe</p><a href='two.xhtml#hello'>Go</a><a href='javascript:alert(1)'>No</a><img src='data:image/png;base64,AA'/>")
        val html = OfflineNovelResourceProvider(inspect(file)).section(1).html
        listOf("script", "iframe", "object", "embed", "applet", "base", "meta", "form", "foreignObject", "onclick", "javascript:", "data:", "BAD").forEach { assertFalse(it, html.contains(it)) }
        assertTrue(html.contains("data-kamigura-page=\"0\" data-kamigura-part=\"hello\""))
        assertTrue(html.contains("Safe"))
    }
    @Test fun stripsKamiguraReservedElementIdsCaseInsensitively() {
        val file = epub(body = "<div id='novel-slot-fonts'>A</div><div id='NOVEL-VIEWPORT'>B</div><p id='chapter-1'>C</p>")
        val html = OfflineNovelResourceProvider(inspect(file)).section(1).html
        assertFalse(html.contains("novel-slot-fonts", ignoreCase = true))
        assertFalse(html.contains("novel-viewport", ignoreCase = true))
        assertTrue(html.contains("id=\"chapter-1\""))
    }
    @Test fun propagatesAuthoredVerticalClassesLanguageAndDirection() {
        val file = epub(htmlAttrs = "class='book' dir='rtl' lang='ja' style='writing-mode:vertical-rl'",
            bodyAttrs = "class='chapter' xml:lang='ja'", head = "<style>p { writing-mode:vertical-rl; color:red }</style>")
        val section = OfflineNovelResourceProvider(inspect(file)).section(1)
        assertTrue(section.html.contains("class=\"book\"")); assertTrue(section.html.contains("dir=\"rtl\""))
        assertTrue(section.html.contains("lang=\"ja\"")); assertTrue(section.html.contains("class=\"chapter\""))
        assertTrue(section.html.contains("writing-mode:vertical-rl")); assertTrue(section.css.contains("writing-mode:vertical-rl"))
    }
    @Test fun linkedCssIsSanitizedAndStylesheetCountIsBounded() {
        val file = epub(head = "<link rel='stylesheet' href='book.css'/>", extra = mapOf("OPS/book.css" to "p{color:red;filter:blur(1px);background-color:blue}"))
        val css = OfflineNovelResourceProvider(inspect(file)).section(1).css
        assertTrue(css.contains("color:red")); assertFalse(css.contains("filter"))
        unsupported { inspect(epub(head = (1..65).joinToString("") { "<link rel='stylesheet' href='book.css'/>" }, extra = mapOf("OPS/book.css" to "p{color:red}"))) }
    }
    @Test fun cssRejectsBreakoutsEscapesAndRemoteResources() {
        for (css in listOf("</style><script>bad</script>", "@import 'https://bad';", "p{color:expression(bad)}", "p{background:url(data:bad)}", "p{filter:url(https://bad)}", "p{co\\6cor:red}")) {
            val sanitized = sanitizeOfflineEpubCss(css)
            assertFalse(sanitized.contains("<")); assertFalse(sanitized.contains("https:")); assertFalse(sanitized.contains("data:"))
            assertFalse(sanitized.contains("expression")); assertFalse(sanitized.contains("filter")); assertFalse(sanitized.contains('\\'))
        }
    }
    @Test fun cssSkipsCharsetAndDisallowedAtRulesWhilePreservingChildCombinators() {
        val css = "@charset \"UTF-8\"; @import \"https://bad.example/a.css\"; @media print { p { color: red; } } div > p { writing-mode: vertical-rl; font-size: 1.2em; }"
        val sanitized = sanitizeOfflineEpubCss(css)
        assertFalse(sanitized.contains("@import"))
        assertFalse(sanitized.contains("https:"))
        assertFalse(sanitized.contains("@media"))
        assertTrue(sanitized.contains("div > p{writing-mode:vertical-rl;font-size:1.2em}"))
    }
    @Test fun cssAllowsZipResolvedFontFaceAndDropsExternalFontSources() {
        val valid = sanitizeOfflineEpubCss(
            "@font-face { font-family: \"BookSerif\"; src: url(\"../Fonts/book.woff2\") format(\"woff2\"); font-weight: 400; }"
        ) { ref -> if (ref == "../Fonts/book.woff2") "https://kamigura.invalid/offline-epub/tok/OPS/Fonts/book.woff2" else null }
        assertTrue(valid.contains("@font-face{"))
        assertTrue(valid.contains("font-family:\"BookSerif\""))
        assertTrue(valid.contains("src:url(\"https://kamigura.invalid/offline-epub/tok/OPS/Fonts/book.woff2\") format(\"woff2\")"))
        assertTrue(valid.contains("font-weight:400"))

        val external = sanitizeOfflineEpubCss(
            "@font-face { font-family: \"Evil\"; src: url(\"https://bad.example/e.woff2\"); }"
        ) { _ -> null }
        assertFalse(external.contains("https:"))
        assertFalse(external.contains("src:"))

        val file = epub(
            head = "<link rel='stylesheet' href='Styles/book.css'/>",
            extra = mapOf(
                "OPS/Styles/book.css" to "@charset \"UTF-8\"; @font-face { font-family: \"BookSerif\"; src: url(\"../Fonts/book.woff2\") format(\"woff2\"); } div > p { writing-mode: vertical-rl; }",
                "OPS/Fonts/book.woff2" to "wOF2"
            )
        )
        val sectionCss = OfflineNovelResourceProvider(inspect(file)).section(1, resourceUrl = { "https://kamigura.invalid/offline-epub/tok/$it" }).css
        assertTrue(sectionCss.contains("src:url(\"https://kamigura.invalid/offline-epub/tok/OPS/Fonts/book.woff2\") format(\"woff2\")"))
        assertTrue(sectionCss.contains("div > p{writing-mode:vertical-rl}"))
    }
    @Test fun inlineAndStandaloneSvgUseSameAllowlist() {
        val svg = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 10 10' onload='evil()'><g><rect width='10' height='10' filter='url(#x)'/><path d='M0 0 L1 1'/><text>Hello</text></g><use href='#x'/><filter/><mask/><pattern/><animate/><set/><script>BAD</script><foreignObject>BAD</foreignObject><image href='https://bad/x'/></svg>"
        val file = epub(body = svg, extra = mapOf("OPS/picture.svg" to svg))
        val provider = OfflineNovelResourceProvider(inspect(file))
        val inline = provider.section(1).html
        val standalone = provider.resource("OPS/picture.svg").bytes.toString(Charsets.UTF_8)
        for (output in listOf(inline, standalone)) {
            assertTrue(output.contains("<rect")); assertTrue(output.contains("<path")); assertTrue(output.contains("Hello"))
            listOf("<use", "<filter", "filter=", "<mask", "<pattern", "<animate", "<set", "<script", "foreignObject", "onload", "https:", "BAD").forEach { assertFalse(it, output.contains(it)) }
        }
    }
    @Test fun svgElementAndDepthCapsIncludeDisallowedSubtrees() {
        unsupported { inspect(epub(body = "<svg>" + "<rect/>".repeat(2000) + "</svg>")) }
        unsupported { inspect(epub(body = "<svg>" + "<g>".repeat(32) + "</g>".repeat(32) + "</svg>")) }
        unsupported { inspect(epub(body = "<svg><defs>" + "<use/>".repeat(2000) + "</defs></svg>")) }
    }
    @Test fun rejectsTraversalAndAllExternalReferenceForms() {
        for (reference in listOf("../x", "%2e%2e/x", "/x", "a\\b", "x\u0000", "https://host/x", "//host/x", "x?q", "x#p")) {
            unsupported { resolveEpubEntry("book.opf", reference) }
        }
        // A single ".." from a nested directory legitimately resolves to the archive root;
        // only popping below the root fails closed.
        assertEquals("x", resolveEpubEntry("OPS/book.opf", "../x"))
        assertEquals("stylesheet.css", resolveEpubEntry("text/part0000.html", "../stylesheet.css"))
        unsupported { resolveEpubEntry("OPS/book.opf", "../../x") }
        assertEquals("OPS/a b.xhtml", resolveEpubEntry("OPS/book.opf", "a%20b.xhtml"))
    }
    @Test fun rootLevelStylesheetsResolveFromNestedSpineDirectories() {
        val file = archive(linkedMapOf(
            "mimetype" to "application/epub+zip",
            "META-INF/container.xml" to "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='content.opf'/></rootfiles></container>",
            "content.opf" to "<package><manifest><item id='p0' href='text/part0000.html' media-type='application/xhtml+xml'/></manifest><spine><itemref idref='p0'/></spine></package>",
            "text/part0000.html" to "<html xmlns='http://www.w3.org/1999/xhtml'><head><link rel='stylesheet' href='../stylesheet.css'/></head><body><p>Text</p></body></html>",
            "stylesheet.css" to "p { margin: 0 }"
        ))
        val book = inspect(file)
        assertEquals(listOf("text/part0000.html"), book.spinePaths)
        assertTrue(OfflineNovelResourceProvider(book).section(0).css.contains("margin"))
    }
    @Test fun sharedResourcesAreInspectedOnceAcrossSections() {
        // A 15 MiB stylesheet font is re-read per section unless admitted resources are
        // shared. CSS url() resolution swallows the budget exception, but the uncached
        // font resolved from <img> propagates it once the cumulative budget is spent and
        // fails the whole book even though every resource is valid.
        val font = ByteArray(15 * 1024 * 1024) { (it * 31 % 251).toByte() }
        val file = temporary.newFile().also { target ->
            ZipOutputStream(target.outputStream()).use { out ->
                fun entry(name: String, bytes: ByteArray) {
                    out.putNextEntry(ZipEntry(name)); out.write(bytes); out.closeEntry()
                }
                fun text(name: String, value: String) = entry(name, value.toByteArray())
                text("mimetype", "application/epub+zip")
                text("META-INF/container.xml",
                    "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OPS/book.opf'/></rootfiles></container>")
                text("OPS/book.opf", "<package><manifest>" +
                    (0..4).joinToString("") { "<item id='p$it' href='part$it.xhtml' media-type='application/xhtml+xml'/>" } +
                    "</manifest><spine>" + (0..4).joinToString("") { "<itemref idref='p$it'/>" } + "</spine></package>")
                text("OPS/style.css", "@font-face { font-family: \"Probe\"; src: url(\"fonts/probe.ttf\") format(\"truetype\"); }")
                entry("OPS/fonts/probe.ttf", font)
                entry("OPS/fonts/other.ttf", font)
                (0..4).forEach {
                    text("OPS/part$it.xhtml",
                        "<html xmlns='http://www.w3.org/1999/xhtml'><head><link rel='stylesheet' href='style.css'/></head>" +
                            "<body><p>Text</p><img src='fonts/other.ttf'/></body></html>")
                }
            }
        }
        val book = inspect(file)
        assertEquals((0..4).map { "OPS/part$it.xhtml" }, book.spinePaths)
    }
    @Test fun deniesDtdEntitiesXmlBaseAndExcessiveXmlDepth() {
        for (xml in listOf("<!DOCTYPE html SYSTEM 'file:///etc/passwd'><html/>",
            "<!DOCTYPE html [<!ENTITY a 'boom'>]><html>&a;</html>",
            "<html xml:base=''/>", "<html xml:base='https://bad'/>", "<x>".repeat(65) + "</x>".repeat(65))) {
            val file = archive(mapOf("test.xml" to xml))
            ZipFile(file).use { zip -> unsupported { readEpubXml(zip, "test.xml", true) } }
        }
    }
    @Test fun xmlElementsAreChargedAcrossDocumentsAndFallbackUsesCachedPackage() {
        val file = epub()
        ZipFile(file).use { zip ->
            val budget = EpubInspectionBudget(zip)
            unsupported { offlineEpubImageEntries(zip, budget) }
            val opf = budget.documents["OPS/book.opf"]
            assertNotNull(opf)
            OfflineNovelEpub.inspect(zip, file, budget = budget)
            assertSame(opf, budget.documents["OPS/book.opf"])
        }
        val xml = "<root>" + "<a/>".repeat(50_000) + "</root>"
        val many = archive(mapOf("a.xml" to xml, "b.xml" to xml))
        ZipFile(many).use { zip ->
            val budget = EpubInspectionBudget(zip)
            readEpubXml(zip, "a.xml", budget = budget)
            unsupported { readEpubXml(zip, "b.xml", budget = budget) }
        }
    }
    @Test fun archiveCountMimetypeAndStreamingLimitsIgnoreDeclaredZipSize() {
        val tooMany = archive((1..2049).associate { "$it" to "" })
        ZipFile(tooMany).use { unsupported { EpubInspectionBudget(it) } }
        val bytes = archive(mapOf("mimetype" to "x".repeat(65), "xml" to "x".repeat(4 * 1024 * 1024 + 1)))
        ZipFile(bytes).use { zip ->
            unsupported { EpubInspectionBudget(zip).read("mimetype", 64) }
            unsupported { EpubInspectionBudget(zip).read("xml") }
        }
    }
    @Test fun cumulativeArchiveCapAndCancellationAreShared() {
        val bytes = archive((1..17).associate { "$it" to "x".repeat(4 * 1024 * 1024) })
        ZipFile(bytes).use { zip ->
            val budget = EpubInspectionBudget(zip)
            (1..16).forEach { budget.read("$it") }
            unsupported { budget.read("17") }
            try { EpubInspectionBudget(zip) { throw java.util.concurrent.CancellationException() }; fail() }
            catch (_: java.util.concurrent.CancellationException) { }
        }
    }
    @Test fun pixelAdmissionUsesLongMathDownsamplingAndSectionAggregate() {
        assertEquals(1, OfflineEpubImageAdmission.sampleSize(4000, 4000))
        assertEquals(2, OfflineEpubImageAdmission.sampleSize(8000, 8000))
        assertTrue(OfflineEpubImageAdmission.sampleSize(Int.MAX_VALUE, Int.MAX_VALUE) > 1)
        unsupported { OfflineEpubImageAdmission.sampleSize(0, 10) }
        val budget = EpubImagePixelBudget()
        (1..4).forEach { budget.charge("$it", 4000, 4000) }
        budget.charge("1", 4000, 4000) // Same resource is not charged twice.
        unsupported { budget.charge("5", 1, 1) }
        unsupported { budget.charge("5", 1, 1) } // Rejected key is never memoized as charged.
        unsupported { EpubImagePixelBudget().charge("large", 4001, 4000) }
        val partial = EpubImagePixelBudget()
        (1..3).forEach { partial.charge("$it", 4000, 4000) }
        partial.charge("4", 4000, 3000)
        unsupported { partial.charge("overflow", 4000, 2000) }
        unsupported { partial.charge("overflow", 4000, 2000) }
        partial.charge("fits", 2000, 2000)
    }
    @Test fun accountKeysNormalizeOnlyAuthorityAndIsolateIdentitiesAndPathCase() {
        val session = KavitaSession("HTTPS://Example.COM:443/Kavita/", "Alice")
        val key = canonicalAccountKey(session)
        assertTrue(key.startsWith("v2:")); assertEquals(67, key.length)
        assertEquals(key, canonicalAccountKey(session.copy(baseUrl = "https://example.com/Kavita")))
        assertNotEquals(key, canonicalAccountKey(session.copy(baseUrl = "https://example.com/kavita")))
        assertEquals(key, canonicalAccountKey(session.copy(username = "alice")))
        assertNotEquals(key, canonicalAccountKey(session.copy(username = "bob")))
        assertNotEquals(key, canonicalAccountKey(session.copy(baseUrl = "https://example.com:444/Kavita")))
        assertNotEquals(canonicalAccountKey(session.copy(username = "", apiKey = "a")), canonicalAccountKey(session.copy(username = "", apiKey = "b")))
        assertNotEquals(canonicalAccountKey(session.copy(baseUrl = "https://example.com/Kavita/Sub")), canonicalAccountKey(session.copy(baseUrl = "https://example.com/Kavita/sub")))
        val emptyKey = canonicalAccountKey(KavitaSession())
        assertTrue(emptyKey.startsWith("v2:")); assertEquals(67, emptyKey.length)
        assertEquals(emptyKey, canonicalAccountKey(KavitaSession()))
        assertNotEquals(key, emptyKey)
        assertNotEquals(canonicalAccountKey(session.copy(username = "", apiKey = "a")), emptyKey)
    }
}
