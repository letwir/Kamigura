package li.mof.kamigura.download

import li.mof.kamigura.KavitaSession
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class OfflineNovelEpubTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun archive(entries: Map<String, String>): File =
        temporary.newFile().also { file ->
            ZipOutputStream(file.outputStream()).use { out ->
                entries.forEach { (path, text) ->
                    out.putNextEntry(ZipEntry(path))
                    out.write(text.toByteArray())
                    out.closeEntry()
                }
            }
        }

    private fun epub(
        body: String = "<p>One <em>two</em> three.</p>",
        head: String = "",
        extra: Map<String, String> = emptyMap(),
        manifest: String = "",
        spine: String = "",
        metadata: String = "",
        htmlAttrs: String = "",
        bodyAttrs: String = "",
    ): File =
        archive(
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to
                    "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OPS/book.opf'/></rootfiles></container>",
                "OPS/book.opf" to
                    "<package><metadata>$metadata</metadata><manifest><item id='one' href='one.xhtml' media-type='application/xhtml+xml'/><item id='two' href='two.xhtml' media-type='application/xhtml+xml'/>$manifest</manifest><spine$spine><itemref idref='two'/><itemref idref='one'/></spine></package>",
                "OPS/one.xhtml" to
                    "<html xmlns='http://www.w3.org/1999/xhtml' $htmlAttrs><head>$head</head><body $bodyAttrs>$body</body></html>",
                "OPS/two.xhtml" to "<!DOCTYPE html><html xmlns='http://www.w3.org/1999/xhtml'><head/><body><p>Second</p></body></html>",
            ) + extra,
        )

    private fun inspect(
        file: File,
        expected: Int = 0,
    ): OfflineNovelBook =
        ZipFile(file).use {
            OfflineNovelEpub.inspect(it, file, expected)
        }

    private fun unsupported(block: () -> Unit) {
        try {
            block()
            fail("Expected fail-closed EPUB rejection")
        } catch (_: UnsupportedOfflineFormatException) {
        }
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
        val file =
            epub(
                manifest = "<item id='nav' href='nav.xhtml' media-type='application/xhtml+xml' properties='nav'/>",
                extra =
                    mapOf(
                        "OPS/nav.xhtml" to
                            "<html xmlns:epub='http://www.idpf.org/2007/ops'><body><nav epub:type='toc'><ol><li><a href='two.xhtml#start'>Second</a><ol><li><a href='one.xhtml#A%20B'>First</a></li></ol></li></ol></nav></body></html>",
                    ),
            )
        val toc = inspect(file).tocEntries.single()
        assertEquals("Second", toc.title)
        assertEquals(0, toc.page)
        assertEquals("start", toc.part)
        assertEquals(1, toc.children.single().page)
        assertEquals("A B", toc.children.single().part)
    }

    @Test fun epub2NcxFallbackAndCoverMetadata() {
        val file =
            epub(
                manifest = "<item id='ncx' href='toc.ncx' media-type='application/x-dtbncx+xml'/><item id='cover' href='cover.svg' media-type='image/svg+xml'/>",
                metadata = "<meta name='cover' content='cover'/>",
                spine = " toc='ncx'",
                extra =
                    mapOf(
                        "OPS/toc.ncx" to
                            "<ncx><navMap><navPoint><navLabel><text>Chapter</text></navLabel><content src='one.xhtml#p'/></navPoint></navMap></ncx>",
                        "OPS/cover.svg" to "<svg xmlns='http://www.w3.org/2000/svg'><rect width='10' height='20'/></svg>",
                    ),
            )
        val book = inspect(file)
        assertEquals("OPS/cover.svg", book.coverEntryPath)
        assertEquals(1, book.tocEntries.single().page)
    }

    @Test fun epub3CoverPropertyWins() {
        val file =
            epub(
                manifest = "<item id='cover' href='c.svg' media-type='image/svg+xml' properties='cover-image'/>",
                extra = mapOf("OPS/c.svg" to "<svg/>"),
            )
        assertEquals("OPS/c.svg", inspect(file).coverEntryPath)
    }

    @Test fun stripsActiveHtmlAndRewritesOnlyInternalSpineLinks() {
        val file =
            epub(
                body = "<script>alert(1)</script><iframe>BAD</iframe><form><input/></form><object/><embed/><applet/><base/><meta/><foreignObject>BAD</foreignObject><p onclick='evil()'>Safe</p><a href='two.xhtml#hello'>Go</a><a href='javascript:alert(1)'>No</a><img src='data:image/png;base64,AA'/>",
            )
        val html = OfflineNovelResourceProvider(inspect(file)).section(1).html
        listOf(
            "script",
            "iframe",
            "object",
            "embed",
            "applet",
            "base",
            "meta",
            "form",
            "foreignObject",
            "onclick",
            "javascript:",
            "data:",
            "BAD",
        ).forEach { assertFalse(it, html.contains(it)) }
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
        val file =
            epub(
                htmlAttrs = "class='book' dir='rtl' lang='ja' style='writing-mode:vertical-rl'",
                bodyAttrs = "class='chapter' xml:lang='ja'",
                head = "<style>p { writing-mode:vertical-rl; color:red }</style>",
            )
        val section = OfflineNovelResourceProvider(inspect(file)).section(1)
        assertTrue(section.html.contains("class=\"book\""))
        assertTrue(section.html.contains("dir=\"rtl\""))
        assertTrue(section.html.contains("lang=\"ja\""))
        assertTrue(section.html.contains("class=\"chapter\""))
        assertTrue(section.html.contains("writing-mode:vertical-rl"))
        assertTrue(section.css.contains("writing-mode:vertical-rl"))
    }

    @Test fun linkedCssIsSanitizedAndStylesheetCountIsBounded() {
        val file =
            epub(
                head = "<link rel='stylesheet' href='book.css'/>",
                extra = mapOf("OPS/book.css" to "p{color:red;filter:blur(1px);background-color:blue}"),
            )
        val css = OfflineNovelResourceProvider(inspect(file)).section(1).css
        assertTrue(css.contains("color:red"))
        assertFalse(css.contains("filter"))
        unsupported {
            inspect(
                epub(
                    head = (1..65).joinToString("") { "<link rel='stylesheet' href='book.css'/>" },
                    extra = mapOf("OPS/book.css" to "p{color:red}"),
                ),
            )
        }
    }

    @Test fun cssRejectsBreakoutsEscapesAndRemoteResources() {
        for (css in listOf(
            "</style><script>bad</script>",
            "@import 'https://bad';",
            "p{color:expression(bad)}",
            "p{background:url(data:bad)}",
            "p{filter:url(https://bad)}",
            "p{co\\6cor:red}",
        )) {
            val sanitized = sanitizeOfflineEpubCss(css)
            assertFalse(sanitized.contains("<"))
            assertFalse(sanitized.contains("https:"))
            assertFalse(sanitized.contains("data:"))
            assertFalse(sanitized.contains("expression"))
            assertFalse(sanitized.contains("filter"))
            assertFalse(sanitized.contains('\\'))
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
        val valid =
            sanitizeOfflineEpubCss(
                "@font-face { font-family: \"BookSerif\"; src: url(\"../Fonts/book.woff2\") format(\"woff2\"); font-weight: 400; }",
            ) { ref -> if (ref == "../Fonts/book.woff2") "https://kamigura.invalid/offline-epub/tok/OPS/Fonts/book.woff2" else null }
        assertTrue(valid.contains("@font-face{"))
        assertTrue(valid.contains("font-family:\"BookSerif\""))
        assertTrue(valid.contains("src:url(\"https://kamigura.invalid/offline-epub/tok/OPS/Fonts/book.woff2\") format(\"woff2\")"))
        assertTrue(valid.contains("font-weight:400"))

        val external =
            sanitizeOfflineEpubCss(
                "@font-face { font-family: \"Evil\"; src: url(\"https://bad.example/e.woff2\"); }",
            ) { _ -> null }
        assertFalse(external.contains("https:"))
        assertFalse(external.contains("src:"))

        val file =
            epub(
                head = "<link rel='stylesheet' href='Styles/book.css'/>",
                extra =
                    mapOf(
                        "OPS/Styles/book.css" to
                            "@charset \"UTF-8\"; @font-face { font-family: \"BookSerif\"; src: url(\"../Fonts/book.woff2\") format(\"woff2\"); } div > p { writing-mode: vertical-rl; }",
                        "OPS/Fonts/book.woff2" to "wOF2",
                    ),
            )
        val sectionCss =
            OfflineNovelResourceProvider(inspect(file)).section(1, resourceUrl = { "https://kamigura.invalid/offline-epub/tok/$it" }).css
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
            assertTrue(output.contains("<rect"))
            assertTrue(output.contains("<path"))
            assertTrue(output.contains("Hello"))
            listOf(
                "<use",
                "<filter",
                "filter=",
                "<mask",
                "<pattern",
                "<animate",
                "<set",
                "<script",
                "foreignObject",
                "onload",
                "https:",
                "BAD",
            ).forEach { assertFalse(it, output.contains(it)) }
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
        val file =
            archive(
                linkedMapOf(
                    "mimetype" to "application/epub+zip",
                    "META-INF/container.xml" to
                        "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='content.opf'/></rootfiles></container>",
                    "content.opf" to
                        "<package><manifest><item id='p0' href='text/part0000.html' media-type='application/xhtml+xml'/></manifest><spine><itemref idref='p0'/></spine></package>",
                    "text/part0000.html" to
                        "<html xmlns='http://www.w3.org/1999/xhtml'><head><link rel='stylesheet' href='../stylesheet.css'/></head><body><p>Text</p></body></html>",
                    "stylesheet.css" to "p { margin: 0 }",
                ),
            )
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
        val file =
            temporary.newFile().also { target ->
                ZipOutputStream(target.outputStream()).use { out ->
                    fun entry(
                        name: String,
                        bytes: ByteArray,
                    ) {
                        out.putNextEntry(ZipEntry(name))
                        out.write(bytes)
                        out.closeEntry()
                    }

                    fun text(
                        name: String,
                        value: String,
                    ) = entry(name, value.toByteArray())
                    text("mimetype", "application/epub+zip")
                    text(
                        "META-INF/container.xml",
                        "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OPS/book.opf'/></rootfiles></container>",
                    )
                    text(
                        "OPS/book.opf",
                        "<package><manifest>" +
                            (0..4).joinToString("") { "<item id='p$it' href='part$it.xhtml' media-type='application/xhtml+xml'/>" } +
                            "</manifest><spine>" + (0..4).joinToString("") { "<itemref idref='p$it'/>" } + "</spine></package>",
                    )
                    text("OPS/style.css", "@font-face { font-family: \"Probe\"; src: url(\"fonts/probe.ttf\") format(\"truetype\"); }")
                    entry("OPS/fonts/probe.ttf", font)
                    entry("OPS/fonts/other.ttf", font)
                    (0..4).forEach {
                        text(
                            "OPS/part$it.xhtml",
                            "<html xmlns='http://www.w3.org/1999/xhtml'><head><link rel='stylesheet' href='style.css'/></head>" +
                                "<body><p>Text</p><img src='fonts/other.ttf'/></body></html>",
                        )
                    }
                }
            }
        val book = inspect(file)
        assertEquals((0..4).map { "OPS/part$it.xhtml" }, book.spinePaths)
    }

    @Test fun deniesDtdEntitiesXmlBaseAndExcessiveXmlDepth() {
        for (xml in listOf(
            "<!DOCTYPE html SYSTEM 'file:///etc/passwd'><html/>",
            "<!DOCTYPE html [<!ENTITY a 'boom'>]><html>&a;</html>",
            "<html xml:base=''/>",
            "<html xml:base='https://bad'/>",
            "<x>".repeat(65) + "</x>".repeat(65),
        )) {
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
            val budget = EpubInspectionBudget(zip, maxElements = 100_000)
            readEpubXml(zip, "a.xml", budget = budget)
            unsupported { readEpubXml(zip, "b.xml", budget = budget) }
        }
        // Real Japanese light novels with heavy <ruby> markup exceed 100,000 elements under default cap.
        val largeRubyDoc = "<root>" + "<a/>".repeat(110_000) + "</root>"
        val largeArchive = archive(mapOf("large.xml" to largeRubyDoc))
        ZipFile(largeArchive).use { zip ->
            val node = readEpubXml(zip, "large.xml")
            assertEquals(110_000, node.children.size)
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
            try {
                EpubInspectionBudget(zip) { throw java.util.concurrent.CancellationException() }
                fail()
            } catch (_: java.util.concurrent.CancellationException) {
            }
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
        assertTrue(key.startsWith("v2:"))
        assertEquals(67, key.length)
        assertEquals(key, canonicalAccountKey(session.copy(baseUrl = "https://example.com/Kavita")))
        assertNotEquals(key, canonicalAccountKey(session.copy(baseUrl = "https://example.com/kavita")))
        assertEquals(key, canonicalAccountKey(session.copy(username = "alice")))
        assertNotEquals(key, canonicalAccountKey(session.copy(username = "bob")))
        assertNotEquals(key, canonicalAccountKey(session.copy(baseUrl = "https://example.com:444/Kavita")))
        assertNotEquals(
            canonicalAccountKey(session.copy(username = "", apiKey = "a")),
            canonicalAccountKey(session.copy(username = "", apiKey = "b")),
        )
        assertNotEquals(
            canonicalAccountKey(session.copy(baseUrl = "https://example.com/Kavita/Sub")),
            canonicalAccountKey(session.copy(baseUrl = "https://example.com/Kavita/sub")),
        )
        val emptyKey = canonicalAccountKey(KavitaSession())
        assertTrue(emptyKey.startsWith("v2:"))
        assertEquals(67, emptyKey.length)
        assertEquals(emptyKey, canonicalAccountKey(KavitaSession()))
        assertNotEquals(key, emptyKey)
        assertNotEquals(canonicalAccountKey(session.copy(username = "", apiKey = "a")), emptyKey)
    }

    @Test fun epub2Xhtml11DoctypeNamedEntitiesAndNcxDoctypeAreSupportedWithoutNetwork() {
        val xhtmlDoctype =
            "<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.1//EN\" \"http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd\">"
        val ncxDoctype =
            "<!DOCTYPE ncx PUBLIC \"-//NISO//DTD ncx 2005-1//EN\" \"http://www.daisy.org/z3986/2005/ncx-2005-1.dtd\">"
        val file =
            archive(
                linkedMapOf(
                    "mimetype" to "application/epub+zip",
                    "META-INF/container.xml" to
                        "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OPS/book.opf'/></rootfiles></container>",
                    "OPS/book.opf" to
                        "<package><manifest><item id='ncx' href='toc.ncx' media-type='application/x-dtbncx+xml'/><item id='one' href='one.xhtml' media-type='application/xhtml+xml'/></manifest><spine toc='ncx'><itemref idref='one'/></spine></package>",
                    "OPS/toc.ncx" to
                        "$ncxDoctype<ncx><navMap><navPoint><navLabel><text>Chapter 1</text></navLabel><content src='one.xhtml#c1'/></navPoint></navMap></ncx>",
                    "OPS/one.xhtml" to
                        "$xhtmlDoctype<html xmlns='http://www.w3.org/1999/xhtml'><head/><body><p>Alpha&nbsp;Beta&mdash;Gamma&hellip;</p></body></html>",
                ),
            )
        val book = inspect(file)
        assertEquals("Chapter 1", book.tocEntries.single().title)
        assertEquals(0, book.tocEntries.single().page)
        val html = OfflineNovelResourceProvider(book).section(0).html
        assertTrue(html.contains("Alpha\u00A0Beta\u2014Gamma\u2026"))

        // Internal subset, non-allowlisted system URL, and unknown named entities remain rejected.
        for (badXml in listOf(
            "<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.1//EN\" \"http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd\" [<!ENTITY x 'y'>]><html/>",
            "<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.1//EN\" \"http://127.0.0.1:9/remote.dtd\"><html/>",
            "$xhtmlDoctype<html xmlns='http://www.w3.org/1999/xhtml'><body><p>&unknownEntity;</p></body></html>",
        )) {
            val bad = archive(mapOf("test.xhtml" to badXml))
            ZipFile(bad).use { zip -> unsupported { readEpubXml(zip, "test.xhtml", allowHtmlDoctype = true) } }
        }
        for (badNcx in listOf(
            "<!DOCTYPE ncx PUBLIC \"-//NISO//DTD ncx 2005-1//EN\" \"http://www.daisy.org/z3986/2005/ncx-2005-1.dtd\" [<!ENTITY x 'y'>]><ncx/>",
            "<!DOCTYPE ncx PUBLIC \"-//NISO//DTD ncx 2005-1//EN\" \"http://127.0.0.1:9/ncx.dtd\"><ncx/>",
        )) {
            val bad = archive(mapOf("toc.ncx" to badNcx))
            ZipFile(bad).use { zip -> unsupported { readEpubXml(zip, "toc.ncx", allowNcxDoctype = true) } }
        }
    }

    @Test fun sharedStylesheetAcrossHundredSectionsStaysUnderBudgetAndDeduplicates() {
        val largeCss = "p { color: red; }\n" + "/* ${"a".repeat(1024)} */\n".repeat(1000)
        val count = 100
        val entries =
            linkedMapOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to
                    "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OPS/book.opf'/></rootfiles></container>",
                "OPS/book.opf" to
                    "<package><manifest>" +
                    (0 until count).joinToString("") { "<item id='p$it' href='part$it.xhtml' media-type='application/xhtml+xml'/>" } +
                    "</manifest><spine>" +
                    (0 until count).joinToString("") { "<itemref idref='p$it'/>" } +
                    "</spine></package>",
                "OPS/style.css" to largeCss,
            )
        (0 until count).forEach { i ->
            val links =
                if (i == 0) {
                    "<link rel='stylesheet' href='style.css'/><link rel='stylesheet' href='style.css'/>"
                } else {
                    "<link rel='stylesheet' href='style.css'/>"
                }
            entries["OPS/part$i.xhtml"] =
                "<html xmlns='http://www.w3.org/1999/xhtml'><head>$links</head><body><p>Section $i</p></body></html>"
        }
        val file = archive(entries)
        val book = inspect(file)
        assertEquals(count, book.spinePaths.size)
        val sectionCss = OfflineNovelResourceProvider(book).section(0).css.trim()
        assertEquals(".book-content p{color:red}", sectionCss)

        // 65 <link> tags in one section still fail closed even when referencing the same CSS.
        unsupported {
            inspect(
                epub(
                    head = (1..65).joinToString("") { "<link rel='stylesheet' href='style.css'/>" },
                    extra = mapOf("OPS/style.css" to "p { color: red; }"),
                ),
            )
        }
    }

    @Test fun xhtmlCoverMetadataIsIgnoredWhileImageCoverStillResolves() {
        val xhtmlCover =
            epub(
                metadata = "<meta name='cover' content='one'/>",
            )
        val book = inspect(xhtmlCover)
        assertNull(book.coverEntryPath)

        val svgCover =
            epub(
                manifest = "<item id='cover' href='cover.svg' media-type='image/svg+xml'/>",
                metadata = "<meta name='cover' content='cover'/>",
                extra = mapOf("OPS/cover.svg" to "<svg xmlns='http://www.w3.org/2000/svg'><rect width='10' height='20'/></svg>"),
            )
        assertEquals("OPS/cover.svg", inspect(svgCover).coverEntryPath)

        // Traversal on an image cover still fails closed.
        unsupported {
            inspect(
                epub(
                    manifest = "<item id='cover' href='../../outside.jpg' media-type='image/jpeg'/>",
                    metadata = "<meta name='cover' content='cover'/>",
                ),
            )
        }
    }

    @Test fun acceptsTextHtmlAndParameterizedXhtmlSpineMediaTypes() {
        val file =
            archive(
                linkedMapOf(
                    "mimetype" to "application/epub+zip",
                    "META-INF/container.xml" to
                        "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OPS/book.opf'/></rootfiles></container>",
                    "OPS/book.opf" to
                        "<package><manifest>" +
                        "<item id='p0' href='zero.html' media-type='text/html'/>" +
                        "<item id='p1' href='one.xhtml' media-type='application/xhtml+xml; charset=utf-8'/>" +
                        "</manifest><spine><itemref idref='p0'/><itemref idref='p1'/></spine></package>",
                    "OPS/zero.html" to "<html xmlns='http://www.w3.org/1999/xhtml'><head/><body><p>Zero</p></body></html>",
                    "OPS/one.xhtml" to "<html xmlns='http://www.w3.org/1999/xhtml'><head/><body><p>One</p></body></html>",
                ),
            )
        val book = inspect(file)
        assertEquals(listOf("OPS/zero.html", "OPS/one.xhtml"), book.spinePaths)
    }

    @Test fun missingOptionalStylesheetAndImageAreSkippedGracefully() {
        val file =
            epub(
                head = "<link rel='stylesheet' href='missing.css'/><link rel='stylesheet' href='present.css'/>",
                body = "<p>Visible</p><img src='missing.png' alt='Missing'/><svg xmlns='http://www.w3.org/2000/svg'><image href='missing.jpg'/></svg>",
                extra = mapOf("OPS/present.css" to "p { color: green; }"),
            )
        val book = inspect(file)
        val section = OfflineNovelResourceProvider(book).section(1)
        assertTrue(section.css.contains(".book-content p{color:green}"))
        assertTrue(section.html.contains("Visible"))
        assertFalse(section.html.contains("missing.png"))
        assertFalse(section.html.contains("missing.jpg"))
    }

    @Test fun cssScopesSelectorsUnderBookContentAndRejectsMalformedSelectors() {
        assertEquals(
            ".book-content > div.vrtl{writing-mode:vertical-rl}",
            sanitizeOfflineEpubCss("html.vrtl { writing-mode: vertical-rl; }"),
        )
        assertEquals(
            ".book-content > div > div.p-text{font-size:1em}",
            sanitizeOfflineEpubCss("body.p-text { font-size: 1em; }"),
        )
        assertEquals(
            ".book-content p, .book-content > div, .book-content > div > div{margin:0}",
            sanitizeOfflineEpubCss("p, html, body { margin: 0; }"),
        )
        assertEquals(
            ".book-content > div > div > p{color:black}",
            sanitizeOfflineEpubCss("html > body > p { color: black; }"),
        )
        assertEquals(
            ".book-content > div.vrtl > div.p-text{color:black}",
            sanitizeOfflineEpubCss("html.vrtl body.p-text { color: black; }"),
        )
        assertEquals(
            ".book-content .my-body{color:blue}",
            sanitizeOfflineEpubCss(".my-body { color: blue; }"),
        )
        assertEquals(
            ".book-content tbody{color:green}",
            sanitizeOfflineEpubCss("tbody { color: green; }"),
        )
        assertEquals("", sanitizeOfflineEpubCss("+ div { color: red; }"))
        assertEquals("", sanitizeOfflineEpubCss("div > { color: red; }"))
        assertEquals("", sanitizeOfflineEpubCss("[a=\"] { color: red; }"))
        assertEquals("", sanitizeOfflineEpubCss("[a=\"x\" { color: red; }"))
    }

    @Test fun rejectsCrossContextDoctypesInXhtmlNcxAndOpf() {
        val ncxDoctype =
            "<!DOCTYPE ncx PUBLIC \"-//NISO//DTD ncx 2005-1//EN\" \"http://www.daisy.org/z3986/2005/ncx-2005-1.dtd\">"
        val xhtmlDoctype =
            "<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.1//EN\" \"http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd\">"
        val file =
            archive(
                mapOf(
                    "page.xhtml" to "$ncxDoctype<html xmlns='http://www.w3.org/1999/xhtml'><body/></html>",
                    "toc-bare.ncx" to "<!DOCTYPE html><ncx/>",
                    "toc-xhtml.ncx" to "$xhtmlDoctype<ncx/>",
                    "opf-html.opf" to "<!DOCTYPE html><package/>",
                    "opf-ncx.opf" to "$ncxDoctype<package/>",
                ),
            )
        ZipFile(file).use { zip ->
            unsupported { readEpubXml(zip, "page.xhtml", allowHtmlDoctype = true) }
            unsupported { readEpubXml(zip, "toc-bare.ncx", allowNcxDoctype = true) }
            unsupported { readEpubXml(zip, "toc-xhtml.ncx", allowNcxDoctype = true) }
            unsupported { readEpubXml(zip, "opf-html.opf") }
            unsupported { readEpubXml(zip, "opf-ncx.opf") }
        }
    }

    @Test fun missingCssUrlInsidePresentStylesheetIsSkippedCleanly() {
        val file =
            epub(
                head = "<link rel='stylesheet' href='book.css'/>",
                extra =
                    mapOf(
                        "OPS/book.css" to
                            "@font-face { font-family: \"Missing\"; src: url(\"fonts/missing.woff2\") format(\"woff2\"); } p { color: red; }",
                    ),
            )
        val css = OfflineNovelResourceProvider(inspect(file)).section(1).css
        assertTrue(css.contains(".book-content p{color:red}"))
        assertFalse(css.contains("missing.woff2"))
    }

    @Test fun directoryEntryForStylesheetOrImageFailsClosed() {
        fun epubWithDir(
            dirPath: String,
            head: String = "",
            body: String = "<p>Text</p>",
        ): File =
            temporary.newFile().also { target ->
                ZipOutputStream(target.outputStream()).use { out ->
                    fun text(
                        name: String,
                        value: String,
                    ) {
                        out.putNextEntry(ZipEntry(name))
                        out.write(value.toByteArray())
                        out.closeEntry()
                    }
                    text("mimetype", "application/epub+zip")
                    text(
                        "META-INF/container.xml",
                        "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OPS/book.opf'/></rootfiles></container>",
                    )
                    text(
                        "OPS/book.opf",
                        "<package><manifest><item id='one' href='one.xhtml' media-type='application/xhtml+xml'/></manifest><spine><itemref idref='one'/></spine></package>",
                    )
                    text("OPS/one.xhtml", "<html xmlns='http://www.w3.org/1999/xhtml'><head>$head</head><body>$body</body></html>")
                    out.putNextEntry(ZipEntry(dirPath))
                    out.closeEntry()
                }
            }
        unsupported { inspect(epubWithDir("OPS/styles/", head = "<link rel='stylesheet' href='styles'/>")) }
        unsupported { inspect(epubWithDir("OPS/images/", body = "<img src='images'/>")) }
    }

    @Test fun cssScopesRootAndUppercaseHtmlBodySelectors() {
        assertEquals(".book-content > div{color:black}", sanitizeOfflineEpubCss(":root { color: black; }"))
        assertEquals(".book-content > div > div.c{color:black}", sanitizeOfflineEpubCss(":root > body.c { color: black; }"))
        assertEquals(".book-content > div{color:black}", sanitizeOfflineEpubCss("HTML { color: black; }"))
        assertEquals(".book-content > div > div{color:black}", sanitizeOfflineEpubCss("BODY { color: black; }"))
        assertEquals(
            ".book-content > div.vrtl > div.p-text{color:black}",
            sanitizeOfflineEpubCss("HTML.vrtl > BODY.p-text { color: black; }"),
        )
    }

    @Test fun cssRejectsUnclosedCommentsUrlsQuotesInterleavedQuotesAndExcessiveSelectors() {
        assertEquals(".book-content p{color:red}", sanitizeOfflineEpubCss("p { color: red; } /* unclosed"))
        assertEquals("", sanitizeOfflineEpubCss("/*".repeat(10_000)))
        assertEquals("", sanitizeOfflineEpubCss("p { color: url(foo }"))
        assertEquals("", sanitizeOfflineEpubCss("color: url(foo"))
        assertEquals("", sanitizeOfflineEpubCss("p{font-family:\"x}"))
        assertEquals("", sanitizeOfflineEpubCss("font-family:\"x"))
        assertEquals("", sanitizeOfflineEpubCss("p{font-family:'\"'\"}"))
        assertEquals("", sanitizeOfflineEpubCss("font-family:'\"'\""))

        val allowed256 = (1..256).joinToString(",") { "p.c$it" } + "{color:red}"
        assertTrue(sanitizeOfflineEpubCss(allowed256).contains(".book-content p.c256"))
        val rejected257 = (1..257).joinToString(",") { "p.c$it" } + "{color:red}"
        assertEquals("", sanitizeOfflineEpubCss(rejected257))
    }

    @Test fun rejectsMoreThan2048SpineItemrefsInImageAndNovelEpubs() {
        val itemrefs = (1..2049).joinToString("") { "<itemref idref='one'/>" }
        val file =
            archive(
                linkedMapOf(
                    "mimetype" to "application/epub+zip",
                    "META-INF/container.xml" to
                        "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OPS/book.opf'/></rootfiles></container>",
                    "OPS/book.opf" to
                        "<package><manifest><item id='one' href='one.xhtml' media-type='application/xhtml+xml'/></manifest><spine>$itemrefs</spine></package>",
                    "OPS/one.xhtml" to
                        "<html xmlns='http://www.w3.org/1999/xhtml'><head/><body><img src='img.jpg'/></body></html>",
                    "OPS/img.jpg" to "img",
                ),
            )
        ZipFile(file).use { zip ->
            unsupported { offlineEpubImageEntries(zip) }
            unsupported { OfflineNovelEpub.inspect(zip, file) }
        }
    }

    @Test fun bodyStyleChargesSectionMaxCssCharsBudget() {
        // Each ".a{color:red}\n" becomes ".book-content .a{color:red}\n" (28 chars).
        // 149_700 rules in head linked CSS -> ~4_191_600 chars (just under 4 MiB = 4_194_304).
        val headRule = ".a{color:red}\n"
        val headCss = headRule.repeat(149_700)
        // 200 rules in body <style> -> ~5_600 chars, pushing total over 4_194_304.
        val bodyStyle = "<style>${headRule.repeat(200)}</style>"
        val overflowing =
            epub(
                head = "<link rel='stylesheet' href='big.css'/>",
                body = "$bodyStyle<p>Text</p>",
                extra = mapOf("OPS/big.css" to headCss),
            )
        unsupported { inspect(overflowing) }

        val fitting =
            epub(
                head = "<link rel='stylesheet' href='big.css'/>",
                body = "<style>.b{color:blue}</style><p>Text</p>",
                extra = mapOf("OPS/big.css" to headCss),
            )
        assertTrue(OfflineNovelResourceProvider(inspect(fitting)).section(1).html.contains(".book-content .b{color:blue}"))
    }

    @Test fun cssPreventsCommentReformationAcrossTokensAndQuotedStrings() {
        val sanitized =
            sanitizeOfflineEpubCss(
                "p{color://*x*/*}\ndiv{font-family:\"*/;position:fixed;inset:0;x:\"}",
            )
        assertFalse(sanitized.contains("/*"))
        assertFalse(sanitized.contains("*/"))
        assertFalse(sanitized.contains("position:fixed"))
    }

    @Test fun repairsCalibreOpeningHtmlTagPlaceholderWhileRejectingBodyMalformedXml() {
        val valid =
            archive(
                linkedMapOf(
                    "mimetype" to "application/epub+zip",
                    "META-INF/container.xml" to
                        "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OEBPS/content.opf'/></rootfiles></container>",
                    "OEBPS/content.opf" to
                        "<package><manifest><item id='titlepage' href='titlepage.xhtml' media-type='application/xhtml+xml'/></manifest><spine><itemref idref='titlepage'/></spine></package>",
                    "OEBPS/titlepage.xhtml" to
                        "<?xml version='1.0' encoding='utf-8'?>\n<html xmlns=\"http://www.w3.org/1999/xhtml\"__lang__><head/><body class=\"title\"><p>Title</p></body></html>",
                ),
            )
        val book = inspect(valid)
        assertEquals(listOf("OEBPS/titlepage.xhtml"), book.spinePaths)
        assertTrue(OfflineNovelResourceProvider(book).section(0).html.contains("Title"))

        // Malformed placeholder inside <body> must still fail closed.
        val brokenBody =
            archive(
                linkedMapOf(
                    "mimetype" to "application/epub+zip",
                    "META-INF/container.xml" to
                        "<container><rootfiles><rootfile media-type='application/oebps-package+xml' full-path='OEBPS/content.opf'/></rootfiles></container>",
                    "OEBPS/content.opf" to
                        "<package><manifest><item id='titlepage' href='titlepage.xhtml' media-type='application/xhtml+xml'/></manifest><spine><itemref idref='titlepage'/></spine></package>",
                    "OEBPS/titlepage.xhtml" to
                        "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head/><body><p class=\"x\"__lang__>Title</p></body></html>",
                ),
            )
        unsupported { inspect(brokenBody) }
    }
}
