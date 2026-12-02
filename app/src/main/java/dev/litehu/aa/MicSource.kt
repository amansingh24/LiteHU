package dev.litehu.aa

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import dev.litehu.L

/** 16 kHz mono microphone capture for Assistant and calls. Only runs while the phone has it open. */
class MicSource(private val onData: (ByteArray, Int) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val rate = 16000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 4096) * 2)
            } catch (t: Throwable) { L.e("mic: cannot open", t); running = false; return@Thread }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                L.e("mic: not initialised (permission granted?)"); rec.release(); running = false; return@Thread
            }
            val buf = ByteArray(2048) // 64 ms chunks
            try {
                rec.startRecording()
                L.i("mic: open")
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) onData(buf, n) else if (n < 0) break
                }
            } catch (t: Throwable) {
                L.e("mic failed", t)
            } finally {
                runCatching { rec.stop() }
                rec.release()
                L.i("mic: closed")
            }
        }, "mic").apply { start() }
    }

    fun stop() {
        running = false
        thread = null
    }
}
