package com.lagradost

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity

object JhpPrefs {
    private var ctx: Context? = null
    const val FILE = "jhp_plugin"
    const val KEY_RELAY_URL = "jhp_relay_url"
    const val KEY_PROXY_ADDR = "jhp_proxy_addr"
    const val KEY_USE_DOH = "jhp_use_doh"

    fun init(context: Context) {
        ctx = context.applicationContext ?: context
    }

    fun getAppContext(): Context? =
        ctx ?: CommonActivity.activity?.let { it.applicationContext ?: it }

    fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getString(key: String, def: String = ""): String =
        getAppContext()?.let { runCatching { prefs(it).getString(key, def) }.getOrNull() }?.trim() ?: def

    fun useDoh(): Boolean =
        getAppContext()?.let { runCatching { prefs(it).getBoolean(KEY_USE_DOH, true) }.getOrNull() } ?: true

    fun showSettings(c: Context) {
        val p = prefs(c)
        val pad = (16 * c.resources.displayMetrics.density).toInt()
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val fields = LinkedHashMap<String, EditText>()
        box.addView(TextView(c).apply {
            text = "Cài đặt JavHdPorn:\n• Mặc định bật DoH vượt chặn DNS không cần VPN.\n• Khi gặp Cloudflare 403, plugin tự chuyển sang WebView ẩn để lấy HTML & cookie.\n• Nếu bị chặn SNI/TLS, hãy nhập Relay URL hoặc Proxy."
            textSize = 12.5f
            setPadding(0, 0, 0, pad / 2)
        })

        val dohSwitch = Switch(c).apply {
            text = "Bật DoH (Cloudflare / Google DNS)"
            isChecked = p.getBoolean(KEY_USE_DOH, true)
        }
        box.addView(dohSwitch)

        fun add(label: String, key: String, hintText: String) {
            box.addView(TextView(c).apply {
                text = label
                textSize = 13f
                setPadding(0, pad / 3, 0, 0)
            })
            val et = EditText(c).apply {
                hint = hintText
                setText(p.getString(key, ""))
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            fields[key] = et
            box.addView(et)
        }

        add("Relay / Worker URL (tùy chọn):", KEY_RELAY_URL, "https://your-worker.workers.dev")
        add("HTTP / SOCKS5 Proxy (tùy chọn):", KEY_PROXY_ADDR, "VD: 127.0.0.1:1080 hoặc socks://127.0.0.1:1080")

        AlertDialog.Builder(c)
            .setTitle("JavHdPorn")
            .setView(ScrollView(c).apply { addView(box) })
            .setPositiveButton("Lưu") { _, _ ->
                p.edit().apply {
                    putBoolean(KEY_USE_DOH, dohSwitch.isChecked)
                    fields.forEach { (k, et) -> putString(k, et.text?.toString()?.trim().orEmpty()) }
                }.apply()
                Toast.makeText(c, "Đã lưu cài đặt JavHdPorn", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }
}
