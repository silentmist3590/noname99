package com.lagradost

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import com.lagradost.fullxcinema.BuildConfig
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

object AutoSub {
    val GROQ_API_KEY: String get() = FxcPrefs.getKey(FxcPrefs.KEY_GROQ_API, BuildConfig.GROQ_API_KEY)
    const val ALWAYS_GENERATE = false
    private const val STT_MODEL = "whisper-large-v3-turbo"
    private const val CHUNK_SECONDS = 240.0
    private val TARGETS = listOf("vi" to "Vietnamese")
    private val LLM_PREFERRED = listOf(
        "llama-3.3-70b-versatile",
        "openai/gpt-oss-120b",
        "openai/gpt-oss-20b",
        "qwen/qwen3-32b",
        "meta-llama/llama-4-scout-17b-16e-instruct",
        "llama-3.1-8b-instant"
    )
    private val TRANSLATE_LINE_RE = Regex("""^\s*(\d+)\s*[|.:)\-]\s*(.*)$""")
    private val llmFailed = HashSet<String>()
    @Volatile private var llmModel: String? = null
    @Volatile private var groqKeyInvalid = false
    private val running = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var appContext: Context? = null

    private val groqMapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private data class Seg(val url: String, val dur: Double)
    private data class Line(val start: Double, val end: Double, val text: String)
    private data class WSeg(
        @JsonProperty("start") val start: Double? = null,
        @JsonProperty("end") val end: Double? = null,
        @JsonProperty("text") val text: String? = null,
        @JsonProperty("no_speech_prob") val noSpeech: Double? = null
    )
    private data class WResp(@JsonProperty("language") val language: String? = null, @JsonProperty("segments") val segments: List<WSeg>? = null)
    private data class Msg(@JsonProperty("content") val content: String? = null)
    private data class Choice(@JsonProperty("message") val message: Msg? = null)
    private data class ChatResp(@JsonProperty("choices") val choices: List<Choice>? = null)

    fun resetKeyState() { groqKeyInvalid = false; llmModel = null; llmFailed.clear() }
    fun enabled() = GROQ_API_KEY.isNotBlank() && !GROQ_API_KEY.startsWith("YOUR_")

    private fun dir(ctx: Context, key: String): File {
        val d = File(ctx.filesDir, "fxc_subs/$key").apply { mkdirs() }
        val ver = File(d, "ver")
        if (!ver.exists() || ver.readText() != "2") {
            d.listFiles()?.forEach { f -> if (!f.name.endsWith(".tsv") && f.name != "ver") f.delete() }
            ver.writeText("2")
        }
        return d
    }

    fun isDone(ctx: Context, key: String) = File(dir(ctx, key), "done").exists()
    fun wasStarted(ctx: Context, key: String) = File(dir(ctx, key), "started").exists()

    fun cached(ctx: Context, key: String): List<Triple<String, String, ByteArray>> {
        val out = ArrayList<Triple<String, String, ByteArray>>()
        dir(ctx, key).listFiles()?.filter { it.name.endsWith(".srt") }?.sortedBy { it.name }?.forEach { f ->
            val code = f.nameWithoutExtension
            val label = when (code) {
                "vi" -> "Tiếng Việt (AI)"
                "orig" -> "Gốc (AI)"
                else -> (TARGETS.firstOrNull { it.first == code }?.second ?: code) + " (AI)"
            }
            out.add(Triple(code, label, f.readBytes()))
        }
        return out
    }

    fun start(ctx: Context, key: String, title: String, playlistUrl: String, headers: Map<String, String>) {
        if (!enabled() || groqKeyInvalid) { FxcLog.log("AutoSub", "chua co GROQ_API_KEY hop le"); return }
        if (!running.add(key)) { FxcLog.log("AutoSub", "$key dang chay"); return }
        FxcLog.log("AutoSub", "bat dau $key")
        scope.launch {
            try {
                File(dir(ctx, key), "started").writeText("1")
                run(ctx, key, title, playlistUrl, headers)
            } catch (t: Throwable) {
                FxcLog.log("AutoSub", "loi: $t")
            } finally {
                running.remove(key)
            }
        }
    }

    private suspend fun run(ctx: Context, key: String, title: String, playlistUrl: String, headers: Map<String, String>) {
        val d = dir(ctx, key)
        val segs = loadSegments(playlistUrl, headers)
        if (segs.isEmpty()) { FxcLog.log("AutoSub", "khong doc duoc segment HLS"); return }
        val chunks = ArrayList<List<Seg>>()
        var cur = ArrayList<Seg>(); var acc = 0.0
        for (s in segs) {
            if (cur.isNotEmpty() && acc >= CHUNK_SECONDS) { chunks.add(cur); cur = ArrayList(); acc = 0.0 }
            cur.add(s); acc += s.dur
        }
        if (cur.isNotEmpty()) chunks.add(cur)
        FxcLog.log("AutoSub", "$key: ${segs.size} segment, ${chunks.size} chunk")

        var offset = 0.0; var lang = "unknown"; var okChunks = 0
        for ((idx, chunk) in chunks.withIndex()) {
            val tsv = File(d, "c$idx.tsv")
            if (tsv.exists()) {
                val (l, _) = readTsv(tsv); if (l != "unknown") lang = l; okChunks++
                offset += chunk.sumOf { it.dur }; continue
            }
            if (groqKeyInvalid) break
            val rawAudio = downloadAudio(chunk, headers)
            if (rawAudio == null) { FxcLog.log("AutoSub", "chunk $idx: tai audio loi"); offset += chunk.sumOf { it.dur }; continue }
            val wav = decodeToWav16k(rawAudio.first, rawAudio.second, File(d, "tmp_$idx.${rawAudio.second}"))
            if (wav == null) { FxcLog.log("AutoSub", "chunk $idx: decode WAV loi"); offset += chunk.sumOf { it.dur }; continue }
            val tr = transcribe(wav)
            if (tr == null) { FxcLog.log("AutoSub", "chunk $idx: Whisper loi"); offset += chunk.sumOf { it.dur }; continue }
            val (l, lines) = tr
            if (l != "unknown") lang = l
            val shifted = lines.map { Line(it.start + offset, it.end + offset, it.text) }
            val sb = StringBuilder("$lang\n")
            for (ln in shifted) sb.append("${ln.start}\t${ln.end}\t${ln.text.replace('\t', ' ').replace('\n', ' ')}\n")
            tsv.writeText(sb.toString())
            for ((code, name) in TARGETS) {
                val translated = translate(shifted.map { it.text }, lang, name).orEmpty()
                val tb = StringBuilder()
                for ((i, ln) in shifted.withIndex()) tb.append("${ln.start}\t${ln.end}\t${(translated.getOrNull(i) ?: ln.text).replace('\t', ' ').replace('\n', ' ')}\n")
                File(d, "c${idx}_$code.tsv").writeText(tb.toString())
            }
            okChunks++
            rebuild(d, chunks.size)
            offset += chunk.sumOf { it.dur }
        }

        if (okChunks > 0) {
            rebuild(d, chunks.size)
            File(d, "done").writeText("1")
            val safe = title.replace(Regex("""[\\/:*?"<>|]"""), " ").trim().ifBlank { key }
            d.listFiles()?.filter { it.name.endsWith(".srt") }?.forEach { f ->
                export(ctx, "$safe [$key] ${f.nameWithoutExtension}.srt", f.readBytes())
            }
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(ctx, "Đã tạo phụ đề AI cho $title", Toast.LENGTH_LONG).show()
            }
            FxcLog.log("AutoSub", "xong $key, da luu vao Download/Fullxcinema")
        }
    }

    private fun readTsv(f: File): Pair<String, List<Line>> {
        val ls = f.readLines()
        val lang = ls.firstOrNull()?.trim().orEmpty().ifBlank { "unknown" }
        val lines = ls.drop(1).mapNotNull { row ->
            val p = row.split('\t', limit = 3)
            if (p.size == 3) Line(p[0].toDoubleOrNull() ?: 0.0, p[1].toDoubleOrNull() ?: 0.0, p[2]) else null
        }
        return lang to lines
    }

    private fun rebuild(d: File, n: Int) {
        val orig = StringBuilder(); var oIdx = 1
        val tr = TARGETS.associate { it.first to StringBuilder() }
        val tIdx = TARGETS.associate { it.first to 1 }.toMutableMap()
        for (i in 0 until n) {
            val f = File(d, "c$i.tsv"); if (!f.exists()) continue
            readTsv(f).second.forEach { ln -> orig.append(srt(oIdx++, ln.start, ln.end, ln.text)) }
            for ((code, _) in TARGETS) {
                val tf = File(d, "c${i}_$code.tsv"); if (!tf.exists()) continue
                tf.readLines().forEach { row ->
                    val p = row.split('\t', limit = 3)
                    if (p.size == 3) {
                        val idx = tIdx[code] ?: 1
                        tr[code]?.append(srt(idx, p[0].toDoubleOrNull() ?: 0.0, p[1].toDoubleOrNull() ?: 0.0, p[2]))
                        tIdx[code] = idx + 1
                    }
                }
            }
        }
        if (orig.isNotEmpty()) File(d, "orig.srt").writeText(orig.toString())
        tr.forEach { (code, sb) -> if (sb.isNotEmpty()) File(d, "$code.srt").writeText(sb.toString()) }
    }

    private fun ts(t: Double): String {
        val ms = (t.coerceAtLeast(0.0) * 1000.0).toLong()
        return "%02d:%02d:%02d,%03d".format(ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60, ms % 1000)
    }

    private fun srt(i: Int, s: Double, e: Double, text: String) = "$i\n${ts(s)} --> ${ts(e)}\n$text\n\n"

    private suspend fun loadSegments(url: String, headers: Map<String, String>, depth: Int = 0): List<Seg> {
        if (depth > 4) return emptyList()
        val body = runCatching { app.get(url, headers = headers, timeout = 30).text }.getOrNull() ?: return emptyList()
        if (!body.contains("#EXTM3U")) return emptyList()
        val lines = body.lines().map { it.trim() }
        if (body.contains("#EXT-X-STREAM-INF")) {
            var bestBw = Long.MAX_VALUE; var bestUrl: String? = null
            for (i in lines.indices) {
                if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
                    val bw = Regex("""BANDWIDTH=(\d+)""").find(lines[i])?.groupValues?.get(1)?.toLongOrNull() ?: 9_999_999L
                    val next = lines.subList(i + 1, lines.size).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: continue
                    val abs = runCatching { URL(URL(url), next).toString() }.getOrNull() ?: continue
                    if (bw < bestBw) { bestBw = bw; bestUrl = abs }
                }
            }
            return bestUrl?.let { loadSegments(it, headers, depth + 1) } ?: emptyList()
        }
        val out = ArrayList<Seg>(); var dur = 6.0
        for (l in lines) {
            if (l.startsWith("#EXT-X-KEY") && !l.contains("METHOD=NONE", true)) {
                FxcLog.log("AutoSub", "playlist ma hoa AES, bo qua")
                return emptyList()
            } else if (l.startsWith("#EXTINF:")) {
                dur = l.removePrefix("#EXTINF:").substringBefore(",").trim().toDoubleOrNull() ?: 6.0
            } else if (l.isNotBlank() && !l.startsWith("#")) {
                runCatching { URL(URL(url), l).toString() }.getOrNull()?.let { out.add(Seg(it, dur)) }
            }
        }
        return out
    }

    private suspend fun downloadAudio(chunk: List<Seg>, headers: Map<String, String>): Pair<ByteArray, String>? {
        val all = ByteArrayOutputStream(); var ext = "aac"
        for (batch in chunk.chunked(4)) {
            val res = coroutineScope { batch.map { s -> async { fetchAudio(s.url, headers) } }.awaitAll() }
            for (r in res) if (r != null) { all.write(r.first); ext = r.second }
        }
        return if (all.size() > 1000) all.toByteArray() to ext else null
    }

    private suspend fun fetchAudio(url: String, headers: Map<String, String>): Pair<ByteArray, String>? {
        repeat(4) {
            try {
                val b = app.get(url, headers = headers, timeout = 90).body.bytes()
                return demuxAudio(b)
            } catch (_: Throwable) { delay(1500) }
        }
        return null
    }

    private fun demuxAudio(ts: ByteArray): Pair<ByteArray, String>? {
        var o = -1; var i = 0
        while (i + 376 < ts.size) {
            if (ts[i] == 0x47.toByte() && ts[i + 188] == 0x47.toByte() && ts[i + 376] == 0x47.toByte()) { o = i; break }
            i++
        }
        if (o == -1) {
            return if (ts.size > 4 && ts[0] == 0xFF.toByte() && (ts[1].toInt() and 0xF0) == 0xF0) ts to "aac" else null
        }
        var pmtPid = -1; var audioPid = -1; var isMp3 = false
        val pes = ByteArrayOutputStream()
        var pos = o
        while (pos + 188 <= ts.size) {
            if (ts[pos] != 0x47.toByte()) { pos++; continue }
            val pusi = (ts[pos + 1].toInt() and 0x40) != 0
            val pid = ((ts[pos + 1].toInt() and 0x1F) shl 8) or (ts[pos + 2].toInt() and 0xFF)
            val afc = (ts[pos + 3].toInt() shr 4) and 0x3
            var p = pos + 4
            if (afc == 2 || afc == 0) { pos += 188; continue }
            if (afc == 3) p += 1 + (ts[p].toInt() and 0xFF)
            val end = pos + 188
            if (p >= end) { pos += 188; continue }
            if (pid == 0 && pmtPid == -1 && pusi) {
                val ptr = ts[p].toInt() and 0xFF; val s = p + 1 + ptr
                if (s + 12 <= end) pmtPid = ((ts[s + 10].toInt() and 0x1F) shl 8) or (ts[s + 11].toInt() and 0xFF)
            } else if (pid == pmtPid && audioPid == -1 && pusi) {
                val ptr = ts[p].toInt() and 0xFF; val s = p + 1 + ptr
                if (s + 12 <= end) {
                    val secLen = ((ts[s + 1].toInt() and 0x0F) shl 8) or (ts[s + 2].toInt() and 0xFF)
                    val infoLen = ((ts[s + 10].toInt() and 0x0F) shl 8) or (ts[s + 11].toInt() and 0xFF)
                    var q = s + 12 + infoLen; val secEnd = minOf(s + 3 + secLen - 4, end)
                    while (q + 5 <= secEnd) {
                        val st = ts[q].toInt() and 0xFF
                        val ePid = ((ts[q + 1].toInt() and 0x1F) shl 8) or (ts[q + 2].toInt() and 0xFF)
                        val esLen = ((ts[q + 3].toInt() and 0x0F) shl 8) or (ts[q + 4].toInt() and 0xFF)
                        if (st == 0x0F || st == 0x11) { audioPid = ePid; isMp3 = false; break }
                        if (st == 0x03 || st == 0x04) { audioPid = ePid; isMp3 = true; break }
                        q += 5 + esLen
                    }
                }
            } else if (pid == audioPid) {
                var pay = p
                if (pusi && pay + 9 <= end && ts[pay] == 0.toByte() && ts[pay + 1] == 0.toByte() && ts[pay + 2] == 1.toByte()) {
                    pay += 9 + (ts[pay + 8].toInt() and 0xFF)
                }
                if (pay < end) pes.write(ts, pay, end - pay)
            }
            pos += 188
        }
        val out = pes.toByteArray()
        return if (out.size > 64) out to (if (isMp3) "mp3" else "aac") else null
    }

    private fun decodeToWav16k(audio: ByteArray, ext: String, tmp: File): ByteArray? {
        tmp.writeBytes(audio)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(tmp.absolutePath)
            var track = -1; var fmt: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val tf = extractor.getTrackFormat(i)
                if (tf.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; fmt = tf; break }
            }
            if (track == -1 || fmt == null) return null
            extractor.selectTrack(track)
            var sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c; c.configure(fmt, null, null, 0); c.start()
            val info = MediaCodec.BufferInfo(); val pcmOut = ByteArrayOutputStream()
            var inDone = false; var outDone = false
            while (!outDone) {
                if (!inDone) {
                    val ii = c.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val ib = c.getInputBuffer(ii)!!
                        val sz = extractor.readSampleData(ib, 0)
                        if (sz < 0) { c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { c.queueInputBuffer(ii, 0, sz, extractor.sampleTime, 0); extractor.advance() }
                    }
                }
                val oi = c.dequeueOutputBuffer(info, 10_000)
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val nf = c.outputFormat
                        sr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    oi >= 0 -> {
                        val ob = c.getOutputBuffer(oi)
                        if (ob != null && info.size > 0) {
                            ob.position(info.offset); ob.limit(info.offset + info.size)
                            val sb = ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val arr = ShortArray(sb.remaining()); sb.get(arr)
                            val frames = arr.size / ch.coerceAtLeast(1)
                            val mono = ShortArray(frames) { f ->
                                var sum = 0; for (k in 0 until ch.coerceAtLeast(1)) sum += arr[f * ch + k]; (sum / ch.coerceAtLeast(1)).toShort()
                            }
                            val step = sr.toDouble() / 16000.0
                            var pos = 0.0
                            while (pos.toInt() < mono.size) {
                                val v = mono[pos.toInt()].toInt()
                                pcmOut.write(v and 0xFF); pcmOut.write((v shr 8) and 0xFF)
                                pos += step
                            }
                        }
                        c.releaseOutputBuffer(oi, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                    }
                }
            }
            val pcm = pcmOut.toByteArray()
            if (pcm.size < 3200) return null
            val out = ByteArrayOutputStream(44 + pcm.size)
            out.write(wavHeader(pcm.size)); out.write(pcm); out.toByteArray()
        } catch (t: Throwable) {
            FxcLog.log("AutoSub", "decodeToWav16k ($ext): $t"); null
        } finally {
            try { codec?.stop(); codec?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
            try { tmp.delete() } catch (_: Throwable) {}
        }
    }

    private fun wavHeader(len: Int): ByteArray {
        val h = ByteArray(44)
        fun w32(o: Int, v: Int) { for (i in 0..3) h[o + i] = ((v shr (8 * i)) and 0xFF).toByte() }
        fun w16(o: Int, v: Int) { h[o] = (v and 0xFF).toByte(); h[o + 1] = ((v shr 8) and 0xFF).toByte() }
        "RIFF".toByteArray().copyInto(h, 0); w32(4, 36 + len); "WAVEfmt ".toByteArray().copyInto(h, 8)
        w32(16, 16); w16(20, 1); w16(22, 1); w32(24, 16000); w32(28, 32000); w16(32, 2); w16(34, 16)
        "data".toByteArray().copyInto(h, 36); w32(40, len); return h
    }

    private suspend fun pickModel(): String? {
        if (groqKeyInvalid) return null
        llmModel?.let { return it }
        return try {
            val r = app.get("https://api.groq.com/openai/v1/models", headers = mapOf("Authorization" to "Bearer $GROQ_API_KEY"), timeout = 30)
            if (r.code == 401 || r.code == 403) { groqKeyInvalid = true; FxcLog.log("AutoSub", "Groq ${r.code} khi lay models"); return null }
            if (r.code !in 200..299) return null
            val ids = Regex(""""id"\s*:\s*"([^"]+)"""").findAll(r.text).map { it.groupValues[1] }.toList()
            val bad = Regex("whisper|guard|tts|orpheus|playai|allam|safeguard|embed", RegexOption.IGNORE_CASE)
            val ok = ids.filter { it !in llmFailed && !bad.containsMatchIn(it) }
            val m = LLM_PREFERRED.firstOrNull { it in ok } ?: ok.firstOrNull()
            llmModel = m; m
        } catch (_: Throwable) { null }
    }

    private suspend fun groqPost(url: String, body: RequestBody): String? {
        if (groqKeyInvalid) return null
        repeat(5) {
            try {
                val r = app.post(url, headers = mapOf("Authorization" to "Bearer $GROQ_API_KEY"), requestBody = body, timeout = 180)
                when {
                    r.code in 200..299 -> return r.text
                    r.code == 401 || r.code == 403 -> { groqKeyInvalid = true; FxcLog.log("AutoSub", "Groq ${r.code}: key sai/bi thu hoi"); return null }
                    r.code == 429 -> delay(((r.headers["retry-after"]?.toDoubleOrNull() ?: 20.0) * 1000).toLong().coerceIn(2000, 120000))
                    r.code >= 500 -> delay(5000)
                    else -> { FxcLog.log("AutoSub", "Groq ${r.code}: ${r.text.take(160)}"); return null }
                }
            } catch (_: Throwable) { delay(3500) }
        }
        return null
    }

    private suspend fun transcribe(wav: ByteArray): Pair<String, List<Line>>? {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "audio.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", STT_MODEL)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("temperature", "0")
            .build()
        val txt = groqPost("https://api.groq.com/openai/v1/audio/transcriptions", body) ?: return null
        val r = groqMapper.readValue(txt, WResp::class.java)
        val out = ArrayList<Line>(); var lastText = ""; var rep = 0
        for (s in r.segments.orEmpty()) {
            val t = s.text?.trim().orEmpty()
            if (t.isEmpty() || (s.noSpeech ?: 0.0) > 0.8) continue
            if (t == lastText) { rep++; if (rep >= 2) continue } else { rep = 0; lastText = t }
            out.add(Line(s.start ?: 0.0, s.end ?: 0.0, t))
        }
        return (r.language ?: "unknown").lowercase() to out
    }

    private fun toIsoLang(raw: String): String {
        val s = raw.trim().lowercase()
        return when {
            s == "vi" || s.startsWith("viet") -> "vi"
            s == "en" || s.startsWith("eng") -> "en"
            s == "ko" || s.startsWith("kor") -> "ko"
            s == "ja" || s.startsWith("jpn") || s.startsWith("jap") -> "ja"
            s == "zh" || s.startsWith("chi") || s.startsWith("zho") -> "zh-CN"
            s == "unknown" || s.isBlank() -> "auto"
            else -> s.take(2)
        }
    }

    private suspend fun translateWithGroqLlm(lines: List<String>, srcLang: String, target: String): List<String>? {
        if (!enabled() || groqKeyInvalid || lines.isEmpty()) return null
        val out = ArrayList<String>(lines.size)
        for (batch in lines.chunked(40)) {
            if (groqKeyInvalid) return null
            val prompt = "Translate these numbered subtitle lines from $srcLang to $target. " +
                "Reply with ONLY the lines in format N|translation, same numbers, one per line, no commentary.\n\n" +
                batch.mapIndexed { i, s -> "${i + 1}|$s" }.joinToString("\n")
            var map: Map<Int, String>? = null
            for (attempt in 0 until 3) {
                val model = pickModel() ?: return null
                val json = groqMapper.writeValueAsString(mapOf("model" to model, "temperature" to 0.2, "messages" to listOf(mapOf("role" to "user", "content" to prompt))))
                val resp = groqPost("https://api.groq.com/openai/v1/chat/completions", json.toRequestBody("application/json".toMediaType()))
                if (resp == null) { if (groqKeyInvalid) return null; llmFailed.add(model); llmModel = null; continue }
                val content = runCatching { groqMapper.readValue(resp, ChatResp::class.java).choices?.firstOrNull()?.message?.content }.getOrNull()
                val parsed = HashMap<Int, String>()
                content?.lines()?.forEach { l -> TRANSLATE_LINE_RE.find(l)?.let { m -> m.groupValues[1].toIntOrNull()?.let { n -> parsed[n] = m.groupValues[2].trim() } } }
                if (parsed.size >= (batch.size * 0.5).toInt().coerceAtLeast(1)) { map = parsed; break }
                llmFailed.add(model); llmModel = null
            }
            if (map == null) return null
            for ((i, s) in batch.withIndex()) out.add((map[i + 1] ?: s).replace('\n', ' '))
            delay(1200)
        }
        return out
    }

    private suspend fun translateWithGtx(lines: List<String>, srcIso: String, tgtIso: String): List<String>? {
        if (lines.isEmpty()) return emptyList()
        val cleaned = lines.map { it.replace(Regex("""\s+"""), " ").trim() }
        return try {
            val form = "q=" + URLEncoder.encode(cleaned.joinToString("\n"), "UTF-8")
            val r = app.post(
                "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$srcIso&tl=$tgtIso&dt=t",
                headers = mapOf("User-Agent" to "Mozilla/5.0", "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"),
                requestBody = form.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType()),
                timeout = 25
            )
            if (r.code !in 200..299) return null
            val segs = JSONArray(r.text).optJSONArray(0) ?: return null
            val sb = StringBuilder(); for (i in 0 until segs.length()) sb.append(segs.optJSONArray(i)?.optString(0).orEmpty())
            val split = sb.toString().split('\n').map { it.trim() }
            if (split.size == cleaned.size) split.mapIndexed { idx, s -> s.ifBlank { cleaned[idx] } } else null
        } catch (_: Throwable) { null }
    }

    private suspend fun translateWithMyMemory(text: String, srcIso: String, tgtIso: String): String? {
        val clean = text.trim(); if (clean.isBlank()) return ""
        val sl = if (srcIso == "auto") "en" else srcIso
        return try {
            val url = "https://api.mymemory.translated.net/get?q=${URLEncoder.encode(clean, "UTF-8")}&langpair=${URLEncoder.encode("$sl|$tgtIso", "UTF-8")}"
            val r = app.get(url, headers = mapOf("User-Agent" to "Mozilla/5.0"), timeout = 15)
            if (r.code !in 200..299) return null
            val tr = JSONObject(r.text).optJSONObject("responseData")?.optString("translatedText").orEmpty().trim()
            if (tr.isNotBlank() && !tr.contains("MYMEMORY WARNING", true)) tr else null
        } catch (_: Throwable) { null }
    }

    private suspend fun translateFree(lines: List<String>, srcLang: String, target: String): List<String>? {
        val srcIso = toIsoLang(srcLang); val tgtIso = toIsoLang(target)
        if (srcIso != "auto" && srcIso == tgtIso) return lines
        val out = ArrayList<String>(lines.size)
        for (batch in lines.chunked(25)) {
            val gtx = translateWithGtx(batch, srcIso, tgtIso)
            if (gtx != null) { out.addAll(gtx); delay(250); continue }
            for (line in batch) {
                out.add(translateWithGtx(listOf(line), srcIso, tgtIso)?.firstOrNull() ?: translateWithMyMemory(line, srcIso, tgtIso) ?: line)
                delay(120)
            }
        }
        return out
    }

    private suspend fun translate(lines: List<String>, srcLang: String, target: String): List<String>? {
        if (lines.isEmpty()) return emptyList()
        val srcIso = toIsoLang(srcLang); val tgtIso = toIsoLang(target)
        if (srcIso != "auto" && srcIso == tgtIso) return lines
        val srcName = when (srcIso) { "ko" -> "Korean"; "ja" -> "Japanese"; "zh-CN" -> "Chinese"; "en" -> "English"; else -> srcLang }
        return translateWithGroqLlm(lines, srcName, target) ?: translateFree(lines, srcLang, target)
    }

    suspend fun translateSrtWithGroqToVi(srtText: String, srcLang: String = "auto"): String {
        val blocks = srtText.replace("\r\n", "\n").removePrefix("WEBVTT").trim().split(Regex("""\n{2,}"""))
        val indices = ArrayList<Int>(); val rawTexts = ArrayList<String>()
        val parsed = blocks.map { it.lines().toMutableList() }
        for ((bi, lines) in parsed.withIndex()) {
            val ti = lines.indexOfFirst { it.contains("-->") }
            if (ti == -1 || ti + 1 >= lines.size) continue
            val text = lines.subList(ti + 1, lines.size).joinToString(" ").replace(Regex("""<[^>]+>"""), "").trim()
            if (text.isNotBlank()) { indices.add(bi); rawTexts.add(text) }
        }
        if (rawTexts.isEmpty()) return srtText
        val translated = translate(rawTexts, srcLang, "vi") ?: return srtText
        for ((i, bi) in indices.withIndex()) {
            val lines = parsed[bi]; val ti = lines.indexOfFirst { it.contains("-->") }
            if (ti == -1) continue
            val tl = lines[ti].replace(Regex("""(\d{2}:\d{2}:\d{2})\.(\d{3})"""), "$1,$2")
            lines.clear(); lines.add("${i + 1}"); lines.add(tl); lines.add(translated.getOrNull(i) ?: rawTexts[i])
        }
        return indices.joinToString("\n\n") { bi -> parsed[bi].joinToString("\n") }
    }

    private fun export(ctx: Context, name: String, bytes: ByteArray) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val r = ctx.contentResolver
                runCatching { r.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf(name, "Download/Fullxcinema%")) }
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Fullxcinema")
                }
                r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)?.let { uri -> r.openOutputStream(uri)?.use { it.write(bytes) } }
            } else {
                val d = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Emv").apply { mkdirs() }
                File(d, name).writeBytes(bytes)
            }
        } catch (t: Throwable) { FxcLog.log("AutoSub", "export loi: $t") }
    }
}
