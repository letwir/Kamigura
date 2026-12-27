package li.mof.kamigura.download

import java.nio.file.Files
import java.nio.charset.Charset
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.xml.sax.SAXException

class OfflineImageEpubTest {
    @Test
    fun transparentSvgContentsHotspotsKeepOneImagePerSpine() {
        val links = (0 until 16).joinToString("") {
            "<a xlink:href='next.xhtml' target='_top'><rect fill-opacity='0.0' x='$it' y='188' width='114' height='126'/></a>"
        }
        withEpub(listOf("page.xhtml" to hotspotSvg(links), "next.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"),
            prefix = "<!DOCTYPE html>", head = "<link rel='stylesheet' href='style/book.css'/><script src='../../js/kobo.js'/>",
            extraEntries = mapOf("style/book.css" to "@charset \"UTF-8\"; html, body { margin:0; padding:0; font-size:0; -webkit-user-select:none; } svg { margin:0; padding:0; }")) {
            assertEquals(listOf("OPS/image.jpg", "OPS/image.jpg"), offlineEpubImageEntries(it))
        }
    }

    @Test
    fun visibleOrUnknownSvgLinkContentIsNeverDiscarded() {
        for (content in listOf(
            "<rect width='20' height='20'/>", "<rect fill-opacity='0.1'/>", "<rect fill-opacity='1e-999'/>",
            "<rect fill-opacity='0' stroke='red'/>", "<rect fill-opacity='0' stroke-width='1'/>",
            "<rect fill-opacity='0' style='fill-opacity:1'/>", "<rect fill-opacity='0' filter='url(#paint)'/>",
            "<rect fill-opacity='0'><animate attributeName='fill-opacity' to='1'/></rect>",
            "<text>Visible</text>", "<image xlink:href='image.jpg'/>",
            "<g><rect fill-opacity='0'/></g>")) {
            assertUnsupported(listOf("page.xhtml" to hotspotSvg("<a xlink:href='page.xhtml'>$content</a>")))
        }
        assertUnsupported(listOf("page.xhtml" to hotspotSvg("<a xlink:href='page.xhtml' style='stroke:red'><rect fill-opacity='0'/></a>")))
        assertUnsupported(listOf("page.xhtml" to "<svg xmlns='http://www.w3.org/2000/svg'><a href='page.xhtml'><image href='image.jpg'/></a></svg>"))
    }

    @Test
    fun inheritedOrCssPaintingCannotMakeAnInvisibleHotspotVisible() {
        val link = "<a xlink:href='page.xhtml'><rect fill-opacity='0.0'/></a>"
        for (body in listOf(hotspotSvg(link, "stroke='red'"), hotspotSvg(link, "style='stroke:red'"),
            hotspotSvg("<g stroke='red'>$link</g>"))) assertUnsupported(listOf("page.xhtml" to body))
        for (css in listOf("svg {stroke:red}", "rect {fill-opacity:1}", "* {stroke:red}",
            "@import 'https://example.com/paint.css';", "svg {filter:url(https://example.com/filter)}",
            "@media all {rect {stroke:red}}")) {
            for (head in listOf("<style>$css</style>", "<link rel='stylesheet' href='style.css'/>")) {
                withEpub(listOf("page.xhtml" to hotspotSvg(link)), listOf("image.jpg"), head = head,
                    extraEntries = mapOf("style.css" to css)) { expectUnsupported { offlineEpubImageEntries(it) } }
            }
        }
        withEpub(listOf("page.xhtml" to hotspotSvg(link)), listOf("image.jpg"),
            prefix = "<?xml-stylesheet type='text/css' href='paint.css'?><!DOCTYPE html>",
            extraEntries = mapOf("paint.css" to "rect {stroke:red}")) {
            expectUnsupported { offlineEpubImageEntries(it) }
        }
    }

    @Test
    fun hotspotLinksAndStylesheetsMustStayInsideTheArchive() {
        for (href in listOf("https://example.com/page.xhtml", "//example.com/page.xhtml", "file:///outside.xhtml",
            "javascript:run()", "/page.xhtml", "../../outside.xhtml", "%2e%2e/%2e%2e/outside.xhtml",
            "page.xhtml?x=1", "missing.xhtml", "image.jpg")) {
            assertUnsupported(listOf("page.xhtml" to hotspotSvg("<a xlink:href='$href'><rect fill-opacity='0'/></a>")))
        }
        assertUnsupported(listOf("page.xhtml" to hotspotSvg("<a href='page.xhtml' xlink:href='https://example.com/outside'><rect fill-opacity='0'/></a>")))
        for (href in listOf("https://example.com/style.css", "../../outside.css", "missing.css")) {
            withEpub(listOf("page.xhtml" to hotspotSvg("<a href='page.xhtml'><rect fill-opacity='0'/></a>")),
                listOf("image.jpg"), head = "<link rel='stylesheet' href='$href'/>") {
                expectUnsupported { offlineEpubImageEntries(it) }
            }
        }
    }

    @Test
    fun hotspotStyleRestrictionsDoNotChangePagesWithoutLinks() {
        withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"),
            head = "<style>svg {stroke:red}</style><link rel='stylesheet' href='missing.css'/>") {
            assertEquals(listOf("OPS/image.jpg"), offlineEpubImageEntries(it))
        }
    }

    private fun hotspotSvg(content: String, attributes: String = "") =
        "<div class='main'><svg xmlns='http://www.w3.org/2000/svg' xmlns:xlink='http://www.w3.org/1999/xlink' viewBox='0 0 1350 1920' $attributes><image width='1350' height='1920' xlink:href='image.jpg'/>$content</svg></div>"

    @Test
    fun bareHtmlDoctypeWithCommercialSvgAndHeadScriptKeepsEverySpineItem() {
        val page = "<div><svg xmlns='http://www.w3.org/2000/svg' xmlns:xlink='http://www.w3.org/1999/xlink' viewBox='0 0 1440 2048'><image width='1440' height='2048' xlink:href='../images/z.jpg'/></svg></div>"
        for (count in listOf(2, 185, 199)) {
            withEpub((0 until count).map { "pages/${count - it}.xhtml" to page }, listOf("images/z.jpg"),
                prefix = "<?xml version='1.0' encoding='UTF-8'?>\n<!DOCTYPE html>",
                head = "<script src='../../js/kobo.js'/>") {
                assertEquals(List(count) { "OPS/images/z.jpg" }, offlineEpubImageEntries(it))
            }
        }
    }

    @Test
    fun bareDoctypeAllowsXmlWhitespaceCommentsAndProcessingInstructions() {
        for (prefix in listOf("<!DOCTYPE\nhtml \t>",
            "\uFEFF<?xml version='1.0'?><!-- <!DOCTYPE html [<!ENTITY fake 'x'>]> --><?test data?><!DOCTYPE html>")) {
            withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"), prefix = prefix) {
                assertEquals(listOf("OPS/image.jpg"), offlineEpubImageEntries(it))
            }
        }
    }

    @Test
    fun bareDoctypeWorksInUtf16WithoutWeakeningSubsetRejection() {
        for (encoding in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            for (bom in listOf("", "\uFEFF")) {
                val declaration = "$bom<?xml version='1.0' encoding='${encoding.name()}'?>"
                withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"),
                    prefix = "$declaration<!DOCTYPE html>", encoding = encoding) {
                    assertEquals(listOf("OPS/image.jpg"), offlineEpubImageEntries(it))
                }
                withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"),
                    prefix = "$declaration<!-- <!DOCTYPE html> --><!DOCTYPE html [<!ENTITY unused 'x'>]>", encoding = encoding) {
                    expectUnsupported { offlineEpubImageEntries(it) }
                }
            }
        }
    }

    @Test
    fun rejectsAllSubsetsAndExternalDoctypesEvenWithoutEntityReferences() {
        for (prefix in listOf(
            "<!DOCTYPE html []>",
            "<!DOCTYPE html [<!-- harmless-looking subset -->]>",
            "<!DOCTYPE html [<!ENTITY unused 'text'>]>",
            "<!DOCTYPE html [<!ENTITY % remote SYSTEM 'http://127.0.0.1:9/remote.dtd'>%remote;]>",
            "<!DOCTYPE html [<!ENTITY file SYSTEM 'file:///nonexistent'>]>",
            "<!DOCTYPE html SYSTEM 'inside.dtd'>",
            "<!DOCTYPE html PUBLIC '-//W3C//DTD XHTML 1.1//EN' 'http://127.0.0.1:9/remote.dtd'>",
            "<!-- <!DOCTYPE html> --><?fake data?><!DOCTYPE html [<!ENTITY unused 'x'>]>",
            "<?fake data='<!DOCTYPE html>'?><!DOCTYPE html [<!ENTITY unused 'x'>]>",
            "<!DOCTYPE html><!DOCTYPE html [<!ENTITY unused 'x'>]>"
        )) {
            withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"), prefix = prefix) {
                expectUnsupported { offlineEpubImageEntries(it) }
            }
        }
    }

    @Test
    fun bareDoctypeDoesNotPermitBodyScriptsOrNovelProse() {
        for (body in listOf("<script src='kobo.js'/><img src='image.jpg'/>", "<p>Novel prose</p>")) {
            withEpub(listOf("page.xhtml" to body), listOf("image.jpg"), prefix = "<!DOCTYPE html>") {
                expectUnsupported { offlineEpubImageEntries(it) }
            }
        }
    }

    @Test
    fun metadataDoctypesRemainUnsupported() {
        withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"),
            transformOpf = { "<!DOCTYPE html>$it" }) { expectUnsupported { offlineEpubImageEntries(it) } }
    }

    @Test
    fun doctypeGateFailsClosedForOtherEncodingsWithoutChangingLegacyXml() {
        val declaration = "<?xml version='1.0' encoding='ISO-8859-1'?>"
        withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"),
            prefix = declaration, encoding = Charsets.ISO_8859_1, head = "<title>caf\u00e9</title>") {
            assertEquals(listOf("OPS/image.jpg"), offlineEpubImageEntries(it))
        }
        for (encoding in listOf("ISO-8859-1", "ISO-2022-JP")) {
            withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"),
                prefix = "<?xml version='1.0' encoding='$encoding'?><!DOCTYPE html>") {
                expectUnsupported { offlineEpubImageEntries(it) }
            }
        }
    }

    @Test
    fun spineOrderIncludesSvgCoverAndRepeatedImageWithoutFilenameSorting() {
        withEpub(
            pages = listOf(
                "titlepage.xhtml" to "<svg xmlns='http://www.w3.org/2000/svg' xmlns:link='http://www.w3.org/1999/xlink'><image link:href='images/z.jpg'/></svg>",
                "pages/10.xhtml" to "<img src='../images/a.jpg'/>",
                "pages/2.xhtml" to "<img src='../images/a.jpg'/>"
            ), images = listOf("images/z.jpg", "images/a.jpg")
        ) { assertEquals(listOf("OPS/images/z.jpg", "OPS/images/a.jpg", "OPS/images/a.jpg"), offlineEpubImageEntries(it)) }
    }

    @Test
    fun resolvesNestedOpfAndPercentEncodedImagePathsAndIgnoresHeadMetadata() {
        withEpub(listOf("pages/p.xhtml" to "<img src='../images/page%201.jpg'/>"), listOf("images/page 1.jpg")) {
            assertEquals(listOf("OPS/images/page 1.jpg"), offlineEpubImageEntries(it))
        }
        assertEquals("OPS/image.jpg", resolveEpubEntry("OPS/pages/p.xhtml", "../image.jpg"))
    }

    @Test
    fun imageOnlyCoverCannotMakeNovelSupported() {
        assertUnsupported(listOf("cover.xhtml" to "<img src='image.jpg'/>", "novel.xhtml" to "<p>Novel prose</p>"))
    }

    @Test
    fun doesNotSkipEmptyMultiImageMissingOrVectorPages() {
        for (body in listOf("", "<img src='missing.jpg'/>", "<img src='image.jpg'/><img src='image.jpg'/>",
            "<svg xmlns='http://www.w3.org/2000/svg'><rect/><image href='image.jpg'/></svg>",
            "<svg xmlns='http://www.w3.org/2000/svg'><text>Caption</text><image href='image.jpg'/></svg>")) {
            assertUnsupported(listOf("page.xhtml" to body))
        }
    }

    @Test
    fun rejectsActiveContentProseAndUnsupportedSvgTransforms() {
        for (body in listOf("<script>run()</script><img src='image.jpg'/>", "<p>Caption<img src='image.jpg'/></p>",
            "<svg xmlns='http://www.w3.org/2000/svg'><g transform='rotate(30)'><image href='image.jpg'/></g></svg>")) {
            assertUnsupported(listOf("page.xhtml" to body))
        }
    }

    @Test
    fun archiveUrisCannotEscapeRootOrReferToNetworkOrFiles() {
        for (source in listOf("../../outside.jpg", "%2e%2e/%2e%2e/outside.jpg", "file:///tmp/image.jpg",
            "https://example.com/image.jpg", "//example.com/image.jpg", "/image.jpg", "image.jpg?x=1",
            "image.jpg#fragment", "..%5coutside.jpg", "%00.jpg")) {
            expectUnsupported { resolveEpubEntry("OPS/page.xhtml", source) }
        }
    }

    @Test
    fun rejectsDoctypeBeforeEntityExpansion() {
        withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"),
            prefix = "<!DOCTYPE html [<!ENTITY external SYSTEM 'file:///nonexistent'>]>") {
            expectUnsupported { offlineEpubImageEntries(it) }
        }
    }

    @Test
    fun boundsXmlAndRejectsXmlBaseRatherThanResolvingWrongImage() {
        assertUnsupported(listOf("page.xhtml" to "<div xml:base='other/'><img src='image.jpg'/></div>"))
        assertUnsupported(listOf("page.xhtml" to "<style>${" ".repeat(2 * 1024 * 1024)}</style><img src='image.jpg'/>"))
    }

    @Test
    fun keepsNonLinearSpineItemsAndRejectsMissingOrDuplicateManifestIds() {
        withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"),
            transformOpf = { it.replace("idref='p0'", "idref='p0' linear='no'") }) {
            assertEquals(listOf("OPS/image.jpg"), offlineEpubImageEntries(it))
        }
        for (transform in listOf<(String) -> String>(
            { it.replace("idref='p0'", "idref='missing'") },
            { it.replace("</manifest>", "<item id='p0' href='page.xhtml' media-type='application/xhtml+xml'/></manifest>") }
        )) {
            withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"), transformOpf = transform) {
                expectUnsupported { offlineEpubImageEntries(it) }
            }
        }
    }

    @Test
    fun allowlistedXhtmlDoctypesAndCaseInsensitiveHtmlDoctypeWorkWithoutNetwork() {
        for (prefix in listOf(
            "<!DOCTYPE HTML>",
            "<!DOCTYPE html PUBLIC '-//W3C//DTD XHTML 1.1//EN' 'http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd'>",
            "<!DOCTYPE html PUBLIC '-//W3C//DTD XHTML 1.0 Strict//EN' 'http://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd'>",
            "<!DOCTYPE html PUBLIC '-//W3C//DTD XHTML 1.0 Transitional//EN' 'http://www.w3.org/TR/xhtml1/DTD/xhtml1-transitional.dtd'>",
            "<!DOCTYPE html PUBLIC '-//W3C//DTD XHTML 1.0 Frameset//EN' 'http://www.w3.org/TR/xhtml1/DTD/xhtml1-frameset.dtd'>"
        )) {
            withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg"), prefix = prefix) {
                assertEquals(listOf("OPS/image.jpg"), offlineEpubImageEntries(it))
            }
        }
        // Internal subset on an otherwise allowlisted external DTD remains strictly rejected.
        withEpub(
            listOf("page.xhtml" to "<img src='image.jpg'/>"),
            listOf("image.jpg"),
            prefix = "<!DOCTYPE html PUBLIC '-//W3C//DTD XHTML 1.1//EN' 'http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd' [<!ENTITY unused 'x'>]>"
        ) {
            expectUnsupported { offlineEpubImageEntries(it) }
        }
    }

    @Test
    fun boundedCancelableStreamCapturesFirstFailureAndAllowsExactLimit() {
        withEpub(emptyList(), emptyList()) { zip ->
            val exact = BoundedCancelableInputStream(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 3, {})
            val bytes = ByteArray(3)
            assertEquals(3, exact.read(bytes, 0, bytes.size))
            assertEquals(-1, exact.read())
            exact.throwIfFailed()

            val ioFailure = IOException("read failed")
            val failingInput = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
                override fun read(): Int = throw ioFailure
            }
            val ioStream = BoundedCancelableInputStream(failingInput, 3, {})
            try {
                ioStream.read()
                fail("Expected IOException")
            } catch (failure: IOException) {
                assertEquals(ioFailure, failure)
            }
            runCatching { ioStream.read() } // Simulate a decoder that swallows a stream exception.
            try {
                ioStream.throwIfFailed()
                fail("Expected captured IOException")
            } catch (failure: IOException) {
                assertEquals(ioFailure, failure)
            }

            val callbackFailure = IllegalStateException("callback failed")
            val callbackStream = BoundedCancelableInputStream(
                ByteArrayInputStream(byteArrayOf(1)), 1, {}, { throw callbackFailure }
            )
            try {
                callbackStream.read()
                fail("Expected callback failure")
            } catch (failure: IllegalStateException) {
                assertEquals(callbackFailure, failure)
            }
            runCatching { callbackStream.read() } // Decoder regression: callback failure is swallowed.
            try {
                callbackStream.throwIfFailed()
                fail("Expected captured callback failure")
            } catch (failure: IllegalStateException) {
                assertEquals(callbackFailure, failure)
            }

            val cancelled = CancellationException("cancelled")
            val cancelStream = BoundedCancelableInputStream(ByteArrayInputStream(byteArrayOf(1)), 1, { throw cancelled })
            try {
                cancelStream.read()
                fail("Expected cancellation")
            } catch (failure: CancellationException) {
                assertEquals(cancelled, failure)
            }
        }
    }

    @Test
    fun boundedCancelableStreamCapturesLimitFailureFromSingleBulkAndSkip() {
        withEpub(emptyList(), emptyList()) {
            val single = BoundedCancelableInputStream(ByteArrayInputStream(byteArrayOf(1, 2)), 1, {})
            single.read()
            try { single.read(); fail("Expected single-byte limit failure") } catch (_: UnsupportedOfflineFormatException) {}
            try { single.throwIfFailed(); fail("Expected captured single-byte failure") } catch (_: UnsupportedOfflineFormatException) {}

            val bulk = BoundedCancelableInputStream(ByteArrayInputStream(byteArrayOf(1, 2)), 1, {})
            try { bulk.read(ByteArray(2), 0, 2); fail("Expected bulk limit failure") } catch (_: UnsupportedOfflineFormatException) {}
            try { bulk.throwIfFailed(); fail("Expected captured bulk failure") } catch (_: UnsupportedOfflineFormatException) {}

            val skip = BoundedCancelableInputStream(ByteArrayInputStream(byteArrayOf(1, 2)), 1, {})
            try { skip.skip(2); fail("Expected skip limit failure") } catch (_: UnsupportedOfflineFormatException) {}
            try { skip.throwIfFailed(); fail("Expected captured skip failure") } catch (_: UnsupportedOfflineFormatException) {}
        }
    }

    @Test
    fun saxExceptionWrappingCancellationExceptionIsRethrown() {
        withEpub(listOf("page.xhtml" to "<img src='image.jpg'/>"), listOf("image.jpg")) { zip ->
            val budget = EpubInspectionBudget(zip) {
                if (Thread.currentThread().stackTrace.any { it.methodName == "startElement" }) {
                    throw SAXException(CancellationException("cancelled"))
                }
            }
            try {
                readEpubXml(zip, "OPS/page.xhtml", allowHtmlDoctype = true, budget = budget)
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // Expected: CancellationException unwrapped from SAXException must propagate.
            }
        }
    }

    private fun assertUnsupported(pages: List<Pair<String, String>>) {
        withEpub(pages, listOf("image.jpg")) { expectUnsupported { offlineEpubImageEntries(it) } }
    }

    private fun expectUnsupported(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected unsupported EPUB")
        } catch (error: UnsupportedOfflineFormatException) {
            assertEquals(UnsupportedOfflineEpubMessage, error.message)
        }
    }

    private fun withEpub(
        pages: List<Pair<String, String>>,
        images: List<String>,
        prefix: String = "",
        transformOpf: (String) -> String = { it },
        head: String = "<title>Ignored metadata</title><style>body { color: black; }</style>",
        encoding: Charset = Charsets.UTF_8,
        extraEntries: Map<String, String> = emptyMap(),
        block: (ZipFile) -> Unit
    ) {
        val file = Files.createTempFile("image-epub", ".epub").toFile()
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                fun entry(name: String, content: String, charset: Charset = Charsets.UTF_8) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.toByteArray(charset))
                    zip.closeEntry()
                }
                entry("META-INF/container.xml", "<container><rootfiles><rootfile full-path='OPS/content.opf' media-type='application/oebps-package+xml'/></rootfiles></container>")
                val manifest = pages.mapIndexed { index, page ->
                    "<item id='p$index' href='${page.first}' media-type='application/xhtml+xml'/>"
                }.joinToString("")
                val spine = pages.indices.joinToString("") { "<itemref idref='p$it'/>" }
                entry("OPS/content.opf", transformOpf("<package><manifest>$manifest</manifest><spine>$spine</spine></package>"))
                pages.forEach { (path, body) ->
                    entry("OPS/$path", "$prefix<html xmlns='http://www.w3.org/1999/xhtml'><head>$head</head><body>$body</body></html>", encoding)
                }
                images.forEach { entry("OPS/$it", "image") }
                extraEntries.forEach { (path, content) -> entry("OPS/$path", content) }
            }
            ZipFile(file).use(block)
        } finally {
            file.delete()
        }
    }
}
