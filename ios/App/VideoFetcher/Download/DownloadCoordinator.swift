import Foundation
import Network
import UIKit
import Photos
import UserNotifications
import BackgroundTasks
import VideoFetcherCore

/// Ağ durumu (NWPathMonitor): bağlı mı, ölçülmeyen (Wi-Fi/kablolu) ağ mı.
final class NetworkMonitor: ObservableObject, @unchecked Sendable {
    static let shared = NetworkMonitor()
    @Published private(set) var connected = true
    @Published private(set) var unmetered = true
    /// "Wi-Fi", "hücresel", "kablolu", "kısıtlı" (Düşük Veri Kipi) vb.
    private(set) var kind = "?"
    private let monitor = NWPathMonitor()
    var onChange: (() -> Void)?
    private init() {
        monitor.pathUpdateHandler = { [weak self] p in
            DispatchQueue.main.async {
                self?.connected = p.status == .satisfied
                self?.unmetered = p.status == .satisfied && !p.isExpensive && !p.isConstrained
                var k = p.usesInterfaceType(.wifi) ? "Wi-Fi" : p.usesInterfaceType(.cellular) ? "hücresel" : p.usesInterfaceType(.wiredEthernet) ? "kablolu" : "diğer"
                if p.isConstrained { k += " (Düşük Veri Kipi)" }
                if p.isExpensive && !p.usesInterfaceType(.cellular) { k += " (ölçülü)" }
                self?.kind = k
                self?.onChange?()
            }
        }
        monitor.start(queue: DispatchQueue(label: "vf.net"))
    }
}

/// Tanı için cihaz durumu.
struct DeviceInfo {
    let model: String, os: String, lowPower: Bool, thermal: ProcessInfo.ThermalState
    var hot: Bool { thermal == .serious || thermal == .critical }
    var describe: String {
        let t: String
        switch thermal { case .nominal: t = "normal"; case .fair: t = "ılık"; case .serious: t = "sıcak"; case .critical: t = "çok sıcak"; @unknown default: t = "?" }
        return "\(model) · iOS \(os) · Düşük Güç \(lowPower ? "açık" : "kapalı") · ısı \(t)"
    }
    static func current() -> DeviceInfo {
        var u = utsname(); uname(&u)
        let model = withUnsafeBytes(of: &u.machine) { b in String(decoding: b.prefix { $0 != 0 }, as: UTF8.self) }
        let v = ProcessInfo.processInfo.operatingSystemVersion
        return DeviceInfo(model: model, os: "\(v.majorVersion).\(v.minorVersion).\(v.patchVersion)",
                          lowPower: ProcessInfo.processInfo.isLowPowerModeEnabled, thermal: ProcessInfo.processInfo.thermalState)
    }
}

/// Uygulama ayarları (Application Support/settings.json).
@MainActor final class SettingsStore: ObservableObject {
    static let shared = SettingsStore()
    @Published var value: AppSettings { didSet { StateFile.write("settings.json", value.encode()); apply() } }
    private init() { value = AppSettings.decode(StateFile.read("settings.json")); apply() }
    func update(_ f: (inout AppSettings) -> Void) { var v = value; f(&v); value = v }
    private func apply() {
        OnlineSubtitles.keys = OnlineSubtitles.Keys(subdl: value.subdlKey.nilIfBlank, wyzie: value.wyzieKey.nilIfBlank)
        DownloadCoordinator.limiter.bytesPerSecond = Int64(value.speedLimitKBps) * 1024
    }
}

/// Uygulama ömrü boyunca yaşayan indirme yürütücüsü (Android `DownloadCoordinator` karşılığı).
/// - Sıra Application Support/queue.json'da; iş klasörleri work/<id>; duraklatılan iş kaldığı yerden sürer.
/// - Ağ gelince ağ/zaman aşımı hatalı işler yeniden sıraya girer; "Yalnızca Wi-Fi" mobil veride bekletir.
/// - Aynı anda en çok `maxConcurrent` iş; zamanlanmış işler zamanı gelince başlar.
/// - iOS arka planda uygulamaya yaklaşık 30 sn tanır: çalışan işler korunur, uygulama açılınca (ya da BGTask ile) devam eder.
@MainActor final class DownloadCoordinator: ObservableObject {
    static let shared = DownloadCoordinator()
    static let limiter = RateLimiter()
    static let bgTaskId = "io.github.nursallahh.videofetcher.resume"

    @Published private(set) var jobs: [JobRecord] = []
    /// Biten işler (sonraki bölüm sorusu için).
    var onFinished: ((JobRecord) -> Void)?
    /// Süresi dolan bağlantıyı tazeler: sayfa görünmez tarayıcıda yeniden açılıp akış yeniden yakalanır.
    var relinker: ((JobRecord) async -> MediaCandidate?)?

    let http: HttpFetcher
    private let queue: DownloadQueue
    private var running: [String: Task<Void, Never>] = [:]
    private var pausing = Set<String>()
    private var relinked = Set<String>()
    private var retries: [String: Int] = [:]
    /// İş başına indirme ayrıntıları (Kurgu › Ayrıntılar).
    private(set) var stats: [String: JobStats] = [:]
    private var timer: Task<Void, Never>?
    private var timerAt: Int64?
    private var bgTask: UIBackgroundTaskIdentifier = .invalid
    private var lastPublish: Int64 = 0
    private var lastPersist: Int64 = 0
    private let pipeline: DownloadPipeline
    private let rangeDl: RangeDownloader
    private let hlsDl: HlsSegmentDownloader

    private init() {
        let base = URLSessionFetcher()
        http = ThrottledFetcher(base, Self.limiter)
        // Hız önceliklidir: Android'deki üst sınırlar (doğrudan dosya 128, HLS 96 bağlantı) aynen kullanılır.
        rangeDl = RangeDownloader(http)
        hlsDl = HlsSegmentDownloader(http)
        pipeline = DownloadPipeline(http: http, remuxer: IOSRemuxer(), range: rangeDl, hls: hlsDl, processor: IOSVideoProcessor(),
                                    embedded: IOSEmbeddedSubtitles(), speech: IOSSpeechProbe())
        queue = StateFile.read("queue.json").map { DownloadQueue.decode($0) } ?? DownloadQueue()
        queue.restoreAfterRestart()
        cleanupOrphans()
        publish(persist: true)
        NetworkMonitor.shared.onChange = { [weak self] in Task { @MainActor in self?.onNetworkChange() } }
    }

    // MARK: Kullanıcı eylemleri

    @discardableResult
    func enqueue(_ c: MediaCandidate, _ options: DownloadOptions, toFront: Bool = false, notBeforeMs: Int64? = nil, pageUrl: String? = nil) -> EnqueueResult {
        let r = queue.add(c, options, notBeforeMs: notBeforeMs, pageUrl: pageUrl)
        if case .added(let id) = r, toFront {
            while true {
                let snap = queue.snapshot()
                guard let i = snap.firstIndex(where: { $0.id == id }), i > 0, !JobRecord.RUNNING.contains(snap[i - 1].state), queue.move(id, -1) else { break }
            }
        }
        publish(persist: true); kick()
        return r
    }

    func pause(_ id: String) {
        if let t = running[id] { pausing.insert(id); t.cancel() }
        queue.pause(id); publish(persist: true)
    }
    func resume(_ id: String) { queue.resume(id); publish(persist: true); kick() }
    func cancel(_ id: String) {
        pausing.remove(id)
        queue.cancel(id); publish(persist: true)
        if let t = running[id] { t.cancel() } else { FileIO.delete(Paths.workDir(id)) }
    }
    func remove(_ id: String) {
        if running[id] != nil { return }
        FileIO.delete(Paths.workDir(id)); queue.remove(id); publish(persist: true)
    }
    func move(_ id: String, _ d: Int) { if queue.move(id, d) { publish(persist: true) } }
    func pauseAll() { for j in queue.snapshot() where j.isActive { pause(j.id) } }
    func resumeAll() {
        for j in queue.snapshot() where j.state == .Paused || (j.state == .Failed && (j.errorKind == .Network || j.errorKind == .Timeout)) { queue.resume(j.id) }
        publish(persist: true); kick()
    }
    func clearFinished() {
        for j in queue.snapshot() where j.state == .Cancelled || j.state == .Done { FileIO.delete(Paths.workDir(j.id)) }
        queue.clearFinished(); publish(persist: true)
    }
    func onAppForeground() {
        if SettingsStore.shared.value.autoRetryOnNetwork { queue.requeueNetworkFailures() }
        kick()
    }

    // MARK: Yürütme

    func kick() { schedule() }

    private func onNetworkChange() {
        let net = NetworkMonitor.shared, s = SettingsStore.shared.value
        if net.connected && s.autoRetryOnNetwork && queue.requeueNetworkFailures() > 0 { publish(persist: true) }
        if s.wifiOnly && !net.unmetered {
            for j in queue.snapshot() where JobRecord.RUNNING.contains(j.state) {
                if let t = running[j.id] { pausing.insert(j.id); t.cancel() }
                queue.update(j.id) { $0.with { $0.state = .Paused; $0.userPaused = false; $0.message = "Wi-Fi bekleniyor" } }
            }
            publish(persist: true)
        }
        kick()
    }

    private func schedule() {
        let net = NetworkMonitor.shared, s = SettingsStore.shared.value
        while let next = queue.next(onUnmeteredNetwork: net.unmetered, wifiOnly: s.wifiOnly, maxConcurrent: s.maxConcurrent) {
            if !net.connected { queue.update(next.id) { $0.with { $0.message = "Bağlantı bekleniyor" } }; break }
            queue.update(next.id) { $0.with { $0.state = .Preparing; $0.message = "Hazırlanıyor"; $0.error = nil; $0.errorKind = nil } }
            let id = next.id
            running[id] = Task { [weak self] in
                await self?.execute(id)
                self?.running.removeValue(forKey: id)
                self?.updateBackgroundTask()
                self?.kick()
            }
        }
        updateBackgroundTask()
        armTimer()
        publish(persist: true)
    }

    private func armTimer() {
        let at = queue.nextScheduledAt()
        if at == timerAt { return }
        timerAt = at; timer?.cancel()
        guard let at else { return }
        timer = Task { [weak self] in
            try? await sleepMs(max(0, at - wallMs()))
            if Task.isCancelled { return }
            self?.timerAt = nil; self?.kick()
        }
        scheduleBackgroundResume(earliest: Date(timeIntervalSince1970: Double(at) / 1000))
    }

    /// Uygulama arka plana geçince çalışan işler için iOS'tan ek süre istenir; süre biterse işler duraklatılır (parçalar korunur).
    private func updateBackgroundTask() {
        let busy = !running.isEmpty
        // İndirme sürerken ekran kararmaz: iOS arka planda indirmeyi kısa sürede durdurduğu için uygulama önde kalmalı.
        UIApplication.shared.isIdleTimerDisabled = busy
        if busy && bgTask == .invalid {
            bgTask = UIApplication.shared.beginBackgroundTask(withName: "VideoFetcher indirme") { [weak self] in
                Task { @MainActor in self?.expireBackground() }
            }
        } else if !busy && bgTask != .invalid {
            UIApplication.shared.endBackgroundTask(bgTask); bgTask = .invalid
        }
    }

    private func expireBackground() {
        for (id, t) in running {
            pausing.insert(id); t.cancel()
            queue.update(id) { $0.with { $0.state = .Paused; $0.userPaused = false; $0.message = "Arka planda durdu; uygulama açılınca sürecek" } }
        }
        publish(persist: true)
        scheduleBackgroundResume(earliest: Date(timeIntervalSinceNow: 15 * 60))
        Notifier.post(title: "İndirme beklemede", body: "iOS arka planda süreyi sınırladı. VideoFetcher'ı açınca kaldığı yerden sürer.")
        if bgTask != .invalid { UIApplication.shared.endBackgroundTask(bgTask); bgTask = .invalid }
    }

    func scheduleBackgroundResume(earliest: Date) {
        let req = BGProcessingTaskRequest(identifier: Self.bgTaskId)
        req.requiresNetworkConnectivity = true
        req.earliestBeginDate = earliest
        try? BGTaskScheduler.shared.submit(req)
    }

    /// BGProcessingTask'tan çağrılır: sırayı yürütür; süre dolunca işler duraklatılır.
    func drainFromBackground(_ task: BGProcessingTask) {
        if SettingsStore.shared.value.autoRetryOnNetwork { queue.requeueNetworkFailures() }
        for j in queue.snapshot() where j.state == .Paused && !j.userPaused { queue.resume(j.id) }
        kick()
        let watcher = Task { [weak self] in
            while let self, !self.running.isEmpty || self.queue.next(onUnmeteredNetwork: true, wifiOnly: false, maxConcurrent: 99) != nil {
                try? await sleepMs(2_000)
                if Task.isCancelled { return }
            }
            task.setTaskCompleted(success: true)
        }
        task.expirationHandler = { [weak self] in
            watcher.cancel()
            Task { @MainActor in self?.expireBackground() }
            task.setTaskCompleted(success: false)
        }
    }

    private func execute(_ id: String) async {
        guard let job = queue.get(id) else { return }
        let workDir = Paths.workDir(id)
        let gate = EmitGate()
        do {
            let st = JobStats()
            stats[id] = st
            // Düşük güç kipi, ısınma ya da ölçülü/kısıtlı ağda az bağlantıyla başlanır (sonra verim artarsa çoğalır).
            let dev = DeviceInfo.current()
            let gentle = dev.lowPower || dev.hot || !NetworkMonitor.shared.unmetered
            hlsDl.defaultInitialChannels = gentle ? 12 : 48
            rangeDl.defaultInitialChannels = gentle ? 8 : 32
            st.note("Cihaz: \(dev.describe) · ağ: \(NetworkMonitor.shared.kind) · başlangıç \(gentle ? "az" : "çok") bağlantı")
            let result = try await pipeline.run(job.candidate, workDir, { [weak self] p in
                guard let speed = gate.shouldEmit(p) else { return }
                Task { @MainActor in
                    self?.queue.update(id) { j in j.with {
                        $0.state = p.state; $0.fraction = p.fraction ?? j.fraction
                        if p.downloadedBytes > 0 { $0.downloadedBytes = p.downloadedBytes }
                        if let t = p.totalBytes { $0.totalBytes = t }
                        if speed >= 0 { $0.speedBps = speed }
                        $0.message = p.message
                    } }
                    self?.publish(persist: false)
                }
            }, job.options, stats: st)
            queue.update(id) { $0.with { $0.state = .Saving; $0.fraction = nil; $0.message = "Kaydediliyor" } }
            publish(persist: true)
            let s = SettingsStore.shared.value
            let parsed = MediaNamer.parse(job.title)
            var nm = parsed
            if s.onlineNames { nm = await MediaNamer.refine(http, parsed) }
            let title = nm.display()
            let subDir = s.seriesFolders ? nm.folder() : nil
            let base = FileNameTemplate.render(s.fileNameTemplate, title: title, quality: FileNameTemplate.qualityTag(job.candidate),
                                               host: Urls.hostOf(job.candidate.masterUrl ?? job.candidate.url))
            var warnings = result.warnings
            let saved = try MediaSaver.save(result.file, "\(base).\(result.ext)", isAudio: result.mimeType.hasPrefix("audio"), subDir: subDir)
            if let srt = result.subtitleFile {
                let srtName = saved.deletingPathExtension().lastPathComponent + ".srt"
                if (try? MediaSaver.saveSidecar(srt, next: saved, name: srtName)) == nil { warnings.append("Altyazı dosyası kaydedilemedi.") }
            }
            if s.saveToPhotos && result.mimeType == "video/mp4" {
                if await MediaSaver.copyToPhotos(saved) == false { warnings.append("Fotoğraflar'a kaydedilemedi (izin verilmedi).") }
            }
            queue.update(id) { $0.with {
                $0.title = title; $0.state = .Done; $0.fraction = 1; $0.message = "Tamamlandı"; $0.warnings = warnings
                $0.savedPath = Paths.relative(saved); $0.savedLocation = "VideoFetcher/" + Paths.relative(saved).substringBeforeLast("/", "")
                $0.mimeType = result.mimeType; $0.totalBytes = FileIO.size(saved); $0.speedBps = 0
            } }
            FileIO.delete(workDir)
            retries.removeValue(forKey: id)
            publish(persist: true)
            Notifier.post(title: "İndirme tamamlandı", body: title)
            if result.mimeType.hasPrefix("video") { Task.detached(priority: .background) { await IntroAnalyzer.shared.analyze(saved) } }
            if let j = queue.get(id) { onFinished?(j) }
        } catch is CancellationError {
            handleCancel(id, workDir)
        } catch let e as DownloadError {
            if Task.isCancelled { handleCancel(id, workDir); return }
            let expired = e.kind == .NotFound || [401, 403, 408, 410].contains(e.httpCode ?? 0)
            if expired, let rl = relinker, job.pageUrl != nil, !relinked.contains(id) {
                relinked.insert(id)
                queue.update(id) { $0.with { $0.state = .Preparing; $0.message = "Bağlantının süresi dolmuş; sayfa yeniden açılıp video tazeleniyor…" } }
                publish(persist: false)
                if let fresh = await rl(job) {
                    FileIO.delete(workDir)
                    queue.update(id) { j in j.with {
                        var f = fresh; f.title = j.candidate.title; f.subtitles = (j.candidate.subtitles + fresh.subtitles).distinctBy { $0.url }
                        $0.candidate = f; $0.state = .Queued; $0.error = nil; $0.errorKind = nil; $0.message = "Bağlantı tazelendi, yeniden başlıyor"
                    } }
                } else {
                    queue.update(id) { $0.with { $0.state = .Failed; $0.error = e.message + " Sayfa yeniden açıldı ama video yeniden yakalanamadı; sayfayı açıp videoyu oynatın, sonra tekrar indirin."; $0.errorKind = e.kind; $0.message = "Hata" } }
                }
                publish(persist: true)
                return
            }
            queue.update(id) { $0.with { $0.state = .Failed; $0.error = e.message; $0.errorKind = e.kind; $0.message = "Hata"; $0.speedBps = 0 } }
            publish(persist: true)
            if (e.kind == .Network || e.kind == .Timeout) && SettingsStore.shared.value.autoRetryOnNetwork {
                let n = (retries[id] ?? 0) + 1; retries[id] = n
                if n <= 5 {
                    Task { [weak self] in
                        try? await sleepMs(min(Int64(n) * 15_000, 60_000))
                        guard let self, self.queue.get(id)?.state == .Failed else { return }
                        self.queue.resume(id); self.publish(persist: true); self.kick()
                    }
                }
            }
            Notifier.post(title: "İndirme başarısız", body: "\(job.title): \(e.message)")
        } catch {
            queue.update(id) { $0.with { $0.state = .Failed; $0.error = "Beklenmeyen hata: \(error.localizedDescription)"; $0.errorKind = .Storage; $0.message = "Hata" } }
            publish(persist: true)
        }
    }

    private func handleCancel(_ id: String, _ workDir: URL) {
        if pausing.remove(id) != nil {
            queue.update(id) { $0.state == .Paused ? $0 : $0.with { $0.state = .Paused; $0.userPaused = true; $0.message = "Duraklatıldı" } }
        } else {
            queue.update(id) { $0.with { $0.state = .Cancelled; $0.fraction = nil; $0.message = "İptal edildi" } }
            FileIO.delete(workDir)
        }
        queue.update(id) { $0.with { $0.speedBps = 0 } }
        publish(persist: true)
    }

    private func publish(persist: Bool) {
        let now = nowMs()
        jobs = queue.snapshot()
        lastPublish = now
        if persist || now - lastPersist > 2_000 { lastPersist = now; StateFile.write("queue.json", queue.encode()) }
    }

    /// Sırada olmayan iş klasörlerini siler.
    private func cleanupOrphans() {
        let ids = Set(queue.snapshot().map { $0.id })
        for d in FileIO.listFiles(Paths.work) where !ids.contains(d.lastPathComponent) { FileIO.delete(d) }
    }
}

/// İlerleme olaylarını seyreltir (saniyede en çok 4 yayın; durum değişiminde hemen) ve hızı ölçer. -1: hız bilinmiyor.
final class EmitGate: @unchecked Sendable {
    private let lock = NSLock()
    private var lastEmit: Int64 = 0, lastState: JobState? = nil, lastBytes: Int64 = 0, lastBytesAt = nowMs(), speed: Int64 = -1
    func shouldEmit(_ p: DownloadProgress) -> Int64? {
        lock.lock(); defer { lock.unlock() }
        let now = nowMs()
        guard p.state != lastState || now - lastEmit > 250 || (p.fraction ?? 0) >= 1 else { return nil }
        if now - lastBytesAt >= 1000 { speed = max(0, (p.downloadedBytes - lastBytes) * 1000 / max(1, now - lastBytesAt)); lastBytes = p.downloadedBytes; lastBytesAt = now }
        lastEmit = now; lastState = p.state
        return speed
    }
}

/// Dosyayı kitaplığa taşır: Belgeler/VideoFetcher/Videolar[/Dizi/Sezon 01]/Ad.mp4 (çakışmada "Ad (2).mp4").
enum MediaSaver {
    static func save(_ file: URL, _ name: String, isAudio: Bool, subDir: String?) throws -> URL {
        var dir = isAudio ? Paths.music : Paths.videos
        if let sd = subDir { for part in sd.components(separatedBy: "/") where !part.isBlank { dir = dir.appendingPathComponent(FileNames.sanitize(part), isDirectory: true) } }
        FileIO.mkdirs(dir)
        let unique = FileNames.uniqueName(FileNames.sanitize(name)) { FileIO.exists(dir.appendingPathComponent($0)) }
        let dest = dir.appendingPathComponent(unique)
        do { try FileManager.default.moveItem(at: file, to: dest) } catch {
            throw DownloadError(.Storage, "Dosya kaydedilemedi: \(error.localizedDescription)")
        }
        return dest
    }

    static func saveSidecar(_ srt: URL, next video: URL, name: String) throws {
        let dest = video.deletingLastPathComponent().appendingPathComponent(name)
        FileIO.delete(dest)
        try FileManager.default.copyItem(at: srt, to: dest)
    }

    static func copyToPhotos(_ file: URL) async -> Bool {
        let st = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard st == .authorized || st == .limited else { return false }
        do {
            try await PHPhotoLibrary.shared().performChanges { _ = PHAssetChangeRequest.creationRequestForAssetFromVideo(atFileURL: file) }
            return true
        } catch { return false }
    }
}

/// Yerel bildirimler (indirme bitti / başarısız / beklemede).
enum Notifier {
    static func requestPermission() { UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in } }
    static func post(title: String, body: String) {
        let c = UNMutableNotificationContent(); c.title = title; c.body = body; c.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil))
    }
}
