import SwiftUI
import BackgroundTasks
import VideoFetcherCore

@main
struct VideoFetcherApp: App {
    @Environment(\.scenePhase) private var phase
    @StateObject private var app = AppModel.shared

    init() {
        // Uygulama kapalıyken zamanlanan / yarım kalan indirmeleri sürdürmek için arka plan işi.
        BGTaskScheduler.shared.register(forTaskWithIdentifier: DownloadCoordinator.bgTaskId, using: nil) { task in
            guard let t = task as? BGProcessingTask else { task.setTaskCompleted(success: false); return }
            Task { @MainActor in DownloadCoordinator.shared.drainFromBackground(t) }
        }
        Notifier.requestPermission()
        Task { await BrowserController.prepareRules() }
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(app)
                .onOpenURL { handle($0) }
        }
        .onChange(of: phase) { p in
            switch p {
            case .active:
                DownloadCoordinator.shared.onAppForeground()
                app.checkClipboard()
                app.refreshLibrary()
            case .background:
                Vault.shared.lock()
                KeychainBackup.flushAll()
                if DownloadCoordinator.shared.jobs.contains(where: { $0.isActive }) {
                    DownloadCoordinator.shared.scheduleBackgroundResume(earliest: Date(timeIntervalSinceNow: 60))
                    // Arka planda iOS indirmeyi yavaşlatır ve ~30 sn sonra durdurur: kullanıcıyı hemen geri çağır.
                    Notifier.post(title: "İndirme sürüyor", body: "Tam hızda bitmesi için VideoFetcher'ı açık tutun. Arka planda iOS indirmeyi kısa sürede durdurur.")
                }
            default: break
            }
        }
    }

    /// videofetcher://add?url=… (Paylaş uzantısı), http(s) bağlantıları ve "Birlikte aç" ile gelen dosyalar.
    private func handle(_ url: URL) {
        if url.scheme == "videofetcher" {
            let q = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "url" }?.value
            app.onSharedText(q)
        } else if url.isFileURL {
            importFile(url)
        } else if url.scheme?.hasPrefix("http") == true {
            app.openUrl(url.absoluteString)
        }
    }

    /// Dışarıdan açılan video/altyazı kitaplığa kopyalanır.
    private func importFile(_ url: URL) {
        let ok = url.startAccessingSecurityScopedResource()
        defer { if ok { url.stopAccessingSecurityScopedResource() } }
        let isSub = ["srt", "vtt"].contains(url.pathExtension.lowercased())
        let dir = isSub ? Paths.subtitles : Paths.videos
        let dest = dir.appendingPathComponent(FileNames.uniqueName(url.lastPathComponent) { FileIO.exists(dir.appendingPathComponent($0)) })
        if (try? FileManager.default.copyItem(at: url, to: dest)) != nil {
            app.message = "İçe aktarıldı: \(dest.lastPathComponent)"
            app.refreshLibrary()
            app.tab = .files
        }
    }
}
