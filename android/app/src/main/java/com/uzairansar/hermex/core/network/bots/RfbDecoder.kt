package com.uzairansar.hermex.core.network.bots

import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/**
 * Stateful RFB 3.8 binary decoder & client message builder for Bot Screen.
 *
 * Mirrors iOS `RFBDecoder.swift` and `ScreenInput.swift`:
 * - RFB 3.8 handshake (`RFB 003.008\n`, security type 1 = None, ClientInit shared = 1)
 * - `SetPixelFormat` (32 bpp, depth 24, little-endian, true-color, BGRX -> ARGB_8888)
 * - `SetEncodings`: Tight (7), CopyRect (1), Raw (0), DesktopSize (-223), JPEG quality 7 (-25), Compression level 2 (-254)
 * - Server messages: FramebufferUpdate (0), Bell (2), ServerCutText (3)
 * - Encodings: Raw (0), CopyRect (1), Tight (7: Fill 0x80, JPEG 0x90, Basic zlib 0..3), DesktopSize (-223)
 * - Input packets: KeyEvent (4), PointerEvent (5)
 */
class RfbDecoder {
    enum class HandshakePhase {
        VERSION,
        SECURITY_TYPES,
        SECURITY_RESULT,
        SERVER_INIT,
        RUNNING,
    }

    sealed interface Action {
        data class SendBytes(val bytes: ByteArray) : Action
        data class FrameUpdated(val width: Int, val height: Int, val argbPixels: IntArray, val requestFullNext: Boolean) : Action
        data class Error(val message: String) : Action
    }

    var phase: HandshakePhase = HandshakePhase.VERSION
        private set

    var width: Int = 0
        private set

    var height: Int = 0
        private set

    var framebuffer: IntArray = IntArray(0)
        private set

    private val buffer = ByteArrayOutputStream()
    private var readPos: Int = 0
    private var rawBytes: ByteArray = ByteArray(0)
    private val inflaters = Array(4) { Inflater() }

    fun feed(chunk: ByteArray): List<Action> {
        if (chunk.isEmpty()) return emptyList()
        if (readPos > 0) {
            val remaining = rawBytes.size - readPos
            val next = ByteArray(remaining + chunk.size)
            System.arraycopy(rawBytes, readPos, next, 0, remaining)
            System.arraycopy(chunk, 0, next, remaining, chunk.size)
            rawBytes = next
            readPos = 0
        } else {
            val next = ByteArray(rawBytes.size + chunk.size)
            System.arraycopy(rawBytes, 0, next, 0, rawBytes.size)
            System.arraycopy(chunk, 0, next, rawBytes.size, chunk.size)
            rawBytes = next
        }

        val actions = mutableListOf<Action>()
        while (true) {
            val beforePos = readPos
            val beforePhase = phase
            when (phase) {
                HandshakePhase.VERSION -> {
                    if (available() < 12) return actions
                    val header = String(readBytes(12), Charsets.US_ASCII)
                    if (!header.startsWith("RFB ")) {
                        actions += Action.Error("Invalid RFB protocol header.")
                        return actions
                    }
                    phase = HandshakePhase.SECURITY_TYPES
                    actions += Action.SendBytes("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
                }

                HandshakePhase.SECURITY_TYPES -> {
                    if (available() < 1) return actions
                    val count = peekU8(0)
                    if (count == 0) {
                        actions += Action.Error("RFB server rejected connection.")
                        return actions
                    }
                    if (available() < 1 + count) return actions
                    readU8() // count
                    val types = readBytes(count)
                    if (!types.contains(1.toByte())) {
                        actions += Action.Error("RFB server requires unsupported security type.")
                        return actions
                    }
                    phase = HandshakePhase.SECURITY_RESULT
                    actions += Action.SendBytes(byteArrayOf(1))
                }

                HandshakePhase.SECURITY_RESULT -> {
                    if (available() < 4) return actions
                    val status = readU32()
                    if (status != 0L) {
                        actions += Action.Error("RFB security handshake failed ($status).")
                        return actions
                    }
                    phase = HandshakePhase.SERVER_INIT
                    actions += Action.SendBytes(byteArrayOf(1)) // ClientInit shared = true
                }

                HandshakePhase.SERVER_INIT -> {
                    if (available() < 24) return actions
                    val saved = readPos
                    val w = readU16()
                    val h = readU16()
                    skip(16) // Server pixel format
                    val nameLen = readU32().toInt().coerceAtLeast(0)
                    if (available() < nameLen) {
                        readPos = saved
                        return actions
                    }
                    skip(nameLen)
                    resizeFramebuffer(w, h)
                    phase = HandshakePhase.RUNNING
                    actions += Action.SendBytes(buildSetPixelFormat())
                    actions += Action.SendBytes(buildSetEncodings())
                    actions += Action.SendBytes(buildFramebufferUpdateRequest(0, 0, w, h, incremental = false))
                }

                HandshakePhase.RUNNING -> {
                    if (!decodeRunningMessage(actions)) return actions
                }
            }
            if (readPos == beforePos && phase == beforePhase) break
        }
        return actions
    }

    private fun decodeRunningMessage(actions: MutableList<Action>): Boolean {
        if (available() < 1) return false
        val saved = readPos
        val msgType = readU8()
        return when (msgType) {
            0 -> decodeFramebufferUpdate(saved, actions)
            2 -> true // Bell (ignored)
            3 -> { // ServerCutText
                if (available() < 7) {
                    readPos = saved
                    return false
                }
                skip(3)
                val len = readU32().toInt().coerceIn(0, 1024 * 1024)
                if (available() < len) {
                    readPos = saved
                    return false
                }
                skip(len)
                true
            }
            else -> {
                actions += Action.Error("Unsupported RFB server message type $msgType.")
                false
            }
        }
    }

    private fun decodeFramebufferUpdate(savedStart: Int, actions: MutableList<Action>): Boolean {
        if (available() < 3) {
            readPos = savedStart
            return false
        }
        readU8() // padding
        val rectCount = readU16()
        var requestFullNext = false
        for (i in 0 until rectCount) {
            if (available() < 12) {
                readPos = savedStart
                return false
            }
            val rx = readU16()
            val ry = readU16()
            val rw = readU16()
            val rh = readU16()
            val encoding = readS32()
            when (encoding) {
                ENCODING_RAW -> {
                    val needed = rw * rh * 4
                    if (available() < needed) {
                        readPos = savedStart
                        return false
                    }
                    val pixels = readBytes(needed)
                    blitBgrx(rx, ry, rw, rh, pixels)
                }

                ENCODING_COPY_RECT -> {
                    if (available() < 4) {
                        readPos = savedStart
                        return false
                    }
                    val srcX = readU16()
                    val srcY = readU16()
                    copyRect(srcX, srcY, rx, ry, rw, rh)
                }

                ENCODING_DESKTOP_SIZE -> {
                    resizeFramebuffer(rw, rh)
                    requestFullNext = true
                }

                ENCODING_TIGHT -> {
                    if (!decodeTightRect(rx, ry, rw, rh)) {
                        readPos = savedStart
                        return false
                    }
                }

                else -> {
                    actions += Action.Error("Unsupported RFB encoding $encoding.")
                    return false
                }
            }
        }
        actions += Action.FrameUpdated(width, height, framebuffer.copyOf(), requestFullNext)
        return true
    }

    private fun decodeTightRect(rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
        if (available() < 1) return false
        val comp = readU8()
        for (s in 0..3) {
            if ((comp and (1 shl s)) != 0) {
                inflaters[s].reset()
            }
        }
        val mode = comp and 0xF0
        return when {
            mode == 0x80 -> { // Fill (3 bytes RGB)
                if (available() < 3) return false
                val r = readU8()
                val g = readU8()
                val b = readU8()
                val argb = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                fillRect(rx, ry, rw, rh, argb)
                true
            }
            mode == 0x90 -> { // JPEG
                val len = readCompactLength() ?: return false
                if (available() < len) return false
                val jpeg = readBytes(len)
                decodeJpegIntoFramebuffer(rx, ry, rw, rh, jpeg)
                true
            }
            (comp and 0x80) == 0 -> { // Basic compression
                val streamId = (comp ushr 4) and 0x03
                val hasFilter = (comp and 0x40) != 0
                var filterId = 0
                var paletteColors: IntArray? = null
                if (hasFilter) {
                    if (available() < 1) return false
                    filterId = readU8()
                    if (filterId == 1) { // Palette filter
                        if (available() < 1) return false
                        val numColors = readU8() + 1
                        if (available() < numColors * 3) return false
                        paletteColors = IntArray(numColors) {
                            val r = readU8()
                            val g = readU8()
                            val b = readU8()
                            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }
                }
                val bytesPerPixel = when {
                    paletteColors != null && paletteColors.size <= 2 -> 0 // 1-bit packed
                    paletteColors != null -> 1
                    else -> 3 // TPIXEL 24-bit RGB
                }
                val rowBytes = if (bytesPerPixel == 0) (rw + 7) / 8 else rw * bytesPerPixel
                val uncompressedLen = rowBytes * rh
                val payload = if (uncompressedLen < 12) {
                    if (available() < uncompressedLen) return false
                    readBytes(uncompressedLen)
                } else {
                    val compLen = readCompactLength() ?: return false
                    if (available() < compLen) return false
                    val compressed = readBytes(compLen)
                    inflateStream(streamId, compressed, uncompressedLen)
                }
                applyTightBasic(rx, ry, rw, rh, payload, paletteColors)
                true
            }
            else -> false
        }
    }

    private fun inflateStream(streamId: Int, compressed: ByteArray, expectedLen: Int): ByteArray {
        val inflater = inflaters[streamId]
        inflater.setInput(compressed)
        val out = ByteArray(expectedLen)
        var offset = 0
        while (offset < expectedLen && !inflater.needsInput()) {
            val n = inflater.inflate(out, offset, expectedLen - offset)
            if (n <= 0) break
            offset += n
        }
        return out
    }

    private fun applyTightBasic(rx: Int, ry: Int, rw: Int, rh: Int, data: ByteArray, palette: IntArray?) {
        if (palette != null) {
            if (palette.size <= 2) {
                val rowBytes = (rw + 7) / 8
                for (y in 0 until rh) {
                    val dstRow = (ry + y) * width
                    for (x in 0 until rw) {
                        val b = data[y * rowBytes + (x ushr 3)].toInt() and 0xFF
                        val bit = (b ushr (7 - (x and 7))) and 1
                        val px = rx + x
                        if (px in 0 until width && (ry + y) in 0 until height) {
                            framebuffer[dstRow + px] = palette[bit.coerceIn(0, palette.lastIndex)]
                        }
                    }
                }
            } else {
                var idx = 0
                for (y in 0 until rh) {
                    val dstRow = (ry + y) * width
                    for (x in 0 until rw) {
                        if (idx >= data.size) return
                        val ci = data[idx++].toInt() and 0xFF
                        val px = rx + x
                        if (px in 0 until width && (ry + y) in 0 until height) {
                            framebuffer[dstRow + px] = palette[ci.coerceIn(0, palette.lastIndex)]
                        }
                    }
                }
            }
            return
        }
        var idx = 0
        for (y in 0 until rh) {
            val dstRow = (ry + y) * width
            for (x in 0 until rw) {
                if (idx + 2 >= data.size) return
                val r = data[idx++].toInt() and 0xFF
                val g = data[idx++].toInt() and 0xFF
                val b = data[idx++].toInt() and 0xFF
                val px = rx + x
                if (px in 0 until width && (ry + y) in 0 until height) {
                    framebuffer[dstRow + px] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
    }

    private fun decodeJpegIntoFramebuffer(rx: Int, ry: Int, rw: Int, rh: Int, jpeg: ByteArray) {
        val bmp = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull() ?: return
        val bmpWidth = bmp.width
        val bmpHeight = bmp.height
        if (bmpWidth <= 0 || bmpHeight <= 0) {
            bmp.recycle()
            return
        }
        val tile = IntArray(bmpWidth * bmpHeight)
        try {
            bmp.getPixels(tile, 0, bmpWidth, 0, 0, bmpWidth, bmpHeight)
        } catch (_: Throwable) {
            return
        } finally {
            bmp.recycle()
        }
        val copyW = minOf(rw, bmpWidth)
        val copyH = minOf(rh, bmpHeight)
        for (y in 0 until copyH) {
            val dstY = ry + y
            if (dstY !in 0 until height) continue
            for (x in 0 until copyW) {
                val dstX = rx + x
                if (dstX !in 0 until width) continue
                framebuffer[dstY * width + dstX] = tile[y * bmpWidth + x]
            }
        }
    }

    private fun resizeFramebuffer(w: Int, h: Int) {
        width = w.coerceIn(1, 3840)
        height = h.coerceIn(1, 2160)
        framebuffer = IntArray(width * height) { 0xFF000000.toInt() }
    }

    private fun blitBgrx(rx: Int, ry: Int, rw: Int, rh: Int, bytes: ByteArray) {
        var idx = 0
        for (y in 0 until rh) {
            val dstY = ry + y
            for (x in 0 until rw) {
                val b = bytes[idx++].toInt() and 0xFF
                val g = bytes[idx++].toInt() and 0xFF
                val r = bytes[idx++].toInt() and 0xFF
                idx++ // pad
                val dstX = rx + x
                if (dstX in 0 until width && dstY in 0 until height) {
                    framebuffer[dstY * width + dstX] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
    }

    private fun copyRect(srcX: Int, srcY: Int, dstX: Int, dstY: Int, rw: Int, rh: Int) {
        val temp = IntArray(rw * rh)
        for (y in 0 until rh) {
            val sy = srcY + y
            if (sy !in 0 until height) continue
            for (x in 0 until rw) {
                val sx = srcX + x
                if (sx in 0 until width) temp[y * rw + x] = framebuffer[sy * width + sx]
            }
        }
        for (y in 0 until rh) {
            val dy = dstY + y
            if (dy !in 0 until height) continue
            for (x in 0 until rw) {
                val dx = dstX + x
                if (dx in 0 until width) framebuffer[dy * width + dx] = temp[y * rw + x]
            }
        }
    }

    private fun fillRect(rx: Int, ry: Int, rw: Int, rh: Int, argb: Int) {
        for (y in 0 until rh) {
            val dy = ry + y
            if (dy !in 0 until height) continue
            val row = dy * width
            for (x in 0 until rw) {
                val dx = rx + x
                if (dx in 0 until width) framebuffer[row + dx] = argb
            }
        }
    }

    private fun readCompactLength(): Int? {
        if (available() < 1) return null
        val b0 = readU8()
        var len = b0 and 0x7F
        if ((b0 and 0x80) != 0) {
            if (available() < 1) return null
            val b1 = readU8()
            len = len or ((b1 and 0x7F) shl 7)
            if ((b1 and 0x80) != 0) {
                if (available() < 1) return null
                val b2 = readU8()
                len = len or ((b2 and 0xFF) shl 14)
            }
        }
        return len
    }

    private fun available(): Int = rawBytes.size - readPos
    private fun peekU8(offset: Int): Int = rawBytes[readPos + offset].toInt() and 0xFF
    private fun readU8(): Int = rawBytes[readPos++].toInt() and 0xFF
    private fun readU16(): Int = (readU8() shl 8) or readU8()
    private fun readU32(): Long = (readU8().toLong() shl 24) or (readU8().toLong() shl 16) or (readU8().toLong() shl 8) or readU8().toLong()
    private fun readS32(): Int = readU32().toInt()
    private fun skip(n: Int) { readPos += n }
    private fun readBytes(n: Int): ByteArray {
        val out = rawBytes.copyOfRange(readPos, readPos + n)
        readPos += n
        return out
    }

    fun close() {
        inflaters.forEach { it.end() }
        buffer.reset()
    }

    companion object {
        const val ENCODING_RAW = 0
        const val ENCODING_COPY_RECT = 1
        const val ENCODING_TIGHT = 7
        const val ENCODING_DESKTOP_SIZE = -223
        const val ENCODING_JPEG_QUALITY_7 = -25
        const val ENCODING_COMPRESSION_2 = -254

        fun buildSetPixelFormat(): ByteArray = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
            put(0) // msg type 0
            put(0); put(0); put(0) // pad
            put(32) // bpp
            put(24) // depth
            put(0) // little-endian
            put(1) // true-color
            putShort(255) // red-max
            putShort(255) // green-max
            putShort(255) // blue-max
            put(16) // red-shift
            put(8) // green-shift
            put(0) // blue-shift
            put(0); put(0); put(0) // pad
        }.array()

        fun buildSetEncodings(): ByteArray {
            val encs = intArrayOf(
                ENCODING_TIGHT,
                ENCODING_COPY_RECT,
                ENCODING_RAW,
                ENCODING_DESKTOP_SIZE,
                ENCODING_JPEG_QUALITY_7,
                ENCODING_COMPRESSION_2,
            )
            return ByteBuffer.allocate(4 + encs.size * 4).order(ByteOrder.BIG_ENDIAN).apply {
                put(2) // msg type 2
                put(0) // pad
                putShort(encs.size.toShort())
                encs.forEach { putInt(it) }
            }.array()
        }

        fun buildFramebufferUpdateRequest(x: Int, y: Int, w: Int, h: Int, incremental: Boolean): ByteArray =
            ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).apply {
                put(3) // msg type 3
                put(if (incremental) 1 else 0)
                putShort(x.toShort())
                putShort(y.toShort())
                putShort(w.toShort())
                putShort(h.toShort())
            }.array()

        fun buildKeyEvent(keysym: Int, down: Boolean): ByteArray =
            ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).apply {
                put(4) // msg type 4
                put(if (down) 1 else 0)
                putShort(0) // pad
                putInt(keysym)
            }.array()

        fun buildPointerEvent(buttonMask: Int, x: Int, y: Int): ByteArray =
            ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN).apply {
                put(5) // msg type 5
                put(buttonMask.toByte())
                putShort(x.coerceIn(0, 65535).toShort())
                putShort(y.coerceIn(0, 65535).toShort())
            }.array()
    }
}
