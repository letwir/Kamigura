package li.mof.kamigura.reader.novel

import li.mof.kamigura.NovelReadingMode
import li.mof.kamigura.NovelSettings
import li.mof.kamigura.reader.ReaderSessionPreferenceCache
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class NovelReaderPreferencesTest {
    @Test fun defaultReadingModeIsPaged() {
        assertEquals(NovelReadingMode.Paged, resolveNovelReaderPreferences(null, null).readingMode)
    }

    @Test fun overrideTakesPrecedenceOverGlobalReadingMode() {
        val scroll = resolveNovelReaderPreferences(null, NovelReaderOverrides(readingMode = NovelReadingMode.Scroll),
            novelSettings = NovelSettings(readingMode = NovelReadingMode.Paged))
        assertEquals(NovelReadingMode.Scroll, scroll.readingMode)
        val paged = resolveNovelReaderPreferences(null, NovelReaderOverrides(readingMode = NovelReadingMode.Paged),
            novelSettings = NovelSettings(readingMode = NovelReadingMode.Scroll))
        assertEquals(NovelReadingMode.Paged, paged.readingMode)
    }

    @Test fun legacyJsonWithoutNovelReadingModeLoads() = runBlocking {
        val directory = createTempDir(prefix = "novel-reader-preferences-")
        try {
            directory.resolve("reader_session_preferences.json").writeText(
                """[{"key":"series","readingDirection":"RightToLeft","invertMode":"Smart","touchedAtMillis":100,"novelWritingStyle":1}]"""
            )
            ReaderSessionPreferenceCache.load(directory, 101)
            assertEquals(NovelReaderOverrides(writingStyle = 1), ReaderSessionPreferenceCache.getNovel("series", 102))
        } finally {
            ReaderSessionPreferenceCache.clear(directory)
            directory.deleteRecursively()
        }
    }
}
