package com.lagradost

import com.lagradost.cloudstream3.app
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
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

/**
 * Local HLS bridge:
 * ExoPlayer reads from 127.0.0.1 while OkHttp fetches the playlist and media
 * objects using the same headers/client that succeeded during link detection.
 */
object HlsLocalProxy {
    private data class Session(
        val headers: Map<String, String>,
        val createdAt: Long
    )

    private const val SESSION_TTL_MS = 6 * 60 * 60 * 1000L
    private const val MAX_SESSIONS = 32

    private val sessions = ConcurrentHashMap<String, Session>()
    private val token = UUID.randomUUID().toString().replace("-", "").take(16)

    // Bound the worker count and queue so a burst of segment requests cannot
    // create an unbounded number of threads on low-memory Android TV devices.
    private val workers = ThreadPoolExecutor(
        2,
        4,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(32),
        ThreadFactory { task ->
            Thread(task, "missav-hls-worker").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.CallerRunsPolicy()
    )

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var port: Int = 0

    @Synchronized
    private fun ensureStarted(): Int {
        val current = server
        if (current != null && !current.isClosed && port > 0) return port

        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(
            InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0),
            16
        )

        server = socket
        port = socket.localPort

        Thread({
            acceptLoop(socket)
        }, "missav-hls-accept").apply {
            isDaemon = true
            start()
        }

        return port
    }

    private fun acceptLoop(listener: ServerSocket) {
        while (!listener.isClosed) {
            val client = try {
                listener.accept()
            } catch (_: Exception) {
                if (listener.isClosed) return
                continue
            }

            try {
                workers.execute { handle(client) }
            } catch (_: Exception) {
                runCatching { client.close() }
            }
        }
    }

    fun wrap(url: String, headers: Map<String, String>): String {
        val target = url.trim()
        require(isHttpUrl(target)) { "Only HTTP(S) HLS URLs can be proxied" }

        pruneSessions()
        val key = UUID.randomUUID().toString().replace("-", "").take(12)
        sessions[key] = Session(headers.toMap(), System.currentTimeMillis())

        val localPort = ensureStarted()
        return localUrl(localPort, "m3u8", key, target)
    }

    private fun pruneSessions() {
        val now = System.currentTimeMillis()

        for ((key, session) in sessions.entries) {
            if (now - session.createdAt > SESSION_TTL_MS) {
                sessions.remove(key, session)
            }
        }

        if (sessions.size > MAX_SESSIONS) {
            val excess = sessions.size - MAX_SESSIONS
            sessions.entries
                .toList()
                .sortedBy { it.value.createdAt }
                .take(excess)
                .forEach { sessions.remove(it.key, it.value) }
        }
    }

    private fun localUrl(
        localPort: Int,
        kind: String,
        key: String,
        target: String
    ): String {
        val encoded = URLEncoder.encode(target, "UTF-8")
        return "http://127.0.0.1:$localPort/$token/$kind?k=$key&u=$encoded"
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("http://", ignoreCase = true)

    private fun resolveUrl(baseUrl: String, reference: String): String =
        runCatching {
            URI(baseUrl).resolve(reference.trim()).toString()
        }.getOrDefault(reference.trim())

    private fun proxyReference(
        baseUrl: String,
        reference: String,
        localPort: Int,
        key: String
    ): String? {
        val absolute = resolveUrl(baseUrl, reference)
        if (!isHttpUrl(absolute)) return null

        val path = absolute.substringBefore('?').substringBefore('#')
        val isPlaylist = path.endsWith(".m3u8", ignoreCase = true)
        return localUrl(
            localPort,
            if (isPlaylist) "m3u8" else "seg",
            key,
            absolute
        )
    }

    private fun rewritePlaylist(
        body: String,
        baseUrl: String,
        localPort: Int,
        key: String
    ): String {
        val uriAttribute = Regex("""(?i)(URI=")([^"]+)(")""")

        return body.lineSequence().joinToString("\n") { raw ->
            val line = raw.trim()

            when {
                line.isEmpty() -> raw

                line.startsWith("#") -> uriAttribute.replace(raw) { match ->
                    val original = match.groupValues[2]
                    val proxied = proxyReference(baseUrl, original, localPort, key)
                    match.groupValues[1] + (proxied ?: original) + match.groupValues[3]
                }

                else -> proxyReference(baseUrl, line, localPort, key) ?: raw
            }
        }
    }

    private fun parseQuery(queryString: String): Map<String, String> {
        val result = HashMap<String, String>()
        if (queryString.isBlank()) return result

        for (pair in queryString.split('&')) {
            val separator = pair.indexOf('=')
            if (separator < 0) continue

            val name = pair.substring(0, separator)
            val value = URLDecoder.decode(pair.substring(separator + 1), "UTF-8")
            result[name] = value
        }

        return result
    }

    private fun readHeaderBlock(input: BufferedInputStream): List<String> {
        val lines = ArrayList<String>()
        val lineBuffer = ByteArrayOutputStream()
        var totalBytes = 0

        while (lines.size < 64 && totalBytes < 32 * 1024) {
            lineBuffer.reset()

            while (true) {
                val byte = input.read()
                if (byte == -1) return lines
                totalBytes++

                if (byte == '\n'.code) break
                if (byte != '\r'.code) lineBuffer.write(byte)

                if (lineBuffer.size() > 8 * 1024 || totalBytes >= 32 * 1024) {
                    return emptyList()
                }
            }

            val line = lineBuffer.toString("ISO-8859-1")
            if (line.isEmpty()) break
            lines.add(line)
        }

        return lines
    }

    private fun sendStatus(
        output: BufferedOutputStream,
        code: Int,
        reason: String
    ) {
        val body = "$code $reason"
        val response = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
            "Connection: close\r\n\r\n" +
            body

        output.write(response.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 45_000
            socket.tcpNoDelay = true

            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 32 * 1024)
            val lines = readHeaderBlock(input)

            if (lines.isEmpty()) {
                sendStatus(output, 400, "Bad Request")
                return
            }

            val requestParts = lines[0].split(' ')
            if (requestParts.size < 2) {
                sendStatus(output, 400, "Bad Request")
                return
            }

            val method = requestParts[0].uppercase()
            if (method != "GET" && method != "HEAD") {
                sendStatus(output, 405, "Method Not Allowed")
                return
            }

            val requestTarget = requestParts[1]
            val path = requestTarget.substringBefore('?')
            val query = parseQuery(requestTarget.substringAfter('?', ""))

            if (!path.startsWith("/$token/")) {
                sendStatus(output, 403, "Forbidden")
                return
            }

            val isPlaylistRequest = path.endsWith("/m3u8", ignoreCase = true)
            val key = query["k"].orEmpty()
            val targetUrl = query["u"].orEmpty()
            val session = sessions[key]

            if (session == null || !isHttpUrl(targetUrl)) {
                sendStatus(output, 404, "Not Found")
                return
            }

            var rangeHeader = ""
            for (index in 1 until lines.size) {
                val separator = lines[index].indexOf(':')
                if (separator <= 0) continue

                val name = lines[index].substring(0, separator).trim()
                val value = lines[index].substring(separator + 1).trim()
                if (name.equals("Range", ignoreCase = true)) {
                    rangeHeader = value
                }
            }

            val requestBuilder = Request.Builder().url(targetUrl).get()
            if (method == "HEAD") requestBuilder.head()

            val hopByHopHeaders = setOf(
                "host",
                "accept-encoding",
                "connection",
                "content-length",
                "transfer-encoding",
                "keep-alive",
                "proxy-authenticate",
                "proxy-authorization",
                "te",
                "trailer",
                "upgrade"
            )

            session.headers.forEach { (name, value) ->
                if (name.lowercase() !in hopByHopHeaders) {
                    requestBuilder.header(name, value)
                }
            }

            requestBuilder.header("Accept-Encoding", "identity")
            if (rangeHeader.isNotBlank()) {
                requestBuilder.header("Range", rangeHeader)
            }

            var responseHeadersWritten = false

            try {
                app.baseClient.newCall(requestBuilder.build()).execute().use responseUse@ { response ->
                    if (isPlaylistRequest && response.isSuccessful && method == "GET") {
                        val finalUrl = response.request.url.toString()
                        val rawPlaylist = response.body?.string().orEmpty()
                        val rewritten = rewritePlaylist(rawPlaylist, finalUrl, port, key)
                        val bytes = rewritten.toByteArray(Charsets.UTF_8)

                        val responseHead = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Cache-Control: no-store\r\n" +
                            "Connection: close\r\n\r\n"

                        output.write(responseHead.toByteArray(Charsets.ISO_8859_1))
                        responseHeadersWritten = true
                        output.write(bytes)
                        output.flush()
                        return@responseUse
                    }

                    val contentType = response.header("Content-Type")
                        ?: "application/octet-stream"
                    val contentLength = response.body?.contentLength() ?: -1L
                    val contentRange = response.header("Content-Range")
                    val acceptRanges = response.header("Accept-Ranges")

                    val responseHead = StringBuilder()
                        .append("HTTP/1.1 ")
                        .append(response.code)
                        .append(' ')
                        .append(response.message.ifBlank { "OK" })
                        .append("\r\n")
                        .append("Content-Type: ")
                        .append(contentType)
                        .append("\r\n")

                    if (contentLength >= 0) {
                        responseHead.append("Content-Length: ")
                            .append(contentLength)
                            .append("\r\n")
                    }
                    if (!contentRange.isNullOrBlank()) {
                        responseHead.append("Content-Range: ")
                            .append(contentRange)
                            .append("\r\n")
                    }
                    if (!acceptRanges.isNullOrBlank()) {
                        responseHead.append("Accept-Ranges: ")
                            .append(acceptRanges)
                            .append("\r\n")
                    }

                    responseHead
                        .append("Cache-Control: no-store\r\n")
                        .append("Connection: close\r\n\r\n")

                    output.write(responseHead.toString().toByteArray(Charsets.ISO_8859_1))
                    responseHeadersWritten = true
                    output.flush()

                    if (method == "GET") {
                        response.body?.byteStream()?.use { source ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val count = source.read(buffer)
                                if (count <= 0) break
                                output.write(buffer, 0, count)
                            }
                            output.flush()
                        }
                    }
                }
            } catch (_: Exception) {
                if (!responseHeadersWritten) {
                    runCatching {
                        sendStatus(output, 502, "Bad Gateway")
                    }
                }
            }
        }
    }
}
