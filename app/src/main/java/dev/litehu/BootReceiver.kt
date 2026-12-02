package dev.litehu

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts the service at boot so the hotspot and Bluetooth service are ready before the phone looks. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching { HuService.start(context) }.onFailure { L.e("boot start failed", it) }
    }
}
