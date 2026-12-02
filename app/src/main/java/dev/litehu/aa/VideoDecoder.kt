package dev.litehu.aa

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import dev.litehu.L
import java.util.ArrayDeque

/**
 * Hardware H.264 decode straight to a Surface, tuned for latency rather than smoothness:
 *  - async MediaCodec: a frame goes into a free decoder buffer directly from the network thread,
 *    and each decoded frame is rendered the instant it is ready (no polling, no PTS pacing);
 *  - if the decoder falls behind, the backlog is dropped and decoding resumes at the next
 *    keyframe, so lag never accumulates.
 */
class VideoDecoder(private val spec: VideoSpec, private val requestKeyframe: () -> Unit) {

    private class Frame(val data: ByteArray, val off: Int, val len: Int, val flags: Int)

    private val lock = Any()
    private val cbThread = HandlerThread("video-cb", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val cbHandler = Handler(cbThread.looper)

    private var codec: MediaCodec? = null
    private val freeInputs = ArrayDeque<Int>()
    private val pending = ArrayDeque<Frame>()
    private var waitForKeyframe = true
    private var waitSince = 0L
    private var pts = 0L
    private var rendered = 0L
    @Volatile private var lastConfig: ByteArray? = null

    fun setSurface(s: Surface?) {
        val old: MediaCodec?
        synchronized(lock) {
            old = codec
            codec = null
            freeInputs.clear()
            pending.clear()
        }
        old?.let { stopCodec(it) }
        if (s == null) return
        val c = createCodec(s) ?: return
        synchronized(lock) {
            codec = c
            waitForKeyframe = true
            waitSince = android.os.SystemClock.uptimeMillis()
            lastConfig?.let { pending.add(Frame(it, 0, it.size, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) }
        }
        requestKeyframe()
    }

    /** Called from the network thread. [data] must not be modified afterwards. */
    fun feed(data: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        val nals = nalTypes(data, off, len)
        val hasIdr = nals and (1 shl 5) != 0
        val hasSps = nals and (1 shl 7) != 0
        // SPS/PPS sent on their own are codec config; SPS+PPS+IDR in one buffer is a normal frame.
        val isConfig = hasSps && !hasIdr
        if (isConfig) lastConfig = data.copyOfRange(off, off + len)
        var overflow = false
        synchronized(lock) {
            val c = codec ?: return
            if (waitForKeyframe) {
                val waitedTooLong = android.os.SystemClock.uptimeMillis() - waitSince > 1500
                if (!isConfig && !hasIdr && !waitedTooLong) return
                if (!isConfig) waitForKeyframe = false
            }
            val f = Frame(data, off, len, if (isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
            val idx = freeInputs.pollFirst()
            if (idx != null && pending.isEmpty()) {
                submit(c, idx, f)
            } else if (pending.size < MAX_PENDING) {
                pending.addLast(f)
            } else {
                pending.clear()
                waitForKeyframe = true
                waitSince = android.os.SystemClock.uptimeMillis()
                overflow = true
            }
        }
        if (overflow) {
            L.w("video: decoder behind, skipping to next keyframe")
            requestKeyframe()
        }
    }

    fun release() {
        setSurface(null)
        cbThread.quitSafely()
    }

    // Caller holds [lock].
    private fun submit(c: MediaCodec, idx: Int, f: Frame) {
        try {
            val buf = c.getInputBuffer(idx) ?: return
            buf.clear()
            if (f.len > buf.remaining()) {
                L.w("video: frame too large (${f.len})")
                c.queueInputBuffer(idx, 0, 0, 0, 0)
                return
            }
            buf.put(f.data, f.off, f.len)
            c.queueInputBuffer(idx, 0, f.len, (pts++) * 1000, f.flags)
        } catch (t: IllegalStateException) {
            // Codec was stopped concurrently (surface change); harmless.
        }
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) {
            synchronized(lock) {
                if (c !== codec) return
                val f = pending.pollFirst()
                if (f != null) submit(c, index, f) else freeInputs.addLast(index)
            }
        }

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (c !== codec) return
            try {
                c.releaseOutputBuffer(index, true)
                if (++rendered == 1L) L.i("video: first frame on screen")
            } catch (_: IllegalStateException) {}
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            L.e("video: codec error", e)
            if (e.isRecoverable || e.isTransient) requestKeyframe()
        }

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            L.i("video: output $format")
        }
    }

    private fun createCodec(s: Surface): MediaCodec? {
        fun format(lowLatency: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, spec.width, spec.height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, spec.width * spec.height)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
            if (lowLatency && Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        for (lowLatency in booleanArrayOf(true, false)) {
            var c: MediaCodec? = null
            try {
                c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                c.setCallback(callback, cbHandler)
                c.configure(format(lowLatency), s, null, 0)
                c.start()
                L.i("video: ${c.name} ${spec.width}x${spec.height} lowLatency=$lowLatency")
                return c
            } catch (t: Throwable) {
                L.w("video: codec setup failed (lowLatency=$lowLatency)", t)
                runCatching { c?.release() }
            }
        }
        L.e("video: no usable H.264 decoder")
        return null
    }

    private fun stopCodec(c: MediaCodec) {
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    /**
     * Bitmask of NAL unit types (bit n = type n; 5 = IDR, 7 = SPS) found in the buffer's head.
     * Only the first bytes are scanned: SPS/PPS are tiny and always precede the slice data.
     */
    private fun nalTypes(d: ByteArray, off: Int, len: Int): Int {
        var mask = 0
        val end = off + minOf(len, 512) - 3
        var i = off
        while (i < end) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                val t = d[i + 3].toInt() and 0x1F
                mask = mask or (1 shl t)
                if (t == 1 || t == 5) break // slice data follows; stop scanning
                i += 3
            } else i++
        }
        return mask
    }

    companion object {
        /** ~0.25 s at 30 fps; beyond this, latency matters more than the frames. */
        private const val MAX_PENDING = 8
    }
}
