import Foundation
import SwiftUI
import UIKit
import VideoFetcherCore

enum AppTab: Hashable { case find, queue, files, vault, settings }

/// Tarayıcı ekranındaki sayfalar. Tek bir `sheet(item:)` ile sunulur: SwiftUI aynı görünümden iki sayfayı üst üste açamadığı için
/// "Yakalananlar" listesi açıkken "İndir"e basılınca seçenekler, liste kapatılana kadar görünmüyordu.
enum FindSheet: String, Identifiable { case results, options, tabs, bookmarks; var id: String { rawValue } }

/// Seçenekler ekranının taslağı.
struct OptionsDraft: Equatable {
    var qualityId: String? = nil
    var trimStart = ""
    var trimEnd = ""
    var effect: VideoEffect = .None
    var subtitleUrl: String? = nil
    var subtitleLang: String? = nil
    var burnSubtitles = false
    var name = ""
    var error: String? = nil
    /// Birden çok ses dili olan HLS'de seçilen ses izinin adresi.
    var audioUrl: String? = nil
}

struct ClipFind: Equatable { var url: String; var candidate: MediaCandidate? = nil; var label: String? = nil }
struct NextPrompt: Equatable { var finishedTitle: String; var episode: Episodes.Episode }
struct BatchState: Equatable { var total: Int; var done: Int; var current: Episodes.Episode?; var failed: [String] = [] }
struct ShrinkState: Equatable { var name: String; var progress: Double }

/// Uygulamanın durum ve eylemleri (Android `MainViewModel` karşılığı).
@MainActor final class AppModel: ObservableObject {
    static let shared = AppModel()

    @Published var tab: AppTab = .find
    @Published var address = ""
    @Published var browserVisible = false
    @Published var pageTitle: String? = nil
    @Published var analyzing = false
    @Published var error: String? = nil
    @Published var protectedSystem: String? = nil
    @Published var primary: [MediaCandidate] = []
    @Published var other: [MediaCandidate] = []
    @Published var selectedIds = Set<String>()
    @Published var warnings: [String] = []
    @Published var episodes: [Episodes.Episode] = []
    @Published var draft = OptionsDraft()
    @Published var findSheet: FindSheet? = nil
    var optionsOpen: Bool {
        get { findSheet == .options }
        set { if newValue { findSheet = .options } else if findSheet == .options { findSheet = nil } }
    }
    @Published var subtitleQuery = ""
    /// Yakalanma sırası (şeritte en yeni önde).
    @Published var captureSeq: [String: Int] = [:]
    private var seqCounter = 0
    private var lastMetaMs: Int64 = 0
    /// Az önce biten video: üstte "Hazır · Oynat" çubuğu.
    @Published var readyToPlay: LibraryItem? = nil
    @Published var onlineStatus: String? = nil
    @Published var message: String? = nil
    @Published var nextPrompt: NextPrompt? = nil
    @Published var batch: BatchState? = nil
    @Published var clip: ClipFind? = nil
    @Published var onlineSubs: [SubtitleTrack] = []
    @Published var onlineSearching = false
    @Published var subOnlyBusy = false
    @Published var sourceSpeeds: [String: Int64] = [:]
    @Published var racing = false
    @Published var library: [LibraryItem] = []
    @Published var shrinking: ShrinkState? = nil
    @Published var subAdding: String? = nil
    @Published var introScan: String? = nil
    @Published var introLabels: [String: String] = [:]
    @Published var playing: LibraryItem? = nil
    @Published var browserTabs: [BrowserTab] = []
    @Published var activeTabId: String? = nil

    let browser: BrowserController
    let hidden: BrowserController
    /// Diğer ses kaynaklarını (dublaj / altyazılı sekmeleri) arka planda yoklayan ikinci görünmez tarayıcı.
    let prober: BrowserController
    let coordinator = DownloadCoordinator.shared
    let settings = SettingsStore.shared
    let browserStore: BrowserStore
    private let http = URLSessionFetcher()
    private let book = CandidateBook()
    private var pageMeta: [String: (String?, String?)] = [:]
    private var pageLinks: [(String, String)] = []
    private var generation = 0
    private var batchTask: Task<Void, Never>? = nil
    private var shrinkTask: Task<Void, Never>? = nil

    var all: [MediaCandidate] { primary + other }
    var hasResults: Bool { !all.isEmpty }
    var draftCandidate: MediaCandidate? { all.first { $0.id == draft.qualityId } }
    var subtitles: [SubtitleTrack] { SubtitleLang.consolidate(all.flatMap { $0.subtitles }) }

    private init() {
        browser = BrowserController()
        hidden = BrowserController(hidden: true)
        prober = BrowserController(hidden: true)
        browserStore = BrowserStore.decode(StateFile.read("browser.json"))
        browserTabs = browserStore.tabs(); activeTabId = browserStore.activeId
        wireBrowser()
        coordinator.onFinished = { [weak self] j in self?.onJobFinished(j) }
        coordinator.relinker = { [weak self] job in await self?.relink(job) }
        if let t = browserStore.active(), !t.url.isBlank { address = t.url }
        refreshLibrary()
    }

    private func wireBrowser() {
        browser.onCandidate = { [weak self] c in self?.onBrowserCandidate(c) }
        browser.onSubtitle = { [weak self] t in self?.onBrowserSubtitle(t) }
        browser.onDrm = { [weak self] s in self?.protectedSystem = s }
        browser.onNotice = { [weak self] m in self?.message = m }
        browser.onPageChanged = { [weak self] u in self?.onBrowserPageChanged(u) }
        browser.onTitle = { [weak self] t in self?.onBrowserTitle(t) }
        browser.onLinks = { [weak self] l in self?.onPageLinks(l) }
        browser.onMeta = { [weak self] u, og, h1 in self?.pageMeta[u] = (og, h1) }
        browser.onSourceTab = { [weak self] label, url in self?.onSourceTab(label, url) }
        browser.onSourceAlts = { [weak self] items in self?.onSourceAlts(items) }
        browser.onFrameNavigated = { [weak self] u in self?.onFrameNavigated(u) }
    }

    private func saveBrowser() {
        StateFile.write("browser.json", browserStore.encode())
        browserTabs = browserStore.tabs(); activeTabId = browserStore.activeId
    }

    // MARK: Bul

    /// Adres çubuğu: bağlantıysa analiz edilir (manifest/dosya ise doğrudan, sayfaysa tarayıcıda); değilse web'de aranır.
    func scan() {
        let input = address.trimmed
        if input.isEmpty { return }
        error = nil; protectedSystem = nil
        guard let url = MediaClassifier.normalizeUserInput(input) ?? LinkExtractor.firstUrl(input) else {
            openInBrowser("https://search.brave.com/search?q=" + urlEncode(input)); return
        }
        address = url
        resetResults()
        analyzing = true
        let gen = generation
        Task {
            defer { if gen == self.generation { self.analyzing = false } }
            do {
                let r = try await CandidateResolver(http).analyzeLink(url)
                guard gen == generation else { return }
                switch r {
                case .streams(let list, let w):
                    for c in list { book.add(tagAudio(c)) }
                    warnings = w; publishBook()
                    browserVisible = false
                    if let pick = QualityPreset.pick(all, currentPreset()) { selectedIds = [pick.id] }
                case .protected(let sys): protectedSystem = sys
                case .webPage(let u): openInBrowser(u)
                }
            } catch let e as DownloadError {
                if e.kind == .InvalidInput { error = e.message } else { openInBrowser(url) }
            } catch { openInBrowser(url) }
        }
    }

    func openInBrowser(_ url: String) {
        resetResults()
        if browserStore.active() == nil { browserStore.openTab(url) } else if let id = browserStore.activeId { browserStore.updateTab(id, url, nil) }
        saveBrowser()
        address = url
        browserVisible = true
        browser.load(url)
    }

    func openUrl(_ url: String) { tab = .find; address = url; scan() }

    func onSharedText(_ text: String?) {
        guard let u = LinkExtractor.firstUrl(text) else { return }
        openUrl(u)
    }

    private func resetResults() {
        generation += 1
        probed = []; probeQueue = []
        book.clear(); publishBook()
        selectedIds = []; warnings = []; episodes = []; sourceSpeeds = [:]; onlineSubs = []
        protectedSystem = nil; captureSeq = [:]
    }

    /// Yakalananlar ses dili tercihine göre sıralanır (Ayarlar › İndirme › Ses dili önceliği); eşitlikte mevcut sıra korunur.
    private func publishBook() {
        let pref = settings.value.audioPreference
        func rank(_ c: MediaCandidate) -> Int { AudioLanguage.rank(c.audioLanguage, pref) }
        // "Yalnızca ses" seçenekleri ayrı bir kaynak değildir (aynı akıştan ses); yakalananlar listesinde görüntülerle karışmasın,
        // seçenekler ekranındaki kalite listesinde durur.
        let videos = book.primary.filter { !$0.audioOnly }
        let audioOnly = book.primary.filter { $0.audioOnly }
        primary = (videos.isEmpty ? book.primary : videos).enumerated().sorted { a, b in
            let ra = rank(a.element), rb = rank(b.element)
            return ra != rb ? ra < rb : a.offset < b.offset
        }.map { $0.element }
        other = (videos.isEmpty ? [] : audioOnly) + book.other
    }

    // MARK: Diğer ses kaynakları

    private var lastTab: (label: String, at: Int64)? = nil
    private var probed = Set<String>()
    private var probeQueue: [(label: String, url: String)] = []
    private var probing = false

    private var recentTabLabel: String? {
        guard let t = lastTab, nowMs() - t.at < 20_000 else { return nil }
        return t.label
    }

    func onSourceTab(_ label: String, _ url: String?) {
        lastTab = (label, nowMs())
        if let url { enqueueProbe(label, url) }
    }

    /// Oynatıcı çerçevesi değişti (sekme değişimi sayfayı yenilemeden yalnızca iframe'i değiştirir): yeni oynatıcı yoklanır.
    func onFrameNavigated(_ url: String) {
        guard !MediaClassifier.isBlockedAdHost(Urls.hostOf(url)) else { return }
        let path = Urls.pathOnly(url).lowercased()
        guard path.contains("embed") || path.contains("player") || path.contains("video") || path.contains("iframe") || path.contains("/e/") || path.contains("/v/") || recentTabLabel != nil else { return }
        enqueueProbe(recentTabLabel ?? "", url)
    }

    /// Sayfadaki sekmeler: ses dili belirten her sekmenin oynatıcısı yoklanır (en çok 6).
    func onSourceAlts(_ items: [(String, String)]) {
        let tabs = items.filter { AudioLanguage.guess(hls: nil, hints: [$0.0]) != nil }
        guard tabs.count >= 1 else { return }
        for (label, url) in tabs.prefix(6) { enqueueProbe(label, url) }
    }

    private func enqueueProbe(_ label: String, _ url: String) {
        let key = url.substringBefore("#")
        guard key.hasPrefix("http"), key != address.substringBefore("#"), !probed.contains(key),
              !MediaClassifier.isBlockedAdHost(Urls.hostOf(url)) else { return }
        probed.insert(key)
        probeQueue.append((label, url))
        runProbes()
    }

    private func runProbes() {
        guard !probing, !probeQueue.isEmpty else { return }
        probing = true
        let gen = generation
        let page = address
        Task {
            defer { probing = false; if gen == generation { runProbes() } else { probeQueue.removeAll() } }
            while gen == generation, !probeQueue.isEmpty {
                let (label, url) = probeQueue.removeFirst()
                await probe(label, url, referer: page, gen: gen)
            }
        }
    }

    private func probe(_ label: String, _ url: String, referer: String, gen: Int) async {
        let res = CandidateResolver(http)
        let found = AtomicInt()
        prober.autoplay = true
        prober.onCandidate = { [weak self] raw in
            Task { @MainActor in
                guard let self, gen == self.generation, case .streams(let list, _)? = try? await res.resolve(raw) else { return }
                var changed = false
                for c in list {
                    var t = c
                    t.audioLanguage = AudioLanguage.guess(hls: c.audioLanguage, hints: [label, url, c.url])
                    if self.book.add(t) { changed = true; found.increment(); self.seqCounter += 1; self.captureSeq[t.id] = self.seqCounter }
                }
                if changed { self.publishBook() }
            }
        }
        prober.load(url, referer: referer)
        let t0 = nowMs()
        while nowMs() - t0 < 14_000, gen == generation {
            try? await sleepMs(400)
            if found.value > 0 && nowMs() - t0 > 4_000 { break }
        }
        prober.stop()
        prober.onCandidate = nil
    }

    /// Ses dilini etiketler: akıştaki dil yoksa kaynak/çerçeve adresi ve sayfa başlığındaki "dublaj / altyazılı" ipuçları.
    private func tagAudio(_ c: MediaCandidate) -> MediaCandidate {
        var c = c
        let hints: [String?] = [recentTabLabel, c.url, c.masterUrl, c.headers["Referer"] ?? c.headers["referer"], address, pageTitle, c.title]
        c.audioLanguage = AudioLanguage.guess(hls: c.audioLanguage, hints: hints)
        return c
    }

    private func currentPreset() -> QualityPreset {
        let s = settings.value
        return NetworkMonitor.shared.unmetered ? s.preset : s.mobilePreset
    }

    func onBrowserPageChanged(_ url: String) {
        // Önceki sayfanın başlığı yeni sayfadaki videoya ad olmasın.
        pageTitle = browser.webView.title?.trimmed.nilIfBlank
        if url.hasPrefix("http") {
            address = url
            if let id = browserStore.activeId { browserStore.updateTab(id, url, nil) }
            browserStore.recordVisit(url, pageTitle ?? "")
            saveBrowser()
        }
        resetResults()
    }

    func onBrowserTitle(_ t: String) {
        pageTitle = t
        if let id = browserStore.activeId { browserStore.updateTab(id, address, t) }
        browserStore.recordVisit(address, t)
        saveBrowser()
    }

    func onBrowserSubtitle(_ t: SubtitleTrack) { if book.attachSubtitle(t) { publishBook() } }

    func onBrowserCandidate(_ raw: MediaCandidate) {
        let gen = generation
        // Oynatıcı yüklenince görünen dizi/bölüm yazısı (sayfa başlığı genelse ad buradan gelir).
        if nowMs() - lastMetaMs > 3_000 { lastMetaMs = nowMs(); browser.collectMeta() }
        Task {
            guard let r = try? await CandidateResolver(http).resolve(raw), gen == generation else { return }
            switch r {
            case .streams(let list, let w):
                var changed = false
                let subs = book.primary.first?.subtitles ?? []
                for c in list {
                    if book.add(tagAudio(c).with { $0.subtitles = ($0.subtitles + subs).distinctBy { $0.url } }) {
                        changed = true; seqCounter += 1; captureSeq[c.id] = seqCounter
                    }
                }
                if changed { warnings = (warnings + w).distinctBy { $0 }; publishBook() }
                if selectedIds.isEmpty, let pick = QualityPreset.pick(all, currentPreset()) { selectedIds = [pick.id] }
            case .protected(let s): protectedSystem = s
            case .webPage: break
            }
        }
    }

    func onPageLinks(_ links: [(String, String)]) {
        pageLinks = links
        let eps = Episodes.fromLinks(address, links)
        episodes = eps.count >= 2 ? eps : []
    }

    func toggleSelected(_ id: String) { if selectedIds.contains(id) { selectedIds.remove(id) } else { selectedIds.insert(id) } }

    // Sekmeler, yer imleri, geçmiş
    func newTab() { browserStore.openTab(""); saveBrowser(); address = ""; browserVisible = false; resetResults() }
    func switchTab(_ id: String) {
        browserStore.select(id); saveBrowser()
        if let t = browserStore.active(), !t.url.isBlank { openInBrowser(t.url) }
    }
    func closeTab(_ id: String) { browserStore.closeTab(id); saveBrowser() }
    func toggleBookmark() {
        let added = browserStore.toggleBookmark(address, pageTitle ?? address)
        saveBrowser(); message = added ? "Yer imlerine eklendi" : "Yer iminden çıkarıldı"
    }
    func clearHistory() { browserStore.clearHistory(); saveBrowser() }

    // MARK: Seçenekler ve indirme

    /// Sayfa başlığı, og:title, h1 ve adresten ad tahmini.
    func named(_ c: MediaCandidate) -> MediaNamer.Name {
        let meta = pageMeta[address]
        return MediaNamer.guess(pageTitle ?? c.title, meta?.0, meta?.1, address.hasPrefix("http") ? address : c.url)
    }

    func openOptions(_ candidateId: String? = nil) {
        guard let c = all.first(where: { $0.id == (candidateId ?? selectedIds.first) }) ?? QualityPreset.pick(all, .Best) ?? all.first else { return }
        let s = settings.value
        draft = OptionsDraft(qualityId: c.id, subtitleLang: s.saveSubtitles ? s.preferredSubtitleLanguage : nil, name: named(c).display())
        onlineSubs = []
        onlineStatus = nil
        subtitleQuery = draft.name
        findSheet = .options
    }

    func buildOptions() -> (MediaCandidate, DownloadOptions)? {
        guard var c = draftCandidate else { draft.error = "Bir kalite seçin."; return nil }
        var trim: TimeRange? = nil
        if !draft.trimStart.isBlank || !draft.trimEnd.isBlank {
            guard let s = Clock.parse(draft.trimStart.ifBlank("0")) else { draft.error = "Başlangıç zamanı geçersiz (ör. 1:23)."; return nil }
            let e = draft.trimEnd.isBlank ? nil : Clock.parse(draft.trimEnd)
            if !draft.trimEnd.isBlank && e == nil { draft.error = "Bitiş zamanı geçersiz."; return nil }
            guard let t = TimeRange(s, e) else { draft.error = "Bitiş başlangıçtan sonra olmalı."; return nil }
            trim = t
        }
        if !draft.name.isBlank { c.title = draft.name }
        if let au = draft.audioUrl, let r = c.audioRenditions?.first(where: { $0.url == au }) { c.separateAudioUrl = au; c.audioLanguage = r.language }
        let sub = draft.subtitleUrl.flatMap { u in (subtitles + onlineSubs).first { $0.url == u } }
        let s = settings.value
        let o = DownloadOptions(trim: trim, effect: draft.effect, subtitle: sub, resumable: true, burnSubtitles: draft.burnSubtitles && (sub != nil || draft.subtitleLang != nil),
                                onlineSubtitleLang: s.onlineSubtitles ? draft.subtitleLang : nil, subtitleLang: draft.subtitleLang, embedSubtitles: true, autoSyncSubtitles: true)
        return (c, o)
    }

    func submitOptions(now: Bool, atMs: Int64? = nil) {
        guard let built = buildOptions() else { return }
        let (c, o) = built
        let r = coordinator.enqueue(c, o, toFront: now, notBeforeMs: atMs, pageUrl: address.hasPrefix("http") ? address : nil)
        optionsOpen = false
        switch r {
        case .added: message = atMs != nil ? "Zamanlandı" : (now ? "İndirme başladı" : "Sıraya eklendi")
        case .duplicate: message = "Bu video zaten sırada"
        }
    }

    func quickDownload(_ id: String) {
        guard var c = all.first(where: { $0.id == id }) else { return }
        c.title = named(c).display()
        let s = settings.value
        let lang = s.saveSubtitles ? s.preferredSubtitleLanguage : nil
        let o = DownloadOptions(onlineSubtitleLang: s.onlineSubtitles ? lang : nil, subtitleLang: lang)
        if case .duplicate = coordinator.enqueue(c, o, toFront: true, pageUrl: address.hasPrefix("http") ? address : nil) { message = "Bu video zaten sırada" }
        else { message = "İndirme başladı" }
    }

    func enqueueSelected() {
        var n = 0
        for id in selectedIds { if let c = all.first(where: { $0.id == id }) {
            let s = settings.value
            let lang = s.saveSubtitles ? s.preferredSubtitleLanguage : nil
            if case .added = coordinator.enqueue(c.with { $0.title = named(c).display() }, DownloadOptions(onlineSubtitleLang: s.onlineSubtitles ? lang : nil, subtitleLang: lang), pageUrl: address) { n += 1 }
        } }
        message = n > 0 ? "\(n) video sıraya eklendi" : "Seçilenler zaten sırada"
        selectedIds = []
    }

    /// Videoyu indirmeden yalnızca altyazıyı .srt olarak kaydeder.
    func downloadSubtitleOnly() {
        guard let c = draftCandidate else { return }
        let lang = draft.subtitleLang ?? settings.value.preferredSubtitleLanguage
        let chosen = draft.subtitleUrl.flatMap { u in (subtitles + onlineSubs).first { $0.url == u } }
        let name = draft.name.ifBlank(named(c).display())
        subOnlyBusy = true
        Task {
            defer { subOnlyBusy = false }
            let fetcher = SubtitleFetcher(http)
            var cues: [Subtitles.Cue] = []
            if let t = chosen, let text = try? await fetcher.fetchText(t, c.headers) { cues = Subtitles.parse(text) }
            if cues.isEmpty {
                let r = SubtitleResolver(fetcher, nil, OnlineSubtitles(http), SubtitleGuesser(http))
                cues = await r.resolve(c.with { $0.title = name }, nil, lang, allowOnline: settings.value.onlineSubtitles)?.cues ?? []
            }
            guard !cues.isEmpty else { message = "\(SubtitleLang.langName(lang)) altyazı bulunamadı"; return }
            let dest = Paths.subtitles.appendingPathComponent(FileNames.uniqueName(FileNames.sanitize(name) + ".\(lang).srt") { FileIO.exists(Paths.subtitles.appendingPathComponent($0)) })
            try? FileIO.writeText(dest, Subtitles.toSrt(cues))
            message = "Altyazı kaydedildi: VideoFetcher/Altyazılar/\(dest.lastPathComponent)"
        }
    }

    /// İnternette altyazı arar. Sorgu kullanıcı tarafından düzenlenebilir (site başlığı çoğu zaman dizi adından fazlasını içerir);
    /// "tr,en" gibi bir dil listesinde sırayla denenir. Sonuç ya da "bulunamadı" bilgisi seçenekler ekranında gösterilir.
    func searchOnlineSubtitles(_ langs: String? = nil) {
        guard draftCandidate != nil else { return }
        let list = (langs ?? draft.subtitleLang ?? settings.value.preferredSubtitleLanguage).components(separatedBy: ",").map { $0.trimmed }.filter { !$0.isBlank }
        let query = subtitleQuery.ifBlank(draft.name).trimmed
        guard !query.isBlank else { onlineStatus = "Aranacak bir ad yazın"; return }
        let parsed = OnlineSubtitles.parse(query)
        guard !parsed.title.isBlank else { onlineStatus = "Bu addan dizi/film adı çıkarılamadı; adı düzenleyip yeniden deneyin"; return }
        onlineSearching = true
        onlineStatus = "Aranıyor: \(Self.describe(parsed))…"
        Task {
            var found: [SubtitleTrack] = []
            for l in list.isEmpty ? ["tr"] : list {
                found = await OnlineSubtitles(http).search(query, lang: l, limit: 20)
                if !found.isEmpty { break }
            }
            onlineSubs = found
            onlineSearching = false
            if found.isEmpty {
                onlineStatus = "\(Self.describe(parsed)) için \(list.map { SubtitleLang.langName($0) }.joined(separator: " / ")) altyazı bulunamadı. Adı kısaltıp yeniden deneyin."
            } else {
                onlineStatus = "\(found.count) altyazı bulundu"
                if draft.subtitleUrl == nil { draft.subtitleUrl = found[0].url }
            }
        }
    }

    static func describe(_ q: OnlineSubtitles.Query) -> String {
        var s = q.title
        if let e = q.episode { s += " S" + pad2(q.season ?? 1) + "E" + pad2(e) }
        if let y = q.year { s += " (\(y))" }
        return s
    }

    /// "En hızlı kaynak": birkaç saniyelik deneme indirmesiyle hız ölçülür, en hızlı seçilir.
    func raceSources() {
        let list = all.filter { !$0.audioOnly && $0.unsupportedReason == nil }
        if list.count < 2 { return }
        racing = true
        Task {
            let r = await SourceRace(http).rank(list)
            sourceSpeeds = Dictionary(uniqueKeysWithValues: r.map { ($0.candidateId, $0.bytesPerSec) })
            racing = false
            if let best = r.first { selectedIds = [best.candidateId]; message = "En hızlı kaynak seçildi (\(Format.bytes(best.bytesPerSec))/sn)" }
        }
    }

    // MARK: Toplu bölüm indirme (görünmez tarayıcı)

    func downloadEpisodes(_ list: [Episodes.Episode]) {
        batchTask?.cancel()
        batch = BatchState(total: list.count, done: 0, current: list.first)
        let preset = currentPreset() == .Ask ? QualityPreset.Best : currentPreset()
        batchTask = Task {
            var failed: [String] = []
            for (i, ep) in list.enumerated() {
                if Task.isCancelled { break }
                batch = BatchState(total: list.count, done: i, current: ep, failed: failed)
                if let c = await captureFromPage(ep.url, preset: preset) {
                    let s = settings.value
                    let lang = s.saveSubtitles ? s.preferredSubtitleLanguage : nil
                    coordinator.enqueue(c, DownloadOptions(onlineSubtitleLang: s.onlineSubtitles ? lang : nil, subtitleLang: lang), pageUrl: ep.url)
                } else { failed.append(ep.title) }
            }
            batch = nil
            message = failed.isEmpty ? "\(list.count) bölüm sıraya eklendi" : "\(list.count - failed.count) bölüm eklendi; bulunamayan: \(failed.joined(separator: ", "))"
        }
    }
    func cancelBatch() { batchTask?.cancel(); batch = nil; hidden.stop() }

    /// Sayfayı görünmez tarayıcıda açar, videoyu sessizce oynatır ve 25 sn içinde yakalanan en uygun akışı döndürür.
    func captureFromPage(_ url: String, preset: QualityPreset) async -> MediaCandidate? {
        let found = CandidateBook()
        var title = ""
        var subs: [SubtitleTrack] = []
        var meta: (String?, String?) = (nil, nil)
        hidden.autoplay = true
        hidden.onTitle = { t in title = t }
        hidden.onSubtitle = { t in subs.append(t) }
        hidden.onMeta = { _, og, h1 in meta = (og, h1) }
        let res = CandidateResolver(http)
        hidden.onCandidate = { c in
            Task { if case .streams(let l, _)? = try? await res.resolve(c) { for x in l { found.add(x) } } }
        }
        hidden.load(url)
        let t0 = nowMs()
        while nowMs() - t0 < 25_000 {
            try? await sleepMs(500)
            if Task.isCancelled { break }
            if !found.primary.isEmpty && nowMs() - t0 > 6_000 { break }
        }
        hidden.stop()
        hidden.onCandidate = nil; hidden.onTitle = nil; hidden.onSubtitle = nil; hidden.onMeta = nil
        var cands = found.primary.isEmpty ? found.other : found.primary
        let pref = settings.value.audioPreference
        cands = cands.map { c in var t = c; t.audioLanguage = AudioLanguage.guess(hls: c.audioLanguage, hints: [c.url, url, title]); return t }
        if let best = cands.map({ AudioLanguage.rank($0.audioLanguage, pref) }).min() { cands = cands.filter { AudioLanguage.rank($0.audioLanguage, pref) == best } }
        guard var pick = QualityPreset.pick(cands, preset) ?? cands.first else { return nil }
        pick.title = MediaNamer.guess(title, meta.0, meta.1, url).display()
        pick.subtitles = (pick.subtitles + subs).distinctBy { $0.url }
        return pick
    }

    /// Süresi dolan bağlantıyı tazeler (indirme yürütücüsü çağırır).
    func relink(_ job: JobRecord) async -> MediaCandidate? {
        guard let page = job.pageUrl else { return nil }
        let preset: QualityPreset = job.candidate.audioOnly ? .AudioOnly : .Best
        guard let fresh = await captureFromPage(page, preset: preset) else { return nil }
        if let h = Labels.height(job.candidate), let same = [fresh].first(where: { Labels.height($0) == h }) { return same }
        return fresh
    }

    // MARK: Sonraki bölüm

    private func onJobFinished(_ j: JobRecord) {
        refreshLibrary()
        if j.mimeType?.hasPrefix("video") ?? true, let p = j.savedPath, let it = library.first(where: { $0.relative == p }) {
            if settings.value.autoPlayWhenDone && playing == nil { playing = it } else { readyToPlay = it }
        }
        let mode = settings.value.nextEpisode
        guard mode != .Off, let page = j.pageUrl, NetworkMonitor.shared.connected, let next = Episodes.next(page, page == address ? pageLinks : []) else { return }
        if coordinator.jobs.contains(where: { $0.pageUrl == next.url }) { return }
        if mode == .Auto { downloadEpisodes([next]) } else { nextPrompt = NextPrompt(finishedTitle: j.title, episode: next) }
    }
    func acceptNextPrompt() { if let p = nextPrompt { nextPrompt = nil; downloadEpisodes([p.episode]) } }

    // MARK: Pano

    /// Uygulama öne gelince: panoda olası bir web bağlantısı varsa (içerik okunmadan) öneri çubuğu gösterilir.
    func checkClipboard() {
        guard settings.value.clipboardWatch, UIPasteboard.general.hasURLs || UIPasteboard.general.hasStrings else { return }
        UIPasteboard.general.detectPatterns(for: [.probableWebURL]) { [weak self] r in
            guard case .success(let p) = r, p.contains(.probableWebURL) else { return }
            Task { @MainActor in
                guard let self, self.clip == nil else { return }
                self.clip = ClipFind(url: "", label: "Panoda bir bağlantı var")
            }
        }
    }
    func useClip(download: Bool) {
        let text = UIPasteboard.general.url?.absoluteString ?? UIPasteboard.general.string
        clip = nil
        guard let u = LinkExtractor.firstUrl(text) else { message = "Panoda bağlantı bulunamadı"; return }
        openUrl(u)
        if download { message = "Bağlantı açıldı; video bulununca İndir'e dokunun" }
    }

    // MARK: Kitaplık

    func refreshLibrary() {
        Task.detached(priority: .utility) {
            let items = LibraryStore.scan()
            var labels: [String: String] = [:]
            for i in items where !i.isAudio { if let d = await IntroAnalyzer.shared.describe(i.url) { labels[i.id] = d } }
            await MainActor.run { self.library = items; self.introLabels = labels }
        }
    }

    func delete(_ items: [LibraryItem]) {
        for i in items {
            FileIO.delete(i.url)
            if let s = i.sidecarSrt { FileIO.delete(s) }
            PlaybackStore.shared.forget(i.url)
        }
        refreshLibrary()
    }

    func shrink(_ item: LibraryItem) {
        shrinkTask?.cancel()
        shrinking = ShrinkState(name: item.name, progress: 0)
        shrinkTask = Task {
            let out = item.url.deletingLastPathComponent().appendingPathComponent(item.url.deletingPathExtension().lastPathComponent + " (küçük).mp4")
            do {
                try await IOSVideoProcessor().process(item.url, out, .Shrink, progress: { p in Task { @MainActor in self.shrinking?.progress = p } }, burnIn: nil)
                let saved = item.size - FileIO.size(out)
                message = "Küçültüldü: \(Format.bytes(item.size)) → \(Format.bytes(FileIO.size(out))) (\(Format.bytes(saved)) kazanç)"
            } catch let e as DownloadError { message = e.message; FileIO.delete(out) }
            catch { message = "Küçültme durdu"; FileIO.delete(out) }
            shrinking = nil
            refreshLibrary()
        }
    }
    func cancelShrink() { shrinkTask?.cancel() }

    /// İndirilmiş videoya internetten altyazı bulur; MP4'ün içine gömer ve yanına .srt kaydeder.
    func addSubtitle(_ item: LibraryItem, lang: String) {
        subAdding = item.name
        Task {
            defer { subAdding = nil }
            let title = IntroAnalyzer.stripExt(item.name)
            let dur = Double(await AudioDecode.durationMs(item.url)) / 1000
            let r = SubtitleResolver(SubtitleFetcher(http), IOSEmbeddedSubtitles(), OnlineSubtitles(http))
            guard let f = await r.online(title, item.url, lang, dur) else { message = "\(SubtitleLang.langName(lang)) altyazı bulunamadı"; return }
            var cues = f.cues
            let file = item.url
            if let sync = try? await SubtitleSync.estimateAdaptive(cues, Int64(dur * 1000), { span in try await IOSSpeechProbe().windows(file, spanMs: span) }), sync.changes {
                cues = SubtitleSync.apply(cues, sync)
            }
            try? FileIO.writeText(item.url.deletingPathExtension().appendingPathExtension("srt"), Subtitles.toSrt(cues))
            let embedded = ["mp4", "m4v", "mov"].contains(item.url.pathExtension.lowercased())
                && ((try? Mp4SubtitleEmbedder.embedInPlace(item.url, cues, SubtitleLang.iso3(lang), title: SubtitleLang.langName(lang))) ?? false)
            message = embedded ? "\(SubtitleLang.langName(lang)) altyazı eklendi (videonun içine ve yanına)" : "Altyazı videonun yanına kaydedildi"
            refreshLibrary()
        }
    }

    /// Eski bölümlerde giriş/jenerik taraması.
    func scanIntros() {
        let items = library.filter { !$0.isAudio && MediaNamer.parse(IntroAnalyzer.stripExt($0.name)).isSeries }
        if items.isEmpty { message = "Taranacak dizi bölümü yok"; return }
        Task {
            var found = 0
            for (i, it) in items.reversed().enumerated() {
                introScan = "\(i + 1)/\(items.count)"
                if await IntroAnalyzer.shared.analyze(it.url) != nil { found += 1 }
            }
            introScan = nil
            message = "\(items.count) bölüm tarandı; \(found) bölümde giriş/jenerik bulundu"
            refreshLibrary()
        }
    }

    /// Depolama temizliği adayları: izlenmiş, 30 günden eski ya da en büyük dosyalar.
    func cleanupCandidates() -> [LibraryItem] {
        let old = Date().addingTimeInterval(-30 * 86400)
        return library.filter { PlaybackStore.shared.watched($0.url) || $0.modified < old }
    }
}
