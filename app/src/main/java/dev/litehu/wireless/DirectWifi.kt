package dev.litehu.wireless

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.litehu.L
import dev.litehu.Prefs
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Connects to the phone's own "head unit server" (Android Auto developer option) over Wi-Fi, with no
 * Bluetooth handshake, so a built-in Android Auto app on the head unit can't take the connection.
 * Works with the phone on this unit's hotspot, or this unit on the phone's hotspot.
 *
 * The first connection that succeeds is handed over as the session: the phone's server takes a single
 * client, so opening a test connection and closing it again could use it up.
 */
class DirectWifi(
    private val ctx: Context,
    private val prefs: Prefs,
    private val isSessionActive: () -> Boolean,
    private val onStatus: () -> Unit,
    private val onConnected: (Socket) -> Unit,
) {
    companion object {
        const val PHONE_PORT = 5277
        private const val WORKERS = 24
        private const val CONNECT_TIMEOUT_MS = 600
        private const val PAUSE_MS = 4000L
    }

    @Volatile private var worker: Thread? = null
    @Volatile var status: String = "off"; private set
    private var lastIp = ""

    fun start() {
        if (worker != null) return
        L.i("direct: looking for the phone's head unit server on port $PHONE_PORT")
        val t = Thread({ loop() }, "direct-wifi")
        worker = t // before start(): the loop stops as soon as it isn't the current worker
        t.start()
    }

    fun stop() {
        worker?.interrupt()
        worker = null
        status = "off"
    }

    private fun active() = worker === Thread.currentThread()

    private fun loop() {
        try {
            while (active()) {
                if (!isSessionActive()) {
                    val targets = targets()
                    setStatus(if (targets.isEmpty()) "no Wi-Fi: turn on this unit's hotspot, or join the phone's"
                        else "looking for the phone (${networks()}); start the head unit server on it")
                    val sock = if (targets.isEmpty()) null else connectFirst(targets)
                    if (sock != null) {
                        if (!active()) { runCatching { sock.close() }; return }
                        lastIp = sock.inetAddress.hostAddress ?: ""
                        setStatus("phone found at $lastIp")
                        onConnected(sock)
                    }
                }
                Thread.sleep(PAUSE_MS)
            }
        } catch (_: InterruptedException) {
        }
    }

    private fun setStatus(s: String) {
        if (s == status || !active()) return
        status = s
        L.i("direct: $s")
        onStatus()
    }

    /** Tries every address, a few at a time; returns the first that connects and drops the rest. */
    private fun connectFirst(ips: List<String>): Socket? {
        val next = AtomicInteger(0)
        val found = AtomicReference<Socket?>(null)
        val n = minOf(WORKERS, ips.size)
        val done = CountDownLatch(n)
        repeat(n) {
            Thread({
                try {
                    while (found.get() == null) {
                        val ip = ips.getOrNull(next.getAndIncrement()) ?: break
                        val s = Socket()
                        try {
                            s.receiveBufferSize = 512 * 1024
                            s.connect(InetSocketAddress(ip, PHONE_PORT), CONNECT_TIMEOUT_MS)
                            if (!found.compareAndSet(null, s)) s.close()
                        } catch (_: Exception) {
                            runCatching { s.close() }
                        }
                    }
                } finally {
                    done.countDown()
                }
            }, "direct-scan").start()
        }
        try {
            done.await()
        } catch (e: InterruptedException) {
            // Stopped mid-scan: claim the slot so no late connection is left open.
            found.getAndSet(Socket())?.let { s -> runCatching { s.close() } }
            throw e
        }
        return found.get()
    }

    /** Likeliest first: the address typed in, the last one that worked, the hotspot owner, then our hotspot's clients. */
    private fun targets(): List<String> {
        val typed = prefs.phoneIp.trim()
        if (typed.isNotEmpty()) return listOf(typed)
        val (gateways, _) = station()
        val out = LinkedHashSet<String>()
        val own = apAddresses()
        if (lastIp.isNotEmpty() && (lastIp in gateways || own.any { prefix(it) == prefix(lastIp) })) out += lastIp
        out += gateways
        for (ip in own) for (h in 1..254) "${prefix(ip)}.$h".let { if (it != ip) out += it }
        return out.toList()
    }

    private fun networks(): String {
        if (prefs.phoneIp.isNotBlank()) return prefs.phoneIp.trim()
        return (station().first.map { "Wi-Fi owner $it" } + apAddresses().map { "hotspot ${prefix(it)}.x" }).joinToString(", ")
    }

    private fun prefix(ip: String) = ip.substringBeforeLast('.')

    /** Networks this unit has joined as a Wi-Fi client: (gateway addresses, our own addresses). */
    private fun station(): Pair<Set<String>, Set<String>> {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val gw = LinkedHashSet<String>()
        val own = HashSet<String>()
        runCatching {
            @Suppress("DEPRECATION")
            for (n in cm.allNetworks) {
                if (cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) continue
                val lp = cm.getLinkProperties(n) ?: continue
                lp.linkAddresses.forEach { a -> a.address.hostAddress?.let(own::add) }
                lp.routes.forEach { r ->
                    val g = r.gateway
                    if (r.isDefaultRoute && g is Inet4Address && !g.isAnyLocalAddress) g.hostAddress?.let(gw::add)
                }
            }
        }
        return gw to own
    }

    /** Our own addresses on Wi-Fi networks this unit hosts. */
    private fun apAddresses(): List<String> {
        val joined = station().second
        val names = listOf("ap", "swlan", "softap", "wlan", "wifi", "br")
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { nif -> nif.isUp && !nif.isLoopback && names.any { nif.name.startsWith(it) } }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
                .filter { it !in joined }
        }.getOrDefault(emptyList())
    }
}
