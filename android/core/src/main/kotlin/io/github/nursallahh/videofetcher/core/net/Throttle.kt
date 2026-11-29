package io.github.nursallahh.videofetcher.core.net

import java.io.FilterInputStream


/**
 * Tüm indirmeler için ortak hız sınırı (jeton kovası). [bytesPerSecond] 0 ise sınır yok.
 * Okumalar IO iş parçacıklarında olduğu için bekleme `Thread.sleep` ile yapılır.
 */
class RateLimiter(@Volatile var bytesPerSecond: Long = 0) {
    private val lock = Object()
    private var available = 0.0
    private var lastNs = System.nanoTime()

    /** [n] bayt okunduktan sonra çağrılır; sınırı aşıyorsa gereken süre kadar bekletir. */
    fun consume(n: Int) {
        val rate = bytesPerSecond
        if (rate <= 0 || n <= 0) return
        val waitMs = synchronized(lock) {
            val now = System.nanoTime()
            available = minOf(rate.toDouble(), available + (now - lastNs) / 1e9 * rate)
            lastNs = now
            available -= n
            if (available >= 0) 0L else (-available * 1000.0 / rate).toLong()
        }
        if (waitMs > 0) Thread.sleep(minOf(waitMs, 2_000))
    }
}

/** [inner] istemcisinin yanıt gövdelerini [limiter] üzerinden okur. */
class ThrottledFetcher(private val inner: HttpFetcher, private val limiter: RateLimiter) : HttpFetcher {
    override fun open(url: String, headers: Map<String, String>, method: String, range: LongRange?): HttpResponse {
        val r = inner.open(url, headers, method, range)
        val body = r.body ?: return r
        return r.withBody(object : FilterInputStream(body) {
            override fun read(): Int = super.read().also { if (it >= 0) limiter.consume(1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { limiter.consume(it) }
        })
    }
}

