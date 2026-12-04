package com.family.tv

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

internal class LocalPlaylistServer(
    playlistBuilder: (port: Int) -> String = ::buildSyntheticPlaylist,
) : AutoCloseable {
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)

    val port: Int get() = serverSocket.localPort
    val playlistUrl: String get() = "http://127.0.0.1:$port/playlist.m3u"

    private val playlistBody: String = playlistBuilder(port)

    private val thread = Thread(::serveLoop, "LocalPlaylistServer").apply {
        isDaemon = true
        start()
    }

    private fun serveLoop() {
        while (running.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                break
            }
            socket.use { client ->
                runCatching {
                    client.soTimeout = 2_000
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                    val requestLine = reader.readLine().orEmpty()
                    val path = requestLine.split(" ").getOrNull(1).orEmpty()
                    while (true) {
                        val line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                    }

                    val out = client.getOutputStream()
                    if (path.startsWith("/playlist.m3u")) {
                        val bodyBytes = playlistBody.toByteArray(StandardCharsets.UTF_8)
                        val headers = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: audio/x-mpegurl; charset=utf-8\r\n")
                            append("Content-Length: ${bodyBytes.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                        out.write(bodyBytes)
                    } else {
                        val headers = buildString {
                            append("HTTP/1.1 404 Not Found\r\n")
                            append("Content-Length: 0\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                    }
                    out.flush()
                }.fold(onSuccess = {}, onFailure = {})
            }
        }
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket.close() }.fold(onSuccess = {}, onFailure = {})
        runCatching { thread.join(1_000) }.fold(onSuccess = {}, onFailure = {})
    }

    companion object {
        fun buildSyntheticPlaylist(port: Int): String = buildString {
            appendLine("#EXTM3U")
            for (i in 1..12) {
                appendLine("""#EXTINF:-1 group-title="Live Alpha",Live Alpha $i""")
                appendLine("http://127.0.0.1:$port/live/alpha_$i.ts")
            }
            for (i in 1..15) {
                appendLine("""#EXTINF:-1 group-title="Live Beta",Live Beta $i""")
                appendLine("http://127.0.0.1:$port/live/beta_$i.ts")
            }
            for (i in 1..6) {
                appendLine("""#EXTINF:-1 group-title="Movies Drama",Movie Drama $i""")
                appendLine("http://127.0.0.1:$port/movie/drama_$i.mp4")
            }
            for (i in 1..6) {
                appendLine("""#EXTINF:-1 group-title="Movies Comedy",Movie Comedy $i""")
                appendLine("http://127.0.0.1:$port/movie/comedy_$i.mp4")
            }
        }
    }
}
