package io.github.nursallahh.videofetcher.core.net

import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.util.Urls
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class HttpResponse(
    val code: Int,
    private val headers: Map<String, List<String>>,
    val body: InputStream?,
    val finalUrl: String,
    private val onClose: () -> Unit,
    /** Başka bir iş parçacığından bağlantıyı zorla keser (takılan okumayı uyandırır). Yoksa [onClose] kullanılır. */
    private val onAbort: (() -> Unit)? = null,
) : Closeable {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    val contentLength: Long? get() = header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 }
    val contentType: String get() = header("Content-Type") ?: ""
    /** "bytes 0-99/1234" → (0, 99, 1234). Toplam "*" ise null. */
    val contentRange: Triple<Long, Long, Long?>? get() {
        val m = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""").find(header("Content-Range") ?: return null) ?: return null
        return Triple(m.groupValues[1].toLong(), m.groupValues[2].toLong(), m.groupValues[3].toLongOrNull())
    }
    override fun close() { runCatching { body?.close() }; onClose() }
    /** Takılan bağlantıyı keser; bekleyen read() IOException ile döner. */
    fun abort() { runCatching { (onAbort ?: onClose)() }; runCatching { body?.close() } }
    /** Aynı yanıt, gövdesi sarmalanmış (hız sınırı gibi). */
    fun withBody(newBody: InputStream?) = HttpResponse(code, headers, newBody, finalUrl, onClose, onAbort)
}

/** Ağ soyutlaması; testlerde ve Android'de aynı uygulama (HttpURLConnection) kullanılır. */
interface HttpFetcher {
    fun open(url: String, headers: Map<String, String>, method: String = "GET", range: LongRange? = null): HttpResponse
}

/**
 * HttpURLConnection tabanlı istemci.
 * - `Accept-Encoding: identity`: Android'in şeffaf gzip açması Content-Length/Range'i bozmasın.
 * - http↔https dahil en çok 5 yönlendirme elle izlenir.
 * - Hata mesajlarında URL'nin sorgu kısmı yer almaz.
 */
class UrlConnectionFetcher(
    private val userAgent: String = DEFAULT_UA,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) : HttpFetcher {
    override fun open(url: String, headers: Map<String, String>, method: String, range: LongRange?): HttpResponse {
        var current = url
        repeat(MAX_REDIRECTS + 1) {
            val conn = try {
                (java.net.URI(current).toURL().openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = method
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Accept-Encoding", "identity")
                    headers.forEach { (k, v) ->
                        if (k.equals("Host", true) || k.equals("Content-Length", true) || k.equals("Accept-Encoding", true)) return@forEach
                        setRequestProperty(k, v)
                    }
                    if (range != null) setRequestProperty("Range", "bytes=${range.first}-${range.last}")
                }
            } catch (e: Exception) {
                throw DownloadException(ErrorKind.InvalidInput, "Bağlantı adresi geçersiz.", e)
            }
            val code = try {
                conn.responseCode
            } catch (e: UnknownHostException) {
                conn.disconnect(); throw DownloadException(ErrorKind.Network, "Sunucu bulunamadı (${Urls.hostOf(current)}). İnternet bağlantınızı kontrol edin.", e)
            } catch (e: SocketTimeoutException) {
                conn.disconnect(); throw DownloadException(ErrorKind.Timeout, "Sunucu zamanında yanıt vermedi. Daha sonra yeniden deneyin.", e)
            } catch (e: IOException) {
                conn.disconnect(); throw DownloadException(ErrorKind.Network, "Ağ bağlantısı kurulamadı. Bağlantınızı kontrol edip yeniden deneyin.", e)
            }
            if (code in 300..399 && code != 304) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw DownloadException(ErrorKind.Http, "Sunucu geçersiz yönlendirme döndürdü.", httpCode = code)
                current = Urls.resolve(current, loc)
                return@repeat
            }
            val body: InputStream? = try {
                if (method == "HEAD") null else if (code >= 400) conn.errorStream else conn.inputStream
            } catch (_: IOException) { null }
            return HttpResponse(code, @Suppress("SENSELESS_COMPARISON") conn.headerFields.filterKeys { it != null }, body, current, { conn.disconnect() }, { conn.disconnect() })
        }
        throw DownloadException(ErrorKind.Http, "Çok fazla yönlendirme.")
    }

    companion object {
        const val MAX_REDIRECTS = 5
        const val DEFAULT_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    }
}

fun httpError(code: Int, url: String): DownloadException = when (code) {
    401, 403 -> DownloadException(ErrorKind.Http, "Sunucu erişimi reddetti (HTTP $code). Bağlantının süresi dolmuş olabilir; videoyu tarayıcıda yeniden açıp tekrar yakalayın.", httpCode = code)
    404, 410 -> DownloadException(ErrorKind.NotFound, "Dosya sunucuda bulunamadı (HTTP $code).", httpCode = code)
    416 -> DownloadException(ErrorKind.Http, "Sunucu istenen aralığı kabul etmedi (HTTP 416).", httpCode = code)
    429, 503 -> DownloadException(ErrorKind.Http, "Sunucu şu an yoğun (HTTP $code). Biraz bekleyip yeniden deneyin.", httpCode = code)
    else -> DownloadException(ErrorKind.Http, "Sunucu hata döndürdü (HTTP $code): ${Urls.redact(url)}", httpCode = code)
}

/** Manifest gibi küçük metinleri okur (en çok [maxBytes]). */
fun HttpFetcher.fetchText(url: String, headers: Map<String, String>, maxBytes: Int = 8 * 1024 * 1024): String {
    open(url, headers).use { r ->
        if (r.code !in 200..299) throw httpError(r.code, url)
        val bytes = r.body?.readNBytesCompat(maxBytes) ?: ByteArray(0)
        return String(bytes, Charsets.UTF_8)
    }
}

internal fun InputStream.readNBytesCompat(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (out.size() < max) {
        val n = read(buf, 0, minOf(buf.size, max - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}
