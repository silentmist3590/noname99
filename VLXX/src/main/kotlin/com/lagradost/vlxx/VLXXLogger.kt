package com.lagradost.vlxx

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity

object VLXXLogger {
    private const val TAG = "VLXXLogger"
    private const val MAX_CHARS = 48_000
    private val lock = Any()
    private val buffer = StringBuilder()
    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun reset() {
        synchronized(lock) { buffer.setLength(0) }
    }

    fun logAndCopy(title: String, message: String) {
        val entry = "=== [$title] ===\n${message.take(3500)}\n"
        Log.d(TAG, entry)
        val snapshot = synchronized(lock) {
            buffer.append(entry).append('\n')
            if (buffer.length > MAX_CHARS) buffer.delete(0, buffer.length - MAX_CHARS)
            buffer.toString()
        }
        val ctx = CommonActivity.activity ?: appContext ?: CloudStreamApp.context ?: return
        runCatching {
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("VLXX Log", snapshot))
                }.onFailure { Log.e(TAG, "Clipboard error", it) }
            }
        }.onFailure { Log.e(TAG, "Could not post clipboard update", it) }
    }

    fun snapshot(): String = synchronized(lock) { buffer.toString() }
}
