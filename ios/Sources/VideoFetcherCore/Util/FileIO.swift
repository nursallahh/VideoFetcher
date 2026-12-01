import Foundation

/// Dosya yardımcıları (Java `File` benzeri).
public enum FileIO {
    public static var fm: FileManager { FileManager.default }

    public static func exists(_ u: URL) -> Bool { fm.fileExists(atPath: u.path) }
    public static func isFile(_ u: URL) -> Bool {
        var dir: ObjCBool = false
        return fm.fileExists(atPath: u.path, isDirectory: &dir) && !dir.boolValue
    }
    public static func size(_ u: URL) -> Int64 {
        guard let a = try? fm.attributesOfItem(atPath: u.path) else { return 0 }
        if let n = a[.size] as? NSNumber { return n.int64Value }
        if let n = a[.size] as? UInt64 { return Int64(n) }
        if let n = a[.size] as? Int64 { return n }
        if let n = a[.size] as? Int { return Int64(n) }
        return 0
    }
    public static func delete(_ u: URL) { try? fm.removeItem(at: u) }
    public static func mkdirs(_ u: URL) { try? fm.createDirectory(at: u, withIntermediateDirectories: true) }

    /// `from` → `to` (hedef varsa üzerine yazar).
    @discardableResult public static func rename(_ from: URL, _ to: URL) -> Bool {
        if exists(to) { delete(to) }
        do { try fm.moveItem(at: from, to: to); return true } catch { return false }
    }

    public static func readHead(_ u: URL, _ n: Int) -> [UInt8] {
        guard let h = try? FileHandle(forReadingFrom: u) else { return [] }
        defer { try? h.close() }
        return [UInt8]((try? h.read(upToCount: n)) ?? Data())
    }

    public static func readRange(_ u: URL, _ offset: Int64, _ n: Int) -> Data {
        guard let h = try? FileHandle(forReadingFrom: u) else { return Data() }
        defer { try? h.close() }
        try? h.seek(toOffset: UInt64(offset))
        return (try? h.read(upToCount: n)) ?? Data()
    }

    public static func writeText(_ u: URL, _ s: String) throws { try Data(s.utf8).write(to: u, options: .atomic) }
    public static func readText(_ u: URL) -> String? { (try? Data(contentsOf: u)).map { String(decoding: $0, as: UTF8.self) } }

    /// Boş dosya oluşturur ya da var olanı açar.
    public static func openForWriting(_ u: URL, truncate: Bool) throws -> FileHandle {
        if truncate || !exists(u) { fm.createFile(atPath: u.path, contents: nil) }
        return try FileHandle(forWritingTo: u)
    }

    /// Dosya uzunluğunu ayarlar (paralel indirmede yer ayırma).
    public static func setLength(_ u: URL, _ len: Int64) throws {
        if !exists(u) { fm.createFile(atPath: u.path, contents: nil) }
        let h = try FileHandle(forWritingTo: u)
        defer { try? h.close() }
        try h.truncate(atOffset: UInt64(len))
    }

    public static func freeSpace(_ dir: URL) -> Int64 {
        #if os(iOS) || os(macOS)
        if let v = try? dir.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage { return v }
        #endif
        if let a = try? fm.attributesOfFileSystem(forPath: dir.path), let n = a[.systemFreeSize] as? NSNumber { return n.int64Value }
        return -1
    }

    public static func listFiles(_ dir: URL) -> [URL] {
        (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
    }
}

/// Büyük-sonlu ikili yazıcı (MP4 kutuları için).
public struct ByteWriter {
    public var bytes: [UInt8] = []
    public init() {}
    public mutating func u8(_ v: Int) { bytes.append(UInt8(truncatingIfNeeded: v)) }
    public mutating func u16(_ v: Int) { bytes.append(UInt8(truncatingIfNeeded: v >> 8)); bytes.append(UInt8(truncatingIfNeeded: v)) }
    public mutating func u32(_ v: Int) { for s in stride(from: 24, through: 0, by: -8) { bytes.append(UInt8(truncatingIfNeeded: v >> s)) } }
    public mutating func u32(_ v: UInt32) { u32(Int(v)) }
    public mutating func u64(_ v: Int64) { for s in stride(from: 56, through: 0, by: -8) { bytes.append(UInt8(truncatingIfNeeded: v >> Int64(s))) } }
    public mutating func str(_ s: String) { bytes.append(contentsOf: Array(s.utf8)) }
    public mutating func put(_ b: [UInt8]) { bytes.append(contentsOf: b) }
    public mutating func zeros(_ n: Int) { bytes.append(contentsOf: [UInt8](repeating: 0, count: n)) }

    public static func box(_ type: String, _ body: [UInt8]) -> [UInt8] {
        var w = ByteWriter(); w.u32(body.count + 8); w.str(type); w.put(body); return w.bytes
    }
    public static func box(_ type: String, _ f: (inout ByteWriter) -> Void) -> [UInt8] {
        var b = ByteWriter(); f(&b); return box(type, b.bytes)
    }
    public static func full(_ type: String, _ version: Int, _ flags: Int, _ f: (inout ByteWriter) -> Void) -> [UInt8] {
        var b = ByteWriter(); b.u32((version << 24) | flags); f(&b); return box(type, b.bytes)
    }
}

/// Büyük-sonlu okuma yardımcıları.
@inline(__always) func be32(_ a: [UInt8], _ i: Int) -> Int64 {
    (Int64(a[i]) << 24) | (Int64(a[i + 1]) << 16) | (Int64(a[i + 2]) << 8) | Int64(a[i + 3])
}
@inline(__always) func be32s(_ a: [UInt8], _ i: Int) -> Int32 { Int32(truncatingIfNeeded: be32(a, i)) }
@inline(__always) func be64(_ a: [UInt8], _ i: Int) -> Int64 {
    var v: Int64 = 0
    for k in 0..<8 { v = (v << 8) | Int64(a[i + k]) }
    return v
}
@inline(__always) func putBe32(_ a: inout [UInt8], _ i: Int, _ v: Int64) {
    a[i] = UInt8(truncatingIfNeeded: v >> 24); a[i + 1] = UInt8(truncatingIfNeeded: v >> 16)
    a[i + 2] = UInt8(truncatingIfNeeded: v >> 8); a[i + 3] = UInt8(truncatingIfNeeded: v)
}
@inline(__always) func putBe64(_ a: inout [UInt8], _ i: Int, _ v: Int64) {
    for k in 0..<8 { a[i + k] = UInt8(truncatingIfNeeded: v >> Int64(56 - 8 * k)) }
}
func ascii(_ a: [UInt8], _ i: Int, _ n: Int) -> String { String(decoding: a[i..<(i + n)], as: UTF8.self) }
