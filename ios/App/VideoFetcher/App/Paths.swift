import Foundation
import VideoFetcherCore

/// Uygulamanın klasörleri.
/// - Kitaplık: Belgeler/VideoFetcher (Dosyalar uygulamasında "iPhone'umda › VideoFetcher" olarak görünür)
/// - Çalışma: Application Support/work/<iş> (yarım indirmeler, devam durumu; yedeklenmez)
/// - Durum: Application Support (queue.json, settings.json, browser.json, skips.json, fp/)
enum Paths {
    static let fm = FileManager.default

    static var documents: URL { fm.urls(for: .documentDirectory, in: .userDomainMask)[0] }
    static var library: URL { let u = documents.appendingPathComponent("VideoFetcher", isDirectory: true); FileIO.mkdirs(u); return u }
    static var videos: URL { let u = library.appendingPathComponent("Videolar", isDirectory: true); FileIO.mkdirs(u); return u }
    static var music: URL { let u = library.appendingPathComponent("Müzik", isDirectory: true); FileIO.mkdirs(u); return u }
    static var subtitles: URL { let u = library.appendingPathComponent("Altyazılar", isDirectory: true); FileIO.mkdirs(u); return u }

    static var support: URL {
        var u = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("VideoFetcher", isDirectory: true)
        FileIO.mkdirs(u)
        var rv = URLResourceValues(); rv.isExcludedFromBackup = true
        try? u.setResourceValues(rv)
        return u
    }
    static var work: URL { let u = support.appendingPathComponent("work", isDirectory: true); FileIO.mkdirs(u); return u }
    static func workDir(_ jobId: String) -> URL { work.appendingPathComponent(jobId, isDirectory: true) }
    static var vault: URL { let u = support.appendingPathComponent("vault", isDirectory: true); FileIO.mkdirs(u); return u }
    static var vaultOpened: URL { let u = fm.temporaryDirectory.appendingPathComponent("vault-open", isDirectory: true); FileIO.mkdirs(u); return u }
    static var fingerprints: URL { let u = support.appendingPathComponent("fp", isDirectory: true); FileIO.mkdirs(u); return u }
    static func state(_ name: String) -> URL { support.appendingPathComponent(name) }

    /// Kitaplıktaki göreli yol ("Videolar/Dizi/Sezon 01/Ad.mp4").
    static func relative(_ u: URL) -> String {
        let base = library.standardizedFileURL.path
        let p = u.standardizedFileURL.path
        return p.hasPrefix(base) ? String(p.dropFirst(base.count)).trimStart("/") : u.lastPathComponent
    }
}

/// Küçük JSON dosya deposu (atomik yazma).
enum StateFile {
    static func read(_ name: String) -> Data? { try? Data(contentsOf: Paths.state(name)) }
    static func write(_ name: String, _ d: Data) { try? d.write(to: Paths.state(name), options: .atomic) }
}
