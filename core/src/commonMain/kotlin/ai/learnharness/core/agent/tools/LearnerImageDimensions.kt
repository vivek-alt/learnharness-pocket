package ai.learnharness.core.agent.tools

/**
 * Header-only source geometry checks. Never allocate a decoded pixel buffer.
 * Port of src/agent/tools/learner-image-dimensions.ts.
 */

const val MAX_LEARNER_IMAGE_BYTES: Long = 25L * 1024 * 1024
const val MAX_LEARNER_IMAGE_PIXELS: Long = 16_000_000L
const val MAX_LEARNER_IMAGE_SIDE: Long = 8192L

/** Node's Buffer read past the end throws a RangeError; this is its analog. */
private class IncompleteImageRead : Exception()

private fun ByteArray.checkRange(pos: Int, count: Int) {
    if (pos < 0 || count < 0 || pos > size - count) throw IncompleteImageRead()
}

/** `buffer[pos]` — undefined (null) past the end, never a throw. */
private fun ByteArray.byteAt(pos: Int): Int? =
    if (pos < 0 || pos >= size) null else this[pos].toInt() and 0xff

private fun ByteArray.u16be(pos: Int): Int {
    checkRange(pos, 2)
    return (byteAt(pos)!! shl 8) or byteAt(pos + 1)!!
}

private fun ByteArray.u16le(pos: Int): Int {
    checkRange(pos, 2)
    return byteAt(pos)!! or (byteAt(pos + 1)!! shl 8)
}

/** Unsigned 32-bit — a JS Number can exceed Int.MAX_VALUE. */
private fun ByteArray.u32be(pos: Int): Long {
    checkRange(pos, 4)
    var value = 0L
    for (i in 0 until 4) value = (value shl 8) or byteAt(pos + i)!!.toLong()
    return value
}

private fun ByteArray.u32le(pos: Int): Long {
    checkRange(pos, 4)
    var value = 0L
    for (i in 0 until 4) value = value or (byteAt(pos + i)!!.toLong() shl (8 * i))
    return value
}

/** Signed 32-bit little-endian, sign-extended (Buffer.readInt32LE). */
private fun ByteArray.i32le(pos: Int): Int = u32le(pos).toInt()

/** Unsigned little-endian read of [count] bytes (Buffer.readUIntLE). */
private fun ByteArray.uintLE(pos: Int, count: Int): Long {
    checkRange(pos, count)
    var value = 0L
    for (i in 0 until count) value = value or (byteAt(pos + i)!!.toLong() shl (8 * i))
    return value
}

/** Buffer.toString("ascii", at, at+4) for the four-character chunk ids. */
private fun ByteArray.asciiAt(pos: Int, count: Int): String {
    if (pos < 0 || pos > size - count) return ""
    val sb = StringBuilder(count)
    for (i in 0 until count) sb.append((byteAt(pos + i)!!.toChar()))
    return sb.toString()
}

private fun bounded(width: Long, height: Long): Pair<Int, Int> {
    if (width <= 0 || height <= 0) throw IllegalStateException("Invalid image dimensions")
    if (width > MAX_LEARNER_IMAGE_SIDE || height > MAX_LEARNER_IMAGE_SIDE ||
        width * height > MAX_LEARNER_IMAGE_PIXELS
    ) {
        throw IllegalStateException("Image exceeds 16 megapixels or 8192 pixels per side; provide a smaller image")
    }
    return width.toInt() to height.toInt()
}

private val JPEG_SOF_MARKERS = setOf(
    0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf,
)

fun checkImageDimensions(bytes: ByteArray, mime: String): Pair<Int, Int> {
    val b = bytes
    try {
        if (mime == "image/png") return bounded(b.u32be(16), b.u32be(20))
        if (mime == "image/bmp") {
            val dib = b.u32le(14)
            return if (dib == 12L) {
                bounded(b.u16le(18).toLong(), b.u16le(20).toLong())
            } else {
                bounded(b.i32le(18).toLong(), kotlin.math.abs(b.i32le(22).toLong()))
            }
        }
        if (mime == "image/jpeg") {
            var at = 2
            while (at < b.size) {
                if (b.byteAt(at++) != 0xff) break
                while (b.byteAt(at) == 0xff) at++
                val marker = b.byteAt(at++)
                if (marker == 0xda || marker == 0xd9) break
                val length = b.u16be(at)
                if (length < 2 || at + length > b.size) break
                if (marker != null && marker in JPEG_SOF_MARKERS) {
                    if (length < 8) break
                    return bounded(b.u16be(at + 5).toLong(), b.u16be(at + 3).toLong())
                }
                at += length
            }
        }
        if (mime == "image/gif") {
            val geometry = bounded(b.u16le(6).toLong(), b.u16le(8).toLong())
            val flags = b.byteAt(10) ?: 0
            var at = 13 + if ((flags and 0x80) != 0) 3 * (1 shl ((flags and 7) + 1)) else 0
            fun skipBlocks() {
                while (at < b.size) {
                    val n = b.byteAt(at++) ?: 0
                    if (n == 0) return
                    at += n
                }
                throw IllegalStateException("Incomplete GIF")
            }
            while (at < b.size) {
                val tag = b.byteAt(at++)
                if (tag == 0x3b) return geometry
                if (tag == 0x21) {
                    at++
                    skipBlocks()
                    continue
                }
                if (tag != 0x2c) break
                val frame = bounded(b.u16le(at + 4).toLong(), b.u16le(at + 6).toLong())
                if (b.u16le(at) + frame.first > geometry.first ||
                    b.u16le(at + 2) + frame.second > geometry.second
                ) {
                    break
                }
                val packed = b.byteAt(at + 8) ?: 0
                at += 9 + if ((packed and 0x80) != 0) 3 * (1 shl ((packed and 7) + 1)) else 0
                at++ // LZW minimum code size
                skipBlocks()
            }
        }
        if (mime == "image/webp") {
            val end = b.u32le(4) + 8
            if (end > b.size) throw IllegalStateException("Incomplete WebP")
            var geometry: Pair<Int, Int>? = null
            fun scan(from: Int, to: Int, frame: Boolean = false) {
                var at = from
                while (at <= to - 8) {
                    val kind = b.asciiAt(at, 4)
                    val size = b.u32le(at + 4)
                    val start = at + 8
                    if (start + size > to) throw IllegalStateException("Incomplete WebP chunk")
                    if (kind == "VP8X" && size >= 10) {
                        geometry = bounded(1 + b.uintLE(start + 4, 3), 1 + b.uintLE(start + 7, 3))
                    }
                    if (kind == "VP8 " && size >= 10) {
                        val dimensions = bounded(
                            (b.u16le(start + 6) and 0x3fff).toLong(),
                            (b.u16le(start + 8) and 0x3fff).toLong(),
                        )
                        if (geometry == null) geometry = dimensions
                    }
                    if (kind == "VP8L" && size >= 5 && b.byteAt(start) == 0x2f) {
                        val bits = b.u32le(start + 1)
                        val dimensions = bounded(
                            (bits and 0x3fff) + 1,
                            ((bits ushr 14) and 0x3fff) + 1,
                        )
                        if (geometry == null) geometry = dimensions
                    }
                    if (kind == "ANMF") {
                        if (frame || size < 16) throw IllegalStateException("Invalid WebP animation frame")
                        bounded(1 + b.uintLE(start + 6, 3), 1 + b.uintLE(start + 9, 3))
                        scan(start + 16, (start + size).toInt(), true)
                    }
                    at = (start + size + (size % 2)).toInt()
                }
            }
            scan(12, end.toInt())
            if (geometry != null) return geometry!!
        }
    } catch (ignored: IncompleteImageRead) {
        throw IllegalStateException("Incomplete image header")
    }
    throw IllegalStateException("Could not read valid image dimensions")
}
