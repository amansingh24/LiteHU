package dev.litehu.aa

import java.net.Socket
import java.nio.ByteBuffer
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * TLS for the Android Auto link. The head unit is the TLS client; handshake records are
 * carried inside control-channel frames, then every frame payload is a TLS record.
 */
class AaSsl(identity: CertStore.Identity) {

    private val engine: SSLEngine
    private val netOut: ByteBuffer
    private var appIn: ByteBuffer

    init {
        val ctx = contextFor(identity)
        engine = ctx.createSSLEngine().apply {
            useClientMode = true
            val wanted = supportedProtocols.filter { it == "TLSv1.2" }
            if (wanted.isNotEmpty()) enabledProtocols = wanted.toTypedArray()
        }
        netOut = ByteBuffer.allocate(engine.session.packetBufferSize + 64)
        appIn = ByteBuffer.allocate(engine.session.applicationBufferSize + 64)
    }

    /**
     * Runs the TLS handshake. [send] transmits handshake bytes to the phone,
     * [receive] blocks for the next handshake bytes from the phone.
     */
    fun handshake(send: (ByteArray) -> Unit, receive: () -> ByteArray) {
        engine.beginHandshake()
        val pendingOut = java.io.ByteArrayOutputStream()
        var inBuf: ByteBuffer = ByteBuffer.allocate(0)
        val empty = ByteBuffer.allocate(0)

        fun flush() {
            if (pendingOut.size() > 0) {
                send(pendingOut.toByteArray())
                pendingOut.reset()
            }
        }

        var guard = 0
        while (true) {
            if (++guard > 200) throw IllegalStateException("TLS handshake did not converge")
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_WRAP -> {
                    netOut.clear()
                    val r = engine.wrap(empty, netOut)
                    check(r.status == SSLEngineResult.Status.OK) { "wrap: ${r.status}" }
                    netOut.flip()
                    pendingOut.write(netOut.array(), 0, netOut.limit())
                }
                HandshakeStatus.NEED_TASK -> {
                    while (true) (engine.delegatedTask ?: break).run()
                }
                HandshakeStatus.NEED_UNWRAP, HandshakeStatus.NEED_UNWRAP_AGAIN -> {
                    flush()
                    if (!inBuf.hasRemaining() && engine.handshakeStatus == HandshakeStatus.NEED_UNWRAP) {
                        inBuf = ByteBuffer.wrap(receive())
                    }
                    appIn.clear()
                    val r = engine.unwrap(inBuf, appIn)
                    when (r.status) {
                        SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                            val more = receive()
                            val merged = ByteBuffer.allocate(inBuf.remaining() + more.size)
                            merged.put(inBuf).put(more).flip()
                            inBuf = merged
                        }
                        SSLEngineResult.Status.CLOSED -> throw IllegalStateException("TLS closed during handshake")
                        else -> {}
                    }
                }
                HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> {
                    flush()
                    return
                }
                else -> { flush(); return }
            }
        }
    }

    val protocol: String get() = engine.session.protocol
    val cipher: String get() = engine.session.cipherSuite

    /** Encrypts [len] bytes; returns ciphertext (one or more TLS records). Caller serialises calls. */
    fun encrypt(src: ByteArray, off: Int, len: Int): ByteArray {
        val input = ByteBuffer.wrap(src, off, len)
        var out = ByteArray(0)
        while (input.hasRemaining()) {
            netOut.clear()
            val r = engine.wrap(input, netOut)
            check(r.status == SSLEngineResult.Status.OK) { "encrypt: ${r.status}" }
            netOut.flip()
            val n = netOut.limit()
            val merged = out.copyOf(out.size + n)
            System.arraycopy(netOut.array(), 0, merged, out.size, n)
            out = merged
        }
        return out
    }

    /** Decrypts one frame payload (one or more complete TLS records). Called from the reader thread only. */
    fun decrypt(src: ByteArray, off: Int, len: Int): ByteArray {
        val input = ByteBuffer.wrap(src, off, len)
        appIn.clear()
        while (input.hasRemaining()) {
            val r = engine.unwrap(input, appIn)
            when (r.status) {
                SSLEngineResult.Status.OK -> if (r.bytesConsumed() == 0 && r.bytesProduced() == 0) break
                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    val bigger = ByteBuffer.allocate(appIn.capacity() * 2)
                    appIn.flip(); bigger.put(appIn); appIn = bigger
                }
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> throw IllegalStateException("partial TLS record in frame")
                SSLEngineResult.Status.CLOSED -> throw IllegalStateException("TLS closed")
                else -> {}
            }
        }
        appIn.flip()
        val out = ByteArray(appIn.remaining())
        appIn.get(out)
        return out
    }

    companion object {
        private const val ALIAS = "hu"
        @Volatile private var cached: Pair<CertStore.Identity, SSLContext>? = null

        /** SSLContext init is slow on weak CPUs, so it is built once and reused across connections. */
        fun contextFor(id: CertStore.Identity): SSLContext {
            cached?.let { if (it.first === id) return it.second }
            val km = object : X509ExtendedKeyManager() {
                override fun getClientAliases(k: String?, i: Array<out Principal>?) = arrayOf(ALIAS)
                override fun chooseClientAlias(k: Array<out String>?, i: Array<out Principal>?, s: Socket?) = ALIAS
                override fun chooseEngineClientAlias(k: Array<out String>?, i: Array<out Principal>?, e: SSLEngine?) = ALIAS
                override fun getServerAliases(k: String?, i: Array<out Principal>?): Array<String>? = null
                override fun chooseServerAlias(k: String?, i: Array<out Principal>?, s: Socket?): String? = null
                override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(id.cert)
                override fun getPrivateKey(alias: String?): PrivateKey = id.key
            }
            val tm = object : X509ExtendedTrustManager() {
                override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
                override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
                override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) {}
                override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) {}
                override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) {}
                override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(arrayOf(km), arrayOf(tm), null)
            cached = id to ctx
            return ctx
        }
    }
}
