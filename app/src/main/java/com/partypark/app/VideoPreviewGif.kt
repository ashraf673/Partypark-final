package com.partypark.app

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/** Looping GIF89a preview. Frames are reduced to a fixed 256-color table so a long video stays small. */
internal object VideoPreviewGif {
    fun encode(frames: List<Bitmap>, delayCs: Int): ByteArray {
        require(frames.isNotEmpty())
        val width = frames[0].width
        val height = frames[0].height
        val out = ByteArrayOutputStream()
        fun write(vararg values: Int) {
            for (value in values) out.write(value and 0xFF)
        }
        fun writeAscii(value: String) {
            out.write(value.toByteArray(Charsets.US_ASCII))
        }
        writeAscii("GIF89a")
        write(width, width shr 8, height, height shr 8, 0xF7, 0, 0)
        for (i in 0 until 256) {
            write((((i shr 5) and 7) * 255) / 7, (((i shr 2) and 7) * 255) / 7, ((i and 3) * 255) / 3)
        }
        write(0x21, 0xFF, 0x0B)
        writeAscii("NETSCAPE2.0")
        write(0x03, 0x01, 0x00, 0x00, 0x00)
        val pixels = IntArray(width * height)
        for (frame in frames) {
            if (frame.width != width || frame.height != height) throw IllegalArgumentException("Preview frames differ in size")
            write(0x21, 0xF9, 0x04, 0x04, delayCs and 0xFF, (delayCs shr 8) and 0xFF, 0, 0)
            write(0x2C, 0, 0, 0, 0, width and 0xFF, width shr 8, height and 0xFF, height shr 8, 0)
            frame.getPixels(pixels, 0, width, 0, 0, width, height)
            val indexes = IntArray(pixels.size)
            for (i in pixels.indices) {
                val color = pixels[i]
                val red = (color shr 16) and 0xFF
                val green = (color shr 8) and 0xFF
                val blue = color and 0xFF
                indexes[i] = ((red shr 5) shl 5) or ((green shr 5) shl 2) or (blue shr 6)
            }
            val compressed = encodeLzw(indexes)
            write(8)
            var offset = 0
            while (offset < compressed.size) {
                val count = minOf(255, compressed.size - offset)
                write(count)
                out.write(compressed, offset, count)
                offset += count
            }
            write(0)
        }
        write(0x3B)
        return out.toByteArray()
    }

    private fun encodeLzw(indexes: IntArray): ByteArray {
        val clear = 256
        val eoi = 257
        var codeSize = 9
        var nextCode = 258
        val dict = HashMap<Long, Int>()
        val writer = BitWriter()
        fun reset() {
            dict.clear()
            codeSize = 9
            nextCode = 258
        }
        writer.write(clear, codeSize)
        var prefix = indexes[0]
        for (i in 1 until indexes.size) {
            val byte = indexes[i]
            val key = prefix.toLong() * 256L + byte
            val found = dict[key]
            if (found != null) {
                prefix = found
            } else {
                writer.write(prefix, codeSize)
                if (nextCode < 4096) {
                    dict[key] = nextCode++
                    if (nextCode > (1 shl codeSize) && codeSize < 12) codeSize++
                } else {
                    writer.write(clear, codeSize)
                    reset()
                }
                prefix = byte
            }
        }
        writer.write(prefix, codeSize)
        writer.write(eoi, codeSize)
        return writer.finish()
    }

    private class BitWriter {
        private val bytes = ArrayList<Int>()
        private var acc = 0
        private var bits = 0

        fun write(code: Int, size: Int) {
            acc = acc or (code shl bits)
            bits += size
            while (bits >= 8) {
                bytes.add(acc and 0xFF)
                acc = acc ushr 8
                bits -= 8
            }
        }

        fun finish(): ByteArray {
            if (bits > 0) bytes.add(acc and 0xFF)
            return ByteArray(bytes.size) { index -> bytes[index].toByte() }
        }
    }
}
