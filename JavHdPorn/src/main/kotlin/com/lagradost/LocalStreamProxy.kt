package com.lagradost

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object LocalStreamProxy {
    private data class Entry(
        val url: String,
        val headers: Map<String, String>,
        val client: OkHttpClient
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val order = ArrayDeque<String>()
    private val started = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "local-stream-proxy").apply { isDaemon = true }
    }

    @Volatile
    private var port: Int = 0

    @Synchronized
    private fun ensureStarted(): Int {
        if (started.get() && port > 0) return port
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        port = server.localPort
        started.set(true)
        pool.execute {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: continue
                pool.execute { handle(sock) }
            }
        }
        JhpLog.log("Proxy", "Listening 127.0.0.1:$port")
        return port
    }

    fun register(url: String, headers: Map<String, String>, client: OkHttpClient): String {
        val p = ensureStarted()
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        synchronized(order) {
            if (order.size >= 32) {
                val old = order.removeFirst()
                entries.remove(old)
            }
            order.addLast(id)
        }
        entries[id] = Entry(url, LinkedHashMap(headers), client)
        return "http://127.0.0.1:$p/s/$id"
    }

    private fun readHeaderBlock(input: BufferedInputStream): List<String> {
        val lines = ArrayList<String>()
        val buf = ByteArrayOutputStream()
        while (lines.size < 64) {
            buf.reset()
            while (true) {
                val b = input.read()
                if (b == -1) return lines
                if (b == '\n'.code) break
                if (b != '\r'.code) buf.write(b)
                if (buf.size() > 8192) return lines
            }
            val line = buf.toString("ISO-8859-1")
            if (line.isEmpty()) break
            lines.add(line)
        }
        return lines
    }

    private fun sendStatus(out: BufferedOutputStream, code: Int, text: String) {
        val msg = "HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(msg.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 30_000
            val input = BufferedInputStream(s.getInputStream(), 16 * 1024)
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            val lines = readHeaderBlock(input)
            if (lines.isEmpty()) return

            val parts = lines[0].split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val path = parts[1].substringBefore('?')
            if (method != "GET" && method != "HEAD") {
                sendStatus(out, 405, "Method Not Allowed")
                return
            }
            val id = path.removePrefix("/s/")
            val entry = entries[id]
            if (entry == null) {
                sendStatus(out, 404, "Not Found")
                return
            }

            var reqRange = ""
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx <= 0) continue
                val k = lines[i].substring(0, idx).trim()
                val v = lines[i].substring(idx + 1).trim()
                if (k.equals("Range", true)) reqRange = v
            }

            val reqB = Request.Builder().url(entry.url)
            if (method == "HEAD") reqB.head() else reqB.get()
            entry.headers.forEach { (k, v) ->
                if (!k.equals("Accept-Encoding", true) && !k.equals("Host", true)) {
                    reqB.header(k, v)
                }
            }
            reqB.header("Accept-Encoding", "identity")
            if (reqRange.isNotBlank()) reqB.header("Range", reqRange)

            val t0 = System.currentTimeMillis()
            var totalBytes = 0L
            runCatching {
                entry.client.newCall(reqB.build()).execute().use { resp ->
                    val ttfb = System.currentTimeMillis() - t0
                    val ct = resp.header("Content-Type") ?: "video/mp4"
                    val len = resp.header("Content-Length")
                    val cr = resp.header("Content-Range")
                    JhpLog.log(
                        "Proxy",
                        "$method code=${resp.code} range=${reqRange.ifBlank { "NONE" }} ct=$ct len=${len ?: "?"} cr=${cr ?: "-"} ttfb=${ttfb}ms"
                    )

                    val sb = StringBuilder()
                    val reason = resp.message.ifBlank { "OK" }
                    sb.append("HTTP/1.1 ").append(resp.code).append(' ').append(reason).append("\r\n")
                    sb.append("Content-Type: ").append(ct).append("\r\n")
                    if (!len.isNullOrBlank()) sb.append("Content-Length: ").append(len).append("\r\n")
                    if (!cr.isNullOrBlank()) sb.append("Content-Range: ").append(cr).append("\r\n")
                    sb.append("Accept-Ranges: bytes\r\n")
                    sb.append("Cache-Control: no-store\r\n")
                    sb.append("Connection: close\r\n\r\n")
                    out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                    out.flush()

                    if (method == "GET") {
                        val bodyStream = resp.body?.byteStream()
                        if (bodyStream != null) {
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = bodyStream.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                totalBytes += n
                            }
                            out.flush()
                        }
                    }
                }
            }.onFailure {
                JhpLog.log("ProxyErr", "${it.javaClass.simpleName}: ${it.message}")
            }

            if (method == "GET" && totalBytes > 0) {
                val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                val kbps = (totalBytes / 1024.0) / (ms / 1000.0)
                JhpLog.log("ProxyEnd", "${totalBytes / 1024}KB in ${ms}ms (${String.format(Locale.US, "%.1f", kbps)} KB/s)")
            }
        }
    }
}
