package com.dailymotiondownloader.android.remux

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Writes an ISO BMFF (MP4) file containing one H.264 or HEVC/H.265 video track and optionally one
 * AAC audio track. Samples are written to `mdat` as they arrive; the `moov` box is built at the end.
 * Video timestamps are expressed in 90 kHz units, audio timestamps in the audio sample rate.
 *
 * This is a direct port of the Windows application's Mp4Writer so both platforms produce
 * the same file for the same input.
 */
class Mp4Writer(outputFile: File, private val largeMdat: Boolean = false) : Closeable {
    private enum class VideoCodec { H264, HEVC }

    private data class VideoSample(
        val offset: Long,
        val size: Int,
        val dts: Long,
        val cts: Long,
        val sync: Boolean,
    )

    private data class AudioSample(
        val offset: Long,
        val size: Int,
        val dts: Long,
        val duration: Int,
    )

    private data class Chunk(val offset: Long, val count: Int)

    private data class SttsRun(val count: Int, val delta: Long)

    private data class CttsRun(val count: Int, val offset: Long)

    private val fileOutputStream = FileOutputStream(outputFile, false)
    private val output = BufferedOutputStream(fileOutputStream, 1 shl 20)

    private val mdatStart: Long
    private val mdatSizePosition: Long
    private val video = ArrayList<VideoSample>()
    private val audio = ArrayList<AudioSample>()
    private var completed = false

    /** Absolute offset in the output file where the next sample byte will be written. */
    private var position = 0L

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var vps: ByteArray? = null
    private var hevcInfo: HevcSpsInfo? = null
    private var videoCodec: VideoCodec? = null
    private var widthValue = 0
    private var heightValue = 0

    private var audioAsc: ByteArray? = null
    private var audioTimescale = 0
    private var audioChannels = 0
    private var audioFrameSamples = 0
    private var audioStarted = false
    private var audioNextDts = 0L
    private var firstAudioPtsRaw = Long.MIN_VALUE

    private var base90k = Long.MIN_VALUE

    val width: Int get() = widthValue
    val height: Int get() = heightValue
    val videoCodecName: String
        get() = when (videoCodec) {
            VideoCodec.HEVC -> "HEVC/H.265"
            VideoCodec.H264 -> "H.264"
            null -> ""
        }
    val videoSampleCount: Int get() = video.size
    val audioSampleCount: Int get() = audio.size
    var durationSeconds: Double = 0.0
        private set

    /** Size of the finished file in bytes. */
    var fileSize: Long = 0L
        private set

    init {
        // ftyp
        val ftyp = Mp4Builder()
        val ftypBox = ftyp.beginBox("ftyp")
        ftyp.fourCC("isom")
        ftyp.u32(512)
        ftyp.fourCC("isom")
        ftyp.fourCC("iso2")
        ftyp.fourCC("avc1")
        ftyp.fourCC("hvc1")
        ftyp.fourCC("hev1")
        ftyp.fourCC("mp41")
        ftyp.endBox(ftypBox)
        val ftypBytes = ftyp.toByteArray()
        output.write(ftypBytes)
        position = ftypBytes.size.toLong()

        // mdat with a placeholder size that is patched in complete().
        mdatStart = position
        if (largeMdat) {
            // 64-bit box size (size=1 followed by largesize) for files between 2 and 4 GB.
            output.write(
                byteArrayOf(
                    0, 0, 0, 1,
                    'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(),
                    0, 0, 0, 0, 0, 0, 0, 0,
                ),
            )
            mdatSizePosition = mdatStart + 8
            position += 16
        } else {
            output.write(byteArrayOf(0, 0, 0, 0, 'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte()))
            mdatSizePosition = mdatStart
            position += 8
        }
    }

    fun setVideoConfig(sps: ByteArray, pps: ByteArray) {
        if (videoCodec != null) return

        val (width, height) = H264Sps.parseDimensions(sps)
        if (width <= 0 || height <= 0) {
            throw IllegalStateException("Could not determine the video size from the H.264 SPS.")
        }

        this.sps = sps
        this.pps = pps
        this.videoCodec = VideoCodec.H264
        widthValue = width
        heightValue = height
    }

    /** Configures an HEVC/H.265 video track from its VPS, SPS and PPS NAL units. */
    fun setHevcVideoConfig(vps: ByteArray, sps: ByteArray, pps: ByteArray) {
        if (videoCodec != null) return
        if (vps.isEmpty() || sps.isEmpty() || pps.isEmpty()) {
            throw IllegalArgumentException("The HEVC parameter sets are incomplete.")
        }

        val info = HevcSps.parse(sps)
            ?: throw IllegalStateException("Could not determine the video size from the HEVC SPS.")

        this.vps = vps
        this.sps = sps
        this.pps = pps
        this.hevcInfo = info
        this.videoCodec = VideoCodec.HEVC
        widthValue = info.width
        heightValue = info.height
    }

    /** Configures the AAC track from the AudioSpecificConfig found in the fMP4 init segment. */
    fun setAudioConfig(audioSpecificConfig: ByteArray, sampleRate: Int, channels: Int, frameSamples: Int) {
        if (audioAsc != null) return
        if (audioSpecificConfig.isEmpty()) throw IllegalArgumentException("AudioSpecificConfig is empty.")
        if (sampleRate <= 0) throw IllegalArgumentException("sampleRate must be positive.")
        if (frameSamples <= 0) throw IllegalArgumentException("frameSamples must be positive.")

        audioAsc = audioSpecificConfig
        audioTimescale = sampleRate
        audioChannels = channels
        audioFrameSamples = frameSamples
    }

    fun addVideoSample(data: ByteArray, pts: Long, dts: Long, sync: Boolean) {
        if (videoCodec == null || sps == null || pps == null) {
            throw IllegalStateException("Video configuration (parameter sets) is missing.")
        }

        if (base90k == Long.MIN_VALUE) base90k = dts

        val offset = position
        output.write(data)
        position += data.size
        video.add(VideoSample(offset, data.size, dts, pts, sync || video.isEmpty()))
    }

    /**
     * Adds one raw AAC access unit. [pts] is only used for the first sample.
     * [durationSamples] is the frame length in PCM samples (e.g. 2048); when omitted
     * or not positive, the frame length given to [setAudioConfig] is used.
     */
    @JvmOverloads
    fun addAudioSample(raw: ByteArray, pts: Long, durationSamples: Int = -1) {
        val asc = audioAsc
        if (asc == null || audioTimescale <= 0 || audioFrameSamples <= 0) {
            throw IllegalStateException("Audio configuration is missing.")
        }

        val duration = if (durationSamples > 0) durationSamples else audioFrameSamples

        if (firstAudioPtsRaw == Long.MIN_VALUE) {
            firstAudioPtsRaw = if (pts >= 0) pts else if (base90k != Long.MIN_VALUE) base90k else 0L
        }

        if (!audioStarted) {
            if (base90k == Long.MIN_VALUE) base90k = firstAudioPtsRaw
            // Each track's media timeline starts at zero; alignment with the other track is
            // expressed by the edit list built in complete().
            audioNextDts = 0L
            audioStarted = true
        }

        val offset = position
        output.write(raw)
        position += raw.size
        audio.add(AudioSample(offset, raw.size, audioNextDts, duration))
        audioNextDts += duration
    }

    fun complete() {
        if (completed) return
        completed = true

        if (video.isEmpty()) {
            throw IllegalStateException("The stream contained no decodable video.")
        }
        if (videoCodec == null || sps == null || pps == null) {
            throw IllegalStateException("The stream did not contain video parameter sets.")
        }

        // Patch mdat size (32-bit normally, 64-bit when the file exceeds 2 GB).
        val dataEnd = position
        val mdatSize = dataEnd - mdatStart
        val maxMdatSize = if (largeMdat) 0xFFFFFFFFL else Int.MAX_VALUE.toLong()
        if (mdatSize > maxMdatSize) {
            throw UnsupportedOperationException(
                if (largeMdat) {
                    "The video is larger than 4 GB; the built-in MP4 muxer cannot handle that."
                } else {
                    "The video is larger than 2 GB; the built-in MP4 muxer cannot handle that."
                },
            )
        }
        // Sample offsets in stco are 32-bit unsigned values.
        if (dataEnd > 0xFFFFFFFFL) {
            throw UnsupportedOperationException("The video is larger than 4 GB; the built-in MP4 muxer cannot handle that.")
        }

        output.flush()
        patchMdatSize(mdatSize)

        // Video sample durations from DTS deltas.
        val videoCount = video.size
        val videoDurations = LongArray(videoCount)
        var lastDelta = 3000L

        for (i in 0 until videoCount) {
            val delta: Long
            if (i + 1 < videoCount) {
                delta = video[i + 1].dts - video[i].dts
                if (delta <= 0) {
                    // Keep the previous positive delta for duplicated or out-of-order timestamps.
                    videoDurations[i] = lastDelta
                    continue
                }
                lastDelta = delta
            } else {
                delta = lastDelta
            }

            videoDurations[i] = delta
        }

        val audioCount = audio.size
        var audioTotal = 0L
        for (i in 0 until audioCount) audioTotal += audio[i].duration

        // Presentation start of each track relative to the earliest presentation timestamp.
        // Using PTS (not the first DTS) matters: B-frame reordering delays the first displayed
        // frame by the composition offset, and anchoring on DTS would shift audio against video.
        var firstVideoPtsRaw = Long.MAX_VALUE
        for (i in 0 until videoCount) {
            if (video[i].cts < firstVideoPtsRaw) firstVideoPtsRaw = video[i].cts
        }
        if (firstVideoPtsRaw == Long.MAX_VALUE) firstVideoPtsRaw = 0L

        val audioFirstPts = if (audioCount > 0) {
            if (firstAudioPtsRaw == Long.MIN_VALUE) firstVideoPtsRaw else firstAudioPtsRaw
        } else {
            firstVideoPtsRaw
        }
        val minStart = if (audioCount > 0) minOf(firstVideoPtsRaw, audioFirstPts) else firstVideoPtsRaw
        val videoDelay90k = (firstVideoPtsRaw - minStart).toDouble()
        val audioDelay90k = if (audioCount > 0) (audioFirstPts - minStart).toDouble() else 0.0

        // B-frames delay the first composition time; the edit list has to skip that initial offset
        // and the media duration has to cover the full composition timeline, otherwise the last
        // frames fall outside the track and players drop them. Media timelines are derived from
        // the DTS deltas (sample 0 decodes at 0) plus each sample's non-negative ctts offset.
        var videoFirstCtsOffset = Long.MAX_VALUE
        var videoMediaEnd = 0L
        var videoDecodeTicks = 0L
        for (i in 0 until videoCount) {
            val offset = (video[i].cts - video[i].dts).coerceAtLeast(0L)
            val composition = (video[i].dts - video[0].dts) + offset
            if (composition < videoFirstCtsOffset) videoFirstCtsOffset = composition
            val end = composition + videoDurations[i]
            if (end > videoMediaEnd) videoMediaEnd = end
            videoDecodeTicks += videoDurations[i]
        }
        if (videoFirstCtsOffset == Long.MAX_VALUE) videoFirstCtsOffset = 0L
        val videoPresentationTicks = (videoMediaEnd - videoFirstCtsOffset).coerceAtLeast(1L)
        val videoMediaTicks = maxOf(videoMediaEnd, videoDecodeTicks)

        val audioFirstDts = if (audioCount > 0) audio[0].dts else 0L
        val audioMediaTicks = audioFirstDts + audioTotal

        val videoDurationMs = roundHalfEven(videoPresentationTicks * MovieTimescale.toDouble() / VideoTimescale)
        val videoDelayMs = roundHalfEven(videoDelay90k * MovieTimescale / VideoTimescale)
        val audioDurationMs = if (audioCount > 0) {
            roundHalfEven(audioTotal * MovieTimescale.toDouble() / audioTimescale)
        } else {
            0L
        }
        val audioDelayMs = if (audioCount > 0) roundHalfEven(audioDelay90k * MovieTimescale / VideoTimescale) else 0L
        var movieDurationMs = maxOf(videoDelayMs + videoDurationMs, audioDelayMs + audioDurationMs)
        if (movieDurationMs <= 0) movieDurationMs = 1

        val moov = buildMoov(
            movieDurationMs,
            videoDurations,
            videoPresentationTicks,
            videoMediaTicks,
            videoFirstCtsOffset,
            videoDelayMs,
            audioTotal,
            audioMediaTicks,
            audioFirstDts,
            audioDelayMs,
            audioCount > 0,
        )
        output.write(moov)
        output.flush()

        position += moov.size
        fileSize = position
        durationSeconds = movieDurationMs / 1000.0
    }

    private fun patchMdatSize(mdatSize: Long) {
        val bytes = if (largeMdat) {
            ByteArray(8) { index -> (mdatSize ushr (56 - 8 * index)).toByte() }
        } else {
            byteArrayOf(
                (mdatSize ushr 24).toByte(),
                (mdatSize ushr 16).toByte(),
                (mdatSize ushr 8).toByte(),
                mdatSize.toByte(),
            )
        }
        val buffer = ByteBuffer.wrap(bytes)
        var at = mdatSizePosition
        while (buffer.hasRemaining()) {
            val written = fileOutputStream.channel.write(buffer, at)
            if (written <= 0) throw IOException("Could not update the MP4 media data header.")
            at += written
        }
    }

    private fun buildMoov(
        movieDurationMs: Long,
        videoDurations: LongArray,
        videoPresentationTicks: Long,
        videoMediaTicks: Long,
        videoFirstCtsOffset: Long,
        videoDelayMs: Long,
        audioTotal: Long,
        audioMediaTicks: Long,
        audioFirstDts: Long,
        audioDelayMs: Long,
        hasAudio: Boolean,
    ): ByteArray {
        val b = Mp4Builder()
        val moov = b.beginBox("moov")

        // mvhd
        val mvhd = b.beginFullBox("mvhd", 0, 0)
        b.u32(0)
        b.u32(0)
        b.u32(MovieTimescale)
        b.u32(movieDurationMs.toInt())
        b.u32(0x00010000) // rate 1.0
        b.u16(0x0100)     // volume 1.0
        b.zeros(2)
        b.zeros(8)
        b.matrix()
        b.zeros(24)
        b.u32(if (hasAudio) 3 else 2) // next_track_ID
        b.endBox(mvhd)

        buildVideoTrack(
            b,
            videoDurations,
            videoPresentationTicks,
            videoMediaTicks,
            videoFirstCtsOffset,
            videoDelayMs,
        )
        if (hasAudio) {
            buildAudioTrack(b, audioTotal, audioMediaTicks, audioFirstDts, audioDelayMs)
        }

        b.endBox(moov)
        return b.toByteArray()
    }

    private fun buildVideoTrack(
        b: Mp4Builder,
        videoDurations: LongArray,
        videoPresentationTicks: Long,
        videoMediaTicks: Long,
        videoFirstCtsOffset: Long,
        delayMs: Long,
    ) {
        val n = video.size

        val trak = b.beginBox("trak")

        // tkhd
        val tkhd = b.beginFullBox("tkhd", 0, 3)
        b.u32(0)
        b.u32(0)
        b.u32(1) // track_ID
        b.u32(0)
        b.u32((delayMs + toMovieMs(videoPresentationTicks, VideoTimescale.toLong())).toInt())
        b.zeros(8)
        b.u16(0) // layer
        b.u16(0) // alternate_group
        b.u16(0) // volume
        b.u16(0)
        b.matrix()
        b.u32(widthValue shl 16)
        b.u32(heightValue shl 16)
        b.endBox(tkhd)

        if (delayMs > 0 || videoFirstCtsOffset > 0) {
            writeEdts(b, delayMs, videoPresentationTicks, VideoTimescale.toLong(), videoFirstCtsOffset)
        }

        val mdia = b.beginBox("mdia")

        val mdhd = b.beginFullBox("mdhd", 0, 0)
        b.u32(0)
        b.u32(0)
        b.u32(VideoTimescale)
        b.u32(videoMediaTicks.toInt())
        b.u16(0x55C4) // 'und'
        b.u16(0)
        b.endBox(mdhd)

        writeHdlr(b, "vide", "VideoHandler")

        val minf = b.beginBox("minf")

        val vmhd = b.beginFullBox("vmhd", 0, 1)
        b.u16(0)
        b.zeros(6)
        b.endBox(vmhd)

        writeDinf(b)

        val stbl = b.beginBox("stbl")

        // stsd -> avc1 or hev1
        val stsd = b.beginFullBox("stsd", 0, 0)
        b.u32(1)
        when (videoCodec) {
            VideoCodec.HEVC -> writeHevcSampleEntry(b)
            else -> writeAvc1(b)
        }
        b.endBox(stsd)

        // stts
        writeStts(b, videoDurations)

        // ctts (composition offsets for B-frames)
        var anyCtts = false
        for (i in 0 until n) {
            if (video[i].cts - video[i].dts != 0L) {
                anyCtts = true
                break
            }
        }

        if (anyCtts) {
            val runs = ArrayList<CttsRun>(n)
            for (i in 0 until n) {
                var offset = video[i].cts - video[i].dts
                if (offset < 0) offset = 0
                if (runs.isNotEmpty() && runs.last().offset == offset) {
                    runs[runs.size - 1] = runs.last().copy(count = runs.last().count + 1)
                } else {
                    runs.add(CttsRun(1, offset))
                }
            }

            val ctts = b.beginFullBox("ctts", 0, 0)
            b.u32(runs.size)
            for (run in runs) {
                b.u32(run.count)
                b.u32(run.offset.toInt())
            }
            b.endBox(ctts)
        }

        // stss (sync samples) when not every frame is a keyframe
        var allSync = true
        for (i in 0 until n) {
            if (!video[i].sync) {
                allSync = false
                break
            }
        }

        if (!allSync) {
            val syncs = ArrayList<Int>()
            for (i in 0 until n) {
                if (video[i].sync) syncs.add(i + 1)
            }

            if (syncs.isNotEmpty()) {
                val stss = b.beginFullBox("stss", 0, 0)
                b.u32(syncs.size)
                for (s in syncs) b.u32(s)
                b.endBox(stss)
            }
        }

        // stsc + stco: samples written back-to-back form one chunk (normally one chunk per fragment)
        val videoChunks = buildChunks(video, { it.offset }, { it.size })
        writeStsc(b, videoChunks)

        // stsz
        val stsz = b.beginFullBox("stsz", 0, 0)
        b.u32(0)
        b.u32(n)
        for (i in 0 until n) b.u32(video[i].size)
        b.endBox(stsz)

        writeStco(b, videoChunks)

        b.endBox(stbl)
        b.endBox(minf)
        b.endBox(mdia)
        b.endBox(trak)
    }

    private fun buildAudioTrack(
        b: Mp4Builder,
        audioTotal: Long,
        audioMediaTicks: Long,
        audioFirstDts: Long,
        delayMs: Long,
    ) {
        val n = audio.size
        val rate = audioTimescale

        val trak = b.beginBox("trak")

        val tkhd = b.beginFullBox("tkhd", 0, 3)
        b.u32(0)
        b.u32(0)
        b.u32(2) // track_ID
        b.u32(0)
        b.u32((delayMs + toMovieMs(audioTotal, rate.toLong())).toInt())
        b.zeros(8)
        b.u16(0)
        b.u16(0)
        b.u16(0x0100) // volume 1.0
        b.u16(0)
        b.matrix()
        b.u32(0)
        b.u32(0)
        b.endBox(tkhd)

        if (delayMs > 0 || audioFirstDts > 0) {
            writeEdts(b, delayMs, audioTotal, rate.toLong(), audioFirstDts)
        }

        val mdia = b.beginBox("mdia")

        val mdhd = b.beginFullBox("mdhd", 0, 0)
        b.u32(0)
        b.u32(0)
        b.u32(rate)
        b.u32(audioMediaTicks.toInt())
        b.u16(0x55C4) // 'und'
        b.u16(0)
        b.endBox(mdhd)

        writeHdlr(b, "soun", "SoundHandler")

        val minf = b.beginBox("minf")

        val smhd = b.beginFullBox("smhd", 0, 0)
        b.u16(0) // balance
        b.u16(0)
        b.endBox(smhd)

        writeDinf(b)

        val stbl = b.beginBox("stbl")

        val stsd = b.beginFullBox("stsd", 0, 0)
        b.u32(1)
        writeMp4a(b)
        b.endBox(stsd)

        // stts: frame lengths as reported by the source fragments. Most frames have the same
        // length (e.g. 2048 samples), but the final frame can be shorter, so run-length encode them.
        val audioDurations = LongArray(n) { audio[it].duration.toLong() }
        writeStts(b, audioDurations)

        val audioChunks = buildChunks(audio, { it.offset }, { it.size })
        writeStsc(b, audioChunks)

        val stsz = b.beginFullBox("stsz", 0, 0)
        b.u32(0)
        b.u32(n)
        for (i in 0 until n) b.u32(audio[i].size)
        b.endBox(stsz)

        writeStco(b, audioChunks)

        b.endBox(stbl)
        b.endBox(minf)
        b.endBox(mdia)
        b.endBox(trak)
    }

    /** Groups samples whose file offsets are consecutive into chunks. */
    private fun <T> buildChunks(samples: List<T>, offset: (T) -> Long, size: (T) -> Int): List<Chunk> {
        val chunks = ArrayList<Chunk>()
        for (i in samples.indices) {
            val sampleOffset = offset(samples[i])
            if (i > 0 && chunks.isNotEmpty() && offset(samples[i - 1]) + size(samples[i - 1]) == sampleOffset) {
                chunks[chunks.size - 1] = chunks.last().copy(count = chunks.last().count + 1)
            } else {
                chunks.add(Chunk(sampleOffset, 1))
            }
        }
        return chunks
    }

    private fun writeStsc(b: Mp4Builder, chunks: List<Chunk>) {
        data class Run(val firstChunk: Int, val samplesPerChunk: Int)

        val runs = ArrayList<Run>(chunks.size)
        for (i in chunks.indices) {
            val count = chunks[i].count
            if (runs.isEmpty() || runs.last().samplesPerChunk != count) {
                runs.add(Run(i + 1, count))
            }
        }

        val stsc = b.beginFullBox("stsc", 0, 0)
        b.u32(runs.size)
        for (run in runs) {
            b.u32(run.firstChunk)
            b.u32(run.samplesPerChunk)
            b.u32(1) // sample_description_index
        }
        b.endBox(stsc)
    }

    private fun writeStco(b: Mp4Builder, chunks: List<Chunk>) {
        val stco = b.beginFullBox("stco", 0, 0)
        b.u32(chunks.size)
        for (chunk in chunks) b.u32(chunk.offset.toInt())
        b.endBox(stco)
    }

    private fun writeEdts(
        b: Mp4Builder,
        delayMs: Long,
        presentationTicks: Long,
        timescale: Long,
        mediaTimeTicks: Long,
    ) {
        val edts = b.beginBox("edts")
        val elst = b.beginFullBox("elst", 0, 0)
        b.u32(2)
        // Empty edit delays this track by delayMs, then play the media from mediaTimeTicks.
        b.u32(delayMs.toInt())
        b.u32(-1)
        b.u16(1)
        b.u16(0)
        b.u32(toMovieMs(presentationTicks, timescale).toInt())
        b.u32(mediaTimeTicks.toInt())
        b.u16(1)
        b.u16(0)
        b.endBox(elst)
        b.endBox(edts)
    }

    private fun writeHdlr(b: Mp4Builder, handler: String, name: String) {
        val hdlr = b.beginFullBox("hdlr", 0, 0)
        b.u32(0)
        b.fourCC(handler)
        b.zeros(12)
        for (c in name) b.u8(c.code)
        b.u8(0)
        b.endBox(hdlr)
    }

    private fun writeDinf(b: Mp4Builder) {
        val dinf = b.beginBox("dinf")
        val dref = b.beginFullBox("dref", 0, 0)
        b.u32(1)
        val url = b.beginFullBox("url ", 0, 1) // self-contained
        b.endBox(url)
        b.endBox(dref)
        b.endBox(dinf)
    }

    private fun writeStts(b: Mp4Builder, durations: LongArray) {
        val runs = ArrayList<SttsRun>(durations.size)
        for (d in durations) {
            if (runs.isNotEmpty() && runs.last().delta == d) {
                runs[runs.size - 1] = runs.last().copy(count = runs.last().count + 1)
            } else {
                runs.add(SttsRun(1, d))
            }
        }

        val stts = b.beginFullBox("stts", 0, 0)
        b.u32(runs.size)
        for (run in runs) {
            b.u32(run.count)
            b.u32(run.delta.toInt())
        }
        b.endBox(stts)
    }

    private fun writeAvc1(b: Mp4Builder) {
        val sps = sps ?: throw IllegalStateException("H.264 SPS is missing.")
        val pps = pps ?: throw IllegalStateException("H.264 PPS is missing.")

        val avc1 = writeVisualSampleEntryHeader(b, "avc1")

        // AVCDecoderConfigurationRecord
        val avcc = b.beginBox("avcC")
        b.u8(1)
        b.u8(sps[1].toInt())
        b.u8(sps[2].toInt())
        b.u8(sps[3].toInt())
        b.u8(0xFF) // lengthSizeMinusOne = 3
        b.u8(0xE1) // numOfSequenceParameterSets = 1
        b.u16(sps.size)
        b.bytes(sps)
        b.u8(1)    // numOfPictureParameterSets
        b.u16(pps.size)
        b.bytes(pps)
        b.endBox(avcc)

        b.endBox(avc1)
    }

    private fun writeHevcSampleEntry(b: Mp4Builder) {
        val vps = vps ?: throw IllegalStateException("HEVC VPS is missing.")
        val sps = sps ?: throw IllegalStateException("HEVC SPS is missing.")
        val pps = pps ?: throw IllegalStateException("HEVC PPS is missing.")
        val info = hevcInfo ?: throw IllegalStateException("HEVC profile information is missing.")

        // `hev1` (not `hvc1`): this provider changes the PPS at segment boundaries, so the
        // parameter sets must stay in-band. `hev1` allows that; `hvc1` would require the samples
        // to use only the parameter sets from hvcC.
        val entry = writeVisualSampleEntryHeader(b, "hev1")

        // HEVCDecoderConfigurationRecord (ISO/IEC 14496-15)
        val hvcc = b.beginBox("hvcC")
        b.u8(1) // configurationVersion
        b.u8((info.profileSpace shl 6) or (info.tierFlag shl 5) or (info.profileIdc and 0x1F))
        b.u32(info.profileCompatibilityFlags)
        for (shift in 40 downTo 0 step 8) {
            b.u8(((info.constraintIndicatorFlags ushr shift) and 0xFF).toInt())
        }
        b.u8(info.levelIdc and 0xFF)
        b.u16(0xF000) // min_spatial_segmentation_idc = 0
        b.u8(0xFC) // parallelismType = 0
        b.u8(0xFC or (info.chromaFormatIdc and 0x03))
        b.u8(0xF8 or (info.bitDepthLumaMinus8 and 0x07))
        b.u8(0xF8 or (info.bitDepthChromaMinus8 and 0x07))
        b.u16(0) // avgFrameRate
        val temporalLayers = (info.maxSubLayersMinus1 + 1).coerceIn(1, 7)
        b.u8(
            ((temporalLayers and 0x07) shl 3) or
                (if (info.temporalIdNested) 0x04 else 0) or
                0x03, // lengthSizeMinusOne = 3
        )
        b.u8(3) // numOfArrays
        writeHevcArray(b, 32, vps)
        writeHevcArray(b, 33, sps)
        writeHevcArray(b, 34, pps)
        b.endBox(hvcc)

        b.endBox(entry)
    }

    private fun writeHevcArray(b: Mp4Builder, nalType: Int, nal: ByteArray) {
        // array_completeness = 0: the stream may also carry parameter sets in-band (hev1).
        b.u8(nalType and 0x3F)
        b.u16(1) // numNalus
        b.u16(nal.size)
        b.bytes(nal)
    }

    /** Writes the VisualSampleEntry fields shared by avc1 and hev1; returns the open box offset. */
    private fun writeVisualSampleEntryHeader(b: Mp4Builder, type: String): Int {
        val box = b.beginBox(type)
        b.zeros(6)
        b.u16(1)          // data_reference_index
        b.u16(0)
        b.u16(0)
        b.zeros(12)
        b.u16(widthValue)
        b.u16(heightValue)
        b.u32(0x00480000) // 72 dpi
        b.u32(0x00480000)
        b.u32(0)
        b.u16(1)          // frame_count
        b.zeros(32)       // compressorname
        b.u16(0x0018)     // depth
        b.u16(0xFFFF)     // pre_defined = -1
        return box
    }

    private fun writeMp4a(b: Mp4Builder) {
        val asc = audioAsc ?: throw IllegalStateException("AAC AudioSpecificConfig is missing.")

        val mp4a = b.beginBox("mp4a")
        b.zeros(6)
        b.u16(1) // data_reference_index
        b.zeros(8)
        b.u16(audioChannels)
        b.u16(16) // sample size
        b.u16(0)
        b.u16(0)
        b.u32(audioTimescale shl 16)

        val decSpecific = descriptor(0x05, asc)
        val decoderConfig = descriptor(
            0x04,
            byteArrayOf(0x40, 0x15, 0x00, 0x00, 0x00, 0x00, 0x01, 0xF4.toByte(), 0x00, 0x00, 0x01, 0xF4.toByte(), 0x00) +
                decSpecific,
        )
        val slConfig = descriptor(0x06, byteArrayOf(0x02))
        val es = descriptor(0x03, byteArrayOf(0x00, 0x00, 0x00) + decoderConfig + slConfig)

        val esds = b.beginFullBox("esds", 0, 0)
        b.bytes(es)
        b.endBox(esds)

        b.endBox(mp4a)
    }

    private fun descriptor(tag: Int, payload: ByteArray): ByteArray {
        val len = payload.size
        val result = ByteArray(payload.size + 5)
        result[0] = tag.toByte()
        result[1] = (0x80 or ((len ushr 21) and 0x7F)).toByte()
        result[2] = (0x80 or ((len ushr 14) and 0x7F)).toByte()
        result[3] = (0x80 or ((len ushr 7) and 0x7F)).toByte()
        result[4] = (len and 0x7F).toByte()
        payload.copyInto(result, 5)
        return result
    }

    override fun close() {
        try {
            output.close()
        } finally {
            try {
                fileOutputStream.close()
            } catch (_: IOException) {
                // Best effort.
            }
        }
    }

    companion object {
        private const val MovieTimescale = 1000
        private const val VideoTimescale = 90000

        private fun toMovieMs(ticks: Long, timescale: Long): Long =
            roundHalfEven(ticks * MovieTimescale.toDouble() / timescale)

        /** .NET Math.Round() default: round half to even. */
        private fun roundHalfEven(value: Double): Long = Math.rint(value).toLong()
    }
}
