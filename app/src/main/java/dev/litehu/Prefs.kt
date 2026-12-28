package dev.litehu

import android.content.Context
import android.content.SharedPreferences

class Prefs(context: Context) {
    private val p: SharedPreferences =
        context.applicationContext.getSharedPreferences("litehu", Context.MODE_PRIVATE)

    /** 0 = auto, 1 = 800x480, 2 = 1280x720, 3 = 1920x1080 (Android Auto resolution enum values). */
    var resolution: Int
        get() = p.getInt("resolution", 0)
        set(v) = p.edit().putInt("resolution", v).apply()

    var fps60: Boolean
        get() = p.getBoolean("fps60", false)
        set(v) = p.edit().putBoolean("fps60", v).apply()

    /** 0 = auto. */
    var dpi: Int
        get() = p.getInt("dpi", 0)
        set(v) = p.edit().putInt("dpi", v).apply()

    var rightHandDrive: Boolean
        get() = p.getBoolean("rhd", true)
        set(v) = p.edit().putBoolean("rhd", v).apply()

    /** true = app starts its own local-only hotspot; false = use a hotspot configured manually below. */
    var autoHotspot: Boolean
        get() = p.getBoolean("autoHotspot", true)
        set(v) = p.edit().putBoolean("autoHotspot", v).apply()

    /** true = connect to the phone's head unit server over Wi-Fi and leave Bluetooth alone. */
    var directWifi: Boolean
        get() = p.getBoolean("directWifi", false)
        set(v) = p.edit().putBoolean("directWifi", v).apply()

    /** Optional fixed phone IP for [directWifi]; blank = search. */
    var phoneIp: String
        get() = p.getString("phoneIp", "") ?: ""
        set(v) = p.edit().putString("phoneIp", v).apply()

    var manualSsid: String
        get() = p.getString("ssid", "") ?: ""
        set(v) = p.edit().putString("ssid", v).apply()

    var manualPass: String
        get() = p.getString("pass", "") ?: ""
        set(v) = p.edit().putString("pass", v).apply()

    var manualBssid: String
        get() = p.getString("bssid", "") ?: ""
        set(v) = p.edit().putString("bssid", v).apply()

    /** Optional fixed IP of this head unit on the hotspot; blank = detect. */
    var manualIp: String
        get() = p.getString("ip", "") ?: ""
        set(v) = p.edit().putString("ip", v).apply()

    /** Optional head unit Bluetooth MAC to advertise to the phone (for call audio routing). Blank = off. */
    var btAddress: String
        get() = p.getString("btAddress", "") ?: ""
        set(v) = p.edit().putString("btAddress", v).apply()

    var lastPhone: String
        get() = p.getString("lastPhone", "") ?: ""
        set(v) = p.edit().putString("lastPhone", v).apply()

    var keepFront: Boolean
        get() = p.getBoolean("keepFront", true)
        set(v) = p.edit().putBoolean("keepFront", v).apply()

    var autoOpen: Boolean
        get() = p.getBoolean("autoOpen", true)
        set(v) = p.edit().putBoolean("autoOpen", v).apply()

    var micEnabled: Boolean
        get() = p.getBoolean("mic", true)
        set(v) = p.edit().putBoolean("mic", v).apply()
}
