package com.lagradost.fullxcinema

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Element
import org.json.JSONObject

class FullXCinemaProvider : MainAPI() {
    override var mainUrl = "https://www.fullxcinema.cc"
    override var name = "FullXCinema"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie)

    // Thay bằng API key TMDB của bạn (miễn phí)
    private val tmdbApiKey = "c3d997893bf55c01f39f821b53781547"

    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$mainUrl/"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val url = if (page <= 1) "$mainUrl/movies" else "$mainUrl/movies?page=$page"
        val document = app.get(url, headers = browserHeaders).document

        val items = document.select("a[href*=/movie/]").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }

        val homePageList = HomePageList(
            name = "Movies",
            list = items,
            isHorizontalImages = true
        )
        return newHomePageResponse(listOf(homePageList), hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/movies"
        val document = app.get(url, headers = browserHeaders).document
        return document.select("a[href*=/movie/]").mapNotNull { it.toSearchResponse() }
            .filter { it.name.contains(query, ignoreCase = true) }
            .distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = attr("href").takeIf { it.isNotBlank() } ?: return null
        val title = text().trim().takeIf { it.isNotBlank() }
            ?: attr("title").trim().takeIf { it.isNotBlank() }
            ?: return null
        val fullUrl = if (href.startsWith("http")) href else "$mainUrl$href"

        return newMovieSearchResponse(
            name = title,
            url = fullUrl,
            type = TvType.Movie
        ) {
            // posterUrl sẽ được lấy trong load() hoặc có thể gán tạm ở đây nếu có
            posterUrl = null
        }
    }

    // SỬA LỖI "Error loading": trả về LoadResponse hợp lệ thay vì null
    override suspend fun load(url: String): LoadResponse? {
        // Trích xuất tên phim từ URL hoặc tải trang chi tiết để lấy tiêu đề
        val slug = url.substringAfterLast("/")
        val titleFromUrl = slug.replace("-", " ")
            .replace("full movie pelicula completa", "", ignoreCase = true)
            .trim()

        // Lấy poster từ TMDB dựa trên tên phim
        val posterUrl = fetchPosterFromTmdb(titleFromUrl)

        return newMovieLoadResponse(
            name = titleFromUrl,
            url = url,
            type = TvType.Movie,
            dataUrl = url
        ) {
            this.posterUrl = posterUrl
            this.plot = "Movie from FullXCinema"
        }
    }

    // Hàm phụ: gọi TMDB API để lấy URL poster
    private suspend fun fetchPosterFromTmdb(title: String): String? {
        if (tmdbApiKey == "YOUR_TMDB_API_KEY") return null // Chưa cấu hình key
        val query = java.net.URLEncoder.encode(title, "UTF-8")
        val apiUrl = "https://api.themoviedb.org/3/search/movie?api_key=$tmdbApiKey&query=$query"
        return try {
            val response = app.get(apiUrl).text
            val json = JSONObject(response)
            val results = json.getJSONArray("results")
            if (results.length() > 0) {
                val posterPath = results.getJSONObject(0).optString("poster_path", "")
                if (posterPath.isNotEmpty()) {
                    "https://image.tmdb.org/t/p/w500$posterPath"
                } else null
            } else null
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Không hỗ trợ phát video (trang yêu cầu đăng ký tài khoản)
        return false
    }
}
