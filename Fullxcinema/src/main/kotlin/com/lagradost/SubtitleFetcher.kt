package com.lagradost

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.fullxcinema.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlin.math.abs

object SubtitleFetcher {
    private val OPENSUBTITLES_API_KEY: String get() = FxcPrefs.getKey(FxcPrefs.KEY_OPENSUB_API, BuildConfig.OPENSUBTITLES_API_KEY)
    private val SUBDL_API_KEY: String get() = FxcPrefs.getKey(FxcPrefs.KEY_SUBDL_API, BuildConfig.SUBDL_API_KEY)
    private val WYZIE_API_KEY: String get() = FxcPrefs.getKey(FxcPrefs.KEY_WYZIE_API, BuildConfig.WYZIE_API_KEY)
    private val TMDB_API_KEY: String get() = FxcPrefs.getKey(FxcPrefs.KEY_TMDB_API, BuildConfig.TMDB_API_KEY)

    private const val OS_UA = "Emv v3"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
    private const val TMDB_PROXY = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    private const val MAX_ARCHIVE_BYTES = 2_097_152

    private val FOREIGN_LANGS = listOf("ko" to "kor", "ja" to "jpn", "zh" to "chi")
    private const val TARGET_OS_VI = 2
    private const val TARGET_OS_EN = 1
    private const val TARGET_OS_FOREIGN = 1
    private const val TARGET_SD_VI = 2
    private const val TARGET_SD_EN = 1
    private const val TARGET_SD_FOREIGN = 1
    private const val TARGET_WZ_VI = 2
    private const val TARGET_WZ_EN = 1
    private const val TARGET_WZ_FOREIGN = 1
    private const val TARGET_SC_VI = 2
    private const val TARGET_SC_EN = 1

    private val subSeq = AtomicInteger(0)
    private val tmdbHosts = listOf(TMDB_PROXY, "https://api.tmdb.org/3", "https://api.themoviedb.org/3")
    private val noiseTokens = setOf(
        "the", "a", "an", "of", "and", "in", "to", "for", "on", "at", "by",
        "movie", "film", "hd", "fhd", "uhd", "1080p", "720p", "480p", "2160p",
        "bluray", "bdrip", "brrip", "webrip", "web", "dl", "hdtv", "dvdrip",
        "x264", "x265", "h264", "h265", "hevc", "aac", "ac3", "dts", "10bit",
        "yify", "yts", "psa", "eng", "vie", "vi", "en", "sub", "subtitle", "subtitles"
    )

    private val httpClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    data class Query(
        val imdbId: String?,
        val tmdbId: String?,
        val title: String,
        val year: Int?,
        val season: Int?,
        val episode: Int?,
        val isSeries: Boolean
    )

    private data class SubCandidate(val langCode: String, val label: String, val url: String, val score: Int)
    private data class ResolvedMeta(val imdbId: String?, val tmdbId: String?, val title: String?, val year: Int?)

    suspend fun fetch(q: Query, cb: (SubtitleFile) -> Unit): Int = withContext(Dispatchers.IO) {
        val pool: ExecutorService = Executors.newFixedThreadPool(10)
        val seen = HashSet<String>()
        try {
            val resolved = resolveMeta(q)
            FxcLog.log(
                "Subs",
                "Tìm song song (OpenSubs+SubDL+Wyzie+SubCat) | imdb=${resolved.imdbId ?: "-"} tmdb=${resolved.tmdbId ?: "-"} title=${resolved.title ?: q.title} year=${resolved.year ?: "-"}"
            )
            val tasks = ArrayList<Future<List<SubCandidate>>>()
            tasks.add(pool.submit(Callable { fromOpenSubtitlesQuota(resolved, q.season, q.episode, q.isSeries, "vi", "vie", TARGET_OS_VI) }))
            tasks.add(pool.submit(Callable { fromOpenSubtitlesQuota(resolved, q.season, q.episode, q.isSeries, "en", "eng", TARGET_OS_EN) }))
            for ((code, os3) in FOREIGN_LANGS) {
                tasks.add(pool.submit(Callable { fromOpenSubtitlesQuota(resolved, q.season, q.episode, q.isSeries, code, os3, TARGET_OS_FOREIGN) }))
            }
            tasks.add(pool.submit(Callable { fromSubDlQuota(resolved, q.season, q.episode, q.isSeries) }))
            for ((lang, quota) in listOf(
                "vi" to TARGET_WZ_VI,
                "en" to TARGET_WZ_EN,
                "ko" to TARGET_WZ_FOREIGN,
                "ja" to TARGET_WZ_FOREIGN,
                "zh" to TARGET_WZ_FOREIGN
            )) {
                tasks.add(pool.submit(Callable { fromWyzieLang(resolved, q.season, q.episode, q.isSeries, lang, quota) }))
            }
            tasks.add(pool.submit(Callable { fromSubtitleCatQuota(resolved, q.season, q.episode, q.isSeries) }))

            val merged = ArrayList<SubCandidate>(20)
            val deadline = System.currentTimeMillis() + 18_000L
            for (f in tasks) {
                val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(350L)
                runCatching { f.get(rem, TimeUnit.MILLISECONDS) }.getOrNull()?.let { merged.addAll(it) }
            }

            val dedup = merged.distinctBy { it.url }.sortedWith(
                compareBy<SubCandidate> {
                    when (it.langCode) { "vi" -> 0; "en" -> 1; else -> 2 }
                }.thenByDescending { it.score }
            )
            val hasVi = dedup.any { it.langCode == "vi" }

            if (!hasVi && dedup.isNotEmpty()) {
                val src = dedup.firstOrNull { it.langCode != "vi" && it.langCode != "en" } ?: dedup.first()
                try {
                    val srcBytes = httpGetBytes(src.url, mapOf("User-Agent" to BROWSER_UA))
                    if (srcBytes != null && srcBytes.isNotEmpty()) {
                        val srcText = decodeTextBytes(srcBytes)
                        if (looksLikeSubtitle(srcText)) {
                            val viText = AutoSub.translateSrtWithGroqToVi(srcText, src.langCode)
                            if (looksLikeSubtitle(viText)) {
                                val hostedVi = LocalSubServer.publish("auto_vi_${subSeq.incrementAndGet()}.srt", viText.toByteArray(Charsets.UTF_8))
                                if (seen.add(hostedVi)) {
                                    cb(SubtitleFile("Tiếng Việt [Tự dịch từ ${langLabel(src.langCode)}]", hostedVi))
                                    FxcLog.log("Subs", "Đã tự dịch sang Tiếng Việt từ: ${src.label}")
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    FxcLog.log("Subs", "Tự dịch SRT lỗi: ${t.message}")
                }
            }

            dedup.forEach { c ->
                if (seen.add(c.url)) cb(SubtitleFile(c.label, c.url))
            }
            FxcLog.log("Subs", "Tổng phụ đề online trả về: ${seen.size} (hasViOriginal=$hasVi)")
        } catch (t: Throwable) {
            FxcLog.log("Subs", "Lỗi tìm phụ đề: ${t.message}")
        } finally {
            pool.shutdownNow()
        }
        seen.size
    }

    private fun isLatinText(s: String?): Boolean {
        val t = s?.trim().orEmpty()
        val letters = t.filter { it.isLetter() }
        if (letters.isEmpty()) return false
        return letters.count { it.code < 0x0250 }.toDouble() / letters.length >= 0.7
    }

    private fun normTokens(s: String): Set<String> {
        val cleaned = Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
            .lowercase()
            .replace(Regex("""\((?:19|20)\d{2}\)"""), " ")
            .replace(Regex("""\bs\d{1,2}e\d{1,2}\b"""), " ")
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
        return cleaned.split(" ").filter {
            it.isNotBlank() && it !in noiseTokens && (it.length >= 2 || it.any { c -> c.code > 0x024F })
        }.toSet()
    }

    private fun isYearCompatible(expectedYear: Int?, candidateYear: Int?): Boolean {
        if (expectedYear == null || expectedYear < 1900) return true
        if (candidateYear == null || candidateYear < 1900) return true
        return abs(expectedYear - candidateYear) <= 1
    }

    private fun isTitleMatch(expectedTitle: String?, expectedYear: Int?, candidateText: String, candidateYear: Int? = null): Boolean {
        val exp = expectedTitle?.trim().orEmpty()
        if (exp.isBlank() || candidateText.isBlank()) return false
        val cYear = candidateYear ?: Regex("""\b((?:19|20)\d{2})\b""").find(candidateText)?.groupValues?.get(1)?.toIntOrNull()
        if (!isYearCompatible(expectedYear, cYear)) return false
        val expTokens = normTokens(exp)
        val candTokens = normTokens(candidateText)
        if (expTokens.isEmpty() || candTokens.isEmpty()) return false
        val ratio = expTokens.count { it in candTokens }.toDouble() / expTokens.size.toDouble()
        return ratio >= if (expTokens.size <= 2) 1.0 else 0.75
    }

    private fun isEpisodeMatch(text: String, season: Int?, episode: Int?): Boolean {
        if (season == null || episode == null) return true
        val l = text.lowercase()
        val s2 = season.toString().padStart(2, '0')
        val e2 = episode.toString().padStart(2, '0')
        return Regex("""s0*$season[.\s_-]*e0*$episode\b|\b${season}x0*$episode\b|\bs${s2}e${e2}\b""").containsMatchIn(l)
    }

    private fun resolveMeta(q: Query): ResolvedMeta {
        var effImdb = q.imdbId?.trim()?.takeIf { it.startsWith("tt") }
        var effTmdb = q.tmdbId?.trim()?.takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }
        var effTitle = q.title.trim().takeIf { it.isNotBlank() }
        var effYear = q.year
        val kind = if (q.isSeries) "tv" else "movie"

        fun matchesQuery(obj: JSONObject, trustNonLatinYearMatch: Boolean = false): Boolean {
            val candTitle = obj.optString("title").ifBlank { obj.optString("name") }
            val candOrig = obj.optString("original_title").ifBlank { obj.optString("original_name") }
            val candYear = obj.optString("release_date").ifBlank { obj.optString("first_air_date") }.take(4).toIntOrNull()
            if (q.title.isBlank()) return true
            if (isTitleMatch(q.title, q.year, candTitle, candYear) || isTitleMatch(q.title, q.year, candOrig, candYear)) return true
            return trustNonLatinYearMatch && isYearCompatible(q.year, candYear) && (!isLatinText(candTitle) || !isLatinText(candOrig))
        }

        if (TMDB_API_KEY.isNotBlank() && !TMDB_API_KEY.startsWith("YOUR_")) {
            if (effTmdb != null) {
                for (host in tmdbHosts) {
                    val txt = httpGetText("$host/$kind/$effTmdb?api_key=$TMDB_API_KEY&append_to_response=external_ids", mapOf("Accept" to "application/json")) ?: continue
                    val obj = runCatching { JSONObject(txt) }.getOrNull() ?: continue
                    if (!matchesQuery(obj, trustNonLatinYearMatch = true)) {
                        FxcLog.log("Subs", "Hủy tmdbId sai ($effTmdb)")
                        effTmdb = null; effImdb = null; break
                    }
                    if (effImdb == null) {
                        effImdb = obj.optString("imdb_id").ifBlank { obj.optJSONObject("external_ids")?.optString("imdb_id").orEmpty() }.takeIf { it.startsWith("tt") }
                    }
                    if (effTitle == null) {
                        val tmdbTitle = obj.optString("title").ifBlank { obj.optString("name") }
                        if (isLatinText(tmdbTitle)) effTitle = tmdbTitle
                    }
                    if (effYear == null) effYear = obj.optString("release_date").ifBlank { obj.optString("first_air_date") }.take(4).toIntOrNull()
                    break
                }
            }
            if (effImdb != null && effTmdb == null) {
                for (host in tmdbHosts) {
                    val txt = httpGetText("$host/find/$effImdb?api_key=$TMDB_API_KEY&external_source=imdb_id", mapOf("Accept" to "application/json")) ?: continue
                    val obj = runCatching { JSONObject(txt) }.getOrNull() ?: continue
                    val first = obj.optJSONArray(if (q.isSeries) "tv_results" else "movie_results")?.optJSONObject(0) ?: continue
                    if (!matchesQuery(first, trustNonLatinYearMatch = true)) {
                        FxcLog.log("Subs", "Hủy imdbId sai ($effImdb)")
                        effImdb = null; break
                    }
                    effTmdb = first.optInt("id", 0).takeIf { it > 0 }?.toString()
                    if (effTitle == null) {
                        val tmdbTitle = first.optString("title").ifBlank { first.optString("name") }
                        if (isLatinText(tmdbTitle)) effTitle = tmdbTitle
                    }
                    if (effYear == null) effYear = first.optString("release_date").ifBlank { first.optString("first_air_date") }.take(4).toIntOrNull()
                    break
                }
            }
            if (effImdb == null && effTmdb == null && effTitle != null) {
                val enc = URLEncoder.encode(effTitle, "UTF-8")
                val yParam = if (effYear != null) (if (q.isSeries) "&first_air_date_year=$effYear" else "&year=$effYear") else ""
                for (host in tmdbHosts) {
                    val txt = httpGetText("$host/search/$kind?api_key=$TMDB_API_KEY&query=$enc$yParam", mapOf("Accept" to "application/json")) ?: continue
                    val results = runCatching { JSONObject(txt).optJSONArray("results") }.getOrNull() ?: continue
                    var matched: JSONObject? = null
                    for (i in 0 until results.length()) {
                        val item = results.optJSONObject(i) ?: continue
                        if (matchesQuery(item)) { matched = item; break }
                    }
                    if (matched == null) continue
                    val tid = matched.optInt("id", 0)
                    if (tid > 0) {
                        effTmdb = tid.toString()
                        val extTxt = httpGetText("$host/$kind/$tid/external_ids?api_key=$TMDB_API_KEY", mapOf("Accept" to "application/json"))
                        if (!extTxt.isNullOrBlank()) {
                            effImdb = runCatching { JSONObject(extTxt).optString("imdb_id") }.getOrNull()?.takeIf { it.startsWith("tt") }
                        }
                        break
                    }
                }
            }
        }
        return ResolvedMeta(effImdb, effTmdb, effTitle, effYear)
    }

    private fun fromOpenSubtitlesQuota(meta: ResolvedMeta, season: Int?, episode: Int?, isSeries: Boolean, normLang: String, os3Lang: String, quota: Int): List<SubCandidate> {
        val labelBase = langLabel(normLang)
        val out = ArrayList<SubCandidate>(quota)
        val imdbDigits = meta.imdbId?.removePrefix("tt")?.trim()?.takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }

        if (OPENSUBTITLES_API_KEY.isNotBlank() && !OPENSUBTITLES_API_KEY.startsWith("YOUR_")) {
            val params = StringBuilder("languages=$normLang&order_by=download_count")
            val byQueryOnly = imdbDigits.isNullOrBlank() && meta.tmdbId.isNullOrBlank()
            when {
                !imdbDigits.isNullOrBlank() -> params.append("&imdb_id=${imdbDigits.trimStart('0').ifEmpty { imdbDigits }}")
                !meta.tmdbId.isNullOrBlank() -> params.append("&tmdb_id=${meta.tmdbId}")
                !meta.title.isNullOrBlank() -> params.append("&query=${URLEncoder.encode(meta.title, "UTF-8")}")
                else -> return out
            }
            if (isSeries) {
                season?.let { params.append("&season_number=$it") }
                episode?.let { params.append("&episode_number=$it") }
            }
            val headers = mapOf("Api-Key" to OPENSUBTITLES_API_KEY, "User-Agent" to OS_UA, "Accept" to "application/json")
            val res = httpGetText("https://api.opensubtitles.com/api/v1/subtitles?$params", headers)
            val arr = res?.let { runCatching { JSONObject(it).optJSONArray("data") }.getOrNull() }
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (out.size >= quota) break
                    val attr = arr.optJSONObject(i)?.optJSONObject("attributes") ?: continue
                    val fd = attr.optJSONObject("feature_details")
                    val fYear = fd?.optInt("year", 0)?.takeIf { it > 1900 }
                    val fName = fd?.optString("movie_name").orEmpty().ifBlank { fd?.optString("parent_title").orEmpty() }.ifBlank { fd?.optString("title").orEmpty() }
                    if (isSeries && season != null && episode != null && (fd?.optInt("season_number", -1) != season || fd.optInt("episode_number", -1) != episode)) continue
                    if (!isYearCompatible(meta.year, fYear)) continue
                    if (byQueryOnly && !isTitleMatch(meta.title, meta.year, fName, fYear)) continue
                    val fileId = attr.optJSONArray("files")?.optJSONObject(0)?.optLong("file_id", 0L) ?: 0L
                    if (fileId <= 0L) continue
                    val dlJson = httpPostJson("https://api.opensubtitles.com/api/v1/download", """{"file_id":$fileId,"sub_format":"srt"}""", headers) ?: continue
                    val link = runCatching { JSONObject(dlJson).optString("link") }.getOrNull().orEmpty()
                    if (!link.startsWith("http")) continue
                    val hosted = extractAndHostSubtitle(link, emptyMap(), season, episode, "OpenSubs-API") ?: continue
                    val idx = out.size + 1
                    out.add(SubCandidate(normLang, "$labelBase #$idx [OpenSubs]", hosted, 160 - idx))
                }
            }
        }

        if (out.size < quota) {
            val restUrls = ArrayList<String>(2)
            if (!imdbDigits.isNullOrBlank()) {
                val cleanDigits = imdbDigits.trimStart('0').ifEmpty { imdbDigits }
                if (isSeries && season != null && episode != null) restUrls.add("https://rest.opensubtitles.org/search/episode-$episode/imdbid-$cleanDigits/season-$season/sublanguageid-$os3Lang")
                else if (!isSeries) restUrls.add("https://rest.opensubtitles.org/search/imdbid-$cleanDigits/sublanguageid-$os3Lang")
            } else if (!meta.title.isNullOrBlank()) {
                val q = URLEncoder.encode(meta.title, "UTF-8").replace("+", "%20")
                if (isSeries && season != null && episode != null) restUrls.add("https://rest.opensubtitles.org/search/episode-$episode/query-$q/season-$season/sublanguageid-$os3Lang")
                else if (!isSeries) restUrls.add("https://rest.opensubtitles.org/search/query-$q/sublanguageid-$os3Lang")
            }
            for (restUrl in restUrls) {
                if (out.size >= quota) break
                val jsonText = httpGetText(restUrl, mapOf("User-Agent" to "TemporaryUserAgent", "X-User-Agent" to "TemporaryUserAgent")) ?: continue
                if (!jsonText.trimStart().startsWith("[")) continue
                val arr = runCatching { JSONArray(jsonText) }.getOrNull() ?: continue
                val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .sortedWith(compareBy<JSONObject> { if (it.optString("SubFormat", "").lowercase() in listOf("srt", "vtt")) 0 else 1 }
                        .thenByDescending { it.optString("SubDownloadsCnt").toIntOrNull() ?: 0 })
                for (item in items) {
                    if (out.size >= quota) break
                    val movieName = item.optString("MovieName")
                    val movieYear = item.optString("MovieYear").toIntOrNull()
                    if (isSeries && season != null && episode != null && (item.optString("SeriesSeason").toIntOrNull() != season || item.optString("SeriesEpisode").toIntOrNull() != episode)) continue
                    if (!isYearCompatible(meta.year, movieYear)) continue
                    if (imdbDigits.isNullOrBlank() && !isTitleMatch(meta.title, meta.year, movieName, movieYear)) continue
                    val fmt = item.optString("SubFormat").lowercase()
                    if (fmt.isNotBlank() && fmt !in listOf("srt", "vtt", "ass", "ssa")) continue
                    val idFile = item.optString("IDSubtitleFile")
                    val gzLink = item.optString("SubDownloadLink")
                    val stremioUtf8 = if (idFile.isNotBlank()) "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/$idFile" else ""
                    val hosted = (if (stremioUtf8.isNotBlank()) extractAndHostSubtitle(stremioUtf8, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: (if (gzLink.startsWith("http")) extractAndHostSubtitle(gzLink, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: continue
                    val idx = out.size + 1
                    out.add(SubCandidate(normLang, "$labelBase #$idx [OpenSubs]", hosted, 150 - idx))
                }
            }
        }

        if (out.size < quota && !meta.imdbId.isNullOrBlank()) {
            val mediaKey = when {
                isSeries && season != null && episode != null -> "series/${meta.imdbId}:$season:$episode"
                !isSeries -> "movie/${meta.imdbId}"
                else -> return out
            }
            val arr = httpGetText("https://opensubtitles-v3.strem.io/subtitles/$mediaKey.json")
                ?.let { runCatching { JSONObject(it).optJSONArray("subtitles") }.getOrNull() }
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (out.size >= quota) break
                    val o = arr.optJSONObject(i) ?: continue
                    if (normalizeLang(o.optString("lang")) != normLang) continue
                    val url = o.optString("url").takeIf { it.startsWith("http") } ?: continue
                    val hosted = extractAndHostSubtitle(url, emptyMap(), season, episode, "OpenSubs-v3") ?: continue
                    val idx = out.size + 1
                    out.add(SubCandidate(normLang, "$labelBase #$idx [OpenSubs]", hosted, 130 - idx))
                }
            }
        }
        return out
    }

    private fun fromSubDlQuota(meta: ResolvedMeta, season: Int?, episode: Int?, isSeries: Boolean): List<SubCandidate> {
        val out = ArrayList<SubCandidate>(TARGET_SD_VI + TARGET_SD_EN + TARGET_SD_FOREIGN)
        if (SUBDL_API_KEY.isNotBlank() && !SUBDL_API_KEY.startsWith("YOUR_")) {
            val params = ArrayList<String>().apply { add("api_key=${URLEncoder.encode(SUBDL_API_KEY, "UTF-8")}") }
            val byNameOnly = meta.imdbId.isNullOrBlank() && meta.tmdbId.isNullOrBlank()
            when {
                !meta.imdbId.isNullOrBlank() -> params.add("imdb_id=${meta.imdbId}")
                !meta.tmdbId.isNullOrBlank() -> params.add("tmdb_id=${meta.tmdbId}")
                !meta.title.isNullOrBlank() -> params.add("film_name=${URLEncoder.encode(meta.title, "UTF-8")}")
                else -> return out
            }
            if (isSeries) {
                params.add("type=tv"); season?.let { params.add("season_number=$it") }; episode?.let { params.add("episode_number=$it") }
            } else params.add("type=movie")
            meta.year?.let { params.add("year=$it") }
            params.add("languages=VI,EN,KO,JA,ZH")
            params.add("subs_per_page=25")

            val arr = httpGetText("https://api.subdl.com/api/v1/subtitles?${params.joinToString("&")}")
                ?.let { runCatching { JSONObject(it).optJSONArray("subtitles") }.getOrNull() }
            if (arr != null) {
                var viCount = 0; var enCount = 0; var foreignCount = 0
                for (i in 0 until arr.length()) {
                    if (viCount >= TARGET_SD_VI && enCount >= TARGET_SD_EN && foreignCount >= TARGET_SD_FOREIGN) break
                    val o = arr.optJSONObject(i) ?: continue
                    val code = normalizeLang(o.optString("lang").ifBlank { o.optString("language") })
                    if (code == "vi" && viCount >= TARGET_SD_VI) continue
                    if (code == "en" && enCount >= TARGET_SD_EN) continue
                    if (code != "vi" && code != "en" && (code !in listOf("ko", "ja", "zh") || foreignCount >= TARGET_SD_FOREIGN)) continue
                    val relName = o.optString("release_name").ifBlank { o.optString("name") }
                    if (isSeries && season != null && episode != null && (o.optInt("season", -1) != season || o.optInt("episode", -1) != episode) && !isEpisodeMatch(relName, season, episode)) continue
                    if (byNameOnly && !isTitleMatch(meta.title, meta.year, relName)) continue
                    val rawUrl = o.optString("url").ifBlank { o.optString("download_url") }.ifBlank { continue }
                    val full = when { rawUrl.startsWith("http") -> rawUrl; rawUrl.startsWith("/") -> "https://dl.subdl.com$rawUrl"; else -> "https://dl.subdl.com/$rawUrl" }
                    val hosted = extractAndHostSubtitle(full, mapOf("Referer" to "https://subdl.com/"), season, episode, "SubDL") ?: continue
                    when (code) {
                        "vi" -> { viCount++; out.add(SubCandidate("vi", "Tiếng Việt #$viCount [SubDL]", hosted, 145 - viCount)) }
                        "en" -> { enCount++; out.add(SubCandidate("en", "English #$enCount [SubDL]", hosted, 95 - enCount)) }
                        else -> { foreignCount++; out.add(SubCandidate(code, "${langLabel(code)} #$foreignCount [SubDL]", hosted, 70 - foreignCount)) }
                    }
                }
                if (out.isNotEmpty()) return out
            }
        }

        val pageBase = resolveSubDlPageUrl(meta.imdbId, meta.title, meta.year, isSeries) ?: return out
        val cleanBase = pageBase.trimEnd('/')
        var viCount = 0
        for (dl in scrapeSubDlLangLinks("$cleanBase/vietnamese", episode)) {
            if (viCount >= TARGET_SD_VI) break
            val hosted = extractAndHostSubtitle(dl, mapOf("Referer" to "$cleanBase/vietnamese"), season, episode, "SubDL") ?: continue
            viCount++; out.add(SubCandidate("vi", "Tiếng Việt #$viCount [SubDL]", hosted, 140 - viCount))
        }
        var enCount = 0
        for (dl in scrapeSubDlLangLinks("$cleanBase/english", episode)) {
            if (enCount >= TARGET_SD_EN) break
            val hosted = extractAndHostSubtitle(dl, mapOf("Referer" to "$cleanBase/english"), season, episode, "SubDL") ?: continue
            enCount++; out.add(SubCandidate("en", "English #$enCount [SubDL]", hosted, 90 - enCount))
        }
        return out
    }

    private fun resolveSubDlPageUrl(imdbId: String?, title: String?, year: Int?, isSeries: Boolean): String? {
        val queries = ArrayList<String>(3)
        if (!imdbId.isNullOrBlank()) queries.add(imdbId)
        if (!title.isNullOrBlank()) {
            val clean = title.replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "").trim()
            if (year != null && year > 1900) queries.add("$clean $year")
            queries.add(clean)
        }
        val linkRx = Regex("""href="(https://subdl\.com/subtitle/sd[^"'\s]+|/subtitle/sd[^"'\s]+)"[^>]*>([^<]*)""", RegexOption.IGNORE_CASE)
        for (q in queries.distinct()) {
            val html = httpGetText("https://subdl.com/search/${URLEncoder.encode(q, "UTF-8")}") ?: continue
            val matched = linkRx.findAll(html).map { m ->
                val raw = m.groupValues[1]
                val url = if (raw.startsWith("http")) raw else "https://subdl.com$raw"
                val slug = runCatching { URLDecoder.decode(url.substringAfterLast('/'), "UTF-8") }.getOrDefault("")
                url to "$slug ${m.groupValues[2]}"
            }.distinctBy { it.first }.firstOrNull { (u, txt) ->
                (if (isSeries) u.contains("/tv/") else !u.contains("/tv/")) && (q.startsWith("tt") || isTitleMatch(title, year, txt))
            }
            if (matched != null) return matched.first
        }
        return null
    }

    private fun scrapeSubDlLangLinks(pageUrl: String, episode: Int?): List<String> {
        val html = httpGetText(pageUrl) ?: return emptyList()
        val epTag = episode?.let { "e" + it.toString().padStart(2, '0') }
        return Regex("""href="(https://dl\.subdl\.com/subtitle/[^"'\s]+)"""")
            .findAll(html).map { m ->
                val ctx = html.substring((m.range.first - 500).coerceAtLeast(0), m.range.first).lowercase()
                var score = 10
                if (epTag != null && (ctx.contains(epTag) || ctx.contains("complete"))) score += 50
                if (ctx.contains("hearing impaired") || ctx.contains("sdh")) score -= 5
                score to m.groupValues[1]
            }.sortedByDescending { it.first }.map { it.second }.toList()
    }

    private fun fromWyzieLang(
        meta: ResolvedMeta,
        season: Int?,
        episode: Int?,
        isSeries: Boolean,
        lang: String,
        quota: Int
    ): List<SubCandidate> {
        val out = ArrayList<SubCandidate>(quota)
        val apiKey = WYZIE_API_KEY.trim()
        if (apiKey.isBlank() || apiKey.startsWith("YOUR_")) return out
        val id = meta.imdbId?.takeIf { it.startsWith("tt") } ?: meta.tmdbId ?: return out
        val params = StringBuilder("id=$id&language=$lang&key=${URLEncoder.encode(apiKey, "UTF-8")}")
        if (isSeries && season != null && episode != null) params.append("&season=$season&episode=$episode")
        val body = httpGetText("https://sub.wyzie.io/search?$params", mapOf("User-Agent" to BROWSER_UA, "Accept" to "application/json")) ?: return out
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return out
        var count = 0
        for (i in 0 until arr.length()) {
            if (count >= quota) break
            val o = arr.optJSONObject(i) ?: continue
            val rawUrl = o.optString("url").trim().takeIf { it.startsWith("http") } ?: continue
            val bytes = httpGetBytes(rawUrl, mapOf("User-Agent" to BROWSER_UA)) ?: continue
            val text = decodeTextBytes(bytes)
            if (!looksLikeSubtitle(text)) continue
            val ext = detectExt(text, o.optString("format").ifBlank { rawUrl })
            val hosted = LocalSubServer.publish("wz_${lang}_${subSeq.incrementAndGet()}.$ext", text.toByteArray(Charsets.UTF_8))
            count++
            val score = when (lang) { "vi" -> 155 - count; "en" -> 100 - count; else -> 75 - count }
            out.add(SubCandidate(lang, "${langLabel(lang)} #$count [Wyzie]", hosted, score))
        }
        if (out.isNotEmpty()) FxcLog.log("Subs", "Wyzie [$lang] trả ${out.size} phụ đề")
        return out
    }

    private fun fromSubtitleCatQuota(meta: ResolvedMeta, season: Int?, episode: Int?, isSeries: Boolean): List<SubCandidate> {
        val out = ArrayList<SubCandidate>()
        val title = meta.title?.trim().orEmpty().ifBlank { return out }
        val queries = LinkedHashSet<String>().apply {
            if (isSeries && season != null && episode != null) add("$title S%02dE%02d".format(season, episode))
            else if (meta.year != null) add("$title ${meta.year}")
            add(title)
        }
        val detailPaths = LinkedHashSet<String>()
        val pageLinkRx = Regex("""href="(subs/[^"]+\.html)"""", RegexOption.IGNORE_CASE)
        for (q in queries) {
            if (detailPaths.size >= 3) break
            val html = httpGetText("https://www.subtitlecat.com/index.php?search=${URLEncoder.encode(q, "UTF-8")}", mapOf("User-Agent" to BROWSER_UA)) ?: continue
            for (m in pageLinkRx.findAll(html)) {
                val p = m.groupValues[1]
                val decodedName = runCatching { URLDecoder.decode(p.substringAfterLast('/').removeSuffix(".html"), "UTF-8") }.getOrDefault(p)
                if (!isTitleMatch(title, meta.year, decodedName)) continue
                if (isSeries && !isEpisodeMatch(decodedName, season, episode)) continue
                detailPaths.add(if (p.startsWith("http")) p else "https://www.subtitlecat.com/$p")
                if (detailPaths.size >= 3) break
            }
        }
        var viCount = 0; var enCount = 0
        val dlViRx = Regex("""(?:id="download_vi"[^>]*href="([^"]+)"|href="([^"]+-vi\.srt)")""", RegexOption.IGNORE_CASE)
        val dlEnRx = Regex("""(?:id="download_en"[^>]*href="([^"]+)"|href="([^"]+-en\.srt)")""", RegexOption.IGNORE_CASE)

        fun tryHost(pathOrUrl: String, lang: String, idx: Int): Boolean {
            val full = when { pathOrUrl.startsWith("http") -> pathOrUrl; pathOrUrl.startsWith("/") -> "https://www.subtitlecat.com$pathOrUrl"; else -> "https://www.subtitlecat.com/$pathOrUrl" }
            val bytes = httpGetBytes(full, mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://www.subtitlecat.com/")) ?: return false
            val text = decodeTextBytes(bytes)
            if (!looksLikeSubtitle(text)) return false
            val hosted = LocalSubServer.publish("sc_${lang}_${subSeq.incrementAndGet()}.${detectExt(text, full)}", text.toByteArray(Charsets.UTF_8))
            out.add(SubCandidate(lang, if (lang == "vi") "Tiếng Việt #$idx [SubCat]" else "English #$idx [SubCat]", hosted, if (lang == "vi") 138 - idx else 88 - idx))
            return true
        }

        for (page in detailPaths) {
            if (viCount >= TARGET_SC_VI && enCount >= TARGET_SC_EN) break
            val html = httpGetText(page, mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://www.subtitlecat.com/")) ?: continue
            if (viCount < TARGET_SC_VI) {
                val m = dlViRx.find(html)
                val href = m?.groupValues?.get(1)?.ifBlank { m.groupValues[2] }.orEmpty()
                if (href.isNotBlank() && tryHost(href, "vi", viCount + 1)) viCount++
            }
            if (enCount < TARGET_SC_EN) {
                val m = dlEnRx.find(html)
                val href = m?.groupValues?.get(1)?.ifBlank { m.groupValues[2] }.orEmpty()
                if (href.isNotBlank() && tryHost(href, "en", enCount + 1)) enCount++
            }
        }
        FxcLog.log("Subs", "SubtitleCat trả ${out.size} phụ đề (vi=$viCount en=$enCount)")
        return out
    }

    private fun extractAndHostSubtitle(url: String, headers: Map<String, String>, season: Int?, episode: Int?, sourceTag: String): String? {
        val raw = httpGetBytes(url, headers) ?: return null
        if (raw.size < 16) return null
        if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte()) {
            var bestScore = -1; var bestExt = "srt"; var bestText: String? = null
            try {
                ZipInputStream(ByteArrayInputStream(raw)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val name = entry.name.lowercase()
                        if (name.contains("__macosx") || name.contains("sample")) continue
                        if (!name.endsWith(".srt") && !name.endsWith(".vtt") && !name.endsWith(".ass") && !name.endsWith(".ssa")) continue
                        val entryBytes = readBoundedBytes(zis, MAX_ARCHIVE_BYTES)
                        val text = decodeTextBytes(entryBytes)
                        if (!looksLikeSubtitle(text)) continue
                        var score = when { name.endsWith(".srt") -> 40; name.endsWith(".vtt") -> 35; else -> 25 }
                        if (episode != null && Regex("""(s0?${season ?: 1}.?e0?$episode\b|\b${season ?: 1}x0?$episode\b|\be0?$episode\b)""").containsMatchIn(name)) score += 200
                        score += minOf(entryBytes.size / 1024, 150)
                        if (score > bestScore) { bestScore = score; bestExt = detectExt(text, name); bestText = text }
                    }
                }
            } catch (_: Throwable) { return null }
            return bestText?.let { LocalSubServer.publish("sub_${subSeq.incrementAndGet()}.$bestExt", it.toByteArray(Charsets.UTF_8)) }
        }
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                LocalSubServer.publish("sub_${subSeq.incrementAndGet()}.${detectExt(text)}", text.toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) { null }
        }
        val isRar = raw.size >= 4 && raw[0] == 0x52.toByte() && raw[1] == 0x61.toByte() && raw[2] == 0x72.toByte() && raw[3] == 0x21.toByte()
        val is7z = raw.size >= 6 && raw[0] == 0x37.toByte() && raw[1] == 0x7A.toByte() && raw[2] == 0xBC.toByte() && raw[3] == 0xAF.toByte()
        if (isRar || is7z) { FxcLog.log("Subs", "$sourceTag bỏ qua ${if (isRar) "RAR" else "7z"}"); return null }
        val text = decodeTextBytes(raw)
        if (!looksLikeSubtitle(text)) return null
        return LocalSubServer.publish("sub_${subSeq.incrementAndGet()}.${detectExt(text)}", text.toByteArray(Charsets.UTF_8))
    }

    private fun httpGetBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray? = runCatching {
        val rb = Request.Builder().url(url).header("User-Agent", BROWSER_UA)
        headers.forEach { (k, v) -> rb.header(k, v) }
        httpClient.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.byteStream()?.let { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
        }
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun httpGetText(url: String, headers: Map<String, String> = emptyMap()): String? =
        httpGetBytes(url, headers)?.toString(Charsets.UTF_8)

    private fun httpPostJson(url: String, jsonBody: String, headers: Map<String, String>): String? = runCatching {
        val rb = Request.Builder().url(url).post(jsonBody.toRequestBody("application/json".toMediaTypeOrNull()))
        headers.forEach { (k, v) -> rb.header(k, v) }
        httpClient.newCall(rb.build()).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
    }.getOrNull()

    private fun readBoundedBytes(stream: InputStream, limit: Int): ByteArray {
        val buf = ByteArray(8192); val out = ByteArrayOutputStream(); var total = 0
        while (total < limit) {
            val n = stream.read(buf, 0, minOf(buf.size, limit - total))
            if (n <= 0) break
            out.write(buf, 0, n); total += n
        }
        return out.toByteArray()
    }

    private fun decodeTextBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            runCatching { String(bytes, Charset.forName("windows-1258")) }.getOrElse { String(bytes, Charsets.UTF_8) }
        }
    }

    private fun looksLikeSubtitle(text: String): Boolean {
        val sample = text.trimStart().take(4096)
        if (sample.length < 16) return false
        val low = sample.lowercase()
        if (low.startsWith("<!doctype") || low.startsWith("<html")) return false
        return sample.contains("-->") || low.startsWith("webvtt") || low.contains("[events]") || low.contains("dialogue:")
    }

    private fun detectExt(text: String, fileName: String = ""): String {
        val lower = fileName.lowercase(); val head = text.trimStart()
        return when {
            head.startsWith("WEBVTT", true) || lower.endsWith(".vtt") -> "vtt"
            head.contains("[Script Info]", true) || lower.endsWith(".ass") -> "ass"
            lower.endsWith(".ssa") -> "ssa"
            else -> "srt"
        }
    }

    private fun langLabel(code: String): String = when (code) {
        "vi" -> "Tiếng Việt"; "en" -> "English"; "ko" -> "Korean"; "ja" -> "Japanese"; "zh" -> "Chinese"; else -> code.uppercase()
    }

    private fun normalizeLang(raw: String): String {
        val s = raw.trim().lowercase()
        return when {
            s == "vi" || s == "vie" || s.contains("viet") || s.contains("tiếng việt") || s.contains("tieng viet") -> "vi"
            s == "en" || s == "eng" || s.contains("english") -> "en"
            s == "ko" || s == "kor" || s.contains("korean") -> "ko"
            s == "ja" || s == "jpn" || s.contains("japanese") -> "ja"
            s == "zh" || s == "zho" || s == "chi" || s.startsWith("zh-") || s.contains("chinese") -> "zh"
            else -> s
        }
    }
}
