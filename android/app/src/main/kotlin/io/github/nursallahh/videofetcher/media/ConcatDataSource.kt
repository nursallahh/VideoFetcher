package io.github.nursallahh.videofetcher.media

import android.media.MediaDataSource
import io.github.nursallahh.videofetcher.core.download.SegmentIndex
import java.io.File
import java.io.RandomAccessFile

/**
 * .vfcat dizinindeki HLS/DASH segmentlerini tek dosyaymış gibi MediaExtractor'a sunar (kopyasız birleştirme).
 * Her segmentin önündeki sahte resim dizinde atlanmış başlangıçla gelir. Dosyalar ilk okumada açılır.
 */
class ConcatDataSource(index: File) : MediaDataSource() {
    private val parts = SegmentIndex.read(index)
    private val starts = LongArray(parts.size).also { a -> var acc = 0L; parts.forEachIndexed { i, p -> a[i] = acc; acc += p.length } }
    private val total = parts.sumOf { it.length }
    private val open = HashMap<Int, RandomAccessFile>()

    override fun getSize(): Long = total

    // MediaExtractor çok küçük parçalarla (188 bayt – birkaç KB) okur: 1 MB'lık önden okuma tamponu.
    private val cache = ByteArray(1 shl 20)
    private var cacheStart = -1L
    private var cacheLen = 0

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= total) return -1
        if (size >= cache.size) return rawRead(position, buffer, offset, size)
        if (cacheStart < 0 || position < cacheStart || position + size > cacheStart + cacheLen) {
            val n = rawRead(position, cache, 0, cache.size)
            if (n <= 0) { cacheStart = -1; return -1 }
            cacheStart = position; cacheLen = n
        }
        val avail = (cacheStart + cacheLen - position).toInt()
        val n = minOf(size, avail)
        System.arraycopy(cache, (position - cacheStart).toInt(), buffer, offset, n)
        return n
    }

    private fun rawRead(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= total) return -1
        var pos = position
        var written = 0
        var i = starts.binarySearch(pos).let { if (it >= 0) it else -it - 2 }.coerceIn(0, parts.size - 1)
        while (written < size && i < parts.size && pos < total) {
            val p = parts[i]
            val within = pos - starts[i]
            if (within >= p.length) { i++; continue }
            val n = minOf((p.length - within), (size - written).toLong()).toInt()
            val raf = open.getOrPut(i) {
                if (open.size > 8) { open.values.forEach { runCatching { it.close() } }; open.clear() } // açık dosya sayısı sınırlı
                RandomAccessFile(p.file, "r")
            }
            raf.seek(p.offset + within)
            val r = raf.read(buffer, offset + written, n)
            if (r <= 0) break
            written += r; pos += r
            if (r == n) i++
        }
        return if (written == 0) -1 else written
    }

    @Synchronized
    override fun close() { open.values.forEach { runCatching { it.close() } }; open.clear() }
}
