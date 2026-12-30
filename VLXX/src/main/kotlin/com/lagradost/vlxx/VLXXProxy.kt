package com.lagradost.vlxx

import com.lagradost.cloudstream3.app
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import okhttp3.Request

/**
 * Local HLS proxy for VLXX/VLStream.
 * The upstream playlist is normal HLS, but media segments are disguised as BMP/PNG files.
 * This proxy rewrites each segment URL to loopback and strips the image wrapper before ExoPlayer reads it.
 */
object VLXXProxy {
    private data class Session(
        val playlist: String,
        val manifestUrl: String,
        val referer: String,
        val userAgent: String,
        @Volatile var lastAccess: Long = System.currentTimeMillis()
    )

    private const val MAX_SESSIONS = 24
    private val sessions = ConcurrentHashMap<String, Session>()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var localPort: Int = -1
    private val loggedSegments = java.util.concurrent.atomic.AtomicInteger(0)

    private val workers = ThreadPoolExecutor(
        2,
        4,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(24),
        ThreadFactory { task -> Thread(task, "VLXX-HLS-Worker").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )

    fun register(playlist: String, manifestUrl: String, referer: String, userAgent: String): String? {
        val port = ensureStarted()
        if (port <= 0) return null
        pruneSessions()
        val id = UUID.randomUUID().toString().replace("-", "")
        sessions[id] = Session(playlist, manifestUrl, referer, userAgent)
        return "http://127.0.0.1:$port/inline/$id.m3u8"
    }

    private fun ensureStarted(): Int = synchronized(this) {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && localPort > 0) return localPort
        runCatching {
            val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            localPort = socket.localPort
            Thread({
                while (!socket.isClosed) {
                    try {
                        val client = socket.accept()
                        try {
                            workers.execute { handleClient(client) }
                        } catch (_: Exception) {
                            runCatching { writeSimple(client.getOutputStream(), 503, "Service Unavailable") }
                            runCatching { client.close() }
                        }
                    } catch (_: Exception) {
                        if (socket.isClosed) break
                    }
                }
            }, "VLXX-HLS-Accept").apply { isDaemon = true }.start()
            localPort
        }.getOrDefault(-1)
    }

    private fun pruneSessions() {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { now - it.value.lastAccess > 30 * 60_000L }
        if (sessions.size >= MAX_SESSIONS) {
            sessions.entries.sortedBy { it.value.lastAccess }
                .take(sessions.size - MAX_SESSIONS + 1)
                .forEach { sessions.remove(it.key) }
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun localUrl(id: String, route: String, target: String): String =
        "http://127.0.0.1:$localPort/$route?id=$id&u=${enc(target)}"

    private fun resolve(base: String, raw: String): String =
        runCatching { URI(base).resolve(raw).toString() }.getOrDefault(raw)

    private fun shouldUsePlaylist(url: String): Boolean =
        url.contains(".m3u8", true) || url.contains("/manifest-", true)

    private fun rewritePlaylist(text: String, baseUrl: String, id: String): String {
        val uriAttribute = Regex("""URI="([^"]+)""", RegexOption.IGNORE_CASE)
        return text.lineSequence().joinToString("\n") { raw ->
            val line = raw.trimEnd('\r')
            when {
                line.isBlank() -> line
                line.startsWith("#") -> uriAttribute.replace(line) { match ->
                    val rawUri = match.groupValues[1]
                    if (rawUri.startsWith("data:", true) || rawUri.startsWith("skd:", true)) {
                        match.value
                    } else {
                        val target = resolve(baseUrl, rawUri)
                        "URI=\"${localUrl(id, "resource", target)}\""
                    }
                }
                else -> {
                    val target = resolve(baseUrl, line.trim())
                    localUrl(id, if (shouldUsePlaylist(target)) "playlist" else "segment", target)
                }
            }
        } + "\n"
    }

    private fun parseQuery(rawPath: String): Map<String, String> =
        rawPath.substringAfter('?', "").split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null else {
                val key = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault("")
                val value = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault("")
                key to value
            }
        }.toMap()

    private fun findTsOffset(bytes: ByteArray, length: Int): Int {
        if (length > 0 && bytes[0] == 0x47.toByte()) return 0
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

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 25_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val targetPath = parts.getOrNull(1) ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val path = targetPath.substringBefore('?')
            val query = parseQuery(targetPath)
            // The initial playlist URL embeds the session ID in its path;
            // rewritten child-resource URLs carry it as a query parameter.
            val id = if (path.startsWith("/inline/")) {
                path.removePrefix("/inline/").removeSuffix(".m3u8")
            } else {
                query["id"].orEmpty()
            }
            val session = sessions[id]
            val output = socket.getOutputStream()

            if (session == null) {
                writeSimple(output, 404, "Not Found")
                return
            }
            session.lastAccess = System.currentTimeMillis()
            val url = query["u"].orEmpty()

            when {
                path.startsWith("/inline/") -> {
                    val bytes = rewritePlaylist(session.playlist, session.manifestUrl, id).toByteArray(Charsets.UTF_8)
                    writeResponse(output, 200, "application/vnd.apple.mpegurl", bytes.size.toLong(), bytes, method == "HEAD")
                }
                path == "/playlist" -> servePlaylist(output, session, id, url, method)
                path == "/segment" -> serveSegment(output, session, url, method)
                path == "/resource" -> serveResource(output, session, url, method)
                else -> writeSimple(output, 404, "Not Found")
            }
        } catch (e: Exception) {
            VLXXLogger.logAndCopy("PROXY_REQUEST_ERROR", "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun buildUpstreamRequest(url: String, session: Session, method: String = "GET"): Request? {
        if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return null
        val builder = Request.Builder().url(url)
            .header("User-Agent", session.userAgent)
            .header("Referer", session.referer)
            .header("Origin", "https://play.vlstream.net")
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
        if (method.equals("HEAD", true)) builder.head() else builder.get()
        return builder.build()
    }

    private fun servePlaylist(output: java.io.OutputStream, session: Session, id: String, url: String, method: String) {
        val request = buildUpstreamRequest(url, session, method) ?: run {
            writeSimple(output, 400, "Bad Request")
            return
        }
        app.baseClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                writeSimple(output, response.code, "Upstream Error")
                return
            }
            val body = response.body?.string().orEmpty()
            if (!body.trimStart().startsWith("#EXTM3U")) {
                writeResponse(output, 200, response.header("Content-Type") ?: "application/octet-stream", body.toByteArray().size.toLong(), body.toByteArray(), method == "HEAD")
                return
            }
            val base = response.request.url.toString()
            val rewritten = rewritePlaylist(body, base, id).toByteArray(Charsets.UTF_8)
            writeResponse(output, 200, "application/vnd.apple.mpegurl", rewritten.size.toLong(), rewritten, method == "HEAD")
        }
    }

    private fun serveSegment(output: java.io.OutputStream, session: Session, url: String, method: String) {
        val request = buildUpstreamRequest(url, session, method) ?: run {
            writeSimple(output, 400, "Bad Request")
            return
        }
        app.baseClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                writeSimple(output, response.code, "Upstream Error")
                return
            }
            val body = response.body ?: run {
                writeSimple(output, 502, "Empty Upstream Body")
                return
            }
            if (method.equals("HEAD", true)) {
                writeResponse(output, 200, "video/mp2t", -1L, ByteArray(0), true)
                return
            }

            val input = body.byteStream()
            val head = ByteArray(8192)
            var headCount = 0
            while (headCount < head.size) {
                val read = input.read(head, headCount, head.size - headCount)
                if (read <= 0) break
                headCount += read
            }
            val offset = findTsOffset(head, headCount)
            if (offset < 0) {
                VLXXLogger.logAndCopy(
                    "PROXY_SEGMENT_REJECTED",
                    "No MPEG-TS sync bytes; ct=${response.header("Content-Type")}; len=${body.contentLength()}; url=${url.take(150)}"
                )
                writeSimple(output, 502, "MPEG-TS sync bytes not found")
                return
            }
            val contentType = "video/mp2t"
            val upstreamLength = body.contentLength()
            val outputLength = if (upstreamLength >= 0) (upstreamLength - offset).coerceAtLeast(0) else -1L
            writeHeaders(output, 200, contentType, outputLength)
            if (headCount > offset) output.write(head, offset, headCount - offset)
            input.copyTo(output, 32 * 1024)
            output.flush()

            val n = loggedSegments.incrementAndGet()
            if (n <= 4) {
                VLXXLogger.logAndCopy(
                    "PROXY_SEGMENT",
                    "ct=${response.header("Content-Type")}; length=$upstreamLength; tsOffset=$offset; " +
                        "outLength=$outputLength; url=${url.take(150)}"
                )
            }
        }
    }

    private fun serveResource(output: java.io.OutputStream, session: Session, url: String, method: String) {
        val request = buildUpstreamRequest(url, session, method) ?: run {
            writeSimple(output, 400, "Bad Request")
            return
        }
        app.baseClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                writeSimple(output, response.code, "Upstream Error")
                return
            }
            val body = response.body
            if (method.equals("HEAD", true)) {
                writeResponse(output, 200, response.header("Content-Type") ?: "application/octet-stream", body?.contentLength() ?: -1L, ByteArray(0), true)
                return
            }
            val contentType = response.header("Content-Type") ?: "application/octet-stream"
            val length = body?.contentLength() ?: -1L
            writeHeaders(output, 200, contentType, length)
            body?.byteStream()?.use { it.copyTo(output, 16 * 1024) }
            output.flush()
        }
    }

    private fun writeHeaders(output: java.io.OutputStream, code: Int, contentType: String, length: Long) {
        val status = when (code) { 200 -> "OK"; 206 -> "Partial Content"; else -> "Error" }
        val len = if (length >= 0) "Content-Length: $length\r\n" else ""
        val header = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: $contentType\r\n" + len +
            "Access-Control-Allow-Origin: *\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
    }

    private fun writeResponse(
        output: java.io.OutputStream,
        code: Int,
        contentType: String,
        length: Long,
        bytes: ByteArray,
        headOnly: Boolean
    ) {
        writeHeaders(output, code, contentType, length)
        if (!headOnly && bytes.isNotEmpty()) output.write(bytes)
        output.flush()
    }

    private fun writeSimple(output: java.io.OutputStream, code: Int, message: String) {
        val bytes = message.toByteArray(Charsets.UTF_8)
        writeResponse(output, code, "text/plain; charset=utf-8", bytes.size.toLong(), bytes, false)
    }
}
