package io.github.nursallahh.videofetcher.core.media

import io.github.nursallahh.videofetcher.core.util.Subtitles
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * Altyazıyı MP4'ün içine ayrı, açılıp kapatılabilir bir iz olarak gömer (3GPP Timed Text / tx3g = ffmpeg "mov_text").
 * Masaüstündeki `ffmpeg -c:s mov_text` karşılığı; Android'de ffmpeg olmadan, video ve ses yeniden kodlanmadan çalışır.
 *
 * Yöntem: dosyanın moov kutusuna yeni bir `trak` eklenir, altyazı örnekleri dosyanın sonuna yeni bir `mdat` olarak yazılır.
 * moov verinin önündeyse (faststart) moov büyüdüğü için diğer izlerin parça adresleri (stco/co64) kaydırılır.
 * Parçalı MP4 (moof) desteklenmez: false döner, çağıran altyazıyı yan dosya (.srt) olarak bırakır.
 */
object Mp4SubtitleEmbedder {

    private class Box(val type: String, val start: Long, val size: Long, val header: Int)

    /** [input] → [output]; başarılıysa true. [lang3] ISO-639-2 ("tur", "eng"). */
    fun embed(input: File, output: File, cues: List<Subtitles.Cue>, lang3: String, title: String? = null): Boolean {
        if (cues.isEmpty()) return false
        RandomAccessFile(input, "r").use { raf ->
            val top = readBoxes(raf, 0, raf.length())
            if (top.any { it.type == "moof" }) return false
            val moov = top.firstOrNull { it.type == "moov" } ?: return false
            if (moov.header != 8 || moov.size > Int.MAX_VALUE / 2) return false
            if (top.none { it.type == "mdat" }) return false
            val moovBytes = ByteArray((moov.size).toInt())
            raf.seek(moov.start); raf.readFully(moovBytes)

            val mvhd = findChild(moovBytes, 8, moovBytes.size, "mvhd") ?: return false
            val mv = ByteBuffer.wrap(moovBytes)
            val mvVersion = moovBytes[mvhd.first + 8].toInt()
            val movieTimescale: Long
            val nextTrackIdPos: Int
            if (mvVersion == 1) {
                movieTimescale = mv.getInt(mvhd.first + 8 + 4 + 16).toLong() and 0xFFFFFFFFL
                nextTrackIdPos = mvhd.first + 8 + 4 + 28 + 76
            } else {
                movieTimescale = mv.getInt(mvhd.first + 8 + 4 + 8).toLong() and 0xFFFFFFFFL
                nextTrackIdPos = mvhd.first + 8 + 4 + 16 + 76
            }
            if (movieTimescale <= 0) return false
            val nextTrackId = mv.getInt(nextTrackIdPos)
            val trackId = if (nextTrackId > 0) nextTrackId else maxTrackId(moovBytes) + 1

            // Örnekler: boşluklar 2 baytlık boş örnekle doldurulur (zaman çizelgesi kesintisiz olmalı).
            val samples = buildSamples(cues)
            val totalMs = samples.sumOf { it.second }
            val sampleData = ByteArrayOutputStream().apply { samples.forEach { write(it.first) } }.toByteArray()

            val moovIsBeforeData = top.indexOf(moov) < top.indexOfFirst { it.type == "mdat" }
            // Yeni dosya düzeni: moov dışındaki kutular sırasıyla, moov kendi yerinde, altyazı mdat'ı en sonda.
            fun layoutTrak(chunkOffset: Long) = trak(trackId, lang3, samples, totalMs, movieTimescale, chunkOffset, title)
            val probeTrak = layoutTrak(Long.MAX_VALUE / 2) // boyutu hesaplamak için (co64 ile)
            val delta = probeTrak.size.toLong()
            val newMoovSize = moov.size + delta
            val fileEndAfter = top.last().let { it.start + it.size } + delta
            val subMdatHeader = 16 // largesize'lı mdat başlığı (her boyutta güvenli)
            val chunkOffset = fileEndAfter + subMdatHeader
            val trakBytes = layoutTrak(chunkOffset)
            check(trakBytes.size.toLong() == delta)

            val newMoov = ByteArray(newMoovSize.toInt())
            System.arraycopy(moovBytes, 0, newMoov, 0, moovBytes.size)
            System.arraycopy(trakBytes, 0, newMoov, moovBytes.size, trakBytes.size)
            ByteBuffer.wrap(newMoov).putInt(0, newMoovSize.toInt())
            ByteBuffer.wrap(newMoov).putInt(nextTrackIdPos, trackId + 1)
            if (moovIsBeforeData && !shiftChunkOffsets(newMoov, 8, moovBytes.size, delta)) return false

            output.delete()
            FileChannel.open(output.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                val inCh = raf.channel
                for (b in top) {
                    if (b === moov) { out.write(ByteBuffer.wrap(newMoov)); continue }
                    var pos = b.start; val end = b.start + b.size
                    while (pos < end) pos += inCh.transferTo(pos, end - pos, out)
                }
                val hdr = ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray()).putLong(16L + sampleData.size).flip()
                out.write(hdr)
                out.write(ByteBuffer.wrap(sampleData))
            }
            return true
        }
    }

    /**
     * Dosyayı kopyalamadan gömer (4 GB'lık filmde dakikalar süren kopyayı önler): altyazı örnekleri ve yeni moov
     * dosyanın sonuna eklenir, eski moov kutusunun türü "free" yapılır. Mevcut veri yerinden oynamadığı için
     * hiçbir parça adresi değişmez. İşlem yarıda kesilirse dosya eski hâliyle oynamaya devam eder.
     */
    fun embedInPlace(file: File, cues: List<Subtitles.Cue>, lang3: String, title: String? = null): Boolean {
        if (cues.isEmpty()) return false
        RandomAccessFile(file, "rw").use { raf ->
            val top = readBoxes(raf, 0, raf.length())
            if (top.any { it.type == "moof" }) return false
            val moov = top.firstOrNull { it.type == "moov" } ?: return false
            if (moov.header != 8 || moov.size > Int.MAX_VALUE / 2 || top.none { it.type == "mdat" }) return false
            val end = top.last().let { it.start + it.size }
            if (end != raf.length()) return false // sonda tanınmayan veri var: dokunma
            val moovBytes = ByteArray(moov.size.toInt())
            raf.seek(moov.start); raf.readFully(moovBytes)
            val mvhd = findChild(moovBytes, 8, moovBytes.size, "mvhd") ?: return false
            val mv = ByteBuffer.wrap(moovBytes)
            val v1 = moovBytes[mvhd.first + 8].toInt() == 1
            val movieTimescale = (mv.getInt(mvhd.first + 8 + 4 + if (v1) 16 else 8).toLong() and 0xFFFFFFFFL).takeIf { it > 0 } ?: return false
            val nextTrackIdPos = mvhd.first + 8 + 4 + (if (v1) 28 else 16) + 76
            val trackId = mv.getInt(nextTrackIdPos).takeIf { it > 0 } ?: (maxTrackId(moovBytes) + 1)
            val samples = buildSamples(cues)
            val totalMs = samples.sumOf { it.second }
            val sampleData = ByteArrayOutputStream().apply { samples.forEach { write(it.first) } }.toByteArray()
            val trakBytes = trak(trackId, lang3, samples, totalMs, movieTimescale, end + 16, title)
            val newMoov = ByteArray(moovBytes.size + trakBytes.size)
            System.arraycopy(moovBytes, 0, newMoov, 0, moovBytes.size)
            System.arraycopy(trakBytes, 0, newMoov, moovBytes.size, trakBytes.size)
            ByteBuffer.wrap(newMoov).putInt(0, newMoov.size).putInt(nextTrackIdPos, trackId + 1)
            raf.seek(end)
            raf.write(ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray()).putLong(16L + sampleData.size).array())
            raf.write(sampleData)
            raf.write(newMoov)
            raf.fd.sync()
            // Son adım: eski moov "free" olur (yeni moov artık tek geçerli moov).
            raf.seek(moov.start + 4); raf.write("free".toByteArray(Charsets.US_ASCII))
            return true
        }
    }

    /**
     * Bölüm işaretleri (VLC, MPC, PotPlayer, Plex… "sonraki bölüm" ile girişi atlar): moov/udta/chpl (Nero/GPAC)
     * ve QuickTime bölüm izi (görüntü izinden tref/chap ile). [embedInPlace] gibi kopyasız: yeni moov sona eklenir,
     * eski moov "free" olur. [chapters]: (başlangıç ms, ad), artan sırada. Zaten bölüm varsa dokunmaz (false).
     */
    fun addChaptersInPlace(file: File, chapters: List<Pair<Long, String>>, durationMs: Long): Boolean {
        val list = chapters.sortedBy { it.first }.distinctBy { it.first }.filter { it.first in 0 until durationMs }
        if (list.size < 2 || durationMs <= 0) return false
        RandomAccessFile(file, "rw").use { raf ->
            val top = readBoxes(raf, 0, raf.length())
            if (top.any { it.type == "moof" }) return false
            val moov = top.firstOrNull { it.type == "moov" } ?: return false
            if (moov.header != 8 || moov.size > Int.MAX_VALUE / 2 || top.none { it.type == "mdat" }) return false
            val end = top.last().let { it.start + it.size }
            if (end != raf.length()) return false
            val mb = ByteArray(moov.size.toInt())
            raf.seek(moov.start); raf.readFully(mb)
            // moov'un doğrudan alt kutuları
            val kids = mutableListOf<ByteArray>()
            run {
                var p = 8; val bb = ByteBuffer.wrap(mb)
                while (p + 8 <= mb.size) { val sz = bb.getInt(p); if (sz < 8 || p + sz > mb.size) return false; kids += mb.copyOfRange(p, p + sz); p += sz }
            }
            fun type(b: ByteArray) = String(b, 4, 4, Charsets.ISO_8859_1)
            val udtaOld = kids.firstOrNull { type(it) == "udta" }
            if (udtaOld != null && findChild(udtaOld, 8, udtaOld.size, "chpl") != null) return false
            val mvhd = kids.firstOrNull { type(it) == "mvhd" } ?: return false
            val v1 = mvhd[8].toInt() == 1
            val mvb = ByteBuffer.wrap(mvhd)
            val movieTs = (mvb.getInt(8 + 4 + if (v1) 16 else 8).toLong() and 0xFFFFFFFFL).takeIf { it > 0 } ?: return false
            val nextIdPos = 8 + 4 + (if (v1) 28 else 16) + 76
            val trackId = mvb.getInt(nextIdPos).takeIf { it > 0 } ?: (maxTrackId(mb) + 1)
            mvb.putInt(nextIdPos, trackId + 1)
            // Bölüm izi: her bölüm bir metin örneği
            val samples = list.mapIndexed { i, (t, name) ->
                val next = list.getOrNull(i + 1)?.first ?: durationMs
                textSample(name) to (next - t).coerceAtLeast(1)
            }.let { s -> if (list.first().first > 0) listOf(textSample("") to list.first().first) + s else s }
            val sampleData = ByteArrayOutputStream().apply { samples.forEach { write(it.first) } }.toByteArray()
            val totalMs = samples.sumOf { it.second }
            val chapTrak = trak(trackId, "und", samples, totalMs, movieTs, end + 16, "Chapters", chapter = true)
            // İlk görüntü izine tref/chap
            var tagged = false
            val newKids = kids.map { k ->
                if (!tagged && type(k) == "trak" && isVideoTrak(k)) {
                    tagged = true
                    val tref = box("tref", box("chap", ByteBuffer.allocate(4).putInt(trackId).array()))
                    val nk = k + tref; ByteBuffer.wrap(nk).putInt(0, nk.size); nk
                } else k
            }
            // chpl (sürüm 1): 4 bayt ayrılmış, 1 bayt sayı, her bölüm: 8 bayt başlangıç (100 ns), 1 bayt ad uzunluğu, ad
            val chpl = box("chpl", bytes {
                writeInt(0x01000000); writeInt(0); writeByte(list.size.coerceAtMost(255))
                list.take(255).forEach { (t, name) -> val n = name.toByteArray(Charsets.UTF_8).take(255).toByteArray(); writeLong(t * 10_000); writeByte(n.size); write(n) }
            })
            val udta = if (udtaOld != null) (udtaOld + chpl).also { ByteBuffer.wrap(it).putInt(0, it.size) } else box("udta", chpl)
            val body = ByteArrayOutputStream()
            newKids.filter { type(it) != "udta" }.forEach { body.write(it) }
            body.write(chapTrak); body.write(udta)
            val newMoov = box("moov", body.toByteArray())
            raf.seek(end)
            raf.write(ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray()).putLong(16L + sampleData.size).array())
            raf.write(sampleData)
            raf.write(newMoov)
            raf.fd.sync()
            raf.seek(moov.start + 4); raf.write("free".toByteArray(Charsets.US_ASCII))
            return true
        }
    }

    private fun isVideoTrak(trak: ByteArray): Boolean {
        val mdia = findChild(trak, 8, trak.size, "mdia") ?: return false
        val hdlr = findChild(trak, mdia.first + 8, mdia.first + mdia.second, "hdlr") ?: return false
        return String(trak, hdlr.first + 16, 4, Charsets.ISO_8859_1) == "vide"
    }

    // ---- örnekler ----

    /** (örnek baytları, süre ms) listesi. */
    private fun buildSamples(cues: List<Subtitles.Cue>): List<Pair<ByteArray, Long>> {
        val out = mutableListOf<Pair<ByteArray, Long>>()
        var t = 0L
        for (c in cues.sortedBy { it.startMs }) {
            val start = maxOf(c.startMs, t)
            val end = maxOf(c.endMs, start + 1)
            if (start > t) out += textSample("") to (start - t)
            out += textSample(c.text) to (end - start)
            t = end
        }
        out += textSample("") to 1L // son satır ekranda kalmasın
        return out
    }

    private fun textSample(text: String): ByteArray {
        val b = text.replace("\r", "").toByteArray(Charsets.UTF_8).let { if (it.size > 65_000) it.copyOf(65_000) else it }
        return ByteBuffer.allocate(2 + b.size).putShort(b.size.toShort()).put(b).array()
    }

    // ---- kutular ----

    private fun box(type: String, body: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray(Charsets.US_ASCII)).put(body).array()

    private fun bytes(f: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).f() }.toByteArray()

    private fun trak(id: Int, lang3: String, samples: List<Pair<ByteArray, Long>>, totalMs: Long, movieTs: Long, chunkOffset: Long, title: String?,
                     chapter: Boolean = false): ByteArray {
        val durMovie = totalMs * movieTs / 1000
        val tkhd = box("tkhd", bytes {
            // sürüm 1; altyazı: etkin + filmde. Bölüm izi (QuickTime chapter) kapalı: oynatıcı onu altyazı olarak göstermez.
            writeInt(1 shl 24 or if (chapter) 0x0 else 0x3)
            writeLong(0); writeLong(0) // oluşturma / değiştirme
            writeInt(id); writeInt(0)
            writeLong(durMovie)
            writeLong(0) // ayrılmış
            writeShort(0) // katman
            writeShort(if (chapter) 0 else 2) // alternate_group: altyazılar ayrı grup
            writeShort(0) // ses düzeyi
            writeShort(0)
            intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000).forEach { writeInt(it) }
            writeInt(0); writeInt(0) // genişlik / yükseklik
        })
        val mdhd = box("mdhd", bytes {
            writeInt(1 shl 24)
            writeLong(0); writeLong(0)
            writeInt(1000); writeLong(totalMs)
            writeShort(packLang(lang3)); writeShort(0)
        })
        val hdlr = box("hdlr", bytes {
            writeInt(0); writeInt(0); write((if (chapter) "text" else "sbtl").toByteArray()); writeInt(0); writeInt(0); writeInt(0)
            write((title ?: "Altyazı").toByteArray(Charsets.UTF_8)); write(0)
        })
        val nmhd = box("nmhd", bytes { writeInt(0) })
        val dinf = box("dinf", box("dref", bytes { writeInt(0); writeInt(1); write(box("url ", bytes { writeInt(1) })) }))
        val tx3g = box("tx3g", bytes {
            write(ByteArray(6)); writeShort(1) // data_reference_index
            writeInt(0) // displayFlags
            writeByte(1); writeByte(-1) // yatay ortala, alta yasla
            writeInt(0) // arka plan rengi
            writeShort(0); writeShort(0); writeShort(0); writeShort(0) // BoxRecord
            writeShort(0); writeShort(0); writeShort(1); writeByte(0); writeByte(18); writeInt(0xFFFFFFFF.toInt()) // StyleRecord
            val font = "Serif".toByteArray()
            write(box("ftab", bytes { writeShort(1); writeShort(1); writeByte(font.size); write(font) }))
        })
        val stsd = box("stsd", bytes { writeInt(0); writeInt(1); write(tx3g) })
        val stts = box("stts", bytes {
            // ardışık aynı süreler birleştirilir
            val runs = mutableListOf<Pair<Int, Long>>()
            samples.forEach { (_, d) -> if (runs.isNotEmpty() && runs.last().second == d) runs[runs.size - 1] = runs.last().first + 1 to d else runs += 1 to d }
            writeInt(0); writeInt(runs.size); runs.forEach { (n, d) -> writeInt(n); writeInt(d.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
        })
        val stsc = box("stsc", bytes { writeInt(0); writeInt(1); writeInt(1); writeInt(samples.size); writeInt(1) })
        val stsz = box("stsz", bytes { writeInt(0); writeInt(0); writeInt(samples.size); samples.forEach { writeInt(it.first.size) } })
        val co64 = box("co64", bytes { writeInt(0); writeInt(1); writeLong(chunkOffset) })
        val stbl = box("stbl", stsd + stts + stsc + stsz + co64)
        val minf = box("minf", nmhd + dinf + stbl)
        val mdia = box("mdia", mdhd + hdlr + minf)
        return box("trak", tkhd + mdia)
    }

    private fun packLang(l: String): Int {
        val s = (l.lowercase().filter { it in 'a'..'z' } + "und").take(3)
        return ((s[0] - '`') shl 10) or ((s[1] - '`') shl 5) or (s[2] - '`')
    }

    // ---- ayrıştırma ----

    private fun readBoxes(raf: RandomAccessFile, from: Long, to: Long): List<Box> {
        val out = mutableListOf<Box>()
        var pos = from
        val h = ByteArray(16)
        while (pos + 8 <= to) {
            raf.seek(pos); raf.readFully(h, 0, 8)
            var size = ByteBuffer.wrap(h, 0, 4).int.toLong() and 0xFFFFFFFFL
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) { raf.readFully(h, 8, 8); size = ByteBuffer.wrap(h, 8, 8).long; header = 16 }
            else if (size == 0L) size = to - pos
            if (size < header || pos + size > to) break
            out += Box(type, pos, size, header)
            pos += size
        }
        return out
    }

    private val containers = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex")

    /** [from, to) içindeki doğrudan alt kutu: (başlangıç, boyut). */
    private fun findChild(b: ByteArray, from: Int, to: Int, type: String): Pair<Int, Int>? {
        var p = from
        val bb = ByteBuffer.wrap(b)
        while (p + 8 <= to) {
            val size = bb.getInt(p)
            if (size < 8 || p + size > to) return null
            if (String(b, p + 4, 4, Charsets.ISO_8859_1) == type) return p to size
            p += size
        }
        return null
    }

    private fun maxTrackId(moov: ByteArray): Int {
        var max = 0
        walk(moov, 8, moov.size) { type, p, _ ->
            if (type == "tkhd") {
                val v = moov[p + 8].toInt()
                max = maxOf(max, ByteBuffer.wrap(moov).getInt(p + 12 + if (v == 1) 16 else 8))
            }
            true
        }
        return max
    }

    /** Var olan izlerin parça adreslerini [delta] kadar kaydırır. Taşma olursa false. */
    private fun shiftChunkOffsets(moov: ByteArray, from: Int, to: Int, delta: Long): Boolean {
        val bb = ByteBuffer.wrap(moov)
        return walk(moov, from, to) { type, p, _ ->
            when (type) {
                "stco" -> {
                    val n = bb.getInt(p + 12)
                    for (i in 0 until n) {
                        val at = p + 16 + i * 4
                        val v = (bb.getInt(at).toLong() and 0xFFFFFFFFL) + delta
                        if (v > 0xFFFFFFFFL) return@walk false
                        bb.putInt(at, v.toInt())
                    }
                    true
                }
                "co64" -> {
                    val n = bb.getInt(p + 12)
                    for (i in 0 until n) { val at = p + 16 + i * 8; bb.putLong(at, bb.getLong(at) + delta) }
                    true
                }
                else -> true
            }
        }
    }

    private fun walk(b: ByteArray, from: Int, to: Int, f: (String, Int, Int) -> Boolean): Boolean {
        var p = from
        val bb = ByteBuffer.wrap(b)
        while (p + 8 <= to) {
            val size = bb.getInt(p)
            if (size < 8 || p + size > to) return true
            val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
            if (!f(type, p, size)) return false
            if (type in containers && !walk(b, p + 8, p + size, f)) return false
            p += size
        }
        return true
    }
}
