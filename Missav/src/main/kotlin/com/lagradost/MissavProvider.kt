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

    private val cfWorkerProxy = "https://damp-bonus-0ce1.nhinhthao6.workers.dev"
    
    // Cơ chế vượt Cloudflare cơ bản của CloudStream (dùng cho fallback)
    private val cfBypass = CloudflareKiller()

    private fun proxify(url: String): String {
        return when {
            url.contains("workers.dev") -> url
            url.startsWith(mainUrl) -> url.replace(mainUrl, cfWorkerProxy)
            url.startsWith("/") -> "$cfWorkerProxy$url"
            else -> "$cfWorkerProxy/$url"
        }
    }

    // --- HÀM FETCH THÔNG MINH (HYBRID) ---
    private suspend fun fetchWithFallback(url: String): Response {
        val proxifiedUrl = proxify(url)
        MissavLogger.logAndCopy("Fetch", "Trying Worker: $proxifiedUrl")
        
        val workerResponse = app.get(proxifiedUrl)
        
        // Kiểm tra nếu Worker bị WAF chặn
        if (workerResponse.code == 403 || workerResponse.code == 1020 || workerResponse.text().contains("BLOCKED_BY_WAF") || workerResponse.text().contains("Access denied")) {
            MissavLogger.logAndCopy("Fetch", "Worker blocked! Falling back to direct fetch...")
            // Fallback: Fetch trực tiếp từ thiết bị người dùng với header mạnh
            return app.get(url, headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
                "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8"
            ), interceptor = cfBypass)
        }
        
        return workerResponse
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        MissavLogger.logAndCopy("MainPage", "Loading page $page")
        try {
            val targetPath = "/new/page/$page" // Điều chỉnh theo cấu trúc thực tế của missav
            val document = fetchWithFallback(targetPath).document
            
            val items = document.select("div.grid.grid-cols-2 > div, div.video-list > div").mapNotNull { element ->
                val title = element.select("a.text-secondary, a.title, h2").text().trim()
                val href = element.select("a").attr("href")
                val poster = element.select("img").attr("data-src").ifBlank { element.select("img").attr("src") }
                
                if (title.isNotBlank() && href.isNotBlank()) {
                    newSearchResponse(
                        name = title,
                        url = proxify(href),
                        type = TvType.Movie,
                        posterUrl = proxify(poster)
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
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val document = fetchWithFallback("/search/$encodedQuery").document
        
        return document.select("div.grid.grid-cols-2 > div, div.video-list > div").mapNotNull { element ->
            val title = element.select("a.text-secondary, a.title, h2").text().trim()
            val href = element.select("a").attr("href")
            if (title.isNotBlank() && href.isNotBlank()) {
                newSearchResponse(name = title, url = proxify(href), type = TvType.Movie)
            } else null
        }
    }

    override suspend fun load(url: String): LoadResponse {
        MissavLogger.logAndCopy("Load", "Loading URL: $url")
        val document = fetchWithFallback(url).document
        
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
            this.posterUrl = proxify(poster)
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
        
        val url1 = extractVideoUrl(data, "server1")
        if (url1 != null) {
            callback(
                ExtractorLink(
                    source = "Missav Server 1",
                    name = "Server 1 - 1080p (HLS)",
                    url = proxify(url1), // Proxy link video để tránh chặn hotlink
                    referer = mainUrl,
                    quality = Qualities.P1080.value,
                    type = VideoType.M3U8,
                    headers = mapOf(
                        "Referer" to mainUrl,
                        "Origin" to mainUrl,
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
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
                    url = proxify(url2),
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
                    url = proxify(link),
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
