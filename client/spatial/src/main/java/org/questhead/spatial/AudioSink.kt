package org.questhead.spatial

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Plays the server's PCM audio frames (T_AUDIO: raw s16le, 10ms each)
 * through an AudioTrack on a dedicated writer thread.
 *
 * Bounded, drop-oldest queue: host audio must stay live, so a stalled
 * network sheds old frames instead of accumulating latency. The track
 * is created lazily on the first frame after configure() and torn
 * down by stop() (session end / panel close).
 */
class AudioSink(private val label: String = "audio") {

    private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_FRAMES)
    @Volatile private var track: AudioTrack? = null
    @Volatile private var writer: Thread? = null
    @Volatile private var running = false
    @Volatile private var broken = false
    /** Only the active panel may play; others drop frames silently. */
    @Volatile private var enabled = true

    private var sampleRate = 48000
    private var channels = 2

    /** Adopt the format from the server config; restarts playback if it changed mid-stream. */
    @Synchronized
    fun configure(rate: Int, chans: Int) {
        if (rate <= 0 || chans !in 1..2) return
        if (running && (rate != sampleRate || chans != channels)) stopLocked()
        sampleRate = rate
        channels = chans
    }

    /** Enable/disable playback (owned by ScreenRegistry's active-panel routing). */
    @Synchronized
    fun setEnabled(active: Boolean) {
        if (enabled == active) return
        enabled = active
        if (!active) stopLocked()
    }

    fun offer(frame: ByteArray) {
        if (broken || !enabled) return
        ensureStarted()
        if (!running) return
        if (!queue.offer(frame)) {
            queue.poll() // drop oldest: live audio over completeness
            queue.offer(frame)
        }
    }

    @Synchronized
    private fun ensureStarted() {
        if (running || broken) return
        val t = try {
            val ch = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, ch, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) throw IllegalStateException("bad minBufferSize $minBuf")
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(ch)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "$label: AudioTrack init failed (audio disabled): ${e.message}")
            broken = true
            return
        }
        track = t
        running = true
        val w = Thread({ runWriter(t) }, "qh-audio-$label")
        w.isDaemon = true
        writer = w
        w.start()
        Log.i(TAG, "$label: audio ${sampleRate}Hz x$channels started")
    }

    private fun runWriter(t: AudioTrack) {
        var frames = 0L
        try {
            t.play()
            while (running) {
                val f = queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                var off = 0
                while (off < f.size && running) {
                    val n = t.write(f, off, f.size - off, AudioTrack.WRITE_BLOCKING)
                    if (n <= 0) break
                    off += n
                }
                frames++
                if (frames % 500L == 0L) {
                    Log.i(TAG, "$label: audio frames=$frames queued=${queue.size}")
                }
            }
        } catch (e: Exception) {
            if (running) Log.w(TAG, "$label: audio writer ended: ${e.message}")
        }
    }

    @Synchronized
    fun stop() = stopLocked()

    private fun stopLocked() {
        val wasRunning = running
        running = false
        queue.clear()
        val t = track
        track = null
        writer?.interrupt()
        writer = null
        if (t != null) {
            try {
                t.pause()
                t.flush()
                t.stop()
                t.release()
            } catch (_: Exception) {
            }
        }
        if (wasRunning) Log.i(TAG, "$label: audio stopped")
    }

    companion object {
        private const val TAG = "QHSpatial"
        private const val QUEUE_FRAMES = 40 // ~400ms ceiling; drop-oldest beyond it
    }
}
