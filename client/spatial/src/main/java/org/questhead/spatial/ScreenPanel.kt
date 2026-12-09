package org.questhead.spatial

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * One mirrored screen: TCP session, hardware decode into a SurfaceView, and
 * pointer/keyboard input back to the host.
 *
 * A plain View on purpose — the spatial activity hosts one of these per
 * window, so each screen owns its own connection and decoder.
 */
class ScreenPanel(
    context: Context,
    private val host: String,
    private val port: Int,
    private val output: String,
) : FrameLayout(context) {

    companion object {
        private const val TAG = "QHSpatial"
        private const val K_ESC = 1
        private const val K_TAB = 15
        private const val K_ENTER = 28
        private const val K_BACKSPACE = 14
        private const val K_LEFT = 105
        private const val K_UP = 103
        private const val K_DOWN = 108
        private const val K_RIGHT = 106
        private const val K_CTRL = 29
        private const val K_ALT = 56
        private const val K_SHIFT = 42
        private const val K_SUPER = 125
    }

    private val surface = SurfaceView(context)
    private val ring = PointerRing(context)

    @Volatile private var socket: Socket? = null
    @Volatile private var outputStream: DataOutputStream? = null
    @Volatile private var running = true

    private var decoder: MediaCodec? = null
    private var codec = "h264"
    private var videoW = 1920
    private var videoH = 1080

    private var btnHeld = false
    private var downAt = 0L
    private var downX = 0f
    private var downY = 0f

    init {
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(ring, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                startDecoderIfReady()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                releaseDecoder()
            }
        })

        surface.setOnTouchListener { v, e -> onTouch(v, e) }
        surface.setOnHoverListener { v, e -> onHover(v, e) }
        isFocusable = true
        isFocusableInTouchMode = true
        requestFocus()
    }

    fun start() {
        thread(name = "qh-panel-$output") { session() }
    }

    fun stop() {
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        releaseDecoder()
    }

    // ---- session ---------------------------------------------------------

    private fun session() {
        var sock: Socket? = null
        try {
            sock = Socket()
            sock.connect(InetSocketAddress(host, port), 4000)
            sock.tcpNoDelay = true
            socket = sock
            val input = DataInputStream(sock.getInputStream())
            val out = DataOutputStream(sock.getOutputStream())
            outputStream = out

            val hello = JSONObject()
                .put("proto", 1)
                .put("width", videoW)
                .put("height", videoH)
                .put("panel", android.os.Build.MODEL)
                .put("codecs", org.json.JSONArray().put("hevc").put("h264"))
                .put("output", output)
            Proto.write(out, Proto.T_HELLO, hello.toString().toByteArray())

            while (running) {
                val msg = Proto.read(input) ?: break
                when (msg.first) {
                    Proto.T_CONFIG -> {
                        val cfg = JSONObject(String(msg.second))
                        codec = cfg.optString("codec", codec)
                        videoW = cfg.optInt("width", videoW)
                        videoH = cfg.optInt("height", videoH)
                        Log.i(TAG, "$output config $cfg")
                        post { startDecoderIfReady() }
                    }

                    Proto.T_VIDEO -> feed(msg.second)

                    Proto.T_ERROR -> {
                        Log.w(TAG, "$output server error: ${String(msg.second)}")
                        break
                    }
                }
            }
        } catch (e: Exception) {
            if (running) Log.w(TAG, "$output session ended: ${e.message}")
        } finally {
            releaseDecoder()
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    // ---- decoding --------------------------------------------------------

    private fun startDecoderIfReady() {
        if (!surface.holder.surface.isValid) return
        releaseDecoder()
        val mime = if (codec == "hevc") "video/hevc" else "video/avc"
        try {
            val dec = MediaCodec.createDecoderByType(mime)
            val fmt = MediaFormat.createVideoFormat(mime, videoW, videoH)
            fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            dec.configure(fmt, surface.holder.surface, null, 0)
            dec.start()
            decoder = dec
            Log.i(TAG, "$output decoder $mime ${videoW}x$videoH")
        } catch (e: Exception) {
            Log.e(TAG, "$output decoder failed", e)
        }
    }

    private fun releaseDecoder() {
        try {
            decoder?.stop()
            decoder?.release()
        } catch (_: Exception) {
        }
        decoder = null
    }

    private fun feed(packet: ByteArray) {
        val dec = decoder ?: return
        if (packet.size < 9) return
        var pts = 0L
        for (i in 7 downTo 0) pts = (pts shl 8) or (packet[i].toLong() and 0xff)
        val key = (packet[8].toInt() and 1) != 0
        try {
            var idx = -1
            val deadline = SystemClock.uptimeMillis() + 200
            do {
                idx = dec.dequeueInputBuffer(5000)
            } while (idx < 0 && SystemClock.uptimeMillis() < deadline)
            if (idx < 0) return
            val buf = dec.getInputBuffer(idx) ?: return
            buf.clear()
            val n = minOf(packet.size - 9, buf.remaining())
            buf.put(packet, 9, n)
            dec.queueInputBuffer(
                idx, 0, n, pts,
                if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
            )
            val info = MediaCodec.BufferInfo()
            while (true) {
                val o = dec.dequeueOutputBuffer(info, 0)
                if (o < 0) break
                dec.releaseOutputBuffer(o, true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "$output feed: ${e.message}")
        }
    }

    // ---- input -----------------------------------------------------------

    private fun send(type: Int, json: JSONObject) {
        val out = outputStream ?: return
        try {
            synchronized(this) { Proto.write(out, type, json.toString().toByteArray()) }
        } catch (_: Exception) {
        }
    }

    private fun moveTo(nx: Float, ny: Float) {
        try {
            send(Proto.T_INPUT, JSONObject().put("t", "move").put("x", nx).put("y", ny))
        } catch (_: Exception) {
        }
    }

    private fun button(b: Int, down: Boolean) {
        try {
            send(Proto.T_INPUT, JSONObject().put("t", "button").put("b", b).put("down", down))
        } catch (_: Exception) {
        }
    }

    private fun keyTap(code: Int) {
        try {
            send(Proto.T_INPUT, JSONObject().put("t", "key").put("code", code).put("down", true))
            send(Proto.T_INPUT, JSONObject().put("t", "key").put("code", code).put("down", false))
        } catch (_: Exception) {
        }
    }

    private fun text(s: String) {
        try {
            send(Proto.T_INPUT, JSONObject().put("t", "text").put("s", s))
        } catch (_: Exception) {
        }
    }

    private fun norm(v: View, e: MotionEvent): Pair<Float, Float> =
        (e.x / maxOf(1, v.width)).coerceIn(0f, 1f) to
            (e.y / maxOf(1, v.height)).coerceIn(0f, 1f)

    /** Tap clicks, press-and-hold drags, move-without-hold just moves. */
    private fun onTouch(v: View, e: MotionEvent): Boolean {
        val (nx, ny) = norm(v, e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downAt = SystemClock.uptimeMillis()
                downX = nx
                downY = ny
                btnHeld = false
                ring.at(nx, ny)
                moveTo(nx, ny)
                postDelayed({ if (!btnHeld) { btnHeld = true; button(1, true) } }, 350)
            }

            MotionEvent.ACTION_MOVE -> {
                ring.at(nx, ny)
                moveTo(nx, ny)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                moveTo(nx, ny)
                val moved = Math.hypot((nx - downX).toDouble(), (ny - downY).toDouble()) > 0.02
                if (btnHeld) {
                    button(1, false)
                    btnHeld = false
                } else if (!moved && SystemClock.uptimeMillis() - downAt < 350) {
                    button(1, true)
                    button(1, false)
                }
                ring.hideSoon()
            }
        }
        return true
    }

    private fun onHover(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                val (nx, ny) = norm(v, e)
                ring.at(nx, ny)
                moveTo(nx, ny)
            }

            MotionEvent.ACTION_HOVER_EXIT -> ring.hideSoon()
        }
        return true
    }

    /** Hardware keys (desk keyboard, Bluetooth, controllers). */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        val down = e.action == KeyEvent.ACTION_DOWN
        if (code == KeyEvent.KEYCODE_BUTTON_A && down) {
            button(1, true); button(1, false); return true
        }
        if (code == KeyEvent.KEYCODE_BUTTON_L1 && down) {
            button(3, true); button(3, false); return true
        }
        if (down) {
            val ch = e.unicodeChar
            val plain = !e.isCtrlPressed && !e.isAltPressed && !e.isMetaPressed
            if (plain && ch != 0) {
                text(String(Character.toChars(ch)))
                return true
            }
        }
        val evdev = evdevFor(code)
        if (evdev > 0) {
            if (down) keyTap(evdev)
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    private fun evdevFor(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_ENTER -> K_ENTER
        KeyEvent.KEYCODE_DEL -> K_BACKSPACE
        KeyEvent.KEYCODE_TAB -> K_TAB
        KeyEvent.KEYCODE_ESCAPE -> K_ESC
        KeyEvent.KEYCODE_DPAD_LEFT -> K_LEFT
        KeyEvent.KEYCODE_DPAD_UP -> K_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> K_DOWN
        KeyEvent.KEYCODE_DPAD_RIGHT -> K_RIGHT
        KeyEvent.KEYCODE_CTRL_LEFT -> K_CTRL
        KeyEvent.KEYCODE_ALT_LEFT -> K_ALT
        KeyEvent.KEYCODE_SHIFT_LEFT -> K_SHIFT
        KeyEvent.KEYCODE_META_LEFT -> K_SUPER
        else -> 0
    }

    /** Local cursor feedback; the streamed cursor lags by encode+network. */
    private class PointerRing(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = 0xFF29E3FF.toInt()
        }
        private var px = -1f
        private var py = -1f

        fun at(nx: Float, ny: Float) {
            px = nx * width
            py = ny * height
            invalidate()
        }

        fun hideSoon() {
            postDelayed({ px = -1f; invalidate() }, 400)
        }

        override fun onDraw(canvas: Canvas) {
            if (px < 0) return
            canvas.drawCircle(px, py, 16f, paint)
        }
    }
}
