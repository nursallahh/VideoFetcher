package io.github.nursallahh.videofetcher.ui

import kotlinx.coroutines.sync.withLock

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.nursallahh.videofetcher.VideoFetcherApp
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.DownloadOptions
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.model.TimeRange
import io.github.nursallahh.videofetcher.core.model.VideoEffect
import io.github.nursallahh.videofetcher.core.pipeline.CandidateBook
import io.github.nursallahh.videofetcher.core.pipeline.ResolveResult
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.store.EnqueueResult
import io.github.nursallahh.videofetcher.core.store.JobRecord
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.util.Clock
import io.github.nursallahh.videofetcher.core.util.LinkExtractor
import io.github.nursallahh.videofetcher.core.util.MediaClassifier
import io.github.nursallahh.videofetcher.core.util.QualityPreset
import io.github.nursallahh.videofetcher.library.LibraryItem
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.data.VaultItem
import io.github.nursallahh.videofetcher.core.util.Episodes
import io.github.nursallahh.videofetcher.core.store.NextEpisodeMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.net.URLEncoder

/** UI A "Kızıl Sahne": sol menü + tam ekran tarayıcı; indirme seçenekleri ve ayarlar tam ekran katman. */
/** UI A: sol menüdeki bölümler. Tarayıcı (Find) hep bileşimde kalır, diğerleri onun üstüne açılır. */
enum class Tab { Find, Queue, Files, Vault, Bookmarks, History }
enum class Overlay { None, Options, Settings }

/** B2 ekranının taslak seçimleri. */
data class OptionsDraft(
    val qualityId: String? = null,
    val trimStart: String = "",
    val trimEnd: String = "",
    val effect: VideoEffect = VideoEffect.None,
    val subtitleUrl: String? = null,
    /** İstenen altyazı dili: "tr", "en" ya da null (altyazısız). Kaynak (site / video / internet) indirirken bulunur. */
    val subtitleLang: String? = null,
    /** Altyazıyı görüntüye yaz (yeniden kodlar). Kapalıysa MP4'ün içine açılıp kapatılabilir iz olarak eklenir. */
    val burnSubtitles: Boolean = false,
    val error: String? = null,
)

data class ShrinkState(val name: String, val progress: Double)

/** Panoda yakalanan bağlantı: [candidate] null ise hâlâ inceleniyor. */
data class ClipFind(val url: String, val candidate: MediaCandidate? = null, val title: String? = null, val label: String? = null)

/** "Sonraki bölüm indirilsin mi?" uygulama içi bildirimi. */
data class NextPrompt(val finishedTitle: String, val episode: Episodes.Episode)

/** Toplu bölüm indirme durumu. */
data class BatchState(
    val total: Int,
    val done: Int,
    val current: Episodes.Episode?,
    val failed: List<String> = emptyList(),
)

data class UiState(
    val tab: Tab = Tab.Find,
    val overlay: Overlay = Overlay.None,
    val address: String = "",
    val browserUrl: String? = null,
    val pageTitle: String? = null,
    val analyzing: Boolean = false,
    val extracting: Boolean = false,
    val error: String? = null,
    val protectedSystem: String? = null,
    val primary: List<MediaCandidate> = emptyList(),
    val other: List<MediaCandidate> = emptyList(),
    val selectedIds: Set<String> = emptySet(),
    val subtitles: List<SubtitleTrack> = emptyList(),
    val warnings: List<String> = emptyList(),
    val draft: OptionsDraft = OptionsDraft(),
    val message: String? = null,
    val library: List<LibraryItem> = emptyList(),
    val libraryLoading: Boolean = false,
    /** Sayfadaki aynı dizinin bölümleri (2+ ise "Bölümler" gösterilir). */
    val episodes: List<Episodes.Episode> = emptyList(),
    val nextPrompt: NextPrompt? = null,
    val batch: BatchState? = null,
    val vaultUnlocked: Boolean = false,
    val vault: List<VaultItem> = emptyList(),
    val vaultBusy: Boolean = false,
    /** İnternetten bulunan altyazılar (OpenSubtitles / Podnapisi). */
    val onlineSubs: List<SubtitleTrack> = emptyList(),
    val onlineSearching: Boolean = false,
    /** "Yalnızca altyazı indir" sürüyor. */
    val subOnlyBusy: Boolean = false,
    /** Dosyalar: altyazı eklenen videonun adı (sürüyorsa). */
    val subAdding: String? = null,
    /** Dosyalar: giriş/jenerik taraması sürüyorsa "3/12". */
    val introScan: String? = null,
    /** Sitedeki altyazıların metinden bulunan dili: adres → "tr" / "en" / "und"; "thumb" = önizleme resim listesi (gizlenir). */
    val subProbe: Map<String, String> = emptyMap(),
    /** Panodaki bağlantıda bulunan video (null: yok). */
    val clip: ClipFind? = null,
    /** "En hızlı kaynak" ölçümü: aday → bayt/sn. */
    val sourceSpeeds: Map<String, Long> = emptyMap(),
    val racing: Boolean = false,
    /** Dosyalarım'dan başlatılan küçültme (ad, 0..1 ilerleme). */
    val shrinking: ShrinkState? = null,
) {
    val all: List<MediaCandidate> get() = primary + other
    val hasResults: Boolean get() = all.isNotEmpty()
    val draftCandidate: MediaCandidate? get() = all.firstOrNull { it.id == draft.qualityId }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = (app as VideoFetcherApp).graph
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()
    val jobs: StateFlow<List<JobRecord>> = graph.coordinator.jobs
    val settings: StateFlow<AppSettings> = graph.settings.settings
    val browserVersion: StateFlow<Int> = graph.browser.version
    val browserStore get() = graph.browser.store
    val externalExtractorName: String? = graph.extractor.takeIf { it.available }?.name

    private val book = CandidateBook()
    @Volatile private var generation = 0L
    private var analyzeJob: Job? = null

    /** İş başına anlık hız (bayt/sn), saniyede bir örneklenir. */
    private val _speeds = MutableStateFlow<Map<String, Long>>(emptyMap())
    val speeds: StateFlow<Map<String, Long>> = _speeds.asStateFlow()
    /** Son 12 saniyenin toplam hızı (yönetim panelindeki küçük grafik). */
    private val _speedHistory = MutableStateFlow<List<Long>>(emptyList())
    val speedHistory: StateFlow<List<Long>> = _speedHistory.asStateFlow()

    init {
        graph.coordinator.relinker = { job -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { relink(job) } }
        viewModelScope.launch {
            var last = emptyMap<String, Pair<Long, Long>>() // id -> (bayt, zaman)
            val smooth = HashMap<String, Double>()
            while (true) {
                val now = System.currentTimeMillis()
                val running = jobs.value.filter { it.state in JobRecord.RUNNING }
                val next = HashMap<String, Long>()
                running.forEach { j ->
                    val prev = last[j.id]
                    if (prev != null && now > prev.second && j.downloadedBytes >= prev.first) {
                        val inst = (j.downloadedBytes - prev.first) * 1000.0 / (now - prev.second)
                        val v = smooth[j.id]?.let { it * 0.6 + inst * 0.4 } ?: inst
                        smooth[j.id] = v; next[j.id] = v.toLong()
                    }
                }
                smooth.keys.retainAll(running.map { it.id }.toSet())
                last = running.associate { it.id to (it.downloadedBytes to now) }
                _speeds.value = next
                _speedHistory.value = (_speedHistory.value + next.values.sum()).takeLast(12)
                kotlinx.coroutines.delay(1000)
            }
        }
        viewModelScope.launch { graph.coordinator.finished.collect { onJobFinished(it) } }
        // F10: son açık sekmeyi geri yükle
        browserStore.active()?.let { t -> _ui.update { it.copy(browserUrl = t.url.ifBlank { null }, address = t.url) } }
    }

    fun consumeMessage() = _ui.update { it.copy(message = null) }
    fun showMessage(m: String) = _ui.update { it.copy(message = m) }
    fun selectTab(t: Tab) {
        _ui.update { it.copy(tab = t, overlay = Overlay.None) }
        if (t == Tab.Files) refreshLibrary()
        if (t == Tab.Vault && _ui.value.vaultUnlocked) refreshVault()
    }
    fun openSettings() = _ui.update { it.copy(overlay = Overlay.Settings) }
    fun closeOverlay() = _ui.update { it.copy(overlay = Overlay.None) }
    fun onAddressChange(v: String) = _ui.update { it.copy(address = v, error = null) }
    fun toggleSelected(id: String) = _ui.update { s -> s.copy(selectedIds = if (id in s.selectedIds) s.selectedIds - id else s.selectedIds + id) }

    private fun resetResults() {
        generation++
        book.clear()
        _ui.update { it.copy(primary = emptyList(), other = emptyList(), selectedIds = emptySet(), protectedSystem = null, warnings = emptyList(), error = null, subtitles = emptyList(), onlineSubs = emptyList(), subProbe = emptyMap()) }
    }

    /** F1: paylaş menüsünden gelen metin. */
    fun onSharedText(text: String?) {
        val url = LinkExtractor.firstUrl(text) ?: run { showMessage("Paylaşılan metinde bağlantı bulunamadı."); return }
        _ui.update { it.copy(tab = Tab.Find, overlay = Overlay.None, address = url) }
        scan()
    }

    /**
     * B1 "Tara": doğrudan medya bağlantısı ise sayfa açmadan analiz eder; web sayfasıysa tarayıcıda açar ve
     * oynatma sırasında yakalanan akışları listeler. Adres değilse arama yapılır (masaüstündeki davranış).
     */
    fun scan() {
        val input = _ui.value.address.trim()
        if (input.isEmpty()) { _ui.update { it.copy(error = "Önce bir adres ya da bağlantı girin.") }; return }
        val url = MediaClassifier.normalizeUserInput(input)
        if (url == null) { loadPage("https://www.google.com/search?q=" + URLEncoder.encode(input, "UTF-8")); return }
        analyzeJob?.cancel()
        resetResults()
        val gen = generation
        _ui.update { it.copy(analyzing = true) }
        analyzeJob = viewModelScope.launch {
            try {
                when (val r = graph.resolver.analyzeLink(url)) {
                    is ResolveResult.Streams -> if (gen == generation) { applyStreams(r.candidates, r.warnings); _ui.update { it.copy(browserUrl = null) } }
                    is ResolveResult.Protected -> _ui.update { it.copy(protectedSystem = r.system) }
                    is ResolveResult.WebPage -> loadPage(r.url)
                }
            } catch (e: DownloadException) {
                _ui.update { it.copy(error = e.message) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                _ui.update { it.copy(error = "Bağlantı incelenemedi (${e.javaClass.simpleName}).") }
            } finally {
                _ui.update { it.copy(analyzing = false) }
            }
        }
    }

    private fun loadPage(url: String) {
        graph.browser.edit { active()?.let { updateTab(it.id, url, null) } ?: openTab(url) }
        _ui.update { it.copy(browserUrl = url, address = url, analyzing = false) }
    }

    /** F11: yt-dlp ile sayfayı çözümle (yalnızca "full" sürüm). */
    fun extractWithYtDlp(url: String? = null, auto: Boolean = false) {
        val page = url ?: _ui.value.browserUrl ?: MediaClassifier.normalizeUserInput(_ui.value.address) ?: return
        if (externalExtractorName == null) { showMessage("Bu sürümde yt-dlp yok (VideoFetcher full sürümü gerekir)."); return }
        val gen = generation
        _ui.update { it.copy(extracting = true) }
        if (auto) showMessage("Video yt-dlp ile alınıyor…")
        viewModelScope.launch {
            try {
                val list = graph.extractor.extract(page)
                if (gen == generation) applyStreams(list, if (list.isEmpty()) listOf("yt-dlp bu sayfada indirilebilir biçim bulamadı.") else emptyList())
            } catch (e: DownloadException) { if (gen == generation) showMessage(e.message)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { if (!auto) showMessage("yt-dlp hatası (${e.javaClass.simpleName}).")
            } finally { _ui.update { it.copy(extracting = false) } }
        }
    }

    private fun applyStreams(list: List<MediaCandidate>, warnings: List<String> = emptyList()) {
        var changed = false
        list.forEach { changed = book.add(it) || changed }
        _ui.value.subtitles.forEach { changed = book.attachSubtitle(it) || changed }
        if (!changed && warnings.isEmpty()) return
        val s = settings.value
        val preset = if (graph.network.state.value.unmetered) s.preset else s.mobilePreset.takeIf { s.preset != QualityPreset.Ask } ?: s.preset
        _ui.update { st ->
            val (primary, other) = splitAds(book.primary.toList(), book.other.toList())
            val auto = QualityPreset.pick(primary, preset)?.id
            val keep = st.selectedIds.filter { id -> (primary + other).any { it.id == id } }.toSet()
            st.copy(primary = primary, other = other, warnings = (st.warnings + warnings).distinct(),
                pageTitle = st.pageTitle ?: primary.firstOrNull()?.title,
                selectedIds = if (keep.isEmpty() && auto != null) setOf(auto) else keep)
        }
    }

    /**
     * Reklam / önizleme videoları ana listeden "alakası düşük" kısmına taşınır: reklam ağından gelenler ve sayfada
     * uzun bir video (5 dk+) varken 2 dakikadan kısa olanlar. Ana liste boş kalacaksa dokunulmaz.
     */
    private fun splitAds(primary: List<MediaCandidate>, other: List<MediaCandidate>): Pair<List<MediaCandidate>, List<MediaCandidate>> {
        val longest = primary.maxOfOrNull { it.durationSeconds.takeIf { d -> d.isFinite() } ?: 0.0 } ?: 0.0
        fun adLike(c: MediaCandidate): Boolean {
            val host = runCatching { java.net.URI(c.url).host }.getOrNull()
            if (MediaClassifier.isBlockedAdHost(host)) return true
            val d = c.durationSeconds
            return longest > 300 && d.isFinite() && d > 0 && d < 120
        }
        val (keep, demote) = primary.partition { !adLike(it) }
        return if (keep.isEmpty()) primary to other else keep to (demote + other)
    }

    // ---- Tarayıcı olayları (WebView iş parçacıklarından gelebilir) ----

    fun onBrowserPageChanged(url: String) {
        resetResults()
        _ui.update { it.copy(episodes = pageLinks[url]?.let { l -> Episodes.fromLinks(url, l) }.orEmpty().takeIf { e -> e.size >= 2 }.orEmpty()) }
        graph.browser.edit { active()?.let { updateTab(it.id, url, null) } }
        _ui.update { it.copy(browserUrl = url, address = url, pageTitle = null) }
        // YouTube / Instagram / X / TikTok… video sayfasında yt-dlp kendiliğinden çalışır (bu siteler videoyu
        // tarayıcıda yakalanabilir bir adresle vermez ya da yüksek kaliteyi sessiz parçalara böler).
        if (isYtDlpVideoPage(url) && url != lastAutoExtract) { lastAutoExtract = url; extractWithYtDlp(url, auto = true) }
    }

    private var lastAutoExtract: String? = null
    private val ytDlpHosts = listOf("youtube.com", "youtu.be", "instagram.com", "twitter.com", "x.com", "tiktok.com", "facebook.com", "fb.watch",
        "vimeo.com", "dailymotion.com", "reddit.com", "twitch.tv", "threads.net", "pinterest.com", "bilibili.com", "soundcloud.com", "vk.com", "ok.ru")

    /** yt-dlp'nin bildiği bir sitenin video sayfası mı (ana sayfa / arama değil). */
    private fun isYtDlpVideoPage(url: String): Boolean {
        if (externalExtractorName == null) return false
        val u = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = u.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")?.removePrefix("mobile.") ?: return false
        if (ytDlpHosts.none { host == it || host.endsWith(".$it") }) return false
        val path = u.path.orEmpty()
        return when {
            host.endsWith("youtube.com") -> path.startsWith("/watch") || path.startsWith("/shorts/") || path.startsWith("/live/")
            host == "youtu.be" -> path.length > 1
            host.endsWith("instagram.com") -> Regex("^/(p|reel|reels|tv)/").containsMatchIn(path)
            host.endsWith("twitter.com") || host == "x.com" -> path.contains("/status/")
            host.endsWith("tiktok.com") -> path.contains("/video/") || host.startsWith("vm.") || host.startsWith("vt.")
            host.endsWith("facebook.com") -> path.contains("/videos/") || path.startsWith("/watch") || path.startsWith("/reel/") || path.contains("/share/")
            else -> path.length > 1
        }
    }

    fun onBrowserTitle(title: String) {
        val url = _ui.value.browserUrl ?: return
        graph.browser.edit { active()?.let { updateTab(it.id, url, title) }; recordVisit(url, title) }
        // En son gelen başlık geçerli (önceki: ilk gelen kilitleniyordu; sayfa değişince eski bölümün adı kalabiliyordu).
        _ui.update { it.copy(pageTitle = title) }
    }

    private var lastBlockMsg = 0L
    /** Engellenen yönlendirme: sık tekrarlanan reklamlarda ekranı doldurmamak için en çok 4 sn'de bir bildirilir. */
    fun onAdBlocked(host: String) {
        val now = System.currentTimeMillis()
        if (now - lastBlockMsg < 4_000) return
        lastBlockMsg = now
        showMessage("Reklam yönlendirmesi engellendi ($host)")
    }

    fun onBrowserDrm(system: String) = _ui.update { it.copy(protectedSystem = system) }

    fun onBrowserSubtitle(t: SubtitleTrack) {
        _ui.update { s -> if (s.subtitles.any { it.url == t.url }) s else s.copy(subtitles = s.subtitles + t) }
        if (book.attachSubtitle(t)) _ui.update { val (p, o) = splitAds(book.primary.toList(), book.other.toList()); it.copy(primary = p, other = o) }
    }

    fun onBrowserCandidate(raw: MediaCandidate) {
        val gen = generation
        viewModelScope.launch {
            try {
                when (val r = graph.resolver.resolve(raw)) {
                    is ResolveResult.Streams -> if (gen == generation) applyStreams(r.candidates, r.warnings)
                    is ResolveResult.Protected -> if (gen == generation) onBrowserDrm(r.system)
                    is ResolveResult.WebPage -> Unit
                }
            } catch (_: Exception) {
                if (gen == generation) applyStreams(listOf(raw.copy(relevanceScore = 30)))
            }
        }
    }

    // ---- F10: sekmeler, yer imleri, geçmiş ----

    /** Yeni sekme boş açılır: yer imleri ve son ziyaretler gösterilir. */
    fun newTab() { graph.browser.edit { openTab("") }; resetResults(); _ui.update { it.copy(browserUrl = null, address = "", pageTitle = null) } }
    fun switchTab(id: String) {
        val t = graph.browser.edit { select(id); active() } ?: return
        resetResults(); _ui.update { it.copy(browserUrl = t.url.ifBlank { null }, address = t.url) }
    }
    fun closeTab(id: String) {
        val t = graph.browser.edit { closeTab(id); active() }
        resetResults(); _ui.update { it.copy(browserUrl = t?.url?.ifBlank { null }, address = t?.url ?: "") }
    }
    fun toggleBookmark() {
        val url = _ui.value.browserUrl ?: return
        val added = graph.browser.edit { toggleBookmark(url, _ui.value.pageTitle ?: url) }
        showMessage(if (added) "Yer imlerine eklendi" else "Yer imi kaldırıldı")
    }
    fun openUrl(url: String) { _ui.update { it.copy(address = url, tab = Tab.Find) }; scan() }
    fun clearHistory() = graph.browser.edit { clearHistory() }

    // ---- B2 seçenekleri ----

    fun openOptions(candidateId: String? = null) {
        val s = _ui.value
        val id = candidateId ?: s.selectedIds.firstOrNull() ?: s.primary.firstOrNull { it.unsupportedReason == null }?.id
        val c = s.all.firstOrNull { it.id == id }
        val lang = defaultSubLang()
        // Sitede tercih edilen dilde altyazı varsa (masaüstündeki gibi) doğrudan o seçili gelir.
        val pick = siteSubtitles(c).firstOrNull { lang != null && it.language == lang.substringBefore(',') }
        _ui.update { it.copy(overlay = Overlay.Options, draft = OptionsDraft(qualityId = id, subtitleLang = lang, subtitleUrl = pick?.url)) }
        probeSiteSubtitles(c)
        guessSiteSubtitles(c)
    }

    /**
     * Oynatıcı altyazıyı yalnızca seçilince yüklüyorsa (ör. diziyou) ağda görünmez: akışın yanındaki yaygın
     * altyazı yolları denenir; bulunanlar "[Dahili • TR]" olarak listeye eklenir.
     */
    private fun guessSiteSubtitles(c: MediaCandidate?) {
        if (c == null || !c.url.startsWith("http") || c.audioOnly) return
        val missing = listOf("tr", "en").filter { l -> siteSubtitles(c).none { it.language == l } }
        if (missing.isEmpty()) return
        viewModelScope.launch {
            val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val g = io.github.nursallahh.videofetcher.core.util.SubtitleGuesser(graph.http)
                missing.mapNotNull { l -> runCatching { g.find(c.url, c.headers, l) }.getOrNull() }
            }
            found.forEach { t ->
                onBrowserSubtitle(t)
                _ui.update { it.copy(subProbe = it.subProbe + (t.url to t.language)) }
                editDraft { d -> if (d.subtitleUrl == null && d.subtitleLang?.substringBefore(',') == t.language) d.copy(subtitleUrl = t.url) else d }
            }
        }
    }

    /**
     * Videoyu indirmeden yalnızca altyazıyı .srt olarak kaydeder (İndirilenler/VideoFetcher): listeden seçilen
     * altyazı, yoksa dile göre site → internet sırasıyla bulunur.
     */
    fun downloadSubtitleOnly() {
        val c = _ui.value.draftCandidate ?: run { showMessage("Bir kalite seçin."); return }
        if (_ui.value.subOnlyBusy) return
        val d = _ui.value.draft
        val lang = (d.subtitleLang ?: defaultSubLang() ?: "tr").substringBefore(',')
        val picked = d.subtitleUrl?.let { u -> (siteSubtitles(c) + _ui.value.onlineSubs).firstOrNull { it.url == u } }
        val title = suggestedName(c)
        val app = getApplication<Application>()
        _ui.update { it.copy(subOnlyBusy = true) }
        viewModelScope.launch {
            try {
                val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val fetcher = io.github.nursallahh.videofetcher.core.util.SubtitleFetcher(graph.http)
                    val got: Pair<List<io.github.nursallahh.videofetcher.core.util.Subtitles.Cue>, String>? = if (picked != null) {
                        io.github.nursallahh.videofetcher.core.util.Subtitles.parse(fetcher.fetchText(picked, c.headers)).takeIf { it.isNotEmpty() }
                            ?.let { it to (picked.language.takeIf { l -> l != "und" } ?: lang) }
                    } else {
                        val r = io.github.nursallahh.videofetcher.core.pipeline.SubtitleResolver(fetcher, null,
                            io.github.nursallahh.videofetcher.core.util.OnlineSubtitles(graph.http), io.github.nursallahh.videofetcher.core.util.SubtitleGuesser(graph.http))
                        (r.site(withPageSubs(c), lang) ?: r.online(title, null, lang, c.durationSeconds))?.let { it.cues to it.lang }
                    }
                    got?.let { (cues, l) ->
                        val f = java.io.File(app.cacheDir, "subonly_${System.currentTimeMillis()}.srt")
                        f.writeText(io.github.nursallahh.videofetcher.core.util.Subtitles.toSrt(cues), Charsets.UTF_8)
                        f to l
                    }
                }
                if (res == null) { showMessage("${io.github.nursallahh.videofetcher.core.pipeline.SubtitleResolver.langName(lang)} altyazı bulunamadı. \"Ara\" ile internette arayabilirsiniz."); return@launch }
                val (f, l) = res
                try {
                    val name = io.github.nursallahh.videofetcher.core.util.FileNames.sanitize(title).ifBlank { "Altyazı" } + ".$l.srt"
                    val saved = graph.saver.save(f, name, "application/x-subrip", settings.value.saveTreeUri, inDownloads = true)
                    showMessage("Altyazı kaydedildi: ${saved.location}")
                } finally { f.delete() }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                showMessage("Altyazı indirilemedi (${e.message ?: e.javaClass.simpleName})")
            } finally {
                _ui.update { it.copy(subOnlyBusy = false) }
            }
        }
    }

    /** Sitedeki altyazılar (segment kopyaları ve önizleme resim listeleri ayıklanmış; dil metinden doğrulanmış). */
    fun siteSubtitles(c: MediaCandidate?): List<SubtitleTrack> {
        val probe = _ui.value.subProbe
        return io.github.nursallahh.videofetcher.core.util.SubtitleLang.consolidate(c?.subtitles.orEmpty() + _ui.value.subtitles)
            .filter { probe[it.url] != "thumb" }
            .map { t -> probe[t.url]?.takeIf { it != "und" }?.let { t.copy(language = it) } ?: t }
    }

    /** Dili yazılmamış site altyazılarının ilk satırları indirilip dili bulunur (seçim listesinde "[Dahili • TR]" görünsün). */
    private fun probeSiteSubtitles(c: MediaCandidate?) {
        val tracks = io.github.nursallahh.videofetcher.core.util.SubtitleLang.consolidate(c?.subtitles.orEmpty() + _ui.value.subtitles)
            .filter { it.url !in _ui.value.subProbe }.take(10)
        if (tracks.isEmpty()) return
        val headers = c?.headers.orEmpty()
        viewModelScope.launch {
            val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val f = io.github.nursallahh.videofetcher.core.util.SubtitleFetcher(graph.http)
                tracks.associate { t ->
                    t.url to (runCatching {
                        val text = f.fetchText(t, headers)
                        when {
                            io.github.nursallahh.videofetcher.core.util.SubtitleLang.looksLikeThumbnails(text) -> "thumb"
                            else -> io.github.nursallahh.videofetcher.core.util.SubtitleLang.detect(
                                io.github.nursallahh.videofetcher.core.util.Subtitles.parse(text).take(200).joinToString(" ") { it.text }) ?: t.language
                        }
                    }.getOrDefault(t.language))
                }
            }
            _ui.update { it.copy(subProbe = it.subProbe + found) }
        }
    }

    /** "Ara": seçilen dil(ler)de OpenSubtitles + Podnapisi; sonuçlar seçim listesine eklenir. */
    fun searchOnlineSubtitles(langs: String) {
        val c = _ui.value.draftCandidate
        val title = suggestedName(c)
        _ui.update { it.copy(onlineSearching = true) }
        viewModelScope.launch {
            val found = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val o = io.github.nursallahh.videofetcher.core.util.OnlineSubtitles(graph.http)
                    langs.split(',').filter { it.isNotBlank() }.flatMap { l -> runCatching { o.search(title, l, limit = 10) }.getOrDefault(emptyList()) }
                }
            }.getOrDefault(emptyList())
            _ui.update { it.copy(onlineSearching = false, onlineSubs = (it.onlineSubs + found).distinctBy { t -> t.url }) }
            if (found.isEmpty()) showMessage("İnternette \"$title\" için altyazı bulunamadı.")
            else { showMessage("${found.size} altyazı bulundu"); editDraft { d -> if (d.subtitleUrl == null) d.copy(subtitleUrl = found.first().url) else d } }
        }
    }

    fun editDraft(f: (OptionsDraft) -> OptionsDraft) = _ui.update { it.copy(draft = f(it.draft).copy(error = null)) }

    private fun draftOptions(): DownloadOptions? {
        val d = _ui.value.draft
        val start = if (d.trimStart.isBlank()) null else Clock.parse(d.trimStart) ?: run { _ui.update { it.copy(draft = it.draft.copy(error = "Başlangıç zamanı geçersiz (ör. 1:30).")) }; return null }
        val end = if (d.trimEnd.isBlank()) null else Clock.parse(d.trimEnd) ?: run { _ui.update { it.copy(draft = it.draft.copy(error = "Bitiş zamanı geçersiz (ör. 2:45).")) }; return null }
        val trim = if (start == null && end == null) null else {
            val s = start ?: 0.0
            if (end != null && end <= s) { _ui.update { it.copy(draft = it.draft.copy(error = "Bitiş, başlangıçtan sonra olmalı.")) }; return null }
            TimeRange(s, end)
        }
        val c = _ui.value.draftCandidate
        val lang = d.subtitleLang?.takeIf { c?.audioOnly != true }
        // Listeden belirli bir altyazı seçildiyse doğrudan o kullanılır; seçilmediyse dile göre otomatik bulunur.
        val picked = d.subtitleUrl?.let { u -> (siteSubtitles(c) + _ui.value.onlineSubs).firstOrNull { it.url == u } }?.takeIf { c?.audioOnly != true }
        val base = if (picked != null) DownloadOptions(subtitle = picked, subtitleLang = picked.language.takeIf { it != "und" }) else subOptions(lang)
        return base.copy(trim = trim, effect = if (c?.audioOnly == true) VideoEffect.None else d.effect,
            burnSubtitles = d.burnSubtitles && (lang != null || picked != null))
    }

    /** [atMs] doluysa indirme o saatte başlar (zamanlama). */
    fun submitOptions(now: Boolean, atMs: Long? = null) {
        val c = _ui.value.draftCandidate ?: run { showMessage("Bir kalite seçin."); return }
        c.unsupportedReason?.let { showMessage(it); return }
        val o = draftOptions() ?: return
        when (graph.coordinator.enqueue(withPageSubs(named(c)), o, toFront = now && atMs == null, notBeforeMs = atMs, pageUrl = _ui.value.browserUrl)) {
            is EnqueueResult.Added -> {
                _ui.update { it.copy(overlay = Overlay.None, tab = Tab.Queue) }
                showMessage(when {
                    atMs != null -> "Zamanlandı: " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(atMs))
                    now -> "İndirme başlıyor"
                    else -> "Sıraya eklendi"
                })
            }
            EnqueueResult.Duplicate -> showMessage("Bu video zaten sırada ya da iniyor")
        }
    }

    /** Ayarlardaki varsayılan altyazı dili ("tr" / "en"); "Yok" seçiliyse null. */
    private fun defaultSubLang(): String? {
        val s = settings.value
        if (!s.saveSubtitles) return null
        return io.github.nursallahh.videofetcher.core.util.SubtitleLang.normalize(s.preferredSubtitleLanguage).takeIf { it == "tr" || it == "en" } ?: "tr"
    }

    /** Dil seçimi → indirme seçenekleri: önce site, sonra video içi, sonra (ayar açıksa) internet. */
    private fun subOptions(lang: String?) = DownloadOptions(subtitleLang = lang, onlineSubtitleLang = lang?.takeIf { settings.value.onlineSubtitles })

    /** Sayfada yakalanan altyazılar da işe eklenir: dil seçimi indirirken bunların içinden yapılır. */
    private fun withPageSubs(c: MediaCandidate): MediaCandidate =
        c.copy(subtitles = io.github.nursallahh.videofetcher.core.util.SubtitleLang.consolidate(c.subtitles + _ui.value.subtitles))

    /** İş adı: akışın yakalandığı andaki rastgele başlık yerine sayfanın temizlenmiş başlığı ("izle", site adı vb. atılır). */
    private fun named(c: MediaCandidate): MediaCandidate {
        val url = _ui.value.browserUrl
        val meta = url?.let { synchronized(pageMeta) { pageMeta[it] } }
        val name = io.github.nursallahh.videofetcher.core.util.MediaNamer.guess(_ui.value.pageTitle ?: c.title, meta?.first, meta?.second, url ?: c.masterUrl ?: c.url)
        return c.copy(title = name.display())
    }

    /** İndirme ekranı başlığı: kaydedilecek adın önizlemesi. */
    fun suggestedName(c: MediaCandidate?): String = c?.let { named(it).title } ?: (_ui.value.pageTitle ?: "Video")

    /** Sayfa adresi → (og:title, h1). */
    private val pageMeta = object : LinkedHashMap<String, Pair<String?, String?>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String?, String?>>?) = size > 30
    }

    fun onPageMeta(url: String, og: String?, h1: String?) { synchronized(pageMeta) { pageMeta[url] = og to h1 } }

    /** A1 "İndir": seçenek ekranını açmadan, varsayılanlarla (tercih edilen dilde altyazı dahil) hemen indirir. */
    fun quickDownload(candidateId: String) {
        val c = _ui.value.all.firstOrNull { it.id == candidateId } ?: return
        c.unsupportedReason?.let { showMessage(it); return }
        when (graph.coordinator.enqueue(withPageSubs(named(c)), subOptions(defaultSubLang().takeIf { !c.audioOnly }), toFront = true, pageUrl = _ui.value.browserUrl)) {
            is EnqueueResult.Added -> showMessage("İndirme başladı · İndirmeler'den takip edebilirsiniz")
            EnqueueResult.Duplicate -> showMessage("Bu video zaten sırada ya da iniyor")
        }
    }

    /** B1 "Seçilenleri sıraya ekle": varsayılan seçeneklerle (tercih edilen dilde altyazı dahil). */
    fun enqueueSelected() {
        val s = _ui.value
        val chosen = s.all.filter { it.id in s.selectedIds && it.unsupportedReason == null }
        if (chosen.isEmpty()) { showMessage("Önce listeden en az bir akış seçin."); return }
        var added = 0
        chosen.forEach { c ->
            if (graph.coordinator.enqueue(withPageSubs(named(c)), subOptions(defaultSubLang().takeIf { !c.audioOnly }), pageUrl = s.browserUrl) is EnqueueResult.Added) added++
        }
        _ui.update { it.copy(selectedIds = emptySet()) }
        showMessage(if (added == 0) "Seçilenler zaten sırada" else "$added indirme sıraya eklendi")
    }

    // ---- Dizi bölümleri: toplu indirme ve "sonraki bölüm" ----

    /** Sayfa adresi → sayfadaki bağlantılar (son 30 sayfa). */
    private val pageLinks = object : LinkedHashMap<String, List<Pair<String, String>>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Pair<String, String>>>?) = size > 30
    }

    fun onPageLinks(links: List<Pair<String, String>>) {
        val url = _ui.value.browserUrl ?: return
        synchronized(pageLinks) { pageLinks[url] = links }
        val eps = Episodes.fromLinks(url, links)
        _ui.update { it.copy(episodes = if (eps.size >= 2) eps else emptyList()) }
    }

    private val batchBook = CandidateBook()
    private var batchJob: Job? = null
    /** Gizli tarayıcının yükleyeceği bölüm sayfası (null: boşta). */
    private val _batchUrl = MutableStateFlow<String?>(null)
    val batchUrl: StateFlow<String?> = _batchUrl.asStateFlow()

    /**
     * Seçilen bölümleri sırayla görünmez bir tarayıcıda açar, videoyu sessizce oynatmayı dener, bulunan akıştan
     * ön ayara uyan kaliteyi sıraya ekler. Video bulunamayan bölüm (ör. oynatmak için tıklama isteyen site) listelenir.
     */
    fun downloadEpisodes(list: List<Episodes.Episode>) {
        if (list.isEmpty()) return
        batchJob?.cancel()
        _ui.update { it.copy(batch = BatchState(list.size, 0, null)) }
        batchJob = viewModelScope.launch {
            val failed = mutableListOf<String>()
            list.forEachIndexed { i, ep ->
                _ui.update { it.copy(batch = BatchState(list.size, i, ep, failed.toList())) }
                batchBook.clear()
                _batchUrl.value = ep.url
                var waited = 0
                while (waited < 25_000 && batchBook.primary.none { it.unsupportedReason == null }) { kotlinx.coroutines.delay(500); waited += 500 }
                if (batchBook.primary.isNotEmpty()) kotlinx.coroutines.delay(2_500) // diğer kaliteler de gelsin
                val s = settings.value
                val preset = if (s.preset == QualityPreset.Ask) QualityPreset.Best else s.preset
                val pick = QualityPreset.pick(batchBook.primary.toList(), preset) ?: batchBook.primary.firstOrNull { it.unsupportedReason == null && !it.audioOnly }
                if (pick == null) failed += ep.title
                else {
                    // Ad bölüm bağlantısının kendisinden (adres + bağlantı metni) doğrulanır: gizli sayfanın başlığı geç gelirse
                    // önceki bölümün adı kullanılmasın.
                    val epName = io.github.nursallahh.videofetcher.core.util.MediaNamer.guess(pick.title, null, ep.title, ep.url).display()
                    graph.coordinator.enqueue(pick.copy(title = epName), subOptions(defaultSubLang()), pageUrl = ep.url)
                }
            }
            _batchUrl.value = null
            _ui.update { it.copy(batch = null) }
            val ok = list.size - failed.size
            showMessage(if (failed.isEmpty()) "$ok bölüm sıraya eklendi" else "$ok bölüm eklendi · bulunamayan: ${failed.joinToString(", ").take(80)} (sayfayı açıp oynatın)")
        }
    }

    override fun onCleared() { graph.coordinator.relinker = null; super.onCleared() }

    private val relinkLock = kotlinx.coroutines.sync.Mutex()

    /** Süresi dolan bağlantı: sayfa görünmez tarayıcıda yeniden açılır, aynı türde (ve mümkünse aynı kalitede) akış seçilir. */
    private suspend fun relink(job: JobRecord): MediaCandidate? = relinkLock.withLock {
        val page = job.pageUrl ?: return null
        if (batchJob?.isActive == true) return null
        batchBook.clear()
        _batchUrl.value = page
        try {
            var waited = 0
            while (waited < 25_000 && batchBook.primary.none { it.unsupportedReason == null }) { kotlinx.coroutines.delay(500); waited += 500 }
            if (batchBook.primary.isNotEmpty()) kotlinx.coroutines.delay(2_000)
            val old = job.candidate
            val list = batchBook.primary.filter { it.unsupportedReason == null && it.audioOnly == old.audioOnly }
            list.firstOrNull { it.protocol == old.protocol && it.resolution == old.resolution }
                ?: list.firstOrNull { it.protocol == old.protocol } ?: list.firstOrNull()
        } finally { _batchUrl.value = null }
    }

    fun cancelBatch() { batchJob?.cancel(); _batchUrl.value = null; _ui.update { it.copy(batch = null) } }

    fun onBatchCandidate(raw: MediaCandidate) {
        viewModelScope.launch {
            runCatching {
                when (val r = graph.resolver.resolve(raw)) {
                    is ResolveResult.Streams -> r.candidates.forEach { batchBook.add(it) }
                    else -> Unit
                }
            }.onFailure { batchBook.add(raw.copy(relevanceScore = 30)) }
        }
    }

    fun onBatchSubtitle(t: SubtitleTrack) { batchBook.attachSubtitle(t) }

    private val prefs = app.getSharedPreferences("vf_ui", android.content.Context.MODE_PRIVATE)

    private fun onJobFinished(j: JobRecord) {
        val page = j.pageUrl ?: return
        if (prefs.getStringSet("prompted", emptySet())!!.contains(j.id)) return
        prefs.edit().putStringSet("prompted", (prefs.getStringSet("prompted", emptySet())!! + j.id).toList().takeLast(200).toSet()).apply()
        val mode = settings.value.nextEpisode
        if (mode == NextEpisodeMode.Off) return
        if (!graph.network.state.value.connected) return // internet yoksa sorma
        val links = synchronized(pageLinks) { pageLinks[page] }.orEmpty()
        val next = Episodes.next(page, links) ?: return
        if (jobs.value.any { it.pageUrl == next.url && it.state != JobState.Cancelled }) return
        if (mode == NextEpisodeMode.Auto) {
            downloadEpisodes(listOf(next))
            showMessage("${j.title} bitti · ${next.title} sıraya alınıyor")
        } else {
            _ui.update { it.copy(nextPrompt = NextPrompt(j.title, next)) }
        }
    }

    fun acceptNextPrompt() { val p = _ui.value.nextPrompt ?: return; _ui.update { it.copy(nextPrompt = null) }; downloadEpisodes(listOf(p.episode)) }
    fun dismissNextPrompt() = _ui.update { it.copy(nextPrompt = null) }

    // ---- Kasa ----

    fun onVaultUnlocked() { _ui.update { it.copy(vaultUnlocked = true) }; refreshVault() }
    fun lockVault(clearFiles: Boolean = true) { if (clearFiles) graph.vault.clearOpened(); _ui.update { it.copy(vaultUnlocked = false, vault = emptyList()) } }
    fun clearVaultCache() = graph.vault.clearOpened()

    fun refreshVault() {
        viewModelScope.launch {
            _ui.update { it.copy(vaultBusy = true) }
            val items = runCatching { graph.vault.list() }.getOrDefault(emptyList())
            _ui.update { it.copy(vault = items, vaultBusy = false) }
        }
    }

    /** Dosyayı şifreleyip kasaya taşır; [deleteOriginal] çağıranın izin akışını yönetir (false: kopya kalır). */
    fun moveToVault(uri: android.net.Uri, name: String, mime: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            _ui.update { it.copy(vaultBusy = true) }
            val ok = runCatching { graph.vault.add(uri, name, mime) }.isSuccess
            val removed = ok && runCatching { getApplication<Application>().contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
            _ui.update { it.copy(vaultBusy = false) }
            showMessage(when {
                !ok -> "Kasaya eklenemedi."
                removed -> "Kasaya taşındı"
                else -> "Kasaya eklendi · asıl dosya silinemedi, Dosyalarım'dan silebilirsiniz"
            })
            if (ok) { refreshLibrary(); if (_ui.value.vaultUnlocked) refreshVault() }
            onDone(ok)
        }
    }

    fun openVaultItem(item: VaultItem, open: (android.net.Uri, String) -> Unit) {
        viewModelScope.launch {
            runCatching { graph.vault.openForViewing(item) }.onSuccess { open(it, item.mimeType) }.onFailure { showMessage("Dosya açılamadı.") }
        }
    }

    fun exportVaultItem(item: VaultItem) {
        viewModelScope.launch {
            runCatching {
                val tmp = java.io.File(getApplication<Application>().cacheDir, "vault_export_${item.id}")
                graph.vault.decryptTo(item, tmp)
                val saved = graph.saver.save(tmp, item.name, item.mimeType, settings.value.saveTreeUri)
                tmp.delete(); graph.vault.delete(item)
                saved.location
            }.onSuccess { showMessage("Kasadan çıkarıldı: $it"); refreshVault(); refreshLibrary() }
                .onFailure { showMessage("Kasadan çıkarılamadı.") }
        }
    }

    fun deleteVaultItem(item: VaultItem) { viewModelScope.launch { graph.vault.delete(item); refreshVault() } }

    // ---- B3 sıra ----

    fun pause(id: String) = graph.coordinator.pause(id)
    fun resume(id: String) = graph.coordinator.resume(id)
    fun cancel(id: String) = graph.coordinator.cancel(id)
    fun remove(id: String) = graph.coordinator.remove(id)
    fun move(id: String, delta: Int) = graph.coordinator.move(id, delta)
    fun pauseAll() = graph.coordinator.pauseAll()
    fun resumeAll() = graph.coordinator.resumeAll()
    fun clearFinished() = graph.coordinator.clearFinished()
    fun onAppForeground() = graph.coordinator.onAppForeground()

    // ---- Ayarlar ----

    fun updateSettings(f: (AppSettings) -> AppSettings) = graph.settings.update(f)

    // ---- Dosyalar ----

    fun refreshLibrary() {
        _ui.update { it.copy(libraryLoading = true) }
        viewModelScope.launch {
            val items = graph.library.list()
            _ui.update { it.copy(library = items, libraryLoading = false) }
        }
    }

    // ---- Küçült ve depolama temizliği ----

    private var shrinkJob: Job? = null

    /**
     * İndirilmiş videoyu H.265 ile küçültür; videonun içindeki altyazılar korunur. Yeni dosya aynı klasöre
     * "Ad (küçük).mp4" olarak kaydedilir; orijinal silinmez (kullanıcı karşılaştırıp kendisi siler).
     */
    fun shrink(item: LibraryItem) {
        if (shrinkJob?.isActive == true) { showMessage("Bir küçültme zaten sürüyor"); return }
        val app = getApplication<Application>()
        shrinkJob = viewModelScope.launch {
            _ui.update { it.copy(shrinking = ShrinkState(item.name, 0.0)) }
            val out = java.io.File(app.cacheDir, "shrink_${System.currentTimeMillis()}.mp4")
            val withSubs = java.io.File(app.cacheDir, "shrink_sub_${System.currentTimeMillis()}.mp4")
            try {
                val free = app.cacheDir.usableSpace
                if (free in 0 until (item.sizeBytes * 0.8).toLong()) { showMessage("Yeterli boş alan yok (≈ ${Format.bytes((item.sizeBytes * 0.8).toLong())} gerekli)"); return@launch }
                kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                    graph.media3.shrink(item.uri, out, { p -> _ui.update { s -> s.copy(shrinking = s.shrinking?.copy(progress = p)) } })
                }
                val final = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    // Yeniden kodlama altyazı izlerini düşürür: orijinaldekiler yeniden gömülür.
                    val tracks = runCatching { io.github.nursallahh.videofetcher.media.AndroidEmbeddedSubtitles().readTracks(app, item.uri) }.getOrDefault(emptyList())
                    var cur = out
                    tracks.take(2).forEachIndexed { i, (lang, cues) ->
                        val next = java.io.File(app.cacheDir, "shrink_sub${i}_${System.currentTimeMillis()}.mp4")
                        val l = io.github.nursallahh.videofetcher.core.util.SubtitleLang.normalize(lang)
                        if (io.github.nursallahh.videofetcher.core.media.Mp4SubtitleEmbedder.embed(cur, next, cues, io.github.nursallahh.videofetcher.core.util.SubtitleLang.iso3(l))) {
                            if (cur != out) cur.delete()
                            cur = next
                        } else next.delete()
                    }
                    if (cur != out) { cur.renameTo(withSubs); withSubs } else out
                }
                val base = item.name.substringBeforeLast('.')
                val saved = graph.saver.save(final, "$base (küçük).mp4", "video/mp4", subDir = item.subDir, inDownloads = item.inDownloads)
                showMessage("Küçültüldü: ${Format.bytes(item.sizeBytes)} → ${Format.bytes(final.length())} · ${saved.location}")
                refreshLibrary()
            } catch (e: kotlinx.coroutines.CancellationException) {
                showMessage("Küçültme iptal edildi")
                throw e
            } catch (e: Exception) {
                showMessage(e.message ?: "Küçültülemedi")
            } finally {
                out.delete(); withSubs.delete()
                _ui.update { it.copy(shrinking = null) }
            }
        }
    }

    fun cancelShrink() { shrinkJob?.cancel() }

    /** Dosyalarım satırında: "⏭ Giriş 1:05–2:35 · Jenerik 41:20" (bulunduysa). */
    fun introLabel(item: LibraryItem): String? = runCatching { graph.intro.describe(item.uri, item.name.substringBeforeLast('.')) }.getOrNull()

    /**
     * İndirilmiş dizi/anime bölümlerinde giriş ve jenerik bulunur (AniSkip / SkipDB, yoksa bölümler arası ses
     * parmak izi) ve MP4'lere bölüm işareti yazılır. Aynı dizinin en az iki bölümü gerekir (veritabanında yoksa).
     */
    fun scanIntros() {
        if (_ui.value.introScan != null) return
        viewModelScope.launch {
            val items = _ui.value.library.filter {
                it.mimeType.startsWith("video") && io.github.nursallahh.videofetcher.core.util.MediaNamer.parse(it.name.substringBeforeLast('.')).isSeries && !graph.intro.has(it.uri)
            }.sortedBy { it.dateAddedSec }
            if (items.isEmpty()) { showMessage("Taranacak dizi bölümü yok (girişler zaten bulunmuş olabilir)"); return@launch }
            try {
                items.forEachIndexed { i, item ->
                    _ui.update { it.copy(introScan = "${i + 1}/${items.size}") }
                    kotlinx.coroutines.withContext(graph.introDispatcher) { runCatching { graph.intro.analyze(item.uri, item.name) } }
                }
            } finally { _ui.update { it.copy(introScan = null) } }
            val found = items.count { graph.intro.has(it.uri) }
            val lonely = items.filter { !graph.intro.has(it.uri) && graph.intro.episodesScanned(it.name) < 2 }
                .map { io.github.nursallahh.videofetcher.core.util.MediaNamer.parse(it.name.substringBeforeLast('.')).title }.distinct()
            refreshLibrary()
            showMessage(when {
                found > 0 && lonely.isEmpty() -> "$found bölümde giriş/jenerik bulundu. Oynatırken \"Giriş atlansın mı?\" sorulacak; VLC'de \"Sonraki bölüm\" ile atlanır."
                found > 0 -> "$found bölümde bulundu. ${lonely.take(2).joinToString()} için aynı diziden bir bölüm daha gerekli (ya da oynatıcıda ⏭ ile elle işaretleyin)."
                lonely.isNotEmpty() -> "Giriş bulunamadı: ${lonely.take(2).joinToString()} için aynı diziden en az iki bölüm gerekli. Oynatıcıda ⏭ ile girişi bir kez elle işaretlerseniz diğer bölümlerde de bulunur."
                else -> "Bölümler karşılaştırıldı ama ortak giriş müziği bulunamadı. Oynatıcıda ⏭ ile elle işaretleyebilirsiniz."
            })
        }
    }

    /**
     * İndirilmiş videoya sonradan altyazı: internette (dosya karması + ad + süre denetimiyle) bulunur, MP4'ün
     * içine gömülür ve yanına .srt kaydedilir. Videoyu baştan indirmek gerekmez.
     */
    fun addSubtitle(item: LibraryItem, langOverride: String? = null) {
        if (_ui.value.subAdding != null) { showMessage("Bir altyazı ekleme zaten sürüyor"); return }
        val app = getApplication<Application>()
        val lang = langOverride ?: defaultSubLang()?.substringBefore(',') ?: "tr"
        val langName = io.github.nursallahh.videofetcher.core.pipeline.SubtitleResolver.langName(lang)
        _ui.update { it.copy(subAdding = item.name) }
        viewModelScope.launch {
            val tmp = java.io.File(app.cacheDir, "addsub_${System.currentTimeMillis()}.mp4")
            val srt = java.io.File(app.cacheDir, "addsub_${System.currentTimeMillis()}.srt")
            try {
                val already = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { io.github.nursallahh.videofetcher.media.AndroidEmbeddedSubtitles().readTracks(app, item.uri) }.getOrDefault(emptyList())
                        .any { io.github.nursallahh.videofetcher.core.util.SubtitleLang.normalize(it.first) == lang && it.second.size >= 3 }
                }
                if (already) { showMessage("Bu videoda zaten $langName altyazı var"); return@launch }
                val free = app.cacheDir.usableSpace
                if (free in 0 until item.sizeBytes + (50L shl 20)) { showMessage("Yeterli boş alan yok (≈ ${Format.bytes(item.sizeBytes)} gerekli)"); return@launch }
                val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    app.contentResolver.openInputStream(item.uri)?.use { inp -> tmp.outputStream().use { inp.copyTo(it, 1 shl 20) } }
                    val r = io.github.nursallahh.videofetcher.core.pipeline.SubtitleResolver(
                        io.github.nursallahh.videofetcher.core.util.SubtitleFetcher(graph.http), null, io.github.nursallahh.videofetcher.core.util.OnlineSubtitles(graph.http))
                    r.online(item.name.substringBeforeLast('.'), tmp.takeIf { it.length() > 0 }, lang, item.durationMs / 1000.0)
                }
                if (found == null) { showMessage("İnternette uygun $langName altyazı bulunamadı"); return@launch }
                val embedded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    srt.writeText(io.github.nursallahh.videofetcher.core.util.Subtitles.toSrt(found.cues), Charsets.UTF_8)
                    val isMp4 = item.mimeType == "video/mp4" || item.name.endsWith(".mp4", true)
                    val ok = isMp4 && runCatching {
                        io.github.nursallahh.videofetcher.core.media.Mp4SubtitleEmbedder.embedInPlace(tmp, found.cues, io.github.nursallahh.videofetcher.core.util.SubtitleLang.iso3(lang), langName)
                    }.getOrDefault(false)
                    if (ok) app.contentResolver.openOutputStream(item.uri, "wt")?.use { out -> tmp.inputStream().use { it.copyTo(out, 1 shl 20) } }
                    ok
                }
                val base = item.name.substringBeforeLast('.')
                runCatching { graph.saver.save(srt, "$base.$lang.srt", "application/x-subrip", settings.value.saveTreeUri, item.subDir, inDownloads = true) }
                showMessage(if (embedded) "$langName altyazı videoya eklendi (${found.label})" else "$langName altyazı .srt olarak kaydedildi (${found.label})")
                refreshLibrary()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                showMessage("Altyazı eklenemedi (${e.message ?: e.javaClass.simpleName})")
            } finally {
                tmp.delete(); srt.delete()
                _ui.update { it.copy(subAdding = null) }
            }
        }
    }

    // ---- Panodan yakalama ----

    private val clipPrefs by lazy { getApplication<Application>().getSharedPreferences("clip", android.content.Context.MODE_PRIVATE) }
    private var clipJob: Job? = null

    /**
     * Uygulamaya dönünce panodaki metin: içinde bağlantı varsa (daha önce sorulmadıysa) videosu aranır.
     * Doğrudan akış ise hemen; web sayfasıysa görünmez tarayıcıda açılıp oynatıcının videosu yakalanır.
     */
    fun onClipboard(text: String?) {
        if (!settings.value.clipboardWatch) return
        val url = LinkExtractor.firstUrl(text) ?: return
        if (url == clipPrefs.getString("last", null) || url == _ui.value.browserUrl) return
        clipPrefs.edit().putString("last", url).apply()
        clipJob?.cancel()
        _ui.update { it.copy(clip = ClipFind(url)) }
        clipJob = viewModelScope.launch {
            val c = runCatching { findVideo(url) }.getOrNull()
            if (c == null) { _ui.update { it.copy(clip = null) }; return@launch }
            val name = io.github.nursallahh.videofetcher.core.util.MediaNamer.guess(c.title, null, null, url).display()
            val label = io.github.nursallahh.videofetcher.core.util.Labels.quality(c)
            _ui.update { it.copy(clip = ClipFind(url, c, name, label)) }
        }
    }

    private suspend fun findVideo(url: String): MediaCandidate? {
        val preset = settings.value.preset.let { if (it == QualityPreset.Ask) QualityPreset.Best else it }
        // Panoya kopyalanan YouTube / Instagram / X… bağlantısı: doğrudan yt-dlp
        if (isYtDlpVideoPage(url)) runCatching { graph.extractor.extract(url) }.getOrNull()?.filter { it.unsupportedReason == null && !it.audioOnly }
            ?.takeIf { it.isNotEmpty() }?.let { list -> return QualityPreset.pick(list, preset) ?: list.first() }
        when (val r = graph.resolver.analyzeLink(url)) {
            is ResolveResult.Streams -> return QualityPreset.pick(r.candidates, preset) ?: r.candidates.firstOrNull { it.unsupportedReason == null }
            is ResolveResult.Protected -> return null
            is ResolveResult.WebPage -> return relinkLock.withLock {
                if (batchJob?.isActive == true) return@withLock null
                batchBook.clear(); _batchUrl.value = r.url
                try {
                    var waited = 0
                    while (waited < 20_000 && batchBook.primary.none { it.unsupportedReason == null }) { kotlinx.coroutines.delay(500); waited += 500 }
                    if (batchBook.primary.isNotEmpty()) kotlinx.coroutines.delay(2_000)
                    val list = batchBook.primary.toList()
                    QualityPreset.pick(list, preset) ?: list.firstOrNull { it.unsupportedReason == null }
                } finally { _batchUrl.value = null }
            }
        }
    }

    fun downloadClip() {
        val f = _ui.value.clip ?: return
        val c = f.candidate ?: return
        _ui.update { it.copy(clip = null) }
        when (graph.coordinator.enqueue(c.copy(title = f.title ?: c.title), subOptions(defaultSubLang().takeIf { !c.audioOnly }), toFront = true, pageUrl = f.url)) {
            is EnqueueResult.Added -> showMessage("İndirme başladı · ${f.title ?: ""}")
            EnqueueResult.Duplicate -> showMessage("Bu video zaten sırada ya da iniyor")
        }
    }

    fun openClip() { val f = _ui.value.clip ?: return; _ui.update { it.copy(clip = null) }; openUrl(f.url) }
    fun dismissClip() { clipJob?.cancel(); _ui.update { it.copy(clip = null) } }

    // ---- En hızlı kaynak ----

    /**
     * Bulunan kaynakların her birinden birkaç saniye deneme indirmesi yapar; aynı kalitedeki kaynaklardan en hızlısını seçer.
     */
    fun raceSources() {
        val list = _ui.value.all.filter { it.unsupportedReason == null && !it.audioOnly }
        if (list.size < 2) { showMessage("Karşılaştırılacak başka kaynak yok"); return }
        _ui.update { it.copy(racing = true) }
        viewModelScope.launch {
            val ranked = runCatching { io.github.nursallahh.videofetcher.core.util.SourceRace(graph.http).rank(list) }.getOrDefault(emptyList())
            val speeds = ranked.associate { it.candidateId to it.bytesPerSec }
            _ui.update { it.copy(racing = false, sourceSpeeds = it.sourceSpeeds + speeds) }
            if (ranked.isEmpty()) { showMessage("Kaynaklar ölçülemedi"); return@launch }
            val labels = io.github.nursallahh.videofetcher.core.util.Labels.qualities(_ui.value.all)
            val cur = _ui.value.draft.qualityId
            val curLabel = labels[cur]?.substringBefore(" ·")
            // Aynı kalitedeki kaynaklar arasında en hızlısı; aynı kalitede başkası yoksa en hızlı kaynak önerilir.
            val same = ranked.filter { r -> labels[r.candidateId]?.substringBefore(" ·") == curLabel }
            val best = (same.takeIf { it.size >= 2 } ?: ranked).first()
            editDraft { it.copy(qualityId = best.candidateId) }
            showMessage("En hızlı kaynak seçildi · ${Format.bytes(best.bytesPerSec)}/s")
        }
    }

    val castAvailable: Boolean get() = graph.cast.available
    val cast get() = graph.cast

    /**
     * Sayfadaki videoyu indirmeden TV'de oynatır (Chromecast videoyu kendi adresinden çeker; çerez/Referer isteyen
     * siteler TV'nin isteğini reddedebilir). Seçili altyazı varsa telefondan WebVTT olarak gönderilir.
     */
    fun castCandidate(deviceId: String) {
        val c = _ui.value.draftCandidate ?: return
        val d = _ui.value.draft
        val mime = when (c.protocol) {
            io.github.nursallahh.videofetcher.core.model.StreamProtocol.Hls -> "application/x-mpegURL"
            io.github.nursallahh.videofetcher.core.model.StreamProtocol.Dash -> "application/dash+xml"
            else -> "video/mp4"
        }
        val sub = d.subtitleUrl?.let { u -> (siteSubtitles(c) + _ui.value.onlineSubs).firstOrNull { it.url == u } }
        viewModelScope.launch {
            val cues = sub?.let { t ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { io.github.nursallahh.videofetcher.core.util.Subtitles.parse(io.github.nursallahh.videofetcher.core.util.SubtitleFetcher(graph.http).fetchText(t, c.headers)) }.getOrNull()
                }
            }
            graph.cast.play(deviceId, io.github.nursallahh.videofetcher.player.CastController.Media(suggestedName(c), url = c.masterUrl ?: c.url, mime = mime,
                cues = cues, subtitleLang = sub?.language?.takeIf { it != "und" } ?: "tr"))
            showMessage("TV'ye gönderildi · site TV'nin isteğini reddederse önce indirip Dosyalarım'dan yansıtın")
        }
    }

    fun isWatched(item: LibraryItem): Boolean = graph.playback.watched(item.uri.toString())

    /**
     * Seçilenleri (yanlarındaki .srt dosyalarıyla) siler. Sahibi olunmayan (ör. uygulama yeniden kurulduktan
     * sonra) dosyalar silinemez: onlar döner, çağıran sistemin silme onayını açar.
     */
    suspend fun deleteMany(items: List<LibraryItem>): List<android.net.Uri> {
        val needConsent = mutableListOf<android.net.Uri>()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            items.forEach { item ->
                graph.library.sidecars(item).forEach { u -> runCatching { graph.library.delete(u) } }
                try { if (graph.library.delete(item.uri)) graph.playback.forget(item.uri.toString()) } catch (_: SecurityException) { needConsent += item.uri }
            }
        }
        refreshLibrary()
        return needConsent
    }

    /** false: izin isteği gerekiyor (çağıran MediaStore.createDeleteRequest başlatır). */
    suspend fun deleteFromLibrary(item: LibraryItem): Boolean = try {
        graph.library.delete(item.uri).also { refreshLibrary() }
    } catch (_: SecurityException) { false }
}
