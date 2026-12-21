package com.dailymotiondownloader.android.remux

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException

data class RemuxSummary(
    val durationSeconds: Double,
    val width: Int,
    val height: Int,
    val videoSamples: Int,
    val audioSamples: Int,
    val fileSize: Long,
)

/**
 * Converts a concatenated fragmented MP4 (HLS fMP4: init segment followed by moof/mdat fragments)
 * into a regular MP4 by rebuilding the sample tables. No re-encoding is done,
 * so the result plays in any standard player without external tools such as ffmpeg.
 * Supports one H.264 video track and one AAC audio track (including HE-AAC reported at the output rate).
 *
 * Ported from the Windows application's Fmp4Remuxer; the parsing rules and box layout are kept
 * identical so the output is byte-identical.
 */
object Fmp4Remuxer {
    private class TrackInfo(
        val id: Long,
        val isVideo: Boolean,
        val timescale: Long,
        val sps: ByteArray?,
        val pps: ByteArray?,
        val nalLengthSize: Int,
        val asc: ByteArray?,
        val channels: Int,
    ) {
        // Defaults from the trex box.
        var defaultDuration = 0L
        var defaultSize = 0L
        var defaultFlags = 0L

        // Runtime state.
        var nextDecodeTime = 0L
        var hasDecodeTime = false
        var audioConfigured = false
        var frameSamples = 0
    }

    private class BoxHeader(
        val type: String,
        val start: Long,
        val size: Long,
        val header: Int,
    )

    private class Box(
        val type: String,
        val start: Int,
        val size: Int,
        val header: Int,
    )

    /**
     * Remuxes [inputFile] into [outputFile].
     *
     * @param progress called with a fraction between 0 and 1 as the input is consumed.
     * @param log receives human-readable notes (e.g. the audio track details).
     * @param isCancelled polled periodically; when it returns true a [CancellationException] is thrown.
     */
    fun remux(
        inputFile: File,
        outputFile: File,
        progress: ((Double) -> Unit)? = null,
        log: ((String) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
    ): RemuxSummary {
        RandomAccessFile(inputFile, "r").use { source ->
            val length = source.length()
            val tracks = LinkedHashMap<Long, TrackInfo>()

            // ---- initialization segment (ftyp ... moov)
            var initParsed = false
            while (source.filePointer < length) {
                checkCancelled(isCancelled)
                val box = readBoxHeader(source, length)

                if (box.type == "moov") {
                    val moov = readBoxBytes(source, box)
                    parseInit(moov, tracks)
                    initParsed = true
                    break
                }

                if (box.type == "moof") {
                    throw IOException("The fragmented MP4 has no initialization segment (moov).")
                }

                source.seek(box.start + box.size)
            }

            if (!initParsed) {
                throw IOException("The moov box was not found in the fragmented MP4.")
            }

            if (tracks.values.none { it.isVideo && it.sps != null && it.pps != null }) {
                throw UnsupportedOperationException("The stream does not contain an H.264 video track.")
            }

            // ---- fragments
            var lastReported = -1.0
            var fragmentCount = 0

            Mp4Writer(outputFile).use { writer ->
                while (source.filePointer < length) {
                    checkCancelled(isCancelled)

                    val box = readBoxHeader(source, length)
                    if (box.type != "moof") {
                        source.seek(box.start + box.size)
                        continue
                    }

                    val moof = readBoxBytes(source, box)

                    var next = readBoxHeader(source, length)
                    while (next.type != "mdat") {
                        if (next.type == "moof") {
                            throw IOException("No mdat box found after moof #$fragmentCount.")
                        }

                        source.seek(next.start + next.size)
                        if (source.filePointer >= length) {
                            throw IOException("No mdat box found after moof #$fragmentCount.")
                        }

                        next = readBoxHeader(source, length)
                    }

                    // Keep only the payload of the mdat box: sample offsets computed from trun/tfhd are
                    // relative to the first payload byte, not to the box header.
                    val payloadLength = next.size - next.header
                    if (payloadLength < 0 || payloadLength > Int.MAX_VALUE) {
                        throw IOException("A media data box is too large.")
                    }

                    val mdat = ByteArray(payloadLength.toInt())
                    source.seek(next.start + next.header)
                    source.readFully(mdat)

                    processFragment(
                        moof,
                        box.start,
                        mdat,
                        next.start + next.header,
                        tracks,
                        writer,
                        log,
                        isCancelled,
                    )

                    fragmentCount++
                    val fraction = source.filePointer.toDouble() / length
                    if (fraction - lastReported >= 0.01 || source.filePointer >= length) {
                        lastReported = fraction
                        progress?.invoke(fraction)
                    }
                }

                if (fragmentCount == 0) {
                    throw IOException("The fragmented MP4 does not contain any media fragments.")
                }

                writer.complete()
                progress?.invoke(1.0)

                log?.invoke(
                    "MP4 muxer: ${writer.videoSampleCount} video samples, " +
                        "${writer.audioSampleCount} audio samples, ${writer.width}×${writer.height}.",
                )

                return RemuxSummary(
                    durationSeconds = writer.durationSeconds,
                    width = writer.width,
                    height = writer.height,
                    videoSamples = writer.videoSampleCount,
                    audioSamples = writer.audioSampleCount,
                    fileSize = writer.fileSize,
                )
            }
        }
    }

    // ------------------------------------------------------------------ init segment

    private fun parseInit(moov: ByteArray, tracks: MutableMap<Long, TrackInfo>) {
        for (top in enumerateBoxes(moov, 0, moov.size)) {
            if (top.type != "moov") continue

            for (box in enumerateBoxes(moov, top.start + top.header, top.start + top.size)) {
                if (box.type == "trak") {
                    parseTrak(moov, box.start + box.header, box.start + box.size)?.let { tracks[it.id] = it }
                } else if (box.type == "mvex") {
                    for (child in enumerateBoxes(moov, box.start + box.header, box.start + box.size)) {
                        if (child.type != "trex") continue

                        val b = child.start + child.header
                        if (child.size < child.header + 24) continue

                        val trackId = readU32(moov, b + 4)
                        val track = tracks[trackId] ?: continue

                        track.defaultDuration = readU32(moov, b + 12)
                        track.defaultSize = readU32(moov, b + 16)
                        track.defaultFlags = readU32(moov, b + 20)
                    }
                }
            }
        }
    }

    private fun parseTrak(data: ByteArray, start: Int, end: Int): TrackInfo? {
        var id = 0L
        var timescale = 0L
        var handler = ""
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var asc: ByteArray? = null
        var nalLengthSize = 4
        var channels = 0

        for (box in enumerateBoxes(data, start, end)) {
            val body = box.start + box.header
            val boxEnd = box.start + box.size

            if (box.type == "tkhd" && body + 24 <= boxEnd) {
                val version = data[body].toInt()
                id = if (version == 1) readU32(data, body + 20) else readU32(data, body + 12)
            } else if (box.type == "mdia") {
                for (m in enumerateBoxes(data, body, boxEnd)) {
                    val mBody = m.start + m.header
                    val mEnd = m.start + m.size

                    if (m.type == "mdhd" && mBody + 24 <= mEnd) {
                        val version = data[mBody].toInt()
                        timescale = if (version == 1) readU32(data, mBody + 20) else readU32(data, mBody + 12)
                    } else if (m.type == "hdlr" && mBody + 12 <= mEnd) {
                        handler = String(data, mBody + 8, 4, Charsets.US_ASCII)
                    } else if (m.type == "minf") {
                        for (n in enumerateBoxes(data, mBody, mEnd)) {
                            if (n.type != "stbl") continue

                            for (s in enumerateBoxes(data, n.start + n.header, n.start + n.size)) {
                                if (s.type != "stsd") continue

                                // stsd: fullbox (4) + entry_count (4), then sample entries.
                                val entriesStart = s.start + s.header + 8
                                val entriesEnd = s.start + s.size

                                for (e in enumerateBoxes(data, entriesStart, entriesEnd)) {
                                    val eBody = e.start + e.header
                                    val eEnd = e.start + e.size

                                    if (e.type == "avc1" || e.type == "avc3") {
                                        for (c in enumerateBoxes(data, eBody + 78, eEnd)) {
                                            if (c.type != "avcC") continue
                                            val parsed = parseAvcC(data, c.start + c.header, c.start + c.size)
                                            sps = parsed.sps
                                            pps = parsed.pps
                                            nalLengthSize = parsed.nalLengthSize
                                        }
                                    } else if (e.type == "mp4a") {
                                        if (eBody + 28 <= eEnd) channels = readU16(data, eBody + 16)

                                        for (c in enumerateBoxes(data, eBody + 28, eEnd)) {
                                            if (c.type == "esds") {
                                                asc = parseEsds(data, c.start + c.header + 4, c.start + c.size)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (id == 0L) return null

        val isVideo = handler == "vide" || sps != null
        val isAudio = handler == "soun" || asc != null
        if (!isVideo && !isAudio) return null
        if (timescale == 0L) return null

        return TrackInfo(
            id = id,
            isVideo = isVideo,
            timescale = timescale,
            sps = sps,
            pps = pps,
            nalLengthSize = nalLengthSize,
            asc = asc,
            channels = channels,
        )
    }

    private class AvcCResult(
        val sps: ByteArray?,
        val pps: ByteArray?,
        val nalLengthSize: Int,
    )

    private fun parseAvcC(data: ByteArray, start: Int, end: Int): AvcCResult {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var nalLengthSize = 4

        if (start + 7 > end) return AvcCResult(sps, pps, nalLengthSize)

        nalLengthSize = (data[start + 4].toInt() and 0x03) + 1
        val numSps = data[start + 5].toInt() and 0x1F
        var p = start + 6

        for (i in 0 until numSps) {
            if (p + 2 > end) break
            val len = readU16(data, p)
            p += 2
            if (p + len > end) break
            if (i == 0) sps = data.copyOfRange(p, p + len)
            p += len
        }

        if (p >= end) return AvcCResult(sps, pps, nalLengthSize)
        val numPps = data[p++].toInt() and 0xFF

        for (i in 0 until numPps) {
            if (p + 2 > end) break
            val len = readU16(data, p)
            p += 2
            if (p + len > end) break
            if (i == 0) pps = data.copyOfRange(p, p + len)
            p += len
        }

        return AvcCResult(sps, pps, nalLengthSize)
    }

    /** Walks the ES_Descriptor tree and returns the AudioSpecificConfig (DecSpecificInfo). */
    private fun parseEsds(data: ByteArray, start: Int, end: Int): ByteArray? {
        var p = start
        while (p + 2 <= end) {
            val tag = data[p++].toInt() and 0xFF
            var len = 0
            var count = 0
            var b: Int
            do {
                if (p >= end) return null
                b = data[p++].toInt() and 0xFF
                len = (len shl 7) or (b and 0x7F)
                count++
            } while (count < 4 && (b and 0x80) != 0)

            when (tag) {
                0x03 -> { // ES_DescrTag: ES_ID (2) + flags (1), then nested descriptors
                    p += 3
                }

                0x04 -> { // DecoderConfigDescrTag: 13 bytes, then nested DecSpecificInfo
                    p += 13
                }

                0x05 -> { // DecSpecificInfoTag
                    if (p + len > end) return null
                    return data.copyOfRange(p, p + len)
                }

                else -> {
                    p += len
                }
            }
        }

        return null
    }

    // ------------------------------------------------------------------ fragments

    private fun processFragment(
        moof: ByteArray,
        moofStart: Long,
        mdat: ByteArray,
        mdatPayloadFilePosition: Long,
        tracks: Map<Long, TrackInfo>,
        writer: Mp4Writer,
        log: ((String) -> Unit)?,
        isCancelled: () -> Boolean,
    ) {
        // moof is read including its 8-byte box header; its children (mfhd, traf...) follow.
        for (box in enumerateBoxes(moof, 8, moof.size)) {
            if (box.type != "traf") continue
            checkCancelled(isCancelled)
            processTraf(
                moof,
                box.start + box.header,
                box.start + box.size,
                moofStart,
                mdat,
                mdatPayloadFilePosition,
                tracks,
                writer,
                log,
            )
        }
    }

    private fun processTraf(
        moof: ByteArray,
        start: Int,
        end: Int,
        moofStart: Long,
        mdat: ByteArray,
        mdatPayloadFilePosition: Long,
        tracks: Map<Long, TrackInfo>,
        writer: Mp4Writer,
        log: ((String) -> Unit)?,
    ) {
        var trackId = 0L
        var baseDataOffset = -1L
        var tfhdDuration: Long? = null
        var tfhdSize: Long? = null
        var tfhdFlags: Long? = null
        var baseDecodeTime = 0L
        var hasTfdt = false
        val truns = ArrayList<Pair<Int, Int>>()

        for (box in enumerateBoxes(moof, start, end)) {
            val b = box.start + box.header
            val boxEnd = box.start + box.size

            when (box.type) {
                "tfhd" -> {
                    val flags = readU24(moof, b + 1).toLong()
                    var p = b + 4
                    if (p + 4 > boxEnd) return
                    trackId = readU32(moof, p)
                    p += 4

                    if ((flags and 0x01L) != 0L && p + 8 <= boxEnd) {
                        baseDataOffset = readU64(moof, p)
                        p += 8
                    }
                    if ((flags and 0x02L) != 0L) p += 4
                    if ((flags and 0x08L) != 0L && p + 4 <= boxEnd) {
                        tfhdDuration = readU32(moof, p)
                        p += 4
                    }
                    if ((flags and 0x10L) != 0L && p + 4 <= boxEnd) {
                        tfhdSize = readU32(moof, p)
                        p += 4
                    }
                    if ((flags and 0x20L) != 0L && p + 4 <= boxEnd) {
                        tfhdFlags = readU32(moof, p)
                    }
                }

                "tfdt" -> {
                    if (b + 8 > boxEnd) continue
                    val version = moof[b].toInt()
                    if (version == 1 && b + 12 <= boxEnd) {
                        baseDecodeTime = readU64(moof, b + 4)
                        hasTfdt = true
                    } else if (version == 0) {
                        baseDecodeTime = readU32(moof, b + 4)
                        hasTfdt = true
                    }
                }

                "trun" -> truns.add(box.start to boxEnd)
            }
        }

        val track = tracks[trackId] ?: return
        if (truns.isEmpty()) return

        val defaultDuration = tfhdDuration ?: track.defaultDuration
        val defaultSize = tfhdSize ?: track.defaultSize
        val defaultFlags = tfhdFlags ?: track.defaultFlags

        val baseOffset = if (baseDataOffset >= 0) baseDataOffset else moofStart
        var decodeTime = if (hasTfdt) baseDecodeTime else if (track.hasDecodeTime) track.nextDecodeTime else 0L
        var cursor = baseOffset
        var cursorSet = false

        for ((trunStart, trunEnd) in truns) {
            val b = trunStart + 8 // skip 8-byte box header
            if (b + 8 > trunEnd) continue

            val trunFlags = readU24(moof, b + 1).toLong()
            var p = b + 4
            val sampleCount = readU32(moof, p)
            p += 4

            if ((trunFlags and 0x01L) != 0L) {
                if (p + 4 > trunEnd) break
                cursor = baseOffset + readI32(moof, p)
                p += 4
                cursorSet = true
            } else if (!cursorSet) {
                cursor = baseOffset
                cursorSet = true
            }

            val hasFirstSampleFlags = (trunFlags and 0x04L) != 0L
            var firstSampleFlags = 0L
            if (hasFirstSampleFlags) {
                if (p + 4 > trunEnd) break
                firstSampleFlags = readU32(moof, p)
                p += 4
            }

            var i = 0L
            while (i < sampleCount) {
                var duration = defaultDuration
                var size = defaultSize
                var sampleFlags = defaultFlags
                var compositionOffset = 0

                if ((trunFlags and 0x100L) != 0L) {
                    if (p + 4 > trunEnd) return
                    duration = readU32(moof, p)
                    p += 4
                }
                if ((trunFlags and 0x200L) != 0L) {
                    if (p + 4 > trunEnd) return
                    size = readU32(moof, p)
                    p += 4
                }
                if ((trunFlags and 0x400L) != 0L) {
                    if (p + 4 > trunEnd) return
                    sampleFlags = readU32(moof, p)
                    p += 4
                }
                if ((trunFlags and 0x800L) != 0L) {
                    if (p + 4 > trunEnd) return
                    compositionOffset = readI32(moof, p)
                    p += 4
                }

                if (i == 0L && hasFirstSampleFlags) sampleFlags = firstSampleFlags
                if (duration == 0L || size == 0L) {
                    throw IOException("A fragment sample has zero duration or size.")
                }

                val sampleOffset = cursor - mdatPayloadFilePosition
                if (sampleOffset < 0 || sampleOffset + size > mdat.size) {
                    throw IOException("A fragment sample points outside of its media data (mdat).")
                }

                val offset = sampleOffset.toInt()
                if (size > Int.MAX_VALUE) throw IOException("A fragment sample is too large.")
                val length = size.toInt()
                cursor += size

                var sample = mdat.copyOfRange(offset, offset + length)

                if (track.isVideo) {
                    val trackSps = track.sps
                    val trackPps = track.pps
                    if (trackSps == null || trackPps == null) {
                        throw UnsupportedOperationException("The H.264 track has no SPS/PPS.")
                    }

                    writer.setVideoConfig(trackSps, trackPps)

                    val ptsTicks = decodeTime + compositionOffset
                    val dts90 = scale(decodeTime, 90000, track.timescale)
                    val pts90 = scale(ptsTicks, 90000, track.timescale)
                    val sync = (sampleFlags and 0x00010000L) == 0L

                    if (track.nalLengthSize != 4) {
                        sample = to4ByteNalLengths(sample, track.nalLengthSize)
                    }

                    writer.addVideoSample(sample, pts90, dts90, sync)
                } else {
                    if (!track.audioConfigured) {
                        val trackAsc = track.asc
                            ?: throw UnsupportedOperationException("The audio track is not AAC (no AudioSpecificConfig found).")

                        if (track.timescale > Int.MAX_VALUE) {
                            throw UnsupportedOperationException("Unsupported audio timescale.")
                        }

                        track.frameSamples = duration.toInt()
                        writer.setAudioConfig(trackAsc, track.timescale.toInt(), track.channels, track.frameSamples)
                        track.audioConfigured = true
                        log?.invoke(
                            "Audio: AAC ${track.timescale} Hz, ${track.channels} ch, " +
                                "${track.frameSamples} samples/frame.",
                        )
                    }

                    // Frame lengths normally match, but the last frame of a stream may be shorter.
                    val frameSamples = minOf(duration, Int.MAX_VALUE.toLong()).toInt()
                    val pts90 = scale(decodeTime, 90000, track.timescale)
                    writer.addAudioSample(sample, pts90, frameSamples)
                }

                decodeTime += duration
                track.nextDecodeTime = decodeTime
                track.hasDecodeTime = true
                i++
            }
        }
    }

    private fun to4ByteNalLengths(sample: ByteArray, lengthSize: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream(sample.size + 16)
        var p = 0

        while (p + lengthSize <= sample.size) {
            var len = 0
            for (i in 0 until lengthSize) {
                len = (len shl 8) or (sample[p + i].toInt() and 0xFF)
            }
            p += lengthSize

            if (len <= 0 || p + len > sample.size) break

            output.write((len ushr 24) and 0xFF)
            output.write((len ushr 16) and 0xFF)
            output.write((len ushr 8) and 0xFF)
            output.write(len and 0xFF)
            output.write(sample, p, len)
            p += len
        }

        return output.toByteArray()
    }

    // ------------------------------------------------------------------ helpers

    private fun readBoxHeader(stream: RandomAccessFile, limit: Long): BoxHeader {
        val start = stream.filePointer
        if (start + 8 > limit) {
            throw IOException("Unexpected end of the fragmented MP4 file.")
        }

        val buffer = ByteArray(8)
        stream.readFully(buffer)

        var size = readU32(buffer, 0)
        val type = String(buffer, 4, 4, Charsets.US_ASCII)
        var header = 8

        if (size == 1L) {
            val extended = ByteArray(8)
            stream.readFully(extended)
            size = readU64(extended, 0)
            header = 16
        } else if (size == 0L) {
            size = limit - start
        }

        if (size < header || start + size > limit) {
            throw IOException("Invalid '$type' box in the fragmented MP4 file.")
        }

        return BoxHeader(type, start, size, header)
    }

    private fun readBoxBytes(stream: RandomAccessFile, box: BoxHeader): ByteArray {
        if (box.size > Int.MAX_VALUE) {
            throw IOException("The '${box.type}' box is too large to read into memory.")
        }
        val bytes = ByteArray(box.size.toInt())
        stream.seek(box.start)
        stream.readFully(bytes)
        return bytes
    }

    private fun enumerateBoxes(data: ByteArray, start: Int, end: Int): List<Box> {
        val boxes = ArrayList<Box>()
        var p = start
        while (p + 8 <= end) {
            var size = readU32(data, p)
            val type = String(data, p + 4, 4, Charsets.US_ASCII)
            var header = 8

            if (size == 1L) {
                if (p + 16 > end) break
                size = readU64(data, p + 8)
                header = 16
            } else if (size == 0L) {
                size = (end - p).toLong()
            }

            if (size < header || p + size > end) break

            boxes.add(Box(type, p, size.toInt(), header))
            p += size.toInt()
        }
        return boxes
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancellationException("The download was cancelled.")
    }

    private fun scale(ticks: Long, targetTimescale: Long, sourceTimescale: Long): Long {
        if (sourceTimescale == targetTimescale) return ticks
        val value = ticks * targetTimescale.toDouble() / sourceTimescale
        return if (value >= 0) Math.floor(value + 0.5).toLong() else Math.ceil(value - 0.5).toLong()
    }

    private fun readU24(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 16) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            (data[offset + 2].toInt() and 0xFF)

    /** Reads an unsigned 32-bit big-endian value into a Long so values above Int.MAX_VALUE stay positive. */
    private fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    private fun readI32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun readU64(data: ByteArray, offset: Int): Long =
        (readU32(data, offset) shl 32) or readU32(data, offset + 4)

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
}
