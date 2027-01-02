package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class IkisodaProvider : MainAPI() {
    override var mainUrl = "https://ikisoda.com"
    override var name = "Ikisoda"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie)

    // Lightweight rows: request 30 cards at a time and page only when scrolled.
    override val mainPage = mainPageOf(
        mainPage("/videos/?videos_per_page=30&sort_by=post_date", "Mới thêm"),
        mainPage("/videos/?videos_per_page=30&sort_by=custom1", "Mới phát hành"),
        mainPage("/videos/?videos_per_page=30&sort_by=video_viewed", "Xem nhiều"),
        mainPage("/videos/?videos_per_page=30&sort_by=rating", "Đánh giá cao"),
        mainPage("/categories/4k/", "4K"),
        mainPage("/categories/office-lady/", "Office Lady"),
        mainPage("/categories/underwear/", "Underwear")
    )

    override var sequentialMainPage = true
    override var sequentialMainPageDelay = 300L
    override var sequentialMainPageScrollDelay = 250L

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private fun absoluteUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isBlank()) return null
        return when {
            value.startsWith("https://", true) || value.startsWith("http://", true) -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> mainUrl + value
            else -> "$mainUrl/$value"
        }
    }

    private fun pageHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to userAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9,vi;q=0.8",
        "Referer" to referer
    )

    private fun mediaHeaders(): Map<String, String> = mapOf(
        "User-Agent" to userAgent,
        "Accept" to "*/*",
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/",
        "Sec-Fetch-Site" to "cross-site",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Dest" to "empty"
    )

    private fun buildPageUrl(path: String, page: Int): String {
        val cleanPath = path.substringBefore("?").trimEnd('/').ifBlank { "/" }
        val query = path.substringAfter("?", "").trim()
        val route = if (page <= 1) "$cleanPath/" else "$cleanPath/$page/"
        return mainUrl + route + if (query.isNotBlank()) "?$query" else ""
    }

    private fun Element.toVideoSearchResponse(): SearchResponse? {
        val href = attr("href").trim()
        val title = selectFirst(".is-item-title")?.text()?.trim()
            ?.ifBlank { null }
            ?: selectFirst("img[alt]")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val url = absoluteUrl(href) ?: return null
        val image = selectFirst("img.is-thumbnail, img")
        val rawPoster = image?.attr("data-webp").orEmpty()
            .ifBlank { image?.attr("data-src").orEmpty() }
            .ifBlank { image?.attr("src").orEmpty() }
        val poster = absoluteUrl(rawPoster)

        return newMovieSearchResponse(
            name = title,
            url = url,
            type = TvType.Movie
        ) {
            this.posterUrl = poster
        }
    }

    private fun parseVideoCards(document: Document): List<SearchResponse> {
        return document.select("a.is-item-link-video[href]")
            .mapNotNull { it.toVideoSearchResponse() }
            .distinctBy { it.url }
    }

    private fun hasNextPage(document: Document): Boolean {
        // Ikisoda uses a KVS-style pagination list with a dedicated .next item.
        return document.selectFirst(
            ".is-pagination-list li.next a[href], .is-pagination li.next a[href]"
        ) != null
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse? {
        return try {
            val path = request.data.ifBlank {
                "/videos/?videos_per_page=30&sort_by=post_date"
            }
            val url = buildPageUrl(path, page.coerceAtLeast(1))
            val document = app.get(url, headers = pageHeaders()).document
            val items = parseVideoCards(document)
            val hasNext = hasNextPage(document)

            newHomePageResponse(request.name, items, hasNext)
        } catch (_: Exception) {
            newHomePageResponse(request.name, emptyList(), false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val normalized = query.trim().replace(Regex("\\s+"), " ")
        if (normalized.isBlank()) return emptyList()

        return try {
            // This GET parameter is supported by the site's own search form.
            // 120 avoids the site's default 30-result cap without guessing its AJAX POST format.
            val encoded = URLEncoder.encode(normalized, "UTF-8")
            val url = "$mainUrl/search/?q=$encoded&videos_per_page=120"
            val document = app.get(url, headers = pageHeaders()).document
            parseVideoCards(document).take(120)
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val pageUrl = absoluteUrl(url) ?: return null
            val document = app.get(pageUrl, headers = pageHeaders(pageUrl)).document

            val title = document.selectFirst(
                "h1.is-video-title-desktop, .is-single-video-page h1, h1"
            )?.text()?.trim()?.ifBlank { null }
                ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                    ?.ifBlank { null }
                ?: return null

            val poster = absoluteUrl(
                document.selectFirst(".is-single-video-content-image img")?.let {
                    it.attr("data-src").ifBlank { it.attr("src") }
                }.orEmpty().ifBlank {
                    document.selectFirst("meta[property=og:image]")?.attr("content").orEmpty()
                }
            )

            val releaseText = document.selectFirst(".is-info-date")?.text().orEmpty()
            val year = Regex("""\b(19|20)\d{2}\b""")
                .find(releaseText)?.value?.toIntOrNull()

            val tags = document.select(
                ".is-single-video-content a[href*='/categories/'], " +
                    ".is-single-video-content a[href*='/tags/'], " +
                    ".is-video-tags a"
            ).map { it.text().trim() }.filter { it.isNotBlank() }.distinct()

            val recommendations = document.select(
                ".is-related-videos a.is-item-link-video[href], " +
                    ".is-recommended-videos a.is-item-link-video[href]"
            ).mapNotNull { it.toVideoSearchResponse() }.distinctBy { it.url }

            newMovieLoadResponse(
                name = title,
                url = pageUrl,
                type = TvType.Movie,
                dataUrl = pageUrl
            ) {
                this.posterUrl = poster
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            // Re-fetch the detail page each time so the site's short-lived get_file
            // URL is fresh. The plugin does not scrape external subtitle services.
            val pageUrl = absoluteUrl(data) ?: return false
            val document = app.get(pageUrl, headers = pageHeaders(pageUrl)).document
            val candidates = LinkedHashSet<String>()

            // The player exposes its current source in the HTML5 video element.
            document.select("video[src], video source[src], .player source[src]").forEach { node ->
                absoluteUrl(node.attr("src"))?.let { candidates.add(it) }
            }

            // Some page versions place the same player source in an inline script.
            // Only accept full media paths, never preview clips or ad media.
            if (candidates.isEmpty()) {
                val html = document.html()
                val mediaRegex = Regex(
                    """(?i)(?:https?:)?//[^"'<> \t\r\n]+/get_file/[^"'<> \t\r\n]+?\.(?:mp4|m3u8)(?:/|\?[^"'<> \t\r\n]*)?"""
                )
                mediaRegex.findAll(html).forEach { match ->
                    absoluteUrl(match.value)?.let { candidates.add(it) }
                }
            }

            val playable = candidates
                .map { it.trim().trimEnd(')', ';', ',') }
                .filterNot { it.contains("preview", true) }
                .filter { Regex("""(?i)\.(mp4|m3u8)(?:/|\?|$)""").containsMatchIn(it) }
                .distinct()

            val headers = mediaHeaders()
            var sent = 0

            for (mediaUrl in playable) {
                val quality = Regex("""(?i)(\d{3,4})p""")
                    .find(mediaUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Qualities.Unknown.value
                val qualityLabel = if (quality > 0) quality.toString() + "p" else "Original"
                val isHls = mediaUrl.contains(".m3u8", true)

                if (isHls) {
                    val parsed = runCatching {
                        M3u8Helper.generateM3u8(
                            source = name,
                            streamUrl = mediaUrl,
                            referer = "$mainUrl/",
                            headers = headers
                        )
                    }.getOrDefault(emptyList())

                    if (parsed.isNotEmpty()) {
                        parsed.forEach(callback)
                    } else {
                        callback(newExtractorLink(
                            source = name,
                            name = "$name $qualityLabel",
                            url = mediaUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$mainUrl/"
                            this.quality = quality
                            this.headers = headers
                        })
                    }
                } else {
                    callback(newExtractorLink(
                        source = name,
                        name = "$name $qualityLabel",
                        url = mediaUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = quality
                        this.headers = headers
                    })
                }
                sent++
            }

            sent > 0
        } catch (_: Exception) {
            false
        }
    }
}
