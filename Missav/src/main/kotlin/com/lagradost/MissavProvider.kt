package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.nicehttp.NiceResponse // ✅ ĐÃ THÊM IMPORT
import org.jsoup.nodes.Element
import java.net.URLEncoder

class MissavProvider : MainAPI() {
    override var mainUrl = "https://missav.live"
    override var name = "Missav"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie)

    private val proxyList = listOf(
        ProxyConfig("CF-Worker", "https://damp-bonus-0ce1.nhinhthao6.workers.dev", ProxyType.REWRITE),
        ProxyConfig("CorsProxy", "https://corsproxy.io/?", ProxyType.PREFIX),
        ProxyConfig("AllOrigins", "https://api.allorigins.win/raw?url=", ProxyType.PREFIX)
    )
    
    private val cfBypass = CloudflareKiller()
    private var workingProxy: ProxyConfig? = null

    data class ProxyConfig(val name: String, val baseUrl: String, val type: ProxyType)
    enum class ProxyType { REWRITE, PREFIX }

    private fun proxify(url: String, proxy: ProxyConfig): String {
        val absoluteUrl = when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$mainUrl$url"
            else -> "$mainUrl/$url"
        }
        return when (proxy.type) {
            ProxyType.REWRITE -> absoluteUrl.replace(mainUrl, proxy.baseUrl)
            ProxyType.PREFIX -> "${proxy.baseUrl}${URLEncoder.encode(absoluteUrl, "UTF-8")}"
        }
    }

    // ✅ FIX 1: Đổi kiểu trả về thành NiceResponse?
    private suspend fun fetchSmart(path: String): NiceResponse? {
        val urlsToTry = mutableListOf<String>()
        workingProxy?.let { urlsToTry.add(proxify(path, it)) }
        proxyList.forEach { urlsToTry.add(proxify(path, it)) }
        urlsToTry.add(if (path.startsWith("http")) path else "$mainUrl$path")

        for (url in urlsToTry.distinct()) {
            MissavLogger.logAndCopy("Fetch", "Đang thử URL: $url")
            try {
                val response = app.get(url, headers = getBrowserHeaders(), timeout = 30)
                
                if (response.isSuccessful) {
                    MissavLogger.logAndCopy("Fetch", "✅ Thành công (200 OK)")
                    proxyList.find { url.contains(it.baseUrl) }?.let { workingProxy = it }
                    return response
                } else {
                    MissavLogger.logAndCopy("Fetch", "❌ Lỗi HTTP Code: ${response.code}")
                }
            } catch (e: Exception) {
                MissavLogger.logAndCopy("Fetch", "⚠️ Exception: ${e.javaClass.simpleName} - ${e.message}")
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
        val raw = element.select("img").attr("data-src").ifBlank { element.select("img").attr("src") }
        return raw.takeIf { it.startsWith("http", ignoreCase = true) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        MissavLogger.logAndCopy("MainPage", "Loading page $page")
        val response = fetchSmart("/new/page/$page") ?: return newHomePageResponse(emptyList())
        
        // Giờ đây response.document đã được trình biên dịch hiểu rõ
        val document = response.document
        val items = document.select("div.grid.grid-cols-2 > div, div.video-list > div").mapNotNull { element: Element ->
            val title = element.select("a.text-secondary, a.title, h2").text().trim()
            val href = element.select("a").attr("href")
            val safePoster = getSafePoster(element)
            
            if (title.isNotBlank() && href.isNotBlank()) {
                newMovieSearchResponse(name = title, url = href, type = TvType.Movie) {
                    this.posterUrl = safePoster
                }
            } else null
        }
        
        return newHomePageResponse(listOf(HomePageList("Mới cập nhật", items)), items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        MissavLogger.logAndCopy("Search", "Searching: $query")
        val response = fetchSmart("/search/${URLEncoder.encode(query, "UTF-8")}") ?: return emptyList()
        
        return response.document.select("div.grid.grid-cols-2 > div, div.video-list > div").mapNotNull { element: Element ->
            val title = element.select("a.text-secondary, a.title, h2").text().trim()
            val href = element.select("a").attr("href")
            val safePoster = getSafePoster(element)
            
            if (title.isNotBlank() && href.isNotBlank()) {
                newMovieSearchResponse(name = title, url = href, type = TvType.Movie) {
                    this.posterUrl = safePoster
                }
            } else null
        }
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
            // ✅ FIX 2: Ép kiểu tường minh cho 'el' để tránh lỗi "Cannot infer type"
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
        // ✅ FIX 3: Ép kiểu tường minh cho 'match' (MatchResult)
        return Regex("""(https?://[^"'\s]+\.(?:m3u8|mp4|ts|mpd|jpg|png)[^"'\s]*)""")
            .findAll(html)
            .map { match: MatchResult -> match.groupValues[1] }
            .distinct()
            .toList()
    }
}
