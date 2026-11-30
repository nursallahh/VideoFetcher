package io.github.nursallahh.videofetcher.core.util

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Ses parmak izi (Haitsma–Kalker / Philips yöntemi; Chromaprint'in de temeli). Her 100 ms için 32 bit:
 * 300–2000 Hz arasında 33 logaritmik bandın enerjisi; bit = komşu bant farkının zamana göre artıp azalması.
 * Aynı müzik farklı kodlamada / ses düzeyinde de büyük ölçüde aynı bitleri verir.
 *
 * Kullanım: [feed] ile PCM (16 bit, herhangi bir örnek hızı / kanal sayısı) verilir, [result] parmak izini döner.
 */
class AudioFingerprint(private val inRate: Int, private val channels: Int) {
    class Print(val startMs: Long, val hashes: IntArray, val silent: BooleanArray) {
        val size get() = hashes.size
        val endMs get() = startMs + size.toLong() * HOP_MS
        fun write(out: DataOutputStream) {
            out.writeLong(startMs); out.writeInt(size)
            hashes.forEach { out.writeInt(it) }
            val bits = ByteArray((size + 7) / 8); silent.forEachIndexed { i, b -> if (b) bits[i / 8] = (bits[i / 8].toInt() or (1 shl (i % 8))).toByte() }
            out.write(bits)
        }
        companion object {
            fun read(inp: DataInputStream): Print {
                val start = inp.readLong(); val n = inp.readInt()
                require(n in 0..200_000)
                val h = IntArray(n) { inp.readInt() }
                val bits = ByteArray((n + 7) / 8).also { inp.readFully(it) }
                return Print(start, h, BooleanArray(n) { i -> (bits[i / 8].toInt() shr (i % 8)) and 1 == 1 })
            }
        }
    }

    companion object {
        const val RATE = 11_000
        const val HOP = 1_100 // 100 ms
        const val HOP_MS = 100L
        const val N = 2048
        private const val BANDS = 33
        private val window = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / (N - 1))).toFloat() }
        /** Band sınırları (FFT kutusu indisleri). */
        private val edges = IntArray(BANDS + 1) { b ->
            val f = exp(ln(300.0) + (ln(2000.0) - ln(300.0)) * b / BANDS)
            (f * N / RATE).toInt().coerceIn(1, N / 2 - 1)
        }
        private val cosT = FloatArray(N / 2) { cos(2 * PI * it / N).toFloat() }
        private val sinT = FloatArray(N / 2) { -sin(2 * PI * it / N).toFloat() }
        private val rev = IntArray(N).also { r -> val bits = Integer.numberOfTrailingZeros(N); for (i in 0 until N) r[i] = Integer.reverse(i) ushr (32 - bits) }
    }

    private val ring = FloatArray(N)
    private var filled = 0 // ring'e yazılan toplam örnek
    private var sinceHop = 0
    private var acc = 0.0; private var accN = 0; private var phase = 0L
    private var startMs = -1L
    private val hashes = ArrayList<Int>(4096)
    private val silent = ArrayList<Boolean>(4096)
    private var prev: FloatArray? = null
    private val re = FloatArray(N); private val im = FloatArray(N)

    /** [n] adet örnek (kanallar iç içe), ilk örneğin zamanı [ptsUs]. */
    fun feed(pcm: ShortArray, n: Int, ptsUs: Long) {
        if (startMs < 0) startMs = ptsUs / 1000
        var i = 0
        while (i + channels <= n) {
            var m = 0.0
            for (c in 0 until channels) m += pcm[i + c]
            acc += m / channels / 32768.0; accN++
            i += channels
            // Kutu süzgeçli örnek seyreltme → RATE
            phase += RATE
            if (phase >= inRate) { phase -= inRate; push((acc / accN).toFloat()); acc = 0.0; accN = 0 }
        }
    }

    private fun push(x: Float) {
        ring[filled % N] = x
        filled++
        if (filled < N) return
        if (++sinceHop < HOP && hashes.isNotEmpty()) return
        sinceHop = 0
        frame()
    }

    private fun frame() {
        var energy = 0.0
        for (k in 0 until N) {
            val v = ring[(filled - N + k) % N]
            energy += v * v
            re[rev[k]] = v * window[k]; im[rev[k]] = 0f
        }
        fft()
        val e = FloatArray(BANDS)
        for (b in 0 until BANDS) {
            var s = 0f
            for (k in edges[b] until maxOf(edges[b] + 1, edges[b + 1])) s += re[k] * re[k] + im[k] * im[k]
            e[b] = s
        }
        val rms = sqrt(energy / N)
        val p = prev
        var h = 0
        if (p != null) for (m in 0 until 32) {
            if ((e[m] - e[m + 1]) - (p[m] - p[m + 1]) > 0) h = h or (1 shl m)
        }
        prev = e
        hashes += h
        silent += rms < 0.003 // ≈ −50 dBFS: sessizlik/kararma eşleşme sayılmaz
    }

    private fun fft() {
        var len = 2
        while (len <= N) {
            val half = len / 2; val step = N / len
            var i = 0
            while (i < N) {
                for (j in 0 until half) {
                    val wr = cosT[j * step]; val wi = sinT[j * step]
                    val a = i + j; val b = a + half
                    val tr = re[b] * wr - im[b] * wi; val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                }
                i += len
            }
            len *= 2
        }
    }

    /** İlk çerçeve, ilk N örneğin sonunda biter: başlangıç zamanı pencere ortasına göre düzeltilir. */
    fun result(): Print = Print(maxOf(0, startMs) + N * 1000L / RATE / 2, hashes.toIntArray(), silent.toBooleanArray())
}

/**
 * Bölümler arası tekrar eden sesi bulur (Jellyfin Intro Skipper / Plex yöntemi): iki bölümün parmak izleri her
 * kaydırmada karşılaştırılır; bit farkı küçük çerçevelerin oluşturduğu en uzun kesintisiz bölge giriş müziğidir.
 * Aynı yöntem son dakikalara uygulanınca kapanış jeneriği bulunur.
 */
object IntroDetector {
    data class Segment(val aStartMs: Long, val aEndMs: Long, val bStartMs: Long, val bEndMs: Long) {
        val lengthMs get() = aEndMs - aStartMs
    }

    /**
     * @param maxBits iki çerçeve "aynı" sayılırken en çok kaç bit farklı olabilir (32 bitten).
     * @param maxGapMs bölge içindeki eşleşmesiz en uzun ara (müzikteki sessiz an, kodlama farkı).
     */
    fun match(a: AudioFingerprint.Print, b: AudioFingerprint.Print, minMs: Long = 15_000, maxMs: Long = 150_000,
              maxBits: Int = 10, maxGapMs: Long = 3_500): Segment? {
        val ha = a.hashes; val hb = b.hashes; val sa = a.silent; val sb = b.silent
        val na = ha.size; val nb = hb.size
        val hop = AudioFingerprint.HOP_MS
        val minF = (minMs / hop).toInt(); val maxF = (maxMs / hop).toInt(); val gap = (maxGapMs / hop).toInt()
        if (na < minF || nb < minF) return null
        var bestScore = 0; var bestI = -1; var bestLen = 0; var bestShift = 0
        for (shift in -(nb - minF)..(na - minF)) {
            val iFrom = maxOf(0, shift); val iTo = minOf(na, nb + shift)
            if (iTo - iFrom < minF) continue
            var runStart = -1; var last = -1; var hits = 0
            var i = iFrom
            while (i < iTo) {
                val j = i - shift
                if (!sa[i] && !sb[j] && Integer.bitCount(ha[i] xor hb[j]) <= maxBits) {
                    if (runStart < 0 || i - last > gap) {
                        if (runStart >= 0) { val len = last - runStart + 1; if (len in minF..maxF && hits * 100 >= len * 35 && hits > bestScore) { bestScore = hits; bestI = runStart; bestLen = len; bestShift = shift } }
                        runStart = i; hits = 0
                    }
                    last = i; hits++
                }
                i++
            }
            if (runStart >= 0) { val len = last - runStart + 1; if (len in minF..maxF && hits * 100 >= len * 35 && hits > bestScore) { bestScore = hits; bestI = runStart; bestLen = len; bestShift = shift } }
        }
        if (bestI < 0) return null
        val aS = a.startMs + bestI * hop; val aE = aS + bestLen * hop
        val bS = b.startMs + (bestI - bestShift) * hop
        return Segment(aS, aE, bS, bS + bestLen * hop)
    }

    /** Analiz pencereleri: giriş ilk 10 dk (en çok sürenin %35'i), jenerik son 6 dk (en az sürenin %60'ından sonra). */
    fun introWindow(durationMs: Long): Pair<Long, Long> = 0L to minOf(10 * 60_000L, (durationMs * 0.35).toLong()).coerceAtLeast(60_000)
    fun creditsWindow(durationMs: Long): Pair<Long, Long> = maxOf((durationMs * 0.6).toLong(), durationMs - 6 * 60_000L) to durationMs
}

/** Bir bölümün saklanan parmak izleri ([IntroDetector] için) ve bulunan atlama noktaları. */
data class EpisodePrints(val durationMs: Long, val intro: AudioFingerprint.Print?, val credits: AudioFingerprint.Print?) {
    fun save(f: File) {
        f.parentFile?.mkdirs()
        DataOutputStream(f.outputStream().buffered()).use { o ->
            o.writeInt(1); o.writeLong(durationMs)
            o.writeBoolean(intro != null); intro?.write(o)
            o.writeBoolean(credits != null); credits?.write(o)
        }
    }
    companion object {
        fun load(f: File): EpisodePrints? = runCatching {
            DataInputStream(f.inputStream().buffered()).use { i ->
                require(i.readInt() == 1)
                val d = i.readLong()
                val intro = if (i.readBoolean()) AudioFingerprint.Print.read(i) else null
                val credits = if (i.readBoolean()) AudioFingerprint.Print.read(i) else null
                EpisodePrints(d, intro, credits)
            }
        }.getOrNull()
    }
}
