import Foundation

/// Bir indirme işinin kalıcı kaydı; arayüz de doğrudan bunu gösterir.
public struct JobRecord: Codable, Identifiable, Hashable, Sendable, KtCopy {
    public var id: String
    public var candidate: MediaCandidate
    public var options: DownloadOptions
    public var title: String
    public var qualityLabel: String
    public var state: JobState
    public var fraction: Double? = nil
    public var downloadedBytes: Int64 = 0
    public var totalBytes: Int64? = nil
    public var message: String = ""
    public var error: String? = nil
    public var errorKind: ErrorKind? = nil
    public var warnings: [String] = []
    public var savedPath: String? = nil
    public var savedLocation: String? = nil
    public var mimeType: String? = nil
    public var userPaused: Bool = false
    public var createdAtMs: Int64 = wallMs()
    public var notBeforeMs: Int64? = nil
    public var pageUrl: String? = nil
    public var speedBps: Int64 = 0

    public static let ACTIVE: Set<JobState> = [.Queued, .Preparing, .Downloading, .Merging, .Saving]
    public static let RUNNING: Set<JobState> = [.Preparing, .Downloading, .Merging, .Saving]
    public var isActive: Bool { Self.ACTIVE.contains(state) }
    public var isWaiting: Bool { state == .Queued || (state == .Paused && !userPaused) }

    /// Kalıcı kayıtta Cookie/Authorization başlıkları tutulmaz (süresi dolmuş kimlik bilgisi saklanmasın).
    public func sanitizedForDisk() -> JobRecord {
        var j = self
        j.candidate.headers = j.candidate.headers.filter { !["cookie", "authorization"].contains($0.key.lowercased()) }
        if (j.candidate.prefetchedManifest?.count ?? 0) >= 512 * 1024 { j.candidate.prefetchedManifest = nil }
        return j
    }
}

public enum EnqueueResult: Equatable { case added(String), duplicate }

/// Sıralı, kalıcı, iş parçacığı güvenli indirme kuyruğu.
public final class DownloadQueue: @unchecked Sendable {
    private let lock = NSLock()
    private var jobs: [JobRecord]

    public init(_ initial: [JobRecord] = []) { jobs = initial }

    private func sync<R>(_ f: () -> R) -> R { lock.lock(); defer { lock.unlock() }; return f() }

    public func snapshot() -> [JobRecord] { sync { jobs } }

    public func add(_ c: MediaCandidate, _ options: DownloadOptions = DownloadOptions(), notBeforeMs: Int64? = nil, pageUrl: String? = nil) -> EnqueueResult {
        sync {
            if jobs.contains(where: { ($0.isActive || $0.state == .Paused) && $0.candidate.url == c.url && $0.candidate.audioOnly == c.audioOnly && $0.options.trim == options.trim }) {
                return .duplicate
            }
            let id = Ids.short()
            jobs.append(JobRecord(id: id, candidate: c, options: options, title: c.title, qualityLabel: Labels.quality(c) + " · " + Labels.format(c),
                                  state: .Queued, message: notBeforeMs != nil ? "Zamanlandı" : "Sırada", notBeforeMs: notBeforeMs, pageUrl: pageUrl))
            return .added(id)
        }
    }

    public func get(_ id: String) -> JobRecord? { sync { jobs.first { $0.id == id } } }

    @discardableResult public func update(_ id: String, _ f: (JobRecord) -> JobRecord) -> JobRecord? {
        sync {
            guard let i = jobs.firstIndex(where: { $0.id == id }) else { return nil }
            jobs[i] = f(jobs[i]); return jobs[i]
        }
    }

    /// Sıradaki iş (zamanı gelmiş ilk Queued); aynı anda en çok `maxConcurrent`. Yalnızca Wi-Fi'da mobil veride bekletir.
    public func next(onUnmeteredNetwork: Bool, wifiOnly: Bool, maxConcurrent: Int = 1, nowMs: Int64 = wallMs()) -> JobRecord? {
        sync {
            if jobs.countWhere({ JobRecord.RUNNING.contains($0.state) }) >= max(1, maxConcurrent) { return nil }
            if wifiOnly && !onUnmeteredNetwork {
                for i in jobs.indices where jobs[i].state == .Queued { jobs[i].state = .Paused; jobs[i].userPaused = false; jobs[i].message = "Wi-Fi bekleniyor" }
                return nil
            }
            for i in jobs.indices where jobs[i].state == .Paused && !jobs[i].userPaused { jobs[i].state = .Queued; jobs[i].message = "Sırada" }
            return jobs.first { $0.state == .Queued && ($0.notBeforeMs ?? 0) <= nowMs }
        }
    }

    public func nextScheduledAt(nowMs: Int64 = wallMs()) -> Int64? {
        sync { jobs.filter { $0.state == .Queued }.compactMap { $0.notBeforeMs }.filter { $0 > nowMs }.min() }
    }

    @discardableResult public func pause(_ id: String) -> JobRecord? {
        update(id) { j in (j.state == .Queued || JobRecord.RUNNING.contains(j.state) || j.state == .Paused) ? j.with { $0.state = .Paused; $0.userPaused = true; $0.message = "Duraklatıldı" } : j }
    }
    @discardableResult public func resume(_ id: String) -> JobRecord? {
        update(id) { j in (j.state == .Paused || j.state == .Failed) ? j.with { $0.state = .Queued; $0.userPaused = false; $0.error = nil; $0.errorKind = nil; $0.message = "Sırada" } : j }
    }
    @discardableResult public func cancel(_ id: String) -> JobRecord? {
        update(id) { j in (j.isActive || j.state == .Paused) ? j.with { $0.state = .Cancelled; $0.fraction = nil; $0.message = "İptal edildi" } : j }
    }
    @discardableResult public func remove(_ id: String) -> Bool {
        sync { let n = jobs.count; jobs.removeAll { $0.id == id && !JobRecord.RUNNING.contains($0.state) }; return jobs.count != n }
    }
    public func clearFinished() { sync { jobs.removeAll { $0.state == .Done || $0.state == .Cancelled } } }

    @discardableResult public func move(_ id: String, _ delta: Int) -> Bool {
        sync {
            guard let i = jobs.firstIndex(where: { $0.id == id }) else { return false }
            let j = i + delta
            if j < 0 || j >= jobs.count { return false }
            jobs.swapAt(i, j); return true
        }
    }

    /// Uygulama yeniden açıldığında yarıda kalan işler kaldığı yerden devam etmek üzere sıraya döner.
    public func restoreAfterRestart() {
        sync { for i in jobs.indices where JobRecord.RUNNING.contains(jobs[i].state) { jobs[i].state = .Queued; jobs[i].message = "Kaldığı yerden devam edecek" } }
    }

    /// Ağ geri geldiğinde ağ/zaman aşımı hatasıyla düşen işler yeniden sıraya alınır.
    @discardableResult public func requeueNetworkFailures() -> Int {
        sync {
            var n = 0
            for i in jobs.indices where jobs[i].state == .Failed && (jobs[i].errorKind == .Network || jobs[i].errorKind == .Timeout) {
                jobs[i].state = .Queued; jobs[i].error = nil; jobs[i].errorKind = nil; jobs[i].message = "Ağ geri geldi, yeniden deneniyor"; n += 1
            }
            return n
        }
    }

    public func encode() -> Data {
        let list = sync { jobs.map { $0.sanitizedForDisk() } }
        return (try? JSONEncoder().encode(QueueFile(v: 1, jobs: list))) ?? Data()
    }

    public static func decode(_ d: Data) -> DownloadQueue {
        guard let f = try? JSONDecoder().decode(QueueFile.self, from: d) else { return DownloadQueue() }
        return DownloadQueue(f.jobs)
    }

    struct QueueFile: Codable { let v: Int; let jobs: [JobRecord] }
}

public enum NextEpisodeMode: String, Codable, CaseIterable, Sendable {
    case Ask, Auto, Off
    public var label: String { switch self { case .Ask: return "Sor"; case .Auto: return "Otomatik indir"; case .Off: return "Kapalı" } }
}

/// Uygulama ayarları. Bilinmeyen/eksik alanlar varsayılana düşer (eski ayar dosyaları bozulmaz).
public struct AppSettings: Codable, Equatable, Sendable, KtCopy {
    public var preset: QualityPreset = .Ask
    public var mobilePreset: QualityPreset = .P720
    public var wifiOnly = false
    public var fileNameTemplate = FileNameTemplate.DEFAULT
    public var saveToPhotos = false
    public var adBlock = true
    public var autoRetryOnNetwork = true
    public var saveSubtitles = true
    public var preferredSubtitleLanguage = "tr"
    public var maxConcurrent = 2
    public var speedLimitKBps = 0
    public var nextEpisode: NextEpisodeMode = .Ask
    public var onlineSubtitles = true
    public var onlineNames = true
    public var seriesFolders = true
    public var clipboardWatch = true
    public var subdlKey = ""
    public var wyzieKey = ""
    public var autoSkipIntro = false
    public var volumeGuard = true
    public var rememberSiteVolume = true
    /// İndirme bitince oynatıcıya kendiliğinden geç (kapalıyken "Hazır · Oynat" çubuğu çıkar).
    public var autoPlayWhenDone = false
    /// Ses dili önceliği: "tr" Türkçe (dublaj) önce, "orig" orijinal/İngilizce önce, "any" fark etmez.
    public var audioPreference = "any"

    public init() {}

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let d = AppSettings()
        func v<T: Decodable>(_ k: CodingKeys, _ def: T) -> T {
            do { return try c.decodeIfPresent(T.self, forKey: k) ?? def } catch { return def }
        }
        preset = v(.preset, d.preset); mobilePreset = v(.mobilePreset, d.mobilePreset); wifiOnly = v(.wifiOnly, d.wifiOnly)
        let tpl: String = v(.fileNameTemplate, d.fileNameTemplate)
        fileNameTemplate = (tpl.isBlank || tpl == FileNameTemplate.LEGACY_DEFAULT) ? d.fileNameTemplate : tpl
        saveToPhotos = v(.saveToPhotos, d.saveToPhotos); adBlock = v(.adBlock, d.adBlock); autoRetryOnNetwork = v(.autoRetryOnNetwork, d.autoRetryOnNetwork)
        saveSubtitles = v(.saveSubtitles, d.saveSubtitles); preferredSubtitleLanguage = v(.preferredSubtitleLanguage, d.preferredSubtitleLanguage)
        maxConcurrent = (v(.maxConcurrent, d.maxConcurrent) as Int).clamped(1, 3); speedLimitKBps = max(0, v(.speedLimitKBps, d.speedLimitKBps))
        nextEpisode = v(.nextEpisode, d.nextEpisode); onlineSubtitles = v(.onlineSubtitles, d.onlineSubtitles); onlineNames = v(.onlineNames, d.onlineNames)
        seriesFolders = v(.seriesFolders, d.seriesFolders); clipboardWatch = v(.clipboardWatch, d.clipboardWatch)
        subdlKey = v(.subdlKey, d.subdlKey); wyzieKey = v(.wyzieKey, d.wyzieKey); autoSkipIntro = v(.autoSkipIntro, d.autoSkipIntro)
        volumeGuard = v(.volumeGuard, d.volumeGuard); rememberSiteVolume = v(.rememberSiteVolume, d.rememberSiteVolume)
        autoPlayWhenDone = v(.autoPlayWhenDone, d.autoPlayWhenDone)
        audioPreference = v(.audioPreference, d.audioPreference)
    }

    public func encode() -> Data { (try? JSONEncoder().encode(self)) ?? Data() }
    public static func decode(_ d: Data?) -> AppSettings { d.flatMap { try? JSONDecoder().decode(AppSettings.self, from: $0) } ?? AppSettings() }
}

public struct BrowserTab: Codable, Hashable, Identifiable, Sendable { public var id: String; public var url: String; public var title: String = "" }
public struct PageRef: Codable, Hashable, Sendable { public var url: String; public var title: String; public var timeMs: Int64 = wallMs() }

/// Sekmeler, yer imleri ve geçmiş.
public final class BrowserStore: @unchecked Sendable {
    public static let MAX_TABS = 8
    public static let MAX_HISTORY = 300
    private let lock = NSLock()
    private var tabsList: [BrowserTab]
    public private(set) var activeId: String?
    private var bookmarksList: [PageRef]
    private var historyList: [PageRef]

    public init(tabs: [BrowserTab] = [], activeId: String? = nil, bookmarks: [PageRef] = [], history: [PageRef] = []) {
        tabsList = tabs; self.activeId = activeId ?? tabs.first?.id; bookmarksList = bookmarks; historyList = history
    }
    private func sync<R>(_ f: () -> R) -> R { lock.lock(); defer { lock.unlock() }; return f() }

    public func tabs() -> [BrowserTab] { sync { tabsList } }
    public func bookmarks() -> [PageRef] { sync { bookmarksList } }
    public func history() -> [PageRef] { sync { historyList } }
    public func active() -> BrowserTab? { sync { tabsList.first { $0.id == activeId } } }

    @discardableResult public func openTab(_ url: String) -> BrowserTab {
        sync {
            if tabsList.count >= Self.MAX_TABS { tabsList.removeFirst() }
            let t = BrowserTab(id: Ids.short(), url: url); tabsList.append(t); activeId = t.id; return t
        }
    }
    public func select(_ id: String) { sync { if tabsList.contains(where: { $0.id == id }) { activeId = id } } }
    public func closeTab(_ id: String) {
        sync {
            guard let i = tabsList.firstIndex(where: { $0.id == id }) else { return }
            tabsList.remove(at: i)
            if activeId == id { activeId = tabsList[safe: max(0, i - 1)]?.id }
        }
    }
    public func updateTab(_ id: String, _ url: String, _ title: String?) {
        sync { if let i = tabsList.firstIndex(where: { $0.id == id }) { tabsList[i].url = url; if let title { tabsList[i].title = title } } }
    }
    public func recordVisit(_ url: String, _ title: String) {
        sync {
            guard url.hasPrefix("http") else { return }
            if historyList.first?.url == url { historyList[0].title = title.ifBlank(historyList[0].title); historyList[0].timeMs = wallMs(); return }
            historyList.insert(PageRef(url: url, title: title), at: 0)
            while historyList.count > Self.MAX_HISTORY { historyList.removeLast() }
        }
    }
    public func clearHistory() { sync { historyList.removeAll() } }
    /// true: eklendi, false: kaldırıldı.
    @discardableResult public func toggleBookmark(_ url: String, _ title: String) -> Bool {
        sync {
            if let i = bookmarksList.firstIndex(where: { $0.url == url }) { bookmarksList.remove(at: i); return false }
            bookmarksList.insert(PageRef(url: url, title: title), at: 0); return true
        }
    }
    public func isBookmarked(_ url: String) -> Bool { sync { bookmarksList.contains { $0.url == url } } }

    struct File: Codable { let tabs: [BrowserTab]; let active: String?; let bookmarks: [PageRef]; let history: [PageRef] }
    public func encode() -> Data { sync { (try? JSONEncoder().encode(File(tabs: tabsList, active: activeId, bookmarks: bookmarksList, history: historyList))) ?? Data() } }
    public static func decode(_ d: Data?) -> BrowserStore {
        guard let d, let f = try? JSONDecoder().decode(File.self, from: d) else { return BrowserStore() }
        return BrowserStore(tabs: f.tabs, activeId: f.active, bookmarks: f.bookmarks, history: f.history)
    }
}
