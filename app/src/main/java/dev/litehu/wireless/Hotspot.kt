package dev.litehu.wireless

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.litehu.L
import dev.litehu.Prefs
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Provides the Wi-Fi network the phone joins. By default the app starts a local-only hotspot
 * (no internet sharing, no system settings needed) and keeps it up while the service runs, so
 * it is already available when the phone asks for it. A manually configured hotspot can be used instead.
 */
class Hotspot(private val ctx: Context, private val prefs: Prefs) {

    data class Info(val ssid: String, val pass: String, val bssid: String, val ip: String)

    private val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    @Volatile var info: Info? = null; private set
    @Volatile private var running = false
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile var lastError: String? = null; private set

    fun start() {
        if (running) return
        running = true
        if (prefs.autoHotspot) startLocalOnly() else useManual()
    }

    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        runCatching { reservation?.close() }
        reservation = null
        setInfo(null)
    }

    fun restart() { stop(); start() }

    /** Blocks until hotspot details are known, or the timeout passes. */
    fun waitReady(timeoutMs: Long): Info? {
        val end = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (info == null) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            return info
        }
    }

    private fun setInfo(i: Info?) {
        synchronized(lock) { info = i; lock.notifyAll() }
    }

    private fun useManual() {
        Thread({
            val ssid = prefs.manualSsid
            if (ssid.isBlank()) { lastError = "manual hotspot: SSID not set"; L.e(lastError!!); return@Thread }
            var ip = prefs.manualIp.trim()
            var tries = 0
            while (running && ip.isEmpty() && tries++ < 20) {
                ip = findApInterface()?.second ?: ""
                if (ip.isEmpty()) Thread.sleep(1000)
            }
            if (ip.isEmpty()) { lastError = "manual hotspot: no hotspot IP found (is the hotspot on?)"; L.e(lastError!!); return@Thread }
            setInfo(Info(ssid, prefs.manualPass, prefs.manualBssid, ip))
            L.i("hotspot (manual): $ssid on $ip")
        }, "hotspot").start()
    }

    @SuppressLint("MissingPermission")
    private fun startLocalOnly() {
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    if (!running) { r.close(); return }
                    reservation = r
                    var ssid = ""; var pass = ""; var bssid = ""
                    if (Build.VERSION.SDK_INT >= 30) {
                        val c = r.softApConfiguration
                        @Suppress("DEPRECATION")
                        ssid = c.ssid ?: ""
                        pass = c.passphrase ?: ""
                        bssid = c.bssid?.toString() ?: ""
                    } else {
                        @Suppress("DEPRECATION")
                        r.wifiConfiguration?.let { ssid = it.SSID ?: ""; pass = it.preSharedKey ?: "" }
                    }
                    ssid = ssid.removeSurrounding("\""); pass = pass.removeSurrounding("\"")
                    Thread({
                        var found: Pair<NetworkInterface, String>? = null
                        for (i in 0 until 30) { found = findApInterface(); if (found != null || !running) break; Thread.sleep(100) }
                        if (found == null) { lastError = "hotspot started but its IP was not found"; L.e(lastError!!); return@Thread }
                        if (bssid.isEmpty()) bssid = macOf(found.first) ?: prefs.manualBssid
                        lastError = null
                        setInfo(Info(ssid, pass, bssid, found.second))
                        L.i("hotspot: '$ssid' on ${found.first.name} ${found.second} bssid=${bssid.ifEmpty { "unknown" }}")
                    }, "hotspot-ip").start()
                }

                override fun onStopped() {
                    L.w("hotspot: stopped by system")
                    reservation = null
                    setInfo(null)
                    if (running) main.postDelayed({ if (running) startLocalOnly() }, 2000)
                }

                override fun onFailed(reason: Int) {
                    lastError = "hotspot failed (" + when (reason) {
                        ERROR_NO_CHANNEL -> "no channel"
                        ERROR_TETHERING_DISALLOWED -> "tethering disallowed"
                        ERROR_INCOMPATIBLE_MODE -> "incompatible mode - turn off the system hotspot"
                        else -> "code $reason"
                    } + ")"
                    L.e(lastError!!)
                    if (running) main.postDelayed({ if (running) startLocalOnly() }, 5000)
                }
            }, main)
        } catch (t: Throwable) {
            lastError = "cannot start hotspot: ${t.message}"
            L.e("hotspot: start failed (permissions?)", t)
            if (running) main.postDelayed({ if (running) startLocalOnly() }, 10000)
        }
    }

    /** Finds the access-point interface: a private IPv4 on a Wi-Fi-like interface that isn't our client connection. */
    private fun findApInterface(): Pair<NetworkInterface, String>? {
        val staIps = stationIps()
        val candidates = mutableListOf<Pair<NetworkInterface, String>>()
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull() ?: return null
        for (nif in ifaces) {
            if (!runCatching { nif.isUp && !nif.isLoopback }.getOrDefault(false)) continue
            val name = nif.name ?: continue
            if (!(name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") ||
                  name.startsWith("wlan") || name.startsWith("wifi"))) continue
            for (a in nif.inetAddresses) {
                if (a is Inet4Address && a.isSiteLocalAddress) {
                    val ip = a.hostAddress ?: continue
                    if (ip !in staIps) candidates += nif to ip
                }
            }
        }
        return candidates.minByOrNull { (n, _) ->
            when {
                n.name.startsWith("ap") || n.name.startsWith("swlan") || n.name.startsWith("softap") -> 0
                n.name == "wlan0" -> 2
                else -> 1
            }
        }
    }

    private fun stationIps(): Set<String> {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val out = HashSet<String>()
        runCatching {
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                cm.getLinkProperties(n)?.linkAddresses?.forEach { la -> la.address.hostAddress?.let(out::add) }
            }
        }
        return out
    }

    private fun macOf(n: NetworkInterface): String? = runCatching {
        n.hardwareAddress?.joinToString(":") { "%02x".format(it) }
    }.getOrNull()
}
