package dev.litehu.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import dev.litehu.L
import dev.litehu.Prefs
import dev.litehu.proto.ProtoMsg
import dev.litehu.proto.proto
import java.io.DataInputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Wireless Android Auto bootstrap over Bluetooth:
 *  1. The app advertises the AA Wireless RFCOMM service.
 *  2. To prompt a paired phone, it briefly connects to the phone's headset (HSP AG) profile.
 *  3. The phone connects to the AA Wireless service; the app sends its IP/port and the hotspot
 *     credentials; the phone joins the hotspot and opens the TCP connection on [port].
 */
@SuppressLint("MissingPermission")
class BtWireless(
    ctx: Context,
    private val prefs: Prefs,
    private val hotspot: Hotspot,
    private val port: Int,
    private val isSessionActive: () -> Boolean,
) {
    companion object {
        val AA_WIRELESS_UUID: UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")
        val HSP_AG_UUID: UUID = UUID.fromString("00001112-0000-1000-8000-00805f9b34fb")

        const val WIFI_START_REQUEST = 1
        const val WIFI_INFO_REQUEST = 2
        const val WIFI_INFO_RESPONSE = 3
        const val WIFI_CONNECT_STATUS = 6
        const val WIFI_START_RESPONSE = 7
    }

    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    @Volatile private var running = false
    @Volatile private var server: BluetoothServerSocket? = null
    @Volatile private var triggering = false
    @Volatile private var lastHandshakeAt = 0L
    @Volatile var lastError: String? = null; private set

    val available: Boolean get() = adapter != null

    fun start() {
        if (running) return
        running = true
        if (adapter == null) {
            lastError = "no Bluetooth adapter available to apps (head unit may use a separate Bluetooth module)"
            L.e(lastError!!)
            return
        }
        Thread({ serverLoop() }, "bt-aa-server").start()
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
    }

    private fun serverLoop() {
        val a = adapter ?: return
        while (running) {
            try {
                if (!a.isEnabled) {
                    lastError = "Bluetooth is off"
                    Thread.sleep(3000); continue
                }
                val s = a.listenUsingInsecureRfcommWithServiceRecord("Android Auto Wireless", AA_WIRELESS_UUID)
                server = s
                lastError = null
                L.i("bt: listening for Android Auto wireless")
                while (running) {
                    val sock = s.accept()
                    Thread({ handle(sock) }, "bt-aa-client").start()
                }
            } catch (t: Throwable) {
                if (!running) break
                lastError = "Bluetooth listen failed: ${t.message}"
                L.w("bt: server error, retrying", t)
                runCatching { server?.close() }
                try { Thread.sleep(3000) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun handle(sock: BluetoothSocket) {
        val dev = sock.remoteDevice
        L.i("bt: phone ${dev.name ?: dev.address} connected")
        prefs.lastPhone = dev.address
        lastHandshakeAt = System.currentTimeMillis()
        try {
            val info = hotspot.waitReady(10_000)
            if (info == null) {
                L.e("bt: hotspot not ready, cannot hand over Wi-Fi details (${hotspot.lastError ?: "unknown"})")
                return
            }
            val out = sock.outputStream
            val inp = DataInputStream(sock.inputStream)
            send(out, WIFI_START_REQUEST, proto { string(1, info.ip); int32(2, port) })
            val hdr = ByteArray(4)
            while (running) {
                inp.readFully(hdr)
                val len = ((hdr[0].toInt() and 0xFF) shl 8) or (hdr[1].toInt() and 0xFF)
                val id = ((hdr[2].toInt() and 0xFF) shl 8) or (hdr[3].toInt() and 0xFF)
                val body = ByteArray(len)
                inp.readFully(body)
                when (id) {
                    WIFI_INFO_REQUEST -> {
                        send(out, WIFI_INFO_RESPONSE, proto {
                            string(1, info.ssid)
                            string(2, info.pass)
                            string(3, info.bssid)
                            int32(4, if (info.pass.isEmpty()) 1 else 8) // OPEN / WPA2_PERSONAL
                            int32(5, 1) // DYNAMIC
                        })
                        L.i("bt: sent Wi-Fi details for '${info.ssid}'")
                    }
                    WIFI_START_RESPONSE -> L.i("bt: phone answered the start request ${ProtoMsg.parse(body)} (field 3 is its status, 0 = OK)")
                    WIFI_CONNECT_STATUS -> {
                        val status = ProtoMsg.parse(body).int(1)
                        L.i("bt: phone Wi-Fi connect status $status")
                    }
                    else -> L.i("bt: message $id (${len}b)")
                }
            }
        } catch (t: Throwable) {
            L.i("bt: handshake link closed (${t.message})")
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun send(out: OutputStream, id: Int, body: ByteArray) {
        val b = ByteArray(4 + body.size)
        b[0] = (body.size shr 8).toByte(); b[1] = body.size.toByte()
        b[2] = (id shr 8).toByte(); b[3] = id.toByte()
        System.arraycopy(body, 0, b, 4, body.size)
        out.write(b)
        out.flush()
    }

    /**
     * Nudges paired phones to start wireless Android Auto by briefly opening their headset
     * profile. The last phone that connected is tried first for a faster reconnect.
     */
    fun triggerPhones() {
        val a = adapter ?: return
        if (triggering || !a.isEnabled || isSessionActive()) return
        if (System.currentTimeMillis() - lastHandshakeAt < 20_000) return // phone is already joining
        triggering = true
        Thread({
            try {
                val bonded = runCatching { a.bondedDevices.toList() }.getOrDefault(emptyList())
                val phones = bonded.filter {
                    val c = it.bluetoothClass?.majorDeviceClass
                    c == null || c == BluetoothClass.Device.Major.PHONE || c == BluetoothClass.Device.Major.UNCATEGORIZED
                }.sortedBy { if (it.address == prefs.lastPhone) 0 else 1 }
                for (d in phones) {
                    if (isSessionActive() || !running) break
                    try {
                        a.cancelDiscovery()
                        val s = d.createInsecureRfcommSocketToServiceRecord(HSP_AG_UUID)
                        s.connect()
                        L.i("bt: prompted ${d.name ?: d.address}")
                        Thread.sleep(300)
                        s.close()
                    } catch (t: Throwable) {
                        L.i("bt: ${d.name ?: d.address} not reachable (${t.message})")
                    }
                }
            } finally {
                triggering = false
            }
        }, "bt-trigger").start()
    }
}
