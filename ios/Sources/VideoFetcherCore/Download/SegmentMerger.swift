import Foundation

/// Segment birleştirme ve kap tespiti; segmentlerin önüne eklenmiş sahte resimleri (PNG/JPEG/GIF/BMP) atar.
public enum SegmentMerger {
    public enum Container: String, CaseIterable, Sendable {
        case Fmp4 = "mp4", Ts = "ts", Adts = "aac", Unknown = "bin"
        public var ext: String { rawValue }
    }

    private static let isoBoxes: Set<String> = ["ftyp", "styp", "sidx", "moof", "moov", "emsg", "prft"]

    private static func mediaStartsAt(_ d: [UInt8], _ n: Int, _ off: Int) -> Container? {
        if off < 0 || off + 8 > n { return nil }
        if d[off] == 0x47 {
            var more = 0, possible = 0
            for k in 1...2 where off + k * 188 < n { possible += 1; if d[off + k * 188] == 0x47 { more += 1 } }
            if more == possible { return .Ts }
        }
        let type = ascii(d, off + 4, 4)
        if isoBoxes.contains(type) {
            let size = be32(d, off)
            if size == 1 || size >= 8 { return .Fmp4 }
        }
        if d[off] == 0xFF && (d[off + 1] & 0xF6) == 0xF0 { return .Adts }
        if d[off] == 0x49 && d[off + 1] == 0x44 && d[off + 2] == 0x33 { return .Adts } // "ID3"
        return nil
    }

    /// Önündeki sahte resmi atlayarak gerçek medyanın başladığı yer ve kap türü.
    public static func payload(_ d: [UInt8], _ n: Int) -> (Int, Container)? {
        if let c = mediaStartsAt(d, n, 0) { return (0, c) }
        // PNG: imza + parçalar … IEND
        if n > 8 && d[0] == 0x89 && d[1] == 0x50 && d[2] == 0x4E && d[3] == 0x47 {
            var i = 8
            while i + 12 <= n {
                let len = be32(d, i); let type = ascii(d, i + 4, 4)
                if len < 0 || len > Int64(n) { break }
                i += 12 + Int(len)
                if type == "IEND" { if let c = mediaStartsAt(d, n, i) { return (i, c) }; break }
            }
        }
        let jpeg = n > 2 && d[0] == 0xFF && d[1] == 0xD8
        let gif = n > 6 && d[0] == 0x47 && d[1] == 0x49 && d[2] == 0x46
        if (jpeg || gif) && n > 10 {
            for i in 2..<(n - 8) {
                let endHere = jpeg ? (d[i] == 0xFF && d[i + 1] == 0xD9) : d[i] == 0x3B
                if endHere { let at = i + (jpeg ? 2 : 1); if let c = mediaStartsAt(d, n, at) { return (at, c) } }
            }
        }
        if n > 6 && d[0] == 0x42 && d[1] == 0x4D { // "BM"
            let size = Int(d[2]) | (Int(d[3]) << 8) | (Int(d[4]) << 16) | (Int(d[5]) << 24)
            if let c = mediaStartsAt(d, n, size) { return (size, c) }
        }
        let limit = n - 8
        if limit > 1 {
            for i in 1..<limit {
                if d[i] == 0x47 && i + 376 < n && d[i + 188] == 0x47 && d[i + 376] == 0x47 { return (i, .Ts) }
                let c4 = d[i + 4]
                if c4 == 0x6D || c4 == 0x66 || c4 == 0x73 { // m f s
                    let t = ascii(d, i + 4, 4)
                    if t == "ftyp" || t == "moof" || t == "styp" { return (i, .Fmp4) }
                }
            }
        }
        return nil
    }

    static let PROBE = 2 * 1024 * 1024

    public static func detect(_ first: URL) -> Container {
        let probe = FileIO.readHead(first, PROBE)
        if probe.count < 8 { return .Unknown }
        return payload(probe, probe.count)?.1 ?? .Unknown
    }

    public static func findMpegTsSyncOffset(_ data: [UInt8], _ length: Int) -> Int {
        if let p = payload(data, length), p.1 == .Ts { return p.0 }
        return 0
    }

    /// Kopyasız birleştirme: parçalar yerinde kalır; sıra ve başlangıç konumlarıyla `.vfcat` dizini yazılır.
    public static func writeIndex(_ files: [URL], _ outBase: URL) throws -> (URL, Container) {
        precondition(!files.isEmpty)
        let container = files.prefix(3).map { detect($0) }.first { $0 != .Unknown } ?? .Unknown
        let out = URL(fileURLWithPath: outBase.path + "." + container.ext + ".vfcat")
        var lines = ""
        for f in files {
            try Task.checkCancellation()
            let head = FileIO.readHead(f, PROBE)
            let off = (container != .Unknown && !head.isEmpty) ? (payload(head, head.count)?.0 ?? 0) : 0
            if off > 0 { JobStats.current?.fakeHeaders.increment() }
            lines += "\(f.path)\t\(off)\t\(FileIO.size(f) - Int64(off))\n"
        }
        try FileIO.writeText(out, lines)
        return (out, container)
    }

    /// Dizindeki parçaları gerçek tek dosyaya yazar.
    public static func materialize(_ index: URL, _ out: URL) throws {
        let h = try FileIO.openForWriting(out, truncate: true)
        defer { try? h.close() }
        for p in SegmentIndex.read(index) {
            guard let r = try? FileHandle(forReadingFrom: p.file) else { continue }
            defer { try? r.close() }
            try r.seek(toOffset: UInt64(p.offset))
            var left = p.length
            while left > 0 {
                let n = try withPool { () -> Int in
                    guard let d = try r.read(upToCount: Int(min(Int64(1 << 20), left))), !d.isEmpty else { return 0 }
                    try h.write(contentsOf: d); return d.count
                }
                if n == 0 { break }
                left -= Int64(n)
            }
        }
    }

    public static func merge(_ files: [URL], _ outBase: URL, progress: (Double) -> Void = { _ in }) throws -> (URL, Container) {
        precondition(!files.isEmpty)
        let container = files.prefix(3).map { detect($0) }.first { $0 != .Unknown } ?? .Unknown
        let out = URL(fileURLWithPath: outBase.path + "." + container.ext)
        let h = try FileIO.openForWriting(out, truncate: true)
        defer { try? h.close() }
        var lastTick: Int64 = 0
        for (fi, f) in files.enumerated() {
            try Task.checkCancellation()
            let now = nowMs()
            if now - lastTick > 500 { lastTick = now; progress(Double(fi) / Double(files.count)) }
            guard let r = try? FileHandle(forReadingFrom: f) else { continue }
            defer { try? r.close() }
            let first = [UInt8]((try r.read(upToCount: PROBE)) ?? Data())
            if first.isEmpty { continue }
            let off = container != .Unknown ? (payload(first, first.count)?.0 ?? 0) : 0
            if off > 0 { JobStats.current?.fakeHeaders.increment() }
            try h.write(contentsOf: Data(first[off...]))
            while try withPool({ () -> Bool in guard let d = try r.read(upToCount: 1 << 20), !d.isEmpty else { return false }; try h.write(contentsOf: d); return true }) {}
        }
        return (out, container)
    }
}

/// .vfcat dizini: her satır "yol<TAB>başlangıç<TAB>uzunluk".
public enum SegmentIndex {
    public struct Part { public let file: URL; public let offset: Int64; public let length: Int64 }
    public static func isIndex(_ f: URL) -> Bool { f.lastPathComponent.hasSuffix(".vfcat") }
    public static func read(_ index: URL) -> [Part] {
        (FileIO.readText(index) ?? "").kLines.filter { !$0.isBlank }.compactMap { l in
            let p = l.components(separatedBy: "\t")
            guard p.count == 3, let o = Int64(p[1]), let n = Int64(p[2]) else { return nil }
            return Part(file: URL(fileURLWithPath: p[0]), offset: o, length: n)
        }
    }
    public static func containerExt(_ index: URL) -> String { index.lastPathComponent.removingSuffix(".vfcat").substringAfterLast(".") }
}
