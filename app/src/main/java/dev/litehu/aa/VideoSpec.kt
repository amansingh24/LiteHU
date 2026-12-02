package dev.litehu.aa

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import dev.litehu.Prefs
import kotlin.math.roundToInt

/**
 * Video stream geometry. The phone renders at a fixed codec resolution; margins tell it to keep
 * the UI inside a region matching the screen's aspect ratio, and that region is scaled to fill
 * the screen (the margins are cropped off-screen), so nothing is letterboxed or stretched.
 */
class VideoSpec(
    val resEnum: Int,
    val width: Int,
    val height: Int,
    val marginW: Int,
    val marginH: Int,
    val dpi: Int,
    val fps60: Boolean,
    val screenW: Int,
    val screenH: Int,
) {
    val contentW get() = width - marginW
    val contentH get() = height - marginH
    /** Screen pixels per video pixel. */
    val scale: Float get() = screenW.toFloat() / contentW

    companion object {
        fun compute(ctx: Context, prefs: Prefs): VideoSpec {
            val (sw0, sh0) = screenSize(ctx)
            val sw = maxOf(sw0, sh0)
            val sh = minOf(sw0, sh0)

            val res = when (prefs.resolution) {
                1, 2, 3 -> prefs.resolution
                // Auto: smallest stream that covers the screen, capped at 720p to keep decoding cheap.
                else -> if (sw <= 800 && sh <= 480) 1 else 2
            }
            val (w, h) = when (res) { 1 -> 800 to 480; 3 -> 1920 to 1080; else -> 1280 to 720 }

            val screenAspect = sw.toFloat() / sh
            val videoAspect = w.toFloat() / h
            var mw = 0
            var mh = 0
            if (screenAspect < videoAspect) {
                mw = w - (h * screenAspect).roundToInt()
            } else if (screenAspect > videoAspect) {
                mh = h - (w / screenAspect).roundToInt()
            }
            // Keep margins even so they split cleanly on both sides.
            mw -= mw % 2; mh -= mh % 2

            val dpi = if (prefs.dpi in 80..400) prefs.dpi else when (res) { 1 -> 140; 3 -> 240; else -> 160 }
            return VideoSpec(res, w, h, mw, mh, dpi, prefs.fps60, sw, sh)
        }

        private fun screenSize(ctx: Context): Pair<Int, Int> {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            return if (Build.VERSION.SDK_INT >= 30) {
                val b = wm.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val m = DisplayMetrics()
                @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
                m.widthPixels to m.heightPixels
            }
        }
    }
}
