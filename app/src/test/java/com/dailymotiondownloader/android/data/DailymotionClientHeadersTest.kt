package com.dailymotiondownloader.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Locks down the request headers that keep both sites working:
 * Dailymotion needs its Origin and gets a cross-site fetch, while Deep Drama's HLS
 * endpoints reject a foreign Origin and any request marked `Sec-Fetch-Site: cross-site`.
 */
class DailymotionClientHeadersTest {
    private val client = DailymotionClient()
    private val deepDramaPage = "https://www.deep-drama.net/e/prison-daddys-obsession/"
    private val dailymotionPage = "https://www.dailymotion.com/video/xbounaq"

    @Test
    fun deepDramaRequestsAreSameOriginWithoutOriginHeader() {
        val tokenUrl = "https://www.deep-drama.net/wp-json/dd-hls/v1/token/60958"
        val request = client.requestBuilder(tokenUrl, deepDramaPage).build()

        assertEquals("same-origin", request.header("Sec-Fetch-Site"))
        assertEquals(deepDramaPage, request.header("Referer"))
        assertNull("Deep Drama rejects a foreign Origin with HTTP 403", request.header("Origin"))
    }

    @Test
    fun subdomainRequestsAreMarkedSameSite() {
        val tokenUrl = "https://www.deep-drama.net/wp-json/dd-hls/v1/token/60958"
        val request = client.requestBuilder(tokenUrl, "https://deep-drama.net/e/example/").build()

        assertEquals("same-site", request.header("Sec-Fetch-Site"))
    }

    @Test
    fun rumbleSegmentsKeepThePageRefererButNoOrigin() {
        val segment = "https://hugh.cdn.rumble.cloud/video/fww1/f6/s8/2/W/A/6/h/WA6hB.oaa.tar?r_file=media-0.ts"
        val request = client.requestBuilder(segment, deepDramaPage).build()

        assertEquals("cross-site", request.header("Sec-Fetch-Site"))
        assertEquals(deepDramaPage, request.header("Referer"))
        assertNull(request.header("Origin"))
    }

    @Test
    fun dailymotionCdnRequestsKeepOriginAndAreCrossSite() {
        val cdn = "https://www.dmcdn.net/v/xbounaq/720.mp4"
        val request = client.requestBuilder(cdn, dailymotionPage).build()

        assertEquals("cross-site", request.header("Sec-Fetch-Site"))
        assertEquals("https://www.dailymotion.com", request.header("Origin"))
        assertEquals(dailymotionPage, request.header("Referer"))
    }

    @Test
    fun dailymotionPageRequestsAreSameOrigin() {
        val request = client.requestBuilder(dailymotionPage, dailymotionPage).build()

        assertEquals("same-origin", request.header("Sec-Fetch-Site"))
        assertEquals("https://www.dailymotion.com", request.header("Origin"))
    }

    @Test
    fun rootRefererProfileOnlyRewritesDailymotionHosts() {
        val profile = RequestProfile("root", useHttp2 = true, sendOrigin = true, rootReferer = true)

        val dm = client.requestBuilder("https://www.dmcdn.net/v/x/720.mp4", dailymotionPage, profile).build()
        assertEquals("https://www.dailymotion.com/", dm.header("Referer"))

        val dd = client.requestBuilder(
            "https://www.deep-drama.net/wp-json/dd-hls/v1/m/60958/1/hash.m3u8",
            deepDramaPage,
            profile,
        ).build()
        assertEquals(deepDramaPage, dd.header("Referer"))
        assertNull(dd.header("Origin"))
        assertEquals("same-origin", dd.header("Sec-Fetch-Site"))
    }

    @Test
    fun requestsWithoutRefererAreCrossSite() {
        val request = client.requestBuilder("https://cdn2.nsstorage.space/cover.webp").build()

        assertEquals("cross-site", request.header("Sec-Fetch-Site"))
        assertNull(request.header("Referer"))
        assertNull(request.header("Origin"))
    }
}
