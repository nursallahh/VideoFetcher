package io.github.nursallahh.videofetcher.core.media

import io.github.nursallahh.videofetcher.core.download.SegmentIndex
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Saf Kotlin MPEG-TS → MP4 kap dönüştürücü (ffmpeg `-c copy` karşılığı): H.264 + AAC, yeniden kodlama yok.
 *
 * Android'in MediaExtractor'ı TS'yi 188 baytlık JNI çağrılarıyla okuduğu için büyük dosyalarda çok yavaştır;
 * bu sınıf 1 MB'lık bloklarla okur, örnekleri doğrudan mdat'a yazar ve moov'u sonda ekler (tek geçiş, disk hızında).
 * .vfcat segment dizinini (sahte resim başlıkları atlanmış) doğrudan okur. Zaman damgası sıfırlanması / sıçraması
 * (EXT-X-DISCONTINUITY) ve 33 bit taşması iz başına düzeltilir.
 *
 * Desteklenmeyen girişte (HEVC, MP3/AC3 ses, fMP4…) [Unsupported] fırlatır; çağıran eski yönteme geçer.
 */
object TsToMp4 {
    class Unsupported(msg: String) : Exception(msg)

    data class Result(
        val hasVideo: Boolean, val hasAudio: Boolean, val durationUs: Long,
        val videoSamples: Int, val audioSamples: Int, val width: Int = 0, val height: Int = 0,
    )

    /** Dosya (ya da dizinin ilk segmenti) MPEG-TS mi? */
    fun isTs(f: File): Boolean = runCatching {
        val src = Source(f)
        try {
            val buf = ByteArray(188 * 3 + 2048)
            var n = 0
            while (n < buf.size) { val r = src.read(buf, n, buf.size - n); if (r <= 0) break; n += r }
            (0 until minOf(2048, n - 377).coerceAtLeast(0)).any { i -> buf[i] == SYNC && buf[i + 188] == SYNC && buf[i + 376] == SYNC }
        } finally { src.close() }
    }.getOrDefault(false)

    fun canRemux(video: File, audio: File?): Boolean = isTs(video) && (audio == null || isTs(audio))

    /**
     * [video] (tek TS ya da .vfcat) ve isteğe bağlı ayrı ses [audio] (TS) → [output] MP4/M4A.
     * [progress] 0..1 okunan bayta göre.
     */
    fun remux(video: File, audio: File?, output: File, audioOnly: Boolean = false, progress: (Double) -> Unit = {}): Result {
        val vSrc = Source(video)
        val aSrc = audio?.let { Source(it) }
        val total = (vSrc.total + (aSrc?.total ?: 0L)).coerceAtLeast(1)
        val w = Mp4Writer(output, audioOnly)
        try {
            val vt = if (audioOnly) null else VideoTrack(1)
            val at = AudioTrack(if (audioOnly) 1 else 2)
            val main = Demux(vSrc, wantVideo = !audioOnly, wantAudio = aSrc == null)
            val side = aSrc?.let { Demux(it, wantVideo = false, wantAudio = true) }
            var mainDone = false
            var sideDone = side == null
            var lastReport = 0L
            var tick = 0
            while (!mainDone || !sideDone) {
                if ((++tick and 255) == 0 && Thread.currentThread().isInterrupted) throw InterruptedException()
                // Ayrı ses dosyası varsa: zamanı geride kalan kaynaktan oku (iç içe yazım).
                val useSide = when {
                    sideDone -> false
                    mainDone -> true
                    else -> at.lastSeconds() < (vt?.lastSeconds() ?: at.lastSeconds())
                }
                val d = if (useSide) side!! else main
                val unit = d.next()
                if (unit == null) { if (useSide) sideDone = true else mainDone = true; continue }
                when (unit.kind) {
                    Kind.VIDEO -> vt?.accept(unit, w)
                    Kind.AUDIO -> at.accept(unit, w)
                }
                val read = vSrc.consumed + (aSrc?.consumed ?: 0L)
                if (read - lastReport > (4 shl 20)) { lastReport = read; progress(read.toDouble() / total) }
            }
            main.unsupported?.let { throw Unsupported(it) }
            side?.unsupported?.let { throw Unsupported(it) }
            if (vt != null && main.videoPid >= 0 && vt.count == 0) throw Unsupported("Görüntü izinde anahtar kare bulunamadı")
            if ((vt?.count ?: 0) == 0 && at.count == 0) throw Unsupported("Okunabilir görüntü ya da ses bulunamadı")
            val dur = w.finish(listOfNotNull(vt?.takeIf { it.count > 0 }, at.takeIf { it.count > 0 }))
            progress(1.0)
            return Result(hasVideo = (vt?.count ?: 0) > 0, hasAudio = at.count > 0, durationUs = dur,
                videoSamples = vt?.count ?: 0, audioSamples = at.count, width = vt?.width ?: 0, height = vt?.height ?: 0)
        } catch (e: Throwable) {
            w.abort(); output.delete(); throw e
        } finally {
            vSrc.close(); aSrc?.close()
        }
    }

    private const val SYNC = 0x47.toByte()
    private const val WRAP = 1L shl 33

    // ---------------------------------------------------------------- girdi

    /** Tek dosya ya da .vfcat dizinindeki parçaları ardışık okuyan kaynak. */
    private class Source(f: File) {
        private val parts = if (SegmentIndex.isIndex(f)) SegmentIndex.read(f) else listOf(SegmentIndex.Part(f, 0, f.length()))
        val total = parts.sumOf { it.length }
        var consumed = 0L; private set
        private var idx = -1
        private var raf: RandomAccessFile? = null
        private var left = 0L

        fun read(b: ByteArray, off: Int, len: Int): Int {
            while (left <= 0) {
                raf?.close(); raf = null
                if (++idx >= parts.size) return -1
                val p = parts[idx]
                if (p.length <= 0 || !p.file.exists()) continue
                raf = RandomAccessFile(p.file, "r").also { it.seek(p.offset) }
                left = minOf(p.length, p.file.length() - p.offset)
            }
            val n = raf!!.read(b, off, minOf(len.toLong(), left).toInt())
            if (n <= 0) { left = 0; return read(b, off, len) }
            left -= n; consumed += n
            return n
        }

        fun close() { runCatching { raf?.close() }; raf = null }
    }

    private enum class Kind { VIDEO, AUDIO }

    /** Bir PES'ten çıkan birim: video erişim birimi (Annex B) ya da AAC ADTS yükü. pts/dts ham 33 bit, yoksa -1. */
    private class PesUnit(val kind: Kind, val data: ByteArray, val off: Int, val len: Int, val pts: Long, val dts: Long)

    private class Grow(cap: Int = 1 shl 16) {
        var a = ByteArray(cap); var n = 0
        fun add(src: ByteArray, off: Int, len: Int) {
            if (n + len > a.size) a = a.copyOf(maxOf(a.size * 2, n + len))
            System.arraycopy(src, off, a, n, len); n += len
        }
        fun clear() { n = 0 }
    }

    /** TS paketlerini 1 MB bloklarla okuyup PAT/PMT/PES çözen ayrıştırıcı. */
    private class Demux(val src: Source, val wantVideo: Boolean, val wantAudio: Boolean) {
        private val buf = ByteArray(1 shl 20)
        private var pos = 0; private var lim = 0; private var eof = false
        private var pmtPid = -1
        var videoPid = -1; private set
        private var audioPid = -1
        var unsupported: String? = null; private set
        private val vPes = Grow(1 shl 18); private var vStarted = false
        private val aPes = Grow(1 shl 14); private var aStarted = false
        private val queue = ArrayDeque<PesUnit>()

        fun next(): PesUnit? {
            while (queue.isEmpty()) {
                if (!packet()) { flushAll(); return queue.removeFirstOrNull() }
            }
            return queue.removeFirst()
        }

        private fun fill(): Boolean {
            if (eof) return false
            if (pos > 0) { System.arraycopy(buf, pos, buf, 0, lim - pos); lim -= pos; pos = 0 }
            while (lim < buf.size) {
                val r = src.read(buf, lim, buf.size - lim)
                if (r <= 0) { eof = true; break }
                lim += r
            }
            return lim > 0
        }

        /** Bir paket işler; dosya sonunda false. */
        private fun packet(): Boolean {
            if (lim - pos < 188 && !fill()) return false
            if (lim - pos < 188) { pos = lim; return false }
            if (buf[pos] != SYNC || (pos + 188 < lim && buf[pos + 188] != SYNC)) {
                // Senkron kaydı (segment sınırında artık bayt, bozuk paket): sonraki geçerli 0x47'yi ara.
                if (!resync()) { pos = lim; return false }
            }
            val p = pos
            pos += 188
            val b1 = buf[p + 1].toInt() and 0xFF
            if (b1 and 0x80 != 0) return true // TEI: bozuk paket
            val pusi = b1 and 0x40 != 0
            val pid = ((b1 and 0x1F) shl 8) or (buf[p + 2].toInt() and 0xFF)
            val afc = (buf[p + 3].toInt() shr 4) and 3
            var off = p + 4
            if (afc == 2 || afc == 3) off += 1 + (buf[p + 4].toInt() and 0xFF)
            if (afc == 0 || afc == 2 || off >= p + 188) return true
            val end = p + 188
            when {
                pid == 0 -> if (pusi) pat(off, end)
                pid == pmtPid -> if (pusi) pmt(off, end)
                pid == videoPid -> {
                    if (pusi) { if (vStarted) emit(Kind.VIDEO, vPes); vPes.clear(); vStarted = true }
                    if (vStarted) vPes.add(buf, off, end - off)
                }
                pid == audioPid -> {
                    if (pusi) { if (aStarted) emit(Kind.AUDIO, aPes); aPes.clear(); aStarted = true }
                    if (aStarted) aPes.add(buf, off, end - off)
                }
            }
            return true
        }

        private fun resync(): Boolean {
            var i = pos + 1
            while (true) {
                if (lim - i < 189) {
                    pos = i
                    if (eof) {
                        while (lim - pos >= 188 && buf[pos] != SYNC) pos++
                        return lim - pos >= 188
                    }
                    fill(); i = pos; continue
                }
                if (buf[i] == SYNC && buf[i + 188] == SYNC) { pos = i; return true }
                i++
            }
        }

        private fun u8(i: Int) = buf[i].toInt() and 0xFF

        private fun pat(o: Int, end: Int) {
            val s = o + 1 + u8(o) // pointer_field
            if (s + 8 > end || u8(s) != 0) return
            val secLen = ((u8(s + 1) and 0x0F) shl 8) or u8(s + 2)
            val last = minOf(s + 3 + secLen - 4, end)
            var i = s + 8
            while (i + 4 <= last) {
                val prog = (u8(i) shl 8) or u8(i + 1)
                val pid = ((u8(i + 2) and 0x1F) shl 8) or u8(i + 3)
                if (prog != 0) { if (pmtPid < 0) pmtPid = pid; return }
                i += 4
            }
        }

        private fun pmt(o: Int, end: Int) {
            val s = o + 1 + u8(o)
            if (s + 12 > end || u8(s) != 2) return
            val secLen = ((u8(s + 1) and 0x0F) shl 8) or u8(s + 2)
            val last = minOf(s + 3 + secLen - 4, end)
            val pil = ((u8(s + 10) and 0x0F) shl 8) or u8(s + 11)
            var i = s + 12 + pil
            var badVideo: String? = null; var badAudio: String? = null
            var foundV = -1; var foundA = -1
            while (i + 5 <= last) {
                val type = u8(i)
                val pid = ((u8(i + 1) and 0x1F) shl 8) or u8(i + 2)
                val esLen = ((u8(i + 3) and 0x0F) shl 8) or u8(i + 4)
                when (type) {
                    0x1B -> if (foundV < 0) foundV = pid
                    0x24 -> badVideo = badVideo ?: "HEVC (H.265)"
                    0x02, 0x10 -> badVideo = badVideo ?: "MPEG-2/MPEG-4 video"
                    0x0F -> if (foundA < 0) foundA = pid
                    0x03, 0x04 -> badAudio = badAudio ?: "MP3"
                    0x11 -> badAudio = badAudio ?: "AAC-LATM"
                    0x81, 0x87 -> badAudio = badAudio ?: "AC-3/E-AC-3"
                }
                i += 5 + esLen
            }
            if (wantVideo && videoPid < 0) {
                if (foundV >= 0) videoPid = foundV else if (badVideo != null) unsupported = "Görüntü kodeği $badVideo"
            }
            if (wantAudio && audioPid < 0) {
                if (foundA >= 0) audioPid = foundA else if (badAudio != null) unsupported = unsupported ?: "Ses kodeği $badAudio"
            }
        }

        private fun emit(kind: Kind, g: Grow) {
            val a = g.a; val n = g.n
            if (n < 9 || a[0].toInt() != 0 || a[1].toInt() != 0 || a[2].toInt() != 1) return
            val flags = (a[7].toInt() shr 6) and 3
            val hdr = a[8].toInt() and 0xFF
            val start = 9 + hdr
            if (start > n) return
            var pts = -1L; var dts = -1L
            if (flags and 2 != 0 && n >= 14) pts = ts(a, 9)
            dts = if (flags == 3 && n >= 19) ts(a, 14) else pts
            // Kopya: PES tamponu bir sonraki pakette yeniden kullanılır.
            queue.addLast(PesUnit(kind, a.copyOfRange(start, n), 0, n - start, pts, dts))
        }

        private fun flushAll() {
            if (vStarted) { emit(Kind.VIDEO, vPes); vPes.clear(); vStarted = false }
            if (aStarted) { emit(Kind.AUDIO, aPes); aPes.clear(); aStarted = false }
        }

        private fun ts(a: ByteArray, i: Int): Long {
            fun u(k: Int) = (a[i + k].toLong() and 0xFF)
            return ((u(0) shr 1) and 7 shl 30) or (u(1) shl 22) or ((u(2) shr 1) shl 15) or (u(3) shl 7) or (u(4) shr 1)
        }
    }

    // ---------------------------------------------------------------- zaman çizelgesi

    /** 33 bit açma + süreksizlik düzeltmesi (90 kHz). */
    private class Clock {
        private var lastU = Long.MIN_VALUE
        private var offset = 0L
        fun unwrap(raw: Long): Long {
            if (lastU == Long.MIN_VALUE) { lastU = raw; return raw }
            var d = raw - Math.floorMod(lastU, WRAP)
            if (d < -(WRAP / 2)) d += WRAP else if (d > WRAP / 2) d -= WRAP
            lastU += d
            return lastU
        }
        /** [u] açılmış zaman; [expected] beklenen sonraki zaman (ilk örnekte null). */
        fun adjust(u: Long, expected: Long?): Long {
            var adj = u + offset
            if (expected != null && (adj < expected - 45_000 || adj > expected + 30L * 90_000)) {
                offset += expected - adj; adj = expected
            }
            return adj
        }
    }

    private class LongList(cap: Int = 1024) {
        var a = LongArray(cap); var n = 0
        fun add(v: Long) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v }
        operator fun get(i: Int) = a[i]
    }
    private class IntList(cap: Int = 1024) {
        var a = IntArray(cap); var n = 0
        fun add(v: Int) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v }
        operator fun get(i: Int) = a[i]
        operator fun set(i: Int, v: Int) { a[i] = v }
    }

    private abstract class Track(val id: Int) {
        abstract val timescale: Int
        abstract val isVideo: Boolean
        val sizes = IntList(); val dts = LongList(); val cts = IntList(); val sync = IntList()
        val chunkOffsets = LongList(); val chunkCounts = IntList()
        val count get() = sizes.n
        abstract fun lastSeconds(): Double
        /** Sunumun mutlak başlangıcı (90 kHz). */
        abstract fun presentationStart90(): Long
        /** elst media_time (iz zaman ölçeğinde). */
        abstract fun mediaTime(): Long
        abstract fun sampleEntry(): ByteArray
    }

    private class VideoTrack(id: Int) : Track(id) {
        override val timescale = 90_000
        override val isVideo = true
        val clock = Clock()
        var sps: ByteArray? = null; var pps: ByteArray? = null
        var width = 0; var height = 0
        private var lastDts = Long.MIN_VALUE
        private var frameDur = 3750L
        private var minPts = Long.MAX_VALUE
        private var seenKey = false
        private val out = Grow(1 shl 18)

        override fun lastSeconds() = if (lastDts == Long.MIN_VALUE) -1.0 else lastDts / 90_000.0

        fun accept(u: PesUnit, w: Mp4Writer) {
            if (u.dts < 0 && lastDts == Long.MIN_VALUE) return
            // Annex B → 4 bayt uzunluk önekli NAL dizisi.
            out.clear()
            var key = false
            val a = u.data; val end = u.off + u.len
            var i = findStart(a, u.off, end)
            while (i in 0 until end) {
                val nalStart = i
                var next = findStart(a, nalStart, end)
                var nalEnd = if (next < 0) end else next - 3
                if (next >= 0 && nalEnd > nalStart && a[nalEnd - 1].toInt() == 0) nalEnd-- // 4 baytlık başlangıç kodu
                while (nalEnd > nalStart && next < 0 && a[nalEnd - 1].toInt() == 0) nalEnd-- // sondaki dolgu
                val len = nalEnd - nalStart
                if (len > 0) {
                    when (a[nalStart].toInt() and 0x1F) {
                        9 -> {} // AUD: MP4'te gerekmez
                        7 -> { if (sps == null) { sps = a.copyOfRange(nalStart, nalEnd); parseSps(sps!!) }; put(a, nalStart, len) }
                        8 -> { if (pps == null) pps = a.copyOfRange(nalStart, nalEnd); put(a, nalStart, len) }
                        5 -> { key = true; put(a, nalStart, len) }
                        else -> put(a, nalStart, len)
                    }
                }
                i = next
            }
            if (out.n == 0) return
            if (!seenKey) { if (!key || sps == null || pps == null) return; seenKey = true }
            val rawDts = if (u.dts >= 0) u.dts else u.pts
            val rawPts = if (u.pts >= 0) u.pts else rawDts
            val du = clock.unwrap(rawDts)
            var d = clock.adjust(du, if (lastDts == Long.MIN_VALUE) null else lastDts + frameDur)
            var cto = rawPts - rawDts
            if (cto < -(WRAP / 2)) cto += WRAP else if (cto > WRAP / 2) cto -= WRAP
            if (cto < 0 || cto > 10L * 90_000) cto = 0
            if (lastDts != Long.MIN_VALUE) {
                if (d <= lastDts) d = lastDts + 1
                else if (d - lastDts in 1..(2L * 90_000)) frameDur = d - lastDts
            }
            lastDts = d
            minPts = minOf(minPts, d + cto)
            dts.add(d); cts.add(cto.toInt()); sizes.add(out.n)
            if (key) sync.add(count) // 1 tabanlı örnek numarası (add sonrası count)
            w.write(this, out.a, 0, out.n)
        }

        private fun put(a: ByteArray, off: Int, len: Int) {
            val h = byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte())
            out.add(h, 0, 4); out.add(a, off, len)
        }

        override fun presentationStart90() = minPts
        override fun mediaTime() = minPts - dts[0]

        private fun parseSps(s: ByteArray) = runCatching {
            val r = Bits(unescape(s, 1))
            val profile = r.u(8); r.u(16); r.ue()
            var chroma = 1
            if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                chroma = r.ue(); if (chroma == 3) r.u(1)
                r.ue(); r.ue(); r.u(1)
                if (r.u(1) == 1) for (k in 0 until if (chroma != 3) 8 else 12) if (r.u(1) == 1) {
                    var last = 8; var nxt = 8
                    for (j in 0 until if (k < 6) 16 else 64) { if (nxt != 0) nxt = (last + r.se() + 256) % 256; last = if (nxt == 0) last else nxt }
                }
            }
            r.ue()
            when (r.ue()) {
                0 -> r.ue()
                1 -> { r.u(1); r.se(); r.se(); repeat(r.ue()) { r.se() } }
            }
            r.ue(); r.u(1)
            val wMb = r.ue() + 1; val hMap = r.ue() + 1
            val frameMbsOnly = r.u(1)
            if (frameMbsOnly == 0) r.u(1)
            r.u(1)
            var cl = 0; var cr = 0; var ct = 0; var cb = 0
            if (r.u(1) == 1) { cl = r.ue(); cr = r.ue(); ct = r.ue(); cb = r.ue() }
            val cx = if (chroma == 0 || chroma == 3) 1 else 2
            val cy = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
            width = wMb * 16 - cx * (cl + cr)
            height = (2 - frameMbsOnly) * hMap * 16 - cy * (ct + cb)
        }

        override fun sampleEntry(): ByteArray {
            val s = sps!!; val p = pps!!
            val avcC = box("avcC") {
                writeByte(1); writeByte(s[1].toInt()); writeByte(s[2].toInt()); writeByte(s[3].toInt())
                writeByte(0xFF); writeByte(0xE1); writeShort(s.size); write(s)
                writeByte(1); writeShort(p.size); write(p)
            }
            return box("avc1") {
                write(ByteArray(6)); writeShort(1)
                writeShort(0); writeShort(0); write(ByteArray(12))
                writeShort(width); writeShort(height)
                writeInt(0x00480000); writeInt(0x00480000); writeInt(0); writeShort(1)
                write(ByteArray(32)); writeShort(0x18); writeShort(-1)
                write(avcC)
            }
        }

        companion object {
            /** [from]'dan sonraki ilk 00 00 01'in ardındaki konum; yoksa -1. */
            fun findStart(a: ByteArray, from: Int, end: Int): Int {
                var i = from
                while (i + 2 < end) {
                    if (a[i + 2].toInt() > 1) { i += 3; continue }
                    if (a[i].toInt() == 0 && a[i + 1].toInt() == 0 && a[i + 2].toInt() == 1) return i + 3
                    i++
                }
                return -1
            }
        }
    }

    private class AudioTrack(id: Int) : Track(id) {
        override var timescale = 0
        override val isVideo = false
        val clock = Clock()
        private var profile = 1; private var srIdx = 4; private var channels = 2
        private var next = Long.MIN_VALUE // sonraki çerçevenin zamanı (örnek hızı biriminde)
        private var first90 = 0L
        private val carry = Grow(1 shl 14)

        override fun lastSeconds() = if (next == Long.MIN_VALUE || timescale == 0) -1.0 else next.toDouble() / timescale

        fun accept(u: PesUnit, w: Mp4Writer) {
            if (u.pts >= 0 && carry.n == 0) resync(u.pts)
            carry.add(u.data, u.off, u.len)
            val c = carry.a
            var i = 0
            while (i + 7 <= carry.n) {
                if (c[i].toInt() and 0xFF != 0xFF || c[i + 1].toInt() and 0xF6 != 0xF0) { i++; continue }
                val hdr = if (c[i + 1].toInt() and 1 == 1) 7 else 9
                val len = ((c[i + 3].toInt() and 3) shl 11) or ((c[i + 4].toInt() and 0xFF) shl 3) or ((c[i + 5].toInt() and 0xFF) ushr 5)
                if (len <= hdr) { i++; continue }
                if (i + len > carry.n) break
                if (timescale == 0) {
                    profile = ((c[i + 2].toInt() and 0xFF) shr 6) and 3
                    srIdx = ((c[i + 2].toInt() and 0xFF) shr 2) and 0xF
                    channels = ((c[i + 2].toInt() and 1) shl 2) or (((c[i + 3].toInt() and 0xFF) shr 6) and 3)
                    timescale = RATES.getOrElse(srIdx) { 44_100 }
                    if (pendingPts >= 0) { val p = pendingPts; pendingPts = -1; resync(p) }
                }
                if (next == Long.MIN_VALUE) { i += len; continue } // zaman yok: atla
                dts.add(next); cts.add(0); sizes.add(len - hdr)
                w.write(this, c, i + hdr, len - hdr)
                next += 1024
                i += len
            }
            val rest = carry.n - i
            if (rest > 0) System.arraycopy(c, i, c, 0, rest)
            carry.n = rest
        }

        private var pendingPts = -1L

        private fun resync(rawPts: Long) {
            if (timescale == 0) { pendingPts = rawPts; return }
            val u = clock.unwrap(rawPts)
            val expected90 = if (next == Long.MIN_VALUE) null else next * 90_000 / timescale
            val adj = clock.adjust(u, expected90)
            val target = adj * timescale / 90_000
            if (next == Long.MIN_VALUE) { next = target; first90 = adj }
            else if (target > next + 1024) next = target // gerçek boşluk (eksik segment): sesi zamanında tut
        }

        override fun presentationStart90() = first90
        override fun mediaTime() = 0L

        override fun sampleEntry(): ByteArray {
            val asc = ((profile + 1) shl 11) or (srIdx shl 7) or (channels.coerceAtLeast(1) shl 3)
            val esds = full("esds", 0, 0) {
                writeByte(0x03); writeByte(23); writeShort(id); writeByte(0)
                writeByte(0x04); writeByte(15); writeByte(0x40); writeByte(0x15)
                writeByte(0); writeShort(0); writeInt(0); writeInt(0)
                writeByte(0x05); writeByte(2); writeShort(asc)
                writeByte(0x06); writeByte(1); writeByte(2)
            }
            return box("mp4a") {
                write(ByteArray(6)); writeShort(1)
                writeInt(0); writeInt(0)
                writeShort(channels.coerceAtLeast(1)); writeShort(16); writeShort(0); writeShort(0)
                writeInt(minOf(timescale, 65535) shl 16)
                write(esds)
            }
        }

        companion object {
            val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        }
    }

    // ---------------------------------------------------------------- çıktı

    private class Mp4Writer(val file: File, val audioOnly: Boolean) {
        private val fos = FileOutputStream(file)
        private val ch = fos.channel
        private val bb = ByteBuffer.allocate(1 shl 20)
        private var pos = 0L
        private var mdatStart = 0L
        private var lastTrack: Track? = null
        private var closed = false

        init {
            val ftyp = if (audioOnly) box("ftyp") { writeBytes("M4A "); writeInt(0x200); writeBytes("M4A "); writeBytes("isom"); writeBytes("mp42") }
            else box("ftyp") { writeBytes("isom"); writeInt(0x200); writeBytes("isom"); writeBytes("iso2"); writeBytes("avc1"); writeBytes("mp41") }
            raw(ftyp, 0, ftyp.size)
            mdatStart = pos
            raw(byteArrayOf(0, 0, 0, 1, 'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 0, 0, 0, 0, 0, 0, 0, 0), 0, 16)
        }

        private fun raw(a: ByteArray, off: Int, len: Int) {
            var o = off; var n = len
            while (n > 0) {
                if (!bb.hasRemaining()) flush()
                val k = minOf(n, bb.remaining())
                bb.put(a, o, k); o += k; n -= k
            }
            pos += len
        }

        private fun flush() { bb.flip(); while (bb.hasRemaining()) ch.write(bb); bb.clear() }

        fun write(t: Track, a: ByteArray, off: Int, len: Int) {
            if (lastTrack === t) t.chunkCounts[t.chunkCounts.n - 1] = t.chunkCounts[t.chunkCounts.n - 1] + 1
            else { t.chunkOffsets.add(pos); t.chunkCounts.add(1); lastTrack = t }
            raw(a, off, len)
        }

        /** moov'u yazar, mdat boyutunu düzeltir; film süresini µs döndürür. */
        fun finish(tracks: List<Track>): Long {
            val mdatEnd = pos
            val start90 = tracks.minOf { it.presentationStart90() }
            data class T(val t: Track, val mediaDur: Long, val delayMs: Long, val presMs: Long)
            val info = tracks.map { t ->
                val n = t.count
                val last = if (n > 1) t.dts[n - 1] - t.dts[n - 2] else if (t.isVideo) 3750L else 1024L
                val mediaDur = t.dts[n - 1] - t.dts[0] + last.coerceAtLeast(1)
                val delayMs = (t.presentationStart90() - start90) / 90
                val presMs = (mediaDur - t.mediaTime()).coerceAtLeast(1) * 1000 / t.timescale
                T(t, mediaDur, delayMs, presMs)
            }
            val movieMs = info.maxOf { it.delayMs + it.presMs }
            val moov = box("moov") {
                write(full("mvhd", 1, 0) {
                    writeLong(0); writeLong(0); writeInt(1000); writeLong(movieMs)
                    writeInt(0x00010000); writeShort(0x0100); write(ByteArray(10)); matrix(); write(ByteArray(24))
                    writeInt(tracks.maxOf { it.id } + 1)
                })
                info.forEach { (t, mediaDur, delayMs, presMs) -> write(trak(t, mediaDur, delayMs, presMs)) }
            }
            raw(moov, 0, moov.size)
            flush()
            ch.write(ByteBuffer.allocate(8).putLong(mdatEnd - mdatStart).also { it.flip() }, mdatStart + 8)
            ch.force(false)
            fos.close(); closed = true
            return movieMs * 1000
        }

        fun abort() { if (!closed) { runCatching { fos.close() }; closed = true } }

        private fun trak(t: Track, mediaDur: Long, delayMs: Long, presMs: Long): ByteArray = box("trak") {
            val vt = t as? VideoTrack
            write(full("tkhd", 1, 3) {
                writeLong(0); writeLong(0); writeInt(t.id); writeInt(0); writeLong(delayMs + presMs)
                write(ByteArray(8)); writeShort(0); writeShort(0); writeShort(if (t.isVideo) 0 else 0x0100); writeShort(0)
                matrix(); writeInt((vt?.width ?: 0) shl 16); writeInt((vt?.height ?: 0) shl 16)
            })
            write(box("edts") {
                val entries = if (delayMs > 0) 2 else 1
                write(full("elst", 1, 0) {
                    writeInt(entries)
                    if (delayMs > 0) { writeLong(delayMs); writeLong(-1); writeInt(0x00010000) }
                    writeLong(presMs); writeLong(t.mediaTime()); writeInt(0x00010000)
                })
            })
            write(box("mdia") {
                write(full("mdhd", 1, 0) { writeLong(0); writeLong(0); writeInt(t.timescale); writeLong(mediaDur); writeShort(0x55C4); writeShort(0) })
                write(full("hdlr", 0, 0) {
                    writeInt(0); writeBytes(if (t.isVideo) "vide" else "soun"); write(ByteArray(12))
                    writeBytes(if (t.isVideo) "VideoHandler" else "SoundHandler"); writeByte(0)
                })
                write(box("minf") {
                    write(if (t.isVideo) full("vmhd", 0, 1) { writeLong(0) } else full("smhd", 0, 0) { writeInt(0) })
                    write(box("dinf") { write(full("dref", 0, 0) { writeInt(1); write(full("url ", 0, 1) {}) }) })
                    write(stbl(t, mediaDur))
                })
            })
        }

        private fun stbl(t: Track, mediaDur: Long): ByteArray = box("stbl") {
            val n = t.count
            write(full("stsd", 0, 0) { writeInt(1); write(t.sampleEntry()) })
            // stts: ardışık eşit süreler tek kayıt
            val stts = ByteArrayOutputStream(); val sd = DataOutputStream(stts); var entries = 0
            var runLen = 0; var runDur = -1L
            for (i in 0 until n) {
                val d = if (i + 1 < n) t.dts[i + 1] - t.dts[i] else (mediaDur - (t.dts[n - 1] - t.dts[0]))
                val dd = d.coerceIn(1, Int.MAX_VALUE.toLong())
                if (dd == runDur) runLen++ else { if (runLen > 0) { sd.writeInt(runLen); sd.writeInt(runDur.toInt()); entries++ }; runDur = dd; runLen = 1 }
            }
            if (runLen > 0) { sd.writeInt(runLen); sd.writeInt(runDur.toInt()); entries++ }
            write(full("stts", 0, 0) { writeInt(entries); write(stts.toByteArray()) })
            if (t.isVideo && (0 until n).any { t.cts[it] != 0 }) {
                val c = ByteArrayOutputStream(); val cd = DataOutputStream(c); var ce = 0
                var rl = 0; var rv = Int.MIN_VALUE
                for (i in 0 until n) { val v = t.cts[i]; if (v == rv) rl++ else { if (rl > 0) { cd.writeInt(rl); cd.writeInt(rv); ce++ }; rv = v; rl = 1 } }
                if (rl > 0) { cd.writeInt(rl); cd.writeInt(rv); ce++ }
                write(full("ctts", 0, 0) { writeInt(ce); write(c.toByteArray()) })
            }
            if (t.isVideo) write(full("stss", 0, 0) { writeInt(t.sync.n); for (i in 0 until t.sync.n) writeInt(t.sync[i]) })
            // stsc: aynı örnek sayılı ardışık parçalar tek kayıt
            val sc = ByteArrayOutputStream(); val scd = DataOutputStream(sc); var se = 0; var prev = -1
            for (i in 0 until t.chunkCounts.n) { val k = t.chunkCounts[i]; if (k != prev) { scd.writeInt(i + 1); scd.writeInt(k); scd.writeInt(1); se++; prev = k } }
            write(full("stsc", 0, 0) { writeInt(se); write(sc.toByteArray()) })
            write(full("stsz", 0, 0) { writeInt(0); writeInt(n); for (i in 0 until n) writeInt(t.sizes[i]) })
            write(full("co64", 0, 0) { writeInt(t.chunkOffsets.n); for (i in 0 until t.chunkOffsets.n) writeLong(t.chunkOffsets[i]) })
        }
    }

    // ---------------------------------------------------------------- yardımcılar

    private fun DataOutputStream.matrix() {
        writeInt(0x00010000); writeInt(0); writeInt(0); writeInt(0); writeInt(0x00010000); writeInt(0); writeInt(0); writeInt(0); writeInt(0x40000000)
    }

    private fun box(type: String, body: DataOutputStream.() -> Unit): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).body()
        val content = bos.toByteArray()
        val out = ByteArrayOutputStream(content.size + 8)
        DataOutputStream(out).apply { writeInt(content.size + 8); writeBytes(type); write(content) }
        return out.toByteArray()
    }

    private fun full(type: String, version: Int, flags: Int, body: DataOutputStream.() -> Unit) =
        box(type) { writeInt((version shl 24) or flags); body() }

    /** NAL'dan öykünme önleme baytlarını (00 00 03) çıkarır. */
    private fun unescape(a: ByteArray, from: Int): ByteArray {
        val o = ByteArrayOutputStream(a.size)
        var zeros = 0
        for (i in from until a.size) {
            val b = a[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) { zeros = 0; continue }
            o.write(b); zeros = if (b == 0) zeros + 1 else 0
        }
        return o.toByteArray()
    }

    private class Bits(val a: ByteArray) {
        private var bit = 0
        fun u(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or (((a[bit ushr 3].toInt() shr (7 - (bit and 7))) and 1)); bit++ }; return v }
        fun ue(): Int { var z = 0; while (u(1) == 0) { z++; if (z > 31) error("bozuk SPS") }; return ((1 shl z) - 1) + if (z > 0) u(z) else 0 }
        fun se(): Int { val k = ue(); return if (k and 1 == 1) (k + 1) / 2 else -(k / 2) }
    }
}
