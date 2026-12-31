package com.silentmist.noname99.missav

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import java.net.URLEncoder

class MissavProvider : MainAPI() {
    override var mainUrl = "https://missav.live"
    override var name = "Missav"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie)

    // --- DANH SÁCH PROXY (Sắp xếp theo độ ưu tiên) ---
    // Plugin sẽ thử lần lượt, cái nào hoạt động thì dùng
    private val proxyList = listOf(
        // 1. Cloudflare Worker của bạn (nhanh nhất, ưu tiên số 1)
        ProxyConfig("CF-Worker", "https://damp-bonus-0ce1.nhinhthao6.workers.dev", ProxyType.REWRITE),
        
        // 2. corsproxy.io (dịch vụ miễn phí, ít bị ISP chặn)
        ProxyConfig("CorsProxy.io", "https://corsproxy.io/?", ProxyType.PREFIX),
        
        // 3. allorigins.win (dịch vụ miễn phí khác)
        ProxyConfig("AllOrigins", "https://api.allorigins.win/raw?url=", ProxyType.PREFIX),
        
        // 4. Codetabs proxy
        ProxyConfig("CodeTabs", "https://api.codetabs.com/v1/proxy?quest=", ProxyType.PREFIX)
    )
    
    private val cfBypass = CloudflareKiller()
    
    // Lưu proxy đang hoạt động để không phải thử lại từ đầu (tiết kiệm RAM & thời gian)
    private var workingProxy: ProxyConfig? = null

    // --- CẤU HÌNH PROXY ---
    data class ProxyConfig(
        val name: String,
        val baseUrl: String,
        val type: ProxyType
    )
    
    enum class ProxyType {
        REWRITE, // Worker tự rewrite URL trong HTML (như CF Worker của bạn)
        PREFIX   // Chỉ cần ghép URL vào sau prefix
    }

    // --- HÀM PROXY THÔNG MINH ---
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

    // --- HÀM FETCH VỚI MULTI-FALLBACK ---
    private suspend fun fetchSmart(path: String): Response {
        // Nếu đã tìm được proxy hoạt động → dùng luôn (tiết kiệm thời gian)
        workingProxy?.let { proxy ->
            MissavLogger.logAndCopy("Fetch", "Using cached working proxy: ${proxy.name}")
            try {
                val url = proxify(path, proxy)
                val response = app.get(url, headers = getBrowserHeaders())
                if (response.code == 200 && !response.text.contains("BLOCKED_BY_WAF")) {
                    return response
                }
            } catch (e: Exception) {
                MissavLogger.logAndCopy("Fetch", "Cached proxy failed: ${e.message}")
                workingProxy = null
            }
        }
        
        // Thử lần lượt từng proxy
        for (proxy in proxyList) {
            try {
                MissavLogger.logAndCopy("Fetch", "Trying proxy: ${proxy.name}")
                val url = proxify(path, proxy)
                val response = app.get(url, headers = getBrowserHeaders(), timeout = 10)
                
                if (response.code == 200 && !response.text.contains("BLOCKED_BY_WAF")) {
                    MissavLogger.logAndCopy("Fetch", "✅ Proxy ${proxy.name} is working!")
                    workingProxy = proxy // Lưu lại để dùng lần sau
                    return response
                } else {
                    MissavLogger.logAndCopy("Fetch", "❌ Proxy ${proxy.name} returned ${response.code}")
                }
            } catch (e: Exception) {
                MissavLogger.logAndCopy("Fetch", "❌ Proxy ${proxy.name} error: ${e.message}")
            }
        }
        
        // Fallback cuối cùng: Fetch trực tiếp (phòng khi ISP bỏ chặn tạm thời)
        MissavLogger.logAndCopy("Fetch", "⚠️ All proxies failed! Trying direct fetch...")
        return app.get(
            if (path.startsWith("http")) path else "$mainUrl$path",
            headers = getBrowserHeaders(),
            interceptor = cfBypass
        )
    }

    private fun getBrowserHeaders(): Map<String, String> = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        MissavLogger.logAndCopy("MainPage", "Loading page $page")
        try {
            val document = fetchSmart("/new/page/$page").document
            
            val items = document.select("div.grid.grid-cols-2 > div, div.video-list > div").mapNotNull { element ->
                val title = element.select("a.text-secondary, a.title, h2").text().trim()
                val href = element.select("a").attr("href")
                val poster = element.select("img").attr("data-src").ifBlank { element.select("img").attr("src") }
                
                if (title.isNotBlank() && href.isNotBlank()) {
                    newSearchResponse(
                        name = title,
                        url = href,
                        type = TvType.Movie,
                        posterUrl = poster
                    )
                } else null
            }
            
            return newHomePageResponse(
                list = HomePageList("Mới cập nhật", items, isPaginated = true),
                hasNext = items.isNotEmpty()
            )
        } catch (e: Exception) {
            MissavLogger.logAndCopy("MainPage", "Error: ${e.message}")
            throw e
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        MissavLogger.logAndCopy("Search", "Searching for: $query")
        val document = fetchSmart("/search/${URLEncoder.encode(query, "UTF-8")}").document
        
        return document.select("div.grid.grid-cols-2 > div, div.video-list > div").mapNotNull { element ->
            val title = element.select("a.text-secondary, a.title, h2").text().trim()
            val href = element.select("a").attr("href")
            if (title.isNotBlank() && href.isNotBlank()) {
                newSearchResponse(name = title, url = href, type = TvType.Movie)
            } else null
        }
    }

    override suspend fun load(url: String): LoadResponse {
        MissavLogger.logAndCopy("Load", "Loading URL: $url")
        val document = fetchSmart(url).document
        
        val title = document.select("h1, div.video-title").text().trim()
        val poster = document.select("meta[property='og:image']").attr("content")
        val description = document.select("div.video-description, div.text-secondary").text().trim()
        
        val processedData = decodeHashIfNeeded(document.html())

        return newMovieLoadResponse(
            name = title,
            url = url,
            type = TvType.Movie,
            dataUrl = processedData
        ) {
            this.posterUrl = poster
            this.plot = description
            this.tags = document.select("div.tags > a, span.badge").map { it.text() }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        MissavLogger.logAndCopy("LoadLinks", "Processing data length: ${data.length}")
        
        // ⚠️ QUAN TRỌNG: Link video BẮT BUỘC phải qua Cloudflare Worker của bạn
        // Vì các proxy miễn phí không chịu nổi việc stream video liên tục
        val videoProxy = proxyList.first() // CF-Worker
        
        val url1 = extractVideoUrl(data, "server1")
        if (url1 != null) {
            callback(
                ExtractorLink(
                    source = "Missav Server 1",
                    name = "Server 1 - 1080p (HLS)",
                    url = proxify(url1, videoProxy),
                    referer = mainUrl,
                    quality = Qualities.P1080.value,
                    type = VideoType.M3U8,
                    headers = getBrowserHeaders() + mapOf(
                        "Referer" to mainUrl,
                        "Origin" to mainUrl
                    )
                )
            )
            MissavLogger.logAndCopy("LoadLinks", "Added Server 1: $url1")
        }

        val url2 = extractVideoUrl(data, "server2")
        if (url2 != null) {
            callback(
                ExtractorLink(
                    source = "Missav Server 2",
                    name = "Server 2 - 720p (MP4)",
                    url = proxify(url2, videoProxy),
                    referer = mainUrl,
                    quality = Qualities.P720.value,
                    type = VideoType.INFER,
                    headers = mapOf("Referer" to mainUrl)
                )
            )
            MissavLogger.logAndCopy("LoadLinks", "Added Server 2: $url2")
        }

        val fallbackLinks = extractAllVideoUrls(data)
        fallbackLinks.forEachIndexed { index, link ->
            callback(
                ExtractorLink(
                    source = "Missav Fallback ${index + 1}",
                    name = "Fallback Server ${index + 1}",
                    url = proxify(link, videoProxy),
                    referer = mainUrl,
                    quality = Qualities.Unknown.value,
                    type = VideoType.INFER,
                    headers = mapOf("Referer" to mainUrl)
                )
            )
        }

        return true
    }

    private fun decodeHashIfNeeded(html: String): String {
        try {
            val regex = Regex("""var\s+(?:videoData|player_config|source)\s*=\s*["']([^"']+)["']""")
            val match = regex.find(html)
            if (match != null) {
                val encoded = match.groupValues[1]
                val decodedBytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                MissavLogger.logAndCopy("Decode", "Successfully decoded hash")
                return String(decodedBytes)
            }
        } catch (e: Exception) {
            MissavLogger.logAndCopy("Decode", "Error: ${e.message}")
        }
        return html
    }

    private fun extractVideoUrl(html: String, serverId: String): String? {
        val regex = Regex("""${serverId}_url\s*=\s*["']([^"'\s]+\.(?:m3u8|mp4|ts|mpd|jpg|png)[^"'\s]*)["']""")
        return regex.find(html)?.groupValues?.get(1)
    }

    private fun extractAllVideoUrls(html: String): List<String> {
        val regex = Regex("""(https?://[^"'\s]+\.(?:m3u8|mp4|ts|mpd|jpg|png)[^"'\s]*)""")
        return regex.findAll(html).map { it.groupValues[1] }.distinct().toList()
    }
}
