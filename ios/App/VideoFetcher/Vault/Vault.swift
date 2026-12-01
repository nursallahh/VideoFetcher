import Foundation
import CryptoKit
import LocalAuthentication
import Security
import VideoFetcherCore

/// Şifreli kasa (Android `VaultRepository` karşılığı):
/// - AES-256-GCM, 1 MB'lık parçalar hâlinde (büyük videolar belleğe sığmak zorunda değil).
/// - Anahtar Anahtar Zinciri'nde, yalnızca bu cihazda ve Face ID / Touch ID / cihaz parolasıyla okunabilir.
/// - Dosya adları da şifreli (index.vfv); uygulama arka plana geçince kasa kilitlenir ve açılmış kopyalar silinir.
/// - Uygulama silinirse kasadaki dosyalar da kaybolur (anahtar cihazdan çıkarılamaz).
struct VaultItem: Codable, Identifiable, Hashable {
    var id: String
    var name: String
    var size: Int64
    var addedAt: Double
}

@MainActor final class Vault: ObservableObject {
    static let shared = Vault()
    @Published private(set) var unlocked = false
    @Published private(set) var items: [VaultItem] = []
    private var key: SymmetricKey?
    private static let keyTag = "io.github.nursallahh.videofetcher.vaultkey"

    /// Biyometri ya da parola ile açar.
    func unlock() async -> String? {
        let ctx = LAContext()
        ctx.localizedReason = "Şifreli kasayı aç"
        var err: NSError?
        guard ctx.canEvaluatePolicy(.deviceOwnerAuthentication, error: &err) else {
            return "Kasa için cihazda parola / Face ID ayarlı olmalı."
        }
        do {
            let ok = try await ctx.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "Şifreli kasayı aç")
            guard ok else { return "Kimlik doğrulanamadı." }
            key = try Self.loadOrCreateKey(ctx)
            unlocked = true
            items = loadIndex()
            return nil
        } catch {
            return "Kasa açılamadı: \(error.localizedDescription)"
        }
    }

    func lock() {
        key = nil; unlocked = false; items = []
        for f in FileIO.listFiles(Paths.vaultOpened) { FileIO.delete(f) }
    }

    private static func loadOrCreateKey(_ ctx: LAContext) throws -> SymmetricKey {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: keyTag, kSecReturnData as String: true,
            kSecUseAuthenticationContext as String: ctx,
        ]
        var out: CFTypeRef?
        let st = SecItemCopyMatching(query as CFDictionary, &out)
        if st == errSecSuccess, let d = out as? Data { return SymmetricKey(data: d) }
        guard st == errSecItemNotFound else { throw NSError(domain: "Vault", code: Int(st)) }
        let k = SymmetricKey(size: .bits256)
        var acErr: Unmanaged<CFError>?
        guard let ac = SecAccessControlCreateWithFlags(nil, kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly, .userPresence, &acErr) else {
            throw acErr!.takeRetainedValue() as Error
        }
        let add: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: keyTag,
            kSecValueData as String: k.withUnsafeBytes { Data($0) }, kSecAttrAccessControl as String: ac,
            kSecUseAuthenticationContext as String: ctx,
        ]
        let s2 = SecItemAdd(add as CFDictionary, nil)
        guard s2 == errSecSuccess else { throw NSError(domain: "Vault", code: Int(s2)) }
        return k
    }

    // MARK: Dizin

    private var indexFile: URL { Paths.vault.appendingPathComponent("index.vfv") }
    private func loadIndex() -> [VaultItem] {
        guard let key, let d = try? Data(contentsOf: indexFile), let box = try? AES.GCM.SealedBox(combined: d),
              let plain = try? AES.GCM.open(box, using: key), let list = try? JSONDecoder().decode([VaultItem].self, from: plain) else { return [] }
        return list.sorted { $0.addedAt > $1.addedAt }
    }
    private func saveIndex() {
        guard let key, let d = try? JSONEncoder().encode(items), let box = try? AES.GCM.seal(d, using: key), let c = box.combined else { return }
        try? c.write(to: indexFile, options: .atomic)
    }

    // MARK: İşlemler

    /// Dosyayı kasaya taşır (şifreleyip orijinali siler).
    func add(_ file: URL) async throws {
        guard let key else { throw DownloadError(.Storage, "Kasa kilitli.") }
        let id = UUID().uuidString
        let dest = Paths.vault.appendingPathComponent(id + ".bin")
        try await Task.detached(priority: .userInitiated) { try Self.encrypt(file, dest, key) }.value
        items.insert(VaultItem(id: id, name: file.lastPathComponent, size: FileIO.size(file), addedAt: Date().timeIntervalSince1970), at: 0)
        saveIndex()
        FileIO.delete(file)
        let srt = file.deletingPathExtension().appendingPathExtension("srt")
        if FileIO.isFile(srt) { FileIO.delete(srt) }
    }

    /// Geçici olarak açar (oynatma/paylaşma için); kasa kilitlenince silinir.
    func open(_ item: VaultItem) async throws -> URL {
        guard let key else { throw DownloadError(.Storage, "Kasa kilitli.") }
        let out = Paths.vaultOpened.appendingPathComponent(FileNames.sanitize(item.name))
        if FileIO.isFile(out) && FileIO.size(out) == item.size { return out }
        let src = Paths.vault.appendingPathComponent(item.id + ".bin")
        try await Task.detached(priority: .userInitiated) { try Self.decrypt(src, out, key) }.value
        return out
    }

    /// Kasadan çıkarıp kitaplığa geri koyar.
    func export(_ item: VaultItem) async throws -> URL {
        let opened = try await open(item)
        let dest = Paths.videos.appendingPathComponent(FileNames.uniqueName(FileNames.sanitize(item.name)) { FileIO.exists(Paths.videos.appendingPathComponent($0)) })
        try FileManager.default.moveItem(at: opened, to: dest)
        delete(item)
        return dest
    }

    func delete(_ item: VaultItem) {
        FileIO.delete(Paths.vault.appendingPathComponent(item.id + ".bin"))
        items.removeAll { $0.id == item.id }
        saveIndex()
    }

    nonisolated static func encrypt(_ src: URL, _ dest: URL, _ key: SymmetricKey) throws {
        let input = try FileHandle(forReadingFrom: src)
        defer { try? input.close() }
        let out = try FileIO.openForWriting(dest, truncate: true)
        defer { try? out.close() }
        try out.write(contentsOf: Data(VaultFormat.magic))
        while let d = try input.read(upToCount: VaultFormat.chunk), !d.isEmpty {
            let box = try AES.GCM.seal(d, using: key)
            guard let c = box.combined else { throw DownloadError(.Storage, "Şifreleme hatası") }
            var len = ByteWriter(); len.u32(c.count)
            try out.write(contentsOf: Data(len.bytes)); try out.write(contentsOf: c)
        }
    }

    nonisolated static func decrypt(_ src: URL, _ dest: URL, _ key: SymmetricKey) throws {
        let input = try FileHandle(forReadingFrom: src)
        defer { try? input.close() }
        guard let head = try input.read(upToCount: 4), [UInt8](head) == VaultFormat.magic else { throw DownloadError(.Storage, "Kasa dosyası bozuk") }
        let out = try FileIO.openForWriting(dest, truncate: true)
        defer { try? out.close() }
        while let lb = try input.read(upToCount: 4), lb.count == 4 {
            let b = [UInt8](lb)
            let n = Int(b[0]) << 24 | Int(b[1]) << 16 | Int(b[2]) << 8 | Int(b[3])
            guard let c = try input.read(upToCount: n), c.count == n else { throw DownloadError(.Storage, "Kasa dosyası eksik") }
            try out.write(contentsOf: try AES.GCM.open(try AES.GCM.SealedBox(combined: c), using: key))
        }
    }
}

enum VaultFormat {
    static let magic: [UInt8] = Array("VFV1".utf8)
    static let chunk = 1 << 20
}
