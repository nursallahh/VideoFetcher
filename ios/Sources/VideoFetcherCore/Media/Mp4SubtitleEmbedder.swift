import Foundation

/// Altyazıyı MP4'ün içine açılıp kapatılabilir iz olarak gömer (3GPP Timed Text / tx3g = ffmpeg "mov_text").
/// Video ve ses yeniden kodlanmaz. Parçalı MP4 (moof) desteklenmez: false döner, çağıran yanına .srt bırakır.
/// Ayrıca bölüm işaretleri (Nero chpl + QuickTime bölüm izi) yazar.
public enum Mp4SubtitleEmbedder {
    struct Box { let type: String; let start: Int64; let size: Int64; let header: Int }

    static func readBoxes(_ fh: FileHandle, _ from: Int64, _ to: Int64) throws -> [Box] {
        var out: [Box] = []
        var pos = from
        while pos + 8 <= to {
            try fh.seek(toOffset: UInt64(pos))
            let h = [UInt8](try fh.read(upToCount: 16) ?? Data())
            if h.count < 8 { break }
            var size = be32(h, 0) & 0xFFFFFFFF
            let type = ascii(h, 4, 4)
            var header = 8
            if size == 1 { if h.count < 16 { break }; size = be64(h, 8); header = 16 }
            else if size == 0 { size = to - pos }
            if size < Int64(header) || pos + size > to { break }
            out.append(Box(type: type, start: pos, size: size, header: header))
            pos += size
        }
        return out
    }

    static func fileLength(_ fh: FileHandle) throws -> Int64 { Int64(try fh.seekToEnd()) }

    /// `input` → `output` (kopyalayarak); başarılıysa true. `lang3`: ISO-639-2 ("tur", "eng").
    public static func embed(_ input: URL, _ output: URL, _ cues: [Subtitles.Cue], _ lang3: String, title: String? = nil) throws -> Bool {
        if cues.isEmpty { return false }
        let fh = try FileHandle(forReadingFrom: input)
        defer { try? fh.close() }
        let len = try fileLength(fh)
        let top = try readBoxes(fh, 0, len)
        if top.contains(where: { $0.type == "moof" }) { return false }
        guard let moovIdx = top.firstIndex(where: { $0.type == "moov" }) else { return false }
        let moov = top[moovIdx]
        if moov.header != 8 || moov.size > Int64(Int32.max / 2) || !top.contains(where: { $0.type == "mdat" }) { return false }
        try fh.seek(toOffset: UInt64(moov.start))
        var moovBytes = [UInt8](try fh.read(upToCount: Int(moov.size)) ?? Data())
        guard moovBytes.count == Int(moov.size), let mvhd = findChild(moovBytes, 8, moovBytes.count, "mvhd") else { return false }
        let v1 = moovBytes[mvhd.0 + 8] == 1
        let movieTimescale = be32(moovBytes, mvhd.0 + 8 + 4 + (v1 ? 16 : 8))
        let nextTrackIdPos = mvhd.0 + 8 + 4 + (v1 ? 28 : 16) + 76
        if movieTimescale <= 0 { return false }
        let nt = Int(be32s(moovBytes, nextTrackIdPos))
        let trackId = nt > 0 ? nt : maxTrackId(moovBytes) + 1

        let samples = buildSamples(cues)
        let totalMs = samples.reduce(Int64(0)) { $0 + $1.1 }
        let sampleData = samples.flatMap { $0.0 }
        let mdatFirst = top.firstIndex { $0.type == "mdat" }!
        let moovIsBeforeData = moovIdx < mdatFirst
        func layoutTrak(_ chunkOffset: Int64) -> [UInt8] { trak(trackId, lang3, samples, totalMs, movieTimescale, chunkOffset, title) }
        let delta = Int64(layoutTrak(Int64.max / 2).count)
        let newMoovSize = moov.size + delta
        let fileEndAfter = top.last!.start + top.last!.size + delta
        let chunkOffset = fileEndAfter + 16
        let trakBytes = layoutTrak(chunkOffset)
        precondition(Int64(trakBytes.count) == delta)
        var newMoov = moovBytes + trakBytes
        putBe32(&newMoov, 0, newMoovSize)
        putBe32(&newMoov, nextTrackIdPos, Int64(trackId + 1))
        if moovIsBeforeData && !shiftChunkOffsets(&newMoov, 8, moovBytes.count, delta) { return false }
        moovBytes = []

        FileIO.delete(output)
        let out = try FileIO.openForWriting(output, truncate: true)
        defer { try? out.close() }
        for b in top {
            if b.start == moov.start { try out.write(contentsOf: Data(newMoov)); continue }
            try fh.seek(toOffset: UInt64(b.start))
            var left = b.size
            while left > 0 {
                let n = try withPool { () -> Int in
                    guard let d = try fh.read(upToCount: Int(min(Int64(4 << 20), left))), !d.isEmpty else { return 0 }
                    try out.write(contentsOf: d); return d.count
                }
                if n == 0 { break }
                left -= Int64(n)
            }
        }
        var hdr = ByteWriter(); hdr.u32(1); hdr.str("mdat"); hdr.u64(16 + Int64(sampleData.count))
        try out.write(contentsOf: Data(hdr.bytes))
        try out.write(contentsOf: Data(sampleData))
        return true
    }

    /// Kopyasız gömme: altyazı örnekleri ve yeni moov dosya sonuna eklenir, eski moov "free" yapılır.
    public static func embedInPlace(_ file: URL, _ cues: [Subtitles.Cue], _ lang3: String, title: String? = nil) throws -> Bool {
        if cues.isEmpty { return false }
        let fh = try FileHandle(forUpdating: file)
        defer { try? fh.close() }
        let len = try fileLength(fh)
        let top = try readBoxes(fh, 0, len)
        if top.contains(where: { $0.type == "moof" }) { return false }
        guard let moov = top.first(where: { $0.type == "moov" }) else { return false }
        if moov.header != 8 || moov.size > Int64(Int32.max / 2) || !top.contains(where: { $0.type == "mdat" }) { return false }
        let end = top.last!.start + top.last!.size
        if end != len { return false }
        try fh.seek(toOffset: UInt64(moov.start))
        let moovBytes = [UInt8](try fh.read(upToCount: Int(moov.size)) ?? Data())
        guard moovBytes.count == Int(moov.size), let mvhd = findChild(moovBytes, 8, moovBytes.count, "mvhd") else { return false }
        let v1 = moovBytes[mvhd.0 + 8] == 1
        let movieTimescale = be32(moovBytes, mvhd.0 + 8 + 4 + (v1 ? 16 : 8))
        if movieTimescale <= 0 { return false }
        let nextTrackIdPos = mvhd.0 + 8 + 4 + (v1 ? 28 : 16) + 76
        let nt = Int(be32s(moovBytes, nextTrackIdPos))
        let trackId = nt > 0 ? nt : maxTrackId(moovBytes) + 1
        let samples = buildSamples(cues)
        let totalMs = samples.reduce(Int64(0)) { $0 + $1.1 }
        let sampleData = samples.flatMap { $0.0 }
        let trakBytes = trak(trackId, lang3, samples, totalMs, movieTimescale, end + 16, title)
        var newMoov = moovBytes + trakBytes
        putBe32(&newMoov, 0, Int64(newMoov.count))
        putBe32(&newMoov, nextTrackIdPos, Int64(trackId + 1))
        try fh.seek(toOffset: UInt64(end))
        var hdr = ByteWriter(); hdr.u32(1); hdr.str("mdat"); hdr.u64(16 + Int64(sampleData.count))
        try fh.write(contentsOf: Data(hdr.bytes))
        try fh.write(contentsOf: Data(sampleData))
        try fh.write(contentsOf: Data(newMoov))
        try fh.synchronize()
        try fh.seek(toOffset: UInt64(moov.start + 4))
        try fh.write(contentsOf: Data("free".utf8))
        try fh.synchronize()
        return true
    }

    /// Bölüm işaretleri (VLC ve diğerleri "sonraki bölüm" ile girişi atlar): udta/chpl + QuickTime bölüm izi; kopyasız.
    public static func addChaptersInPlace(_ file: URL, _ chapters: [(Int64, String)], _ durationMs: Int64) throws -> Bool {
        let list = chapters.sorted { $0.0 < $1.0 }.distinctBy { $0.0 }.filter { $0.0 >= 0 && $0.0 < durationMs }
        if list.count < 2 || durationMs <= 0 { return false }
        let fh = try FileHandle(forUpdating: file)
        defer { try? fh.close() }
        let len = try fileLength(fh)
        let top = try readBoxes(fh, 0, len)
        if top.contains(where: { $0.type == "moof" }) { return false }
        guard let moov = top.first(where: { $0.type == "moov" }) else { return false }
        if moov.header != 8 || moov.size > Int64(Int32.max / 2) || !top.contains(where: { $0.type == "mdat" }) { return false }
        let end = top.last!.start + top.last!.size
        if end != len { return false }
        try fh.seek(toOffset: UInt64(moov.start))
        let mb = [UInt8](try fh.read(upToCount: Int(moov.size)) ?? Data())
        guard mb.count == Int(moov.size) else { return false }
        var kids: [[UInt8]] = []
        var p = 8
        while p + 8 <= mb.count {
            let sz = Int(be32(mb, p))
            if sz < 8 || p + sz > mb.count { return false }
            kids.append(Array(mb[p..<(p + sz)])); p += sz
        }
        func type(_ b: [UInt8]) -> String { ascii(b, 4, 4) }
        let udtaOld = kids.first { type($0) == "udta" }
        if let u = udtaOld, findChild(u, 8, u.count, "chpl") != nil { return false }
        guard let mvhdIdx = kids.firstIndex(where: { type($0) == "mvhd" }) else { return false }
        var mvhd = kids[mvhdIdx]
        let v1 = mvhd[8] == 1
        let movieTs = be32(mvhd, 8 + 4 + (v1 ? 16 : 8))
        if movieTs <= 0 { return false }
        let nextIdPos = 8 + 4 + (v1 ? 28 : 16) + 76
        let nt = Int(be32s(mvhd, nextIdPos))
        let trackId = nt > 0 ? nt : maxTrackId(mb) + 1
        putBe32(&mvhd, nextIdPos, Int64(trackId + 1))
        kids[mvhdIdx] = mvhd
        var samples: [([UInt8], Int64)] = []
        if list[0].0 > 0 { samples.append((textSample(""), list[0].0)) }
        for (i, c) in list.enumerated() {
            let next = i + 1 < list.count ? list[i + 1].0 : durationMs
            samples.append((textSample(c.1), max(1, next - c.0)))
        }
        let sampleData = samples.flatMap { $0.0 }
        let totalMs = samples.reduce(Int64(0)) { $0 + $1.1 }
        let chapTrak = trak(trackId, "und", samples, totalMs, movieTs, end + 16, "Chapters", chapter: true)
        var tagged = false
        let newKids: [[UInt8]] = kids.map { k in
            if !tagged && type(k) == "trak" && isVideoTrak(k) {
                tagged = true
                var idBytes = ByteWriter(); idBytes.u32(trackId)
                let tref = ByteWriter.box("tref", ByteWriter.box("chap", idBytes.bytes))
                var nk = k + tref
                putBe32(&nk, 0, Int64(nk.count))
                return nk
            }
            return k
        }
        var chplBody = ByteWriter()
        chplBody.u32(0x01000000); chplBody.u32(0); chplBody.u8(min(list.count, 255))
        for (t, name) in list.prefix(255) {
            let n = Array(Array(name.utf8).prefix(255))
            chplBody.u64(t * 10_000); chplBody.u8(n.count); chplBody.put(n)
        }
        let chpl = ByteWriter.box("chpl", chplBody.bytes)
        var udta: [UInt8]
        if let u = udtaOld { udta = u + chpl; putBe32(&udta, 0, Int64(udta.count)) } else { udta = ByteWriter.box("udta", chpl) }
        var body: [UInt8] = []
        for k in newKids where type(k) != "udta" { body += k }
        body += chapTrak; body += udta
        let newMoov = ByteWriter.box("moov", body)
        try fh.seek(toOffset: UInt64(end))
        var hdr = ByteWriter(); hdr.u32(1); hdr.str("mdat"); hdr.u64(16 + Int64(sampleData.count))
        try fh.write(contentsOf: Data(hdr.bytes))
        try fh.write(contentsOf: Data(sampleData))
        try fh.write(contentsOf: Data(newMoov))
        try fh.synchronize()
        try fh.seek(toOffset: UInt64(moov.start + 4))
        try fh.write(contentsOf: Data("free".utf8))
        try fh.synchronize()
        return true
    }

    static func isVideoTrak(_ trak: [UInt8]) -> Bool {
        guard let mdia = findChild(trak, 8, trak.count, "mdia"), let hdlr = findChild(trak, mdia.0 + 8, mdia.0 + mdia.1, "hdlr") else { return false }
        return ascii(trak, hdlr.0 + 16, 4) == "vide"
    }

    // MARK: - Örnekler

    static func buildSamples(_ cues: [Subtitles.Cue]) -> [([UInt8], Int64)] {
        var out: [([UInt8], Int64)] = []
        var t: Int64 = 0
        for c in cues.sorted(by: { $0.startMs < $1.startMs }) {
            let start = max(c.startMs, t)
            let end = max(c.endMs, start + 1)
            if start > t { out.append((textSample(""), start - t)) }
            out.append((textSample(c.text), end - start))
            t = end
        }
        out.append((textSample(""), 1))
        return out
    }

    static func textSample(_ text: String) -> [UInt8] {
        var b = Array(text.replacingOccurrences(of: "\r", with: "").utf8)
        if b.count > 65_000 { b = Array(b.prefix(65_000)) }
        var w = ByteWriter(); w.u16(b.count); w.put(b); return w.bytes
    }

    // MARK: - Kutular

    static func trak(_ id: Int, _ lang3: String, _ samples: [([UInt8], Int64)], _ totalMs: Int64, _ movieTs: Int64, _ chunkOffset: Int64,
                     _ title: String?, chapter: Bool = false) -> [UInt8] {
        let durMovie = totalMs * movieTs / 1000
        let tkhd = ByteWriter.box("tkhd") { w in
            w.u32((1 << 24) | (chapter ? 0 : 3))
            w.u64(0); w.u64(0)
            w.u32(id); w.u32(0)
            w.u64(durMovie)
            w.u64(0)
            w.u16(0)
            w.u16(chapter ? 0 : 2)
            w.u16(0); w.u16(0)
            for v in [0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000] { w.u32(v) }
            w.u32(0); w.u32(0)
        }
        let mdhd = ByteWriter.box("mdhd") { w in
            w.u32(1 << 24); w.u64(0); w.u64(0); w.u32(1000); w.u64(totalMs); w.u16(packLang(lang3)); w.u16(0)
        }
        let hdlr = ByteWriter.box("hdlr") { w in
            w.u32(0); w.u32(0); w.str(chapter ? "text" : "sbtl"); w.u32(0); w.u32(0); w.u32(0)
            w.put(Array((title ?? "Altyazı").utf8)); w.u8(0)
        }
        let nmhd = ByteWriter.box("nmhd") { w in w.u32(0) }
        let dinf = ByteWriter.box("dinf", ByteWriter.box("dref") { w in w.u32(0); w.u32(1); w.put(ByteWriter.box("url ") { x in x.u32(1) }) })
        let tx3g = ByteWriter.box("tx3g") { w in
            w.zeros(6); w.u16(1)
            w.u32(0)
            w.u8(1); w.u8(-1)
            w.u32(0)
            w.u16(0); w.u16(0); w.u16(0); w.u16(0)
            w.u16(0); w.u16(0); w.u16(1); w.u8(0); w.u8(18); w.u32(-1)
            let font = Array("Serif".utf8)
            w.put(ByteWriter.box("ftab") { f in f.u16(1); f.u16(1); f.u8(font.count); f.put(font) })
        }
        let stsd = ByteWriter.box("stsd") { w in w.u32(0); w.u32(1); w.put(tx3g) }
        var runs: [(Int, Int64)] = []
        for (_, d) in samples { if let l = runs.last, l.1 == d { runs[runs.count - 1].0 += 1 } else { runs.append((1, d)) } }
        let stts = ByteWriter.box("stts") { w in w.u32(0); w.u32(runs.count); for (n, d) in runs { w.u32(n); w.u32(Int(min(d, Int64(Int32.max)))) } }
        let stsc = ByteWriter.box("stsc") { w in w.u32(0); w.u32(1); w.u32(1); w.u32(samples.count); w.u32(1) }
        let stsz = ByteWriter.box("stsz") { w in w.u32(0); w.u32(0); w.u32(samples.count); for s in samples { w.u32(s.0.count) } }
        let co64 = ByteWriter.box("co64") { w in w.u32(0); w.u32(1); w.u64(chunkOffset) }
        let stbl = ByteWriter.box("stbl", stsd + stts + stsc + stsz + co64)
        let minf = ByteWriter.box("minf", nmhd + dinf + stbl)
        let mdia = ByteWriter.box("mdia", mdhd + hdlr + minf)
        return ByteWriter.box("trak", tkhd + mdia)
    }

    static func packLang(_ l: String) -> Int {
        let letters = Array((l.lowercased().filter { $0 >= "a" && $0 <= "z" } + "und").unicodeScalars.prefix(3))
        func v(_ s: Unicode.Scalar) -> Int { Int(s.value) - 0x60 }
        return (v(letters[0]) << 10) | (v(letters[1]) << 5) | v(letters[2])
    }

    // MARK: - Ayrıştırma

    static let containers: Set<String> = ["moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex"]

    /// `[from, to)` içindeki doğrudan alt kutu: (başlangıç, boyut).
    static func findChild(_ b: [UInt8], _ from: Int, _ to: Int, _ type: String) -> (Int, Int)? {
        var p = from
        while p + 8 <= to {
            let size = Int(be32(b, p))
            if size < 8 || p + size > to { return nil }
            if ascii(b, p + 4, 4) == type { return (p, size) }
            p += size
        }
        return nil
    }

    static func maxTrackId(_ moov: [UInt8]) -> Int {
        var mx = 0
        _ = walk(moov, 8, moov.count) { type, p, _ in
            if type == "tkhd" { let v = moov[p + 8]; mx = max(mx, Int(be32(moov, p + 12 + (v == 1 ? 16 : 8)))) }
            return true
        }
        return mx
    }

    /// Var olan izlerin parça adreslerini `delta` kadar kaydırır; taşma olursa false.
    static func shiftChunkOffsets(_ moov: inout [UInt8], _ from: Int, _ to: Int, _ delta: Int64) -> Bool {
        var edits: [(Int, String)] = []
        _ = walk(moov, from, to) { type, p, _ in
            if type == "stco" || type == "co64" { edits.append((p, type)) }
            return true
        }
        for (p, type) in edits {
            let n = Int(be32(moov, p + 12))
            if type == "stco" {
                for i in 0..<n {
                    let at = p + 16 + i * 4
                    let v = (be32(moov, at) & 0xFFFFFFFF) + delta
                    if v > 0xFFFFFFFF { return false }
                    putBe32(&moov, at, v)
                }
            } else {
                for i in 0..<n { let at = p + 16 + i * 8; putBe64(&moov, at, be64(moov, at) + delta) }
            }
        }
        return true
    }

    @discardableResult
    static func walk(_ b: [UInt8], _ from: Int, _ to: Int, _ f: (String, Int, Int) -> Bool) -> Bool {
        var p = from
        while p + 8 <= to {
            let size = Int(be32(b, p))
            if size < 8 || p + size > to { return true }
            let type = ascii(b, p + 4, 4)
            if !f(type, p, size) { return false }
            if containers.contains(type) && !walk(b, p + 8, p + size, f) { return false }
            p += size
        }
        return true
    }
}
