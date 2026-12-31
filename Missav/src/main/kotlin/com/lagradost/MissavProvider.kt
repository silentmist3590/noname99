package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareKiller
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
        ProxyConfig("CorsProxy.io", "https://corsproxy.io/?", ProxyType.PREFIX),
        ProxyConfig("AllOrigins", "https://api.allorigins.win/raw?url=", ProxyType.PREFIX)
    )
    
    private val cfBypass = CloudflareKiller()
    private var workingProxy: ProxyConfig? = null

    data class ProxyConfig(val name: String, val baseUrl: String, val type: ProxyType)
    enum class ProxyType { REWRITE, PREFIX }

    private fun proxify(url: String, proxy: ProxyConfig): String {
        val absoluteUrl = when {
            url.startsWith("http") -> url
            url.startsWith("/") -> "$mainUrl$url"
            else -> "$mainUrl/$url"
        }
        return when (proxy.type) {
            ProxyType.REWRITE -> absoluteUrl.replace(mainUrl, proxy.baseUrl)
            ProxyType.PREFIX -> "${proxy.baseUrl}${URLEncoder.encode(absoluteUrl, "UTF-8")}"
        }
    }

    private suspend fun fetchSmart(path: String) = runCatching {
        workingProxy?.let { proxy ->
            val url = proxify(path, proxy)
            val response = app.get(url, headers = getBrowserHeaders())
            if (response.code == 200 && !response.text.contains("BLOCKED_BY_WAF")) return@runCatching response
        }
        
        for (proxy in proxyList) {
            val url = proxify(path, proxy)
            val response = app.get(url, headers = getBrowserHeaders(), timeout = 10)
            if (response.code == 200 && !response.text.contains("BLOCKED_BY_WAF")) {
                workingProxy = proxy
                return@runCatching response
            }
        }
        
        app.get(if (path.startsWith("http")) path else "$mainUrl$path", headers = getBrowserHeaders(), interceptor = cfBypass)
    }.getOrThrow()

    private fun getBrowserHeaders(): Map<String, String> = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        MissavLogger.logAndCopy("MainPage", "Loading page $page")
        val document = fetchSmart("/new/page/$page").document
        
        val items = document.select("div.grid.grid-cols-2 > div, div.video-list > div").mapNotNull { element: Element ->
            val title = element.select("a.text-secondary, a.title, h2").text().trim()
            val href = element.select("a").attr("href")
            val poster = element.select("img").attr("data-src").ifBlank { element.select("img").attr("src") }
            
            if (title.isNotBlank() && href.isNotBlank()) {
                // SỬ DỤNG TRỰC TIẾP DATA CLASS MovieSearchResponse (Chuẩn API 4.5.2)
                MovieSearchResponse(
                    name = title,
                    url = href,
                    apiName = this.name,
                    type = TvType.Movie,
                    posterUrl = poster
                )
            } else null
        }
        
        return newHomePageResponse(
            list = listOf(HomePageList("Mới cập nhật", items)),
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        MissavLogger.logAndCopy("Search", "Searching: $query")
        val document = fetchSmart("/search/${URLEncoder.encode(query, "UTF-8")}").document
        
        return document.select("div.grid.grid-cols-2 > div, div.video-list > div").mapNotNull { element: Element ->
            val title = element.select("a.text-secondary, a.title, h2").text().trim()
            val href = element.select("a").attr("href")
            if (title.isNotBlank() && href.isNotBlank()) {
                MovieSearchResponse(
                    name = title,
                    url = href,
                    apiName = this.name,
                    type = TvType.Movie
                )
            } else null
        }
    }

    override suspend fun load(url: String): LoadResponse {
        MissavLogger.logAndCopy("Load", "Loading URL: $url")
        val document = fetchSmart(url).document
        
        val title = document.select("h1, div.video-title").text().trim()
        val poster = document.select("meta[property='og:image']").attr("content")
        val description = document.select("div.video-description, div.text-secondary").text().trim()
        
        return newMovieLoadResponse(name = title, url = url, type = TvType.Movie, dataUrl = decodeHashIfNeeded(document.html())) {
            this.posterUrl = poster
            this.plot = description
            this.tags = document.select("div.tags > a, span.badge").map { el -> el.text() }
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        MissavLogger.logAndCopy("LoadLinks", "Processing data")
        val videoProxy = proxyList.first() 
        
        val url1 = extractVideoUrl(data, "server1")
        if (url1 != null) {
            // SỬ DỤNG newExtractorLink VÀ ExtractorLinkType (Chuẩn API 4.5.2)
            callback(newExtractorLink(
                source = "Missav Server 1", 
                name = "Server 1 - 1080p (HLS)", 
                url = proxify(url1, videoProxy), 
                type = ExtractorLinkType.M3U8, // Thay thế cho isM3u8 = true
                referer = mainUrl, 
                quality = Qualities.P1080.value, 
                headers = getBrowserHeaders() + mapOf("Referer" to mainUrl, "Origin" to mainUrl)
            ))
        }

        val url2 = extractVideoUrl(data, "server2")
        if (url2 != null) {
            callback(newExtractorLink(
                source = "Missav Server 2", 
                name = "Server 2 - 720p (MP4)", 
                url = proxify(url2, videoProxy), 
                type = ExtractorLinkType.VIDEO, // Thay thế cho isM3u8 = false
                referer = mainUrl, 
                quality = Qualities.P720.value, 
                headers = mapOf("Referer" to mainUrl)
            ))
        }

        // Fallback quét link an toàn
        extractAllVideoUrls(data).forEachIndexed { index, link ->
            val isM3u8 = link.contains(".m3u8")
            callback(newExtractorLink(
                source = "Missav Fallback ${index + 1}", 
                name = "Fallback ${index + 1}", 
                url = proxify(link, videoProxy), 
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                referer = mainUrl, 
                quality = Qualities.Unknown.value, 
                headers = mapOf("Referer" to mainUrl)
            ))
        }
        return true
    }

    private fun decodeHashIfNeeded(html: String): String {
        try {
            val regex = Regex("""var\s+(?:videoData|player_config|source)\s*=\s*["']([^"']+)["']""")
            val match = regex.find(html)
            if (match != null) {
                return String(android.util.Base64.decode(match.groupValues[1], android.util.Base64.DEFAULT))
            }
        } catch (e: Exception) { 
            MissavLogger.logAndCopy("Decode", "Error: ${e.message}") 
        }
        return html
    }

    private fun extractVideoUrl(html: String, serverId: String): String? {
        return Regex("""${serverId}_url\s*=\s*["']([^"'\s]+\.(?:m3u8|mp4|ts|mpd|jpg|png)[^"'\s]*)["']""").find(html)?.groupValues?.get(1)
    }

    private fun extractAllVideoUrls(html: String): List<String> {
        // Quét có phạm vi, khử trùng URL bằng distinct() theo chuẩn Knowledge Base
        return Regex("""(https?://[^"'\s]+\.(?:m3u8|mp4|ts|mpd|jpg|png)[^"'\s]*)""")
            .findAll(html)
            .map { match -> match.groupValues[1] }
            .distinct()
            .toList()
    }
}
