package org.questhead.spatialsk

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Wire protocol, see PROTOCOL.md. */
object Proto {
    const val T_HELLO = 0x10
    const val T_CONFIG = 0x01
    const val T_VIDEO = 0x02
    const val T_INPUT = 0x11
    const val T_ERROR = 0x04

    fun write(out: DataOutputStream, type: Int, payload: ByteArray) {
        val n = payload.size
        val head = ByteArray(5)
        head[0] = type.toByte()
        head[1] = (n and 0xff).toByte()
        head[2] = ((n shr 8) and 0xff).toByte()
        head[3] = ((n shr 16) and 0xff).toByte()
        head[4] = ((n shr 24) and 0xff).toByte()
        synchronized(out) {
            out.write(head)
            out.write(payload)
            out.flush()
        }
    }

    fun read(input: DataInputStream): Pair<Int, ByteArray>? {
        val type = try {
            input.readUnsignedByte()
        } catch (e: Exception) {
            return null
        }
        val n = try {
            Integer.reverseBytes(input.readInt())
        } catch (e: Exception) {
            return null
        }
        if (n < 0 || n > 64 * 1024 * 1024) return null
        val payload = ByteArray(n)
        if (n > 0) {
            try {
                input.readFully(payload)
            } catch (e: Exception) {
                return null
            }
        }
        return type to payload
    }
}

/**
 * One streamed screen: connects to the host, decodes into the surface the
 * Spatial SDK panel hands us, and forwards pointer/keyboard input.
 */
class StreamClient(
    private var host: String = "",
    private var port: Int = 7710,
    private val output: String? = null,
) {
    companion object {
        private const val TAG = "QHSpatialSK"
    }

    private val running = AtomicBoolean(false)
    @Volatile private var socket: Socket? = null
    @Volatile private var out: DataOutputStream? = null
    @Volatile private var decoder: MediaCodec? = null
    @Volatile private var surface: Surface? = null

    /**
     * Input callbacks arrive on the main thread, where Android forbids network
     * I/O. Queue the JSON and let one writer thread own the socket.
     */
    private val outbox = LinkedBlockingQueue<String>(512)
    private var codec = "h264"
    private var videoW = 1920
    private var videoH = 1080
    private var started = false
    private var frames = 0L

    /** Called with the negotiated settings, for the UI. */
    var onConfig: ((String, Int, Int) -> Unit)? = null

    fun setHost(host: String, port: Int) {
        this.host = host
        this.port = port
        maybeStart()
    }

    fun attachSurface(s: Surface) {
        surface = s
        maybeStart()
    }

    private fun maybeStart() {
        if (started || host.isEmpty() || surface == null) return
        started = true
        running.set(true)
        thread(name = "qh-sk-stream") { session(surface!!) }
    }

    fun stop() {
        running.set(false)
        outbox.clear()
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        releaseDecoder()
    }

    private fun session(target: Surface) {
        var sock: Socket? = null
        try {
            sock = Socket()
            sock.connect(java.net.InetSocketAddress(host, port), 4000)
            sock.tcpNoDelay = true
            socket = sock
            val input = DataInputStream(sock.getInputStream())
            val o = DataOutputStream(sock.getOutputStream())
            out = o

            val hello = JSONObject()
                .put("proto", 1)
                .put("width", 1920)
                .put("height", 1080)
                .put("codecs", org.json.JSONArray().put("hevc").put("h264"))
                .put("panel", "Quest 3 (spatial)")
            output?.let { hello.put("output", it) }
            Proto.write(o, Proto.T_HELLO, hello.toString().toByteArray())
            thread(name = "qh-sk-input") { inputWriter(o) }

            while (running.get()) {
                val msg = Proto.read(input) ?: break
                when (msg.first) {
                    Proto.T_CONFIG -> {
                        val cfg = JSONObject(String(msg.second))
                        codec = cfg.optString("codec", codec)
                        videoW = cfg.optInt("width", videoW)
                        videoH = cfg.optInt("height", videoH)
                        Log.i(TAG, "config $cfg")
                        onConfig?.invoke(codec, videoW, videoH)
                        startDecoder(target)
                    }

                    Proto.T_VIDEO -> feed(msg.second)

                    Proto.T_ERROR -> {
                        Log.w(TAG, "server error: ${String(msg.second)}")
                        break
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) Log.w(TAG, "session ended: ${e.message}")
        } finally {
            releaseDecoder()
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun startDecoder(target: Surface) {
        releaseDecoder()
        val mime = if (codec == "hevc") "video/hevc" else "video/avc"
        try {
            val dec = MediaCodec.createDecoderByType(mime)
            val fmt = MediaFormat.createVideoFormat(mime, videoW, videoH)
            runCatching { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            dec.configure(fmt, target, null, 0)
            dec.start()
            decoder = dec
            Log.i(TAG, "decoder $mime ${videoW}x$videoH")
        } catch (e: Exception) {
            Log.e(TAG, "decoder failed", e)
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
        frames++
        if (frames % 120 == 0L) Log.i(TAG, "decoding frame $frames (${packet.size} bytes)")
        var pts = 0L
        for (i in 7 downTo 0) pts = (pts shl 8) or (packet[i].toLong() and 0xff)
        val key = (packet[8].toInt() and 1) != 0
        try {
            val idx = dec.dequeueInputBuffer(10000)
            if (idx >= 0) {
                val buf = dec.getInputBuffer(idx) ?: return
                buf.clear()
                val n = minOf(packet.size - 9, buf.remaining())
                buf.put(packet, 9, n)
                dec.queueInputBuffer(
                    idx, 0, n, pts,
                    if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                )
            }
            val info = MediaCodec.BufferInfo()
            while (true) {
                val o = dec.dequeueOutputBuffer(info, 0)
                if (o < 0) break
                dec.releaseOutputBuffer(o, true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "feed: ${e.message}")
        }
    }

    // ---- input -----------------------------------------------------------

    private fun inputWriter(o: DataOutputStream) {
        while (running.get()) {
            val line = try {
                outbox.poll(500, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue
            try {
                Proto.write(o, Proto.T_INPUT, line.toByteArray())
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "input write failed: ${e.message}")
                break
            }
        }
    }

    private fun send(json: JSONObject) {
        // Keep the most recent events if the writer falls behind; stale pointer
        // positions are useless, but buttons must not be lost. Dropping the
        // oldest entry is the least-bad compromise for a full queue.
        if (outbox.remainingCapacity() == 0) outbox.poll()
        outbox.offer(json.toString())
    }

    fun move(nx: Float, ny: Float) {
        send(JSONObject().put("t", "move").put("x", nx).put("y", ny))
    }

    fun button(b: Int, down: Boolean) {
        send(JSONObject().put("t", "button").put("b", b).put("down", down))
    }

    fun scroll(dy: Float) {
        send(JSONObject().put("t", "scroll").put("dy", dy))
    }

    fun key(code: Int, down: Boolean) {
        send(JSONObject().put("t", "key").put("code", code).put("down", down))
    }

    fun text(s: String) {
        send(JSONObject().put("t", "text").put("s", s))
    }
}
