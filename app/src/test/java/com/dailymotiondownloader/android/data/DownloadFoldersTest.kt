package com.dailymotiondownloader.android.data

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadFoldersTest {
    @Test
    fun singleVideoUsesItsTitle() {
        assertEquals(
            "My Holiday Video",
            DownloadFolders.baseName("My Holiday Video", seriesTitle = "", episodeCount = 1),
        )
    }

    @Test
    fun singleEpisodeUsesTheEpisodeTitle() {
        assertEquals(
            "Love Story — Episode 05",
            DownloadFolders.baseName(
                title = "Love Story — Episode 05",
                seriesTitle = "Love Story",
                episodeCount = 1,
            ),
        )
    }

    @Test
    fun batchUsesTheSeriesTitle() {
        assertEquals(
            "Love Story",
            DownloadFolders.baseName(
                title = "Love Story — Episode 05",
                seriesTitle = "Love Story",
                episodeCount = 3,
            ),
        )
    }

    @Test
    fun batchFallsBackToTitleWhenSeriesIsBlank() {
        assertEquals(
            "Clip A",
            DownloadFolders.baseName("Clip A", seriesTitle = "  ", episodeCount = 2),
        )
    }

    @Test
    fun sanitizeReplacesInvalidCharactersAndTrimsTrailingDots() {
        assertEquals("A B C", DownloadFolders.sanitize("A/B\\C"))
        assertEquals("Title", DownloadFolders.sanitize("  Title...  "))
        assertEquals("a b", DownloadFolders.sanitize("a   b"))
        assertEquals("Q and A", DownloadFolders.sanitize("Q:*?\"<>| and A"))
    }

    @Test
    fun sanitizeFallsBackWhenEmptyAndCapsLength() {
        assertEquals("Dailymotion", DownloadFolders.sanitize("   "))
        assertEquals("Dailymotion", DownloadFolders.sanitize("..."))
        assertEquals("Dailymotion", DownloadFolders.sanitize("/:*?"))

        val long = "x".repeat(150)
        val result = DownloadFolders.sanitize(long)
        assertEquals(80, result.length)
    }

    @Test
    fun uniqueReturnsBaseWhenFree() {
        assertEquals("Title", DownloadFolders.unique("Title") { false })
    }

    @Test
    fun uniqueAppendsNumberWhenTaken() {
        val taken = setOf("Title", "Title (2)")
        assertEquals("Title (3)", DownloadFolders.unique("Title") { it in taken })
    }

    @Test
    fun uniqueKeepsSuffixWithinLengthLimit() {
        val base = "y".repeat(80)
        assertEquals("$base (2)", DownloadFolders.unique(base) { it == base })
    }
}
