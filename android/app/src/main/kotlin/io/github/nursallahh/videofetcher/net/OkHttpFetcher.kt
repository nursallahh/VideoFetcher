package io.github.nursallahh.videofetcher.net

import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.HttpResponse
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import io.github.nursallahh.videofetcher.core.util.Urls
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Hızlı indirme için HTTP istemcisi (masaüstündeki HttpClient davranışına yakın):
 * - HTTP/2 öncelikli (masaüstündeki SocketsHttpHandler gibi): çok sayıda eşzamanlı istek tek/az bağlantıda çoğullanır,
 *   IP başına bağlantı sınırına takılmaz. HTTP/2 desteklemeyen sunucuda HTTP/1.1 ile çok bağlantı açılır.
 * - 128 bağlantılık havuz ve keep-alive: her parça için yeniden TLS el sıkışması yapılmaz
 *   (eski HttpURLConnection yolu her istekten sonra soketi kapatıyordu).
 * - Gzip kapalı (`Accept-Encoding: identity`): Content-Length ve Range bozulmasın.
 */
class OkHttpFetcher(private val userAgent: String = UrlConnectionFetcher.DEFAULT_UA) : HttpFetcher {
    private val client = OkHttpClient.Builder()
        // Masaüstüyle aynı: sunucu destekliyorsa HTTP/2 (64+ istek az sayıda bağlantı üzerinden), değilse HTTP/1.1.
        // Yalnız HTTP/1.1 ile 64 ayrı TCP bağlantısı açılıyordu; CDN'ler (ör. popcornmovies) IP başına bağlantıyı sınırlayıp
        // fazlasını kestiği için kanal sayısı 4'e düşüyor, hız ara ara 0'a iniyordu.
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        // HTTP/2 bağlantısı sessizce ölürse (mobil ağ değişimi) 10 sn içinde fark edilip yenisi açılır.
        .pingInterval(10, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(128, 2, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply { maxRequests = 256; maxRequestsPerHost = 128 })
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    override fun open(url: String, headers: Map<String, String>, method: String, range: LongRange?): HttpResponse {
        val req = try {
            Request.Builder().url(url).apply {
                if (method == "HEAD") head() else get()
                header("User-Agent", userAgent)
                header("Accept-Encoding", "identity")
                headers.forEach { (k, v) ->
                    if (k.equals("Host", true) || k.equals("Content-Length", true) || k.equals("Accept-Encoding", true)) return@forEach
                    header(k, v)
                }
                if (range != null) header("Range", "bytes=${range.first}-${range.last}")
            }.build()
        } catch (e: IllegalArgumentException) {
            throw DownloadException(ErrorKind.InvalidInput, "Bağlantı adresi geçersiz.", e)
        }
        val call = client.newCall(req)
        val resp = try {
            call.execute()
        } catch (e: UnknownHostException) {
            throw DownloadException(ErrorKind.Network, "Sunucu bulunamadı (${Urls.hostOf(url)}). İnternet bağlantınızı kontrol edin.", e)
        } catch (e: SocketTimeoutException) {
            throw DownloadException(ErrorKind.Timeout, "Sunucu zamanında yanıt vermedi.", e)
        } catch (e: IOException) {
            throw DownloadException(ErrorKind.Network, "Ağ bağlantısı kurulamadı.", e)
        }
        val body = if (method == "HEAD") null else resp.body?.byteStream()
        return HttpResponse(resp.code, resp.headers.toMultimap(), body, resp.request.url.toString(), { resp.close() }, { call.cancel() })
    }
}
