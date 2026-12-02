package dev.litehu

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** In-memory ring buffer log, shown in the app so problems can be reported without ADB. */
object L {
    private const val MAX = 600
    private val lines = ArrayDeque<String>(MAX)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val main = Handler(Looper.getMainLooper())
    @Volatile var listener: (() -> Unit)? = null

    fun i(msg: String) = add("I", msg)
    fun w(msg: String, t: Throwable? = null) = add("W", if (t != null) "$msg: ${t.javaClass.simpleName}: ${t.message}" else msg)
    fun e(msg: String, t: Throwable? = null) = add("E", if (t != null) "$msg: ${t.javaClass.simpleName}: ${t.message}" else msg)

    private fun add(level: String, msg: String) {
        android.util.Log.println(if (level == "E") android.util.Log.ERROR else android.util.Log.INFO, "LiteHU", msg)
        val line = "${synchronized(fmt) { fmt.format(Date()) }} $level $msg"
        synchronized(lines) {
            if (lines.size >= MAX) lines.removeFirst()
            lines.addLast(line)
        }
        listener?.let { l -> main.post { l() } }
    }

    fun dump(): String = synchronized(lines) { lines.joinToString("\n") }
}
