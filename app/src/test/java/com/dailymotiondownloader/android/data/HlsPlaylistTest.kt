package com.dailymotiondownloader.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class HlsPlaylistTest {
    private val deepDramaVariant =
        "https://www.deep-drama.net/wp-json/dd-hls/v1/v/60958/0/1797877616/18ad905770c73cb9f3922a85.m3u8"

    @Test
    fun parsesMasterPlaylistVariants() {
        val base = URI("https://www.deep-drama.net/wp-json/dd-hls/v1/m/60958/1797877616/18ad905770c73cb9f3922a85.m3u8")
        val master = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=4102000,RESOLUTION=1080x1920,CODECS="avc1.640029,mp4a.40.2"
            https://www.deep-drama.net/wp-json/dd-hls/v1/v/60958/0/1797877616/18ad905770c73cb9f3922a85.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2137000,RESOLUTION=720x1280
            https://www.deep-drama.net/wp-json/dd-hls/v1/v/60958/1/1797877616/18ad905770c73cb9f3922a85.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=223000,RESOLUTION=360x640
            https://www.deep-drama.net/wp-json/dd-hls/v1/v/60958/4/1797877616/18ad905770c73cb9f3922a85.m3u8
        """.trimIndent()

        assertTrue(HlsPlaylist.isMasterPlaylist(master))
        val variants = HlsPlaylist.parseMaster(master, base)

        assertEquals(3, variants.size)
        assertEquals(1080, variants[0].width)
        assertEquals(1920, variants[0].height)
        assertEquals(4_102_000L, variants[0].bandwidth)
        assertEquals("avc1.640029,mp4a.40.2", variants[0].codecs)
        assertEquals(
            "https://www.deep-drama.net/wp-json/dd-hls/v1/v/60958/0/1797877616/18ad905770c73cb9f3922a85.m3u8",
            variants[0].uri.toString(),
        )
        assertEquals(223_000L, variants[2].bandwidth)
    }

    @Test
    fun parsesVodMediaPlaylistWithDurationAndRumbleSegments() {
        val base = URI(deepDramaVariant)
        val media = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:17
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-PLAYLIST-TYPE:VOD
            #EXTINF:10.666667,
            https://hugh.cdn.rumble.cloud/video/fww1/f6/s8/2/W/A/6/h/WA6hB.oaa.tar?r_file=media-0.ts&r_type=video%2Fmp2t&r_range=512-282323
            #EXTINF:9.666667,
            https://hugh.cdn.rumble.cloud/video/fww1/f6/s8/2/W/A/6/h/WA6hB.oaa.tar?r_file=media-1.ts&r_type=video%2Fmp2t&r_range=283136-548591
            #EXTINF:8.500000,
            https://hugh.cdn.rumble.cloud/video/fww1/f6/s8/2/W/A/6/h/WA6hB.oaa.tar?r_file=media-2.ts&r_type=video%2Fmp2t&r_range=549376-935903
            #EXT-X-ENDLIST
        """.trimIndent()

        assertFalse(HlsPlaylist.isMasterPlaylist(media))
        val playlist = HlsPlaylist.parseMedia(media, base)

        assertEquals(3, playlist.segments.size)
        assertEquals(28.833334, playlist.totalDuration, 1e-6)
        assertFalse(playlist.isLive)
        assertFalse(playlist.isFragmentedMp4)
        assertFalse(playlist.isEncrypted)
        assertNull(playlist.initUri)
        assertEquals(
            "https://hugh.cdn.rumble.cloud/video/fww1/f6/s8/2/W/A/6/h/WA6hB.oaa.tar?r_file=media-0.ts&r_type=video%2Fmp2t&r_range=512-282323",
            playlist.segments[0].toString(),
        )
    }

    @Test
    fun flagsEncryptedAndLivePlaylists() {
        val base = URI("https://example.com/live/index.m3u8")
        val text = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXTINF:6.0,
            seg0.ts
            #EXTINF:6.0,
            seg1.ts
        """.trimIndent()

        val playlist = HlsPlaylist.parseMedia(text, base)

        assertTrue(playlist.isEncrypted)
        assertEquals("AES-128", playlist.encryptionMethod)
        assertTrue(playlist.isLive)
        assertEquals("https://example.com/live/seg0.ts", playlist.segments[0].toString())
        assertEquals(12.0, playlist.totalDuration, 1e-9)
    }

    @Test
    fun detectsFragmentedMp4InitSegmentAndM4sSegments() {
        val base = URI("https://example.com/video/index.m3u8")
        val text = """
            #EXTM3U
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:4.0,
            seg0.m4s
            #EXTINF:4.0,
            seg1.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val playlist = HlsPlaylist.parseMedia(text, base)

        assertTrue(playlist.isFragmentedMp4)
        assertEquals("https://example.com/video/init.mp4", playlist.initUri.toString())
        assertEquals(2, playlist.segments.size)
        assertFalse(playlist.isLive)
    }

    @Test
    fun resolvesRelativeAndAbsoluteReferences() {
        val base = URI("https://example.com/a/b/index.m3u8?token=abc")

        assertEquals(
            "https://example.com/a/b/seg.ts",
            HlsPlaylist.resolveUri(base, "seg.ts").toString(),
        )
        assertEquals(
            "https://cdn.example.net/x/seg.ts?q=1",
            HlsPlaylist.resolveUri(base, "https://cdn.example.net/x/seg.ts?q=1").toString(),
        )
        assertNull(HlsPlaylist.resolveUri(base, "   "))
    }
}
