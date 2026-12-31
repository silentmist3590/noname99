package com.lagradost.missav

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import java.net.URLEncoder

class MissavProvider : MainAPI() {
    override var mainUrl = "https://missav.live"
    override var name = "Missav"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie)

    // Cloudflare Worker Proxy bạn đã cung cấp
    private val cfWorkerProxy = "https://damp-bonus-0ce1.nhinhthao6.workers.dev/"

    // --- HÀM HỖ TRỢ PROXY ---
    private fun proxify(url: String): String {
        return if (url.startsWith("http")) {
            "$cfWorkerProxy$url"
        } else {
            "$cfWorkerProxy$mainUrl$url"
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        MissavLogger.logAndCopy("MainPage", "Loading page $page")
        try {
            // Lưu ý: Điều chỉnh "/page/$page" hoặc "/new/page/$page" tùy theo cấu trúc thực tế của missav.live
            val url = proxify("$mainUrl/new/page/$page") 
            val document = app.get(url).document
            
            // ⚠️ CẦN ĐIỀU CHỈNH SELECTOR CSS NÀY CHO KHỚP VỚI DOM THỰC TẾ CỦA MISSAV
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
                hasNext = items.isNotEmpty() // Tự động load thêm khi cuộn xuống cuối
            )
        } catch (e: Exception) {
            MissavLogger.logAndCopy("MainPage", "Error: ${e.message}")
            throw e
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        MissavLogger.logAndCopy("Search", "Searching for: $query")
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val url = proxify("$mainUrl/search/$encodedQuery")
        val document = app.get(url).document
        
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
        val proxifiedUrl = proxify(url)
        val document = app.get(proxifiedUrl).document
        
        val title = document.select("h1, div.video-title").text().trim()
        val poster = document.select("meta[property='og:image']").attr("content")
        val description = document.select("div.video-description, div.text-secondary").text().trim()
        
        // Truyền toàn bộ HTML hoặc dữ liệu đã giải mã sang bước loadLinks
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
        
        // Yêu cầu: Không cần phụ đề, bỏ qua subtitleCallback để tiết kiệm RAM
        
        // 1. Trích xuất Server 1 (Ví dụ: HLS bị đổi đuôi thành .jpg hoặc .png)
        val url1 = extractVideoUrl(data, "server1")
        if (url1 != null) {
            callback(
                ExtractorLink(
                    source = "Missav Server 1",
                    name = "Server 1 - 1080p (HLS)",
                    url = url1,
                    referer = mainUrl,
                    quality = Qualities.P1080.value,
                    type = VideoType.M3U8, // ÉP kiểu M3U8 bất chấp đuôi file là .jpg/.png
                    headers = mapOf(
                        "Referer" to mainUrl,
                        "Origin" to mainUrl,
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
                    )
                )
            )
            MissavLogger.logAndCopy("LoadLinks", "Added Server 1: $url1")
        }

        // 2. Trích xuất Server 2 (Ví dụ: MP4 hoặc DASH/MPD)
        val url2 = extractVideoUrl(data, "server2")
        if (url2 != null) {
            callback(
                ExtractorLink(
                    source = "Missav Server 2",
                    name = "Server 2 - 720p (MP4)",
                    url = url2,
                    referer = mainUrl,
                    quality = Qualities.P720.value,
                    type = VideoType.INFER, // Tự động nhận diện, hoặc dùng VideoType.MP4
                    headers = mapOf(
                        "Referer" to mainUrl,
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
                    )
                )
            )
            MissavLogger.logAndCopy("LoadLinks", "Added Server 2: $url2")
        }

        // 3. Quét toàn bộ HTML để tìm bất kỳ link .m3u8, .mp4, .ts, .mpd nào bị ẩn (Fallback)
        val fallbackLinks = extractAllVideoUrls(data)
        fallbackLinks.forEachIndexed { index, link ->
            callback(
                ExtractorLink(
                    source = "Missav Fallback ${index + 1}",
                    name = "Fallback Server ${index + 1}",
                    url = link,
                    referer = mainUrl,
                    quality = Qualities.Unknown.value,
                    type = VideoType.INFER,
                    headers = mapOf("Referer" to mainUrl)
                )
            )
            MissavLogger.logAndCopy("LoadLinks", "Added Fallback ${index + 1}: $link")
        }

        return true
    }

    // --- CƠ CHẾ GIẢI MÃ HASH/PASSPHRASE ---
    private fun decodeHashIfNeeded(html: String): String {
        try {
            // Ví dụ: Web giấu link trong biến JS: var videoData = "base64_string";
            // Bạn cần F12 để xem chính xác tên biến mà missav.live sử dụng
            val regex = Regex("""var\s+(?:videoData|player_config|source)\s*=\s*["']([^"']+)["']""")
            val match = regex.find(html)
            if (match != null) {
                val encoded = match.groupValues[1]
                // Giải mã Base64
                val decodedBytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                val decodedString = String(decodedBytes)
                MissavLogger.logAndCopy("Decode", "Successfully decoded hash")
                return decodedString
            }
        } catch (e: Exception) {
            MissavLogger.logAndCopy("Decode", "Error decoding hash: ${e.message}")
        }
        return html // Fallback: Trả về HTML gốc nếu không tìm thấy pattern mã hóa
    }

    // --- HÀM TRÍCH XUẤT URL VIDEO THEO TÊN BIẾN ---
    private fun extractVideoUrl(html: String, serverId: String): String? {
        // Regex tìm URL kết thúc bằng .m3u8, .mp4, .ts, .mpd, hoặc cả .jpg/.png (bị đổi đuôi)
        val regex = Regex("""${serverId}_url\s*=\s*["']([^"'\s]+\.(?:m3u8|mp4|ts|mpd|jpg|png)[^"'\s]*)["']""")
        val match = regex.find(html)
        return match?.groupValues?.get(1)?.let { 
            if (it.startsWith("http")) it else "$mainUrl$it"
        }
    }

    // --- HÀM QUÉT TOÀN BỘ HTML ĐỂ TÌM LINK VIDEO (FALLBACK) ---
    private fun extractAllVideoUrls(html: String): List<String> {
        val regex = Regex("""(https?://[^"'\s]+\.(?:m3u8|mp4|ts|mpd|jpg|png)[^"'\s]*)""")
        return regex.findAll(html)
            .map { it.groupValues[1] }
            .distinct()
            .toList()
    }
}
