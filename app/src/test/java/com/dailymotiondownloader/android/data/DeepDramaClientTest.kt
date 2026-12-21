package com.dailymotiondownloader.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class DeepDramaClientTest {

    private val pageSnippet = """
        <html><head>
        <title>Prison Daddy&#8217;s Obsession Complete 48 Episode Series | Deep Drama</title>
        <meta property="og:title" content="Prison Daddy&#8217;s Obsession Complete 48 Episode Series | Deep Drama" />
        <meta property="og:description" content="Betrayed by her fiance and sent to prison." />
        <meta property="og:image" content="https://cdn2.nsstorage.space/prison-daddys-obsession/cover.webp" />
        </head><body>
        <h1>Prison Daddy&#8217;s Obsession Complete 48 Episode Series</h1>
        <script id="dd-hls-js-before">window.ddHls={"url":"https:\/\/www.deep-drama.net\/wp-json\/dd-hls\/v1\/hd\/60958.m3u8","token":"https:\/\/www.deep-drama.net\/wp-json\/dd-hls\/v1\/token\/60958","vtt":"https:\/\/www.deep-drama.net\/wp-content\/uploads\/dd-hls\/60958.vtt","lang":"en","label":"English"};</script>
        </body></html>
    """.trimIndent()

    private val seriesSnippet = """
        <html><head>
        <title>Watch Abandoned Husband, Titan Lord Drama Series | Deep Drama</title>
        <meta property="og:title" content="Watch Abandoned Husband, Titan Lord Drama Series | Deep Drama" />
        <meta property="og:description" content="A hidden mech pilot raises his wife's family to power." />
        <meta property="og:image" content="https://v-img.crazymaplestudios.com/cover.jpg" />
        </head><body>
        <h1>Watch Abandoned Husband, Titan Lord Drama Series</h1>
        <script id="dd-eps-js-before">window.ddEps={"key":"enreelshort-6a9ad210a71c71f5b40153b9","url":"https://www.deep-drama.net/wp-content/uploads/dd-eps/enreelshort-6a9ad210a71c71f5b40153b9.json?v=1797651557","subs":"","seen":"https://www.deep-drama.net/dd-eps/seen","count":36,"total":5679.1,"lang":"en","cloud":"https://www.deep-drama.net/dd-eps/f/enreelshort-6a9ad210a71c71f5b40153b9.json"};</script>
        </body></html>
    """.trimIndent()

    @Test
    fun detectsDeepDramaEpisodeUrls() {
        assertTrue(DeepDramaClient.isDeepDramaUrl("https://www.deep-drama.net/e/prison-daddys-obsession/"))
        assertTrue(DeepDramaClient.isDeepDramaUrl("deep-drama.com/e/example"))
        assertFalse(DeepDramaClient.isDeepDramaUrl("https://www.dailymotion.com/video/xc1j2zu"))
        assertFalse(DeepDramaClient.isDeepDramaUrl("https://www.deep-drama.net/p/privacy-policy_0.html"))
    }

    @Test
    fun normalizesPageUrlWithTrailingSlash() {
        assertEquals(
            "https://www.deep-drama.net/e/prison-daddys-obsession/",
            DeepDramaClient.normalizePageUrl("https://www.deep-drama.net/e/prison-daddys-obsession"),
        )
        assertEquals(
            "https://www.deep-drama.net/e/prison-daddys-obsession/?lang=en",
            DeepDramaClient.normalizePageUrl("https://www.deep-drama.net/e/prison-daddys-obsession?lang=en"),
        )
    }

    @Test
    fun parsesDdHlsConfiguration() {
        val config = DeepDramaClient.parseConfig(pageSnippet)
        assertNotNull(config)
        assertEquals("https://www.deep-drama.net/wp-json/dd-hls/v1/token/60958", config!!.tokenUrl)
        assertEquals("https://www.deep-drama.net/wp-json/dd-hls/v1/hd/60958.m3u8", config.masterHint)
        assertEquals("en", config.language)
    }

    @Test
    fun parsesTokenPlaylistUrl() {
        assertEquals(
            "https://www.deep-drama.net/wp-json/dd-hls/v1/m/60958/1797876431/hash.m3u8",
            DeepDramaClient.parseTokenStreamUrl(
                """{"src":"https://www.deep-drama.net/wp-json/dd-hls/v1/m/60958/1797876431/hash.m3u8","direct":"https://rumble.com/hls-vod/x/playlist.m3u8"}""",
                "https://www.deep-drama.net/wp-json/dd-hls/v1/token/60958",
            ),
        )
    }

    @Test
    fun parsesPageMetadata() {
        val metadata = DeepDramaClient.parsePageMetadata(pageSnippet)
        assertEquals("Prison Daddy’s Obsession Complete 48 Episode Series", metadata.title)
        assertEquals("Betrayed by her fiance and sent to prison.", metadata.description)
        assertEquals(
            "https://cdn2.nsstorage.space/prison-daddys-obsession/cover.webp",
            metadata.thumbnailUrl,
        )
    }

    @Test
    fun parsesDdEpsSeriesConfiguration() {
        val config = DeepDramaClient.parseSeriesConfig(seriesSnippet)
        assertNotNull(config)
        assertEquals(
            "https://www.deep-drama.net/dd-eps/f/enreelshort-6a9ad210a71c71f5b40153b9.json",
            config!!.cloudUrl,
        )
        assertEquals(
            "https://www.deep-drama.net/wp-content/uploads/dd-eps/" +
                "enreelshort-6a9ad210a71c71f5b40153b9.json?v=1797651557",
            config.episodesUrl,
        )
        assertEquals(36, config.count)
        assertEquals(5679.1, config.totalDuration, 0.001)
        assertEquals("en", config.language)
    }

    @Test
    fun seriesPageHasNoSingleEpisodeConfig() {
        assertNull(DeepDramaClient.parseConfig(seriesSnippet))
        assertNotNull(DeepDramaClient.parseSeriesConfig(seriesSnippet))
    }

    @Test
    fun parsesEpisodeListAndSortsEpisodes() {
        val json = """
            {"v":1,"provider":"reelshort","title":"Abandoned Husband, Titan Lord","lang":"en",
             "episodes":[
               {"n":2,"d":301.79,"src":"https:\/\/cdn.example\/ep2.m3u8"},
               {"n":1,"d":266.17,"src":"https:\/\/cdn.example\/ep1.m3u8"}
             ]}
        """.trimIndent()

        val list = DeepDramaClient.parseEpisodeList(
            json,
            URI("https://www.deep-drama.net/e/abandoned-husband-titan-lord/"),
        )
        assertNotNull(list)
        assertEquals("Abandoned Husband, Titan Lord", list!!.title)
        assertEquals(listOf(1, 2), list.episodes.map { it.number })
        assertEquals(266.17, list.episodes[0].durationSeconds, 0.001)
        assertEquals("https://cdn.example/ep1.m3u8", list.episodes[0].streamUrl)
        assertEquals("https://cdn.example/ep2.m3u8", list.episodes[1].streamUrl)
    }

    @Test
    fun resolvesRelativeEpisodeStreamUrls() {
        val json = """
            {"title":"T","episodes":[{"n":1,"d":10,"src":"../media/ep1.m3u8"}]}
        """.trimIndent()

        val list = DeepDramaClient.parseEpisodeList(
            json,
            URI("https://www.deep-drama.net/dd-eps/f/list.json"),
        )
        assertEquals(
            "https://www.deep-drama.net/dd-eps/media/ep1.m3u8",
            list!!.episodes[0].streamUrl,
        )
    }

    @Test
    fun ignoresEpisodeListEntriesWithoutStreams() {
        val json = """
            {"title":"T","episodes":[
              {"n":1,"d":10,"src":""},
              {"n":2,"d":20,"src":"https://cdn.example/ep2.m3u8"}
            ]}
        """.trimIndent()

        val list = DeepDramaClient.parseEpisodeList(json)
        assertEquals(listOf(2), list!!.episodes.map { it.number })
    }
}
