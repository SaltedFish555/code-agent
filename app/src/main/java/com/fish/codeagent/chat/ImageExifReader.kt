package com.fish.codeagent.chat

import com.fish.codeagent.common.SafeFileIo
import java.io.File

/**
 * Minimal, bounded JPEG APP1 EXIF Orientation (tag 0x0112) reader.
 */
internal object ImageExifReader {
    const val ORIENTATION_NORMAL = 1
    const val ORIENTATION_FLIP_HORIZONTAL = 2
    const val ORIENTATION_ROTATE_180 = 3
    const val ORIENTATION_FLIP_VERTICAL = 4
    const val ORIENTATION_TRANSPOSE = 5
    const val ORIENTATION_ROTATE_90 = 6
    const val ORIENTATION_TRANSVERSE = 7
    const val ORIENTATION_ROTATE_270 = 8

    private const val EXIF_PROBE_BYTES = 64 * 1024

    fun readJpegOrientation(file: File): Int =
        SafeFileIo.safeRunCatching { SafeFileIo.readFileUpToBytes(file, EXIF_PROBE_BYTES) }
            .getOrNull()?.let(::parseJpegBytes) ?: ORIENTATION_NORMAL

    internal fun parseJpegBytes(buf: ByteArray): Int {
        if (buf.size < 12 || (buf[0].toInt() and 0xFF) != 0xFF || (buf[1].toInt() and 0xFF) != 0xD8) {
            return ORIENTATION_NORMAL
        }
        var offset = 2
        while (offset + 4 <= buf.size) {
            while (offset < buf.size && (buf[offset].toInt() and 0xFF) != 0xFF) offset++
            while (offset < buf.size && (buf[offset].toInt() and 0xFF) == 0xFF) offset++
            if (offset >= buf.size) break
            val marker = buf[offset++].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) break
            if (offset + 2 > buf.size) break
            val segLen = ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
            if (segLen < 2 || offset + segLen > buf.size) break
            if (marker == 0xE1 && segLen >= 16) {
                val p = offset + 2
                if (buf[p] == 'E'.code.toByte() && buf[p + 1] == 'x'.code.toByte() &&
                    buf[p + 2] == 'i'.code.toByte() && buf[p + 3] == 'f'.code.toByte() &&
                    buf[p + 4] == 0.toByte() && buf[p + 5] == 0.toByte()
                ) {
                    return parseTiffOrientation(buf, p + 6, offset + segLen)
                }
            }
            offset += segLen
        }
        return ORIENTATION_NORMAL
    }

    private fun parseTiffOrientation(buf: ByteArray, tiffStart: Int, limit: Int): Int {
        if (tiffStart + 8 > limit) return ORIENTATION_NORMAL
        val littleEndian = when {
            buf[tiffStart] == 'I'.code.toByte() && buf[tiffStart + 1] == 'I'.code.toByte() -> true
            buf[tiffStart] == 'M'.code.toByte() && buf[tiffStart + 1] == 'M'.code.toByte() -> false
            else -> return ORIENTATION_NORMAL
        }
        fun u16(pos: Int): Int = if (littleEndian) {
            (buf[pos].toInt() and 0xFF) or ((buf[pos + 1].toInt() and 0xFF) shl 8)
        } else {
            ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        }
        fun u32(pos: Int): Long = if (littleEndian) {
            (buf[pos].toLong() and 0xFF) or ((buf[pos + 1].toLong() and 0xFF) shl 8) or
                ((buf[pos + 2].toLong() and 0xFF) shl 16) or ((buf[pos + 3].toLong() and 0xFF) shl 24)
        } else {
            ((buf[pos].toLong() and 0xFF) shl 24) or ((buf[pos + 1].toLong() and 0xFF) shl 16) or
                ((buf[pos + 2].toLong() and 0xFF) shl 8) or (buf[pos + 3].toLong() and 0xFF)
        }
        if (u16(tiffStart + 2) != 0x002A) return ORIENTATION_NORMAL
        val ifdRel = u32(tiffStart + 4)
        if (ifdRel < 8L || tiffStart + ifdRel + 2 > limit) return ORIENTATION_NORMAL
        val ifdPos = (tiffStart + ifdRel).toInt()
        val entries = u16(ifdPos)
        var entryPos = ifdPos + 2
        repeat(entries) {
            if (entryPos + 12 > limit) return ORIENTATION_NORMAL
            if (u16(entryPos) == 0x0112) {
                val value = u16(entryPos + 8)
                return if (value in 1..8) value else ORIENTATION_NORMAL
            }
            entryPos += 12
        }
        return ORIENTATION_NORMAL
    }
}
