package com.lagradost.missav

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity

object MissavLogger {
    private const val TAG = "MissavLogger"
    private const val MAX_CHARS = 48_000 // Giới hạn bộ nhớ đệm, an toàn cho RAM 1GB
    private val lock = Any()
    private val buffer = StringBuilder()
    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun reset() {
        synchronized(lock) { buffer.setLength(0) }
    }

    fun logAndCopy(stage: String, message: String) {
        val entry = "=== [$stage] ===\n${message.take(3500)}\n" // Cắt ngắn message nếu quá dài
        Log.d(TAG, entry)
        
        val snapshot = synchronized(lock) {
            buffer.append(entry).append('\n')
            if (buffer.length > MAX_CHARS) {
                buffer.delete(0, buffer.length - MAX_CHARS)
            }
            buffer.toString()
        }
        
        // Lấy context an toàn, ưu tiên Activity đang chạy, fallback về App Context
        val ctx = CommonActivity.activity ?: appContext ?: CloudStreamApp.context ?: return
        
        runCatching {
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Missav Log - $stage", snapshot))
                }.onFailure { Log.e(TAG, "Clipboard error", it) }
            }
        }.onFailure { Log.e(TAG, "Could not post clipboard update", it) }
    }

    fun snapshot(): String = synchronized(lock) { buffer.toString() }
}
