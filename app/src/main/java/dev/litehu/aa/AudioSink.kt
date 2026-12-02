package dev.litehu.aa

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import dev.litehu.L
import java.util.concurrent.ArrayBlockingQueue

/**
 * One PCM output stream. The network thread hands over slices without copying; a single
 * writer thread feeds AudioTrack so a slow audio device never stalls video.
 */
class AudioSink(
    ctx: Context,
    private val name: String,
    private val usage: Int,
    private val contentType: Int,
    private val rate: Int,
    private val channels: Int,
    /** AudioManager focus to hold on the head unit while playing, or 0 for none. */
    private val focusGain: Int,
) {
    private class Chunk(val data: ByteArray, val off: Int, val len: Int)

    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val queue = ArrayBlockingQueue<Chunk>(48)
    private var track: AudioTrack? = null
    private var thread: Thread? = null
    @Volatile private var playing = false
    private var focusReq: AudioFocusRequest? = null

    private val attrs = AudioAttributes.Builder().setUsage(usage).setContentType(contentType).build()

    fun start() {
        if (playing) return
        playing = true
        if (track == null) {
            val chMask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val min = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT)
            track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(chMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min * 2, rate * channels * 2 / 10)) // >= 100 ms
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            thread = Thread({ writeLoop() }, "audio-$name").apply { start() }
        }
        if (focusGain != 0) {
            focusReq = AudioFocusRequest.Builder(focusGain).setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { }.build().also { am.requestAudioFocus(it) }
        }
        runCatching { track?.play() }
        L.i("audio $name: start")
    }

    fun write(data: ByteArray, off: Int, len: Int) {
        if (!playing || len <= 0) return
        if (!queue.offer(Chunk(data, off, len))) {
            queue.poll() // drop oldest rather than build latency
            queue.offer(Chunk(data, off, len))
        }
    }

    fun stop() {
        if (!playing) return
        playing = false
        queue.clear()
        runCatching { track?.pause(); track?.flush() }
        focusReq?.let { am.abandonAudioFocusRequest(it) }
        focusReq = null
        L.i("audio $name: stop")
    }

    fun release() {
        stop()
        thread?.interrupt()
        runCatching { track?.release() }
        track = null
    }

    private fun writeLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            while (true) {
                val c = queue.take()
                val t = track ?: return
                if (playing) t.write(c.data, c.off, c.len)
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            L.e("audio $name writer failed", t)
        }
    }
}
