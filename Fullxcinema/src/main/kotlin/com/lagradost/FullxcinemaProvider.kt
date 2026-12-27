package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class FullxcinemaProvider : MainAPI() {
    override var mainUrl = "https://fullxcinema.com"
    override var name = "FullXCinema"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.NSFW)

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
    private val blockedAds = listOf("magsrv.com", "exoclick", "tsyndicate", "realsrv", "doubleclick", "juicyads", "popads")
    private val dohCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Mới nhất",
        "$mainUrl/?filter=most-viewed" to "Xem nhiều nhất",
        "$mainUrl/?filter=popular" to "Phổ biến",
        "$mainUrl/?filter=longest" to "Thời lượng dài",
        "$mainUrl/category/nude-movies/" to "Nude Movies",
        "$mainUrl/category/celebrity-porn-movies/" to "Celebrity Movies",
        "$mainUrl/category/porn-movies-online/" to "Full Movies Online"
    )

    // DoH thuần (không cần thư viện ngoài) vượt chặn DNS của nhà mạng
    private val jsonDoh = object : Dns {
        private val rawClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        override fun lookup(hostname: String): List<InetAddress> {
            if (!FxcPrefs.useDoh()) return Dns.SYSTEM.lookup(hostname)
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
        val proxySpec = FxcPrefs.getString(FxcPrefs.KEY_PROXY_ADDR)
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

    private suspend fun fetchHtml(url: String): String? = withContext(Dispatchers.IO) {
        val relay = FxcPrefs.getString(FxcPrefs.KEY_RELAY_URL)
        val target = if (relay.isNotBlank() && url.startsWith("http", true)) {
            val sep = if (relay.contains("?") || relay.endsWith("=")) "" else "?url="
            "$relay$sep${URLEncoder.encode(url, "UTF-8")}"
        } else url
        runCatching {
            val req = Request.Builder()
                .url(target)
                .header("User-Agent", ua)
                .header("Referer", "$mainUrl/")
                .header("Accept", "text/html,application/xhtml+xml")
                .build()
            buildClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    FxcLog.error("HTTP", "${resp.code} -> $url")
                    return@use null
                }
                resp.body?.string()
            }
        }.onFailure {
            FxcLog.error("HTTP", "Lỗi mạng $url: ${it.message}")
        }.getOrNull()
    }

    private fun extractYear(t: String): Int? =
        Regex("""\b((?:19|20)\d{2})\b""").find(t)?.groupValues?.get(1)?.toIntOrNull()

    private fun cleanSubTitle(t: String): String =
        t.replace(Regex("""\s*[\(\[]?(?:19|20)\d{2}[\)\]]?.*$"""), "")
            .replace(Regex("""(?i)\b(full\s*movie|hd|uncut|unrated|1080p|720p)\b"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun parseCards(doc: Document): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for (el in doc.select("article.loop-video, article.thumb-block")) {
            val a = el.selectFirst("a[href]") ?: continue
            val href = a.attr("href").trim().takeIf { it.startsWith("http") } ?: continue
            if (!seen.add(href)) continue
            val img = el.selectFirst("img")
            val title = a.attr("title").ifBlank { img?.attr("alt").orEmpty() }
                .ifBlank { el.selectFirst("header, .entry-header")?.text().orEmpty() }.trim()
            if (title.isBlank()) continue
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
        return "$cleanBase/page/$page/" + if (query.isNotBlank()) "?$query" else ""
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = buildPageUrl(request.data, page)
        val html = fetchHtml(url) ?: return newHomePageResponse(request.name, emptyList(), false)
        val doc = Jsoup.parse(html, url)
        val items = parseCards(doc)
        val hasNext = doc.selectFirst(".pagination a.next, link[rel=next], a.next.page-numbers") != null
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=${URLEncoder.encode(query, "UTF-8")}"
        val html = fetchHtml(url) ?: return emptyList()
        return parseCards(Jsoup.parse(html, url))
    }

    override suspend fun load(url: String): LoadResponse? {
        val html = fetchHtml(url) ?: return null
        val doc = Jsoup.parse(html, url)
        val title = doc.selectFirst("h1.entry-title, h1")?.text()?.trim()
            ?.ifBlank { doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim() }
            ?: return null
        val poster = doc.selectFirst("meta[itemprop=thumbnailUrl], meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val plot = doc.selectFirst("meta[property=og:description], meta[name=description]")?.attr("content")?.trim()
        val year = extractYear(title)
        val cleanHtml = doc.clone().apply { select("aside, footer, nav, script, style, .related, .related-videos, .widget").remove() }.html()
        val imdbId = Regex("""tt\d{6,9}""").find(cleanHtml)?.value.orEmpty()
        val tmdbId = Regex("""themoviedb\.org/movie/(\d+)""").find(cleanHtml)?.groupValues?.get(1).orEmpty()
        val tags = doc.select("a[rel=tag], .video-tags a, .categories a").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val recs = parseCards(doc).filter { it.url != url }.take(12)

        val payload = JSONObject().apply {
            put("url", url); put("title", title); put("year", year ?: 0); put("imdbId", imdbId); put("tmdbId", tmdbId)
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        FxcLog.reset()
        val meta = runCatching { JSONObject(data) }.getOrNull()
        val pageUrl = meta?.optString("url")?.takeIf { it.startsWith("http") } ?: data
        FxcLog.log("Start", "loadLinks: $pageUrl")

        val html = fetchHtml(pageUrl) ?: return false
        val doc = Jsoup.parse(html, pageUrl)
        val pageTitle = meta?.optString("title")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1.entry-title, h1")?.text()?.trim().orEmpty()
        val year = meta?.optInt("year", 0)?.takeIf { it > 1900 } ?: extractYear(pageTitle)
        val cleanHtml = doc.clone().apply { select("aside, footer, nav, script, style, .related, .related-videos, .widget").remove() }.html()
        val imdbId = meta?.optString("imdbId")?.takeIf { it.startsWith("tt") } ?: Regex("""tt\d{6,9}""").find(cleanHtml)?.value.orEmpty()
        val tmdbId = meta?.optString("tmdbId")?.takeIf { it.isNotBlank() } ?: Regex("""themoviedb\.org/movie/(\d+)""").find(cleanHtml)?.groupValues?.get(1)

        // 1. Phụ đề song song: OpenSubtitles + SubDL + Wyzie + SubtitleCat + Groq LLM (fallback GTX/MyMemory)
        val subCount = runCatching {
            withTimeoutOrNull(75_000L) {
                SubtitleFetcher.fetch(
                    SubtitleFetcher.Query(
                        imdbId = imdbId.takeIf { it.isNotBlank() },
                        tmdbId = tmdbId,
                        title = cleanSubTitle(pageTitle),
                        year = year,
                        season = null,
                        episode = null,
                        isSeries = false
                    ),
                    subtitleCallback
                )
            } ?: 0
        }.onFailure { FxcLog.error("Subs", it.message ?: "error") }.getOrDefault(0)

        // 2. Bắt nguồn MP4 / HLS từ meta itemprop, iframe[srcdoc], <video>/<source>
        val seen = HashSet<String>()
        val firstHls = AtomicReference<String?>(null)
        val mediaHeaders = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/")
        val mediaRegex = Regex("""https?://[^\s"'<>\\]+?\.(?:mp4|m3u8|webm)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

        suspend fun emitMedia(raw: String, label: String) {
            val u = raw.replace("\\/", "/").replace("&amp;", "&").trim()
            if (!u.startsWith("http", true) || blockedAds.any { u.contains(it, true) }) return
            if (!seen.add(u)) return
            val isM3u8 = u.contains(".m3u8", true)
            if (isM3u8) firstHls.compareAndSet(null, u)
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = if (isM3u8) "$label • HLS" else "$label • MP4",
                    url = u,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.P720.value
                    this.headers = mediaHeaders
                }
            )
            FxcLog.log("StreamOK", "$label -> $u")
        }

        // a) meta[itemprop=contentURL]
        for (m in doc.select("meta[itemprop=contentURL], meta[itemprop=contentUrl]")) {
            val u = m.attr("content").trim()
            if (u.startsWith("http")) emitMedia(u, "FullXCinema")
        }

        // b) iframe[srcdoc] (RetroTube WP-Script player)
        for (ifr in doc.select("div.responsive-player iframe[srcdoc], iframe[srcdoc]")) {
            val srcdoc = ifr.attr("srcdoc")
            for (hit in mediaRegex.findAll(srcdoc)) emitMedia(hit.value, "FullXCinema Player")
        }

        // c) <source> / <video> / <track>
        var embeddedSubs = 0
        for (el in doc.select("video source[src], video[src]")) emitMedia(el.attr("src"), "FullXCinema HTML5")
        for (tr in doc.select("track[src]")) {
            val s = tr.attr("src").trim()
            if (s.startsWith("http")) {
                subtitleCallback.invoke(SubtitleFile("Site • ${tr.attr("label").ifBlank { "Sub" }}", s))
                embeddedSubs++
            }
        }

        // d) iframe ngoài (nếu có)
        if (seen.isEmpty()) {
            for (ifr in doc.select("div.responsive-player iframe[src]")) {
                val s = ifr.attr("abs:src").ifBlank { ifr.attr("src") }.trim()
                if (!s.startsWith("http") || blockedAds.any { s.contains(it, true) }) continue
                if (loadExtractor(s, pageUrl, subtitleCallback, callback)) {
                    seen.add(s)
                    break
                }
            }
        }

        // 3. AutoSub AI (chỉ chạy nếu bắt được luồng HLS .m3u8 và chưa có phụ đề)
        val hlsUrl = firstHls.get()
        val ctx = AutoSub.appContext ?: FxcPrefs.getAppContext()
        if (ctx != null && hlsUrl != null) {
            val key = pageUrl.substringBefore("?").trimEnd('/').substringAfterLast('/')
                .replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "fxc_movie" }
            AutoSub.cached(ctx, key).forEach { (code, label, bytes) ->
                subtitleCallback.invoke(SubtitleFile(label, LocalSubServer.publish("${key}_$code.srt", bytes)))
            }
            if (!AutoSub.isDone(ctx, key) && (AutoSub.ALWAYS_GENERATE || AutoSub.wasStarted(ctx, key) || (subCount + embeddedSubs) == 0)) {
                AutoSub.start(ctx, key, pageTitle, hlsUrl, mediaHeaders)
            }
        }

        FxcLog.log("Done", "Tìm thấy ${seen.size} link & $subCount phụ đề cho '$pageTitle'")
        return seen.isNotEmpty()
    }
}
