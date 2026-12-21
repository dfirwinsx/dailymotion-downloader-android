package com.dailymotiondownloader.android.remux

internal class BitReader(private val data: ByteArray) {
    private val bitLength = data.size * 8
    private var position = 0

    val bitsLeft: Boolean get() = position < bitLength

    fun readBit(): Int {
        if (position >= bitLength) return 0
        val value = (data[position shr 3].toInt() shr (7 - (position and 7))) and 1
        position++
        return value
    }

    fun readBits(count: Int): Int {
        var value = 0
        for (i in 0 until count) value = (value shl 1) or readBit()
        return value
    }

    fun readLongBits(count: Int): Long {
        var value = 0L
        for (i in 0 until count) value = (value shl 1) or readBit().toLong()
        return value
    }

    fun readUE(): Int {
        var zeros = 0
        while (zeros < 32 && bitsLeft && readBit() == 0) zeros++
        if (zeros == 0) return 0
        return ((1 shl zeros) - 1) + readBits(zeros)
    }

    fun readSE(): Int {
        val code = readUE()
        return if ((code and 1) == 1) (code + 1) / 2 else -(code / 2)
    }
}

/** Parses width and height from an H.264 sequence parameter set NAL unit. */
internal object H264Sps {
    private fun toRbsp(nal: ByteArray): ByteArray {
        val output = ArrayList<Byte>(nal.size)
        var i = 0
        while (i < nal.size) {
            if (i + 2 < nal.size && nal[i].toInt() == 0 && nal[i + 1].toInt() == 0 && nal[i + 2].toInt() == 3) {
                output.add(0)
                output.add(0)
                i += 3
            } else {
                output.add(nal[i])
                i++
            }
        }
        return output.toByteArray()
    }

    private fun skipScalingList(br: BitReader, size: Int) {
        var last = 8
        var next = 8
        for (i in 0 until size) {
            if (next != 0) next = (last + br.readSE() + 256) % 256
            last = if (next == 0) last else next
        }
    }

    fun parseDimensions(spsNal: ByteArray): Pair<Int, Int> {
        if (spsNal.size < 4) return 0 to 0

        val rbsp = toRbsp(spsNal)
        val br = BitReader(rbsp)

        br.readBits(8) // NAL header
        val profile = br.readBits(8)
        br.readBits(8) // constraint flags
        br.readBits(8) // level_idc
        br.readUE()    // seq_parameter_set_id

        var chromaFormatIdc = 1

        if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chromaFormatIdc = br.readUE()
            if (chromaFormatIdc == 3) br.readBit() // separate_colour_plane_flag
            br.readUE() // bit_depth_luma_minus8
            br.readUE() // bit_depth_chroma_minus8
            br.readBit() // qpprime_y_zero_transform_bypass_flag

            if (br.readBit() == 1) { // seq_scaling_matrix_present_flag
                val count = if (chromaFormatIdc != 3) 8 else 12
                for (i in 0 until count) {
                    if (br.readBit() == 1) skipScalingList(br, if (i < 6) 16 else 64)
                }
            }
        }

        br.readUE() // log2_max_frame_num_minus4

        val picOrderCntType = br.readUE()
        if (picOrderCntType == 0) {
            br.readUE() // log2_max_pic_order_cnt_lsb_minus4
        } else if (picOrderCntType == 1) {
            br.readBit()  // delta_pic_order_always_zero_flag
            br.readSE()   // offset_for_non_ref_pic
            br.readSE()   // offset_for_top_to_bottom_field
            val cycle = br.readUE()
            for (i in 0 until cycle) br.readSE()
        }

        br.readUE()  // max_num_ref_frames
        br.readBit() // gaps_in_frame_num_value_allowed_flag

        val widthInMbs = br.readUE() + 1
        val heightInMapUnits = br.readUE() + 1
        val frameMbsOnly = br.readBit()
        if (frameMbsOnly == 0) br.readBit() // mb_adaptive_frame_field_flag
        br.readBit() // direct_8x8_inference_flag

        var cropLeft = 0
        var cropRight = 0
        var cropTop = 0
        var cropBottom = 0
        if (br.readBit() == 1) {
            cropLeft = br.readUE()
            cropRight = br.readUE()
            cropTop = br.readUE()
            cropBottom = br.readUE()
        }

        var width = widthInMbs * 16
        var height = (2 - frameMbsOnly) * heightInMapUnits * 16

        if (chromaFormatIdc == 0) {
            width -= cropLeft + cropRight
            height -= (cropTop + cropBottom) * (2 - frameMbsOnly)
        } else {
            val subWidthC = if (chromaFormatIdc == 3) 1 else 2
            val subHeightC = if (chromaFormatIdc == 1) 2 else 1
            width -= (cropLeft + cropRight) * subWidthC
            height -= (cropTop + cropBottom) * subHeightC * (2 - frameMbsOnly)
        }

        return width to height
    }
}
