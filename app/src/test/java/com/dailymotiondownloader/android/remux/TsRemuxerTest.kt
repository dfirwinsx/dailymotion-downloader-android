package com.dailymotiondownloader.android.remux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TsRemuxerTest {

    @Test
    fun remuxesRealDeepDramaTsSegmentToMp4() {
        val resource = javaClass.getResource("/ts/deepdrama-segment.ts")
            ?: error("Missing TS test fixture")
        val input = File(resource.toURI())
        val output = File.createTempFile("deepdrama-segment-", ".mp4")

        try {
            val summary = TsRemuxer.remux(input, output)

            assertTrue("The MP4 should not be empty", output.length() > 10_000)
            assertEquals("Every video PES in the fixture is one access unit", 128, summary.videoSamples)
            assertTrue("The fixture contains AAC audio", summary.audioSamples > 0)
            assertEquals(360, summary.width)
            assertEquals(640, summary.height)
            assertTrue("The fixture is about ten seconds long", summary.durationSeconds > 9.0)
            assertEquals(output.length(), summary.fileSize)

            val header = output.inputStream().use { it.readNBytes(12) }
            assertEquals("ftyp", String(header, 4, 4, Charsets.US_ASCII))
        } finally {
            output.delete()
        }
    }

    @Test
    fun parsesHevcSpsProfileAndSize() {
        val sps = hex(
            "42010101600000030090000003000003005da005a2" +
                "0050165959a4932bc05a808080f0800000030080" +
                "00000c04",
        )
        val info = HevcSps.parse(sps)
        assertNotNull(info)
        info!!
        assertEquals(720, info.width)
        assertEquals(1280, info.height)
        assertEquals(1, info.profileIdc)
        assertEquals(0x60000000, info.profileCompatibilityFlags)
        assertEquals(0x900000000000L, info.constraintIndicatorFlags)
        assertEquals(93, info.levelIdc)
        assertEquals(0, info.maxSubLayersMinus1)
        assertTrue(info.temporalIdNested)
        assertEquals(1, info.chromaFormatIdc)
        assertEquals(0, info.bitDepthLumaMinus8)
        assertEquals(0, info.bitDepthChromaMinus8)
    }

    @Test
    fun remuxesRealDeepDramaHevcSegmentToMp4() {
        val resource = javaClass.getResource("/ts/deepdrama-hevc-segment.ts")
            ?: error("Missing HEVC TS test fixture")
        val input = File(resource.toURI())
        val output = File.createTempFile("deepdrama-hevc-segment-", ".mp4")
        val logs = ArrayList<String>()

        try {
            val summary = TsRemuxer.remux(input, output, log = { logs.add(it) })

            assertTrue("The MP4 should not be empty", output.length() > 100_000)
            assertEquals(720, summary.width)
            assertEquals(1280, summary.height)
            assertEquals("Every HEVC PES in the fixture is one picture", 120, summary.videoSamples)
            assertEquals("109 HE-AAC frames are expected", 109, summary.audioSamples)
            assertTrue("The fixture is about five seconds long", summary.durationSeconds > 4.9)
            assertEquals(output.length(), summary.fileSize)

            val bytes = output.readBytes()
            assertEquals("HEVC sample entry must be hev1", "hev1", sampleEntryType(bytes))
            assertTrue("hvcC configuration record is missing", indexOfAscii(bytes, "hvcC", 64) >= 0)
            assertTrue("mp4a sample entry is missing", indexOfAscii(bytes, "mp4a", 64) >= 0)
            assertFalse("H.264 avcC must not be present", indexOfAscii(bytes, "avcC", 0) >= 0)
            assertTrue(
                "Explicit HE-AAC AudioSpecificConfig (2b 92 08 00) is missing",
                indexOfBytes(bytes, byteArrayOf(0x2B, 0x92.toByte(), 0x08, 0x00)) >= 0,
            )

            assertTrue(logs.any { it.contains("HEVC/H.265 720×1280") })
            assertTrue(logs.any { it.contains("HE-AAC 44100 Hz") })
        } finally {
            output.delete()
        }
    }

    private fun hex(text: String): ByteArray =
        text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun indexOfAscii(data: ByteArray, text: String, from: Int): Int =
        indexOfBytes(data, text.toByteArray(Charsets.US_ASCII), from)

    private fun indexOfBytes(data: ByteArray, pattern: ByteArray, from: Int = 0): Int {
        outer@ for (i in from..data.size - pattern.size) {
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) continue@outer
            }
            return i
        }
        return -1
    }

    /** Walks moov/trak/mdia/minf/stbl/stsd and returns the first sample entry's four-character type. */
    private fun sampleEntryType(data: ByteArray): String? {
        val containers = setOf("moov", "trak", "mdia", "minf", "stbl")

        fun walk(start: Int, end: Int): String? {
            var p = start
            while (p + 8 <= end) {
                var size = readU32(data, p)
                val type = String(data, p + 4, 4, Charsets.US_ASCII)
                var header = 8
                if (size == 1L) {
                    size = (readU32(data, p + 8) shl 32) or readU32(data, p + 12)
                    header = 16
                } else if (size == 0L) {
                    size = (end - p).toLong()
                }
                if (size < header || p + size > end) return null

                if (type == "stsd") {
                    val entry = p + header + 8 // version/flags + entry_count
                    if (entry + 8 <= end) {
                        return String(data, entry + 4, 4, Charsets.US_ASCII)
                    }
                    return null
                }
                if (type in containers) {
                    walk(p + header, (p + size).toInt())?.let { return it }
                }
                p += size.toInt()
            }
            return null
        }

        return walk(0, data.size)
    }

    private fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
}
