package dev.litehu.aa

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import dev.litehu.L
import dev.litehu.Prefs
import dev.litehu.proto.ProtoMsg
import dev.litehu.proto.ProtoWriter
import dev.litehu.proto.proto
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One Android Auto connection (head unit side) over an already-connected socket.
 *
 * Threads: the caller's thread reads and dispatches frames; one "aa-tx" thread sends everything
 * that originates outside the reader (touch, keys, keyframe requests, pings) so the UI thread
 * never touches the network. All sends are serialised by [sendLock].
 */
class AaSession(
    private val ctx: Context,
    private val socket: Socket,
    private val identity: CertStore.Identity,
    private val prefs: Prefs,
    val spec: VideoSpec,
    private val listener: Listener,
) {
    interface Listener {
        fun onProjectionReady(session: AaSession)
        fun onNativeFocusRequested(session: AaSession)
        fun onClosed(session: AaSession, reason: String)
    }

    // ---- channel ids (each equals the service id advertised in service discovery) ----
    private companion object {
        const val CH_CONTROL = 0
        const val CH_SENSOR = 1
        const val CH_VIDEO = 2
        const val CH_INPUT = 3
        const val CH_AUDIO_MEDIA = 4
        const val CH_AUDIO_GUIDANCE = 5
        const val CH_AUDIO_SYSTEM = 6
        const val CH_MIC = 7
        const val CH_BLUETOOTH = 8

        const val FRAG_CONT = 0
        const val FRAG_FIRST = 1
        const val FRAG_LAST = 2
        const val FRAG_BULK = 3
        const val FLAG_CONTROL = 0x04
        const val FLAG_ENCRYPTED = 0x08

        // control channel
        const val MSG_VERSION_REQUEST = 1
        const val MSG_VERSION_RESPONSE = 2
        const val MSG_SSL = 3
        const val MSG_AUTH_COMPLETE = 4
        const val MSG_SD_REQUEST = 5
        const val MSG_SD_RESPONSE = 6
        const val MSG_CHANNEL_OPEN_REQUEST = 7
        const val MSG_CHANNEL_OPEN_RESPONSE = 8
        const val MSG_PING_REQUEST = 11
        const val MSG_PING_RESPONSE = 12
        const val MSG_NAV_FOCUS_REQUEST = 13
        const val MSG_NAV_FOCUS_NOTIFICATION = 14
        const val MSG_BYEBYE_REQUEST = 15
        const val MSG_BYEBYE_RESPONSE = 16
        const val MSG_VOICE_SESSION = 17
        const val MSG_AUDIO_FOCUS_REQUEST = 18
        const val MSG_AUDIO_FOCUS_NOTIFICATION = 19

        // media channels
        const val MEDIA_DATA = 0
        const val MEDIA_CODEC_CONFIG = 1
        const val MEDIA_SETUP = 0x8000
        const val MEDIA_START = 0x8001
        const val MEDIA_STOP = 0x8002
        const val MEDIA_CONFIG = 0x8003
        const val MEDIA_ACK = 0x8004
        const val MEDIA_MIC_REQUEST = 0x8005
        const val MEDIA_MIC_RESPONSE = 0x8006
        const val MEDIA_VIDEO_FOCUS_REQUEST = 0x8007
        const val MEDIA_VIDEO_FOCUS_NOTIFICATION = 0x8008

        // sensor channel
        const val SENSOR_REQUEST = 0x8001
        const val SENSOR_RESPONSE = 0x8002
        const val SENSOR_BATCH = 0x8003
        const val SENSOR_NIGHT_MODE = 10
        const val SENSOR_DRIVING_STATUS = 13

        // input channel
        const val INPUT_REPORT = 0x8001
        const val INPUT_KEY_BINDING_REQUEST = 0x8002
        const val INPUT_KEY_BINDING_RESPONSE = 0x8003

        const val PING_INTERVAL_MS = 4000L
        const val READ_TIMEOUT_MS = 15000

        val SUPPORTED_KEYS = intArrayOf(
            3, 4, 5, 6, 19, 20, 21, 22, 23, 79, 84, 85, 86, 87, 88, 126, 127, 231,
            65537, 65538, 65540,
        )
    }

    // ---- io ----
    private lateinit var input: DataInputStream
    private lateinit var output: BufferedOutputStream
    private lateinit var ssl: AaSsl
    private val sendLock = Any()
    private val hdr = ByteArray(8)
    private val rx = ByteArray(65536)
    private val closed = AtomicBoolean(false)
    private val txThread = HandlerThread("aa-tx", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val tx = Handler(txThread.looper)

    // ---- media ----
    val video = VideoDecoder(spec) { tx.post { sendVideoFocus(projected = true, unsolicited = true) } }
    private val audioMedia = AudioSink(ctx, "media", AudioAttributes.USAGE_MEDIA,
        AudioAttributes.CONTENT_TYPE_MUSIC, 48000, 2, AudioManager.AUDIOFOCUS_GAIN)
    private val audioGuidance = AudioSink(ctx, "guidance", AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
        AudioAttributes.CONTENT_TYPE_SPEECH, 16000, 1, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
    private val audioSystem = AudioSink(ctx, "system", AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
        AudioAttributes.CONTENT_TYPE_SONIFICATION, 16000, 1, 0)
    private val sessionIds = IntArray(16)
    private var mic: MicSource? = null
    private val micHeader = ByteArray(8)
    private val startedSensors = HashSet<Int>()
    @Volatile private var nightMode = false
    @Volatile var phoneName: String = "phone"; private set
    private val projectionAnnounced = AtomicBoolean(false)

    // ---- touch coalescing: only the newest MOVE is ever waiting to be sent ----
    private val pendingMove = AtomicReference<ByteArray?>(null)
    private val sendPendingMove = Runnable { pendingMove.getAndSet(null)?.let { send(CH_INPUT, INPUT_REPORT, it) } }

    private val pinger = object : Runnable {
        override fun run() {
            if (closed.get()) return
            send(CH_CONTROL, MSG_PING_REQUEST, proto { int64(1, SystemClock.elapsedRealtimeNanos() / 1000) })
            tx.postDelayed(this, PING_INTERVAL_MS)
        }
    }

    /** Runs the whole session on the calling thread; returns when the connection ends. */
    fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        var reason = "connection ended"
        try {
            socket.tcpNoDelay = true
            runCatching { socket.trafficClass = 0xB8 } // DSCP EF: low-latency
            runCatching { socket.receiveBufferSize = 512 * 1024 }
            input = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
            output = BufferedOutputStream(socket.getOutputStream(), 16384)
            socket.soTimeout = 10000

            val t0 = SystemClock.elapsedRealtime()
            versionExchange()
            ssl = AaSsl(identity)
            ssl.handshake(send = { sendPlain(CH_CONTROL, MSG_SSL, it) }, receive = { readPlain(MSG_SSL) })
            sendPlain(CH_CONTROL, MSG_AUTH_COMPLETE, proto { int32(1, 0) })
            L.i("aa: TLS ok (${ssl.protocol}) in ${SystemClock.elapsedRealtime() - t0} ms")

            socket.soTimeout = READ_TIMEOUT_MS
            tx.postDelayed(pinger, PING_INTERVAL_MS)
            readLoop()
        } catch (e: SocketTimeoutException) {
            reason = "phone stopped responding"
        } catch (e: EOFException) {
            reason = "phone disconnected"
        } catch (t: Throwable) {
            reason = "${t.javaClass.simpleName}: ${t.message}"
            if (!closed.get()) L.e("aa: session error", t)
        } finally {
            close(reason)
        }
    }

    fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        L.i("aa: closing ($reason)")
        runCatching { socket.close() }
        tx.removeCallbacksAndMessages(null)
        txThread.quitSafely()
        mic?.stop()
        video.release()
        audioMedia.release(); audioGuidance.release(); audioSystem.release()
        listener.onClosed(this, reason)
    }

    val isClosed get() = closed.get()

    // ======================================================================================
    // Framing
    // ======================================================================================

    private fun versionExchange() {
        // Protocol version 1.1, as used by existing open-source head units.
        sendPlain(CH_CONTROL, MSG_VERSION_REQUEST, byteArrayOf(0, 1, 0, 1))
        val r = readPlainFrame()
        val id = u16(r, 0)
        if (id != MSG_VERSION_RESPONSE || r.size < 8) throw IllegalStateException("bad version response id=$id")
        val major = u16(r, 2); val minor = u16(r, 4); val status = u16(r, 6)
        L.i("aa: phone protocol $major.$minor status=$status")
        if (status == 0xFFFF) throw IllegalStateException("phone rejected protocol version")
    }

    /** Reads one unencrypted, unfragmented frame and returns its payload (message id + body). */
    private fun readPlainFrame(): ByteArray {
        input.readFully(hdr, 0, 4)
        val flags = hdr[1].toInt() and 0xFF
        val len = u16(hdr, 2)
        if ((flags and 3) == FRAG_FIRST) input.readFully(hdr, 4, 4)
        val b = ByteArray(len)
        input.readFully(b)
        return b
    }

    private fun readPlain(expectId: Int): ByteArray {
        while (true) {
            val f = readPlainFrame()
            val id = u16(f, 0)
            if (id == expectId) return f.copyOfRange(2, f.size)
            L.w("aa: unexpected message $id during handshake")
        }
    }

    private fun sendPlain(ch: Int, msgId: Int, body: ByteArray) {
        synchronized(sendLock) {
            val n = body.size + 2
            output.write(ch); output.write(FRAG_BULK)
            output.write(n shr 8); output.write(n and 0xFF)
            output.write(msgId shr 8); output.write(msgId and 0xFF)
            output.write(body)
            output.flush()
        }
    }

    /** Encrypts and sends one message. Safe from any thread except the UI thread. */
    private fun send(ch: Int, msgId: Int, body: ByteArray, bodyOff: Int = 0, bodyLen: Int = body.size) {
        if (closed.get()) return
        try {
            synchronized(sendLock) {
                val plain = ByteArray(bodyLen + 2)
                plain[0] = (msgId shr 8).toByte(); plain[1] = msgId.toByte()
                System.arraycopy(body, bodyOff, plain, 2, bodyLen)
                val enc = ssl.encrypt(plain, 0, plain.size)
                var flags = FRAG_BULK or FLAG_ENCRYPTED
                if (ch != CH_CONTROL && msgId in 2..0x7FFF) flags = flags or FLAG_CONTROL
                output.write(ch); output.write(flags)
                output.write(enc.size shr 8); output.write(enc.size and 0xFF)
                output.write(enc)
                output.flush()
            }
        } catch (t: Throwable) {
            if (!closed.get()) { L.e("aa: send failed", t); tx.post { close("send failed") } }
        }
    }

    private fun readLoop() {
        val asm = arrayOfNulls<ByteArray>(256)
        val asmLen = IntArray(256)
        while (!closed.get()) {
            input.readFully(hdr, 0, 4)
            val ch = hdr[0].toInt() and 0xFF
            val flags = hdr[1].toInt() and 0xFF
            val len = u16(hdr, 2)
            val frag = flags and 3
            var total = 0
            if (frag == FRAG_FIRST) {
                input.readFully(hdr, 4, 4)
                total = ((hdr[4].toInt() and 0xFF) shl 24) or ((hdr[5].toInt() and 0xFF) shl 16) or
                        ((hdr[6].toInt() and 0xFF) shl 8) or (hdr[7].toInt() and 0xFF)
            }
            input.readFully(rx, 0, len)
            val plain = if (flags and FLAG_ENCRYPTED != 0) ssl.decrypt(rx, 0, len) else rx.copyOf(len)

            when (frag) {
                FRAG_BULK -> dispatch(ch, plain, plain.size)
                FRAG_FIRST -> {
                    val b = ByteArray(maxOf(total, plain.size))
                    System.arraycopy(plain, 0, b, 0, plain.size)
                    asm[ch] = b; asmLen[ch] = plain.size
                }
                FRAG_CONT, FRAG_LAST -> {
                    var b = asm[ch] ?: continue
                    val need = asmLen[ch] + plain.size
                    if (need > b.size) { b = b.copyOf(need + need / 2); asm[ch] = b }
                    System.arraycopy(plain, 0, b, asmLen[ch], plain.size)
                    asmLen[ch] = need
                    if (frag == FRAG_LAST) {
                        asm[ch] = null
                        dispatch(ch, b, need)
                    }
                }
            }
        }
    }

    // ======================================================================================
    // Dispatch
    // ======================================================================================

    private fun dispatch(ch: Int, b: ByteArray, len: Int) {
        if (len < 2) return
        val id = u16(b, 0)
        if (ch == CH_CONTROL) { onControl(id, b, len); return }
        if (id == MSG_CHANNEL_OPEN_REQUEST) {
            L.i("aa: open channel $ch")
            send(ch, MSG_CHANNEL_OPEN_RESPONSE, proto { int32(1, 0) })
            return
        }
        when (ch) {
            CH_VIDEO -> onVideo(id, b, len)
            CH_AUDIO_MEDIA -> onAudio(ch, audioMedia, id, b, len)
            CH_AUDIO_GUIDANCE -> onAudio(ch, audioGuidance, id, b, len)
            CH_AUDIO_SYSTEM -> onAudio(ch, audioSystem, id, b, len)
            CH_SENSOR -> onSensor(id, b, len)
            CH_INPUT -> if (id == INPUT_KEY_BINDING_REQUEST) send(CH_INPUT, INPUT_KEY_BINDING_RESPONSE, proto { int32(1, 0) })
            CH_MIC -> onMic(id, b, len)
            else -> L.i("aa: ch$ch msg 0x${id.toString(16)} ignored")
        }
    }

    private fun body(b: ByteArray, len: Int) = ProtoMsg.parse(b, 2, len - 2)

    private fun onControl(id: Int, b: ByteArray, len: Int) {
        when (id) {
            MSG_SD_REQUEST -> {
                val m = body(b, len)
                phoneName = m.string(5) ?: m.string(4) ?: "phone"
                L.i("aa: service discovery from $phoneName")
                send(CH_CONTROL, MSG_SD_RESPONSE, serviceDiscoveryResponse())
            }
            MSG_PING_REQUEST -> send(CH_CONTROL, MSG_PING_RESPONSE, proto { int64(1, body(b, len).long(1)) })
            MSG_PING_RESPONSE -> {}
            MSG_NAV_FOCUS_REQUEST -> send(CH_CONTROL, MSG_NAV_FOCUS_NOTIFICATION, proto { int32(1, 2) })
            MSG_AUDIO_FOCUS_REQUEST -> {
                val state = when (body(b, len).int(1)) {
                    1 -> 1 // GAIN -> STATE_GAIN
                    2, 3 -> 2 // transient -> STATE_GAIN_TRANSIENT
                    else -> 3 // RELEASE -> STATE_LOSS
                }
                send(CH_CONTROL, MSG_AUDIO_FOCUS_NOTIFICATION, proto { int32(1, state); bool(2, false) })
            }
            MSG_VOICE_SESSION -> {}
            MSG_BYEBYE_REQUEST -> {
                send(CH_CONTROL, MSG_BYEBYE_RESPONSE, ByteArray(0))
                tx.post { close("phone ended the session") }
            }
            MSG_BYEBYE_RESPONSE -> tx.post { close("session ended") }
            else -> L.i("aa: control msg $id ignored")
        }
    }

    private fun onVideo(id: Int, b: ByteArray, len: Int) {
        when (id) {
            MEDIA_DATA -> { video.feed(b, 10, len - 10); ack(CH_VIDEO) }
            MEDIA_CODEC_CONFIG -> { video.feed(b, 2, len - 2); ack(CH_VIDEO) }
            MEDIA_SETUP -> {
                send(CH_VIDEO, MEDIA_CONFIG, proto { int32(1, 2); uint32(2, 4); uint32(3, 0) })
                sendVideoFocus(projected = true, unsolicited = false)
                if (projectionAnnounced.compareAndSet(false, true)) listener.onProjectionReady(this)
            }
            MEDIA_START -> { sessionIds[CH_VIDEO] = body(b, len).int(1); L.i("aa: video start") }
            MEDIA_STOP -> L.i("aa: video stop")
            MEDIA_VIDEO_FOCUS_REQUEST -> {
                val mode = body(b, len).int(2, 1)
                if (mode == 1) sendVideoFocus(true, false)
                else { sendVideoFocus(false, false); listener.onNativeFocusRequested(this) }
            }
            else -> L.i("aa: video msg 0x${id.toString(16)} ignored")
        }
    }

    private fun onAudio(ch: Int, sink: AudioSink, id: Int, b: ByteArray, len: Int) {
        when (id) {
            MEDIA_DATA -> { sink.write(b, 10, len - 10); ack(ch) }
            MEDIA_CODEC_CONFIG -> ack(ch)
            MEDIA_SETUP -> send(ch, MEDIA_CONFIG, proto { int32(1, 2); uint32(2, 8); uint32(3, 0) })
            MEDIA_START -> { sessionIds[ch] = body(b, len).int(1); sink.start() }
            MEDIA_STOP -> sink.stop()
            else -> {}
        }
    }

    private fun ack(ch: Int) = send(ch, MEDIA_ACK, proto { int32(1, sessionIds[ch]); uint32(2, 1) })

    private fun onSensor(id: Int, b: ByteArray, len: Int) {
        if (id != SENSOR_REQUEST) return
        val type = body(b, len).int(1)
        send(CH_SENSOR, SENSOR_RESPONSE, proto { int32(1, 0) })
        synchronized(startedSensors) { startedSensors += type }
        sendSensor(type)
    }

    private fun sendSensor(type: Int) {
        when (type) {
            SENSOR_DRIVING_STATUS -> send(CH_SENSOR, SENSOR_BATCH, proto { message(13) { int32(1, 0) } })
            SENSOR_NIGHT_MODE -> send(CH_SENSOR, SENSOR_BATCH, proto { message(10) { bool(1, nightMode) } })
        }
    }

    private fun onMic(id: Int, b: ByteArray, len: Int) {
        when (id) {
            MEDIA_SETUP -> send(CH_MIC, MEDIA_CONFIG, proto { int32(1, 2); uint32(2, 8); uint32(3, 0) })
            MEDIA_MIC_REQUEST -> {
                val open = body(b, len).bool(1)
                if (open && prefs.micEnabled) {
                    if (mic == null) mic = MicSource { buf, n -> sendMic(buf, n) }
                    mic?.start()
                } else mic?.stop()
                send(CH_MIC, MEDIA_MIC_RESPONSE, proto { int32(1, 0); int32(2, 1) })
            }
            MEDIA_ACK -> {}
            else -> {}
        }
    }

    private fun sendMic(buf: ByteArray, n: Int) {
        val ts = SystemClock.elapsedRealtimeNanos() / 1000
        val body = ByteArray(8 + n)
        for (i in 0 until 8) body[i] = (ts shr (56 - 8 * i)).toByte()
        System.arraycopy(buf, 0, body, 8, n)
        send(CH_MIC, MEDIA_DATA, body)
    }

    private fun sendVideoFocus(projected: Boolean, unsolicited: Boolean) {
        send(CH_VIDEO, MEDIA_VIDEO_FOCUS_NOTIFICATION, proto { int32(1, if (projected) 1 else 2); bool(2, unsolicited) })
    }

    // ======================================================================================
    // Service discovery
    // ======================================================================================

    private fun serviceDiscoveryResponse(): ByteArray = proto {
        message(1) { // sensors
            int32(1, CH_SENSOR)
            message(2) {
                message(1) { int32(1, SENSOR_DRIVING_STATUS) }
                message(1) { int32(1, SENSOR_NIGHT_MODE) }
            }
        }
        message(1) { // video
            int32(1, CH_VIDEO)
            message(3) {
                int32(1, 3) // H.264 baseline
                bool(5, true)
                message(4) {
                    int32(1, spec.resEnum)
                    int32(2, if (spec.fps60) 1 else 2)
                    uint32(3, spec.marginW)
                    uint32(4, spec.marginH)
                    uint32(5, spec.dpi)
                }
            }
        }
        message(1) { // touch + keys
            int32(1, CH_INPUT)
            message(4) {
                packedInt32(1, SUPPORTED_KEYS)
                message(2) { int32(1, spec.width); int32(2, spec.height); int32(3, 1) }
            }
        }
        audioSink(CH_AUDIO_MEDIA, 3, 48000, 2)
        audioSink(CH_AUDIO_GUIDANCE, 1, 16000, 1)
        audioSink(CH_AUDIO_SYSTEM, 2, 16000, 1)
        if (prefs.micEnabled) message(1) {
            int32(1, CH_MIC)
            message(5) {
                int32(1, 1)
                message(2) { uint32(1, 16000); uint32(2, 16); uint32(3, 1) }
            }
        }
        val bt = prefs.btAddress.trim().uppercase()
        if (bt.matches(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}"))) message(1) {
            int32(1, CH_BLUETOOTH)
            message(6) { string(1, bt); packedInt32(2, intArrayOf(2, 4)) }
        }

        string(2, "LiteHU"); string(3, "Wireless"); string(4, "2026"); string(5, "litehu-1")
        int32(6, if (prefs.rightHandDrive) 1 else 0)
        string(7, "LiteHU"); string(8, "Wireless"); string(9, "1"); string(10, "1.0")
        bool(11, false)
        string(14, "LiteHU")
        message(17) {
            string(1, "LiteHU"); string(2, "Wireless"); string(3, "2026"); string(4, "litehu-1")
            string(5, "LiteHU"); string(6, "Wireless"); string(7, "1"); string(8, "1.0")
        }
    }

    private fun ProtoWriter.audioSink(id: Int, streamType: Int, rate: Int, channels: Int) = message(1) {
        int32(1, id)
        message(3) {
            int32(1, 1) // PCM
            int32(2, streamType)
            message(3) { uint32(1, rate); uint32(2, 16); uint32(3, channels) }
        }
    }

    // ======================================================================================
    // Input / state from the UI (called on the main thread; never blocks it)
    // ======================================================================================

    /**
     * [xs]/[ys] are already in video coordinates. MOVE events are coalesced so that a burst of
     * drags can never queue up behind the network: only the newest position is sent.
     */
    fun touch(action: Int, actionIndex: Int, count: Int, ids: IntArray, xs: IntArray, ys: IntArray) {
        if (closed.get()) return
        val report = proto {
            int64(1, SystemClock.elapsedRealtimeNanos() / 1000)
            message(3) {
                for (i in 0 until count) message(1) { uint32(1, xs[i]); uint32(2, ys[i]); uint32(3, ids[i]) }
                uint32(2, actionIndex)
                int32(3, action)
            }
        }
        if (action == 2) {
            if (pendingMove.getAndSet(report) == null) tx.post(sendPendingMove)
        } else {
            tx.post { send(CH_INPUT, INPUT_REPORT, report) }
        }
    }

    fun key(aaKeyCode: Int, down: Boolean) {
        if (closed.get()) return
        val report = proto {
            int64(1, SystemClock.elapsedRealtimeNanos() / 1000)
            message(4) { message(1) { uint32(1, aaKeyCode); bool(2, down); uint32(3, 0); bool(4, false) } }
        }
        tx.post { send(CH_INPUT, INPUT_REPORT, report) }
    }

    fun setNightMode(night: Boolean) {
        if (nightMode == night) return
        nightMode = night
        val started = synchronized(startedSensors) { SENSOR_NIGHT_MODE in startedSensors }
        if (started) tx.post { sendSensor(SENSOR_NIGHT_MODE) }
    }

    /** Tell the phone whether its video is on screen (e.g. user switched to another app). */
    fun setProjectionVisible(visible: Boolean) {
        tx.post { sendVideoFocus(projected = visible, unsolicited = true) }
    }

    private fun u16(b: ByteArray, off: Int) = ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
}
