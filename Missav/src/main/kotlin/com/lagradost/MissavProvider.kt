package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.nicehttp.NiceResponse
import org.jsoup.nodes.Element
import java.net.URLEncoder

class MissavProvider : MainAPI() {
    override var mainUrl = "https://missav.live"
    override var name = "Missav"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie)

    // Proxy phát video hiện có được giữ nguyên; chỉ bỏ chúng khỏi luồng tải danh sách.
    private val proxyList = listOf(
        ProxyConfig("CF-Worker", "https://damp-bonus-0ce1.nhinhthao6.workers.dev", ProxyType.REWRITE),
        ProxyConfig("CorsProxy", "https://corsproxy.io/?", ProxyType.PREFIX),
        ProxyConfig("AllOrigins", "https://api.allorigins.win/raw?url=", ProxyType.PREFIX)
    )

    data class ProxyConfig(val name: String, val baseUrl: String, val type: ProxyType)
    enum class ProxyType { REWRITE, PREFIX }

    private fun proxify(url: String, proxy: ProxyConfig): String {
        val absolute = when {
            url.startsWith("http", ignoreCase = true) -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$mainUrl$url"
            else -> "$mainUrl/$url"
        }
        return when (proxy.type) {
            ProxyType.REWRITE -> absolute.replace(mainUrl, proxy.baseUrl)
            ProxyType.PREFIX -> "${proxy.baseUrl}${URLEncoder.encode(absolute, "UTF-8")}"
        }
    }

    // Các host thay thế cùng hệ thống MissAV. Không dùng proxy công cộng:
    // chúng thường bị Cloudflare chặn và làm sai Host/Referer của yêu cầu.
    private val siteHosts = listOf(
        "https://missav.live",
        "https://missav.ai",
        "https://missav.ws"
    )

    private val cfBypass = CloudflareKiller()

    private fun absoluteUrl(path: String, host: String = mainUrl): String = when {
        path.startsWith("https://", ignoreCase = true) || path.startsWith("http://", ignoreCase = true) -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> host + path
        else -> "$host/$path"
    }

    // Ưu tiên HTTP trực tiếp trên host người dùng đang dùng; sau đó thử CF
    // interceptor và các mirror cùng hệ thống. Không dùng corsproxy/worker.
    private suspend fun fetchSmart(path: String): NiceResponse? {
        val primaryUrl = absoluteUrl(path)

        try {
            MissavLogger.logAndCopy("Fetch", "Direct request: $primaryUrl")
            val response = app.get(primaryUrl, headers = getBrowserHeaders(), timeout = 15)
            if (response.isSuccessful) {
                MissavLogger.logAndCopy("Fetch", "Direct OK: HTTP ${response.code}")
                return response
            }
            MissavLogger.logAndCopy(
                "Fetch",
                "Direct HTTP ${response.code} | server=${response.headers["server"] ?: "unknown"}"
            )
        } catch (e: Exception) {
            MissavLogger.logAndCopy("Fetch", "Direct exception: ${e.javaClass.simpleName} - ${e.message}")
        }

        try {
            MissavLogger.logAndCopy("Fetch", "Thử CloudflareKiller: $primaryUrl")
            val response = app.get(primaryUrl, interceptor = cfBypass, timeout = 18)
            if (response.isSuccessful) {
                MissavLogger.logAndCopy("Fetch", "CloudflareKiller OK: HTTP ${response.code}")
                return response
            }
            MissavLogger.logAndCopy(
                "Fetch",
                "CloudflareKiller HTTP ${response.code} | server=${response.headers["server"] ?: "unknown"}"
            )
        } catch (e: Exception) {
            MissavLogger.logAndCopy("Fetch", "CloudflareKiller exception: ${e.javaClass.simpleName} - ${e.message}")
        }

        for (host in siteHosts.filterNot { it == mainUrl }) {
            val url = absoluteUrl(path, host)
            try {
                MissavLogger.logAndCopy("Fetch", "Thử mirror trực tiếp: $url")
                val response = app.get(url, headers = getBrowserHeaders(), timeout = 12)
                if (response.isSuccessful) {
                    MissavLogger.logAndCopy("Fetch", "Mirror OK: $host (HTTP ${response.code})")
                    return response
                }
                MissavLogger.logAndCopy(
                    "Fetch",
                    "Mirror HTTP ${response.code} | host=$host | server=${response.headers["server"] ?: "unknown"}"
                )
            } catch (e: Exception) {
                MissavLogger.logAndCopy("Fetch", "Mirror exception $host: ${e.javaClass.simpleName} - ${e.message}")
            }
        }
        return null
    }

    private fun getBrowserHeaders(): Map<String, String> = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8",
        "Sec-Ch-Ua" to "\"Chromium\";v=\"124\", \"Google Chrome\";v=\"124\", \"Not-A.Brand\";v=\"99\"",
        "Sec-Ch-Ua-Mobile" to "?0",
        "Sec-Ch-Ua-Platform" to "\"Windows\""
    )

    private fun getSafePoster(element: Element): String? {
        val image = element.selectFirst("img")
        val raw = image?.attr("data-src").orEmpty().ifBlank { image?.attr("src").orEmpty() }
        return when {
            raw.startsWith("http", ignoreCase = true) -> raw
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "$mainUrl$raw"
            else -> null
        }
    }

    private fun parseVideoCards(document: org.jsoup.nodes.Document): List<SearchResponse> {
        // Current MissAV listing markup uses .thumbnail cards with title links
        // in .text-secondary and lazy-loaded poster images.
        return document.select(".thumbnail").mapNotNull { element: Element ->
            val titleLink = element.selectFirst("a.text-secondary")
                ?: element.selectFirst("a[href]")
            val title = titleLink?.text()?.trim().orEmpty()
            val href = titleLink?.attr("href").orEmpty()
            val safePoster = getSafePoster(element)

            if (title.isNotBlank() && href.isNotBlank()) {
                val absoluteVideoUrl = when {
                    href.startsWith("http", ignoreCase = true) -> href
                    href.startsWith("//") -> "https:$href"
                    href.startsWith("/") -> "$mainUrl$href"
                    else -> "$mainUrl/$href"
                }
                newMovieSearchResponse(name = title, url = absoluteVideoUrl, type = TvType.Movie) {
                    this.posterUrl = safePoster
                }
            } else null
        }.distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // MissAV uses /en/new and query-string pagination; /new/page/{n} is invalid.
        val pagePath = if (page <= 1) "/en/new" else "/en/new?page=$page"
        MissavLogger.logAndCopy("MainPage", "Loading page $page | URL: $mainUrl$pagePath")

        val response = fetchSmart(pagePath) ?: return newHomePageResponse(emptyList())
        val items = parseVideoCards(response.document)

        MissavLogger.logAndCopy("MainPage", "Parsed ${items.size} videos from page $page")
        return newHomePageResponse(
            listOf(HomePageList("Mới cập nhật", items)),
            items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        MissavLogger.logAndCopy("Search", "Searching: $query")
        val encodedQuery = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val response = fetchSmart("/en/search/$encodedQuery") ?: return emptyList()
        val results = parseVideoCards(response.document)
        MissavLogger.logAndCopy("Search", "Parsed ${results.size} search results")
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        MissavLogger.logAndCopy("Load", "Loading URL: $url")
        val response = fetchSmart(url) ?: throw ErrorLoadingException("Không thể tải thông tin phim (Timeout/Block)")
        val document = response.document
        
        val title = document.select("h1, div.video-title").text().trim()
        val rawPoster = document.select("meta[property='og:image']").attr("content")
        val safePoster = rawPoster.takeIf { it.startsWith("http", ignoreCase = true) }
        val description = document.select("div.video-description, div.text-secondary").text().trim()
        
        return newMovieLoadResponse(name = title, url = url, type = TvType.Movie, dataUrl = decodeHashIfNeeded(document.html())) {
            this.posterUrl = safePoster
            this.plot = description
            this.tags = document.select("div.tags > a, span.badge").map { el: Element -> el.text() }
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        MissavLogger.logAndCopy("LoadLinks", "Processing data")
        val videoProxy = proxyList.first() 
        
        val fallbackLinks = extractAllVideoUrls(data)
        for ((index, link) in fallbackLinks.withIndex()) {
            val isM3u8 = link.contains(".m3u8")
            callback(newExtractorLink(
                source = "Missav Server ${index + 1}", 
                name = "Server ${index + 1} ${if (isM3u8) "(HLS)" else "(MP4)"}", 
                url = proxify(link, videoProxy), 
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = mainUrl
                this.quality = Qualities.Unknown.value
                this.headers = mapOf("Referer" to mainUrl)
            })
        }
        return true
    }

    private fun decodeHashIfNeeded(html: String): String {
        try {
            val regex = Regex("""var\s+(?:videoData|player_config|source)\s*=\s*["']([^"']+)["']""")
            regex.find(html)?.let { return String(android.util.Base64.decode(it.groupValues[1], android.util.Base64.DEFAULT)) }
        } catch (e: Exception) { /* Ignore */ }
        return html
    }

    private fun extractAllVideoUrls(html: String): List<String> {
        return Regex("""(https?://[^"'\s]+\.(?:m3u8|mp4|ts|mpd|jpg|png)[^"'\s]*)""")
            .findAll(html)
            .map { match: MatchResult -> match.groupValues[1] }
            .distinct()
            .toList()
    }
}
