package org.questhead.spatial

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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
    val output: String,
) : FrameLayout(context) {

    companion object {
        private const val TAG = "QHSpatial"
        /** Ray-dot → cursor aim offset, panel px (see pointerMove). */
        private const val AIM_OFFSET_PX = 48f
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
        private val LETTER_EVDEV = intArrayOf(
            30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
            49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44,
        )
        private val DIGIT_EVDEV = intArrayOf(11, 2, 3, 4, 5, 6, 7, 8, 9, 10)
    }

    private val surface = SurfaceView(context)
    private val ring = PointerRing(context)

    @Volatile private var socket: Socket? = null
    @Volatile private var outputStream: DataOutputStream? = null
    @Volatile private var running = true

    /**
     * Pointer callbacks run on the main thread, where Android forbids network
     * I/O. Queue input and let one writer thread own the socket. Moves are
     * coalesced (only the newest matters); keys/buttons/text are never
     * dropped, because the writer drains slower than a fast typist taps.
     */
    private val outbox = LinkedBlockingQueue<String>(1024)
    private val queueLock = Any()

    /** Typed characters waiting to be sent as one text message. */
    private val pendingText = StringBuilder()
    private val textHandler = Handler(Looper.getMainLooper())
    private val flushTextRunnable = Runnable { flushText() }

    /** Reports the negotiated stream settings so the control panel can show them. */
    var onStreamInfo: ((Proto.StreamInfo) -> Unit)? = null

    @Volatile private var decoder: MediaCodec? = null
    private val decoderLock = Any()
    private var codec = "h264"
    private var videoW = 1920
    private var videoH = 1080

    /** Bounded frame queue between socket reader and decoder thread. */
    private val frameQueue = LinkedBlockingQueue<ByteArray>(16)

    /** Host audio (T_AUDIO PCM) -> AudioTrack; lifecycle tied to the session. */
    private val audio = AudioSink(output)
    private var needKey = true
    private var droppedFrames = 0L
    private var decodedFrames = 0L

    /** Identity of the live connection; writers of dead connections retire. */
    @Volatile private var connToken: Any? = null

    /** Set when the server removes this output: close, and do not reconnect. */
    @Volatile private var evicted = false

    /** Modifiers latched by the Compose chips, re-applied after a reconnect. */
    private val heldPanelMods = LinkedHashSet<Int>()
    /** Android keycodes currently held down via dispatchKeyEvent. */
    private val heldKeys = mutableSetOf<Int>()

    init {
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(ring, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                startDecoderIfReady()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                // Panel resized: keep the server's framing current.
                if (ScreenRegistry.activePanel === this@ScreenPanel) reportViewing()
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                releaseDecoder()
            }
        })

        // Pointer input lives in the Compose overlay (ScreenActivity). The
        // embedded SurfaceView must not also handle it, or a tap is sent twice
        // and the View's hold-to-drag leaves a button stuck down.
        isFocusable = true
        isFocusableInTouchMode = true
        requestFocus()
    }

    fun start() {
        thread(name = "qh-panel-$output") { session() }
        thread(name = "qh-decode-$output") { decodeLoop() }
    }

    /** Host audio + viewer follow-gating: this panel is now the active
     *  one (or stopped being it). Activation also tells the server we
     *  are the panel being viewed, so its monitor window mirrors us. */
    fun setAudioActive(active: Boolean) {
        audio.setEnabled(active)
        if (active) reportViewing()
    }

    /** Tell the server this panel is the one being looked at, with its
     *  surface size for exact headset framing of snapshots. */
    fun reportViewing() {
        send(
            Proto.T_INPUT,
            JSONObject().put("t", "viewing")
                .put("vw", surface.width)
                .put("vh", surface.height),
        )
    }

    // ---- Compose input bridge --------------------------------------------

    /** Move the desktop pointer and the local ring together.
     *
     *  Aim offset: Horizon draws its ray dot above the panel exactly
     *  at the ray point, hiding the host cursor hotspot under it.
     *  Shift the mapping (and the reticle) up-left by [AIM_OFFSET_PX]
     *  panel px so the dot floats clear of the cursor; the reticle
     *  then marks the true click point. */
    fun pointerMove(nx: Float, ny: Float) {
        val ox = offsetAim(nx, width)
        val oy = offsetAim(ny, height)
        ring.at(ox, oy)
        moveTo(ox, oy)
    }

    private fun offsetAim(n: Float, extentPx: Int): Float =
        if (extentPx <= 0) n else (n - AIM_OFFSET_PX / extentPx).coerceIn(0f, 1f)

    fun pointerButton(b: Int, down: Boolean) = button(b, down)

    private var lastScrollSent = 0L

    /** Stick scroll: small arrow-key steps, ~13/s while held. */
    fun pointerScroll(dy: Float) {
        val now = SystemClock.uptimeMillis()
        if (now - lastScrollSent < 150L) return
        lastScrollSent = now
        val code = if (dy > 0) 103 else 108 // KEY_UP / KEY_DOWN
        repeat(2) { keyTap(code) }
    }

    /** Chip scroll: a full page per press. */
    fun pointerScrollPage(dy: Float) {
        val code = if (dy > 0) 104 else 109 // KEY_PAGEUP / KEY_PAGEDOWN
        keyTap(code)
    }

    fun pointerText(s: String) = text(s)

    fun pointerBackspace() = keyTap(14)

    fun pointerClick(b: Int) = click(b)

    fun pointerKeyDown(code: Int) {
        heldPanelMods.add(code)
        keyRaw(code, true)
    }

    fun pointerKeyUp(code: Int) {
        heldPanelMods.remove(code)
        keyRaw(code, false)
    }

    /** Release one latched modifier (key chips just tap; they are not wrapped). */
    fun pointerKey(code: Int, mods: List<Int>) {
        keyTap(code)
    }

    /** Drop a held mouse button and every latched/held key. */
    fun releaseLatched() {
        button(1, false)
        heldPanelMods.toList().forEach { keyRaw(it, false) }
        heldPanelMods.clear()
        heldKeys.toList().forEach { code ->
            val ev = evdevFor(code)
            if (ev > 0) keyRaw(ev, false)
        }
        heldKeys.clear()
    }

    fun click(buttonIndex: Int) {
        button(buttonIndex, true)
        button(buttonIndex, false)
    }

    fun stop() {
        // Queue the ups while the writer is still alive, then stop it.
        flushText()
        textHandler.removeCallbacks(flushTextRunnable)
        heldKeys.toList().forEach { code ->
            val ev = evdevFor(code)
            if (ev > 0) keyRaw(ev, false)
        }
        heldKeys.clear()
        heldPanelMods.toList().forEach { keyRaw(it, false) }
        try {
            Thread.sleep(50)
        } catch (_: InterruptedException) {
        }
        running = false
        outbox.clear()
        audio.stop()
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        releaseDecoder()
    }

    // ---- session ---------------------------------------------------------

    private fun session() {
        while (running && !evicted) {
            var sock: Socket? = null
            val token = Any()
            connToken = token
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
                thread(name = "qh-panel-input-$output") { inputWriter(out, token) }
                // The server released everything when the last session ended;
                // put back modifiers the user still has latched in the UI.
                heldPanelMods.toList().forEach { keyRaw(it, true) }

                while (running && connToken === token) {
                    val msg = Proto.read(input) ?: break
                    when (msg.first) {
                        Proto.T_CONFIG -> {
                            val cfg = JSONObject(String(msg.second))
                            codec = cfg.optString("codec", codec)
                            videoW = cfg.optInt("width", videoW)
                            videoH = cfg.optInt("height", videoH)
                            Log.i(TAG, "$output config $cfg")
                            val info = Proto.parseStreamInfo(cfg)
                            onStreamInfo?.invoke(info)
                            if (info.audioCodec == "pcm_s16le") {
                                audio.configure(info.audioRate, info.audioChannels)
                            }
                            post { startDecoderIfReady() }
                        }

                        Proto.T_VIDEO -> {
                            val pkt = msg.second
                            val isKey = pkt.size > 8 && (pkt[8].toInt() and 1) != 0
                            if (!frameQueue.offer(pkt)) {
                                if (isKey) {
                                    while (!frameQueue.offer(pkt)) frameQueue.poll()
                                } else {
                                    droppedFrames++
                                }
                            }
                        }

                        Proto.T_AUDIO -> {
                            audio.offer(msg.second)
                        }

                        Proto.T_ERROR -> {
                            Log.w(TAG, "$output server error: ${String(msg.second)}")
                            break
                        }

                        Proto.T_CLOSE_OUTPUT -> {
                            // Our screen is being removed on the host (e.g. ✕
                            // in the control panel or the bar widget). Close
                            // this window instead of freezing or reconnecting
                            // to whatever the server hands us next.
                            evicted = true
                            Log.i(TAG, "$output removed by server, closing window")
                            post {
                                (context as? Activity)?.finishAndRemoveTask()
                            }
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) Log.w(TAG, "$output session ended: ${e.message}")
            } finally {
                releaseDecoder()
                audio.stop()
                frameQueue.clear()
                outbox.clear()
                try {
                    sock?.close()
                } catch (_: Exception) {
                }
            }
            if (running) {
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    // ---- decoding --------------------------------------------------------

    private fun startDecoderIfReady() {
        if (!surface.holder.surface.isValid) return
        synchronized(decoderLock) {
            releaseDecoderLocked()
            val mime = if (codec == "hevc") "video/hevc" else "video/avc"
            try {
                val dec = MediaCodec.createDecoderByType(mime)
                val fmt = MediaFormat.createVideoFormat(mime, videoW, videoH)
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                dec.configure(fmt, surface.holder.surface, null, 0)
                dec.start()
                decoder = dec
                needKey = true
                Log.i(TAG, "$output decoder $mime ${videoW}x$videoH")
            } catch (e: Exception) {
                Log.e(TAG, "$output decoder failed", e)
            }
        }
    }

    private fun releaseDecoder() {
        synchronized(decoderLock) { releaseDecoderLocked() }
    }

    private fun releaseDecoderLocked() {
        try {
            decoder?.stop()
            decoder?.release()
        } catch (_: Exception) {
        }
        decoder = null
    }

    private fun feed(packet: ByteArray) {
        if (packet.size < 9) return
        var pts = 0L
        for (i in 7 downTo 0) pts = (pts shl 8) or (packet[i].toLong() and 0xff)
        val key = (packet[8].toInt() and 1) != 0
        synchronized(decoderLock) {
            val dec = decoder ?: return@synchronized
            if (needKey && !key) return@synchronized
            try {
                val idx = dec.dequeueInputBuffer(10000)
                if (idx < 0) {
                    // Decoder starved: drop forward to the next keyframe
                    // instead of blocking the decode thread (and, through
                    // the queue, growing latency without bound).
                    needKey = !key
                    droppedFrames++
                    return@synchronized
                }
                val buf = dec.getInputBuffer(idx) ?: return@synchronized
                buf.clear()
                val n = minOf(packet.size - 9, buf.remaining())
                buf.put(packet, 9, n)
                dec.queueInputBuffer(
                    idx, 0, n, pts,
                    if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                )
                if (key) needKey = false
                decodedFrames++
                if (decodedFrames % 600 == 0L) {
                    Log.i(TAG, "$output decoded=$decodedFrames dropped=$droppedFrames queue=${frameQueue.size}")
                }
                val info = MediaCodec.BufferInfo()
                var first = true
                while (true) {
                    val o = dec.dequeueOutputBuffer(info, if (first) 5000 else 0)
                    first = false
                    if (o >= 0) {
                        dec.releaseOutputBuffer(o, true)
                    } else {
                        break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "$output feed: ${e.message}")
            }
        }
    }

    /** Decode loop: session thread only enqueues, never waits on the codec. */
    private fun decodeLoop() {
        while (running) {
            val packet = try {
                frameQueue.poll(200, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            feed(packet)
        }
    }

    // ---- input -----------------------------------------------------------

    private fun inputWriter(out: DataOutputStream, token: Any) {
        while (running && connToken === token) {
            val line = synchronized(queueLock) { outbox.poll() }
            if (line == null) {
                try {
                    Thread.sleep(5)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            try {
                Proto.write(out, Proto.T_INPUT, line.toByteArray())
            } catch (e: Exception) {
                if (running) Log.w(TAG, "$output input write failed: ${e.message}")
                break
            }
        }
    }

    private fun send(type: Int, json: JSONObject) {
        if (type != Proto.T_INPUT) return
        val s = json.toString()
        val isMove = s.contains("\"t\":\"move\"")
        synchronized(queueLock) {
            if (isMove) {
                // Drop the newest move when full; never sacrifice a key.
                if (outbox.remainingCapacity() > 0) outbox.offer(s)
                return@synchronized
            }
            // A key/button must land at the *current* pointer, not behind a
            // backlog of stale moves: keep only the most recent queued move,
            // but preserve every queued non-move item in order. (Dropping
            // them here ate key-downs whose key-up arrived right behind —
            // taps like Enter/backspace vanished while their ups were sent.)
            val drained = ArrayList<String>()
            outbox.drainTo(drained)
            drained.lastOrNull { it.contains("\"t\":\"move\"") }?.let { outbox.offer(it) }
            for (item in drained) {
                if (!item.contains("\"t\":\"move\"")) outbox.offer(item)
            }
            if (outbox.remainingCapacity() == 0) outbox.poll()
            outbox.offer(s)
        }
    }

    private fun flushText() {
        val s = synchronized(pendingText) {
            if (pendingText.isEmpty()) ""
            else pendingText.toString().also { pendingText.setLength(0) }
        }
        if (s.isNotEmpty()) {
            send(Proto.T_INPUT, JSONObject().put("t", "text").put("s", s))
        }
    }

    private var lastMoveAt = 0L
    private var lastMoveX = -1f
    private var lastMoveY = -1f

    private fun moveTo(nx: Float, ny: Float) {
        // The ray emits far more moves than a desktop needs; each one costs a
        // ydotool process on the host, so throttle and drop stationary moves.
        val now = SystemClock.uptimeMillis()
        if (now - lastMoveAt < 25L) return
        if (Math.abs(nx - lastMoveX) < 0.0015f && Math.abs(ny - lastMoveY) < 0.0015f) return
        lastMoveAt = now
        lastMoveX = nx
        lastMoveY = ny
        try {
            send(Proto.T_INPUT, JSONObject().put("t", "move").put("x", nx).put("y", ny))
        } catch (_: Exception) {
        }
    }

    private fun button(b: Int, down: Boolean) {
        flushText()
        try {
            send(Proto.T_INPUT, JSONObject().put("t", "button").put("b", b).put("down", down))
        } catch (_: Exception) {
        }
    }

    private fun keyRaw(code: Int, down: Boolean) {
        flushText()
        try {
            send(Proto.T_INPUT, JSONObject().put("t", "key").put("code", code).put("down", down))
        } catch (_: Exception) {
        }
    }

    private fun keyTap(code: Int) {
        keyRaw(code, true)
        keyRaw(code, false)
    }

    private fun text(s: String) {
        // Batch fast taps into one text message (one ydotool invocation on
        // the host) instead of spawning a process per character; flushed
        // after 40ms idle or before any key/button send.
        synchronized(pendingText) { pendingText.append(s) }
        textHandler.removeCallbacks(flushTextRunnable)
        textHandler.postDelayed(flushTextRunnable, 40)
    }

    // Hardware keys (desk keyboard, Bluetooth, controllers) as real evdev
    // down/up pairs, so held keys and chords (Ctrl+C, Shift+Tab) work.
    // Plain printable keys go as text so IME/shift produce the right glyph.
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        val down = e.action == KeyEvent.ACTION_DOWN
        if (code == KeyEvent.KEYCODE_BUTTON_A) {
            if (down) click(1)
            return true
        }
        if (code == KeyEvent.KEYCODE_BUTTON_L1) {
            if (down) click(3)
            return true
        }
        val plain = !e.isCtrlPressed && !e.isAltPressed && !e.isMetaPressed
        if (down && plain && isPrintable(code)) {
            val ch = e.unicodeChar
            if (ch != 0) {
                text(String(Character.toChars(ch)))
                return true
            }
        }
        val evdev = evdevFor(code)
        if (evdev > 0) {
            if (down) {
                if (heldKeys.add(code)) keyRaw(evdev, true)
            } else if (heldKeys.remove(code)) {
                keyRaw(evdev, false)
            }
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    private fun isPrintable(keyCode: Int): Boolean =
        (keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) ||
            (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) ||
            keyCode == KeyEvent.KEYCODE_SPACE ||
            keyCode == KeyEvent.KEYCODE_COMMA ||
            keyCode == KeyEvent.KEYCODE_PERIOD ||
            keyCode == KeyEvent.KEYCODE_SLASH ||
            keyCode == KeyEvent.KEYCODE_SEMICOLON ||
            keyCode == KeyEvent.KEYCODE_APOSTROPHE ||
            keyCode == KeyEvent.KEYCODE_GRAVE ||
            keyCode == KeyEvent.KEYCODE_MINUS ||
            keyCode == KeyEvent.KEYCODE_EQUALS ||
            keyCode == KeyEvent.KEYCODE_LEFT_BRACKET ||
            keyCode == KeyEvent.KEYCODE_RIGHT_BRACKET ||
            keyCode == KeyEvent.KEYCODE_BACKSLASH

    // Android KeyEvent -> Linux evdev, mirroring the Views client's table.
    private fun evdevFor(keyCode: Int): Int {
        if (keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            return LETTER_EVDEV[keyCode - KeyEvent.KEYCODE_A]
        }
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            return DIGIT_EVDEV[keyCode - KeyEvent.KEYCODE_0]
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> 57
            KeyEvent.KEYCODE_ENTER -> K_ENTER
            KeyEvent.KEYCODE_DEL -> K_BACKSPACE
            KeyEvent.KEYCODE_FORWARD_DEL -> 111
            KeyEvent.KEYCODE_TAB -> K_TAB
            KeyEvent.KEYCODE_ESCAPE -> K_ESC
            KeyEvent.KEYCODE_DPAD_LEFT -> K_LEFT
            KeyEvent.KEYCODE_DPAD_UP -> K_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> K_DOWN
            KeyEvent.KEYCODE_DPAD_RIGHT -> K_RIGHT
            KeyEvent.KEYCODE_MOVE_HOME -> 102
            KeyEvent.KEYCODE_MOVE_END -> 107
            KeyEvent.KEYCODE_PAGE_UP -> 104
            KeyEvent.KEYCODE_PAGE_DOWN -> 109
            KeyEvent.KEYCODE_INSERT -> 110
            KeyEvent.KEYCODE_COMMA -> 51
            KeyEvent.KEYCODE_PERIOD -> 52
            KeyEvent.KEYCODE_SLASH -> 53
            KeyEvent.KEYCODE_SEMICOLON -> 39
            KeyEvent.KEYCODE_APOSTROPHE -> 40
            KeyEvent.KEYCODE_GRAVE -> 41
            KeyEvent.KEYCODE_MINUS -> 12
            KeyEvent.KEYCODE_EQUALS -> 13
            KeyEvent.KEYCODE_LEFT_BRACKET -> 26
            KeyEvent.KEYCODE_RIGHT_BRACKET -> 27
            KeyEvent.KEYCODE_BACKSLASH -> 43
            KeyEvent.KEYCODE_CTRL_LEFT -> K_CTRL
            KeyEvent.KEYCODE_CTRL_RIGHT -> 97
            KeyEvent.KEYCODE_SHIFT_LEFT -> K_SHIFT
            KeyEvent.KEYCODE_SHIFT_RIGHT -> 54
            KeyEvent.KEYCODE_ALT_LEFT -> K_ALT
            KeyEvent.KEYCODE_ALT_RIGHT -> 100
            KeyEvent.KEYCODE_META_LEFT -> K_SUPER
            KeyEvent.KEYCODE_META_RIGHT -> 126
            else -> 0
        }
    }

    /** Local cursor feedback; the streamed cursor lags by encode+network.
     *
     *  Drawn as a reticle (hollow ring + cardinal ticks) because the
     *  system ray dot sits exactly on the hotspot and hides the real
     *  cursor painted into the video — with the center covered, the
     *  ticks still show alignment on small targets like bar icons. */
    private class PointerRing(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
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
            val r = 13f * density
            val tickIn = r + 4f * density
            val tickOut = r + 12f * density
            // Dark underlay pass under the cyan pass: readable on
            // both bright and dark video content.
            for ((w, c) in listOf(4f * density to 0xB3000000.toInt(), 2.2f * density to 0xFF29E3FF.toInt())) {
                paint.strokeWidth = w
                paint.color = c
                canvas.drawCircle(px, py, r, paint)
                canvas.drawLine(px - tickOut, py, px - tickIn, py, paint)
                canvas.drawLine(px + tickIn, py, px + tickOut, py, paint)
                canvas.drawLine(px, py - tickOut, px, py - tickIn, paint)
                canvas.drawLine(px, py + tickOut, px, py + tickIn, paint)
            }
        }
    }
}
