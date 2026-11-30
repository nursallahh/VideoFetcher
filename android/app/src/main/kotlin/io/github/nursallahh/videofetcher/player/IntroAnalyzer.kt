package io.github.nursallahh.videofetcher.player

import android.content.Context
import android.net.Uri
import android.util.Log
import io.github.nursallahh.videofetcher.core.media.Mp4SubtitleEmbedder
import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.util.EpisodePrints
import io.github.nursallahh.videofetcher.core.util.FileNames
import io.github.nursallahh.videofetcher.core.util.IntroDetector
import io.github.nursallahh.videofetcher.core.util.Json
import io.github.nursallahh.videofetcher.core.util.MediaNamer
import io.github.nursallahh.videofetcher.core.util.SkipInfo
import io.github.nursallahh.videofetcher.core.util.SkipSources
import io.github.nursallahh.videofetcher.media.AndroidAudioFingerprinter
import java.io.File
import java.io.RandomAccessFile

/**
 * Dizi ve animelerde giriş / jenerik bulucu. Sıra:
 * 1. Topluluk veritabanları: AniSkip (anime), SkipDB (diziler) — kesin zamanlar.
 * 2. Ses parmak izi: aynı dizinin daha önce indirilen bölümleriyle karşılaştırılır (Jellyfin Intro Skipper / Plex
 *    yöntemi). İlk bölümde eşleşecek bölüm yoktur; ikinci bölüm inince ikisi birden bulunur.
 * Bulunan noktalar oynatıcıda "Giriş atlansın mı?" sorusu için saklanır ve MP4'e bölüm (chapter) olarak yazılır:
 * VLC, MX Player, PotPlayer gibi oynatıcılarda "sonraki bölüm" ile giriş atlanır.
 */
class IntroAnalyzer(private val context: Context, private val http: HttpFetcher) {
    data class Entry(val key: String, val uri: String, val series: String, val season: Int?, val episode: Int?, val info: SkipInfo)

    private val file = File(context.filesDir, "skips.json")
    private val fpDir = File(context.filesDir, "fp")
    private val lock = Any()
    private val entries: MutableMap<String, Entry> by lazy { load() }
    private val fingerprinter by lazy { AndroidAudioFingerprinter(context) }

    companion object {
        private const val TAG = "VideoFetcher"
        private val ext = Regex("""(?i)\.(mp4|m4v|mkv|webm|ts|mov|avi)$""")
        /** Dosya adı ya da oynatıcı başlığı → anahtar (uzantı ve büyük/küçük harf farkı yok sayılır). */
        fun keyOf(name: String) = MediaNamer.fold(ext.replace(name.trim(), ""))
    }

    /**
     * Aynı dosya mı: MediaStore aynı kaydı "external" ve "external_primary" birimleriyle farklı adreslerle verebilir
     * (kaydederken biri, Dosyalarım listesinde öteki); kayıt numarası ve türü karşılaştırılır.
     */
    private fun sameMedia(a: String, b: Uri): Boolean {
        if (a == b.toString()) return true
        val ua = Uri.parse(a)
        if (ua.authority != b.authority) return false
        val sa = ua.pathSegments; val sb = b.pathSegments
        return sa.size >= 2 && sb.size >= 2 && sa.last() == sb.last() && sa[sa.size - 2] == sb[sb.size - 2] && sa.last().all { it.isDigit() }
    }

    private fun entryFor(uri: Uri?, title: String?): Entry? =
        uri?.let { u -> entries.values.firstOrNull { sameMedia(it.uri, u) } } ?: title?.let { entries[keyOf(it)] }

    /** Oynatıcı: önce adres (birim farkı yok sayılır), sonra ada göre. */
    fun lookup(uri: Uri?, title: String?): SkipInfo? = synchronized(lock) { entryFor(uri, title)?.info?.takeIf { it.hasIntro || it.hasCredits } }

    fun has(uri: Uri): Boolean = synchronized(lock) { entryFor(uri, null)?.info?.let { it.hasIntro || it.hasCredits } == true }

    /** Dosyalarım için kısa durum: "Giriş 1:05–2:35 · Jenerik 41:20" ya da null. */
    fun describe(uri: Uri, name: String): String? {
        val i = synchronized(lock) { entryFor(uri, name)?.info } ?: return null
        fun t(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)
        val parts = mutableListOf<String>()
        if (i.hasIntro) parts += "Giriş ${t(i.introStartMs!!)}–${t(i.introEndMs!!)}"
        i.creditsStartMs?.let { parts += "Jenerik ${t(it)}" }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /**
     * Girişi elle işaretleme (oynatıcıdan): bu bölüme kaydedilir; aynı dizinin taranmış diğer bölümlerinde bu giriş
     * müziği ses parmak iziyle aranır ve bulunanlara da uygulanır. Diğer bölümlerden kaçına uygulandığını döndürür.
     */
    fun mark(uri: Uri, displayName: String, startMs: Long, endMs: Long): Int {
        if (endMs - startMs < 3_000) return 0
        val name = MediaNamer.parse(ext.replace(displayName, ""))
        val key = keyOf(displayName)
        val series = MediaNamer.fold(name.title)
        val old = synchronized(lock) { entryFor(uri, displayName) }
        val info = (old?.info ?: SkipInfo()).copy(introStartMs = startMs, introEndMs = endMs, source = "Elle")
        save(Entry(old?.key ?: key, uri.toString(), series, name.season, name.episode, info))
        runCatching { writeChapters(uri, info) }
        if (!name.isSeries) return 0
        val seriesDir = File(fpDir, FileNames.sanitize(series).ifBlank { "dizi" })
        val myFp = File(seriesDir, FileNames.sanitize(old?.key ?: key) + ".fp")
        val ref = EpisodePrints.load(myFp)?.intro?.let { slice(it, startMs, endMs) }
            ?: runCatching { fingerprinter.print(uri, startMs, endMs) }.getOrNull() ?: return 0
        val len = endMs - startMs
        var applied = 0
        for (of in seriesDir.listFiles { f -> f.name.endsWith(".fp") && f != myFp }.orEmpty()) {
            val other = EpisodePrints.load(of)?.intro ?: continue
            val otherKey = of.name.removeSuffix(".fp")
            val oe = synchronized(lock) { entries.values.firstOrNull { FileNames.sanitize(it.key) == otherKey } } ?: continue
            if (oe.info.hasIntro && oe.info.source != "Elle (dizi)") continue // otomatik bulunanı bozma
            val s = IntroDetector.match(ref, other, minMs = (len * 0.6).toLong().coerceIn(5_000, 60_000), maxMs = len + 10_000) ?: continue
            val bStart = (s.bStartMs - (s.aStartMs - ref.startMs)).coerceAtLeast(0)
            val updated = oe.copy(info = oe.info.copy(introStartMs = bStart, introEndMs = bStart + len, source = "Elle (dizi)"))
            save(updated)
            runCatching { writeChapters(Uri.parse(updated.uri), updated.info) }
            applied++
        }
        return applied
    }

    private fun slice(p: io.github.nursallahh.videofetcher.core.util.AudioFingerprint.Print, fromMs: Long, toMs: Long): io.github.nursallahh.videofetcher.core.util.AudioFingerprint.Print? {
        val hop = io.github.nursallahh.videofetcher.core.util.AudioFingerprint.HOP_MS
        val i = ((fromMs - p.startMs) / hop).toInt(); val j = ((toMs - p.startMs) / hop).toInt()
        if (i < 0 || j > p.size || j - i < 50) return null
        return io.github.nursallahh.videofetcher.core.util.AudioFingerprint.Print(p.startMs + i * hop, p.hashes.copyOfRange(i, j), p.silent.copyOfRange(i, j))
    }

    /** Aynı dizinin taranmış bölüm sayısı (ses parmak izi için en az 2 gerekir). */
    fun episodesScanned(displayName: String): Int {
        val series = MediaNamer.fold(MediaNamer.parse(ext.replace(displayName, "")).title)
        return File(fpDir, FileNames.sanitize(series).ifBlank { "dizi" }).listFiles { f -> f.name.endsWith(".fp") }?.size ?: 0
    }

    /** Kullanıcı süreyi elle düzeltirse (ör. "giriş burada bitiyor"). */
    fun put(uri: Uri, name: String, info: SkipInfo) {
        val n = MediaNamer.parse(ext.replace(name, ""))
        save(Entry(keyOf(name), uri.toString(), MediaNamer.fold(n.title), n.season, n.episode, info))
    }

    /**
     * İndirme bitince (arka planda) çağrılır. Uzun sürebilir (ses çözme ≈ 5–15 sn); iş parçacığını bloklar.
     * @return bu bölüm için bulunan noktalar (yoksa null).
     */
    fun analyze(uri: Uri, displayName: String): SkipInfo? {
        val name = MediaNamer.parse(ext.replace(displayName, ""))
        if (!name.isSeries) return null
        val ep = name.episode ?: return null
        val key = keyOf(displayName)
        val series = MediaNamer.fold(name.title)
        val dur = fingerprinter.durationMs(uri).takeIf { it > 60_000 } ?: return null
        synchronized(lock) { entries[key] }?.takeIf { it.info.hasIntro }?.let { return it.info }

        // 1) Topluluk veritabanı
        val online = runCatching { SkipSources(http).find(name.title, name.season, ep, dur) }.getOrNull()
        // 2) Ses parmak izi (çevrimiçi sonuç olsa da saklanır: sonraki bölümlerle karşılaştırma için)
        val (iFrom, iTo) = IntroDetector.introWindow(dur)
        val (cFrom, cTo) = IntroDetector.creditsWindow(dur)
        val prints = EpisodePrints(dur, runCatching { fingerprinter.print(uri, iFrom, iTo) }.getOrNull(), runCatching { fingerprinter.print(uri, cFrom, cTo) }.getOrNull())
        val seriesDir = File(fpDir, FileNames.sanitize(series).ifBlank { "dizi" })
        val myFp = File(seriesDir, FileNames.sanitize(key) + ".fp")
        if (prints.intro != null || prints.credits != null) runCatching { prints.save(myFp) }

        var info = online ?: SkipInfo(source = "Ses parmak izi")
        if (online == null || !online.hasIntro || !online.hasCredits) {
            // Aynı sezonun bölümleri önce, en çok 4 bölüm
            val others = (seriesDir.listFiles { f -> f.name.endsWith(".fp") && f != myFp }?.toList() ?: emptyList())
                .sortedByDescending { it.lastModified() }.take(4)
            for (of in others) {
                val other = EpisodePrints.load(of) ?: continue
                val otherKey = of.name.removeSuffix(".fp")
                var otherInfo = synchronized(lock) { entries.values.firstOrNull { FileNames.sanitize(it.key) == otherKey } }
                if (!info.hasIntro && prints.intro != null && other.intro != null) {
                    IntroDetector.match(prints.intro!!, other.intro!!)?.let { s ->
                        info = info.copy(introStartMs = s.aStartMs.snapStart(), introEndMs = s.aEndMs)
                        otherInfo?.takeIf { !it.info.hasIntro }?.let { o -> otherInfo = o.copy(info = o.info.copy(introStartMs = s.bStartMs.snapStart(), introEndMs = s.bEndMs, source = o.info.source.ifBlank { "Ses parmak izi" })) }
                    }
                }
                if (!info.hasCredits && prints.credits != null && other.credits != null) {
                    IntroDetector.match(prints.credits!!, other.credits!!, minMs = 20_000, maxMs = 240_000)?.let { s ->
                        // Kapanış müziği bölümün sonuna kadar sürüyorsa jenerik; ortasında bitiyorsa sonrasında sahne var.
                        info = info.copy(creditsStartMs = s.aStartMs, creditsEndMs = s.aEndMs.takeIf { dur - it > 15_000 })
                        otherInfo?.takeIf { !it.info.hasCredits }?.let { o -> otherInfo = o.copy(info = o.info.copy(creditsStartMs = s.bStartMs)) }
                    }
                }
                otherInfo?.let { o -> save(o); runCatching { writeChapters(Uri.parse(o.uri), o.info) } }
                if (info.hasIntro && info.hasCredits) break
            }
        }
        if (!info.hasIntro && !info.hasCredits) {
            // Henüz eşleşme yok: kaydı yine de tut (sonraki bölüm geldiğinde bu bölüm de güncellenir).
            save(Entry(key, uri.toString(), series, name.season, ep, info))
            return null
        }
        save(Entry(key, uri.toString(), series, name.season, ep, info))
        runCatching { writeChapters(uri, info) }.onFailure { Log.w(TAG, "Bölüm işaretleri yazılamadı: ${it.javaClass.simpleName}") }
        return info
    }

    /** Giriş bölümün ilk 3 saniyesinde başlıyorsa 0'dan başlat (başlangıçtaki ufak sessizlik). */
    private fun Long.snapStart() = if (this < 3_000) 0L else this

    /** MP4'e bölüm işaretleri (dosya kopyalanmadan; MediaStore dosyasına doğrudan). */
    private fun writeChapters(uri: Uri, info: SkipInfo) {
        val dur = fingerprinter.durationMs(uri).takeIf { it > 0 } ?: return
        val ch = info.chapters(dur)
        if (ch.size < 2) return
        context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
            val proc = File("/proc/self/fd/${pfd.fd}")
            val ok = runCatching { RandomAccessFile(proc, "rw").close(); true }.getOrDefault(false)
            if (ok) { Mp4SubtitleEmbedder.addChaptersInPlace(proc, ch, dur); return }
        }
        // /proc yolu açılamazsa: önbelleğe kopyala, işle, geri yaz
        val tmp = File(context.cacheDir, "chap_${System.currentTimeMillis()}.mp4")
        try {
            context.contentResolver.openInputStream(uri)?.use { i -> tmp.outputStream().use { i.copyTo(it, 1 shl 20) } }
            if (Mp4SubtitleEmbedder.addChaptersInPlace(tmp, ch, dur))
                context.contentResolver.openOutputStream(uri, "wt")?.use { o -> tmp.inputStream().use { it.copyTo(o, 1 shl 20) } }
        } finally { tmp.delete() }
    }

    private fun save(e: Entry) = synchronized(lock) {
        entries[e.key] = e
        runCatching {
            file.writeText(Json.encode(entries.values.map { mapOf("k" to it.key, "u" to it.uri, "s" to it.series, "se" to it.season, "ep" to it.episode, "i" to it.info.encode()) }))
        }
    }

    private fun load(): MutableMap<String, Entry> = runCatching {
        (Json.decode(file.readText()) as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }.mapNotNull { m ->
            val k = m["k"] as? String ?: return@mapNotNull null
            Entry(k, m["u"] as? String ?: "", m["s"] as? String ?: "", (m["se"] as? Number)?.toInt(), (m["ep"] as? Number)?.toInt(),
                (m["i"] as? Map<*, *>)?.let { SkipInfo.decode(it) } ?: SkipInfo())
        }.associateBy { it.key }.toMutableMap()
    }.getOrDefault(mutableMapOf())
}
