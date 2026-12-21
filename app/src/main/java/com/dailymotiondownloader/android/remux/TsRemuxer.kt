package com.dailymotiondownloader.android.remux

import java.io.BufferedReader
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.min

/**
 * Converts a concatenated MPEG-TS stream (the HLS segments served by Deep Drama/Rumble and the
 * Deep Drama/ReelShort CDN) into a regular MP4 file. One H.264 or HEVC/H.265 video track and one
 * AAC (ADTS) audio track are supported. Samples are copied without re-encoding, so the result
 * plays in any standard player.
 *
 * The muxer is the same [Mp4Writer] used for fragmented MP4, keeping the file layout consistent
 * with the rest of the application.
 */
object TsRemuxer {
    private const val PACKET_SIZE = 188
    private const val TS_SYNC = 0x47

    private val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000,
        22050, 16000, 12000, 11025, 8000, 7350,
    )

    /**
     * Maps an ADTS core sample-rate index (AAC-LC low rate) to the SBR output-rate index used in
     * explicit HE-AAC AudioSpecificConfig. -1 means no doubled rate is available.
     */
    private val HE_AAC_OUTPUT_RATE_INDEX = intArrayOf(
        -1, -1, -1,
        0,  // 48000 -> 96000
        1,  // 44100 -> 88200
        2,  // 32000 -> 64000
        3,  // 24000 -> 48000
        4,  // 22050 -> 44100
        5,  // 16000 -> 32000
        6,  // 12000 -> 24000
        7,  // 11025 -> 22050
        8,  // 8000  -> 16000
        -1,
    )

    private class PatState {
        var pmtPid = -1
    }

    private class PmtState {
        var videoPid = -1
        var audioPid = -1
        var hevcPid = -1
        var videoIsHevc = false
    }

    private class PesState {
        private val buffer = ByteArrayOutputStream(64 * 1024)
        private var active = false

        fun start(packet: ByteArray, offset: Int) {
            buffer.reset()
            buffer.write(packet, offset, PACKET_SIZE - offset)
            active = true
        }

        fun append(packet: ByteArray, offset: Int) {
            if (active) buffer.write(packet, offset, PACKET_SIZE - offset)
        }

        fun take(): ByteArray? {
            if (!active) return null
            active = false
            return buffer.toByteArray()
        }
    }

    private class VideoState {
        var configured = false
        var lastDts = -1L
        var lastPts = -1L
        var lastDelta = 3000L
        var samples = 0
    }

    private class AudioState {
        val pending = ByteArrayOutputStream(8 * 1024)
        var configured = false
        var frameSamples = 1024
        var samples = 0
    }

    private class Nal(val type: Int, val offset: Int, val length: Int)

    private class PesPayload(val payload: ByteArray, val pts: Long, val dts: Long)

    /**
     * Remuxes [inputFile] into [outputFile].
     *
     * @param progress called with a fraction between 0 and 1 while the TS file is read.
     * @param log receives human-readable notes (track details, sample counts).
     * @param audioCodecs HLS `CODECS` string for the selected variant, used to tell HE-AAC from
     *   plain AAC-LC when the ADTS headers only advertise the low-rate core.
     * @param isCancelled polled periodically; when it returns true a [CancellationException] is thrown.
     */
    fun remux(
        inputFile: File,
        outputFile: File,
        progress: ((Double) -> Unit)? = null,
        log: ((String) -> Unit)? = null,
        audioCodecs: String = "",
        isCancelled: () -> Boolean = { false },
    ): RemuxSummary {
        val inputSize = inputFile.length()
        if (inputSize <= 0) throw IOException("The MPEG-TS input file is empty.")
        val heAacHint = heAacHint(audioCodecs)

        val pat = PatState()
        val pmt = PmtState()
        val videoPes = PesState()
        val audioPes = PesState()
        val videoState = VideoState()
        val audioState = AudioState()

        // 1080p episodes can exceed 2 GB; a 64-bit mdat size keeps the MP4 valid up to 4 GB.
        val largeMdat = inputSize > Int.MAX_VALUE.toLong()

        Mp4Writer(outputFile, largeMdat).use { writer ->
            var processed = 0L
            var lastReport = 0L
            var packetCount = 0L

            BufferedInputStream(FileInputStream(inputFile), 1 shl 20).use { input ->
                val packet = ByteArray(PACKET_SIZE)

                while (true) {
                    val read = readPacket(input, packet)
                    if (read == 0) break
                    if (read != PACKET_SIZE) {
                        throw IOException("The MPEG-TS stream ended in the middle of a 188-byte packet.")
                    }

                    packetCount++
                    processed += PACKET_SIZE

                    if ((packetCount and 0x3F) == 0L) {
                        if (isCancelled()) throw CancellationException("The remux was cancelled.")
                        if (processed - lastReport >= 4_000_000L) {
                            lastReport = processed
                            progress?.invoke((processed.toDouble() / inputSize).coerceIn(0.0, 1.0))
                        }
                    }

                    if ((packet[0].toInt() and 0xFF) != TS_SYNC) {
                        throw IOException("The file is not a valid MPEG-TS stream (missing 0x47 sync byte).")
                    }

                    val pusi = (packet[1].toInt() and 0x40) != 0
                    val pid = ((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
                    val afc = (packet[3].toInt() ushr 4) and 0x03

                    val payloadOffset = when (afc) {
                        1 -> 4
                        3 -> 5 + (packet[4].toInt() and 0xFF)
                        else -> -1
                    }
                    if (payloadOffset !in 0 until PACKET_SIZE) continue

                    when {
                        pid == 0 -> if (pusi) parsePat(packet, payloadOffset, pat)
                        pid == pat.pmtPid -> if (pusi) parsePmt(packet, payloadOffset, pmt)

                        pid == pmt.videoPid -> {
                            if (pusi) {
                                videoPes.take()?.let {
                                    processVideoPes(it, writer, videoState, pmt.videoIsHevc, log)
                                }
                                videoPes.start(packet, payloadOffset)
                            } else {
                                videoPes.append(packet, payloadOffset)
                            }
                        }

                        pid == pmt.audioPid -> {
                            if (pusi) {
                                audioPes.take()?.let {
                                    processAudioPes(it, writer, audioState, heAacHint, log)
                                }
                                audioPes.start(packet, payloadOffset)
                            } else {
                                audioPes.append(packet, payloadOffset)
                            }
                        }
                    }
                }
            }

            videoPes.take()?.let { processVideoPes(it, writer, videoState, pmt.videoIsHevc, log) }
            audioPes.take()?.let { processAudioPes(it, writer, audioState, heAacHint, log) }

            if (videoState.samples == 0) {
                val reason = when {
                    pat.pmtPid < 0 || pmt.videoPid < 0 ->
                        "The stream did not contain a readable MPEG-TS program table."
                    pmt.videoIsHevc ->
                        "The stream did not contain any decodable HEVC/H.265 video."
                    else ->
                        "The stream did not contain any decodable H.264 video."
                }
                throw UnsupportedOperationException(reason)
            }

            progress?.invoke(1.0)
            writer.complete()

            log?.invoke(
                "MPEG-TS remux: ${writer.videoCodecName} ${writer.width}×${writer.height}, " +
                    "${writer.videoSampleCount} video / ${writer.audioSampleCount} audio sample(s).",
            )

            if (!audioState.configured) {
                log?.invoke("The stream has no AAC audio track; the MP4 contains video only.")
            }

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

    // ------------------------------------------------------------------ tables

    private fun parsePat(packet: ByteArray, offset: Int, state: PatState) {
        val pointer = packet[offset].toInt() and 0xFF
        val start = offset + 1 + pointer
        if (start + 8 > PACKET_SIZE) return
        if ((packet[start].toInt() and 0xFF) != 0x00) return

        val sectionLength = ((packet[start + 1].toInt() and 0x0F) shl 8) or
            (packet[start + 2].toInt() and 0xFF)
        if (sectionLength < 9) return

        val end = min(PACKET_SIZE, start + 3 + sectionLength - 4)
        var i = start + 8
        while (i + 4 <= end) {
            val programNumber = ((packet[i].toInt() and 0xFF) shl 8) or
                (packet[i + 1].toInt() and 0xFF)
            val pmtPid = ((packet[i + 2].toInt() and 0x1F) shl 8) or
                (packet[i + 3].toInt() and 0xFF)
            if (programNumber != 0 && pmtPid != 0) {
                state.pmtPid = pmtPid
                return
            }
            i += 4
        }
    }

    private fun parsePmt(packet: ByteArray, offset: Int, state: PmtState) {
        val pointer = packet[offset].toInt() and 0xFF
        val start = offset + 1 + pointer
        if (start + 12 > PACKET_SIZE) return
        if ((packet[start].toInt() and 0xFF) != 0x02) return

        val sectionLength = ((packet[start + 1].toInt() and 0x0F) shl 8) or
            (packet[start + 2].toInt() and 0xFF)
        if (sectionLength < 13) return

        val end = min(PACKET_SIZE, start + 3 + sectionLength - 4)
        val programInfoLength = ((packet[start + 10].toInt() and 0x0F) shl 8) or
            (packet[start + 11].toInt() and 0xFF)
        var i = start + 12 + programInfoLength

        while (i + 5 <= end) {
            val streamType = packet[i].toInt() and 0xFF
            val pid = ((packet[i + 1].toInt() and 0x1F) shl 8) or
                (packet[i + 2].toInt() and 0xFF)
            val esInfoLength = ((packet[i + 3].toInt() and 0x0F) shl 8) or
                (packet[i + 4].toInt() and 0xFF)

            when (streamType) {
                0x1B -> if (state.videoPid < 0) { // H.264
                    state.videoPid = pid
                    state.videoIsHevc = false
                }
                0x0F -> if (state.audioPid < 0) state.audioPid = pid // AAC ADTS
                0x24 -> { // HEVC/H.265
                    if (state.hevcPid < 0) state.hevcPid = pid
                    if (state.videoPid < 0) {
                        state.videoPid = pid
                        state.videoIsHevc = true
                    }
                }
            }

            i += 5 + esInfoLength
        }
    }

    // ------------------------------------------------------------------ PES

    private fun parsePesHeader(data: ByteArray): PesPayload? {
        if (data.size < 9) return null
        if (data[0].toInt() != 0 || data[1].toInt() != 0 || data[2].toInt() != 1) return null

        val flags = data[7].toInt() and 0xFF
        val headerLength = data[8].toInt() and 0xFF
        val payloadStart = 9 + headerLength
        if (payloadStart > data.size) return null

        var pts = -1L
        var dts = -1L
        if ((flags and 0x80) != 0 && data.size >= 14) pts = readTimestamp(data, 9)
        if ((flags and 0x40) != 0 && data.size >= 19) dts = readTimestamp(data, 14) else dts = pts

        return PesPayload(data.copyOfRange(payloadStart, data.size), pts, dts)
    }

    private fun readTimestamp(data: ByteArray, offset: Int): Long {
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        val b2 = data[offset + 2].toInt() and 0xFF
        val b3 = data[offset + 3].toInt() and 0xFF
        val b4 = data[offset + 4].toInt() and 0xFF
        return (((b0 ushr 1) and 0x07).toLong() shl 30) or
            (b1.toLong() shl 22) or
            (((b2 ushr 1) and 0x7F).toLong() shl 15) or
            (b3.toLong() shl 7) or
            ((b4 ushr 1) and 0x7F).toLong()
    }

    // ------------------------------------------------------------------ H.264 / HEVC

    private fun processVideoPes(
        pes: ByteArray,
        writer: Mp4Writer,
        state: VideoState,
        hevc: Boolean,
        log: ((String) -> Unit)?,
    ) {
        val header = parsePesHeader(pes) ?: return
        val nals = findNals(header.payload, hevc)
        if (nals.isEmpty()) return

        var accessUnits = 0
        var sync = false
        val sample = ByteArrayOutputStream(header.payload.size)

        if (hevc) {
            var vps: ByteArray? = null
            var sps: ByteArray? = null
            var pps: ByteArray? = null

            for (nal in nals) {
                when (nal.type) {
                    35 -> accessUnits++ // AUD
                    32 -> {
                        if (vps == null) vps = header.payload.copyOfRange(nal.offset, nal.offset + nal.length)
                        writeNal(sample, header.payload, nal)
                    }
                    33 -> {
                        if (sps == null) sps = header.payload.copyOfRange(nal.offset, nal.offset + nal.length)
                        writeNal(sample, header.payload, nal)
                    }
                    34 -> {
                        if (pps == null) pps = header.payload.copyOfRange(nal.offset, nal.offset + nal.length)
                        writeNal(sample, header.payload, nal)
                    }
                    else -> {
                        if (nal.type in 16..23) sync = true // IRAP pictures (BLA/IDR/CRA)
                        writeNal(sample, header.payload, nal)
                    }
                }
            }

            if (!state.configured) {
                if (vps == null || sps == null || pps == null) {
                    throw UnsupportedOperationException("The HEVC stream did not start with VPS/SPS/PPS headers.")
                }
                writer.setHevcVideoConfig(vps, sps, pps)
                state.configured = true
                log?.invoke("Video: HEVC/H.265 ${writer.width}×${writer.height}, VPS/SPS/PPS found.")
            }

            // This provider changes the PPS at segment boundaries, so the parameter sets stay in the
            // bitstream (the entry is declared as `hev1`, which permits in-band parameter sets).
            if (accessUnits > 1) {
                throw UnsupportedOperationException("A PES packet contains more than one HEVC access unit.")
            }
        } else {
            var sps: ByteArray? = null
            var pps: ByteArray? = null

            for (nal in nals) {
                when (nal.type) {
                    9 -> accessUnits++ // AUD
                    7 -> if (sps == null) sps = header.payload.copyOfRange(nal.offset, nal.offset + nal.length)
                    8 -> if (pps == null) pps = header.payload.copyOfRange(nal.offset, nal.offset + nal.length)
                    else -> {
                        if (nal.type == 5) sync = true
                        writeNal(sample, header.payload, nal)
                    }
                }
            }

            if (!state.configured) {
                if (sps == null || pps == null) {
                    throw UnsupportedOperationException("The H.264 stream did not start with SPS/PPS headers.")
                }
                writer.setVideoConfig(sps, pps)
                state.configured = true
                log?.invoke("Video: H.264 ${writer.width}×${writer.height}, SPS/PPS found.")
            }

            if (accessUnits > 1) {
                throw UnsupportedOperationException("A PES packet contains more than one H.264 access unit.")
            }
        }

        if (sample.size() == 0) return

        var pts = header.pts
        var dts = header.dts
        if (dts < 0) {
            dts = if (state.lastDts >= 0) state.lastDts + state.lastDelta else 0L
            pts = dts
        }
        if (pts < 0) pts = dts

        pts = unwrapTimestamp(pts, state.lastPts)
        dts = unwrapTimestamp(dts, state.lastDts)

        if (state.lastDts >= 0) {
            val delta = dts - state.lastDts
            if (delta > 0) state.lastDelta = delta
        }
        state.lastPts = pts
        state.lastDts = dts
        state.samples++

        writer.addVideoSample(sample.toByteArray(), pts, dts, sync)
    }

    private fun findNals(data: ByteArray, hevc: Boolean = false): List<Nal> {
        val result = ArrayList<Nal>()
        var i = 0

        while (i + 3 <= data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                val start = when {
                    data[i + 2].toInt() == 1 -> i + 3
                    i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1 -> i + 4
                    else -> {
                        i++
                        continue
                    }
                }

                var j = start
                while (j + 2 < data.size) {
                    if (data[j].toInt() == 0 && data[j + 1].toInt() == 0 &&
                        (data[j + 2].toInt() == 1 ||
                            (j + 3 < data.size && data[j + 2].toInt() == 0 && data[j + 3].toInt() == 1))
                    ) {
                        break
                    }
                    j++
                }

                val end = if (j + 2 >= data.size) data.size else j
                if (end > start) {
                    val type = if (hevc) {
                        (data[start].toInt() ushr 1) and 0x3F
                    } else {
                        data[start].toInt() and 0x1F
                    }
                    result.add(Nal(type, start, end - start))
                }
                i = end
            } else {
                i++
            }
        }

        return result
    }

    private fun writeNal(output: ByteArrayOutputStream, data: ByteArray, nal: Nal) {
        val length = nal.length
        output.write((length ushr 24) and 0xFF)
        output.write((length ushr 16) and 0xFF)
        output.write((length ushr 8) and 0xFF)
        output.write(length and 0xFF)
        output.write(data, nal.offset, length)
    }

    private fun unwrapTimestamp(value: Long, previous: Long): Long {
        if (previous < 0) return value
        return if (value + (1L shl 32) < previous) value + (1L shl 33) else value
    }

    // ------------------------------------------------------------------ AAC

    private fun processAudioPes(
        pes: ByteArray,
        writer: Mp4Writer,
        state: AudioState,
        heAacHint: Boolean?,
        log: ((String) -> Unit)?,
    ) {
        val header = parsePesHeader(pes) ?: return
        state.pending.write(header.payload, 0, header.payload.size)

        val data = state.pending.toByteArray()
        var offset = 0

        while (offset + 7 <= data.size) {
            if ((data[offset].toInt() and 0xFF) != 0xFF ||
                (data[offset + 1].toInt() and 0xF6) != 0xF0
            ) {
                offset++
                continue
            }

            val b1 = data[offset + 1].toInt() and 0xFF
            val b2 = data[offset + 2].toInt() and 0xFF
            val b3 = data[offset + 3].toInt() and 0xFF
            val b4 = data[offset + 4].toInt() and 0xFF
            val b5 = data[offset + 5].toInt() and 0xFF
            val b6 = data[offset + 6].toInt() and 0xFF

            val protectionAbsent = (b1 and 0x01) != 0
            val headerSize = if (protectionAbsent) 7 else 9
            if (offset + headerSize > data.size) break

            val profile = (b2 ushr 6) and 0x03
            val sampleRateIndex = (b2 ushr 2) and 0x0F
            val channelConfig = ((b2 and 0x01) shl 2) or ((b3 ushr 6) and 0x03)
            val frameLength = ((b3 and 0x03) shl 11) or (b4 shl 3) or ((b5 ushr 5) and 0x07)
            val rawBlocks = b6 and 0x03

            if (frameLength < headerSize) {
                offset++
                continue
            }
            if (offset + frameLength > data.size) break

            if (profile == 3) {
                throw UnsupportedOperationException("The AAC profile is reserved and cannot be remuxed.")
            }
            if (sampleRateIndex >= SAMPLE_RATES.size) {
                throw UnsupportedOperationException("The AAC stream uses an explicit sample rate, which is not supported.")
            }
            if (channelConfig == 0) {
                throw UnsupportedOperationException("The AAC stream uses a program configuration element (channel config 0).")
            }

            if (!state.configured) {
                val audioObjectType = profile + 1
                val coreRate = SAMPLE_RATES[sampleRateIndex]
                val sbrIndex = if (audioObjectType == 2) HE_AAC_OUTPUT_RATE_INDEX[sampleRateIndex] else -1
                // Prefer the playlist's CODECS hint. Without it, only low ADTS core rates are
                // treated as HE-AAC, because that is where SBR is common and an AAC-LC stream at
                // 44.1/48 kHz must not be relabeled.
                val useHeAac = when {
                    heAacHint == true -> sbrIndex >= 0
                    heAacHint == false -> false
                    else -> audioObjectType == 2 && sampleRateIndex >= 6 && sbrIndex >= 0
                }

                if (useHeAac && channelConfig in 1..2) {
                    // Low-rate AAC-LC ADTS from this provider carries SBR (HE-AAC) data. Signal it
                    // explicitly so MP4 players configure the decoder for the 2x output rate.
                    val outputRate = SAMPLE_RATES[sbrIndex]
                    val asc = buildHeAacConfig(sampleRateIndex, sbrIndex, channelConfig)
                    writer.setAudioConfig(asc, outputRate, channelConfig, 2048)
                    state.frameSamples = 2048
                    state.configured = true
                    log?.invoke("Audio: HE-AAC $outputRate Hz (core $coreRate Hz), $channelConfig channel(s).")
                } else {
                    val asc = byteArrayOf(
                        (((audioObjectType shl 3) or (sampleRateIndex ushr 1)) and 0xFF).toByte(),
                        (((sampleRateIndex and 1) shl 7) or (channelConfig shl 3)).toByte(),
                    )
                    writer.setAudioConfig(asc, coreRate, channelConfig, 1024)
                    state.frameSamples = 1024
                    state.configured = true
                    log?.invoke("Audio: AAC $coreRate Hz, $channelConfig channel(s).")
                }
            }

            val raw = data.copyOfRange(offset + headerSize, offset + frameLength)
            writer.addAudioSample(raw, header.pts, state.frameSamples * (rawBlocks + 1))
            state.samples++

            offset += frameLength
        }

        state.pending.reset()
        if (offset < data.size) {
            state.pending.write(data, offset, data.size - offset)
        }
    }

    /**
     * AudioSpecificConfig for explicit HE-AAC signaling:
     * audioObjectType=5 (SBR), core sampling rate, channel config, extension sampling rate,
     * audioObjectType=2 (AAC-LC) and the three GASpecificConfig flags (all zero).
     */
    private fun buildHeAacConfig(coreRateIndex: Int, extensionRateIndex: Int, channelConfig: Int): ByteArray {
        var bits = 0L
        var count = 0

        fun put(value: Int, width: Int) {
            bits = (bits shl width) or (value.toLong() and ((1L shl width) - 1))
            count += width
        }

        put(5, 5)                  // audioObjectType = SBR
        put(coreRateIndex, 4)      // samplingFrequencyIndex (AAC-LC core)
        put(channelConfig, 4)      // channelConfiguration
        put(extensionRateIndex, 4) // extensionSamplingFrequencyIndex (SBR output)
        put(2, 5)                  // audioObjectType = AAC-LC
        put(0, 3)                  // frameLengthFlag, dependsOnCoreCoder, extensionFlag

        val padded = bits shl (32 - count)
        val result = ByteArray(4)
        for (i in 0 until 4) {
            result[i] = ((padded ushr (24 - 8 * i)) and 0xFF).toByte()
        }
        return result
    }

    /**
     * Reads the audio codec from an HLS `CODECS` list. HE-AAC v1 is `mp4a.40.5`, HE-AAC v2 is
     * `mp4a.40.29`, and plain AAC-LC is `mp4a.40.2`. Returns null when the list has no AAC codec.
     */
    private fun heAacHint(codecs: String): Boolean? {
        var sawAacLc = false
        for (raw in codecs.split(',')) {
            val codec = raw.trim().lowercase(Locale.ROOT)
            if (!codec.startsWith("mp4a.40.")) continue
            val objectType = codec.removePrefix("mp4a.40.").takeWhile { it.isDigit() }.toIntOrNull() ?: continue
            when (objectType) {
                5, 29 -> return true
                2 -> sawAacLc = true
            }
        }
        return if (sawAacLc) false else null
    }

    // ------------------------------------------------------------------ I/O

    private fun readPacket(input: BufferedInputStream, packet: ByteArray): Int {
        var read = 0
        while (read < packet.size) {
            val count = input.read(packet, read, packet.size - read)
            if (count < 0) break
            read += count
        }
        return read
    }
}
