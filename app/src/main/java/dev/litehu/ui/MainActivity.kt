package dev.litehu.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import dev.litehu.BuildConfig
import dev.litehu.HuService
import dev.litehu.L
import dev.litehu.Prefs
import dev.litehu.aa.CertStore

/** Setup and status screen. Built in code (no layout inflation, no support libraries). */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var manualBox: LinearLayout

    private lateinit var resSpinner: Spinner
    private lateinit var fps60: CheckBox
    private lateinit var dpi: EditText
    private lateinit var rhd: CheckBox
    private lateinit var mic: CheckBox
    private lateinit var autoOpen: CheckBox
    private lateinit var keepFront: CheckBox
    private lateinit var autoHotspot: CheckBox
    private lateinit var directWifi: CheckBox
    private lateinit var phoneIp: EditText
    private lateinit var directBox: LinearLayout
    private lateinit var btWifiBox: LinearLayout
    private lateinit var ssid: EditText
    private lateinit var pass: EditText
    private lateinit var bssid: EditText
    private lateinit var ip: EditText
    private lateinit var btAddr: EditText

    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val ui = buildUi()
        setContentView(ui)
        ui.isFocusableInTouchMode = true
        ui.requestFocus()
        requestPermissionsIfNeeded()
        HuService.start(this)
    }

    override fun onResume() {
        super.onResume()
        HuService.uiListener = { refresh() }
        L.listener = { refreshLog() }
        refresh(); refreshLog()
        // If a phone is already projecting, go straight to it.
        if (HuService.instance?.session != null && prefs.autoOpen) HuService.instance?.openProjection()
    }

    override fun onPause() {
        super.onPause()
        HuService.uiListener = null
        L.listener = null
    }

    // ------------------------------------------------------------------------------------

    private fun buildUi(): View {
        val pad = (12 * dp).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        col.addView(text("LiteHU ${BuildConfig.VERSION_NAME}", 22f, bold = true))
        status = text("", 15f).also { col.addView(it) }

        col.addView(buttonRow(
            "Open Android Auto" to { HuService.instance?.openProjection() ?: toast("Not connected") },
            "Connect now" to { HuService.instance?.connectNow()
                toast(if (prefs.directWifi) "Searching: start the head unit server on the phone" else "Prompting paired phones") },
            "Import certificate" to { pickCertificate() },
        ))
        col.addView(buttonRow(
            "Grant permissions" to { requestPermissionsIfNeeded(force = true) },
            "Allow auto-open" to { openOverlaySettings() },
            "Bluetooth settings" to { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
        ))
        col.addView(buttonRow(
            "Force stop an app" to { pickAppToStop() },
            "Manage apps" to { openAppList() },
            "Hotspot settings" to { openHotspotSettings() },
        ))

        col.addView(header("Video"))
        resSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Auto (recommended)", "800x480", "1280x720", "1920x1080"))
            setSelection(prefs.resolution.coerceIn(0, 3))
        }
        col.addView(labeled("Resolution", resSpinner))
        fps60 = check("60 fps (smoother, more CPU; 30 fps is recommended for low-end units)", prefs.fps60).also { col.addView(it) }
        dpi = edit(if (prefs.dpi == 0) "" else prefs.dpi.toString(), "auto", numeric = true)
        col.addView(labeled("DPI (UI size)", dpi))

        col.addView(header("Car"))
        rhd = check("Right-hand drive", prefs.rightHandDrive).also { col.addView(it) }
        mic = check("Use head unit microphone (Assistant, calls)", prefs.micEnabled).also { col.addView(it) }
        autoOpen = check("Open Android Auto automatically when a phone connects", prefs.autoOpen).also { col.addView(it) }
        keepFront = check("Keep LiteHU in front (win the screen back if the built-in Android Auto opens over it)", prefs.keepFront).also { col.addView(it) }
        btAddr = edit(prefs.btAddress, "optional, e.g. 00:11:22:33:44:55")
        col.addView(labeled("Head unit Bluetooth MAC", btAddr))

        col.addView(header("Wi-Fi"))
        directWifi = check("Direct Wi-Fi (no Bluetooth: use this if a built-in Android Auto app keeps taking over)", prefs.directWifi).also { col.addView(it) }
        directBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        directBox.addView(text("1. Put the phone and this unit on the same Wi-Fi: join this unit's hotspot, or join the phone's hotspot from here.\n" +
            "2. On the phone, open Android Auto settings, then the three-dot menu > Start head unit server.", 13f))
        phoneIp = edit(prefs.phoneIp, "optional, detected"); directBox.addView(labeled("Phone IP", phoneIp))
        col.addView(directBox)
        btWifiBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(btWifiBox)
        val showWifi = { on: Boolean ->
            directBox.visibility = if (on) View.VISIBLE else View.GONE
            btWifiBox.visibility = if (on) View.GONE else View.VISIBLE
        }
        directWifi.setOnCheckedChangeListener { _, c -> showWifi(c) }
        showWifi(prefs.directWifi)
        autoHotspot = check("Create hotspot automatically (recommended)", prefs.autoHotspot).also { btWifiBox.addView(it) }
        manualBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ssid = edit(prefs.manualSsid, "hotspot name"); manualBox.addView(labeled("SSID", ssid))
        pass = edit(prefs.manualPass, "hotspot password"); manualBox.addView(labeled("Password", pass))
        bssid = edit(prefs.manualBssid, "optional"); manualBox.addView(labeled("BSSID", bssid))
        ip = edit(prefs.manualIp, "optional, detected"); manualBox.addView(labeled("Head unit IP", ip))
        btWifiBox.addView(manualBox)
        autoHotspot.setOnCheckedChangeListener { _, c -> manualBox.visibility = if (c) View.GONE else View.VISIBLE }
        manualBox.visibility = if (prefs.autoHotspot) View.GONE else View.VISIBLE

        col.addView(buttonRow("Save settings" to { save() }))

        col.addView(header("Log"))
        col.addView(buttonRow("Copy log" to { copyLog() }, "Share log" to { shareLog() }))
        log = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 11f; setTextIsSelectable(true)
            setTextColor(0xFFB0BEC5.toInt())
        }
        col.addView(HorizontalScrollView(this).apply { addView(log) })

        return ScrollView(this).apply { addView(col) }
    }

    private fun refresh() {
        val svc = HuService.instance
        val sb = StringBuilder()
        if (svc == null) {
            sb.append("Service starting...")
        } else {
            sb.append(svc.status).append('\n')
            val id = svc.identity
            sb.append(if (id != null) "Certificate: ${id.source}" else "Certificate: MISSING - tap Import certificate").append('\n')
            if (prefs.directWifi) {
                status.text = sb.append("Direct Wi-Fi: ").append(svc.direct.status)
                return
            }
            sb.append("Bluetooth: ").append(svc.bt.lastError ?: if (svc.bt.available) "ready" else "unavailable").append('\n')
            val h = svc.hotspot.info
            sb.append("Wi-Fi: ").append(
                when {
                    h != null -> "'${h.ssid}' at ${h.ip}"
                    svc.hotspot.lastError != null -> svc.hotspot.lastError
                    else -> "starting hotspot..."
                }
            )
        }
        status.text = sb
    }

    private fun refreshLog() {
        log.text = L.dump().lines().takeLast(200).joinToString("\n")
    }

    private fun save() {
        prefs.resolution = resSpinner.selectedItemPosition
        prefs.fps60 = fps60.isChecked
        prefs.dpi = dpi.text.toString().toIntOrNull() ?: 0
        prefs.rightHandDrive = rhd.isChecked
        prefs.micEnabled = mic.isChecked
        prefs.autoOpen = autoOpen.isChecked
        prefs.keepFront = keepFront.isChecked
        prefs.btAddress = btAddr.text.toString().trim()
        val wifiChanged = prefs.directWifi != directWifi.isChecked || prefs.phoneIp != phoneIp.text.toString().trim() ||
                prefs.autoHotspot != autoHotspot.isChecked ||
                prefs.manualSsid != ssid.text.toString() || prefs.manualPass != pass.text.toString() ||
                prefs.manualBssid != bssid.text.toString() || prefs.manualIp != ip.text.toString()
        prefs.directWifi = directWifi.isChecked
        prefs.phoneIp = phoneIp.text.toString().trim()
        prefs.autoHotspot = autoHotspot.isChecked
        prefs.manualSsid = ssid.text.toString().trim()
        prefs.manualPass = pass.text.toString()
        prefs.manualBssid = bssid.text.toString().trim()
        prefs.manualIp = ip.text.toString().trim()
        if (wifiChanged) HuService.instance?.restartWireless()
        toast("Saved. Video settings apply on the next connection.")
    }

    // ---- certificate import ----

    private fun pickCertificate() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        runCatching { startActivityForResult(i, REQ_CERT) }.onFailure { toast("No file picker available") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CERT || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris += c.getItemAt(i).uri }
        data.data?.let { if (it !in uris) uris += it }
        val results = uris.map { u ->
            runCatching {
                val text = contentResolver.openInputStream(u)!!.use { it.readBytes().toString(Charsets.UTF_8) }
                CertStore.import(this, text)
            }.getOrElse { "read failed: ${it.message}" }
        }
        L.i("certificate import: ${results.joinToString("; ")}")
        toast(results.joinToString("\n"))
        HuService.instance?.reloadIdentity()
        refresh()
    }

    // ---- permissions ----

    private fun requestPermissionsIfNeeded(force: Boolean = false) {
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) wanted += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= 33) {
            wanted += Manifest.permission.NEARBY_WIFI_DEVICES
            wanted += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS)
        else if (force) toast("All permissions granted")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val denied = permissions.filterIndexed { i, _ -> grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED }
        if (denied.isNotEmpty()) L.w("permissions denied: ${denied.joinToString { it.substringAfterLast('.') }}")
        // Restart the radios now that they may be allowed.
        HuService.instance?.let { it.restartWireless(); it.bt.start() }
    }

    private fun openOverlaySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }.onFailure { toast("This head unit has no 'display over other apps' setting") }
    }

    // ---- log ----

    private fun copyLog() {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("LiteHU log", L.dump()))
        toast("Log copied")
    }

    private fun shareLog() {
        runCatching {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, L.dump()), "Share log"))
        }.onFailure { toast("No app to share with; use Copy log") }
    }

    // ---- tiny view helpers ----

    private fun text(s: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(0xFFECEFF1.toInt())
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
    }

    private fun header(s: String) = text(s, 17f, bold = true).apply {
        setTextColor(0xFF4FC3F7.toInt()); setPadding(0, (16 * dp).toInt(), 0, (4 * dp).toInt())
    }

    private fun check(s: String, value: Boolean) = CheckBox(this).apply {
        text = s; isChecked = value; setTextColor(0xFFECEFF1.toInt())
    }

    private fun edit(value: String, hint: String, numeric: Boolean = false) = EditText(this).apply {
        setText(value); this.hint = hint; isSingleLine = true
        setTextColor(0xFFECEFF1.toInt()); setHintTextColor(0xFF78909C.toInt())
        if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
    }

    private fun labeled(label: String, v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(text(label, 15f), LinearLayout.LayoutParams((180 * dp).toInt(), WRAP_CONTENT))
        addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    // ---- system pages that some head units hide from their own settings ----

    /** Lists the installed apps; tapping one opens its App info page, which has the Force stop button. */
    private fun pickAppToStop() {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launcher, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .filter { it.second != packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
        if (apps.isEmpty()) { openAppList(); return }
        AlertDialog.Builder(this)
            .setTitle("Pick an app, then tap Force stop")
            .setItems(apps.map { "${it.first}  (${it.second})" }.toTypedArray()) { _, i ->
                openFirst("app info", Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", apps[i].second, null)))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openAppList() = openFirst("app list",
        Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS),
        Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS),
        Intent(Settings.ACTION_APPLICATION_SETTINGS))

    private fun openHotspotSettings() = openFirst("hotspot settings",
        Intent("android.settings.TETHER_SETTINGS"),
        Intent().setClassName("com.android.settings", "com.android.settings.Settings\$TetherSettingsActivity"),
        Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
        Intent(Settings.ACTION_WIRELESS_SETTINGS))

    /** Opens the first of these pages that this head unit has. */
    private fun openFirst(what: String, vararg intents: Intent) {
        for (i in intents) {
            try {
                startActivity(i)
                return
            } catch (e: Exception) { // not there, or not open to other apps
                L.w("$what: ${i.action ?: i.component?.className} unavailable (${e.javaClass.simpleName})")
            }
        }
        toast("This head unit has no $what page that apps can open")
    }

    private fun buttonRow(vararg items: Pair<String, () -> Unit>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        for ((label, action) in items) {
            addView(Button(this@MainActivity).apply { text = label; isAllCaps = false; setOnClickListener { action() } },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_CERT = 10
        private const val REQ_PERMS = 11
    }
}
