package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object JhpLog {
    private const val MAX_LINES = 200
    private val lock = Any()
    private val lines = mutableListOf<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun reset() = synchronized(lock) { lines.clear() }

    fun log(tag: String, msg: String) = logAndCopy(tag, msg)

    fun error(tag: String, msg: String, t: Throwable? = null) {
        logAndCopy(tag, "ERROR: $msg${t?.let { "\n" + it.stackTraceToString().take(1200) } ?: ""}")
    }

    fun logAndCopy(tag: String, msg: String) {
        Log.d("Jhp-Log", "[$tag] $msg")
        val snapshot: String
        synchronized(lock) {
            lines.add("${fmt.format(Date())} [$tag] ${msg.take(1500)}")
            while (lines.size > MAX_LINES) lines.removeAt(0)
            snapshot = "=== JavHdPorn Log ===\n" + lines.joinToString("\n")
        }
        val ctx = CommonActivity.activity ?: appContext ?: return
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = (CommonActivity.activity ?: ctx)
                    .getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("jhp_logs", snapshot))
            }
        }
    }
}
