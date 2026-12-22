package dev.brahmkshatriya.echo.extension.proxy

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Serves a remote stream on localhost.
 *
 * The CDN throttles the request shape ExoPlayer produces (~40 Kbps) but serves a plain ranged
 * fetch at full speed. Routing playback through this proxy means the player talks to 127.0.0.1
 * and the proxy makes the ranged requests, so the fast path is used from the first byte.
 */
object StreamProxy {

    private const val CHUNK = 64 * 1024
    private val PREFERRED_PORTS = (45321..45329).toList()

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val paths = ConcurrentHashMap<String, Pair<String, Map<String, String>>>()
    private var server: ServerSocket? = null

    /**
     * The accept loop must never stop: one failed accept (a client that disconnects while the app
     * is in the background) used to end it, and every later connection hung with nothing listening.
     */
    @Synchronized
    private fun ensureServer(): Int {
        server?.let { if (!it.isClosed) return it.localPort }

        // A fixed port keeps previously handed-out localhost URLs valid across a restart.
        val socket =
            (PREFERRED_PORTS.firstNotNullOfOrNull { port ->
                runCatching { ServerSocket(port, 50, java.net.InetAddress.getByName("127.0.0.1")) }.getOrNull()
            }) ?: ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        server = socket

        thread(isDaemon = true, name = "stream-proxy-accept") {
            while (true) {
                val accepted = runCatching { socket.accept() }
                if (accepted.isFailure) {
                    if (socket.isClosed) break
                    Thread.sleep(50)
                    continue
                }
                val client = accepted.getOrNull() ?: continue
                thread(isDaemon = true) { runCatching { handle(client) } }
            }
        }
        println("StreamProxy listening on ${socket.localPort}")
        return socket.localPort
    }

    /**
     * Rewrites a resolved media so every source goes through the proxy. Tiers that hand back
     * direct googlevideo URLs otherwise skip the fast path and 403 on some tracks.
     */
    fun proxyMedia(
        videoId: String,
        media: dev.brahmkshatriya.echo.common.models.Streamable.Media,
    ): dev.brahmkshatriya.echo.common.models.Streamable.Media {
        val server = media as? dev.brahmkshatriya.echo.common.models.Streamable.Media.Server ?: return media
        var index = 0
        val sources =
            server.sources.map { source ->
                val http = source as? dev.brahmkshatriya.echo.common.models.Streamable.Source.Http
                    ?: return@map source
                val request = http.request
                if (request.url.startsWith("http://127.0.0.1")) return@map source
                http.copy(
                    request = dev.brahmkshatriya.echo.common.models.NetworkRequest(
                        url = register(videoId, index++, request.url, request.headers),
                    ),
                )
            }
        return server.copy(sources = sources)
    }

    /** Registers a URL and returns the localhost URL the player should use. */
    fun register(videoId: String, index: Int, url: String, headers: Map<String, String>): String {
        val port = ensureServer()
        val key = "/$videoId/$index"
        paths[key] = url to headers
        return "http://127.0.0.1:$port$key"
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 20_000
            val input = BufferedInputStream(s.getInputStream())
            val requestLine = readLine(input) ?: return
            val method = requestLine.split(' ').getOrNull(0) ?: "GET"
            val path = requestLine.split(' ').getOrNull(1) ?: return
            var range: String? = null
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
            }

            val entry = paths[path] ?: run {
                println("StreamProxy miss $path")
                s.getOutputStream().write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
                return
            }
            val (url, headers) = entry

            val upstream =
                Request.Builder()
                    .url(url)
                    .apply {
                        headers.forEach { (k, v) -> if (!k.equals("Range", true)) header(k, v) }
                        // Always fetch as a range: that is the shape the CDN serves at full speed.
                        header("Range", range ?: "bytes=0-")
                        header("Accept-Encoding", "identity")
                    }
                    .build()

            var response = runCatching { client.newCall(upstream).execute() }.getOrNull()
            if (response == null || response.code !in 200..299) {
                response?.close()
                response = runCatching { client.newCall(upstream).execute() }.getOrNull()
            }
            if (response == null) {
                s.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray())
                return
            }
            response.use { r ->
                val out = s.getOutputStream()
                if (r.code !in 200..299) {
                    println("StreamProxy upstream ${r.code} for $path")
                    out.write("HTTP/1.1 ${r.code} Upstream\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val head =
                    buildString {
                        append("HTTP/1.1 ${if (r.code == 206) "206 Partial Content" else "200 OK"}\r\n")
                        r.header("Content-Type")?.let { append("Content-Type: $it\r\n") }
                        r.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                        r.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                        append("Accept-Ranges: bytes\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                println("StreamProxy $method $path range=${range ?: "none"} upstream=${r.code}")
                out.write(head.toByteArray())
                out.flush()
                if (method.equals("HEAD", ignoreCase = true)) return
                val body = r.body ?: return
                val source = body.byteStream()
                val buffer = ByteArray(CHUNK)
                while (true) {
                    val read = source.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }
}
