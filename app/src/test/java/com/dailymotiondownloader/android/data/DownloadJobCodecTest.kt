package com.dailymotiondownloader.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadJobCodecTest {

    private fun quality(label: String, height: Int, bandwidth: Long) = VideoQuality(
        label = label,
        kind = "hls",
        url = "https://cdn.example/$height.m3u8",
        width = height * 9 / 16,
        height = height,
        bandwidth = bandwidth,
        codecs = "mp4a.40.05,hvc1.1.6.L93.90",
    )

    private fun episodeInfo(number: Int) = VideoInfo(
        id = "series-e0$number",
        title = "Series — Episode 0$number",
        owner = "Deep Drama",
        channel = "",
        durationSeconds = 266.17 + number,
        thumbnailUrl = "https://cdn.example/cover.jpg",
        pageUrl = "https://www.deep-drama.net/e/series/",
        description = "A hidden mech pilot.",
        seriesTitle = "Series",
        episodeNumber = number,
    )

    @Test
    fun roundTripsEpisodeJobs() {
        val jobs = listOf(
            DownloadJob(episodeInfo(1), quality("720p", 1280, 1_500_000)),
            DownloadJob(episodeInfo(2), quality("1080p", 1920, 3_000_000)),
        )

        val decoded = DownloadJobCodec.decode(DownloadJobCodec.encode(jobs))
        assertNotNull(decoded)
        assertEquals(2, decoded!!.size)

        val first = decoded[0]
        assertEquals("Series — Episode 01", first.info.title)
        assertEquals("Series", first.info.seriesTitle)
        assertEquals(1, first.info.episodeNumber)
        assertEquals("Deep Drama", first.info.owner)
        assertEquals("https://www.deep-drama.net/e/series/", first.info.pageUrl)
        assertEquals(267.17, first.info.durationSeconds, 0.001)
        assertEquals("https://cdn.example/1280.m3u8", first.quality.url)
        assertEquals(1280, first.quality.height)
        assertEquals(720, first.quality.width)
        assertEquals(1_500_000L, first.quality.bandwidth)
        assertEquals("mp4a.40.05,hvc1.1.6.L93.90", first.quality.codecs)

        val second = decoded[1]
        assertEquals(2, second.info.episodeNumber)
        assertEquals("Series — Episode 02", second.info.title)
        assertEquals(1920, second.quality.height)
    }

    @Test
    fun roundTripsSingleVideoJobWithEpisodeNumberZero() {
        val info = VideoInfo(
            id = "xc1j2zu",
            title = "Single video",
            pageUrl = "https://www.dailymotion.com/video/xc1j2zu",
        )
        val jobs = listOf(DownloadJob(info, quality("720p", 1280, 1_500_000)))
        val decoded = DownloadJobCodec.decode(DownloadJobCodec.encode(jobs))!!
        assertEquals(0, decoded[0].info.episodeNumber)
        assertEquals("", decoded[0].info.seriesTitle)
        assertEquals("xc1j2zu", decoded[0].info.id)
    }

    @Test
    fun rejectsMissingOrBrokenPayloads() {
        assertNull(DownloadJobCodec.decode(null))
        assertNull(DownloadJobCodec.decode(""))
        assertNull(DownloadJobCodec.decode("not json"))
        assertNull(DownloadJobCodec.decode("{}"))
        assertNull(DownloadJobCodec.decode("[]"))
        assertNull(DownloadJobCodec.decode("""[{"info":{},"quality":{"url":""}}]"""))
        assertNull(DownloadJobCodec.decode("""[{"info":{}}]"""))
    }

    @Test
    fun skipsInvalidEntriesButKeepsValidOnes() {
        val valid = DownloadJobCodec.encode(listOf(DownloadJob(episodeInfo(3), quality("720p", 1280, 1_500_000))))
        val mixed = valid.dropLast(1) + """,{"info":{},"quality":{"url":""}}]"""
        val decoded = DownloadJobCodec.decode(mixed)
        assertNotNull(decoded)
        assertEquals(1, decoded!!.size)
        assertEquals(3, decoded[0].info.episodeNumber)
    }

    @Test
    fun qualityMatcherPrefersTheSameHeight() {
        val target = quality("720p", 1280, 1_500_000)
        val qualities = listOf(
            quality("1080p", 1920, 3_000_000),
            quality("720p", 1280, 1_500_000),
            quality("540p", 960, 900_000),
        )
        assertEquals(1280, QualityMatcher.match(qualities, target)!!.height)
    }

    @Test
    fun qualityMatcherFallsBackToTheNearestHeight() {
        val target = quality("720p", 1280, 1_500_000)
        val qualities = listOf(
            quality("1080p", 1920, 3_000_000),
            quality("540p", 960, 900_000),
        )
        // 960 is 320 away from 1280, whereas 1920 is 640 away.
        assertEquals(960, QualityMatcher.match(qualities, target)!!.height)
    }

    @Test
    fun qualityMatcherUsesBandwidthForAutoStreamsAndFallsBackToFirst() {
        val auto = VideoQuality("Auto · HLS", "hls", "https://cdn.example/a.m3u8", 0, 0, 1_500_000, "")
        val variants = listOf(
            quality("540p", 960, 900_000),
            quality("720p", 1280, 1_500_000),
            quality("1080p", 1920, 3_000_000),
        )
        assertEquals(1280, QualityMatcher.match(variants, auto)!!.height)

        val only = listOf(quality("540p", 960, 900_000))
        assertEquals(960, QualityMatcher.match(only, auto)!!.height)
        assertNull(QualityMatcher.match(emptyList(), auto))
    }
}
