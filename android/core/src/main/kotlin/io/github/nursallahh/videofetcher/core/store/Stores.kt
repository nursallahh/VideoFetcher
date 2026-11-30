package io.github.nursallahh.videofetcher.core.store

import io.github.nursallahh.videofetcher.core.util.Labels

import io.github.nursallahh.videofetcher.core.model.DownloadOptions
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.model.TimeRange
import io.github.nursallahh.videofetcher.core.model.VideoEffect
import io.github.nursallahh.videofetcher.core.util.Ids
import io.github.nursallahh.videofetcher.core.util.Json
import io.github.nursallahh.videofetcher.core.util.QualityPreset
import io.github.nursallahh.videofetcher.core.util.Relevance

/** Bir indirme işinin kalıcı kaydı (F5). UI de doğrudan bunu gösterir. */
data class JobRecord(
    val id: String,
    val candidate: MediaCandidate,
    val options: DownloadOptions,
    val title: String,
    val qualityLabel: String,
    val state: JobState,
    val fraction: Double? = null,
    val downloadedBytes: Long = 0,
    val totalBytes: Long? = null,
    val message: String = "",
    val error: String? = null,
    val errorKind: ErrorKind? = null,
    val warnings: List<String> = emptyList(),
    val savedUri: String? = null,
    val savedLocation: String? = null,
    val mimeType: String? = null,
    /** Kullanıcı duraklattı mı (true) yoksa sistem mi bekletiyor (Wi-Fi bekleniyor) (false). */
    val userPaused: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    /** Zamanlanmış indirme: bu andan önce başlamaz. */
    val notBeforeMs: Long? = null,
    /** Videonun bulunduğu sayfa (sonraki bölümü bulmak için). */
    val pageUrl: String? = null,
) {
    val isActive get() = state in ACTIVE
    val isWaiting get() = state == JobState.Queued || (state == JobState.Paused && !userPaused)

    companion object {
        val ACTIVE = setOf(JobState.Queued, JobState.Preparing, JobState.Downloading, JobState.Merging, JobState.Saving)
        val RUNNING = setOf(JobState.Preparing, JobState.Downloading, JobState.Merging, JobState.Saving)
    }
}

sealed interface EnqueueResult {
    data class Added(val id: String) : EnqueueResult
    data object Duplicate : EnqueueResult
}

/**
 * F5: sıralı, kalıcı indirme kuyruğu. Platformdan bağımsız ve iş parçacığı güvenli; Android'deki
 * `DownloadCoordinator` yalnızca yürütmeyi ve dosya kalıcılığını üstlenir.
 */
class DownloadQueue(initial: List<JobRecord> = emptyList()) {
    private val lock = Any()
    private val jobs = initial.toMutableList()

    fun snapshot(): List<JobRecord> = synchronized(lock) { jobs.toList() }

    fun add(c: MediaCandidate, options: DownloadOptions = DownloadOptions(), notBeforeMs: Long? = null, pageUrl: String? = null): EnqueueResult = synchronized(lock) {
        // Art arda basma: aynı akış zaten sırada, iniyor ya da duraklatılmışsa yeniden eklenmez.
        if (jobs.any { (it.isActive || it.state == JobState.Paused) && it.candidate.url == c.url && it.candidate.audioOnly == c.audioOnly && it.options.trim == options.trim }) {
            return EnqueueResult.Duplicate
        }
        val id = Ids.short()
        val label = Labels.quality(c) + " · " + Labels.format(c)
        jobs += JobRecord(id, c, options, c.title, label, JobState.Queued, message = if (notBeforeMs != null) "Zamanlandı" else "Sırada",
            notBeforeMs = notBeforeMs, pageUrl = pageUrl)
        EnqueueResult.Added(id)
    }

    fun get(id: String): JobRecord? = synchronized(lock) { jobs.firstOrNull { it.id == id } }

    fun update(id: String, f: (JobRecord) -> JobRecord): JobRecord? = synchronized(lock) {
        val i = jobs.indexOfFirst { it.id == id }
        if (i < 0) null else f(jobs[i]).also { jobs[i] = it }
    }

    /**
     * Sıradaki iş: listedeki sıraya göre zamanı gelmiş ilk `Queued`. Aynı anda en çok [maxConcurrent] iş çalışır.
     * [wifiOnly] açıkken mobil veride işler "Wi-Fi bekleniyor" durumunda bekletilir.
     */
    fun next(onUnmeteredNetwork: Boolean, wifiOnly: Boolean, maxConcurrent: Int = 1, nowMs: Long = System.currentTimeMillis()): JobRecord? = synchronized(lock) {
        if (jobs.count { it.state in JobRecord.RUNNING } >= maxConcurrent.coerceAtLeast(1)) return null
        if (wifiOnly && !onUnmeteredNetwork) {
            for (i in jobs.indices) if (jobs[i].state == JobState.Queued) jobs[i] = jobs[i].copy(state = JobState.Paused, userPaused = false, message = "Wi-Fi bekleniyor")
            return null
        }
        for (i in jobs.indices) if (jobs[i].state == JobState.Paused && !jobs[i].userPaused) jobs[i] = jobs[i].copy(state = JobState.Queued, message = "Sırada")
        jobs.firstOrNull { it.state == JobState.Queued && (it.notBeforeMs ?: 0L) <= nowMs }
    }

    /** Zamanı henüz gelmemiş en erken iş (zamanlayıcı bu ana kurulur). */
    fun nextScheduledAt(nowMs: Long = System.currentTimeMillis()): Long? = synchronized(lock) {
        jobs.filter { it.state == JobState.Queued }.mapNotNull { it.notBeforeMs }.filter { it > nowMs }.minOrNull()
    }

    fun pause(id: String) = update(id) { if (it.state == JobState.Queued || it.state in JobRecord.RUNNING || it.state == JobState.Paused) it.copy(state = JobState.Paused, userPaused = true, message = "Duraklatıldı") else it }
    fun resume(id: String) = update(id) { if (it.state == JobState.Paused || it.state == JobState.Failed) it.copy(state = JobState.Queued, userPaused = false, error = null, errorKind = null, message = "Sırada") else it }
    fun cancel(id: String) = update(id) { if (it.isActive || it.state == JobState.Paused) it.copy(state = JobState.Cancelled, fraction = null, message = "İptal edildi") else it }
    fun remove(id: String): Boolean = synchronized(lock) { jobs.removeAll { it.id == id && !(it.state in JobRecord.RUNNING) } }
    fun clearFinished() = synchronized(lock) { jobs.removeAll { it.state in setOf(JobState.Done, JobState.Cancelled) } }

    /** Sırada yukarı (-1) / aşağı (+1) taşı. */
    fun move(id: String, delta: Int): Boolean = synchronized(lock) {
        val i = jobs.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j !in jobs.indices) return false
        val tmp = jobs[i]; jobs[i] = jobs[j]; jobs[j] = tmp
        true
    }

    /** Uygulama yeniden açıldığında: yarıda kalan işler kaldığı yerden devam etmek üzere sıraya döner. */
    fun restoreAfterRestart() = synchronized(lock) {
        for (i in jobs.indices) if (jobs[i].state in JobRecord.RUNNING) {
            jobs[i] = jobs[i].copy(state = JobState.Queued, message = "Kaldığı yerden devam edecek")
        }
    }

    /** F3: ağ geri geldiğinde ağ/zaman aşımı hatasıyla düşen işler yeniden sıraya alınır. */
    fun requeueNetworkFailures(): Int = synchronized(lock) {
        var n = 0
        for (i in jobs.indices) {
            val j = jobs[i]
            if (j.state == JobState.Failed && j.errorKind in setOf(ErrorKind.Network, ErrorKind.Timeout)) {
                jobs[i] = j.copy(state = JobState.Queued, error = null, errorKind = null, message = "Ağ geri geldi, yeniden deneniyor"); n++
            }
        }
        n
    }

    fun encode(): String = synchronized(lock) { Json.encode(mapOf("v" to 1, "jobs" to jobs.map(Codec::job))) }

    companion object {
        fun decode(s: String): DownloadQueue {
            val m = Json.decode(s) as? Map<*, *> ?: return DownloadQueue()
            val list = (m["jobs"] as? List<*>).orEmpty().mapNotNull { runCatching { Codec.job(it as Map<*, *>) }.getOrNull() }
            return DownloadQueue(list)
        }
    }
}

/** Uygulama ayarları (B2/B3). */
data class AppSettings(
    val preset: QualityPreset = QualityPreset.Ask,
    val mobilePreset: QualityPreset = QualityPreset.P720,
    val wifiOnly: Boolean = false,
    val fileNameTemplate: String = io.github.nursallahh.videofetcher.core.util.FileNameTemplate.DEFAULT,
    /** F8: SAF ağaç URI'si; null ise Filmler/VideoFetcher. */
    val saveTreeUri: String? = null,
    val saveTreeLabel: String? = null,
    val adBlock: Boolean = true,
    val autoRetryOnNetwork: Boolean = true,
    val saveSubtitles: Boolean = true,
    val preferredSubtitleLanguage: String = "tr",
    /** Aynı anda en çok kaç indirme (1–3). */
    val maxConcurrent: Int = 2,
    /** Toplam hız sınırı (KB/s); 0 = sınırsız. */
    val speedLimitKBps: Int = 0,
    /** Bir bölüm bitince sonraki bölüm: sor / otomatik indir / kapalı. */
    val nextEpisode: NextEpisodeMode = NextEpisodeMode.Ask,
    /** Sayfada / dosyada altyazı yoksa internetten (OpenSubtitles, Podnapisi) otomatik bul. */
    val onlineSubtitles: Boolean = true,
    /** Dizi/film adını internetten (TVmaze, IMDb) doğrula; bölüm adını ekle. */
    val onlineNames: Boolean = true,
    /** Dizileri "Dizi Adı/Sezon 01" klasörlerine ayır. */
    val seriesFolders: Boolean = true,
    /** Uygulamaya dönünce panodaki bağlantıda video var mı bakılır; varsa "İndir" önerilir. */
    val clipboardWatch: Boolean = true,
    /** İsteğe bağlı kendi API anahtarları (SubDL, Wyzie Subs): internetteki altyazı aramasını genişletir. */
    val subdlKey: String = "",
    val wyzieKey: String = "",
    /** Giriş başlayınca sormadan atla (kapalıysa "Giriş atlansın mı?" sorulur). */
    val autoSkipIntro: Boolean = false,
    /** Telefon sesi yüksekken oynatma başlarsa sesi biraz kıs; uygulama oynatıcısında ani yüksek seslere sınırlayıcı. */
    val volumeGuard: Boolean = true,
    /** Sitelerdeki oynatıcıların ses düzeyini hatırla. */
    val rememberSiteVolume: Boolean = true,
) {
    fun encode(): String = Json.encode(mapOf(
        "preset" to preset.name, "mobilePreset" to mobilePreset.name, "wifiOnly" to wifiOnly, "fileNameTemplate" to fileNameTemplate,
        "saveTreeUri" to saveTreeUri, "saveTreeLabel" to saveTreeLabel, "adBlock" to adBlock, "autoRetryOnNetwork" to autoRetryOnNetwork,
        "saveSubtitles" to saveSubtitles, "preferredSubtitleLanguage" to preferredSubtitleLanguage,
        "maxConcurrent" to maxConcurrent, "speedLimitKBps" to speedLimitKBps, "nextEpisode" to nextEpisode.name, "onlineSubtitles" to onlineSubtitles,
        "onlineNames" to onlineNames, "seriesFolders" to seriesFolders, "clipboardWatch" to clipboardWatch,
        "subdlKey" to subdlKey, "wyzieKey" to wyzieKey, "autoSkipIntro" to autoSkipIntro, "volumeGuard" to volumeGuard, "rememberSiteVolume" to rememberSiteVolume,
    ))

    companion object {
        fun decode(s: String?): AppSettings {
            val m = s?.let { runCatching { Json.decode(it) as? Map<*, *> }.getOrNull() } ?: return AppSettings()
            val d = AppSettings()
            fun preset(k: String, def: QualityPreset) = (m[k] as? String)?.let { n -> QualityPreset.entries.firstOrNull { it.name == n } } ?: def
            return AppSettings(
                preset("preset", d.preset), preset("mobilePreset", d.mobilePreset), m["wifiOnly"] as? Boolean ?: d.wifiOnly,
                (m["fileNameTemplate"] as? String)?.ifBlank { null }?.takeIf { it != io.github.nursallahh.videofetcher.core.util.FileNameTemplate.LEGACY_DEFAULT } ?: d.fileNameTemplate, m["saveTreeUri"] as? String, m["saveTreeLabel"] as? String,
                m["adBlock"] as? Boolean ?: d.adBlock, m["autoRetryOnNetwork"] as? Boolean ?: d.autoRetryOnNetwork,
                m["saveSubtitles"] as? Boolean ?: d.saveSubtitles, (m["preferredSubtitleLanguage"] as? String) ?: d.preferredSubtitleLanguage,
                ((m["maxConcurrent"] as? Number)?.toInt() ?: d.maxConcurrent).coerceIn(1, 3),
                ((m["speedLimitKBps"] as? Number)?.toInt() ?: d.speedLimitKBps).coerceAtLeast(0),
                (m["nextEpisode"] as? String)?.let { n -> NextEpisodeMode.entries.firstOrNull { it.name == n } } ?: d.nextEpisode,
                m["onlineSubtitles"] as? Boolean ?: d.onlineSubtitles,
                m["onlineNames"] as? Boolean ?: d.onlineNames, m["seriesFolders"] as? Boolean ?: d.seriesFolders,
                m["clipboardWatch"] as? Boolean ?: d.clipboardWatch,
                (m["subdlKey"] as? String).orEmpty(), (m["wyzieKey"] as? String).orEmpty(),
                m["autoSkipIntro"] as? Boolean ?: d.autoSkipIntro,
                m["volumeGuard"] as? Boolean ?: d.volumeGuard, m["rememberSiteVolume"] as? Boolean ?: d.rememberSiteVolume,
            )
        }
    }
}

enum class NextEpisodeMode(val label: String) { Ask("Sor"), Auto("Otomatik indir"), Off("Kapalı") }

/** F10: sekmeler, yer imleri ve geçmiş. */
data class BrowserTab(val id: String, val url: String, val title: String = "")
data class PageRef(val url: String, val title: String, val timeMs: Long = System.currentTimeMillis())

class BrowserStore(
    tabs: List<BrowserTab> = emptyList(),
    activeId: String? = null,
    bookmarks: List<PageRef> = emptyList(),
    history: List<PageRef> = emptyList(),
) {
    private val lock = Any()
    private val tabs = tabs.toMutableList()
    var activeId: String? = activeId ?: tabs.firstOrNull()?.id; private set
    private val bookmarks = bookmarks.toMutableList()
    private val history = history.toMutableList()

    fun tabs(): List<BrowserTab> = synchronized(lock) { tabs.toList() }
    fun bookmarks(): List<PageRef> = synchronized(lock) { bookmarks.toList() }
    fun history(): List<PageRef> = synchronized(lock) { history.toList() }
    fun active(): BrowserTab? = synchronized(lock) { tabs.firstOrNull { it.id == activeId } }

    fun openTab(url: String): BrowserTab = synchronized(lock) {
        if (tabs.size >= MAX_TABS) tabs.removeAt(0)
        BrowserTab(Ids.short(), url).also { tabs += it; activeId = it.id }
    }

    fun select(id: String) = synchronized(lock) { if (tabs.any { it.id == id }) activeId = id }

    fun closeTab(id: String) = synchronized(lock) {
        val i = tabs.indexOfFirst { it.id == id }
        if (i < 0) return@synchronized
        tabs.removeAt(i)
        if (activeId == id) activeId = tabs.getOrNull(maxOf(0, i - 1))?.id
    }

    fun updateTab(id: String, url: String, title: String?) = synchronized(lock) {
        val i = tabs.indexOfFirst { it.id == id }
        if (i >= 0) tabs[i] = tabs[i].copy(url = url, title = title ?: tabs[i].title)
    }

    /** Ardışık aynı adresi tekrar eklemez; en çok [MAX_HISTORY] kayıt (yeniden eskiye). */
    fun recordVisit(url: String, title: String) = synchronized(lock) {
        if (!url.startsWith("http")) return@synchronized
        if (history.firstOrNull()?.url == url) { history[0] = history[0].copy(title = title.ifBlank { history[0].title }, timeMs = System.currentTimeMillis()); return@synchronized }
        history.add(0, PageRef(url, title))
        while (history.size > MAX_HISTORY) history.removeAt(history.lastIndex)
    }

    fun clearHistory() = synchronized(lock) { history.clear() }

    /** true: eklendi, false: kaldırıldı. */
    fun toggleBookmark(url: String, title: String): Boolean = synchronized(lock) {
        val i = bookmarks.indexOfFirst { it.url == url }
        if (i >= 0) { bookmarks.removeAt(i); false } else { bookmarks.add(0, PageRef(url, title)); true }
    }

    fun isBookmarked(url: String) = synchronized(lock) { bookmarks.any { it.url == url } }

    fun encode(): String = synchronized(lock) {
        Json.encode(mapOf(
            "tabs" to tabs.map { mapOf("id" to it.id, "url" to it.url, "title" to it.title) }, "active" to activeId,
            "bookmarks" to bookmarks.map(Codec::page), "history" to history.map(Codec::page),
        ))
    }

    companion object {
        const val MAX_TABS = 8
        const val MAX_HISTORY = 300
        fun decode(s: String?): BrowserStore {
            val m = s?.let { runCatching { Json.decode(it) as? Map<*, *> }.getOrNull() } ?: return BrowserStore()
            val tabs = (m["tabs"] as? List<*>).orEmpty().mapNotNull { t -> (t as? Map<*, *>)?.let { BrowserTab(it["id"] as? String ?: Ids.short(), it["url"] as? String ?: return@mapNotNull null, it["title"] as? String ?: "") } }
            fun pages(k: String) = (m[k] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.let(Codec::page) }
            return BrowserStore(tabs, m["active"] as? String, pages("bookmarks"), pages("history"))
        }
    }
}

/** JSON eşlemeleri. Başlık değerleri (Cookie, Authorization) kalıcı sıraya YAZILMAZ: süresi dolmuş kimlik bilgisi saklamamak için. */
internal object Codec {
    private val SECRET_HEADERS = setOf("cookie", "authorization")

    fun page(p: PageRef) = mapOf("url" to p.url, "title" to p.title, "t" to p.timeMs)
    fun page(m: Map<*, *>): PageRef? = (m["url"] as? String)?.let { PageRef(it, m["title"] as? String ?: "", (m["t"] as? Number)?.toLong() ?: 0L) }

    fun candidate(c: MediaCandidate): Map<String, Any?> = mapOf(
        "id" to c.id, "url" to c.url, "title" to c.title, "protocol" to c.protocol.name, "vc" to c.videoCodec, "ac" to c.audioCodec,
        "res" to c.resolution, "bw" to c.bandwidthBps, "headers" to c.headers.filterKeys { it.lowercase() !in SECRET_HEADERS },
        "dur" to c.durationSeconds, "score" to c.relevanceScore, "sepAudio" to c.separateAudioUrl, "manifest" to c.prefetchedManifest?.takeIf { it.length < 512 * 1024 },
        "master" to c.masterUrl, "size" to c.sizeBytes, "unsupported" to c.unsupportedReason, "audioOnly" to c.audioOnly,
        "subs" to c.subtitles.map(::sub), "dashV" to c.dashVideoRepId, "dashA" to c.dashAudioRepId,
    )

    fun candidate(m: Map<*, *>): MediaCandidate = MediaCandidate(
        id = m["id"] as String, url = m["url"] as String, title = m["title"] as? String ?: "Video",
        protocol = StreamProtocol.valueOf(m["protocol"] as String), videoCodec = m["vc"] as? String ?: "", audioCodec = m["ac"] as? String ?: "",
        resolution = m["res"] as? String ?: "", bandwidthBps = (m["bw"] as? Number)?.toLong(),
        headers = (m["headers"] as? Map<*, *>).orEmpty().entries.associate { it.key.toString() to it.value.toString() },
        durationSeconds = (m["dur"] as? Number)?.toDouble() ?: 0.0, relevanceScore = (m["score"] as? Number)?.toInt() ?: 50,
        separateAudioUrl = m["sepAudio"] as? String, prefetchedManifest = m["manifest"] as? String, masterUrl = m["master"] as? String,
        sizeBytes = (m["size"] as? Number)?.toLong(), unsupportedReason = m["unsupported"] as? String, audioOnly = m["audioOnly"] as? Boolean ?: false,
        subtitles = (m["subs"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.let(::sub) },
        dashVideoRepId = m["dashV"] as? String, dashAudioRepId = m["dashA"] as? String,
    )

    fun sub(t: SubtitleTrack) = mapOf("lang" to t.language, "name" to t.name, "url" to t.url, "format" to t.format)
    fun sub(m: Map<*, *>): SubtitleTrack? = (m["url"] as? String)?.let { SubtitleTrack(m["lang"] as? String ?: "", m["name"] as? String ?: "", it, m["format"] as? String ?: "vtt") }

    fun options(o: DownloadOptions) = mapOf(
        "trimS" to o.trim?.startSeconds, "trimE" to o.trim?.endSeconds, "effect" to o.effect.name,
        "sub" to o.subtitle?.let(::sub), "resumable" to o.resumable, "burn" to o.burnSubtitles, "onlineLang" to o.onlineSubtitleLang, "subLang" to o.subtitleLang, "embedSub" to o.embedSubtitles,
    )

    fun options(m: Map<*, *>?): DownloadOptions {
        if (m == null) return DownloadOptions()
        val ts = (m["trimS"] as? Number)?.toDouble()
        return DownloadOptions(
            trim = ts?.let { TimeRange(it, (m["trimE"] as? Number)?.toDouble()) },
            effect = (m["effect"] as? String)?.let { n -> VideoEffect.entries.firstOrNull { it.name == n } } ?: VideoEffect.None,
            subtitle = (m["sub"] as? Map<*, *>)?.let(::sub), resumable = m["resumable"] as? Boolean ?: true,
            burnSubtitles = m["burn"] as? Boolean ?: false, onlineSubtitleLang = m["onlineLang"] as? String,
            subtitleLang = m["subLang"] as? String, embedSubtitles = m["embedSub"] as? Boolean ?: true,
        )
    }

    fun job(j: JobRecord): Map<String, Any?> = mapOf(
        "id" to j.id, "c" to candidate(j.candidate), "o" to options(j.options), "title" to j.title, "q" to j.qualityLabel,
        "state" to j.state.name, "f" to j.fraction, "dl" to j.downloadedBytes, "tot" to j.totalBytes, "msg" to j.message,
        "err" to j.error, "errKind" to j.errorKind?.name, "warn" to j.warnings, "uri" to j.savedUri, "loc" to j.savedLocation,
        "mime" to j.mimeType, "paused" to j.userPaused, "t" to j.createdAtMs, "nb" to j.notBeforeMs, "page" to j.pageUrl,
    )

    fun job(m: Map<*, *>): JobRecord = JobRecord(
        id = m["id"] as String, candidate = candidate(m["c"] as Map<*, *>), options = options(m["o"] as? Map<*, *>),
        title = m["title"] as? String ?: "Video", qualityLabel = m["q"] as? String ?: "", state = JobState.valueOf(m["state"] as String),
        fraction = (m["f"] as? Number)?.toDouble(), downloadedBytes = (m["dl"] as? Number)?.toLong() ?: 0, totalBytes = (m["tot"] as? Number)?.toLong(),
        message = m["msg"] as? String ?: "", error = m["err"] as? String, errorKind = (m["errKind"] as? String)?.let { ErrorKind.valueOf(it) },
        warnings = (m["warn"] as? List<*>).orEmpty().map { it.toString() }, savedUri = m["uri"] as? String, savedLocation = m["loc"] as? String,
        mimeType = m["mime"] as? String, userPaused = m["paused"] as? Boolean ?: false, createdAtMs = (m["t"] as? Number)?.toLong() ?: 0L,
        notBeforeMs = (m["nb"] as? Number)?.toLong(), pageUrl = m["page"] as? String,
    )
}
