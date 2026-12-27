package com.lagradost

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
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
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

class Film1kProvider : MainAPI() {
    override var mainUrl = "https://www.film1k.com"
    override var name = "Film1k"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.NSFW)

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
    private val blockedAds = listOf("magsrv.com", "exoclick", "tsyndicate", "realsrv", "doubleclick", "juicyads", "popads", "ahrefs.com", "googletagmanager")
    private val dohCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Mới nhất",
        "$mainUrl/category/classic-erotica" to "Classic Erotica",
        "$mainUrl/category/newage-erotica" to "NewAge Erotica",
        "$mainUrl/category/drama" to "Drama",
        "$mainUrl/category/thriller" to "Thriller",
        "$mainUrl/category/comedy" to "Comedy",
        "$mainUrl/category/horror" to "Horror",
        "$mainUrl/category/action" to "Action",
        "$mainUrl/category/mystery" to "Mystery",
        "$mainUrl/category/sci-fi" to "Sci-Fi"
    )

    private val jsonDoh = object : Dns {
        private val rawClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        override fun lookup(hostname: String): List<InetAddress> {
            if (!F1kPrefs.useDoh()) return Dns.SYSTEM.lookup(hostname)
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
                        val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("Answer") ?: return@use emptyList()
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
        val proxySpec = F1kPrefs.getString(F1kPrefs.KEY_PROXY_ADDR)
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
        val relay = F1kPrefs.getString(F1kPrefs.KEY_RELAY_URL)
        if (relay.isBlank() || !url.startsWith("http", true)) return url
        val sep = if (relay.contains("?") || relay.endsWith("=")) "" else "?url="
        return "$relay$sep${URLEncoder.encode(url, "UTF-8")}"
    }

    private suspend fun fetchHtml(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(relayUrl(url))
                .header("User-Agent", ua)
                .header("Referer", "$mainUrl/")
                .header("Accept", "text/html,application/xhtml+xml")
                .build()
            buildClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    F1kLog.error("HTTP", "${resp.code} -> $url")
                    return@use null
                }
                resp.body?.string()
            }
        }.onFailure { F1kLog.error("HTTP", "Lỗi mạng $url: ${it.message}") }.getOrNull()
    }

    private suspend fun fetchPlayerOption(ide: String, key: String, referer: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("action", "action_change_player_eroz")
                .add("ide", ide)
                .add("key", key)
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
                // film1k admin-ajax.php trả JSON kèm UTF-8 BOM
                val raw = resp.body?.string()?.removePrefix("\uFEFF")?.trim().orEmpty()
                val videoHtml = JSONObject(raw).optString("video")
                if (videoHtml.isBlank()) return@use null
                val src = Jsoup.parse(videoHtml).selectFirst("iframe")?.attr("src")?.trim().orEmpty()
                when {
                    src.startsWith("//") -> "https:$src"
                    src.startsWith("http", true) -> src
                    else -> null
                }
            }
        }.onFailure { F1kLog.log("AjaxErr", "ide=$ide key=$key: ${it.message}") }.getOrNull()
    }

    private fun extractYear(t: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").find(t)?.groupValues?.get(1)?.toIntOrNull()

    private fun cleanSubTitle(t: String): String =
        t.replace(Regex("""\s*[\(\[]?(?:19|20)\d{2}[\)\]]?.*$"""), "")
            .replace(Regex("""(?i)\b(full\s*movie|hd|uncut|unrated|1080p|720p|esub|eng\s*sub)\b"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun parseCards(doc: Document): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for (el in doc.select("article.loop-post")) {
            val a = el.selectFirst("a.film1k-card__link, a[href]") ?: continue
            val href = a.attr("href").trim().takeIf { it.startsWith("http") } ?: continue
            if (!seen.add(href)) continue
            val title = el.selectFirst("h2.film1k-card__title, h2, h3")?.text()?.trim()
                ?.ifBlank { a.attr("title").trim() }.orEmpty()
            if (title.isBlank()) continue
            val img = el.selectFirst("img")
            val poster = listOf("data-src", "data-lazy-src", "src")
                .firstNotNullOfOrNull { attr -> img?.attr(attr)?.takeIf { it.startsWith("http") } }
            out.add(
                newMovieSearchResponse(title, href, TvType.NSFW) {
                    this.posterUrl = poster
                    this.year = extractYear(title)
                }
            )
        }
        return out
    }

    private fun buildPageUrl(base: String, page: Int): String {
        if (page <= 1) return base
        val cleanBase = base.substringBefore("?").trimEnd('/')
        val query = base.substringAfter("?", "")
        return if (query.isNotBlank()) "$cleanBase/page/$page/?$query" else "$cleanBase/page/$page"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = buildPageUrl(request.data, page)
        val html = fetchHtml(url) ?: return newHomePageResponse(request.name, emptyList(), false)
        val doc = Jsoup.parse(html, url)
        val items = parseCards(doc)
        val hasNext = doc.selectFirst("a.next-pagin.page-numbers, link[rel=next]") != null
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=${URLEncoder.encode(query, "UTF-8")}"
        val html = fetchHtml(url) ?: return emptyList()
        return parseCards(Jsoup.parse(html, url))
    }

    private fun extractImdbId(doc: Document): String {
        doc.selectFirst("""a[href*="imdb.com/title/tt"]""")?.attr("href")?.let { href ->
            Regex("""tt\d{6,9}""").find(href)?.value?.let { return it }
        }
        val clean = doc.clone().apply { select("aside, footer, nav, script, style, .related, .widget").remove() }.html()
        return Regex("""tt\d{6,9}""").find(clean)?.value.orEmpty()
    }

    override suspend fun load(url: String): LoadResponse? {
        val html = fetchHtml(url) ?: return null
        val doc = Jsoup.parse(html, url)
        val title = doc.selectFirst("h1.title, h1")?.text()?.trim()
            ?.ifBlank { doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim() }
            ?: return null
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val plot = doc.selectFirst("meta[property=og:description], .Description p, .entry-content p")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
        val year = extractYear(title)
        val imdbId = extractImdbId(doc)
        val tags = doc.select("a[rel=tag], .genres a, .category a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val recs = parseCards(doc).filter { it.url != url }.take(12)

        val payload = JSONObject().apply {
            put("url", url); put("title", title); put("year", year ?: 0); put("imdbId", imdbId)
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

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffEmbed(embedUrl: String, referer: String, timeoutMs: Long = 14_000L): Pair<String, Map<String, String>>? {
        val act = CommonActivity.activity ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicReference(false)
                val wvRef = AtomicReference<WebView?>(null)
                val mediaRx = Regex("""\.(m3u8|mp4)(\?|$|#)""", RegexOption.IGNORE_CASE)
                val main = Handler(Looper.getMainLooper())

                fun finish(res: Pair<String, Map<String, String>>?) {
                    if (!done.compareAndSet(false, true)) return
                    main.post {
                        wvRef.get()?.let { wv ->
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.stopLoading(); wv.destroy()
                        }
                    }
                    if (cont.isActive) cont.resume(res)
                }

                main.post {
                    runCatching {
                        val wv = WebView(act).apply {
                            visibility = View.GONE
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            settings.userAgentString = ua
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                                    val u = request?.url?.toString().orEmpty()
                                    if (u.startsWith("http") && mediaRx.containsMatchIn(u) && blockedAds.none { u.contains(it, true) }) {
                                        val hdrs = LinkedHashMap<String, String>()
                                        hdrs["User-Agent"] = ua
                                        val ref = request?.requestHeaders?.get("Referer")?.takeIf { it.startsWith("http") } ?: embedUrl
                                        hdrs["Referer"] = ref
                                        finish(u to hdrs)
                                    }
                                    return null
                                }
                            }
                        }
                        wvRef.set(wv)
                        act.addContentView(wv, ViewGroup.LayoutParams(1, 1))
                        wv.loadUrl(embedUrl, mapOf("Referer" to referer, "User-Agent" to ua))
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
    ): Boolean {
        F1kLog.reset()
        val meta = runCatching { JSONObject(data) }.getOrNull()
        val pageUrl = meta?.optString("url")?.takeIf { it.startsWith("http") } ?: data
        F1kLog.log("Start", "loadLinks: $pageUrl")

        val html = fetchHtml(pageUrl) ?: return false
        val doc = Jsoup.parse(html, pageUrl)
        val pageTitle = meta?.optString("title")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1.title, h1")?.text()?.trim().orEmpty()
        val year = meta?.optInt("year", 0)?.takeIf { it > 1900 } ?: extractYear(pageTitle)
        val imdbId = meta?.optString("imdbId")?.takeIf { it.startsWith("tt") } ?: extractImdbId(doc)

        // 1. Phụ đề song song: OpenSubtitles + SubDL + Wyzie + SubtitleCat + Groq LLM (fallback GTX/MyMemory)
        val subCount = runCatching {
            withTimeoutOrNull(75_000L) {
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
        }.onFailure { F1kLog.error("Subs", it.message ?: "error") }.getOrDefault(0)

        // 2. Lấy tất cả các Option server qua admin-ajax.php (fallback iframe mặc định trên trang)
        val embeds = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        val seenEmbeds = Collections.synchronizedSet(HashSet<String>())
        val tabs = doc.select("ul.videos-ul-player a[data-ide][data-key]")
        tabs.amap { tab ->
            val ide = tab.attr("data-ide").trim()
            val key = tab.attr("data-key").trim()
            val label = tab.text().trim().ifBlank { "Option $key" }
            if (ide.isNotBlank() && key.isNotBlank()) {
                fetchPlayerOption(ide, key, pageUrl)?.let { u ->
                    if (seenEmbeds.add(u)) {
                        embeds.add(label to u)
                        F1kLog.log("Server", "$label -> $u")
                    }
                }
            }
        }
        for (ifr in doc.select("iframe[src], iframe[data-src]")) {
            val s = ifr.attr("src").ifBlank { ifr.attr("data-src") }.trim()
            val full = when { s.startsWith("//") -> "https:$s"; s.startsWith("http", true) -> s; else -> "" }
            if (full.isNotBlank() && blockedAds.none { full.contains(it, true) } && seenEmbeds.add(full)) {
                embeds.add("Default" to full)
            }
        }

        // 3. Giải nén từng embed bằng loadExtractor (VOE/HGCloud...) -> fallback WebView sniffer (Byse/Abyss...)
        val totalLinks = AtomicInteger(0)
        val seenUrls = Collections.synchronizedSet(HashSet<String>())
        val firstHls = AtomicReference<Pair<String, Map<String, String>>?>(null)

        for ((label, embUrl) in embeds) {
            val handled = runCatching {
                loadExtractor(embUrl, "$mainUrl/", subtitleCallback) { link ->
                    if (seenUrls.add(link.url)) {
                        totalLinks.incrementAndGet()
                        if (link.type == ExtractorLinkType.M3U8) {
                            firstHls.compareAndSet(null, link.url to link.headers.ifEmpty { mapOf("Referer" to embUrl, "User-Agent" to ua) })
                        }
                        callback.invoke(link)
                    }
                }
            }.getOrDefault(false)

            if (!handled && totalLinks.get() == 0) {
                F1kLog.log("Sniff", "$label -> $embUrl")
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
                }
            }
        }

        // 4. AutoSub AI khi bắt được HLS .m3u8 và chưa có phụ đề
        val hls = firstHls.get()
        val ctx = AutoSub.appContext ?: F1kPrefs.getAppContext()
        if (ctx != null && hls != null) {
            val key = pageUrl.substringBefore("?").trimEnd('/').substringAfterLast('/')
                .removeSuffix(".html").replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "f1k_movie" }
            AutoSub.cached(ctx, key).forEach { (code, label, bytes) ->
                subtitleCallback.invoke(SubtitleFile(label, LocalSubServer.publish("${key}_$code.srt", bytes)))
            }
            if (!AutoSub.isDone(ctx, key) && (AutoSub.ALWAYS_GENERATE || AutoSub.wasStarted(ctx, key) || subCount == 0)) {
                AutoSub.start(ctx, key, pageTitle, hls.first, hls.second)
            }
        }

        val count = totalLinks.get()
        F1kLog.log("Done", "Đã nạp $count link & $subCount phụ đề cho '$pageTitle'")
        return count > 0
    }
}
