package com.yourapp.linux

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Log
import android.view.SurfaceHolder
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VncClient(
    rawInput: InputStream,
    private val output: OutputStream,
    private val holder: SurfaceHolder
) {
    companion object {
        private const val TAG = "VncClient"
        private const val MSG_SET_PIXEL_FORMAT: Byte = 0
        private const val MSG_SET_ENCODINGS: Byte = 2
        private const val MSG_FB_UPDATE_REQUEST: Byte = 3
        const val MSG_KEY_EVENT: Byte = 4
        const val MSG_POINTER_EVENT: Byte = 5
        private const val MSG_SET_DESKTOP_SIZE = 251
        private const val SVR_FB_UPDATE = 0
        private const val ENC_RAW = 0
        private const val ENC_DESKTOP_SIZE = -223          // 0xFFFFFF21
        private const val ENC_EXTENDED_DESKTOP_SIZE = -308 // 0xFFFFFECC
        private const val READ_BUF = 256 * 1024
    }

    private val input = BufferedInputStream(object : java.io.FilterInputStream(rawInput) {
        override fun available(): Int = 1
    }, READ_BUF)

    var fbWidth = 0; private set
    var fbHeight = 0; private set
    private var bitmap: Bitmap? = null
    private var rawBuf = ByteArray(0)
    private var pixelBuf = IntArray(0)

    @Volatile var running = false

    private fun readByte(): Int = input.read().also { if (it < 0) error("EOF") }
    private fun readShort(): Int = (readByte() shl 8) or readByte()
    private fun readInt(): Int = (readShort() shl 16) or readShort()

    private fun readFully(buf: ByteArray, len: Int = buf.size) {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) error("EOF")
            off += n
        }
    }

    fun connect(onReady: (() -> Unit)? = null) {
        running = true
        handshake()
        serverInit()
        sendPixelFormat()
        sendEncodings()
        requestUpdate(false)
        onReady?.invoke()
        mainLoop()
    }

    private fun handshake() {
        val version = ByteArray(12); readFully(version)
        Log.d(TAG, "Server: ${String(version).trim()}")
        output.write("RFB 003.008\n".toByteArray()); output.flush()

        val numTypes = readByte()
        if (numTypes == 0) {
            val errLen = readInt(); val err = ByteArray(errLen); readFully(err)
            error("Server refused: ${String(err)}")
        }
        val types = ByteArray(numTypes); readFully(types)
        val chosen = if (types.contains(1)) 1 else types[0].toInt()
        output.write(chosen); output.flush()

        if (chosen == 2) {
            val challenge = ByteArray(16); readFully(challenge)
            output.write(ByteArray(16)); output.flush()
        }
        val result = readInt()
        if (result != 0) {
            val len = readInt(); val msg = ByteArray(len); readFully(msg)
            error("Auth failed: ${String(msg)}")
        }
        Log.d(TAG, "Handshake OK, auth=$chosen")
    }

    private fun serverInit() {
        output.write(1); output.flush()
        fbWidth = readShort()
        fbHeight = readShort()
        readFully(ByteArray(16))
        val nameLen = readInt(); val name = ByteArray(nameLen); readFully(name)
        Log.d(TAG, "Desktop: ${fbWidth}x${fbHeight} '${String(name)}'")
        allocateBuffers(fbWidth, fbHeight)
    }

    private fun allocateBuffers(w: Int, h: Int) {
        bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val maxPixels = w * h
        rawBuf = ByteArray(maxPixels * 4)
        pixelBuf = IntArray(maxPixels)
    }

    private fun sendPixelFormat() {
        val b = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        b.put(MSG_SET_PIXEL_FORMAT)
        b.put(0); b.put(0); b.put(0)
        b.put(32); b.put(24); b.put(0); b.put(1)
        b.putShort(255); b.putShort(255); b.putShort(255)
        b.put(16); b.put(8); b.put(0)
        b.put(0); b.put(0); b.put(0)
        output.write(b.array()); output.flush()
    }

    private fun sendEncodings() {
        val encodings = intArrayOf(ENC_RAW, ENC_EXTENDED_DESKTOP_SIZE, ENC_DESKTOP_SIZE)
        val b = ByteBuffer.allocate(4 + encodings.size * 4).order(ByteOrder.BIG_ENDIAN)
        b.put(MSG_SET_ENCODINGS); b.put(0)
        b.putShort(encodings.size.toShort())
        encodings.forEach { b.putInt(it) }
        output.write(b.array()); output.flush()
        Log.d(TAG, "Sending encodings")
    }

    private fun requestUpdate(incremental: Boolean) {
        val b = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
        b.put(MSG_FB_UPDATE_REQUEST)
        b.put(if (incremental) 1 else 0)
        b.putShort(0); b.putShort(0)
        b.putShort(fbWidth.toShort()); b.putShort(fbHeight.toShort())
        output.write(b.array()); output.flush()
    }

    private fun mainLoop() {
        while (running) {
            when (readByte()) {
                SVR_FB_UPDATE -> handleUpdate()
                1 -> skipSetColourMapEntries()
                2 -> Unit  // Bell
                3 -> skipServerCutText()
            }
        }
    }

    private fun skipSetColourMapEntries() {
        readByte()
        val numColours = readShort().also { readShort() }
        readFully(ByteArray(numColours * 6))
    }

    private fun skipServerCutText() {
        readFully(ByteArray(3))
        val len = readInt(); readFully(ByteArray(len))
    }

    private fun handleUpdate() {
        readByte()
        val rects = readShort()
        val bm = bitmap ?: return

        repeat(rects) {
            val x = readShort(); val y = readShort()
            val w = readShort(); val h = readShort()
            val enc = readInt()

            when (enc) {
                ENC_RAW -> {
                    if (w > 0 && h > 0) {
                        val bytes = w * h * 4
                        readFully(rawBuf, bytes)
                        val count = w * h
                        for (i in 0 until count) {
                            val base = i * 4
                            val r = rawBuf[base].toInt() and 0xFF
                            val g = rawBuf[base + 1].toInt() and 0xFF
                            val bv = rawBuf[base + 2].toInt() and 0xFF
                            pixelBuf[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bv
                        }
                        bm.setPixels(pixelBuf, 0, w, x, y, w, h)
                    }
                }
                ENC_DESKTOP_SIZE -> {
                    // Simple desktop resize — new size is w x h from the rect
                    Log.d(TAG, "DesktopSize resize: ${w}x${h}")
                    applyResize(w, h)
                }
                ENC_EXTENDED_DESKTOP_SIZE -> {
                    // x=requestor, y=statusCode; read screen data then apply if success
                    val statusCode = y
                    val numScreens = readByte()
                    readFully(ByteArray(3)) // padding
                    readFully(ByteArray(numScreens * 16)) // skip screen details
                    if (statusCode == 0) {
                        Log.d(TAG, "ExtendedDesktopSize resize: ${w}x${h}")
                        applyResize(w, h)
                    } else {
                        Log.w(TAG, "ExtendedDesktopSize status=$statusCode (resize refused)")
                    }
                }
                else -> Log.w(TAG, "Unknown encoding $enc for rect ${w}x${h}")
            }
        }

        render(bm)
        if (running) requestUpdate(true)
    }

    private fun applyResize(w: Int, h: Int) {
        if (w == fbWidth && h == fbHeight || w <= 0 || h <= 0) return
        fbWidth = w; fbHeight = h
        allocateBuffers(w, h)
        Log.d(TAG, "Framebuffer resized to ${w}x${h}")
    }

    private fun render(bm: Bitmap) {
        val canvas: Canvas = try {
            holder.lockHardwareCanvas() ?: holder.lockCanvas() ?: return
        } catch (e: Exception) { return }
        try {
            canvas.drawBitmap(bm, null, Rect(0, 0, canvas.width, canvas.height), null)
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
    }

    fun sendSetDesktopSize(width: Int, height: Int) {
        if (!running || width <= 0 || height <= 0) return
        synchronized(output) {
            try {
                // RFB msg 251 wire layout (24 bytes total):
                //   type(1) + pad(1) + w(2) + h(2) + numScreens(1) + pad(1)
                //   + screen[ id(4)+x(2)+y(2)+w(2)+h(2)+flags(4) ] = 16 bytes
                val b = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
                b.put(MSG_SET_DESKTOP_SIZE.toByte())
                b.put(0)                      // padding
                b.putShort(width.toShort())   // new width
                b.putShort(height.toShort())  // new height
                b.put(1)                      // num screens  ← 1 byte, NOT putShort!
                b.put(0)                      // padding      ← 1 byte
                // Screen 0
                b.putInt(0)                   // screen id
                b.putShort(0)                 // x-origin
                b.putShort(0)                 // y-origin
                b.putShort(width.toShort())   // width
                b.putShort(height.toShort())  // height
                b.putInt(0)                   // flags
                output.write(b.array()); output.flush()
                Log.d(TAG, "Sent SetDesktopSize ${width}x${height}")
            } catch (e: Exception) {
                Log.e(TAG, "sendSetDesktopSize: ${e.message}")
            }
        }
    }

    fun sendPointerEvent(x: Int, y: Int, buttons: Int) {
        if (!running) return
        synchronized(output) {
            try {
                val b = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
                b.put(MSG_POINTER_EVENT); b.put(buttons.toByte())
                b.putShort(x.toShort()); b.putShort(y.toShort())
                output.write(b.array()); output.flush()
            } catch (e: Exception) { Log.e(TAG, "pointer: ${e.message}") }
        }
    }

    fun sendKeyEvent(keySym: Int, down: Boolean) {
        if (!running) return
        synchronized(output) {
            try {
                val b = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                b.put(MSG_KEY_EVENT); b.put(if (down) 1 else 0)
                b.put(0); b.put(0); b.putInt(keySym)
                output.write(b.array()); output.flush()
            } catch (e: Exception) { Log.e(TAG, "key: ${e.message}") }
        }
    }

    fun stop() { running = false }
}
