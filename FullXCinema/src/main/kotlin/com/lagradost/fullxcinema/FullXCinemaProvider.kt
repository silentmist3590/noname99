package com.lagradost.fullxcinema

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class FullXCinemaProvider : MainAPI() {
    override var mainUrl = "https://www.fullxcinema.cc"
    override var name = "FullXCinema"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie)

    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$mainUrl/"
    )

    private val posterHeaders = mapOf(
        "User-Agent" to browserHeaders["User-Agent"]!!,
        "Referer" to "$mainUrl/",
        "Accept" to "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"
    )

    private suspend fun getDocument(url: String): Document {
        val response = app.get(url, headers = browserHeaders)
        val body = response.text
        return if (response.code == 403 || body.contains("Just a moment", ignoreCase = true)) {
            app.get(url, headers = browserHeaders, interceptor = WebViewResolver(Regex(".*"))).document
        } else {
            response.document
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val url = if (page <= 1) "$mainUrl/movies" else "$mainUrl/movies?page=$page"
        val document = getDocument(url)

        val items = document.select("a[href*=/movie/]")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
            .toMutableList()

        // Fallback: với tối đa 8 mục thiếu poster, tải trang chi tiết để lấy og:image
        var fallbackCount = 0
        for (i in items.indices) {
            if (items[i].posterUrl == null && fallbackCount < 8) {
                fallbackCount++
                val detailDoc = try { getDocument(items[i].url) } catch (_: Exception) { null }
                val ogImage = detailDoc?.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                    ?.takeIf { it.isNotBlank() }
                if (ogImage != null) {
                    items[i].posterUrl = ogImage
                }
            }
        }

        val homePageList = HomePageList(
            name = "Movies",
            list = items,
            isHorizontalImages = true
        )
        return newHomePageResponse(listOf(homePageList), hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val document = getDocument("$mainUrl/movies")

        return document.select("a[href*=/movie/]")
            .mapNotNull { it.toSearchResponse() }
            .filter { it.name.contains(query, ignoreCase = true) }
            .distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = attr("href").takeIf { it.isNotBlank() } ?: return null
        val fullUrl = if (href.startsWith("http")) href else "$mainUrl$href"

        // Uu tien attr("title") truoc: text() gop ca text cua span thoi luong
        // phim nam cung trong the <a> (vd. "Ten phim 1:21:05"), gay sai ten.
        val title = attr("title").trim().takeIf { it.isNotBlank() }
            ?: selectFirst("[data-card-placeholder] span, img")?.let {
                it.attr("alt").trim().takeIf { a -> a.isNotBlank() } ?: it.text().trim().takeIf { t -> t.isNotBlank() }
            }
            ?: text().trim().takeIf { it.isNotBlank() }
            ?: fullUrl.substringAfterLast("/").replace("-", " ")

        val posterUrl = extractPosterFromElement(this)

        return newMovieSearchResponse(
            name = title,
            url = fullUrl,
            type = TvType.Movie
        ) {
            this.posterUrl = posterUrl
            this.posterHeaders = posterHeaders
        }
    }

    private fun extractPosterFromElement(anchor: Element): String? {
        val img = anchor.selectFirst("img")
            ?: anchor.parent()?.selectFirst("img")
            ?: anchor.closest("div, article, li")?.selectFirst("img")

        val rawSrc = img?.let {
            it.attr("src").takeIf { s -> s.isNotBlank() && !s.startsWith("data:") }
                // FullXCinema dung lazy-load rieng voi "data-later-src" cho phan lon
                // poster (anh "eager" dau trang moi co "src" that su).
                ?: it.attr("data-later-src").takeIf { s -> s.isNotBlank() }
                ?: it.attr("data-src").takeIf { s -> s.isNotBlank() }
                ?: it.attr("data-lazy-src").takeIf { s -> s.isNotBlank() }
                ?: it.attr("data-original").takeIf { s -> s.isNotBlank() }
        }

        val srcset = img?.attr("srcset")?.takeIf { it.isNotBlank() }
            ?: img?.attr("data-later-srcset")?.takeIf { it.isNotBlank() }
        val srcsetUrl = srcset?.substringBefore(" ")?.takeIf { it.isNotBlank() }

        val chosen = rawSrc ?: srcsetUrl
        if (!chosen.isNullOrBlank()) {
            return if (chosen.startsWith("http")) chosen else "$mainUrl$chosen"
        }

        val styleSources = listOf(
            anchor.attr("style"),
            anchor.parent()?.attr("style") ?: "",
            img?.attr("style") ?: ""
        )
        for (style in styleSources) {
            val match = Regex("""url\(['"]?(.*?)['"]?\)""").find(style)
            val bgUrl = match?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            if (bgUrl != null) {
                return if (bgUrl.startsWith("http")) bgUrl else "$mainUrl$bgUrl"
            }
        }
        return null
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = getDocument(url)

        val title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: document.title().substringBefore(" - ").trim().takeIf { it.isNotBlank() }
            ?: url.substringAfterLast("/").replace("-", " ")

        val posterUrl = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[name=twitter:image]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("div.poster, article, main")?.let { extractPosterFromElement(it) }

        val plot = document.selectFirst("meta[name=description]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }

        return newMovieLoadResponse(
            name = title,
            url = url,
            type = TvType.Movie,
            dataUrl = url
        ) {
            this.posterUrl = posterUrl
            this.posterHeaders = posterHeaders
            this.plot = plot ?: "Phim từ FullXCinema (không hỗ trợ phát video trực tiếp)"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return false
    }
}
