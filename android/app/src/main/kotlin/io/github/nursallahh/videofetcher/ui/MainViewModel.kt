package io.github.nursallahh.videofetcher.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.nursallahh.videofetcher.VideoFetcherApp
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.pipeline.CandidateBook
import io.github.nursallahh.videofetcher.core.pipeline.ResolveResult
import io.github.nursallahh.videofetcher.core.util.MediaClassifier
import io.github.nursallahh.videofetcher.download.DownloadJob
import io.github.nursallahh.videofetcher.download.EnqueueResult
import io.github.nursallahh.videofetcher.library.LibraryItem
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.net.URLEncoder

enum class Screen { Home, Browser, Library }

data class UiState(
    val screen: Screen = Screen.Home,
    val link: String = "",
    val analyzing: Boolean = false,
    val error: String? = null,
    val protectedSystem: String? = null,
    val title: String? = null,
    val primary: List<MediaCandidate> = emptyList(),
    val other: List<MediaCandidate> = emptyList(),
    val selectedId: String? = null,
    val warnings: List<String> = emptyList(),
    val browserUrl: String? = null,
    val browserFoundCount: Int = 0,
    val adBlock: Boolean = true,
    val message: String? = null,
    val library: List<LibraryItem> = emptyList(),
    val libraryLoading: Boolean = false,
) {
    val selected: MediaCandidate? get() = (primary + other).firstOrNull { it.id == selectedId }
    val hasResults: Boolean get() = primary.isNotEmpty() || other.isNotEmpty()
}

/**
 * Ekran durumunun tek kaynağı. Akış: bağlantı → analiz (ya da tarayıcıda yakalama) → seçenek seçimi → indirme işi.
 * Masaüstündeki `BrowserTabSession` + HUD durumunun karşılığı (tek sekme).
 */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = (app as VideoFetcherApp).graph
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()
    val jobs: StateFlow<List<DownloadJob>> = graph.coordinator.jobs

    private val book = CandidateBook()
    @Volatile private var generation = 0L
    private var analyzeJob: Job? = null

    fun onLinkChange(v: String) = _ui.update { it.copy(link = v, error = null) }
    fun consumeMessage() = _ui.update { it.copy(message = null) }
    fun showMessage(m: String) = _ui.update { it.copy(message = m) }
    fun select(id: String) = _ui.update { it.copy(selectedId = id) }
    fun setAdBlock(on: Boolean) = _ui.update { it.copy(adBlock = on) }
    fun goHome() = _ui.update { it.copy(screen = Screen.Home) }

    private fun resetResults(newTitle: String? = null) {
        generation++
        book.clear()
        _ui.update { it.copy(primary = emptyList(), other = emptyList(), selectedId = null, protectedSystem = null, warnings = emptyList(), error = null, title = newTitle, browserFoundCount = 0) }
    }

    /** "İncele": doğrudan medya bağlantısını analiz eder; web sayfasıysa tarayıcıya yönlendirir. */
    fun analyze() {
        val input = _ui.value.link.trim()
        if (input.isEmpty()) { _ui.update { it.copy(error = "Önce bir bağlantı yapıştırın.") }; return }
        if (MediaClassifier.normalizeUserInput(input) == null) {
            // Masaüstündeki gibi: adres değilse arama olarak tarayıcıda aç.
            openBrowser("https://www.google.com/search?q=" + URLEncoder.encode(input, "UTF-8")); return
        }
        analyzeJob?.cancel()
        resetResults()
        val gen = generation
        _ui.update { it.copy(analyzing = true) }
        analyzeJob = viewModelScope.launch {
            try {
                when (val r = graph.resolver.analyzeLink(input)) {
                    is ResolveResult.Streams -> if (gen == generation) applyStreams(r.candidates, r.warnings)
                    is ResolveResult.Protected -> _ui.update { it.copy(protectedSystem = r.system) }
                    is ResolveResult.WebPage -> openBrowser(r.url)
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

    private fun applyStreams(list: List<MediaCandidate>, warnings: List<String> = emptyList()) {
        var changed = false
        list.forEach { changed = book.add(it) || changed }
        if (!changed && warnings.isEmpty()) return
        _ui.update { s ->
            val primary = book.primary.toList(); val other = book.other.toList()
            val sel = s.selectedId?.takeIf { id -> (primary + other).any { it.id == id } }
                ?: primary.firstOrNull { it.unsupportedReason == null }?.id ?: primary.firstOrNull()?.id
            s.copy(primary = primary, other = other, selectedId = sel, title = primary.firstOrNull()?.title ?: s.title,
                warnings = (s.warnings + warnings).distinct(), browserFoundCount = primary.size + other.size)
        }
    }

    fun openBrowser(url: String? = null) {
        val target = url ?: MediaClassifier.normalizeUserInput(_ui.value.link) ?: "https://www.google.com"
        _ui.update { it.copy(screen = Screen.Browser, browserUrl = target, analyzing = false) }
    }

    // ---- Tarayıcıdan gelen olaylar (WebView iş parçacıklarından çağrılabilir) ----

    fun onBrowserPageChanged(url: String) {
        resetResults()
        _ui.update { it.copy(browserUrl = url) }
    }

    fun onBrowserTitle(title: String) = _ui.update { if (it.title == null) it.copy(title = title) else it }

    fun onBrowserDrm(system: String) = _ui.update { it.copy(protectedSystem = system) }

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
                // Masaüstündeki gibi: çözümlenemeyen ham aday düşük alaka ile listelenir.
                if (gen == generation) applyStreams(listOf(raw.copy(relevanceScore = 30)))
            }
        }
    }

    // ---- İndirme ----

    fun download() {
        val c = _ui.value.selected ?: return
        c.unsupportedReason?.let { showMessage(it); return }
        when (graph.coordinator.enqueue(c)) {
            is EnqueueResult.Added -> showMessage("İndirme sıraya eklendi")
            EnqueueResult.Duplicate -> showMessage("Bu video zaten indiriliyor ya da sırada")
        }
    }

    fun cancel(id: String) = graph.coordinator.cancel(id)
    fun retry(id: String) = graph.coordinator.retry(id)
    fun dismiss(id: String) = graph.coordinator.dismiss(id)

    // ---- Kütüphane ----

    fun openLibrary() { _ui.update { it.copy(screen = Screen.Library) }; refreshLibrary() }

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
