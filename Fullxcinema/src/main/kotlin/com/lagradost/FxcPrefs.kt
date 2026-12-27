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

object FxcPrefs {
    var ctx: Context? = null
    const val FILE = "fxc_plugin"
    const val KEY_RELAY_URL = "fxc_relay_url"
    const val KEY_PROXY_ADDR = "fxc_proxy_addr"
    const val KEY_USE_DOH = "fxc_use_doh"
    const val KEY_OPENSUB_API = "fxc_opensub_api"
    const val KEY_SUBDL_API = "fxc_subdl_api"
    const val KEY_WYZIE_API = "fxc_wyzie_api"
    const val KEY_TMDB_API = "fxc_tmdb_api"
    const val KEY_GROQ_API = "fxc_groq_api"

    fun init(context: Context) { ctx = context.applicationContext ?: context }
    fun getAppContext(): Context? = ctx ?: CommonActivity.activity?.let { it.applicationContext ?: it }
    fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getString(key: String, def: String = ""): String =
        getAppContext()?.let { runCatching { prefs(it).getString(key, def) }.getOrNull() }?.trim() ?: def

    fun useDoh(): Boolean =
        getAppContext()?.let { runCatching { prefs(it).getBoolean(KEY_USE_DOH, true) }.getOrNull() } ?: true

    fun getKey(prefKey: String, buildConfigFallback: String): String =
        getString(prefKey).ifBlank { buildConfigFallback.trim() }

    fun showSettings(c: Context) {
        val p = prefs(c)
        val pad = (16 * c.resources.displayMetrics.density).toInt()
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val fields = LinkedHashMap<String, EditText>()

        box.addView(TextView(c).apply {
            text = "Cài đặt FullXCinema:\n• Mặc định bật DoH vượt chặn DNS không cần VPN.\n• Nếu bị chặn SNI, nhập Cloudflare Worker Relay URL.\n• Để trống API key sẽ dùng BuildConfig/GitHub Secrets."
            textSize = 12.5f
            setPadding(0, 0, 0, pad / 2)
        })
        val dohSwitch = Switch(c).apply {
            text = "Bật DoH (Cloudflare / Google DNS)"
            isChecked = p.getBoolean(KEY_USE_DOH, true)
        }
        box.addView(dohSwitch)

        fun add(label: String, key: String, hintText: String, secret: Boolean = false) {
            box.addView(TextView(c).apply { text = label; textSize = 13f; setPadding(0, pad / 3, 0, 0) })
            val et = EditText(c).apply {
                hint = hintText
                setText(p.getString(key, ""))
                isSingleLine = true
                inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            fields[key] = et
            box.addView(et)
        }

        add("Relay / Worker URL (tùy chọn):", KEY_RELAY_URL, "https://lively-band-e16.nhinhthao6.workers.dev")
        add("HTTP / SOCKS5 Proxy (tùy chọn):", KEY_PROXY_ADDR, "VD: 127.0.0.1:1080 hoặc socks://127.0.0.1:1080")
        add("Groq API key:", KEY_GROQ_API, "Để trống = dùng GitHub Secret", true)
        add("OpenSubtitles API key:", KEY_OPENSUB_API, "Để trống = dùng GitHub Secret", true)
        add("SubDL API key:", KEY_SUBDL_API, "Để trống = dùng GitHub Secret", true)
        add("Wyzie API key:", KEY_WYZIE_API, "Để trống = dùng GitHub Secret", true)
        add("TMDB API key:", KEY_TMDB_API, "Để trống = dùng GitHub Secret", true)

        AlertDialog.Builder(c)
            .setTitle("Cài đặt FullXCinema")
            .setView(ScrollView(c).apply { addView(box) })
            .setPositiveButton("Lưu") { _, _ ->
                val ed = p.edit()
                ed.putBoolean(KEY_USE_DOH, dohSwitch.isChecked)
                fields.forEach { (k, v) -> ed.putString(k, v.text.toString().trim()) }
                ed.apply()
                AutoSub.resetKeyState()
                Toast.makeText(c, "Đã lưu cài đặt FullXCinema", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }
}
