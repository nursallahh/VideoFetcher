package io.github.nursallahh.videofetcher.ui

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
    /** Altyazıyı görüntüye yaz (yeniden kodlar). */
    val burnSubtitles: Boolean = false,
    val error: String? = null,
)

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
        browserStore.active()?.let { t -> _ui.update { it.copy(browserUrl = t.url, address = t.url) } }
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
        _ui.update { it.copy(primary = emptyList(), other = emptyList(), selectedIds = emptySet(), protectedSystem = null, warnings = emptyList(), error = null, subtitles = emptyList()) }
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
    fun extractWithYtDlp() {
        val page = _ui.value.browserUrl ?: MediaClassifier.normalizeUserInput(_ui.value.address) ?: return
        if (externalExtractorName == null) { showMessage("Bu sürümde yt-dlp yok (VideoFetcher full sürümü gerekir)."); return }
        val gen = generation
        _ui.update { it.copy(extracting = true) }
        viewModelScope.launch {
            try {
                val list = graph.extractor.extract(page)
                if (gen == generation) applyStreams(list, if (list.isEmpty()) listOf("yt-dlp bu sayfada indirilebilir biçim bulamadı.") else emptyList())
            } catch (e: DownloadException) { showMessage(e.message)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { showMessage("yt-dlp hatası (${e.javaClass.simpleName}).")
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
            val primary = book.primary.toList(); val other = book.other.toList()
            val auto = QualityPreset.pick(primary, preset)?.id
            val keep = st.selectedIds.filter { id -> (primary + other).any { it.id == id } }.toSet()
            st.copy(primary = primary, other = other, warnings = (st.warnings + warnings).distinct(),
                pageTitle = primary.firstOrNull()?.title ?: st.pageTitle,
                selectedIds = if (keep.isEmpty() && auto != null) setOf(auto) else keep)
        }
    }

    // ---- Tarayıcı olayları (WebView iş parçacıklarından gelebilir) ----

    fun onBrowserPageChanged(url: String) {
        resetResults()
        _ui.update { it.copy(episodes = pageLinks[url]?.let { l -> Episodes.fromLinks(url, l) }.orEmpty().takeIf { e -> e.size >= 2 }.orEmpty()) }
        graph.browser.edit { active()?.let { updateTab(it.id, url, null) } }
        _ui.update { it.copy(browserUrl = url, address = url, pageTitle = null) }
    }

    fun onBrowserTitle(title: String) {
        val url = _ui.value.browserUrl ?: return
        graph.browser.edit { active()?.let { updateTab(it.id, url, title) }; recordVisit(url, title) }
        _ui.update { if (it.pageTitle == null) it.copy(pageTitle = title) else it }
    }

    fun onBrowserDrm(system: String) = _ui.update { it.copy(protectedSystem = system) }

    fun onBrowserSubtitle(t: SubtitleTrack) {
        _ui.update { s -> if (s.subtitles.any { it.url == t.url }) s else s.copy(subtitles = s.subtitles + t) }
        if (book.attachSubtitle(t)) _ui.update { it.copy(primary = book.primary.toList(), other = book.other.toList()) }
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

    fun newTab() { graph.browser.edit { openTab("https://www.google.com") }; resetResults(); _ui.update { it.copy(browserUrl = "https://www.google.com", address = "") } }
    fun switchTab(id: String) {
        val t = graph.browser.edit { select(id); active() } ?: return
        resetResults(); _ui.update { it.copy(browserUrl = t.url, address = t.url) }
    }
    fun closeTab(id: String) {
        val t = graph.browser.edit { closeTab(id); active() }
        resetResults(); _ui.update { it.copy(browserUrl = t?.url, address = t?.url ?: "") }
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
        val pref = settings.value.preferredSubtitleLanguage
        val sub = c?.subtitles?.firstOrNull { it.language.startsWith(pref, true) }?.url?.takeIf { settings.value.saveSubtitles }
        _ui.update { it.copy(overlay = Overlay.Options, draft = OptionsDraft(qualityId = id, subtitleUrl = sub)) }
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
        val sub = c?.subtitles?.firstOrNull { it.url == d.subtitleUrl } ?: _ui.value.subtitles.firstOrNull { it.url == d.subtitleUrl }
        return DownloadOptions(trim = trim, effect = if (c?.audioOnly == true) VideoEffect.None else d.effect, subtitle = sub,
            burnSubtitles = d.burnSubtitles && sub != null && c?.audioOnly != true)
    }

    /** [atMs] doluysa indirme o saatte başlar (zamanlama). */
    fun submitOptions(now: Boolean, atMs: Long? = null) {
        val c = _ui.value.draftCandidate ?: run { showMessage("Bir kalite seçin."); return }
        c.unsupportedReason?.let { showMessage(it); return }
        val o = draftOptions() ?: return
        when (graph.coordinator.enqueue(c, o, toFront = now && atMs == null, notBeforeMs = atMs, pageUrl = _ui.value.browserUrl)) {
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

    /** A1 "İndir": seçenek ekranını açmadan, varsayılanlarla (tercih edilen dilde altyazı dahil) hemen indirir. */
    fun quickDownload(candidateId: String) {
        val c = _ui.value.all.firstOrNull { it.id == candidateId } ?: return
        c.unsupportedReason?.let { showMessage(it); return }
        val pref = settings.value.preferredSubtitleLanguage
        val sub = if (settings.value.saveSubtitles) c.subtitles.firstOrNull { it.language.startsWith(pref, true) } else null
        when (graph.coordinator.enqueue(c, DownloadOptions(subtitle = sub), toFront = true, pageUrl = _ui.value.browserUrl)) {
            is EnqueueResult.Added -> showMessage("İndirme başladı · İndirmeler'den takip edebilirsiniz")
            EnqueueResult.Duplicate -> showMessage("Bu video zaten sırada ya da iniyor")
        }
    }

    /** B1 "Seçilenleri sıraya ekle": varsayılan seçeneklerle (tercih edilen dilde altyazı dahil). */
    fun enqueueSelected() {
        val s = _ui.value
        val chosen = s.all.filter { it.id in s.selectedIds && it.unsupportedReason == null }
        if (chosen.isEmpty()) { showMessage("Önce listeden en az bir akış seçin."); return }
        val pref = settings.value.preferredSubtitleLanguage
        var added = 0
        chosen.forEach { c ->
            val sub = if (settings.value.saveSubtitles) c.subtitles.firstOrNull { it.language.startsWith(pref, true) } else null
            if (graph.coordinator.enqueue(c, DownloadOptions(subtitle = sub), pageUrl = s.browserUrl) is EnqueueResult.Added) added++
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
                    val sub = if (s.saveSubtitles) pick.subtitles.firstOrNull { it.language.startsWith(s.preferredSubtitleLanguage, true) } else null
                    graph.coordinator.enqueue(pick.copy(title = pick.title.ifBlank { ep.title }), DownloadOptions(subtitle = sub), pageUrl = ep.url)
                }
            }
            _batchUrl.value = null
            _ui.update { it.copy(batch = null) }
            val ok = list.size - failed.size
            showMessage(if (failed.isEmpty()) "$ok bölüm sıraya eklendi" else "$ok bölüm eklendi · bulunamayan: ${failed.joinToString(", ").take(80)} (sayfayı açıp oynatın)")
        }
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

    /** false: izin isteği gerekiyor (çağıran MediaStore.createDeleteRequest başlatır). */
    suspend fun deleteFromLibrary(item: LibraryItem): Boolean = try {
        graph.library.delete(item.uri).also { refreshLibrary() }
    } catch (_: SecurityException) { false }
}
