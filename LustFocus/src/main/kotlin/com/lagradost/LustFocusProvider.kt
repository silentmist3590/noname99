package com.lagradost

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError
import android.os.Build
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

class LustFocusProvider : MainAPI() {
    override var mainUrl = "https://lustfocus.net"
    override var name = "LustFocus"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.NSFW)

    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
    private val blockedAds = listOf(
        "magsrv.com", "exoclick", "tsyndicate", "realsrv", "doubleclick",
        "juicyads", "popads", "ahrefs.com", "googletagmanager", "googlesyndication"
    )
    private val dohCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    override val mainPage = mainPageOf(
        "$mainUrl/movies/" to "Mới nhất",
        "$mainUrl/genre/classic-erotica-movies/" to "Classic",
        "$mainUrl/genre/erotic-thriller/" to "Thriller",
        "$mainUrl/genre/coming-of-age-movies/" to "Coming of Age",
        "$mainUrl/genre/asian-movies/" to "Asian",
        "$mainUrl/genre/vivamax-movies-2/" to "Vivamax",
        "$mainUrl/genre/indo-semi/" to "Indo",
        "$mainUrl/genre/nc-17-movies/" to "NC-17",
        "$mainUrl/genre/short-movies/" to "Short Films"
    )

    private val jsonDoh = object : Dns {
        private val rawClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        override fun lookup(hostname: String): List<InetAddress> {
            if (!LfPrefs.useDoh()) return Dns.SYSTEM.lookup(hostname)
            val now = System.currentTimeMillis()
            dohCache[hostname]?.let { (exp, ips) -> if (now < exp && ips.isNotEmpty()) return ips }
            for (ep in listOf(
                "https://cloudflare-dns.com/dns-query?name=$hostname&type=A",
                "https://dns.google/resolve?name=$hostname&type=A"
            )) {
                val ips = runCatching {
                    val req = Request.Builder().url(ep).header("Accept", "application/dns-json").build()
                    rawClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use emptyList()
                        val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("Answer")
                            ?: return@use emptyList()
                        (0 until arr.length()).mapNotNull { i ->
                            val o = arr.optJSONObject(i) ?: return@mapNotNull null
                            if (o.optInt("type") == 1) InetAddress.getByName(o.optString("data")) else null
                        }
                    }
                }.getOrDefault(emptyList())
                if (ips.isNotEmpty()) {
                    dohCache[hostname] = (now + 5 * 60_000L) to ips
                    return ips
                }
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    private fun buildClient(): OkHttpClient {
        val b = OkHttpClient.Builder()
            .dns(jsonDoh)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
        val proxySpec = LfPrefs.getString(LfPrefs.KEY_PROXY_ADDR)
        if (proxySpec.isNotBlank()) {
            val isSocks = proxySpec.startsWith("socks", true)
            val hostPort = proxySpec.substringAfter("://").trimEnd('/')
            val host = hostPort.substringBefore(":")
            val port = hostPort.substringAfter(":", "1080").toIntOrNull() ?: 1080
            if (host.isNotBlank()) {
                b.proxy(Proxy(if (isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP, InetSocketAddress(host, port)))
            }
        }
        return b.build()
    }

    private fun relayUrl(url: String): String {
        val relay = LfPrefs.getString(LfPrefs.KEY_RELAY_URL)
        if (relay.isBlank() || !url.startsWith("http", true)) return url
        val sep = if (relay.contains("?") || relay.endsWith("=")) "" else "?url="
        return "$relay$sep${URLEncoder.encode(url, "UTF-8")}"
    }

    private fun originOf(url: String): String {
        val p = url.indexOf("://")
        if (p < 0) return ""
        val slash = url.indexOf('/', p + 3)
        return if (slash < 0) url else url.substring(0, slash)
    }

    private suspend fun fetchHtml(url: String, referer: String = "$mainUrl/"): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url(relayUrl(url))
                    .header("User-Agent", ua)
                    .header("Referer", referer)
                    .header("Accept", "text/html,application/xhtml+xml,*/*")
                    .build()
                buildClient().newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        LfLog.error("HTTP", "${resp.code} -> $url")
                        return@use null
                    }
                    resp.body?.string()
                }
            }.onFailure { LfLog.error("HTTP", "Lỗi mạng $url: ${it.message}") }.getOrNull()
        }

    private suspend fun fetchDooPlayerEmbed(
        postId: String,
        nume: String,
        type: String,
        referer: String
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("action", "doo_player_ajax")
                .add("post", postId)
                .add("nume", nume)
                .add("type", type.ifBlank { "movie" })
                .build()
            val req = Request.Builder()
                .url(relayUrl("$mainUrl/wp-admin/admin-ajax.php"))
                .post(form)
                .header("User-Agent", ua)
                .header("Referer", referer)
                .header("X-Requested-With", "XMLHttpRequest")
                .build()
            buildClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string()?.removePrefix("\uFEFF")?.trim().orEmpty()
                if (!raw.startsWith("{")) return@use null
                val embedRaw = JSONObject(raw).optString("embed_url").trim()
                if (embedRaw.isBlank()) return@use null
                val resolved = if (embedRaw.startsWith("<")) {
                    Jsoup.parse(embedRaw).selectFirst("iframe")?.attr("src")?.trim().orEmpty()
                } else {
                    embedRaw
                }
                when {
                    resolved.startsWith("//") -> "https:$resolved"
                    resolved.startsWith("http", true) -> resolved
                    else -> null
                }
            }
        }.onFailure { LfLog.error("Ajax", "post=$postId nume=$nume: ${it.message}") }.getOrNull()
    }

    private fun extractImg(img: Element?): String? {
        if (img == null) return null
        val cands = listOf(
            img.attr("data-src"),
            img.attr("data-lazy-src"),
            img.attr("src")
        )
        for (c in cands) {
            val u = c.trim()
            if (u.isBlank() || u.startsWith("data:", true)) continue
            return if (u.startsWith("//")) "https:$u" else u
        }
        return null
    }

    private fun extractYear(text: String): Int? =
        Regex("""\b(19\d{2}|20\d{2})\b""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun cleanSubTitle(title: String): String =
        title
            .replace(Regex("""\((?:19|20)\d{2}\)"""), "")
            .replace(Regex("""\b(?:watch|full|movie|online|hd|1080p|720p|480p|web-?dl|bluray|unrated)\b""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun extractImdbId(doc: Document): String =
        doc.selectFirst("a[href*='imdb.com/title/tt']")?.attr("href")
            ?.let { Regex("""(tt\d{6,10})""").find(it)?.groupValues?.getOrNull(1) }
            .orEmpty()

    private fun pagedUrl(base: String, page: Int): String {
        val clean = base.trimEnd('/') + "/"
        return if (page <= 1) clean else "${clean}page/$page/"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = pagedUrl(request.data, page)
        val html = fetchHtml(url) ?: return newHomePageResponse(request.name, emptyList(), false)
        val doc = Jsoup.parse(html, mainUrl)
        val seen = HashSet<String>()
        val items = doc.select("article.item").mapNotNull { art ->
            val a = art.selectFirst(".data h3 a, .poster a") ?: return@mapNotNull null
            val href = a.absUrl("href").takeIf { it.startsWith("http", true) } ?: return@mapNotNull null
            if (!seen.add(href)) return@mapNotNull null
            val img = art.selectFirst(".poster img, img")
            val title = art.selectFirst(".data h3 a")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: img?.attr("alt")?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val year = extractYear(art.selectFirst(".data span")?.text().orEmpty()) ?: extractYear(title)
            newMovieSearchResponse(title, href, TvType.NSFW) {
                this.posterUrl = extractImg(img)
                this.year = year
            }
        }
        val hasNext = doc.selectFirst("a.arrow_pag[href*='/page/${page + 1}/']") != null ||
            doc.select(".pagination a[href]").any { it.attr("href").contains("/page/${page + 1}/") }
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val url = "$mainUrl/?s=${URLEncoder.encode(q, "UTF-8")}"
        val html = fetchHtml(url) ?: return emptyList()
        val doc = Jsoup.parse(html, mainUrl)
        val seen = HashSet<String>()
        return doc.select(".result-item article, .result-item").mapNotNull { el ->
            val a = el.selectFirst(".details .title a, .image a, a[href]") ?: return@mapNotNull null
            val href = a.absUrl("href").takeIf { it.startsWith("http", true) } ?: return@mapNotNull null
            if (!seen.add(href)) return@mapNotNull null
            val img = el.selectFirst(".image img, img")
            val title = el.selectFirst(".details .title a")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: img?.attr("alt")?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val year = extractYear(el.selectFirst(".meta .year")?.text().orEmpty()) ?: extractYear(title)
            newMovieSearchResponse(title, href, TvType.NSFW) {
                this.posterUrl = extractImg(img)
                this.year = year
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val html = fetchHtml(url) ?: return null
        val doc = Jsoup.parse(html, url)
        val title = doc.selectFirst("div.data h1, h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = extractImg(doc.selectFirst("div.poster img"))
        val year = extractYear(doc.selectFirst("span.date")?.text().orEmpty()) ?: extractYear(title)
        val plot = doc.select("div.wp-content p, div[itemprop=description] p")
            .joinToString("\n") { it.text().trim() }.trim().takeIf { it.isNotBlank() }
        val tags = doc.select("div.sgeneros a").map { it.text().trim() }.filter { it.isNotBlank() }
        val imdbId = extractImdbId(doc)
        val recs = doc.select("#single_relacionados article").mapNotNull { art ->
            val a = art.selectFirst("a[href]") ?: return@mapNotNull null
            val href = a.absUrl("href").takeIf { it.startsWith("http", true) } ?: return@mapNotNull null
            val img = art.selectFirst("img")
            val rTitle = img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newMovieSearchResponse(rTitle, href, TvType.NSFW) {
                this.posterUrl = extractImg(img)
            }
        }

        val payload = JSONObject().apply {
            put("url", url)
            put("title", title)
            put("year", year ?: 0)
            put("imdbId", imdbId)
        }.toString()

        return newMovieLoadResponse(title, url, TvType.NSFW, payload) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            this.recommendations = recs
        }
    }

    private suspend fun fetchShortHtml(url: String, referer: String = "$mainUrl/"): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val shortClient = buildClient().newBuilder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(6, TimeUnit.SECONDS)
                    .build()
                val req = Request.Builder()
                    .url(relayUrl(url))
                    .header("User-Agent", ua)
                    .header("Referer", referer)
                    .header("Accept", "text/html,application/xhtml+xml,*/*")
                    .build()
                shortClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body?.string()
                }
            }.getOrNull()
        }

    private fun decodeVoeJson(html: String): List<String> {
        val rx = Regex(
            """<script[^>]*type=["']application/json["'][^>]*>\s*\[\s*"([^"]{80,})"\s*]\s*</script>""",
            RegexOption.IGNORE_CASE
        )
        val raw = rx.find(html)?.groupValues?.get(1) ?: return emptyList()
        return runCatching {
            val rot13 = buildString(raw.length) {
                for (ch in raw) {
                    val c = when (ch) {
                        in 'A'..'Z' -> ('A'.code + (ch.code - 'A'.code + 13) % 26).toChar()
                        in 'a'..'z' -> ('a'.code + (ch.code - 'a'.code + 13) % 26).toChar()
                        else -> ch
                    }
                    append(c)
                }
            }
            var cleaned = rot13
            for (pat in listOf("@$", "^^", "~@", "%?", "*~", "!!", "#&")) {
                cleaned = cleaned.replace(pat, "_")
            }
            cleaned = cleaned.replace("_", "")
            val step1 = String(Base64.decode(cleaned, Base64.DEFAULT), Charsets.UTF_8)
            val step2 = buildString(step1.length) {
                for (ch in step1) append((ch.code - 3).toChar())
            }.reversed()
            val jsonStr = String(Base64.decode(step2, Base64.DEFAULT), Charsets.UTF_8)
            val obj = JSONObject(jsonStr)
            val out = ArrayList<String>()
            obj.optString("source").takeIf { it.startsWith("http", true) }?.let { out.add(it) }
            obj.optString("direct_access_url").takeIf { it.startsWith("http", true) }?.let { out.add(it) }
            out
        }.getOrDefault(emptyList())
    }

    private suspend fun tryUnpackEmbed(embedUrl: String, referer: String): List<String> {
        if (embedUrl.contains('#') ||
            embedUrl.contains("abyss", true) ||
            embedUrl.contains("player4me", true) ||
            embedUrl.contains("embed4me", true)
        ) {
            return emptyList()
        }
        var html = fetchShortHtml(embedUrl, referer) ?: return emptyList()

        // Hỗ trợ mirror VOE chuyển hướng bằng JS thay vì HTTP 302
        var voeLinks = decodeVoeJson(html)
        if (voeLinks.isEmpty()) {
            val jsRedir = Regex("""window\.location\.href\s*=\s*['"](https?://[^'"]+)['"]""")
                .find(html)?.groupValues?.get(1)
            if (jsRedir != null) {
                fetchShortHtml(jsRedir, embedUrl)?.let {
                    html = it
                    voeLinks = decodeVoeJson(it)
                }
            }
        }
        if (voeLinks.isNotEmpty()) return voeLinks

        val mediaRx = Regex(
            """https?://[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )
        val packedRx = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\).*?\)\)""",
            RegexOption.DOT_MATCHES_ALL
        )
        val junkHints = listOf(
            "thumb", "preview", "trailer", "sample", "blank.mp4", "intro.mp4", "poster",
            "test-videos.co.uk", "bigbuckbunny", "big_buck_bunny",
            "commondatastorage.googleapis.com", "sample-videos.com", "mov_bbb"
        )
        val found = LinkedHashSet<String>()

        fun scan(text: String) {
            val norm = text.replace("\\/", "/")
            for (m in mediaRx.findAll(norm)) {
                val u = m.value.trimEnd(';', ',', ')', ']')
                if (blockedAds.none { u.contains(it, true) } && junkHints.none { u.contains(it, true) }) {
                    found.add(u)
                }
            }
        }

        scan(html)
        for (p in packedRx.findAll(html)) {
            runCatching { JsUnpacker(p.value).unpack() }.getOrNull()?.let { scan(it) }
        }
        if (found.isEmpty()) {
            runCatching { getAndUnpack(html) }.getOrNull()?.let { scan(it) }
        }
        return found.toList()
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private suspend fun sniffEmbed(
        embedUrl: String,
        referer: String,
        timeoutMs: Long = 16_000L
    ): Pair<String, Map<String, String>>? {
        val act = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                val destroyed = AtomicBoolean(false)
                val wvRef = AtomicReference<WebView?>(null)
                val currentUrlRef = AtomicReference(embedUrl)
                val mediaRx = Regex(
                    """\.(?:m3u8|mp4|webm)(\?|$|#)|master\.txt|playlist\.txt|/playlist(?:[/?#]|$)|/manifest(?:[/?#]|$)|/hls/""",
                    RegexOption.IGNORE_CASE
                )
                val skipHints = listOf(
                    "vast", "pre-roll", "preroll", "/ads/", "thumb", "preview", "trailer", "blank.mp4",
                    "test-videos.co.uk", "bigbuckbunny", "big_buck_bunny", "sample-videos.com", "mov_bbb",
                    ".jpg", ".jpeg", ".png", ".webp", ".gif", ".svg", ".css", ".js", ".woff", ".ttf",
                    ".vtt", ".srt", ".ass", ".ts", ".m4s"
                )
                val main = Handler(Looper.getMainLooper())
                var tapTask: Runnable? = null

                fun finish(res: Pair<String, Map<String, String>>?) {
                    if (!done.compareAndSet(false, true)) return
                    destroyed.set(true)
                    main.post {
                        tapTask?.let { main.removeCallbacks(it) }
                        wvRef.get()?.let { wv ->
                            runCatching {
                                wv.clearFocus()
                                (wv.parent as? ViewGroup)?.removeView(wv)
                                wv.webViewClient = WebViewClient()
                                wv.stopLoading()
                                wv.removeJavascriptInterface("LfBridge")
                                wv.loadUrl("about:blank")
                                wv.destroy()
                            }
                        }
                    }
                    if (cont.isActive) cont.resume(res)
                }

                val sniffJs = """
                    (function(){
                        try{
                            var b = window.LfBridge;
                            if (!b) return;
                            if (!window.__lfHooked) {
                                window.__lfHooked = true;
                                var scan = function(txt, u) {
                                    if (!txt || typeof txt !== 'string' || txt.length > 1500000) return;
                                    var t = txt.replace(/^\uFEFF/, '').trim();
                                    if (t.indexOf('#EXTM3U') === 0 || (t.length < 250000 && t.indexOf('<MPD') !== -1)) {
                                        if (u && /^https?:/i.test(u)) b.onMedia(u);
                                    }
                                    var m = txt.match(/https?:\/\/[^\s"'<>\\]+(?:\.m3u8|\.mp4|master\.txt|playlist\.txt)[^\s"'<>\\]*/gi);
                                    if (m) { for (var i=0;i<m.length && i<8;i++) b.onMedia(m[i].replace(/\\\//g,'/')); }
                                };
                                if (window.fetch) {
                                    var of = window.fetch;
                                    window.fetch = function(input) {
                                        var u = '';
                                        try { u = (typeof input === 'string') ? input : (input && input.url) || ''; } catch(_e){}
                                        return of.apply(this, arguments).then(function(r){
                                            try {
                                                var ct = (r.headers && r.headers.get('content-type') || '').toLowerCase();
                                                if (ct.indexOf('mpegurl') !== -1 && u) b.onMedia(u);
                                                if (ct.indexOf('text') !== -1 || ct.indexOf('json') !== -1 || ct.indexOf('mpegurl') !== -1) {
                                                    r.clone().text().then(function(x){ scan(x, r.url || u); }).catch(function(){});
                                                }
                                            } catch(_e2){}
                                            return r;
                                        });
                                    };
                                }
                                if (window.XMLHttpRequest) {
                                    var oo = XMLHttpRequest.prototype.open;
                                    var os = XMLHttpRequest.prototype.send;
                                    XMLHttpRequest.prototype.open = function(m, u) { try { this.__lfU = String(u || ''); } catch(_e){} return oo.apply(this, arguments); };
                                    XMLHttpRequest.prototype.send = function() {
                                        var self = this;
                                        self.addEventListener('load', function(){
                                            try {
                                                var u = self.responseURL || self.__lfU || '';
                                                var ct = (self.getResponseHeader('content-type') || '').toLowerCase();
                                                if (ct.indexOf('mpegurl') !== -1 && u) b.onMedia(u);
                                                if ((!self.responseType || self.responseType === 'text') && self.responseText) scan(self.responseText, u);
                                            } catch(_e){}
                                        });
                                        return os.apply(this, arguments);
                                    };
                                }
                            }
                            document.querySelectorAll('video').forEach(function(v){
                                try{ v.muted=true; v.play(); }catch(_e){}
                                var src = v.currentSrc || v.src || '';
                                if (/^https?:/i.test(src)) b.onMedia(src);
                            });
                            ['.jw-icon-display','.vjs-big-play-button','.play','.play-btn','[aria-label*="play" i]','button']
                            .forEach(function(sel){
                                document.querySelectorAll(sel).forEach(function(el){ try{ el.click(); }catch(_e){} });
                            });
                        }catch(_err){}
                    })();
                """.trimIndent()

                val bridge = object {
                    @JavascriptInterface
                    fun onMedia(url: String?) {
                        val u = url?.trim().orEmpty()
                        if (
                            u.startsWith("http", true) &&
                            blockedAds.none { u.contains(it, true) } &&
                            skipHints.none { u.contains(it, true) }
                        ) {
                            val ref = currentUrlRef.get()
                            val hdrs = LinkedHashMap<String, String>()
                            hdrs["User-Agent"] = ua
                            hdrs["Referer"] = ref
                            finish(u to hdrs)
                        }
                    }
                }

                main.post {
                    runCatching {
                        val wv = WebView(act).apply {
                            alpha = 0f
                            visibility = View.VISIBLE
                            isFocusable = false
                            isFocusableInTouchMode = false
                            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                            isClickable = true
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.javaScriptCanOpenWindowsAutomatically = false
                            settings.setSupportMultipleWindows(false)
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            settings.userAgentString = ua
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            addJavascriptInterface(bridge, "LfBridge")
                            webChromeClient = object : WebChromeClient() {
                                override fun onCreateWindow(
                                    view: WebView?,
                                    isDialog: Boolean,
                                    isUserGesture: Boolean,
                                    resultMsg: Message?
                                ): Boolean = false
                            }
                            alpha = 0f
                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    if (!url.isNullOrBlank() && url.startsWith("http", true)) {
                                        currentUrlRef.set(url)
                                        LfLog.log("SniffPage", url)
                                        if (!destroyed.get()) view?.evaluateJavascript(sniffJs, null)
                                    }
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    if (request?.isForMainFrame == true) {
                                        val desc = if (Build.VERSION.SDK_INT >= 23) error?.description?.toString() else "err"
                                        LfLog.error("SniffErr", "$desc -> ${request.url}")
                                    }
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: WebResourceResponse?
                                ) {
                                    if (request?.isForMainFrame == true) {
                                        LfLog.error("SniffHttp", "${errorResponse?.statusCode} -> ${request.url}")
                                    }
                                }

                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?
                                ) {
                                    LfLog.error("SniffSSL", "${error?.primaryError} -> ${error?.url}")
                                    handler?.cancel()
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val u = request?.url?.toString().orEmpty()
                                    if (!u.startsWith("http", true)) return true
                                    return blockedAds.any { u.contains(it, true) }
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val u = request?.url?.toString().orEmpty()
                                    val rh = request?.requestHeaders.orEmpty()
                                    val accept = rh.entries.firstOrNull { it.key.equals("Accept", true) }
                                        ?.value?.lowercase(Locale.ROOT).orEmpty()
                                    val range = rh.entries.firstOrNull { it.key.equals("Range", true) }
                                        ?.value?.lowercase(Locale.ROOT).orEmpty()
                                    val isMedia = accept.contains("mpegurl") ||
                                        accept.contains("dash+xml") ||
                                        accept.contains("video/") ||
                                        range.startsWith("bytes=") ||
                                        mediaRx.containsMatchIn(u)
                                    if (
                                        u.startsWith("http", true) &&
                                        isMedia &&
                                        blockedAds.none { u.contains(it, true) } &&
                                        skipHints.none { u.contains(it, true) }
                                    ) {
                                        val ref = rh.entries.firstOrNull { it.key.equals("Referer", true) }
                                            ?.value?.takeIf { it.startsWith("http", true) }
                                            ?: currentUrlRef.get()
                                        val org = rh.entries.firstOrNull { it.key.equals("Origin", true) }
                                            ?.value?.takeIf { it.startsWith("http", true) }.orEmpty()
                                        val hdrs = LinkedHashMap<String, String>()
                                        hdrs["User-Agent"] = ua
                                        hdrs["Referer"] = ref
                                        if (org.isNotBlank()) hdrs["Origin"] = org
                                        finish(u to hdrs)
                                    }
                                    return null
                                }
                            }
                        }
                        wvRef.set(wv)
                        act.addContentView(wv, ViewGroup.LayoutParams(360, 240))
                        val safeSrc = embedUrl
                            .replace("&", "&amp;")
                            .replace("\"", "&quot;")
                            .replace("<", "&lt;")
                            .replace(">", "&gt;")
                        val wrapperHtml =
                            "<!doctype html><html><body style='margin:0;background:#000'>" +
                                "<iframe src=\"$safeSrc\" width=\"360\" height=\"240\" " +
                                "allow=\"autoplay; encrypted-media; fullscreen\" allowfullscreen " +
                                "style=\"border:0\"></iframe></body></html>"
                        wv.loadDataWithBaseURL(referer, wrapperHtml, "text/html", "UTF-8", null)

                        val task = object : Runnable {
                            override fun run() {
                                if (destroyed.get()) return
                                runCatching {
                                    wv.evaluateJavascript(sniffJs, null)
                                    val now = SystemClock.uptimeMillis()
                                    val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 180f, 120f, 0)
                                    val up = MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, 180f, 120f, 0)
                                    wv.dispatchTouchEvent(down)
                                    wv.dispatchTouchEvent(up)
                                    down.recycle()
                                    up.recycle()
                                }
                                main.postDelayed(this, 2_200L)
                            }
                        }
                        tapTask = task
                        main.postDelayed(task, 1_500L)
                    }.onFailure { finish(null) }
                }
                cont.invokeOnCancellation { finish(null) }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = coroutineScope {
        LfLog.reset()
        val meta = runCatching { JSONObject(data) }.getOrNull()
        val pageUrl = meta?.optString("url")?.takeIf { it.startsWith("http", true) } ?: data
        LfLog.log("Start", "loadLinks: $pageUrl")

        val html = fetchHtml(pageUrl) ?: return@coroutineScope false
        val doc = Jsoup.parse(html, pageUrl)
        val pageTitle = meta?.optString("title")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("div.data h1, h1")?.text()?.trim().orEmpty()
        val year = meta?.optInt("year", 0)?.takeIf { it > 1900 } ?: extractYear(pageTitle)
        val imdbId = meta?.optString("imdbId")?.takeIf { it.startsWith("tt") } ?: extractImdbId(doc)

        // 1. Phụ đề chạy song song (không chặn quá trình lấy link video)
        val subsJob = async(Dispatchers.IO) {
            runCatching {
                withTimeoutOrNull(45_000L) {
                    SubtitleFetcher.fetch(
                        SubtitleFetcher.Query(
                            imdbId = imdbId.takeIf { it.isNotBlank() },
                            tmdbId = null,
                            title = cleanSubTitle(pageTitle),
                            year = year,
                            season = null,
                            episode = null,
                            isSeries = false
                        ),
                        subtitleCallback
                    )
                } ?: 0
            }.onFailure { LfLog.error("Subs", it.message ?: "error") }.getOrDefault(0)
        }

        // 2. Lấy tất cả server qua DooPlay admin-ajax.php (fallback iframe trên trang)
        val embeds = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        val seenEmbeds = Collections.synchronizedSet(HashSet<String>())
        val opts = doc.select("ul#playeroptionsul li.dooplay_player_option[data-post][data-nume]")
        opts.amap { li ->
            val postId = li.attr("data-post").trim()
            val nume = li.attr("data-nume").trim()
            val type = li.attr("data-type").trim().ifBlank { "movie" }
            val label = li.selectFirst(".title")?.text()?.trim().orEmpty().ifBlank { "Server $nume" }
            if (postId.isNotBlank() && nume.isNotBlank()) {
                fetchDooPlayerEmbed(postId, nume, type, pageUrl)?.let { u ->
                    if (seenEmbeds.add(u)) {
                        embeds.add(label to u)
                        LfLog.log("Server", "$label -> $u")
                    }
                }
            }
        }
        for (ifr in doc.select("iframe[src], iframe[data-src]")) {
            val s = ifr.attr("src").ifBlank { ifr.attr("data-src") }.trim()
            val full = when {
                s.startsWith("//") -> "https:$s"
                s.startsWith("http", true) -> s
                else -> ""
            }
            if (full.isNotBlank() && blockedAds.none { full.contains(it, true) } && seenEmbeds.add(full)) {
                embeds.add("Default" to full)
            }
        }

        // 3. Ưu tiên host nhanh -> unpack JS -> loadExtractor -> fallback WebView sniffer
        fun hostRank(u: String): Int = when {
            u.contains("filemoon", true) || u.contains("luluv", true) || u.contains("vidhide", true) -> 0
            u.contains("voe.", true) -> 1
            u.contains("my3cloud", true) || u.contains("dood", true) -> 2
            u.contains("abyss", true) -> 3
            u.contains("embed4me", true) -> 4
            else -> 5
        }

        val totalLinks = AtomicInteger(0)
        val seenUrls = Collections.synchronizedSet(HashSet<String>())
        val firstHls = AtomicReference<Pair<String, Map<String, String>>?>(null)

        for ((label, embUrl) in embeds.sortedBy { hostRank(it.second) }) {
            if (totalLinks.get() >= 3) break
            val before = totalLinks.get()

            // 3a. Thử giải nén trực tiếp (packed JS / .m3u8 / .mp4)
            for (u in tryUnpackEmbed(embUrl, "$mainUrl/")) {
                if (seenUrls.add(u)) {
                    val isM3u8 = u.contains(".m3u8", true)
                    val hdrs = LinkedHashMap<String, String>().apply {
                        put("User-Agent", ua)
                        put("Referer", embUrl)
                    }
                    totalLinks.incrementAndGet()
                    if (isM3u8) firstHls.compareAndSet(null, u to hdrs)
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = "$label • ${if (isM3u8) "HLS" else "MP4"}",
                            url = u,
                            type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = embUrl
                            this.quality = Qualities.P720.value
                            this.headers = hdrs
                        }
                    )
                    LfLog.log("UnpackOK", "$label -> $u")
                }
            }

            // 3b. Gọi CloudStream loadExtractor nếu unpack chưa có link
            if (totalLinks.get() == before) {
                val handled = runCatching {
                    loadExtractor(embUrl, "$mainUrl/", subtitleCallback) { link ->
                        if (seenUrls.add(link.url)) {
                            totalLinks.incrementAndGet()
                            if (link.type == ExtractorLinkType.M3U8) {
                                firstHls.compareAndSet(
                                    null,
                                    link.url to link.headers.ifEmpty { mapOf("Referer" to embUrl, "User-Agent" to ua) }
                                )
                            }
                            callback.invoke(link)
                        }
                    }
                }.getOrDefault(false)
                LfLog.log("Extract", "$label -> handled=$handled added=${totalLinks.get() - before}")
            }

            // 3c. Fallback WebView sniffer bất cứ khi nào host này chưa nhả link
            if (totalLinks.get() == before && totalLinks.get() == 0) {
                LfLog.log("Sniff", "$label -> $embUrl")
                val sniffed = sniffEmbed(embUrl, pageUrl)
                if (sniffed != null && seenUrls.add(sniffed.first)) {
                    val isM3u8 = sniffed.first.contains(".m3u8", true)
                    totalLinks.incrementAndGet()
                    if (isM3u8) firstHls.compareAndSet(null, sniffed)
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = "$label • ${if (isM3u8) "HLS" else "MP4"}",
                            url = sniffed.first,
                            type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = sniffed.second["Referer"] ?: embUrl
                            this.quality = Qualities.P720.value
                            this.headers = sniffed.second
                        }
                    )
                    LfLog.log("SniffOK", "$label -> ${sniffed.first}")
                } else {
                    LfLog.log("SniffFail", "$label -> timeout")
                }
            }
        }

        val count = totalLinks.get()
        val waitMs = if (count > 0) 8_000L else 20_000L
        val subCount = withTimeoutOrNull(waitMs) { subsJob.await() } ?: 0

        // 4. AutoSub AI khi bắt được HLS .m3u8
        val hls = firstHls.get()
        val ctx = AutoSub.appContext ?: LfPrefs.getAppContext()
        if (ctx != null && hls != null) {
            val key = pageUrl.substringBefore("?").trimEnd('/').substringAfterLast('/')
                .replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "lf_movie" }
            AutoSub.cached(ctx, key).forEach { (code, label, bytes) ->
                subtitleCallback.invoke(SubtitleFile(label, LocalSubServer.publish("${key}_$code.srt", bytes)))
            }
            if (!AutoSub.isDone(ctx, key) && (AutoSub.ALWAYS_GENERATE || AutoSub.wasStarted(ctx, key) || subCount == 0)) {
                AutoSub.start(ctx, key, pageTitle, hls.first, hls.second)
            }
        }

        LfLog.log("Done", "Đã nạp $count link & $subCount phụ đề cho '$pageTitle'")
        count > 0
    }
}    
