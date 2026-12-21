package com.dailymotiondownloader.android.remux

/**
 * The profile/tier/level and picture information needed to build an ISO BMFF
 * HEVCDecoderConfigurationRecord (`hvcC`) and a `hev1` sample entry.
 */
internal data class HevcSpsInfo(
    val width: Int,
    val height: Int,
    val profileSpace: Int,
    val tierFlag: Int,
    val profileIdc: Int,
    val profileCompatibilityFlags: Int,
    val constraintIndicatorFlags: Long,
    val levelIdc: Int,
    val maxSubLayersMinus1: Int,
    val temporalIdNested: Boolean,
    val chromaFormatIdc: Int,
    val bitDepthLumaMinus8: Int,
    val bitDepthChromaMinus8: Int,
)

/** Parses an HEVC/H.265 sequence parameter set NAL unit (Annex B, including the 2-byte header). */
internal object HevcSps {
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

    fun parse(spsNal: ByteArray): HevcSpsInfo? {
        if (spsNal.size < 8) return null

        val br = BitReader(toRbsp(spsNal))
        br.readBits(16) // NAL unit header
        br.readBits(4)  // sps_video_parameter_set_id
        val maxSubLayersMinus1 = br.readBits(3)
        val temporalIdNested = br.readBit() == 1

        // profile_tier_level(profilePresentFlag = 1, maxNumSubLayersMinus1)
        val profileSpace = br.readBits(2)
        val tierFlag = br.readBit()
        val profileIdc = br.readBits(5)
        val compatibilityFlags = br.readBits(32)
        val constraintFlags = br.readLongBits(48)
        val levelIdc = br.readBits(8)

        if (maxSubLayersMinus1 > 0) {
            val profilePresent = BooleanArray(maxSubLayersMinus1)
            val levelPresent = BooleanArray(maxSubLayersMinus1)
            for (i in 0 until maxSubLayersMinus1) {
                profilePresent[i] = br.readBit() == 1
                levelPresent[i] = br.readBit() == 1
            }
            for (i in maxSubLayersMinus1 until 8) br.readBits(2) // reserved_zero_2bits

            for (i in 0 until maxSubLayersMinus1) {
                if (profilePresent[i]) {
                    br.readBits(2) // sub_layer_profile_space
                    br.readBit()   // sub_layer_tier_flag
                    br.readBits(5) // sub_layer_profile_idc
                    br.readBits(32)
                    br.readLongBits(48)
                }
                if (levelPresent[i]) br.readBits(8)
            }
        }

        br.readUE() // sps_seq_parameter_set_id
        val chromaFormatIdc = br.readUE()
        if (chromaFormatIdc == 3) br.readBit() // separate_colour_plane_flag

        val picWidth = br.readUE()
        val picHeight = br.readUE()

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

        val bitDepthLumaMinus8 = br.readUE()
        val bitDepthChromaMinus8 = br.readUE()

        val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
        val subHeightC = if (chromaFormatIdc == 1) 2 else 1
        val width = picWidth - (cropLeft + cropRight) * subWidthC
        val height = picHeight - (cropTop + cropBottom) * subHeightC
        if (width <= 0 || height <= 0) return null

        return HevcSpsInfo(
            width = width,
            height = height,
            profileSpace = profileSpace,
            tierFlag = tierFlag,
            profileIdc = profileIdc,
            profileCompatibilityFlags = compatibilityFlags,
            constraintIndicatorFlags = constraintFlags,
            levelIdc = levelIdc,
            maxSubLayersMinus1 = maxSubLayersMinus1,
            temporalIdNested = temporalIdNested,
            chromaFormatIdc = chromaFormatIdc,
            bitDepthLumaMinus8 = bitDepthLumaMinus8,
            bitDepthChromaMinus8 = bitDepthChromaMinus8,
        )
    }
}
