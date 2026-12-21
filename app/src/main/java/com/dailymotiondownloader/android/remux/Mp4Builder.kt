package com.dailymotiondownloader.android.remux

/** Small big-endian writer for ISO BMFF boxes. */
internal class Mp4Builder(initialCapacity: Int = 8192) {
    private var buffer = ByteArray(initialCapacity)
    var length: Int = 0
        private set

    private fun ensure(extra: Int) {
        val required = length + extra
        if (required > buffer.size) {
            var newSize = buffer.size * 2
            while (newSize < required) newSize *= 2
            buffer = buffer.copyOf(newSize)
        }
    }

    fun u8(v: Int) {
        ensure(1)
        buffer[length++] = v.toByte()
    }

    fun u16(v: Int) {
        ensure(2)
        buffer[length++] = (v ushr 8).toByte()
        buffer[length++] = v.toByte()
    }

    fun u24(v: Int) {
        ensure(3)
        buffer[length++] = (v ushr 16).toByte()
        buffer[length++] = (v ushr 8).toByte()
        buffer[length++] = v.toByte()
    }

    fun u32(v: Int) {
        ensure(4)
        buffer[length++] = (v ushr 24).toByte()
        buffer[length++] = (v ushr 16).toByte()
        buffer[length++] = (v ushr 8).toByte()
        buffer[length++] = v.toByte()
    }

    fun u64(v: Long) {
        u32((v ushr 32).toInt())
        u32(v.toInt())
    }

    fun bytes(data: ByteArray) {
        ensure(data.size)
        System.arraycopy(data, 0, buffer, length, data.size)
        length += data.size
    }

    fun fourCC(s: String) {
        for (i in 0 until 4) u8(if (i < s.length) s[i].code else ' '.code)
    }

    fun zeros(count: Int) {
        ensure(count)
        java.util.Arrays.fill(buffer, length, length + count, 0.toByte())
        length += count
    }

    fun beginBox(type: String): Int {
        val position = length
        u32(0)
        fourCC(type)
        return position
    }

    fun beginFullBox(type: String, version: Int, flags: Int): Int {
        val position = beginBox(type)
        u8(version)
        u24(flags and 0xFFFFFF)
        return position
    }

    /** Patches the 32-bit box size at [position] with the number of bytes written since then. */
    fun endBox(position: Int) {
        val size = length - position
        buffer[position] = (size ushr 24).toByte()
        buffer[position + 1] = (size ushr 16).toByte()
        buffer[position + 2] = (size ushr 8).toByte()
        buffer[position + 3] = size.toByte()
    }

    fun matrix() {
        u32(0x00010000); u32(0); u32(0)
        u32(0); u32(0x00010000); u32(0)
        u32(0); u32(0); u32(0x40000000)
    }

    fun toByteArray(): ByteArray = buffer.copyOf(length)
}
