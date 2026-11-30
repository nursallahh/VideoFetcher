package io.github.nursallahh.videofetcher.player

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * TV'ye yansıtma için yerel ağda küçük bir HTTP sunucusu: Chromecast dosyayı telefondan bu adresle çeker.
 * - Yalnız rastgele, tahmin edilemez adreslerdeki kayıtlı dosyalar sunulur (/v/<anahtar>, /s/<anahtar>.vtt).
 * - Range (ileri/geri sarma) desteklenir; altyazı için Chromecast'in istediği CORS başlığı eklenir.
 * - Yansıtma bitince [stop] ile kapanır.
 */
class LocalMediaServer(private val context: Context, private val ipProvider: () -> String? = { wifiIp() }) {
    private data class Entry(val uri: Uri?, val text: String?, val mime: String)

    private val entries = ConcurrentHashMap<String, Entry>()
    private var socket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "vf-cast-http").apply { isDaemon = true } }
    private val rnd = SecureRandom()

    val running get() = socket?.isClosed == false

    @Synchronized fun start(): Int {
        socket?.takeIf { !it.isClosed }?.let { return it.localPort }
        val s = ServerSocket(0)
        socket = s
        pool.execute {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                pool.execute { runCatching { handle(c) }.onFailure { Log.d("VideoFetcher", "yerel sunucu: ${it.javaClass.simpleName}") }; runCatching { c.close() } }
            }
        }
        return s.localPort
    }

    @Synchronized fun stop() { runCatching { socket?.close() }; socket = null; entries.clear() }

    private fun key(): String = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** Dosyayı sunar; Chromecast'e verilecek tam adres döner (Wi-Fi yoksa null). */
    fun serveFile(uri: Uri, mime: String): String? {
        val ip = ipProvider() ?: return null
        val port = start()
        val k = key()
        entries[k] = Entry(uri, null, mime)
        return "http://$ip:$port/v/$k"
    }

    fun serveText(text: String, mime: String = "text/vtt"): String? {
        val ip = ipProvider() ?: return null
        val port = start()
        val k = key()
        entries[k] = Entry(null, text, mime)
        return "http://$ip:$port/s/$k.vtt"
    }

    private fun handle(c: Socket) {
        c.soTimeout = 30_000
        val reader = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.ISO_8859_1))
        val requestLine = reader.readLine() ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        val path = parts[1].substringBefore('?')
        var range: String? = null
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
        }
        val out = c.getOutputStream()
        if (method == "OPTIONS") { write(out, 204, "No Content", emptyMap()); return }
        val k = path.substringAfterLast('/').substringBefore('.')
        val e = entries[k] ?: run { write(out, 404, "Not Found", emptyMap()); return }
        val cors = mapOf("Access-Control-Allow-Origin" to "*", "Access-Control-Allow-Headers" to "*")
        if (e.text != null) {
            val body = e.text.toByteArray(Charsets.UTF_8)
            write(out, 200, "OK", cors + mapOf("Content-Type" to "${e.mime}; charset=utf-8", "Content-Length" to "${body.size}"))
            if (method != "HEAD") out.write(body)
            out.flush(); return
        }
        val pfd = context.contentResolver.openFileDescriptor(e.uri!!, "r") ?: run { write(out, 404, "Not Found", emptyMap()); return }
        pfd.use { fd ->
            val total = fd.statSize
            var start = 0L
            var end = total - 1
            val m = range?.let { Regex("""bytes=(\d*)-(\d*)""").find(it) }
            if (m != null && total > 0) {
                val a = m.groupValues[1]; val b = m.groupValues[2]
                if (a.isNotEmpty()) { start = a.toLong(); if (b.isNotEmpty()) end = minOf(b.toLong(), total - 1) }
                else if (b.isNotEmpty()) { start = maxOf(0, total - b.toLong()) }
            }
            if (start > end || start >= total) {
                write(out, 416, "Range Not Satisfiable", cors + mapOf("Content-Range" to "bytes */$total")); return
            }
            val len = end - start + 1
            val headers = cors + mapOf("Content-Type" to e.mime, "Accept-Ranges" to "bytes", "Content-Length" to "$len") +
                (if (m != null) mapOf("Content-Range" to "bytes $start-$end/$total") else emptyMap())
            write(out, if (m != null) 206 else 200, if (m != null) "Partial Content" else "OK", headers)
            if (method == "HEAD") { out.flush(); return }
            FileInputStream(fd.fileDescriptor).use { input ->
                val ch = input.channel
                ch.position(start)
                val buf = ByteArray(256 * 1024)
                var left = len
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n); left -= n
                }
            }
            out.flush()
        }
    }

    private fun write(out: OutputStream, code: Int, reason: String, headers: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\nConnection: close\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        if (headers.keys.none { it.equals("Content-Length", true) }) sb.append("Content-Length: 0\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    companion object {
        /** Telefonun yerel ağ (Wi-Fi) IPv4 adresi. */
        fun wifiIp(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()
    }
}
