package li.mof.kamigura.reader

import java.io.File
import li.mof.kamigura.NovelReadingMode
import li.mof.kamigura.NovelSettings
import li.mof.kamigura.NovelWritingStyle
import li.mof.kamigura.reader.novel.NovelReaderOverrides
import li.mof.kamigura.reader.novel.resolveNovelReaderPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NovelReaderVerticalLayoutTest {
    private fun appFile(relativeToApp: String): File {
        val candidates = listOf(File(relativeToApp), File("app", relativeToApp))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativeToApp from ${File(".").absolutePath}")
    }

    private fun novelReaderScript(): String =
        appFile("src/main/assets/novel-reader.js").readText().replace("\r\n", "\n")

    private fun layoutFunction(script: String): String {
        val start = script.indexOf("function layout(")
        val end = script.indexOf("function relayout(", start)
        assertTrue("layout() function not found", start >= 0 && end > start)
        return script.substring(start, end)
    }

    private fun scrollBlock(layout: String): String {
        val start = layout.indexOf("if (isScrollMode()) {")
        val end = layout.indexOf("return state();\n        }", start)
        assertTrue("isScrollMode() block not found", start >= 0 && end > start)
        return layout.substring(start, end)
    }

    private fun pagedBlock(layout: String): String {
        val scrollEnd = layout.indexOf("return state();\n        }")
        assertTrue("paged block boundary not found", scrollEnd >= 0)
        return layout.substring(scrollEnd)
    }

    @Test
    fun verticalWritingModePropagatesToBookRootAndSingleChildDivWrapper() {
        val layout = layoutFunction(novelReaderScript())
        val preamble = layout.substringBefore("if (isScrollMode()) {")

        assertTrue(preamble.contains("const writingMode = vertical ? 'vertical-rl' : 'horizontal-tb';"))
        assertTrue(preamble.contains("root.children.length === 1 && root.firstElementChild.matches('div')"))
        assertTrue(preamble.contains("readerStyle(book, 'writing-mode', writingMode);"))
        assertTrue(preamble.contains("readerStyle(root, 'writing-mode', writingMode);"))
        assertTrue(preamble.contains("if (bodyWrapper) readerStyle(bodyWrapper, 'writing-mode', writingMode);"))
    }

    @Test
    fun verticalScrollBoundsHtmlBodyAndScrollsFixedNovelViewport() {
        val script = novelReaderScript()
        val scroll = scrollBlock(layoutFunction(script))
        val verticalStart = scroll.indexOf("if (vertical) {")
        val verticalEnd = scroll.indexOf("} else {", verticalStart)
        assertTrue("vertical scroll branch not found", verticalStart >= 0 && verticalEnd > verticalStart)
        val verticalBranch = scroll.substring(verticalStart, verticalEnd)

        assertTrue(script.contains("function scrollContainer()"))
        assertTrue(script.contains("isScrollMode() && vertical"))
        assertTrue(script.contains("? document.getElementById('novel-viewport')"))
        assertTrue(script.contains(": (document.scrollingElement || document.documentElement);"))

        assertTrue(verticalBranch.contains("for (const el of [document.documentElement, document.body])"))
        assertTrue(verticalBranch.contains("readerStyle(el, 'writing-mode', 'horizontal-tb');"))
        assertTrue(verticalBranch.contains("readerStyle(el, 'width', '100%');"))
        assertTrue(verticalBranch.contains("readerStyle(el, 'height', '100%');"))
        assertTrue(verticalBranch.contains("readerStyle(el, 'min-width', '');"))
        assertTrue(verticalBranch.contains("readerStyle(el, 'min-height', '');"))
        assertTrue(verticalBranch.contains("readerStyle(el, 'overflow-x', 'hidden');"))
        assertTrue(verticalBranch.contains("readerStyle(el, 'overflow-y', 'hidden');"))
        assertTrue(verticalBranch.contains("if (scrollX || scrollY) window.scrollTo(0, 0);"))

        assertTrue(verticalBranch.contains("readerStyle(viewport, 'position', 'fixed');"))
        assertTrue(verticalBranch.contains("readerStyle(viewport, 'inset', '0');"))
        assertTrue(verticalBranch.contains("readerStyle(viewport, 'width', '100%');"))
        assertTrue(verticalBranch.contains("readerStyle(viewport, 'height', '100%');"))
        assertTrue(verticalBranch.contains("readerStyle(viewport, 'min-width', '');"))
        assertTrue(verticalBranch.contains("readerStyle(viewport, 'overflow', '');"))
        assertTrue(verticalBranch.contains("readerStyle(viewport, 'overflow-x', 'auto');"))
        assertTrue(verticalBranch.contains("readerStyle(viewport, 'overflow-y', 'hidden');"))
        assertTrue(verticalBranch.contains("readerStyle(viewport, 'clip-path', 'none');"))
        assertTrue(verticalBranch.contains("readerStyle(viewport, 'writing-mode', 'vertical-rl');"))

        assertTrue(verticalBranch.contains("readerStyle(book, 'height', '100%');"))
        assertTrue(verticalBranch.contains("readerStyle(book, 'width', 'max-content');"))
        assertTrue(verticalBranch.contains("readerStyle(book, 'min-width', '100%');"))
        assertTrue(verticalBranch.contains("readerStyle(book, 'min-height', '');"))

        assertTrue(verticalBranch.contains("readerStyle(el, 'width', 'auto');"))
        assertTrue(verticalBranch.contains("readerStyle(el, 'max-width', 'none');"))
    }

    @Test
    fun horizontalScrollUsesSingleRootScrollportAndResetsViewportAndWrapperWidth() {
        val scroll = scrollBlock(layoutFunction(novelReaderScript()))
        val horizontalStart = scroll.indexOf("} else {")
        val horizontalEnd = scroll.indexOf("fitImages();", horizontalStart)
        assertTrue("horizontal scroll branch not found", horizontalStart >= 0 && horizontalEnd > horizontalStart)
        val horizontalBranch = scroll.substring(horizontalStart, horizontalEnd)

        assertTrue(horizontalBranch.contains("readerStyle(document.documentElement, 'writing-mode', 'horizontal-tb');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.documentElement, 'width', '100%');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.documentElement, 'height', 'auto');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.documentElement, 'min-width', '');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.documentElement, 'min-height', '100vh');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.documentElement, 'overflow-x', 'hidden');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.documentElement, 'overflow-y', 'auto');"))

        assertTrue(horizontalBranch.contains("readerStyle(document.body, 'writing-mode', 'horizontal-tb');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.body, 'width', '100%');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.body, 'height', 'auto');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.body, 'min-width', '');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.body, 'min-height', '100vh');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.body, 'overflow-x', 'visible');"))
        assertTrue(horizontalBranch.contains("readerStyle(document.body, 'overflow-y', 'visible');"))

        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'position', 'static');"))
        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'inset', 'auto');"))
        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'overflow-x', '');"))
        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'overflow-y', '');"))
        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'overflow', 'visible');"))
        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'clip-path', 'none');"))
        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'writing-mode', '');"))
        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'height', '');"))
        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'width', '');"))
        assertTrue(horizontalBranch.contains("readerStyle(viewport, 'min-width', '');"))
        assertTrue(horizontalBranch.contains("viewport.scrollLeft = 0;"))
        assertTrue(horizontalBranch.contains("viewport.scrollTop = 0;"))

        assertTrue(horizontalBranch.contains("readerStyle(el, 'width', '');"))
        assertTrue(horizontalBranch.contains("readerStyle(el, 'max-width', '');"))
    }

    @Test
    fun pagedModeForcesHorizontalTbOnRootAndResetsViewportAndWrapperWidth() {
        val paged = pagedBlock(layoutFunction(novelReaderScript()))

        assertTrue(paged.contains("for (const el of [document.documentElement, document.body])"))
        assertTrue(paged.contains("readerStyle(el, 'writing-mode', 'horizontal-tb');"))
        assertFalse(paged.contains("readerStyle(el, 'writing-mode', '');"))
        assertTrue(paged.contains("readerStyle(el, 'overflow-x', '');"))
        assertTrue(paged.contains("readerStyle(el, 'overflow-y', '');"))

        assertTrue(paged.contains("readerStyle(viewport, 'position', 'fixed');"))
        assertTrue(paged.contains("readerStyle(viewport, 'inset', '0');"))
        assertTrue(paged.contains("readerStyle(viewport, 'overflow-x', '');"))
        assertTrue(paged.contains("readerStyle(viewport, 'overflow-y', '');"))
        assertTrue(paged.contains("readerStyle(viewport, 'overflow', 'hidden');"))
        assertTrue(paged.contains("readerStyle(viewport, 'writing-mode', '');"))
        assertTrue(paged.contains("readerStyle(viewport, 'height', '');"))
        assertTrue(paged.contains("readerStyle(viewport, 'width', '');"))
        assertTrue(paged.contains("readerStyle(viewport, 'min-width', '');"))
        assertTrue(paged.contains("viewport.scrollLeft = 0;"))
        assertTrue(paged.contains("viewport.scrollTop = 0;"))

        assertTrue(paged.contains("readerStyle(el, 'width', '');"))
        assertTrue(paged.contains("readerStyle(el, 'max-width', '');"))
    }

    @Test
    fun verticalScrollNavigationUsesScrollContainerAndHandlesNegativeAndLtrConventions() {
        val script = novelReaderScript()

        assertTrue(script.contains("function detectVerticalScrollConvention(el, maxPx)"))
        assertTrue(script.contains("const el = scrollContainer();"))
        assertTrue(script.contains("if (el === viewport)"))
        assertTrue(script.contains("el.scrollTo(left, 0)"))
        assertTrue(script.contains("el.scrollLeft = left"))
        assertTrue(script.contains("if (verticalScrollConvention === 'negative') offsetPx = -raw;"))
        assertTrue(script.contains("else offsetPx = maxPx - raw;"))
        assertTrue(script.contains("? (width - pagePadding.right) - rect.right"))
    }

    @Test
    fun novelDocumentTemplateAndPreferencesEmitExpectedVerticalAndScrollConfig() {
        val verticalScrollPrefs = resolveNovelReaderPreferences(
            profile = null,
            overrides = NovelReaderOverrides(readingMode = NovelReadingMode.Scroll),
            novelSettings = NovelSettings(writingStyle = NovelWritingStyle.Vertical)
        )
        assertTrue(verticalScrollPrefs.vertical)
        assertTrue(verticalScrollPrefs.isScrollMode)
        assertTrue(verticalScrollPrefs.rightToLeft)

        val verticalPagedPrefs = resolveNovelReaderPreferences(
            profile = null,
            overrides = NovelReaderOverrides(readingMode = NovelReadingMode.Paged),
            novelSettings = NovelSettings(writingStyle = NovelWritingStyle.Vertical)
        )
        assertTrue(verticalPagedPrefs.vertical)
        assertFalse(verticalPagedPrefs.isScrollMode)

        val pageViewSource = appFile("src/main/java/li/mof/kamigura/reader/novel/NovelPageView.kt")
            .readText().replace("\r\n", "\n")
        val docStart = pageViewSource.indexOf("internal fun novelDocument(")
        val docEnd = pageViewSource.indexOf("internal class NovelPageView(", docStart)
        assertTrue("novelDocument() not found in NovelPageView.kt", docStart >= 0 && docEnd > docStart)
        val novelDocSource = pageViewSource.substring(docStart, docEnd)

        assertTrue(novelDocSource.contains("""val modeName = if (preferences.isScrollMode) "scroll" else "paged""""))
        assertTrue(novelDocSource.contains("""writing-mode:${'$'}{if (preferences.vertical) "vertical-rl" else "horizontal-tb"};"""))
        assertTrue(novelDocSource.contains("""window.novelWritingMode=${'$'}vertical;"""))
        assertTrue(novelDocSource.contains("""window.novelReadingMode=${'$'}{JSONObject.quote(modeName)};"""))
        val htmlBodyCss = novelDocSource.substringAfter("html,body {").substringBefore("}")
        assertFalse("html,body initial CSS must not set vertical-rl", htmlBodyCss.contains("vertical-rl"))
    }
}
