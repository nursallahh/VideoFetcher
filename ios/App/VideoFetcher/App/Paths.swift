import Foundation
import Security
import VideoFetcherCore

/// Uygulamanın klasörleri.
/// - Kitaplık: Belgeler/VideoFetcher (Dosyalar uygulamasında "iPhone'umda › VideoFetcher" olarak görünür)
/// - Çalışma: Application Support/work/<iş> (yarım indirmeler, devam durumu; yedeklenmez)
/// - Durum: Application Support (queue.json, settings.json, browser.json, skips.json, fp/)
enum Paths {
    static let fm = FileManager.default

    static var documents: URL { fm.urls(for: .documentDirectory, in: .userDomainMask)[0] }
    /// Uygulama içindeki kitaplık (uygulama silinince silinir).
    static var internalLibrary: URL { let u = documents.appendingPathComponent("VideoFetcher", isDirectory: true); FileIO.mkdirs(u); return u }
    /// Kitaplık: kullanıcı uygulama dışında bir kayıt klasörü seçtiyse orası (silip yükleyince dosyalar kalır), yoksa uygulama içi.
    static var library: URL { LibraryLocation.shared.url ?? internalLibrary }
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

/// Küçük JSON dosya deposu (atomik yazma). Ayarlar, yer imleri/geçmiş, izleme konumları, giriş bilgileri ve kayıt klasörü
/// ayrıca anahtar zincirine yedeklenir: anahtar zinciri uygulama silinip yeniden yüklenince de kalır, ilk açılışta geri yüklenir.
enum StateFile {
    static let backedUp: Set<String> = ["settings.json", "browser.json", "playback.json", "skips.json", "location.bin", "queue.json", "substyle.json"]

    static func read(_ name: String) -> Data? {
        if let d = try? Data(contentsOf: Paths.state(name)) { return d }
        guard backedUp.contains(name), let d = KeychainBackup.load(name) else { return nil }
        try? d.write(to: Paths.state(name), options: .atomic)
        return d
    }
    static func write(_ name: String, _ d: Data) {
        try? d.write(to: Paths.state(name), options: .atomic)
        if backedUp.contains(name) { KeychainBackup.schedule(name, d) }
    }
}

/// Anahtar zincirinde sıkıştırılmış durum yedeği (sık yazılan dosyalar 3 sn gecikmeyle, son hâliyle yazılır).
enum KeychainBackup {
    static let service = "io.github.nursallahh.videofetcher.state"
    static let maxBytes = 900 * 1024
    private static let lock = NSLock()
    private static var pending: [String: Data] = [:]
    private static var timers: [String: DispatchWorkItem] = [:]

    static func schedule(_ name: String, _ d: Data) {
        lock.lock(); defer { lock.unlock() }
        pending[name] = d
        timers[name]?.cancel()
        let w = DispatchWorkItem { flush(name) }
        timers[name] = w
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 3, execute: w)
    }

    static func flush(_ name: String) {
        lock.lock(); let d = pending.removeValue(forKey: name); timers.removeValue(forKey: name); lock.unlock()
        guard let d else { return }
        save(name, d)
    }
    /// Uygulama arka plana geçerken bekleyenler hemen yazılır.
    static func flushAll() {
        lock.lock(); let names = Array(pending.keys); lock.unlock()
        for n in names { flush(n) }
    }

    static func save(_ name: String, _ d: Data) {
        guard let z = try? (d as NSData).compressed(using: .zlib) as Data, z.count <= maxBytes else { return }
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: name]
        let attrs: [String: Any] = [kSecValueData as String: z, kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlock]
        if SecItemUpdate(q as CFDictionary, attrs as CFDictionary) == errSecItemNotFound {
            var add = q; for (k, v) in attrs { add[k] = v }
            SecItemAdd(add as CFDictionary, nil)
        }
    }

    static func load(_ name: String) -> Data? {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: name,
                                kSecReturnData as String: true, kSecMatchLimit as String: kSecMatchLimitOne]
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let z = out as? Data else { return nil }
        return try? (z as NSData).decompressed(using: .zlib) as Data
    }

    static func delete(_ name: String) {
        lock.lock(); pending.removeValue(forKey: name); timers.removeValue(forKey: name)?.cancel(); lock.unlock()
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: name]
        SecItemDelete(q as CFDictionary)
    }

    static func clear() {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service]
        SecItemDelete(q as CFDictionary)
    }
}

/// Uygulama dışındaki kayıt klasörü (Dosyalar'da "iPhone'umda", iCloud Drive vb.). Klasöre erişim izni, güvenlik kapsamlı
/// yer imi olarak saklanır (anahtar zinciri yedeğiyle); yeniden yüklemeden sonra çözülemezse kullanıcıdan klasör yeniden istenir.
final class LibraryLocation: ObservableObject, @unchecked Sendable {
    static let shared = LibraryLocation()
    private let lock = NSLock()
    private var _url: URL?
    private var accessing: URL?
    /// Yer imi var ama çözülemedi (yeniden yükleme sonrası): kullanıcı klasörü bir kez daha seçmeli.
    @Published private(set) var needsReauthorization = false
    @Published private(set) var displayName: String? = nil

    var url: URL? { lock.lock(); defer { lock.unlock() }; return _url }

    private init() { restore() }

    private func restore() {
        guard let d = StateFile.read("location.bin"), !d.isEmpty else { return }
        var stale = false
        guard let u = try? URL(resolvingBookmarkData: d, options: [], relativeTo: nil, bookmarkDataIsStale: &stale), u.startAccessingSecurityScopedResource() else {
            needsReauthorization = true
            return
        }
        activate(u)
        if stale, let nd = try? u.bookmarkData(options: [], includingResourceValuesForKeys: nil, relativeTo: nil) { StateFile.write("location.bin", nd) }
    }

    private func activate(_ folder: URL) {
        let lib = folder.appendingPathComponent("VideoFetcher", isDirectory: true)
        FileIO.mkdirs(lib)
        lock.lock(); accessing = folder; _url = lib; lock.unlock()
        let name = folder.lastPathComponent
        DispatchQueue.main.async { self.needsReauthorization = false; self.displayName = name }
    }

    /// Kullanıcının seçtiği klasörü kayıt yeri yapar; `moveExisting` ise uygulama içindeki dosyalar oraya taşınır.
    @discardableResult func choose(_ folder: URL, moveExisting: Bool) -> String? {
        guard folder.startAccessingSecurityScopedResource() else { return "Klasöre erişilemedi." }
        guard let d = try? folder.bookmarkData(options: [], includingResourceValuesForKeys: nil, relativeTo: nil) else { return "Klasör izni kaydedilemedi." }
        let old = url ?? Paths.internalLibrary
        if let prev = accessing, prev != folder { prev.stopAccessingSecurityScopedResource() }
        activate(folder)
        StateFile.write("location.bin", d)
        KeychainBackup.flush("location.bin")
        if moveExisting, let lib = url, old.standardizedFileURL != lib.standardizedFileURL { Self.merge(old, into: lib) }
        return nil
    }

    /// Uygulama içine geri döner (dosyalar taşınmaz).
    func reset() {
        lock.lock(); let prev = accessing; accessing = nil; _url = nil; lock.unlock()
        prev?.stopAccessingSecurityScopedResource()
        try? FileManager.default.removeItem(at: Paths.state("location.bin"))
        KeychainBackup.delete("location.bin")
        DispatchQueue.main.async { self.displayName = nil; self.needsReauthorization = false }
    }

    static func merge(_ from: URL, into to: URL) {
        let fm = FileManager.default
        guard let items = try? fm.contentsOfDirectory(at: from, includingPropertiesForKeys: [.isDirectoryKey]) else { return }
        for it in items {
            let dest = to.appendingPathComponent(it.lastPathComponent)
            var isDir: ObjCBool = false
            if fm.fileExists(atPath: dest.path, isDirectory: &isDir) {
                if isDir.boolValue { merge(it, into: dest); try? fm.removeItem(at: it) }
            } else {
                try? fm.moveItem(at: it, to: dest)
            }
        }
    }
}
