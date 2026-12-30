package com.lagradost.vlxx

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

class VLXXProvider : MainAPI() {
    override var mainUrl = "https://vlxx.luxe"
    override var name = "VLXX"
    override var lang = "vi"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    // Desktop-like request profile matches the site's server-selection mode.
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private val browserHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to ua,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"
        )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Phim mới",
        "$mainUrl/phim-sex-hay/" to "Hay nhất",
        "$mainUrl/vietsub/" to "Vietsub",
        "$mainUrl/khong-che/" to "Không che",
        "$mainUrl/vung-trom/" to "Vụng trộm",
        "$mainUrl/cap-3/" to "Phim cấp 3",
        "$mainUrl/chau-au/" to "Châu Âu",
        "$mainUrl/jav/" to "JAV",
        "$mainUrl/search/gai-xinh/" to "Gái xinh",
        "$mainUrl/search/mong-to/" to "Mông to",
        "$mainUrl/search/vu-bu/" to "Vú bự",
        "$mainUrl/search/ban-than/" to "Bạn thân",
        "$mainUrl/search/me-ke/" to "Mẹ kế"
    )

    private fun absoluteUrl(raw: String): String {
        val value = raw.trim()
        if (value.isBlank()) return "$mainUrl/"
        return runCatching { URI(mainUrl).resolve(value).toString() }
            .getOrDefault(if (value.startsWith("http", true)) value else "$mainUrl/${value.trimStart('/')}")
    }

    private fun pageUrl(base: String, page: Int): String {
        val absolute = absoluteUrl(base)
        if (page <= 1) return absolute
        val path = runCatching { URI(absolute).path.orEmpty() }.getOrDefault("/").trimEnd('/')
        val pageBase = if (path.isBlank() || path == "/") "/new" else path
        return "$mainUrl$pageBase/$page/"
    }

    private fun Element.toCard(): SearchResponse? {
        val anchor = selectFirst("a[href*='/video/']") ?: return null
        val href = absoluteUrl(anchor.attr("href"))
        val image = selectFirst("img")
        val title = selectFirst(".vcard-name")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: anchor.attr("title").trim().takeIf { it.isNotBlank() }
            ?: image?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        val poster = listOf("data-src", "data-lazy-src", "data-original", "src")
            .firstNotNullOfOrNull { key ->
                image?.attr(key)?.trim()?.takeIf {
                    it.isNotBlank() && !it.startsWith("data:") && !it.contains("placeholder", true)
                }
            }?.let { absoluteUrl(it) }

        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = poster
        }
    }

    private fun parseCards(doc: Document): List<SearchResponse> =
        doc.select("#video-list .vcard, .vcards .vcard, div.vcard")
            .mapNotNull { it.toCard() }
            .distinctBy { it.url }

    private fun hasNextPage(doc: Document, base: String, page: Int): Boolean {
        if (doc.selectFirst("a[title='Next Page'], a[rel=next], .pagination a.next") != null) return true
        val expected = pageUrl(base, page + 1).trimEnd('/')
        return doc.select("a[href]").any { absoluteUrl(it.attr("href")).trimEnd('/') == expected }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = pageUrl(request.data, page)
        return try {
            val response = app.get(url, headers = browserHeaders, timeout = 20L)
            val items = parseCards(response.document)
            val hasNext = items.isNotEmpty() && hasNextPage(response.document, request.data, page)
            VLXXLogger.logAndCopy(
                "MAIN_PAGE",
                "name=${request.name}; page=$page; HTTP=${response.code}; url=$url; parsed=${items.size}; hasNext=$hasNext; " +
                    "first=${items.take(3).joinToString(" | ") { it.name }}"
            )
            newHomePageResponse(request.name, items, hasNext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VLXXLogger.logAndCopy("MAIN_PAGE_ERROR", "name=${request.name}; page=$page; url=$url\n${e.stackTraceToString().take(1200)}")
            newHomePageResponse(request.name, emptyList(), false)
        }
    }

    private fun searchSlug(query: String): String {
        val normalized = Normalizer.normalize(query.trim(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace("đ", "d", ignoreCase = true)
            .lowercase(Locale.ROOT)
        return normalized.replace(Regex("[^a-z0-9]+"), "-").trim('-')
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val slug = searchSlug(query)
        if (slug.isBlank()) return emptyList()
        val url = "$mainUrl/search/$slug/"
        return try {
            val response = app.get(url, headers = browserHeaders, timeout = 20L)
            val items = parseCards(response.document)
            VLXXLogger.logAndCopy("SEARCH", "query=$query; slug=$slug; HTTP=${response.code}; results=${items.size}; url=$url")
            items
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VLXXLogger.logAndCopy("SEARCH_ERROR", "query=$query; url=$url\n${e.message}")
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = runCatching {
            val json = JSONObject(url)
            json.optString("url").takeIf { it.startsWith("http", true) }
        }.getOrNull() ?: absoluteUrl(url)

        return try {
            val response = app.get(pageUrl, headers = browserHeaders, timeout = 25L)
            val doc = response.document
            val title = doc.selectFirst("h1.page-title, h1")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: doc.title().substringBefore(" - VLXX").trim().ifBlank { "VLXX" }
            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.startsWith("http", true) && !it.contains("default.png", true) }
                ?: doc.selectFirst(".video-player img")?.let { it.attr("src").takeIf(String::isNotBlank) }
            val plot = doc.selectFirst(".video-description")?.text()?.trim()?.ifBlank { null }
            val tags = doc.select(".video-content a[href*='/search/'], .video-tags a")
                .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
            val recommendations = doc.select(".related .vcard, #related .vcard, .video-related .vcard")
                .mapNotNull { it.toCard() }.distinctBy { it.url }

            val videoId = doc.selectFirst("#video")?.attr("data-id")?.toIntOrNull()
            val servers = doc.select("#video-actions .video-server, .video-servers .video-server")
                .mapNotNull { it.id().removePrefix("server").toIntOrNull() }
                .distinct().sorted()
            VLXXLogger.logAndCopy(
                "LOAD",
                "url=$pageUrl; HTTP=${response.code}; title=$title; id=$videoId; servers=$servers; tags=$tags"
            )

            newMovieLoadResponse(title, pageUrl, TvType.NSFW, pageUrl) {
                this.posterUrl = poster?.let { absoluteUrl(it) }
                this.plot = plot
                this.tags = tags
                this.recommendations = recommendations
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VLXXLogger.logAndCopy("LOAD_ERROR", "url=$pageUrl\n${e.stackTraceToString().take(1500)}")
            null
        }
    }

    private data class PlayerSource(
        val file: String,
        val type: String,
        val label: String,
        val title: String
    )

    private fun parsePlayerSources(html: String, baseUrl: String): List<PlayerSource> {
        val match = Regex(
            """window\.__SRC\s*=\s*(\[[\s\S]*?])\s*;""",
            RegexOption.DOT_MATCHES_ALL
        ).find(html) ?: return emptyList()

        return runCatching {
            val array = JSONArray(match.groupValues[1])
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val file = item.optString("file").trim()
                if (file.isBlank() || !file.startsWith("http", true)) return@mapNotNull null
                PlayerSource(
                    file = absoluteUrl(file),
                    type = item.optString("type").lowercase(Locale.ROOT),
                    label = item.optString("label").ifBlank { "Auto" },
                    title = item.optString("title")
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun ajaxHeaders(pageUrl: String): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Accept" to "application/json, text/javascript, */*; q=0.01",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to pageUrl,
        "Origin" to mainUrl,
        "X-Requested-With" to "XMLHttpRequest"
    )

    private fun playerHeaders(embedUrl: String): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
        "Referer" to embedUrl,
        "Origin" to (runCatching { URI(embedUrl).let { "${it.scheme}://${it.host}" } }.getOrDefault("https://play.vlstream.net"))
    )

    private fun extractPlayerFrame(playerHtml: String, pageUrl: String): String? {
        val frame = Jsoup.parse(playerHtml, pageUrl).selectFirst("iframe[src], iframe[data-src]") ?: return null
        val raw = frame.attr("src").ifBlank { frame.attr("data-src") }.trim()
        if (raw.isBlank()) return null
        return absoluteUrl(raw)
    }

    private fun firstPlaylistEntry(manifest: String, baseUrl: String): String? {
        val line = manifest.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: return null
        return runCatching { URI(baseUrl).resolve(line).toString() }.getOrNull()
    }

    private fun findTsOffset(bytes: ByteArray, length: Int): Int {
        if (length >= 1 && bytes[0] == 0x47.toByte()) return 0
        val limit = minOf(length - 376, 8192)
        if (limit <= 0) return -1
        for (offset in 0 until limit) {
            if (bytes[offset] == 0x47.toByte() &&
                bytes[offset + 188] == 0x47.toByte() &&
                bytes[offset + 376] == 0x47.toByte()
            ) return offset
        }
        return -1
    }

    /** The VLXX servers disguise MPEG-TS HLS segments as BMP/PNG image files. */
    private suspend fun probeTsSegment(manifest: String, manifestUrl: String, embedUrl: String): Boolean {
        var currentManifest = manifest
        var currentUrl = manifestUrl
        repeat(3) {
            val segmentUrl = firstPlaylistEntry(currentManifest, currentUrl) ?: return false
            if (segmentUrl.contains(".m3u8", true) || segmentUrl.contains("/manifest-", true)) {
                val nested = app.get(segmentUrl, headers = playerHeaders(embedUrl), timeout = 12L)
                if (nested.code !in 200..299 || !nested.text.trimStart().startsWith("#EXTM3U")) return false
                currentManifest = nested.text
                currentUrl = segmentUrl
                return@repeat
            }

            return withContext(Dispatchers.IO) {
                runCatching {
                    val request = Request.Builder().url(segmentUrl)
                        .header("User-Agent", ua)
                        .header("Referer", embedUrl)
                        .header("Origin", "https://play.vlstream.net")
                        .header("Accept", "*/*")
                        .header("Range", "bytes=0-8191")
                        .get().build()
                    app.baseClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful && response.code != 206) return@use false
                        val input = response.body?.byteStream() ?: return@use false
                        val head = ByteArray(8192)
                        var count = 0
                        while (count < head.size) {
                            val read = input.read(head, count, head.size - count)
                            if (read <= 0) break
                            count += read
                        }
                        findTsOffset(head, count) >= 0
                    }
                }.getOrDefault(false)
            }
        }
        return false
    }

    private fun qualityFromLabel(label: String): Int {
        val height = Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)
            .find(label)?.groupValues?.get(1)?.toIntOrNull() ?: return Qualities.Unknown.value
        return when {
            height >= 2160 -> Qualities.P2160.value
            height >= 1080 -> Qualities.P1080.value
            height >= 720 -> Qualities.P720.value
            height >= 480 -> Qualities.P480.value
            height >= 360 -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun mediaHeaders(embedUrl: String): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Referer" to embedUrl,
        "Origin" to "https://play.vlstream.net",
        "Accept" to "*/*"
    )

    private suspend fun emitHls(
        server: Int,
        source: PlayerSource,
        embedUrl: String,
        pageUrl: String,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Boolean {
        val manifestResponse = app.get(source.file, headers = mediaHeaders(embedUrl), timeout = 18L)
        val manifest = manifestResponse.text
        if (manifestResponse.code !in 200..299 || !manifest.trimStart().startsWith("#EXTM3U")) {
            VLXXLogger.logAndCopy(
                "MANIFEST_REJECTED",
                "server=$server; HTTP=${manifestResponse.code}; type=${source.type}; url=${source.file}; head=${manifest.take(180)}"
            )
            return false
        }

        val hasTsSegments = probeTsSegment(manifest, source.file, embedUrl)
        if (!hasTsSegments) {
            VLXXLogger.logAndCopy("SEGMENT_PROBE_FAIL", "server=$server; manifest=${source.file}; player=$embedUrl")
            return false
        }

        val proxyUrl = VLXXProxy.register(manifest, source.file, embedUrl, ua)
        if (proxyUrl.isNullOrBlank()) {
            VLXXLogger.logAndCopy("PROXY_ERROR", "server=$server; could not start local HLS proxy")
            return false
        }
        if (!seen.add(proxyUrl)) return false

        callback(
            newExtractorLink(
                source = name,
                name = "Server $server • ${source.label} • HLS Proxy",
                url = proxyUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = ""
                this.quality = qualityFromLabel(source.label)
                this.headers = emptyMap()
            }
        )
        VLXXLogger.logAndCopy(
            "HLS_PROXY_OK",
            "server=$server; label=${source.label}; source=${source.file}; local=$proxyUrl; manifestBytes=${manifest.length}"
        )
        return true
    }

    private suspend fun emitDirect(
        server: Int,
        source: PlayerSource,
        embedUrl: String,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Boolean {
        val lower = source.file.lowercase(Locale.ROOT)
        val type = when {
            source.type.contains("dash") || lower.contains(".mpd") -> ExtractorLinkType.DASH
            lower.contains(".mp4") || source.type.contains("mp4") -> ExtractorLinkType.VIDEO
            else -> return false
        }
        val headers = mediaHeaders(embedUrl)
        val request = Request.Builder().url(source.file).header("User-Agent", ua)
            .header("Referer", embedUrl).header("Origin", "https://play.vlstream.net")
            .header("Range", "bytes=0-1023").get().build()
        val playable = withContext(Dispatchers.IO) {
            runCatching {
                app.baseClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) return@use false
                    val ct = response.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    if (ct.contains("text/html") || ct.contains("json") || ct.contains("image/")) return@use false
                    val head = ByteArray(16)
                    val count = response.body?.byteStream()?.use { input ->
                        var read = 0
                        while (read < head.size) {
                            val n = input.read(head, read, head.size - read)
                            if (n <= 0) break
                            read += n
                        }
                        read
                    } ?: 0
                    val mp4Signature = count >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp"
                    ct.contains("video/") || ct.contains("dash+xml") || mp4Signature
                }
            }.getOrDefault(false)
        }
        if (!playable || !seen.add(source.file)) return false
        callback(
            newExtractorLink(name, "Server $server • ${source.label}", source.file, type) {
                this.referer = embedUrl
                this.quality = qualityFromLabel(source.label)
                this.headers = headers
            }
        )
        VLXXLogger.logAndCopy("DIRECT_OK", "server=$server; type=$type; url=${source.file}")
        return true
    }

    private suspend fun fetchPlayerSources(
        pageUrl: String,
        videoId: Int,
        server: Int
    ): Pair<String, List<PlayerSource>>? {
        val response = app.post(
            "$mainUrl/ajax.php",
            data = mapOf(
                "vlxx_server" to "1",
                "id" to videoId.toString(),
                "server" to server.toString()
            ),
            headers = ajaxHeaders(pageUrl),
            timeout = 18L
        )
        if (response.code !in 200..299) {
            VLXXLogger.logAndCopy("AJAX_ERROR", "server=$server; HTTP=${response.code}; body=${response.text.take(240)}")
            return null
        }
        val playerHtml = runCatching { JSONObject(response.text).optString("player") }.getOrDefault("")
        val embedUrl = extractPlayerFrame(playerHtml, pageUrl)
        if (embedUrl.isNullOrBlank()) {
            VLXXLogger.logAndCopy("AJAX_NO_IFRAME", "server=$server; response=${response.text.take(350)}")
            return null
        }
        val embedResponse = app.get(
            embedUrl,
            headers = mapOf(
                "User-Agent" to ua,
                "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
                "Referer" to pageUrl,
                "Origin" to mainUrl
            ),
            timeout = 18L
        )
        if (embedResponse.code !in 200..299) {
            VLXXLogger.logAndCopy("EMBED_ERROR", "server=$server; HTTP=${embedResponse.code}; url=$embedUrl")
            return embedUrl to emptyList()
        }
        val sources = parsePlayerSources(embedResponse.text, embedUrl)
        VLXXLogger.logAndCopy(
            "PLAYER_SOURCES",
            "server=$server; embed=$embedUrl; HTTP=${embedResponse.code}; sources=${sources.size}; " +
                sources.joinToString(" | ") { "${it.type}:${it.label}:${it.file}" }
        )
        return embedUrl to sources
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit
    ): Boolean {
        VLXXLogger.reset()
        val pageUrl = runCatching {
            JSONObject(data).optString("url").takeIf { it.startsWith("http", true) }
        }.getOrNull() ?: absoluteUrl(data)
        VLXXLogger.logAndCopy("LOADLINKS_START", "page=$pageUrl; casting=$isCasting")

        try {
            val pageResponse = app.get(pageUrl, headers = browserHeaders, timeout = 22L)
            if (pageResponse.code !in 200..299) {
                VLXXLogger.logAndCopy("DETAIL_HTTP_ERROR", "HTTP=${pageResponse.code}; url=$pageUrl")
                return false
            }
            val doc = pageResponse.document
            val videoId = doc.selectFirst("#video")?.attr("data-id")?.toIntOrNull()
                ?: Regex("""/(\d+)/?$""").find(pageUrl)?.groupValues?.get(1)?.toIntOrNull()
                ?: run {
                    VLXXLogger.logAndCopy("VIDEO_ID_MISSING", "url=$pageUrl; title=${doc.title()}")
                    return false
                }
            val servers = doc.select("#video-actions .video-server, .video-servers .video-server")
                .mapNotNull { it.id().removePrefix("server").toIntOrNull() }
                .distinct().sorted().ifEmpty { listOf(1) }.take(5)

            val seen = LinkedHashSet<String>()
            var added = 0
            VLXXLogger.logAndCopy("SERVERS", "videoId=$videoId; available=$servers")

            for (server in servers) {
                try {
                    val player = fetchPlayerSources(pageUrl, videoId, server)
                    if (player == null) continue
                    val (embedUrl, sources) = player
                    val before = added

                    for (source in sources) {
                        val handled = if (source.type.contains("hls", true) ||
                            source.file.contains("/manifest-", true) || source.file.contains(".m3u8", true)
                        ) {
                            emitHls(server, source, embedUrl, pageUrl, callback, seen)
                        } else {
                            emitDirect(server, source, embedUrl, callback, seen)
                        }
                        if (handled) added++
                    }

                    // Only if direct source parsing produced nothing, try CloudStream extractors.
                    if (added == before) {
                        val extractorBefore = added
                        runCatching {
                            loadExtractor(embedUrl, pageUrl, subtitleCallback) { link ->
                                if (seen.add(link.url)) {
                                    callback(link)
                                    added++
                                }
                            }
                        }.onFailure { VLXXLogger.logAndCopy("EXTRACTOR_ERROR", "server=$server; ${it.message}") }
                        if (added == extractorBefore) {
                            // Last resort only. The regular VLStream page is handled by window.__SRC above.
                            runCatching {
                                val resolved = app.get(
                                    embedUrl,
                                    headers = playerHeaders(embedUrl),
                                    interceptor = WebViewResolver(
                                        Regex("""/manifest-[^/]+/|\.m3u8(?:\?|$)|\.mp4(?:\?|$)""", RegexOption.IGNORE_CASE),
                                        timeout = 22_000L
                                    )
                                )
                                val found = resolved.url
                                if (found.startsWith("http", true) && !seen.contains(found)) {
                                    val fallbackSource = PlayerSource(
                                        found,
                                        if (found.contains(".mp4", true)) "mp4" else "hls",
                                        "Auto",
                                        ""
                                    )
                                    val ok = if (fallbackSource.type == "hls") {
                                        val response = app.get(found, headers = playerHeaders(embedUrl), timeout = 15L)
                                        val manifest = response.text
                                        if (response.code in 200..299 && manifest.trimStart().startsWith("#EXTM3U") &&
                                            probeTsSegment(manifest, found, embedUrl)
                                        ) {
                                            val proxy = VLXXProxy.register(manifest, found, embedUrl, ua)
                                            if (!proxy.isNullOrBlank() && seen.add(proxy)) {
                                                callback(newExtractorLink(name, "Server $server • WebView HLS Proxy", proxy, ExtractorLinkType.M3U8) {
                                                    this.referer = ""
                                                    this.headers = emptyMap()
                                                })
                                                true
                                            } else false
                                        } else false
                                    } else {
                                        emitDirect(server, fallbackSource, embedUrl, callback, seen)
                                    }
                                    if (ok) added++
                                }
                            }.onFailure { VLXXLogger.logAndCopy("WEBVIEW_FALLBACK_ERROR", "server=$server; ${it.message}") }
                        }
                    }
                    VLXXLogger.logAndCopy("SERVER_DONE", "server=$server; emitted=${added - before}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VLXXLogger.logAndCopy("SERVER_ERROR", "server=$server; ${e.stackTraceToString().take(1200)}")
                }
            }

            VLXXLogger.logAndCopy("LOADLINKS_DONE", "videoId=$videoId; links=$added; servers=$servers")
            return added > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            VLXXLogger.logAndCopy("LOADLINKS_ERROR", "page=$pageUrl\n${e.stackTraceToString().take(1800)}")
            return false
        }
    }
}
