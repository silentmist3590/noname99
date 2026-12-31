package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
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

    // Các hàng danh mục được tải tuần tự để giảm tải trên Android TV cấu hình thấp.
    // Dùng route không có dm-prefix; MissAV tự chuyển đến route hiện hành.
    override val mainPage = mainPageOf(
        mainPage("/en/new", "Mới cập nhật"),
        mainPage("/en/release", "Phim phát hành mới"),
        mainPage("/en/today-hot", "Xem nhiều hôm nay"),
        mainPage("/en/weekly-hot", "Xem nhiều tuần"),
        mainPage("/en/monthly-hot", "Xem nhiều tháng"),
        mainPage("/en/uncensored-leak", "Uncensored Leak"),
        mainPage("/en/english-subtitle", "Có phụ đề tiếng Anh"),
        mainPage("/en/fc2", "FC2")
    )
    override var sequentialMainPage = true
    override var sequentialMainPageDelay = 350L
    override var sequentialMainPageScrollDelay = 250L

    private fun absoluteUrl(path: String, host: String = mainUrl): String = when {
        path.startsWith("https://", ignoreCase = true) || path.startsWith("http://", ignoreCase = true) -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> host + path
        else -> "$host/$path"
    }

    // Chỉ truy cập trực tiếp MissAV cho trang chủ, danh mục, tìm kiếm và trang chi tiết.
    // Không dùng Worker, reverse proxy hay mirror trong luồng tải danh sách.
    // Người dùng vẫn cần VPN nếu IP/nhà mạng hiện tại bị MissAV/Cloudflare chặn.
    private suspend fun fetchDirect(path: String, tag: String = "Fetch"): NiceResponse? {
        val targetUrl = absoluteUrl(path)
        return try {
            val response = app.get(
                targetUrl,
                headers = getBrowserHeaders(),
                timeout = 15
            )
            MissavLogger.logAndCopy(
                tag,
                "Direct HTTP ${response.code} | $targetUrl"
            )
            if (response.isSuccessful) response else null
        } catch (e: Exception) {
            MissavLogger.logAndCopy(
                tag,
                "Direct exception: ${e.javaClass.simpleName} - ${e.message}"
            )
            null
        }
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
        // Mỗi video card hiện tại có một liên kết tiêu đề .text-secondary.
        // Không fallback sang anchor đầu tiên trong card vì anchor đó có thể
        // chỉ là ảnh hoặc thời lượng, gây lấy nhầm title/link.
        return document.select(".thumbnail.group").mapNotNull { element: Element ->
            val titleLink = element.selectFirst("a.text-secondary[href]")
                ?: return@mapNotNull null

            val title = titleLink.text().trim()
            val href = titleLink.attr("href").trim()
            val safePoster = getSafePoster(element)

            if (title.isNotBlank() && href.isNotBlank()) {
                val absoluteVideoUrl = absoluteUrl(href)
                newMovieSearchResponse(
                    name = title,
                    url = absoluteVideoUrl,
                    type = TvType.Movie
                ) {
                    this.posterUrl = safePoster
                }
            } else {
                null
            }
        }.distinctBy { it.url }
    }

    private fun hasNextPage(
        document: org.jsoup.nodes.Document,
        currentPage: Int,
        itemCount: Int
    ): Boolean {
        val pageNumbers = document.select("a[href*='page=']")
            .mapNotNull { link ->
                Regex("""[?&]page=(\d+)""")
                    .find(link.attr("href"))
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull()
            }

        val lastPage = pageNumbers.maxOrNull()
        return lastPage?.let { currentPage < it } ?: (itemCount >= 12)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val categoryPath = request.data.ifBlank { "/en/new" }
        val safePage = page.coerceAtLeast(1)
        val pagePath = if (safePage == 1) {
            categoryPath
        } else {
            "$categoryPath?page=$safePage"
        }

        MissavLogger.logAndCopy(
            "MainPage",
            "Loading ${request.name} | page=$safePage | URL: ${absoluteUrl(pagePath)}"
        )

        val response = fetchDirect(pagePath, "MainPage")
            ?: return newHomePageResponse(
                listOf(HomePageList(request.name, emptyList())),
                false
            )

        val items = parseVideoCards(response.document)
        val hasNext = hasNextPage(response.document, safePage, items.size)

        MissavLogger.logAndCopy(
            "MainPage",
            "${request.name}: parsed ${items.size} videos | hasNext=$hasNext"
        )

        return newHomePageResponse(
            listOf(HomePageList(request.name, items)),
            hasNext
        )
    }

    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val normalizedQuery = query.trim().replace(Regex("\\s+"), " ")
        if (normalizedQuery.isBlank()) return emptyList<SearchResponse>() to false

        val safePage = page.coerceAtLeast(1)
        // Match MissAV's own search form: spaces become %20; a literal '+' typed
        // by the user is preserved as %2B for combining multiple keywords.
        val encodedQuery = URLEncoder.encode(normalizedQuery, "UTF-8")
            .replace("+", "%20")
        val pageSuffix = if (safePage > 1) "?page=$safePage" else ""
        val searchPath = "/en/search/$encodedQuery$pageSuffix"

        MissavLogger.logAndCopy(
            "Search",
            "Query='$normalizedQuery' | page=$safePage | URL: ${absoluteUrl(searchPath)}"
        )

        val response = fetchDirect(searchPath, "Search")
            ?: return emptyList<SearchResponse>() to false

        val results = parseVideoCards(response.document)
        val hasNext = hasNextPage(response.document, safePage, results.size)

        MissavLogger.logAndCopy(
            "Search",
            "Page $safePage parsed ${results.size} video results | hasNext=$hasNext"
        )
        return results to hasNext
    }

    // Backward-compatible first-page search.
    override suspend fun search(query: String): List<SearchResponse> =
        searchPage(query, 1).first

    // CloudStream paginated search: users can scroll to the next 12-result page.
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (results, hasNext) = searchPage(query, page)
        return newSearchResponseList(results, hasNext)
    }

    override suspend fun load(url: String): LoadResponse {
        MissavLogger.logAndCopy("Load", "Loading URL: $url")
        val response = fetchDirect(url, "Load") ?: throw ErrorLoadingException("Không thể tải thông tin phim (Timeout/Block)")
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
        MissavLogger.logAndCopy("LoadLinks", "Processing data: ${data.length} characters")

        // MissAV stores the actual HLS URLs inside a packed JavaScript eval block.
        val playerLinks = extractPlayerSourceUrls(data)
        val fallbackLinks = if (playerLinks.isNotEmpty()) playerLinks else extractAllVideoUrls(data)
        MissavLogger.logAndCopy("LoadLinks", "Found ${fallbackLinks.size} playable candidate(s)")

        if (fallbackLinks.isEmpty()) {
            MissavLogger.logAndCopy("LoadLinks", "No player source URL found in page data")
            return false
        }

        // The media CDN is cross-origin. Send browser-like request headers on
        // the master playlist and every child playlist/segment request.
        val playHeaders = mapOf(
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl,
            "User-Agent" to getBrowserHeaders()["User-Agent"].orEmpty(),
            "Accept" to "*/*",
            "Sec-Fetch-Site" to "cross-site",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Dest" to "empty"
        )

        var sent = 0
        for ((index, link) in fallbackLinks.withIndex()) {
            val normalized = link.trim().trimEnd(';', ',', ')', ']', '}')
            val isHls = normalized.contains(".m3u8", ignoreCase = true)
            val qualityLabel = when {
                normalized.contains("/1080p/", ignoreCase = true) -> "1080p"
                normalized.contains("/720p/", ignoreCase = true) -> "720p"
                isHls -> "Auto"
                else -> "Direct"
            }
            val qualityVal = when (qualityLabel) {
                "1080p" -> Qualities.P1080.value
                "720p" -> Qualities.P720.value
                else -> Qualities.Unknown.value
            }

            val useLocalProxy = isHls && !isCasting
            val playUrl = if (useLocalProxy) {
                runCatching { HlsLocalProxy.wrap(normalized, playHeaders) }
                    .onFailure {
                        MissavLogger.logAndCopy(
                            "LoadLinks",
                            "Local HLS proxy could not start: ${it.javaClass.simpleName} - ${it.message}"
                        )
                    }
                    .getOrDefault(normalized)
            } else {
                normalized
            }
            val proxyActive = useLocalProxy && playUrl != normalized

            MissavLogger.logAndCopy(
                "LoadLinks",
                "Source ${index + 1}: $qualityLabel | ${if (proxyActive) "local OkHttp proxy" else normalized}"
            )
            callback(newExtractorLink(
                source = name,
                name = "$name $qualityLabel ${if (isHls) "(HLS)" else "(Direct)"}",
                url = playUrl,
                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = if (proxyActive) "" else "$mainUrl/"
                this.quality = qualityVal
                this.headers = if (proxyActive) emptyMap() else playHeaders
            })
            sent++
        }

        MissavLogger.logAndCopy("LoadLinks", "Sent $sent extractor link(s)")
        return sent > 0
    }

    private fun decodeHashIfNeeded(html: String): String {
        try {
            val regex = Regex("""var\s+(?:videoData|player_config|source)\s*=\s*["']([^"']+)["']""")
            regex.find(html)?.let { return String(android.util.Base64.decode(it.groupValues[1], android.util.Base64.DEFAULT)) }
        } catch (e: Exception) { /* Ignore */ }
        return html
    }

    /**
     * Decode the P.A.C.K.E.R block used by the current MissAV player.
     * The packed script assigns source, source842 and source1280: adaptive,
     * 720p and 1080p HLS playlists respectively.
     */
    private fun unpackMissavPlayerScripts(html: String): String {
        val packerRegex = Regex(
            """eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*d\s*\)\s*\{[\s\S]*?\}\s*\(\s*'((?:\\.|[^'])*)'\s*,\s*\d+\s*,\s*(\d+)\s*,\s*'([^']*)'\s*\.split\('\|'\)\s*,\s*0\s*,\s*\{\s*\}\s*\)\s*\)""",
            RegexOption.DOT_MATCHES_ALL
        )

        return packerRegex.findAll(html).joinToString("\n") { match ->
            var packed = match.groupValues[1]
                .replace("\\'", "'")
                .replace("\\/", "/")
                .replace("\\\\", "\\")
            val wordCount = match.groupValues[2].toIntOrNull() ?: 0
            val dictionary = match.groupValues[3].split("|")

            // P.A.C.K.E.R replaces token names in descending base-36 order.
            for (index in wordCount - 1 downTo 0) {
                val token = index.toString(36)
                val replacement = dictionary.getOrNull(index).orEmpty()
                if (replacement.isNotEmpty()) {
                    packed = packed.replace(Regex("""\b${Regex.escape(token)}\b"""), replacement)
                }
            }
            packed
        }
    }

    private fun extractPlayerSourceUrls(html: String): List<String> {
        val decodedScripts = unpackMissavPlayerScripts(html)
        val sourceText = "$html\n$decodedScripts".replace("\\/", "/")
        val sourceAssignment = Regex(
            """(?i)\bsource(?:\d+)?\s*=\s*['"]((?:https?:)?//[^'"]+?\.m3u8(?:\?[^'"]*)?)['"]"""
        )
        return sourceAssignment.findAll(sourceText)
            .map { match -> match.groupValues[1].replace("\\/", "/") }
            .distinct()
            .toList()
    }

    private fun extractAllVideoUrls(html: String): List<String> {
        // Fallback for older or non-packed pages. Recommendation previews and
        // cover art are not full-length playable sources.
        val mediaRegex = Regex(
            """(?i)https?://[^"'<>\s]+?\.(?:m3u8|mp4|mpd|ts|jpg|jpeg|png)(?:\?[^"'<>\s]*)?"""
        )
        return mediaRegex.findAll(html)
            .map { it.value.trimEnd(';', ',', ')', ']', '}') }
            .filterNot { url ->
                url.contains("/preview.", ignoreCase = true) ||
                    url.contains("/cover-", ignoreCase = true) ||
                    url.contains("/seek/", ignoreCase = true)
            }
            .distinct()
            .toList()
    }
}
