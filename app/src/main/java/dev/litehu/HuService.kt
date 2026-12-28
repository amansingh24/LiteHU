package dev.litehu

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import dev.litehu.aa.AaSession
import dev.litehu.aa.CertStore
import dev.litehu.aa.VideoSpec
import dev.litehu.ui.MainActivity
import dev.litehu.ui.ProjectionActivity
import dev.litehu.wireless.BtWireless
import dev.litehu.wireless.DirectWifi
import dev.litehu.wireless.Hotspot
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Always-on foreground service. Everything needed for a connection (hotspot, TCP listener,
 * Bluetooth service, TLS context) is prepared up front so a phone connects as fast as possible.
 */
class HuService : Service(), AaSession.Listener {

    companion object {
        const val PORT = 5288
        private const val CH_ID = "litehu"
        private const val NOTIF_ID = 1
        private const val TRIGGER_INTERVAL_MS = 15_000L

        @Volatile var projectionVisible = false
        @Volatile var instance: HuService? = null; private set
        /** UI callbacks (main thread): status changed, projection should close. */
        @Volatile var uiListener: (() -> Unit)? = null
        @Volatile var projectionListener: (() -> Unit)? = null

        fun start(ctx: Context) {
            val i = Intent(ctx, HuService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    lateinit var prefs: Prefs; private set
    lateinit var hotspot: Hotspot; private set
    lateinit var bt: BtWireless; private set
    lateinit var direct: DirectWifi; private set
    @Volatile var session: AaSession? = null; private set
    @Volatile var identity: CertStore.Identity? = null; private set
    @Volatile var status: String = "Starting"; private set

    private val main = Handler(Looper.getMainLooper())
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    private var mediaSession: MediaSession? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val triggerLoop = object : Runnable {
        override fun run() {
            if (!running) return
            if (session == null) connectNow()
            main.postDelayed(this, TRIGGER_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        startInForeground()
        running = true

        reloadIdentity()
        hotspot = Hotspot(this, prefs)
        bt = BtWireless(this, prefs, hotspot, PORT) { session != null }

        direct = DirectWifi(this, prefs, { session != null }, { notifyUi() }, { onIncoming(it) })

        startWireless()
        startTcpServer()
        main.postDelayed(triggerLoop, 500)
        setStatus("Waiting for phone")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        instance = null
        main.removeCallbacksAndMessages(null)
        session?.close("service stopped")
        runCatching { serverSocket?.close() }
        direct.stop()
        bt.stop()
        hotspot.stop()
        releaseMediaSession()
        super.onDestroy()
    }

    fun reloadIdentity() {
        val id = CertStore.load(this)
        identity = id
        if (id == null) L.e("No head unit certificate - import one in the app")
        else {
            L.i("certificate: ${id.source}, subject ${id.cert.subjectX500Principal.name}")
            // Build the TLS context now rather than during the first connection.
            Thread { runCatching { dev.litehu.aa.AaSsl.contextFor(id) } }.start()
        }
        notifyUi()
    }

    /** Direct mode leaves Bluetooth and the hotspot alone: it uses whatever Wi-Fi link is already up. */
    private fun startWireless() {
        if (prefs.directWifi) {
            direct.start()
        } else {
            hotspot.start()
            bt.start()
        }
    }

    /** Re-applies Wi-Fi settings after they change in the UI. */
    fun restartWireless() {
        direct.stop()
        hotspot.stop()
        if (prefs.directWifi) bt.stop()
        startWireless()
        connectNow()
    }

    /** Prompts paired phones over Bluetooth. Direct mode searches by itself, so there's nothing to do. */
    fun connectNow() {
        if (!prefs.directWifi) bt.triggerPhones()
    }

    // ---------------------------------------------------------------------------------------

    private fun startTcpServer() {
        Thread({
            while (running) {
                try {
                    val ss = ServerSocket()
                    ss.reuseAddress = true
                    ss.receiveBufferSize = 512 * 1024
                    ss.bind(InetSocketAddress(PORT))
                    serverSocket = ss
                    L.i("tcp: listening on $PORT")
                    while (running) {
                        val sock = ss.accept()
                        onIncoming(sock)
                    }
                } catch (t: Throwable) {
                    if (!running) break
                    L.w("tcp: server error, retrying", t)
                    Thread.sleep(2000)
                }
            }
        }, "tcp-server").start()
    }

    @Synchronized
    private fun onIncoming(sock: java.net.Socket) {
        L.i("tcp: connection from ${sock.inetAddress.hostAddress}")
        val id = identity
        if (id == null) {
            L.e("tcp: rejecting - no certificate")
            runCatching { sock.close() }
            setStatus("Phone connected, but no certificate is installed")
            return
        }
        session?.close("replaced by new connection")
        val spec = VideoSpec.compute(this, prefs)
        L.i("video: ${spec.width}x${spec.height} margins ${spec.marginW}x${spec.marginH} dpi ${spec.dpi} ${if (spec.fps60) 60 else 30}fps for screen ${spec.screenW}x${spec.screenH}")
        val s = AaSession(this, sock, id, prefs, spec, this)
        s.setNightMode(isNight())
        session = s
        setStatus("Connecting...")
        acquireWifiLock()
        Thread({ s.run() }, "aa-rx").start()
    }

    // ---- AaSession.Listener (called on network threads) ----

    override fun onProjectionReady(session: AaSession) {
        main.post {
            setStatus("Connected: ${session.phoneName}")
            setupMediaSession()
            if (prefs.autoOpen) openProjection()
            main.removeCallbacks(reclaim)
            main.postDelayed(reclaim, 1200)
        }
    }

    override fun onNativeFocusRequested(session: AaSession) {
        main.post { projectionListener?.invoke() }
    }

    override fun onClosed(session: AaSession, reason: String) {
        main.post {
            if (this.session === session) {
                this.session = null
                main.removeCallbacks(reclaim)
                releaseWifiLock()
                releaseMediaSession()
                projectionListener?.invoke()
                setStatus("Disconnected ($reason). Waiting for phone")
                // Reconnect quickly if the phone is still around.
                main.postDelayed({ if (this.session == null) connectNow() }, 1500)
            }
        }
    }

    private val reclaim = object : Runnable {
        override fun run() {
            if (session != null && prefs.keepFront && !projectionVisible) openProjection()
            main.postDelayed(this, 1200)
        }
    }

    fun openProjection() {
        if (session == null) return
        val i = Intent(this, ProjectionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        try {
            startActivity(i)
        } catch (t: Throwable) {
            L.w("could not open projection screen automatically", t)
        }
    }

    // ---- night mode follows the head unit's day/night setting (often wired to headlights) ----

    private fun isNight() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        session?.setNightMode(isNight())
    }

    // ---- steering wheel / hardware media keys while another app is in front ----

    private fun setupMediaSession() {
        if (mediaSession != null) return
        mediaSession = MediaSession(this, "LiteHU").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val ev = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    val code = Keys.toAa(ev.keyCode)
                    if (code == 0) return false
                    session?.key(code, ev.action == KeyEvent.ACTION_DOWN)
                    return true
                }
            })
            setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, 0, 1f).build())
            isActive = true
        }
    }

    private fun releaseMediaSession() {
        mediaSession?.let { it.isActive = false; it.release() }
        mediaSession = null
    }

    // ---- keep Wi-Fi in its lowest-latency mode during a session ----

    private fun acquireWifiLock() {
        if (wifiLock != null) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = runCatching { wm.createWifiLock(mode, "LiteHU").apply { setReferenceCounted(false); acquire() } }.getOrNull()
    }

    private fun releaseWifiLock() {
        runCatching { wifiLock?.release() }
        wifiLock = null
    }

    // ---- status / notification ----

    private fun setStatus(s: String) {
        status = s
        L.i("status: $s")
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(s))
        notifyUi()
    }

    private fun notifyUi() {
        main.post { uiListener?.invoke() }
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CH_ID, "Connection", NotificationManager.IMPORTANCE_LOW))
        }
        val n = buildNotification("Starting")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun buildNotification(text: String): Notification {
        val target = if (session != null) ProjectionActivity::class.java else MainActivity::class.java
        val pi = PendingIntent.getActivity(this, 0, Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH_ID) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("LiteHU")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }
}
