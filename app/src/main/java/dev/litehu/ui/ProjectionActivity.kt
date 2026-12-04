package dev.litehu.ui

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import dev.litehu.HuService
import dev.litehu.Keys
import dev.litehu.aa.AaSession

/**
 * Full-screen projection. The decoder renders into a SurfaceView sized so the video's content
 * area exactly fills the screen (margins fall off-screen). Scaling is done by the display
 * compositor, which costs no CPU.
 */
class ProjectionActivity : Activity(), SurfaceHolder.Callback {

    private var session: AaSession? = null
    private lateinit var surface: SurfaceView
    private lateinit var root: Frame

    // touch mapping: video = screen / scale + margin offset
    private var scaleX = 1f
    private var scaleY = 1f
    private var offX = 0f
    private var offY = 0f
    private val ids = IntArray(10)
    private val xs = IntArray(10)
    private val ys = IntArray(10)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val s = HuService.instance?.session
        if (s == null || s.isClosed) { finish(); return }
        session = s

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        root = Frame(this)
        surface = SurfaceView(this)
        surface.holder.setFixedSize(s.spec.width, s.spec.height)
        surface.holder.addCallback(this)
        root.addView(surface, FrameLayout.LayoutParams(1, 1))
        setContentView(root)
        hideSystemBars()

        HuService.projectionListener = { finish() }
    }

    /** Lays the SurfaceView out against the real window size once it is known. */
    private inner class Frame(ctx: Context) : FrameLayout(ctx) {
        init { setBackgroundColor(0xFF000000.toInt()) }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val spec = session?.spec ?: return
            scaleX = w.toFloat() / spec.contentW
            scaleY = h.toFloat() / spec.contentH
            offX = spec.marginW / 2f
            offY = spec.marginH / 2f
            val lp = FrameLayout.LayoutParams(
                (spec.width * scaleX).toInt(), (spec.height * scaleY).toInt()
            ).apply {
                leftMargin = -(offX * scaleX).toInt()
                topMargin = -(offY * scaleY).toInt()
            }
            post { surface.layoutParams = lp }
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            val s = session ?: return false
            val spec = s.spec
            val n = minOf(ev.pointerCount, ids.size)
            for (i in 0 until n) {
                ids[i] = ev.getPointerId(i)
                xs[i] = (ev.getX(i) / scaleX + offX).toInt().coerceIn(0, spec.width - 1)
                ys[i] = (ev.getY(i) / scaleY + offY).toInt().coerceIn(0, spec.height - 1)
            }
            val action = when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> 0
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 1
                MotionEvent.ACTION_MOVE -> 2
                MotionEvent.ACTION_POINTER_DOWN -> 5
                MotionEvent.ACTION_POINTER_UP -> 6
                else -> return true
            }
            s.touch(action, ev.actionIndex, n, ids, xs, ys)
            return true
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        session?.video?.setSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        session?.video?.setSurface(null)
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        HuService.projectionVisible = true
        session?.setProjectionVisible(true)
    }

    override fun onPause() {
        super.onPause()
        HuService.projectionVisible = false
        session?.setProjectionVisible(false)
    }

    override fun onDestroy() {
        if (HuService.projectionListener != null) HuService.projectionListener = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = Keys.toAa(event.keyCode)
        val s = session
        if (code != 0 && s != null && event.repeatCount == 0 &&
            (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
            s.key(code, event.action == KeyEvent.ACTION_DOWN)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        }
    }
}
