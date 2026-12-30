package com.lagradost

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONArray
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

class JavHdPornProvider : MainAPI() {
    override var mainUrl = "https://www.javhdporn.net"
    override var name = "JavHdPorn"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.NSFW, TvType.Movie)

    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

   private val blockedAds = listOf(
        "magsrv.com", "exoclick", "tsyndicate", "realsrv", "doubleclick",
        "juicyads", "popads", "adserver", "googlesyndication", "stripchat",
        "chaturbate", "bongacams", "trafficjunky", "twinrdengine",
        "tesorf.com", "pixovent.online", "newfeed.my", "20rm.com", "s8ey.com", "afu.php",
        "dsehybrid.com", "growcdnssedge.com", "doppiocdn", "stripst.com", "bitesizedability.com", "popscript",
       "dsehybrid.com", "growcdnssedge.com", "doppiocdn", "stripst.com", "bitesizedability.com", "popscript",
        "096a2370ce.1f7bf4fd04.com", "brinkhertzunjustly.com", "bestcrongreenfunnel.com"
    )

    private val junkHints = listOf(
        "thumb", "preview", "trailer", "sample", "blank.mp4", "intro.mp4", "poster",
        "test-videos.co.uk", "bigbuckbunny", "big_buck_bunny",
        "commondatastorage.googleapis.com", "sample-videos.com", "mov_bbb",
        "_preview", "/preview/", "sprite",
        "top_banner", "/banner/", "banners/", "300x100", "300x250", "728x90", "jmv_info"
    )

    private val dohCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Mới nhất",
        "$mainUrl/v5/category/censored/english-subtitle/" to "English Sub",
        "$mainUrl/v3/category/censored/" to "Censored",
        "$mainUrl/v7/category/uncensored/" to "Uncensored",
        "$mainUrl/v11/category/decensored/" to "Decensored",
        "$mainUrl/v1/category/amateur/" to "Amateur",
        "$mainUrl/v3/category/uncensored/fc2-ppv/" to "FC2-PPV",
        "$mainUrl/v9/category/chinese-subtitle/" to "Chinese Sub"
    )

    private val jsonDoh = object : Dns {
        private val rawClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        override fun lookup(hostname: String): List<InetAddress> {
            if (!JhpPrefs.useDoh()) return Dns.SYSTEM.lookup(hostname)
            val now = System.currentTimeMillis()
            dohCache[hostname]?.let { (exp, ips) -> if (now < exp && ips.isNotEmpty()) return ips }
            val endpoints = listOf(
                "https://cloudflare-dns.com/dns-query?name=$hostname&type=A",
                "https://dns.google/resolve?name=$hostname&type=A"
            )
            for (ep in endpoints) {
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

    private fun buildClient(connectSec: Long = 10, readSec: Long = 15): OkHttpClient {
        val b = OkHttpClient.Builder()
            .dns(jsonDoh)
            .connectTimeout(connectSec, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .followRedirects(true)
        val proxySpec = JhpPrefs.getString(JhpPrefs.KEY_PROXY_ADDR)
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
        val relay = JhpPrefs.getString(JhpPrefs.KEY_RELAY_URL)
        if (relay.isBlank() || !url.startsWith("http", true)) return url
        val sep = if (relay.contains("?") || relay.endsWith("=")) "" else "?url="
        return "$relay$sep${URLEncoder.encode(url, "UTF-8")}"
    }

    private fun isCfChallenge(body: String): Boolean {
        val s = body.take(8000)
        return s.contains("cf-browser-verification", true) ||
            s.contains("Just a moment", true) ||
            s.contains("__cf_chl", true) ||
            s.contains("challenges.cloudflare.com", true) ||
            s.contains("Attention Required! | Cloudflare", true)
    }

    private suspend fun fetchHtml(
        url: String,
        referer: String = "$mainUrl/",
        allowWebView: Boolean = true
    ): String? {
        val target = relayUrl(url)
        val cookieHeader = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()
        var needWv = false

        val okHtml = withContext(Dispatchers.IO) {
            runCatching {
                val reqB = Request.Builder()
                    .url(target)
                    .header("User-Agent", ua)
                    .header("Referer", referer)
                    .header("Accept", "text/html,application/xhtml+xml,*/*")
                if (cookieHeader.isNotBlank()) reqB.header("Cookie", cookieHeader)
                buildClient().newCall(reqB.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code == 403 || resp.code == 503 || isCfChallenge(body)) {
                        needWv = true
                        JhpLog.log("CF", "HTTP ${resp.code} challenge -> $url")
                        return@use null
                    }
                    if (!resp.isSuccessful) {
                        JhpLog.error("HTTP", "${resp.code} -> $url")
                        return@use null
                    }
                    body.takeIf { it.isNotBlank() }
                }
            }.onFailure {
                JhpLog.error("HTTP", "Lỗi mạng $url: ${it.message}")
            }.getOrNull()
        }

        if (okHtml != null) return okHtml
        if (needWv && allowWebView && JhpPrefs.getString(JhpPrefs.KEY_RELAY_URL).isBlank()) {
            return fetchHtmlViaWebView(url, referer)
        }
        return null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchHtmlViaWebView(
        url: String,
        referer: String = "$mainUrl/",
        timeoutMs: Long = 22_000L
    ): String? {
        val act = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return null
        JhpLog.log("WV-HTML", "Mở WebView lấy HTML: $url")
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                val destroyed = AtomicBoolean(false)
                val wvRef = AtomicReference<WebView?>(null)
                val main = Handler(Looper.getMainLooper())
                var pollTask: Runnable? = null

                fun finish(html: String?) {
                    if (!done.compareAndSet(false, true)) return
                    destroyed.set(true)
                    main.post {
                        pollTask?.let { main.removeCallbacks(it) }
                        wvRef.get()?.let { wv ->
                            runCatching {
                                wv.clearFocus()
                                (wv.parent as? ViewGroup)?.removeView(wv)
                                wv.webViewClient = WebViewClient()
                                wv.stopLoading()
                                wv.loadUrl("about:blank")
                                wv.destroy()
                            }
                        }
                    }
                    if (cont.isActive) cont.resume(html)
                }

                main.post {
                    runCatching {
                        val wv = WebView(act).apply {
                            alpha = 0f
                            isFocusable = false
                            isFocusableInTouchMode = false
                            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            settings.userAgentString = ua
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?
                                ) {
                                    JhpLog.error("WV-SSL", "${error?.primaryError} -> ${error?.url}")
                                    handler?.cancel()
                                }
                            }
                        }
                        wvRef.set(wv)
                        act.addContentView(wv, ViewGroup.LayoutParams(360, 240))
                        wv.loadUrl(url, mapOf("Referer" to referer, "User-Agent" to ua))

                        val task = object : Runnable {
                            override fun run() {
                                if (destroyed.get()) return
                                runCatching {
                                    wv.evaluateJavascript("document.documentElement.outerHTML") { raw ->
                                        if (destroyed.get() || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                                        val html = runCatching {
                                            JSONTokener(raw).nextValue() as? String
                                        }.getOrNull() ?: return@evaluateJavascript
                                        if (html.length > 2_000 && !isCfChallenge(html)) {
                                            runCatching { CookieManager.getInstance().flush() }
                                            JhpLog.log("WV-HTML", "OK len=${html.length} -> $url")
                                            finish(html)
                                        }
                                    }
                                }
                                if (!destroyed.get()) main.postDelayed(this, 1_400L)
                            }
                        }
                        pollTask = task
                        main.postDelayed(task, 2_000L)
                    }.onFailure {
                        JhpLog.error("WV-HTML", it.message ?: "init failed")
                        finish(null)
                    }
                }
                cont.invokeOnCancellation { finish(null) }
            }
        }
    }

    private fun absoluteUrl(raw: String, base: String = mainUrl): String {
        val u = raw.trim()
        return when {
            u.isBlank() || u.startsWith("javascript:", true) || u.startsWith("data:", true) -> ""
            u.startsWith("//") -> "https:$u"
            u.startsWith("http", true) -> u
            u.startsWith("/") -> "${base.trimEnd('/')}$u"
            else -> "${base.trimEnd('/')}/$u"
        }
    }

    private fun extractImgUrl(el: Element?): String? {
        if (el == null) return null
        val bestSrcset = el.attr("srcset")
            .split(",")
            .map { it.trim().substringBefore(" ") }
            .lastOrNull { it.startsWith("http", true) || it.startsWith("//") }
            .orEmpty()
        val cands = listOf(
            bestSrcset,
            el.attr("data-src"),
            el.attr("data-original"),
            el.attr("data-lazy-src"),
            el.attr("data-thumb_url"),
            el.attr("src")
        )
        return cands.map { absoluteUrl(it) }
            .firstOrNull { it.startsWith("http", true) && !it.endsWith(".svg", true) }
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        val selectorGroups = listOf(
            "article.loop-video, article.thumb-block, article.post, article.item, article.video-item",
            "div.video-item, div.thumb-block, div.item.video, li.video, div.post-item, div.grid-item",
            "main a[href]:has(img), div.content a[href]:has(img), div.videos-list a[href]:has(img)"
        )
        val skipPaths = listOf(
            "/category/", "/categories/", "/tag/", "/tags/", "/actor/", "/actors/",
            "/pornstar/", "/model/", "/channel/", "/studio/", "/page/", "/login",
            "/register", "/dmca", "/privacy", "/terms", "/contact", "/?filter="
        )

        for (sel in selectorGroups) {
            for (el in doc.select(sel)) {
                val a = if (el.tagName().equals("a", true)) el else (el.selectFirst("a[href]") ?: continue)
                val href = absoluteUrl(a.attr("href"))
                if (!href.startsWith("http", true) || !href.contains("javhdporn.net", true)) continue
                if (href.trimEnd('/') == mainUrl.trimEnd('/')) continue
                if (skipPaths.any { href.contains(it, true) }) continue
                if (!seen.add(href)) continue

                val img = el.selectFirst("img") ?: a.selectFirst("img")
                val title = listOf(
                    a.attr("title"),
                    el.selectFirst("h2, h3, .title, .entry-title, .video-title, span.title")?.text().orEmpty(),
                    img?.attr("alt").orEmpty(),
                    a.text()
                ).map { it.trim() }.firstOrNull { it.length >= 2 } ?: continue

                val poster = extractImgUrl(img)
                out.add(
                    newMovieSearchResponse(title, href, TvType.NSFW) {
                        this.posterUrl = poster
                    }
                )
            }
            if (out.isNotEmpty()) break
        }

        if (out.isEmpty()) {
            val classes = doc.select("article, div[class]")
                .mapNotNull { it.className().trim().takeIf { c -> c.isNotBlank() && c.length < 40 } }
                .distinct().take(12).joinToString(", ")
            JhpLog.log("Parse0", "Không thấy thẻ | title='${doc.title().take(40)}' | classes=[$classes]")
        }
        return out
    }

    private fun pagedUrl(base: String, page: Int): String {
        if (page <= 1) return base
        val clean = base.trim()
        return if (clean.contains("?")) {
            val path = clean.substringBefore("?").trimEnd('/')
            val query = clean.substringAfter("?")
            "$path/page/$page/?$query"
        } else {
            "${clean.trimEnd('/')}/page/$page/"
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = pagedUrl(request.data, page)
        val html = fetchHtml(url) ?: return newHomePageResponse(request.name, emptyList(), false)
        val doc = Jsoup.parse(html, url)
        val items = parseCards(doc)
        val hasNext = items.isNotEmpty() && (
            doc.selectFirst("a.next, a[rel=next], .pagination a:contains(Next), .nav-links a.next") != null ||
                items.size >= 16
            )
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val urls = listOf(
            "$mainUrl/?s=$q",
            "$mainUrl/search/${q.replace("+", "-")}/"
        )
        for (u in urls) {
            val html = fetchHtml(u) ?: continue
            val items = parseCards(Jsoup.parse(html, u))
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val html = fetchHtml(url) ?: return null
        val doc = Jsoup.parse(html, url)
        val title = listOf(
            doc.selectFirst("h1.entry-title, h1.video-title, div.video-info h1, h1")?.text().orEmpty(),
            doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
        ).map { it.trim() }.firstOrNull { it.isNotBlank() } ?: return null

        val poster = listOf(
            doc.selectFirst("meta[property=og:image]")?.attr("content").orEmpty(),
            doc.selectFirst("video[poster]")?.attr("poster").orEmpty(),
            extractImgUrl(doc.selectFirst(".video-player img, .player img, article img")).orEmpty()
        ).map { absoluteUrl(it) }.firstOrNull { it.startsWith("http", true) }

        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?: doc.selectFirst(".video-description, .description, .entry-content p")?.text()?.trim()

        val tags = doc.select("a[rel=tag], .video-tags a, .tags a, .tag-list a")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct().take(15)

        val recs = parseCards(doc).filter { it.url != url }.take(18)

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = plot
            this.tags = tags
            this.recommendations = recs
        }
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

    private fun scanMediaInText(text: String): List<String> {
        val mediaRx = Regex(
            """https?://[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )
        val packedRx = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\).*?\)\)""",
            RegexOption.DOT_MATCHES_ALL
        )
        val found = LinkedHashSet<String>()
        fun scan(s: String) {
            val norm = s.replace("\\/", "/")
            for (m in mediaRx.findAll(norm)) {
                val u = m.value.trimEnd(';', ',', ')', ']')
                if (blockedAds.none { u.contains(it, true) } && junkHints.none { u.contains(it, true) }) {
                    found.add(u)
                }
            }
        }
        scan(text)
        for (p in packedRx.findAll(text)) {
            runCatching { JsUnpacker(p.value).unpack() }.getOrNull()?.let { scan(it) }
        }
        if (found.isEmpty()) {
            runCatching { getAndUnpack(text) }.getOrNull()?.let { scan(it) }
        }
        return found.toList()
    }

    private suspend fun fetchShortHtml(url: String, referer: String): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val c = buildClient(connectSec = 5, readSec = 6)
                val req = Request.Builder()
                    .url(relayUrl(url))
                    .header("User-Agent", ua)
                    .header("Referer", referer)
                    .header("Accept", "text/html,application/xhtml+xml,*/*")
                    .build()
                c.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body?.string()
                }
            }.getOrNull()
        }

    private suspend fun tryUnpackEmbed(embedUrl: String, referer: String): List<String> {
       if (embedUrl.contains('#') ||
            embedUrl.contains("abyss", true) ||
            embedUrl.contains("player4me", true) ||
            embedUrl.contains("embed4me", true) ||
            embedUrl.contains("video.javhdporn.net", true)
        ) {
            return emptyList()
        }
        var html = fetchShortHtml(embedUrl, referer) ?: return emptyList()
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
        return scanMediaInText(html)
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private suspend fun sniffEmbed(
        embedUrl: String,
        referer: String,
        timeoutMs: Long = 18_000L,
        useIframe: Boolean = true
    ): Pair<String, Map<String, String>>? {
        val act = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                val destroyed = AtomicBoolean(false)
                val wvRef = AtomicReference<WebView?>(null)
                val currentUrlRef = AtomicReference(embedUrl)
                val subHosts = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
                val capturedOnce = AtomicBoolean(false)
                val mediaRx = Regex(
                    """\.(?:m3u8|mp4|webm)(\?|$|#)|master\.txt|playlist\.txt|/playlist(?:[/?#]|$)|/manifest(?:[/?#]|$)|/hls/""",
                    RegexOption.IGNORE_CASE
                )
                val skipHints = junkHints + listOf(
                    "vast", "pre-roll", "preroll", "/ads/",
                    ".jpg", ".jpeg", ".png", ".webp", ".gif", ".svg", ".css", ".js",
                    ".woff", ".ttf", ".vtt", ".srt", ".ass", ".ts", ".m4s"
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
                                wv.removeJavascriptInterface("JhpBridge")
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
                            var b = window.JhpBridge;
                            if (!b || window.__jhpHooked) return;
                            window.__jhpHooked = true;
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
                                            if (u.indexOf('m3u8') !== -1 || u.indexOf('maxstream') !== -1) b.onLog('fetch ' + r.status + ' ' + u.slice(0, 70));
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
                                XMLHttpRequest.prototype.open = function(m, u) { try { this.__jhpU = String(u || ''); } catch(_e){} return oo.apply(this, arguments); };
                                XMLHttpRequest.prototype.send = function() {
                                    var self = this;
                                    self.addEventListener('load', function(){
                                        try {
                                            var u = self.responseURL || self.__jhpU || '';
                                            var ct = (self.getResponseHeader('content-type') || '').toLowerCase();
                                            if (u.indexOf('m3u8') !== -1 || u.indexOf('maxstream') !== -1) b.onLog('xhr ' + self.status + ' ' + u.slice(0, 70));
                                            if (ct.indexOf('mpegurl') !== -1 && u) b.onMedia(u);
                                            if ((!self.responseType || self.responseType === 'text') && self.responseText) scan(self.responseText, u);
                                        } catch(_e){}
                                    });
                                    return os.apply(this, arguments);
                                };
                            }
                            var vs = document.querySelectorAll('video, source');
                            for (var i = 0; i < vs.length; i++) {
                                var src = vs[i].currentSrc || vs[i].src || '';
                                if (/^https?:/i.test(src)) b.onMedia(src);
                            }
                        } catch(_e){}
                    })();
                """.trimIndent()

                val bridge = object {
                    @JavascriptInterface
                    fun onLog(msg: String?) {
                        if (!msg.isNullOrBlank()) JhpLog.log("WvNet", msg.take(300))
                    }
                    @JavascriptInterface
                    fun onMedia(u: String?) {
                        val url = u?.trim().orEmpty()
                        if (url.startsWith("http", true) &&
                            blockedAds.none { url.contains(it, true) } &&
                            skipHints.none { url.contains(it, true) }
                        ) {
                            val embOrigin = Regex("""^(https?://[^/]+)""").find(embedUrl)?.groupValues?.get(1).orEmpty()
                            val ref = if (useIframe && embOrigin.isNotBlank()) "$embOrigin/" else currentUrlRef.get()
                            val hdrs = LinkedHashMap<String, String>()
                            hdrs["User-Agent"] = ua
                            hdrs["Referer"] = ref
                            if (useIframe && embOrigin.isNotBlank()) hdrs["Origin"] = embOrigin
                            finish(url to hdrs)
                        }
                    }
                }

                main.post {
                    runCatching {
                        val wv = WebView(act).apply {
                            alpha = 0f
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
                            addJavascriptInterface(bridge, "JhpBridge")
                            webChromeClient = object : WebChromeClient() {
                                override fun onCreateWindow(
                                    view: WebView?,
                                    isDialog: Boolean,
                                    isUserGesture: Boolean,
                                    resultMsg: Message?
                                ): Boolean = false
                            }
                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    if (!url.isNullOrBlank() && url.startsWith("http", true)) {
                                        currentUrlRef.set(url)
                                        JhpLog.log("SniffPage", url)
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
                                        JhpLog.error("SniffErr", "$desc -> ${request.url}")
                                    }
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: WebResourceResponse?
                                ) {
                                    if (request?.isForMainFrame == true) {
                                        JhpLog.error("SniffHttp", "${errorResponse?.statusCode} -> ${request.url}")
                                        if (request?.isForMainFrame == true) {
                                        val code = errorResponse?.statusCode ?: 0
                                        JhpLog.error("SniffHttp", "$code -> ${request.url}")
                                        if (!useIframe && code == 503) {
                                            finish(null)
                                        }
                                    }
                                    }
                                }

                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?
                                ) {
                                    JhpLog.error("SniffSSL", "${error?.primaryError} -> ${error?.url}")
                                    handler?.cancel()
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val u = request?.url?.toString().orEmpty()
                                    if (!u.startsWith("http", true)) return true
                                    if (blockedAds.any { u.contains(it, true) }) return true
                                    if (!useIframe && request?.isForMainFrame == true) {
                                        val origHost = android.net.Uri.parse(embedUrl).host.orEmpty()
                                        val nextHost = request.url?.host.orEmpty()
                                        if (origHost.isNotBlank() && nextHost.isNotBlank() &&
                                            !nextHost.equals(origHost, true)
                                        ) {
                                            JhpLog.log("BlockNav", "$u")
                                            return true
                                        }
                                    }
                                    return false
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

                                    // Ghi lại các host iframe / document con bên trong player
                                    if (u.startsWith("http", true) &&
                                        (accept.contains("text/html") || u.contains("/e/") || u.contains("/embed/") || u.contains("/p/")) &&
                                        blockedAds.none { u.contains(it, true) }
                                    ) {
                                        val h = originOf(u)
                                        if (h.isNotBlank() && subHosts.add(h)) {
                                            JhpLog.log("SniffSub", "$u | ref=${rh.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty()}")
                                        }
                                    }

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
                                        JhpLog.log("SniffReq", "url=${u.take(80)} | rh=${rh.entries.joinToString("; ") { "${it.key}=${it.value.take(60)}" }} | subHosts=$subHosts")
                                        val hdrs = LinkedHashMap<String, String>()
                                        hdrs["User-Agent"] = ua
                                        rh.forEach { (k, v) ->
                                            if (k.equals("Origin", true) ||
                                                k.equals("Referer", true) ||
                                                k.equals("Accept", true) ||
                                                k.startsWith("sec-ch-ua", true)
                                            ) {
                                                hdrs[k] = v
                                            }
                                        }
                                        if (hdrs.keys.none { it.equals("Accept", true) }) hdrs["Accept"] = "*/*"
                                        if (hdrs.keys.none { it.equals("Origin", true) }) {
                                            val eo = originOf(embedUrl)
                                            if (eo.isNotBlank()) hdrs["Origin"] = eo
                                        }
                                        JhpLog.log("SniffReq", "url=${u.take(80)} | keys=${hdrs.keys}")
                                        if (capturedOnce.compareAndSet(false, true)) {
                                            // Đợi 1.8s để WebView kịp ghi status thật (200 hay 403) của master.m3u8
                                            main.postDelayed({ finish(u to hdrs) }, 1_800L)
                                        }
                                    }
                                    return null
                                }
                                    
                            }
                        }
                        wvRef.set(wv)
                        act.addContentView(wv, ViewGroup.LayoutParams(360, 240))
                        if (useIframe) {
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
                        } else {
                            wv.loadUrl(embedUrl, mapOf("Referer" to referer, "User-Agent" to ua))
                        }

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
private fun rc4Dex(videoId: String, b64: String, ver: String, isMpu: Boolean): String {
        val salt = when {
            isMpu && ver == "1" -> "QxLUF1bgIAdeQX"
            isMpu && ver == "2" -> "SyntaxError"
            else -> "_0x58fe15"
        }
        val key = Base64.encodeToString(
            (videoId + salt).toByteArray(Charsets.ISO_8859_1),
            Base64.NO_WRAP
        ).reversed()
        val data = Base64.decode(b64.trim(), Base64.DEFAULT)
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + key[i % key.length].code) and 255
            val t = s[i]
            s[i] = s[j]
            s[j] = t
        }
        val out = ByteArray(data.size)
        var i = 0
        j = 0
        for (y in data.indices) {
            i = (i + 1) and 255
            j = (j + s[i]) and 255
            val t = s[i]
            s[i] = s[j]
            s[j] = t
            out[y] = ((data[y].toInt() and 0xFF) xor s[(s[i] + s[j]) and 255]).toByte()
        }
        val b64Out = String(out, Charsets.ISO_8859_1).trim()
        return String(Base64.decode(b64Out, Base64.DEFAULT), Charsets.UTF_8)
    }

    private suspend fun resolveJhpMpu(
        doc: Document,
        pageUrl: String
    ): List<String> = withContext(Dispatchers.IO) {
        val vp = doc.selectFirst("#video-player") ?: return@withContext emptyList()
        val videoId = doc.selectFirst("#video-player-area")?.attr("data-video-id")
            ?.ifBlank { null }
            ?: doc.selectFirst("[data-video-id]")?.attr("data-video-id")?.trim().orEmpty()
        val mpu = vp.attr("data-mpu").trim()
        val ver = vp.attr("data-ver").trim().ifBlank { "2" }
        if (videoId.isBlank() || mpu.isBlank()) {
            JhpLog.log("MPU", "Thiếu videoId='$videoId' hoặc mpu len=${mpu.length}")
            return@withContext emptyList()
        }

        val sources = runCatching { rc4Dex(videoId, mpu, ver, isMpu = true) }.getOrNull().orEmpty()
        if (sources.isBlank()) {
            JhpLog.error("MPU", "Giải mã data-mpu rỗng")
            return@withContext emptyList()
        }
        JhpLog.log("MPU", "id=$videoId ver=$ver decoded=${sources.take(120)}")

        val cookieHeader = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull().orEmpty()
        val body = FormBody.Builder()
            .add("sources", sources)
            .add("ver", "2")
            .build()
        val reqB = Request.Builder()
            .url(relayUrl("$mainUrl/api/play/"))
            .post(body)
            .header("User-Agent", ua)
            .header("Referer", pageUrl)
            .header("Origin", mainUrl)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Accept", "application/json, text/javascript, */*; q=0.01")
        if (cookieHeader.isNotBlank()) reqB.header("Cookie", cookieHeader)

        val out = LinkedHashSet<String>()
        runCatching {
            buildClient(connectSec = 8, readSec = 12).newCall(reqB.build()).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    JhpLog.error("API", "HTTP ${resp.code} -> ${txt.take(200)}")
                    return@use
                }
                val json = JSONObject(txt)
                if (!json.optBoolean("status", false)) {
                    JhpLog.error("API", "status=false -> ${txt.take(200)}")
                    return@use
                }
                json.optString("data").takeIf { it.isNotBlank() }?.let { enc ->
                    val raw = runCatching { rc4Dex(videoId, enc, ver, isMpu = false) }.getOrNull().orEmpty()
                    val full = absoluteUrl(raw.trim(), pageUrl)
                    if (full.startsWith("http", true)) {
                        out.add(full)
                        JhpLog.log("API-Main", full)
                    }
                }
                json.optString("reserve").takeIf { it.isNotBlank() }?.let { enc ->
                    val raw = runCatching { rc4Dex(videoId, enc, ver, isMpu = false) }.getOrNull().orEmpty()
                    runCatching {
                        val arr = JSONArray(raw)
                        for (idx in 0 until arr.length()) {
                            val item = arr.opt(idx)
                            val s = when (item) {
                                is String -> item
                                is JSONObject -> {
                                    val encItem = item.optString("data").trim()
                                    val decItem = if (encItem.isNotBlank()) {
                                        runCatching { rc4Dex(videoId, encItem, ver, isMpu = false) }
                                            .getOrNull().orEmpty()
                                    } else ""
                                    decItem.ifBlank {
                                        item.optString("src")
                                            .ifBlank { item.optString("link") }
                                            .ifBlank { item.optString("url") }
                                            .ifBlank { item.optString("file") }
                                    }
                                }
                                else -> ""
                            }
                            val full = absoluteUrl(s.trim(), pageUrl)
                            if (full.startsWith("http", true)) {
                                out.add(full)
                                JhpLog.log("API-Reserve", full)
                            }
                        }
                    }
                    JhpLog.log("API-Reserve", "totalEmbeds=${out.size}")
                }
            }
        }.onFailure {
            JhpLog.error("API", "Lỗi gọi /api/play/: ${it.message}")
        }
        out.toList()
    }
    private fun originOf(url: String): String =
        Regex("""^(https?://[^/]+)""").find(url)?.groupValues?.get(1).orEmpty()

    private fun rootOriginOf(url: String): String {
        val host = Regex("""^https?://([^/]+)""").find(url)?.groupValues?.get(1).orEmpty()
        val parts = host.split('.')
        return if (parts.size >= 2) "https://${parts.takeLast(2).joinToString(".")}" else ""
    }

    private suspend fun probeWorkingHeaders(
        mediaUrl: String,
        embedUrl: String,
        initialHdrs: Map<String, String>?
    ): Triple<Boolean, Boolean, Map<String, String>> = withContext(Dispatchers.IO) {
        val embOrg = originOf(embedUrl)
        val mediaRoot = rootOriginOf(mediaUrl)
        val isM3u8Url = mediaUrl.contains(".m3u8", true)

        val resolvedUa = initialHdrs?.entries
            ?.firstOrNull { it.key.equals("User-Agent", true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: ua
        val chromeMajor = Regex("""Chrome/(\d+)""").find(resolvedUa)?.groupValues?.get(1) ?: "137"

        val base = LinkedHashMap<String, String>()
        base["User-Agent"] = resolvedUa
        base["Accept"] = "*/*"
        base["Accept-Language"] = "vi-VN,vi;q=0.9,en-US;q=0.6,en;q=0.5"
        base["sec-ch-ua"] = "\"Google Chrome\";v=\"$chromeMajor\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"$chromeMajor\""
        base["sec-ch-ua-mobile"] = "?0"
        base["sec-ch-ua-platform"] = "\"Windows\""

        // (referer, origin, fetchMode, fetchDest)
        val combos = if (isM3u8Url) {
            listOf(
                listOf("", embOrg, "cors", "empty"),
                listOf("$embOrg/", embOrg, "cors", "empty"),
                listOf("$mediaRoot/", mediaRoot, "cors", "empty"),
                listOf("", "", "cors", "empty")
            )
        } else {
            listOf(
                listOf("$embOrg/", "", "no-cors", "video"),       // Giống thẻ <video> thật của Server 2
                listOf("$embOrg/", embOrg, "cors", "empty"),
                listOf("$mediaRoot/", "", "no-cors", "video"),
                listOf("", "", "no-cors", "video")
            )
        }
        val client = buildClient(connectSec = 4, readSec = 5)
            .newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
        val report = ArrayList<String>()
        for (c in combos) {
            val (ref, org, mode, dest) = c
            val h = LinkedHashMap(base)
            if (ref.isNotBlank()) h["Referer"] = ref
            if (org.isNotBlank()) h["Origin"] = org
            h["Sec-Fetch-Site"] = "cross-site"
            h["Sec-Fetch-Mode"] = mode
            h["Sec-Fetch-Dest"] = dest
            val reqB = Request.Builder().url(mediaUrl)
            h.forEach { (k, v) -> reqB.header(k, v) }
            if (!isM3u8Url) reqB.header("Range", "bytes=0-1023")

            val result = runCatching {
                client.newCall(reqB.build()).execute().use { resp ->
                    val ct = resp.header("Content-Type").orEmpty()
                    val len = resp.header("Content-Length").orEmpty()
                    val cr = resp.header("Content-Range").orEmpty()
                    val ar = resp.header("Accept-Ranges").orEmpty()
                    val raw = ByteArray(256)
                    val n = resp.body?.byteStream()?.use { it.read(raw) } ?: 0
                    val head = if (n > 0) {
                        String(raw, 0, n, Charsets.ISO_8859_1)
                            .replace(Regex("""[^\x20-\x7E]"""), ".")
                            .take(48)
                    } else ""
                    val info = "code=${resp.code} ct=$ct len=$len cr=$cr ar=$ar head=$head"
                    report.add("${ref.ifBlank { "NONE" }}|${org.ifBlank { "NONE" }}|$mode=>$info")
                    if (resp.code !in 200..299) return@use Triple(false, false, info)
                    val isHls = head.contains("#EXTM3U")
                    val isHtml = ct.contains("text/html", true) || ct.contains("json", true) ||
                        head.trimStart().startsWith("<") || head.trimStart().startsWith("{")
                    val isMp4 = ct.contains("video/", true) || ct.contains("octet-stream", true) || head.contains("ftyp")
                    val valid = if (isM3u8Url) isHls else ((isHls || isMp4) && !isHtml)
                    Triple(valid, isM3u8Url || isHls, info)
                }
            }.getOrElse {
                report.add("${ref.ifBlank { "NONE" }}|${org.ifBlank { "NONE" }}|ERR=${it.message}")
                Triple(false, false, "")
            }
            if (result.first) {
                JhpLog.log("ProbeOK", "ref=${h["Referer"] ?: "NONE"} org=${h["Origin"] ?: "NONE"} mode=$mode ${result.third}")
                return@withContext Triple(true, result.second, h)
            }
        }
        JhpLog.log("ProbeFail", report.joinToString(" || ").take(900))
        val fallback = LinkedHashMap(base)
        if (embOrg.isNotBlank()) {
            fallback["Referer"] = "$embOrg/"
            if (isM3u8Url) fallback["Origin"] = embOrg
        }
        Triple(false, isM3u8Url, fallback)
    }

        
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        JhpLog.reset()
        JhpLog.log("Start", "loadLinks: $data")
        val html = fetchHtml(data) ?: return false
        val doc = Jsoup.parse(html, data)

        val totalLinks = AtomicInteger(0)
        val seenUrls = HashSet<String>()
        val failedLinks = ArrayList<ExtractorLink>()
        val proxyClient = buildClient(connectSec = 8, readSec = 60)
            .newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()

        fun qualityValue(label: String): Int = when {
            label.contains("1080") -> Qualities.P1080.value
            label.contains("720") -> Qualities.P720.value
            label.contains("480") -> Qualities.P480.value
            label.contains("360") -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }

        suspend fun emitLink(
            label: String,
            url: String,
            referer: String,
            hdrs: Map<String, String>? = null,
            qLabel: String = ""
        ) {
            if (!url.startsWith("http", true) || !seenUrls.add(url)) return
            val (ok, isM3u8, finalHeaders) = probeWorkingHeaders(url, referer, hdrs)
            val useProxy = ok && !isM3u8
            val playUrl = if (useProxy) LocalStreamProxy.register(url, finalHeaders, proxyClient) else url
            val tag = listOf(label, qLabel.ifBlank { null }, if (isM3u8) "HLS" else if (useProxy) "MP4-P" else "MP4")
                .filterNotNull()
                .joinToString(" • ")

            val link = newExtractorLink(
                source = name,
                name = tag,
                url = playUrl,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = if (useProxy) "" else finalHeaders["Referer"].orEmpty()
                this.quality = qualityValue(qLabel.ifBlank { "720" })
                this.headers = if (useProxy) emptyMap() else finalHeaders
            }
            if (ok) {
                totalLinks.incrementAndGet()
                callback.invoke(link)
                JhpLog.log("LinkOK", "$tag -> ${if (useProxy) "LOCAL_PROXY" else url}")
            } else {
                failedLinks.add(link)
                JhpLog.log("LinkSkip", "$tag (probe fail) -> $url")
            }
        }

        suspend fun fetchEmbedQualities(embUrl: String, pageRef: String): List<Pair<String, String>> {
            val embHtml = fetchHtml(embUrl, referer = pageRef, allowWebView = false) ?: return emptyList()
            val found = LinkedHashMap<String, String>()

            val pairRx1 = Regex(
                """["'](?:file|src|url)["']\s*:\s*["'](https?:[^"']+)["'][^\}]{0,160}["'](?:label|res|quality|name)["']\s*:\s*["']([^"']{1,12})["']""",
                RegexOption.IGNORE_CASE
            )
            val pairRx2 = Regex(
                """["'](?:label|res|quality|name)["']\s*:\s*["']([^"']{1,12})["'][^\}]{0,160}["'](?:file|src|url)["']\s*:\s*["'](https?:[^"']+)["']""",
                RegexOption.IGNORE_CASE
            )
            for (m in pairRx1.findAll(embHtml)) {
                val u = m.groupValues[1].replace("\\/", "/")
                val q = m.groupValues[2].trim()
                if (u.startsWith("http", true) && blockedAds.none { u.contains(it, true) }) {
                    found.putIfAbsent(u, q)
                }
            }
            for (m in pairRx2.findAll(embHtml)) {
                val q = m.groupValues[1].trim()
                val u = m.groupValues[2].replace("\\/", "/")
                if (u.startsWith("http", true) && blockedAds.none { u.contains(it, true) }) {
                    found.putIfAbsent(u, q)
                }
            }

            val embDoc = Jsoup.parse(embHtml, embUrl)
            for (src in embDoc.select("source[src], source[data-src]")) {
                val raw = src.attr("src").ifBlank { src.attr("data-src") }
                val u = absoluteUrl(raw, embUrl)
                val q = src.attr("label").ifBlank { src.attr("res") }.ifBlank { src.attr("size") }
                if (u.startsWith("http", true) && blockedAds.none { u.contains(it, true) }) {
                    found.putIfAbsent(u, q)
                }
            }

            for (u in scanMediaInText(embHtml)) {
                if (blockedAds.any { u.contains(it, true) } || junkHints.any { u.contains(it, true) }) continue
                val q = Regex("""(1080p|720p|480p|360p)""", RegexOption.IGNORE_CASE)
                    .find(u)?.groupValues?.get(1).orEmpty()
                found.putIfAbsent(u, q)
            }

            if (found.isNotEmpty()) {
                JhpLog.log("Qualities", "embed=$embUrl count=${found.size} labels=${found.values}")
            }
            return found.entries.map { it.value to it.key }
        }

        // 1. Chỉ quét trong khung player (không quét nhầm clip preview phim liên quan)
        val playerSel = "#player, #video-player, .video-player, .player, .responsive-player, .embed-responsive, .single-player, .jwplayer"
        val playerNodes = doc.select(playerSel)
        for (srcEl in doc.select("$playerSel video[src], $playerSel video[data-src], $playerSel source[src], $playerSel source[data-src], video[controls][src], video[controls] source[src]")) {
            val s = absoluteUrl(srcEl.attr("src").ifBlank { srcEl.attr("data-src") }, data)
            if (s.startsWith("http", true) && junkHints.none { s.contains(it, true) }) {
                emitLink("Direct", s, data)
            }
        }
        for (el in doc.select("[data-hls], [data-m3u8], [data-stream], [data-file]")) {
            val raw = el.attr("data-hls").ifBlank { el.attr("data-m3u8") }
                .ifBlank { el.attr("data-stream") }.ifBlank { el.attr("data-file") }
            val s = absoluteUrl(raw, data)
            if (s.startsWith("http", true) && junkHints.none { s.contains(it, true) }) {
                emitLink("PlayerData", s, data)
            }
        }
        for (pNode in playerNodes) {
            for (u in scanMediaInText(pNode.outerHtml())) {
                emitLink("PlayerInline", u, data)
            }
        }
        for (sc in doc.select("script:not([src])")) {
            val code = sc.data()
            if (code.contains("m3u8", true) || code.contains("jwplayer", true) ||
                code.contains("video_url", true) || code.contains("videojs", true) ||
                code.contains("sources:", true) || code.contains("hls.", true)
            ) {
                for (u in scanMediaInText(code)) {
                    emitLink("Script", u, data)
                }
            }
        }
        val diagPlayer = playerNodes.map { "${it.tagName()}#${it.id()}.${it.className().take(30)}" }.take(4)
        JhpLog.log("Diag", "players=$diagPlayer videos=${doc.select("video").size} iframes=${doc.select("iframe").size}")
        val embeds = LinkedHashSet<String>()
        // Giải mã data-mpu qua RC4 + POST /api/play/ (cơ chế chính của javhdporn.net)
        for (u in resolveJhpMpu(doc, data)) {
            if (blockedAds.none { u.contains(it, true) }) {
                if (u.contains(".m3u8", true) || u.contains(".mp4", true)) {
                    emitLink("API", u, data)
                } else {
                    embeds.add(u)
                }
            }
        }
        // Fallback nếu có server phụ ở .box-server .sr[data-link]
        for (sr in doc.select(".box-server .sr[data-link]")) {
            val raw = sr.attr("data-link").trim()
            val full = absoluteUrl(raw, data)
            if (full.startsWith("http", true) && blockedAds.none { full.contains(it, true) }) {
                embeds.add(full)
            }
        }
        
        val extraScripts = doc.select("script:not([src])").map { it.data() }.filter { code ->
            code.contains("video-player", true) ||
                code.contains("responsive-player", true) ||
                code.contains("admin-ajax", true) ||
                code.contains("atob(", true) ||
                code.contains("embed", true) ||
                code.contains("pornfhd", true) ||
                code.contains("1024cdn", true)
        }
        for ((i, sc) in extraScripts.take(3).withIndex()) {
            JhpLog.log("PlayerJS#$i", sc.replace(Regex("\\s+"), " ").take(600))
            for (m in Regex("""atob\(['"]([A-Za-z0-9+/=]{16,})['"]\)""").findAll(sc)) {
                val decoded = runCatching {
                    String(Base64.decode(m.groupValues[1], Base64.DEFAULT), Charsets.UTF_8)
                }.getOrNull().orEmpty()
                if (decoded.isNotBlank()) {
                    JhpLog.log("Atob", decoded.take(300))
                    for (u in scanMediaInText(decoded)) emitLink("Atob", u, data)
                    Regex("""src=['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE)
                        .findAll(decoded)
                        .map { it.groupValues[1] }
                        .filter { blockedAds.none { ad -> it.contains(ad, true) } }
                        .forEach {
                            val full = absoluteUrl(it, data)
                            if (full.contains(".m3u8", true) || full.contains(".mp4", true)) {
                                emitLink("AtobMedia", full, data)
                            } else {
                                embeds.add(full)
                            }
                        }
                }
            }
        }
        for (ns in doc.select("#video-player noscript, .responsive-player noscript, noscript")) {
            val inner = ns.data()
            if (inner.contains("iframe", true) || inner.contains("video", true)) {
                for (u in scanMediaInText(inner)) emitLink("NoScript", u, data)
                Regex("""src=['"]((?:https?:)?//[^'"]+)['"]""", RegexOption.IGNORE_CASE)
                    .findAll(inner)
                    .map { absoluteUrl(it.groupValues[1], data) }
                    .filter { it.startsWith("http", true) && blockedAds.none { ad -> it.contains(ad, true) } }
                    .forEach { embeds.add(it) }
            }
        }

        // 2. Gom các iframe / embed URL
        
        for (ifr in doc.select("iframe[src], iframe[data-src], iframe[data-litespeed-src], iframe[data-lazy-src]")) {
            val raw = ifr.attr("src").ifBlank { ifr.attr("data-src") }
                .ifBlank { ifr.attr("data-litespeed-src") }
                .ifBlank { ifr.attr("data-lazy-src") }
            val full = absoluteUrl(raw, data)
            if (full.startsWith("http", true) && blockedAds.none { full.contains(it, true) }) {
                embeds.add(full)
            }
        }
        doc.selectFirst("meta[itemprop=embedURL]")?.attr("content")?.let {
            val full = absoluteUrl(it, data)
            if (full.startsWith("http", true) && blockedAds.none { full.contains(it, true) }) embeds.add(full)
        }
        for (el in doc.select("[data-embed], [data-video]")) {
            val raw = el.attr("data-embed").ifBlank { el.attr("data-video") }
            val full = absoluteUrl(raw, data)
            if (full.startsWith("http", true) && blockedAds.none { full.contains(it, true) }) embeds.add(full)
        }

        JhpLog.log("Embeds", "Tìm thấy ${embeds.size} embed: ${embeds.take(4)}")

        // 3. Giải nén -> loadExtractor -> fallback WebView sniffer
        for ((idx, embUrl) in embeds.withIndex()) {
            if (totalLinks.get() >= 3) break
            val label = "Server ${idx + 1}"
            val before = totalLinks.get()

            for (u in tryUnpackEmbed(embUrl, data)) {
                emitLink(label, u, embUrl)
            }

            if (totalLinks.get() == before) {
                runCatching {
                    loadExtractor(embUrl, "$mainUrl/", subtitleCallback) { link ->
                        if (seenUrls.add(link.url)) {
                            totalLinks.incrementAndGet()
                            callback.invoke(link)
                            JhpLog.log("ExtractOK", "$label -> ${link.url}")
                        }
                    }
                }
            }

            if (totalLinks.get() == before) {
                val multi = fetchEmbedQualities(embUrl, data)
                for ((qLabel, qUrl) in multi) {
                    emitLink(label, qUrl, embUrl, qLabel = qLabel)
                }
            }

            if (totalLinks.get() == before) {
                JhpLog.log("Sniff", "$label -> $embUrl")
                val sniffed = sniffEmbed(embUrl, data)
                if (sniffed != null) {
                    emitLink(label, sniffed.first, embUrl, sniffed.second)
                } else {
                    JhpLog.log("SniffFail", "$label -> timeout")
                }
            }
        }

        // 4. Fallback cuối: mở trực tiếp trang phim (không bọc iframe) để bắt stream từ player JS
        if (totalLinks.get() == 0) {
            JhpLog.log("Sniff", "MainPage -> $data")
            sniffEmbed(data, "$mainUrl/", useIframe = false)?.let {
                emitLink("Player", it.first, it.second["Referer"] ?: data, it.second)
            }
        }

        if (totalLinks.get() == 0 && failedLinks.isNotEmpty()) {
            failedLinks.forEach {
                totalLinks.incrementAndGet()
                callback.invoke(it)
            }
        }
        val count = totalLinks.get()
        JhpLog.log("Done", "Đã nạp $count link")
        return count > 0
    }
}
