package com.lagradost

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.SubtitleFile

object EmvPrefs {
    var ctx: Context? = null
    const val FILE = "emv_plugin"
    const val KEY_RELAY_URL = "emv_relay_url"
    const val KEY_PROXY_ADDR = "emv_proxy_addr"
    const val KEY_OPENSUB_API = "emv_opensub_api"
    const val KEY_SUBDL_API = "emv_subdl_api"
    const val KEY_WYZIE_API = "emv_wyzie_api"
    const val KEY_TMDB_API = "emv_tmdb_api"
    const val KEY_GROQ_API = "emv_groq_api"
    const val KEY_LANGS = "langs"

    fun init(context: Context) {
        ctx = context.applicationContext ?: context
    }

    fun getAppContext(): Context? =
        ctx ?: CommonActivity.activity?.let { it.applicationContext ?: it }

    fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getKey(prefKey: String, buildConfigFallback: String): String {
        val saved = getAppContext()?.let { runCatching { prefs(it).getString(prefKey, "") }.getOrNull() }?.trim().orEmpty()
        return saved.ifBlank { buildConfigFallback.trim() }
    }

    fun showSettings(c: Context) {
        val p = prefs(c)
        val pad = (16 * c.resources.displayMetrics.density).toInt()
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val fields = LinkedHashMap<String, EditText>()
        box.addView(TextView(c).apply {
            text = "Cấu hình EroticMV (eroticmv.com):\n" +
                "• Phụ đề song song: OpenSubtitles + SubDL + Wyzie + SubtitleCat (khớp chặt tên/năm/tập).\n" +
                "• Tự dịch ngoại ngữ (ko/ja/zh/en) sang Tiếng Việt qua Groq LLM (lỗi tự fallback GTX/MyMemory).\n" +
                "• Để trống ô API key sẽ dùng key mặc định từ BuildConfig/GitHub Secrets."
            textSize = 12.5f
            setPadding(0, 0, 0, pad / 2)
        })

        fun add(label: String, key: String, hintText: String, secret: Boolean = false, def: String = "") {
            box.addView(TextView(c).apply {
                text = label
                textSize = 13f
                setPadding(0, pad / 3, 0, 0)
            })
            val et = EditText(c).apply {
                hint = hintText
                setText(p.getString(key, def))
                isSingleLine = true
                inputType = if (secret) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
            }
            fields[key] = et
            box.addView(et)
        }

        add("Relay / Worker URL (tùy chọn):", KEY_RELAY_URL, "VD: https://my-relay.workers.dev/?url=")
        add("HTTP / SOCKS5 Proxy (tùy chọn):", KEY_PROXY_ADDR, "VD: 127.0.0.1:1080")
        add("Groq API key (dịch LLM & AutoSub AI):", KEY_GROQ_API, "Để trống = dùng GitHub Secret", secret = true)
        add("OpenSubtitles API key (tùy chọn):", KEY_OPENSUB_API, "Để trống = dùng GitHub Secret", secret = true)
        add("SubDL API key (tùy chọn):", KEY_SUBDL_API, "Để trống = dùng GitHub Secret", secret = true)
        add("Wyzie API key (tùy chọn):", KEY_WYZIE_API, "Để trống = dùng GitHub Secret", secret = true)
        add("TMDB API key (tùy chọn):", KEY_TMDB_API, "Để trống = dùng GitHub Secret", secret = true)
        add("Ngôn ngữ phụ đề ưu tiên:", KEY_LANGS, "vi,en", def = "vi,en")

        AlertDialog.Builder(c)
            .setTitle("Cài đặt EroticMV (Proxy & Phụ đề)")
            .setView(ScrollView(c).apply { addView(box) })
            .setPositiveButton("Lưu") { _, _ ->
                val ed = p.edit()
                fields.forEach { (k, v) -> ed.putString(k, v.text.toString().trim()) }
                ed.apply()
                AutoSub.resetKeyState()
                Toast.makeText(c, "Đã lưu cài đặt EroticMV", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }
}

object EmvSubs {
    suspend fun fetchExact(
        imdbId: String,
        title: String,
        year: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        tmdbId: String? = null,
        season: Int? = null,
        episode: Int? = null,
        isSeries: Boolean = false
    ): Int {
        return SubtitleFetcher.fetch(
            SubtitleFetcher.Query(
                imdbId = imdbId.takeIf { it.isNotBlank() },
                tmdbId = tmdbId?.takeIf { it.isNotBlank() },
                title = title,
                year = year,
                season = season,
                episode = episode,
                isSeries = isSeries
            ),
            subtitleCallback
        )
    }
}
