import Foundation
import VideoFetcherCore

/// Kitaplıktaki bir dosya.
struct LibraryItem: Identifiable, Hashable {
    let url: URL
    let name: String
    let size: Int64
    let modified: Date
    let isAudio: Bool
    var id: String { url.path }
    var relative: String { Paths.relative(url) }
    var sidecarSrt: URL? {
        let srt = url.deletingPathExtension().appendingPathExtension("srt")
        return FileIO.isFile(srt) ? srt : nil
    }
}

/// Kitaplık taraması (Belgeler/VideoFetcher altındaki tüm medya, alt klasörler dahil).
enum LibraryStore {
    static let videoExt: Set<String> = ["mp4", "m4v", "mov", "webm", "mkv", "ts"]
    static let audioExt: Set<String> = ["m4a", "mp3", "aac"]

    static func scan() -> [LibraryItem] {
        var out: [LibraryItem] = []
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey, .isRegularFileKey]
        guard let en = FileManager.default.enumerator(at: Paths.library, includingPropertiesForKeys: keys, options: [.skipsHiddenFiles]) else { return [] }
        for case let u as URL in en {
            let ext = u.pathExtension.lowercased()
            guard videoExt.contains(ext) || audioExt.contains(ext) else { continue }
            let rv = try? u.resourceValues(forKeys: Set(keys))
            guard rv?.isRegularFile == true else { continue }
            out.append(LibraryItem(url: u, name: u.lastPathComponent, size: Int64(rv?.fileSize ?? 0), modified: rv?.contentModificationDate ?? .distantPast, isAudio: audioExt.contains(ext)))
        }
        return out.sorted { $0.modified > $1.modified }
    }
}

/// Kaldığı yerden devam, izlendi işareti ve video başına altyazı kaydırması (Android `PlaybackStore`).
final class PlaybackStore: @unchecked Sendable {
    static let shared = PlaybackStore()
    struct Rec: Codable { var posMs: Int64 = 0; var durMs: Int64 = 0; var subOffsetMs: Int64 = 0; var watchedAt: Double? = nil }
    private var map: [String: Rec] = [:]
    private let lock = NSLock()

    private init() {
        if let d = StateFile.read("playback.json"), let m = try? JSONDecoder().decode([String: Rec].self, from: d) { map = m }
    }
    private func persist() { if let d = try? JSONEncoder().encode(map) { StateFile.write("playback.json", d) } }
    private func key(_ u: URL) -> String { Paths.relative(u) }

    func get(_ u: URL) -> Rec { lock.lock(); defer { lock.unlock() }; return map[key(u)] ?? Rec() }
    func setPosition(_ u: URL, _ pos: Int64, _ dur: Int64) {
        lock.lock()
        var r = map[key(u)] ?? Rec()
        r.posMs = pos; r.durMs = dur
        if dur > 0 && Double(pos) >= Double(dur) * 0.9 { r.watchedAt = Date().timeIntervalSince1970; r.posMs = 0 }
        map[key(u)] = r
        lock.unlock(); persist()
    }
    func setSubtitleOffset(_ u: URL, _ ms: Int64) { lock.lock(); var r = map[key(u)] ?? Rec(); r.subOffsetMs = ms; map[key(u)] = r; lock.unlock(); persist() }
    func watched(_ u: URL) -> Bool { get(u).watchedAt != nil }
    func forget(_ u: URL) { lock.lock(); map.removeValue(forKey: key(u)); lock.unlock(); persist() }
}
