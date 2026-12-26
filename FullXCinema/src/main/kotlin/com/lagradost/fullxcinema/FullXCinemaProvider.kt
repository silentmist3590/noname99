package com.lagradost.fullxcinema

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import org.jsoup.nodes.Element

class FullXCinemaProvider : MainAPI() {
    override var mainUrl = "https://www.fullxcinema.cc"
    override var name = "FullXCinema"
    override var lang = "en"
    override val hasMainPage = true
    // Đã xóa dòng: override val hasSearch = true
    override val supportedTypes = setOf(TvType.Movie)
    // ... phần còn lại của lớp giữ nguyên

    // Header giả lập trình duyệt để giảm nguy cơ bị Cloudflare chặn
    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$mainUrl/"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        // Trang danh sách phim của fullxcinema.cc (có thể cần điều chỉnh path sau khi kiểm tra thực tế)
        val url = if (page <= 1) "$mainUrl/movies" else "$mainUrl/movies?page=$page"
        val document = app.get(url, headers = browserHeaders).document

        // TODO: Thay selector bên dưới bằng selector thực tế của trang
        // Ví dụ tạm: tìm các thẻ <a> có href chứa "/movie/"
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
        // fullxcinema.cc có thể không có endpoint tìm kiếm công khai;
        // giải pháp tạm: tải trang chủ và lọc theo tên phim chứa query.
        // Nếu tìm được endpoint search thật, hãy thay URL bên dưới.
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

        // fullxcinema.cc có thể dùng đường dẫn tương đối; chuẩn hoá thành URL tuyệt đối
        val fullUrl = if (href.startsWith("http")) href else "$mainUrl$href"

        return newMovieSearchResponse(
            name = title,
            url = fullUrl,
            type = TvType.Movie
        ) {
            posterUrl = null // TODO: thêm selector poster nếu trang có ảnh
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        // Không cần trang chi tiết vì chỉ hiển thị danh sách;
        // trả về null để Cloudstream không cố mở trang chi tiết.
        return null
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
