import Foundation

/// Saf Swift MPEG-TS → MP4 kap dönüştürücü (ffmpeg `-c copy` karşılığı): H.264 + AAC, yeniden kodlama yok.
/// Android `TsToMp4.kt` portu. iOS'ta AVFoundation .ts dosyası açamadığı için HLS indirmelerinin ana yoludur.
/// 1 MB bloklarla okur, örnekleri doğrudan mdat'a yazar, moov'u sonda ekler. .vfcat dizinini doğrudan okur.
/// Zaman damgası sıfırlanması/sıçraması ve 33 bit taşması iz başına düzeltilir.
/// Desteklenmeyen girişte (HEVC, MP3/AC3, fMP4…) `Unsupported` fırlatır; çağıran başka yönteme geçer.
public enum TsToMp4 {
    public struct Unsupported: Error, CustomStringConvertible { public let description: String }

    public struct Result: Sendable {
        public let hasVideo: Bool, hasAudio: Bool, durationUs: Int64
        public let videoSamples: Int, audioSamples: Int, width: Int, height: Int
    }

    static let SYNC: UInt8 = 0x47
    static let WRAP: Int64 = 1 << 33

    public static func isTs(_ f: URL) -> Bool {
        let src = Source(f)
        defer { src.close() }
        var buf = [UInt8](repeating: 0, count: 188 * 3 + 2048)
        var n = 0
        while n < buf.count { let r = src.read(&buf, n, buf.count - n); if r <= 0 { break }; n += r }
        let lim = max(0, min(2048, n - 377))
        for i in 0..<lim where buf[i] == SYNC && buf[i + 188] == SYNC && buf[i + 376] == SYNC { return true }
        return false
    }

    public static func canRemux(_ video: URL, _ audio: URL?) -> Bool { isTs(video) && (audio == nil || isTs(audio!)) }

    /// `video` (tek TS ya da .vfcat) ve isteğe bağlı ayrı ses `audio` (TS) → `output` MP4/M4A.
    public static func remux(_ video: URL, _ audio: URL?, _ output: URL, audioOnly: Bool = false, progress: (Double) -> Void = { _ in }) throws -> Result {
        let vSrc = Source(video)
        let aSrc = audio.map { Source($0) }
        defer { vSrc.close(); aSrc?.close() }
        let total = max(1, vSrc.total + (aSrc?.total ?? 0))
        let w = try Mp4Writer(output, audioOnly)
        do {
            let vt: VideoTrack? = audioOnly ? nil : VideoTrack(1)
            let at = AudioTrack(audioOnly ? 1 : 2)
            let main = Demux(vSrc, wantVideo: !audioOnly, wantAudio: aSrc == nil)
            let side = aSrc.map { Demux($0, wantVideo: false, wantAudio: true) }
            var mainDone = false
            var sideDone = side == nil
            var lastReport: Int64 = 0
            var tick = 0
            while !mainDone || !sideDone {
                tick += 1
                if tick & 255 == 0 && Task.isCancelled { throw CancellationError() }
                let useSide: Bool
                if sideDone { useSide = false } else if mainDone { useSide = true } else { useSide = at.lastSeconds() < (vt?.lastSeconds() ?? at.lastSeconds()) }
                let d = useSide ? side! : main
                guard let unit = d.next() else { if useSide { sideDone = true } else { mainDone = true }; continue }
                switch unit.kind {
                case .video: try vt?.accept(unit, w)
                case .audio: try at.accept(unit, w)
                }
                let read = vSrc.consumed + (aSrc?.consumed ?? 0)
                if read - lastReport > (4 << 20) { lastReport = read; progress(Double(read) / Double(total)) }
            }
            if let u = main.unsupported { throw Unsupported(description: u) }
            if let u = side?.unsupported { throw Unsupported(description: u) }
            if let vt, main.videoPid >= 0, vt.count == 0 { throw Unsupported(description: "Görüntü izinde anahtar kare bulunamadı") }
            if (vt?.count ?? 0) == 0 && at.count == 0 { throw Unsupported(description: "Okunabilir görüntü ya da ses bulunamadı") }
            var tracks: [Track] = []
            if let vt, vt.count > 0 { tracks.append(vt) }
            if at.count > 0 { tracks.append(at) }
            let dur = try w.finish(tracks)
            progress(1)
            return Result(hasVideo: (vt?.count ?? 0) > 0, hasAudio: at.count > 0, durationUs: dur,
                          videoSamples: vt?.count ?? 0, audioSamples: at.count, width: vt?.width ?? 0, height: vt?.height ?? 0)
        } catch {
            w.abort(); FileIO.delete(output); throw error
        }
    }

    // MARK: - Girdi

    /// Tek dosya ya da .vfcat dizinindeki parçaları ardışık okuyan kaynak.
    final class Source {
        private let parts: [SegmentIndex.Part]
        let total: Int64
        private(set) var consumed: Int64 = 0
        private var idx = -1
        private var fh: FileHandle?
        private var left: Int64 = 0

        init(_ f: URL) {
            parts = SegmentIndex.isIndex(f) ? SegmentIndex.read(f) : [SegmentIndex.Part(file: f, offset: 0, length: FileIO.size(f))]
            total = parts.reduce(0) { $0 + $1.length }
        }

        func read(_ b: inout [UInt8], _ off: Int, _ len: Int) -> Int {
            while left <= 0 {
                try? fh?.close(); fh = nil
                idx += 1
                if idx >= parts.count { return -1 }
                let p = parts[idx]
                if p.length <= 0 || !FileIO.exists(p.file) { continue }
                guard let h = try? FileHandle(forReadingFrom: p.file) else { continue }
                try? h.seek(toOffset: UInt64(p.offset))
                fh = h
                left = min(p.length, FileIO.size(p.file) - p.offset)
            }
            let want = Int(min(Int64(len), left))
            guard let d = withPool({ try? fh!.read(upToCount: want) }), !d.isEmpty else { left = 0; return read(&b, off, len) }
            b.replaceSubrange(off..<(off + d.count), with: d)
            left -= Int64(d.count); consumed += Int64(d.count)
            return d.count
        }

        func close() { try? fh?.close(); fh = nil }
    }

    enum Kind { case video, audio }

    /// PES'ten çıkan birim: video erişim birimi (Annex B) ya da AAC ADTS yükü; pts/dts ham 33 bit, yoksa -1.
    struct PesUnit { let kind: Kind; let data: [UInt8]; let pts: Int64; let dts: Int64 }

    /// TS paketlerini 1 MB bloklarla okuyup PAT/PMT/PES çözen ayrıştırıcı.
    final class Demux {
        let src: Source
        let wantVideo: Bool, wantAudio: Bool
        private var buf = [UInt8](repeating: 0, count: 1 << 20)
        private var pos = 0, lim = 0, eof = false
        private var pmtPid = -1
        private(set) var videoPid = -1
        private var audioPid = -1
        private(set) var unsupported: String? = nil
        private var vPes: [UInt8] = []; private var vStarted = false
        private var aPes: [UInt8] = []; private var aStarted = false
        private var queue: [PesUnit] = []
        private var qHead = 0

        init(_ src: Source, wantVideo: Bool, wantAudio: Bool) {
            self.src = src; self.wantVideo = wantVideo; self.wantAudio = wantAudio
            vPes.reserveCapacity(1 << 18); aPes.reserveCapacity(1 << 14)
        }

        func next() -> PesUnit? {
            while qHead >= queue.count {
                queue.removeAll(keepingCapacity: true); qHead = 0
                if !packet() { flushAll(); break }
            }
            if qHead < queue.count { let u = queue[qHead]; qHead += 1; return u }
            return nil
        }

        private func fill() -> Bool {
            if eof { return false }
            if pos > 0 {
                let rem = lim - pos
                if rem > 0 { buf.replaceSubrange(0..<rem, with: Array(buf[pos..<lim])) }
                lim = rem; pos = 0
            }
            while lim < buf.count {
                let r = src.read(&buf, lim, buf.count - lim)
                if r <= 0 { eof = true; break }
                lim += r
            }
            return lim > 0
        }

        private func packet() -> Bool {
            if lim - pos < 188 && !fill() { return false }
            if lim - pos < 188 { pos = lim; return false }
            if buf[pos] != SYNC || (pos + 188 < lim && buf[pos + 188] != SYNC) {
                if !resync() { pos = lim; return false }
            }
            let p = pos
            pos += 188
            let b1 = Int(buf[p + 1])
            if b1 & 0x80 != 0 { return true } // TEI
            let pusi = b1 & 0x40 != 0
            let pid = ((b1 & 0x1F) << 8) | Int(buf[p + 2])
            let afc = (Int(buf[p + 3]) >> 4) & 3
            var off = p + 4
            if afc == 2 || afc == 3 { off += 1 + Int(buf[p + 4]) }
            if afc == 0 || afc == 2 || off >= p + 188 { return true }
            let end = p + 188
            if pid == 0 { if pusi { pat(off, end) } }
            else if pid == pmtPid { if pusi { pmt(off, end) } }
            else if pid == videoPid {
                if pusi { if vStarted { emit(.video, vPes) }; vPes.removeAll(keepingCapacity: true); vStarted = true }
                if vStarted { vPes.append(contentsOf: buf[off..<end]) }
            } else if pid == audioPid {
                if pusi { if aStarted { emit(.audio, aPes) }; aPes.removeAll(keepingCapacity: true); aStarted = true }
                if aStarted { aPes.append(contentsOf: buf[off..<end]) }
            }
            return true
        }

        private func resync() -> Bool {
            var i = pos + 1
            while true {
                if lim - i < 189 {
                    pos = i
                    if eof {
                        while lim - pos >= 188 && buf[pos] != SYNC { pos += 1 }
                        return lim - pos >= 188
                    }
                    _ = fill(); i = pos; continue
                }
                if buf[i] == SYNC && buf[i + 188] == SYNC { pos = i; return true }
                i += 1
            }
        }

        @inline(__always) private func u8(_ i: Int) -> Int { Int(buf[i]) }

        private func pat(_ o: Int, _ end: Int) {
            let s = o + 1 + u8(o)
            if s + 8 > end || u8(s) != 0 { return }
            let secLen = ((u8(s + 1) & 0x0F) << 8) | u8(s + 2)
            let last = min(s + 3 + secLen - 4, end)
            var i = s + 8
            while i + 4 <= last {
                let prog = (u8(i) << 8) | u8(i + 1)
                let pid = ((u8(i + 2) & 0x1F) << 8) | u8(i + 3)
                if prog != 0 { if pmtPid < 0 { pmtPid = pid }; return }
                i += 4
            }
        }

        private func pmt(_ o: Int, _ end: Int) {
            let s = o + 1 + u8(o)
            if s + 12 > end || u8(s) != 2 { return }
            let secLen = ((u8(s + 1) & 0x0F) << 8) | u8(s + 2)
            let last = min(s + 3 + secLen - 4, end)
            let pil = ((u8(s + 10) & 0x0F) << 8) | u8(s + 11)
            var i = s + 12 + pil
            var badVideo: String? = nil, badAudio: String? = nil
            var foundV = -1, foundA = -1
            while i + 5 <= last {
                let type = u8(i)
                let pid = ((u8(i + 1) & 0x1F) << 8) | u8(i + 2)
                let esLen = ((u8(i + 3) & 0x0F) << 8) | u8(i + 4)
                switch type {
                case 0x1B: if foundV < 0 { foundV = pid }
                case 0x24: badVideo = badVideo ?? "HEVC (H.265)"
                case 0x02, 0x10: badVideo = badVideo ?? "MPEG-2/MPEG-4 video"
                case 0x0F: if foundA < 0 { foundA = pid }
                case 0x03, 0x04: badAudio = badAudio ?? "MP3"
                case 0x11: badAudio = badAudio ?? "AAC-LATM"
                case 0x81, 0x87: badAudio = badAudio ?? "AC-3/E-AC-3"
                default: break
                }
                i += 5 + esLen
            }
            if wantVideo && videoPid < 0 {
                if foundV >= 0 { videoPid = foundV } else if let b = badVideo { unsupported = "Görüntü kodeği \(b)" }
            }
            if wantAudio && audioPid < 0 {
                if foundA >= 0 { audioPid = foundA } else if let b = badAudio { unsupported = unsupported ?? "Ses kodeği \(b)" }
            }
        }

        private func emit(_ kind: Kind, _ a: [UInt8]) {
            let n = a.count
            if n < 9 || a[0] != 0 || a[1] != 0 || a[2] != 1 { return }
            let flags = (Int(a[7]) >> 6) & 3
            let hdr = Int(a[8])
            let start = 9 + hdr
            if start > n { return }
            var pts: Int64 = -1
            if flags & 2 != 0 && n >= 14 { pts = Demux.ts(a, 9) }
            let dts: Int64 = (flags == 3 && n >= 19) ? Demux.ts(a, 14) : pts
            queue.append(PesUnit(kind: kind, data: Array(a[start..<n]), pts: pts, dts: dts))
        }

        private func flushAll() {
            if vStarted { emit(.video, vPes); vPes.removeAll(keepingCapacity: true); vStarted = false }
            if aStarted { emit(.audio, aPes); aPes.removeAll(keepingCapacity: true); aStarted = false }
        }

        static func ts(_ a: [UInt8], _ i: Int) -> Int64 {
            func u(_ k: Int) -> Int64 { Int64(a[i + k]) }
            return (((u(0) >> 1) & 7) << 30) | (u(1) << 22) | ((u(2) >> 1) << 15) | (u(3) << 7) | (u(4) >> 1)
        }
    }

    // MARK: - Zaman çizelgesi

    /// 33 bit açma + süreksizlik düzeltmesi (90 kHz).
    final class TsClock {
        private var lastU = Int64.min
        private var offset: Int64 = 0
        func unwrap(_ raw: Int64) -> Int64 {
            if lastU == Int64.min { lastU = raw; return raw }
            let mod = ((lastU % WRAP) + WRAP) % WRAP
            var d = raw - mod
            if d < -(WRAP / 2) { d += WRAP } else if d > WRAP / 2 { d -= WRAP }
            lastU += d
            return lastU
        }
        func adjust(_ u: Int64, _ expected: Int64?) -> Int64 {
            var adj = u + offset
            if let expected, adj < expected - 45_000 || adj > expected + 30 * 90_000 {
                offset += expected - adj; adj = expected
            }
            return adj
        }
    }

    class Track {
        let id: Int
        var timescale: Int { 0 }
        var isVideo: Bool { false }
        var sizes: [Int32] = []
        var dts: [Int64] = []
        var cts: [Int32] = []
        var sync: [Int32] = []
        var chunkOffsets: [Int64] = []
        var chunkCounts: [Int32] = []
        var count: Int { sizes.count }
        init(_ id: Int) { self.id = id }
        func lastSeconds() -> Double { -1 }
        func presentationStart90() -> Int64 { 0 }
        func mediaTime() -> Int64 { 0 }
        func sampleEntry() -> [UInt8] { [] }
    }

    final class VideoTrack: Track {
        override var timescale: Int { 90_000 }
        override var isVideo: Bool { true }
        let clock = TsClock()
        var sps: [UInt8]? = nil, pps: [UInt8]? = nil
        var width = 0, height = 0
        private var lastDts = Int64.min
        private var frameDur: Int64 = 3750
        private var minPts = Int64.max
        private var seenKey = false
        private var out: [UInt8] = []

        override func lastSeconds() -> Double { lastDts == Int64.min ? -1 : Double(lastDts) / 90_000 }

        func accept(_ u: PesUnit, _ w: Mp4Writer) throws {
            if u.dts < 0 && lastDts == Int64.min { return }
            out.removeAll(keepingCapacity: true)
            var key = false
            let a = u.data
            let end = a.count
            var i = VideoTrack.findStart(a, 0, end)
            while i >= 0 && i < end {
                let nalStart = i
                let next = VideoTrack.findStart(a, nalStart, end)
                var nalEnd = next < 0 ? end : next - 3
                if next >= 0 && nalEnd > nalStart && a[nalEnd - 1] == 0 { nalEnd -= 1 }
                while nalEnd > nalStart && next < 0 && a[nalEnd - 1] == 0 { nalEnd -= 1 }
                let len = nalEnd - nalStart
                if len > 0 {
                    switch Int(a[nalStart]) & 0x1F {
                    case 9: break
                    case 7: if sps == nil { sps = Array(a[nalStart..<nalEnd]); parseSps(sps!) }; put(a, nalStart, len)
                    case 8: if pps == nil { pps = Array(a[nalStart..<nalEnd]) }; put(a, nalStart, len)
                    case 5: key = true; put(a, nalStart, len)
                    default: put(a, nalStart, len)
                    }
                }
                i = next
            }
            if out.isEmpty { return }
            if !seenKey { if !key || sps == nil || pps == nil { return }; seenKey = true }
            let rawDts = u.dts >= 0 ? u.dts : u.pts
            let rawPts = u.pts >= 0 ? u.pts : rawDts
            let du = clock.unwrap(rawDts)
            var d = clock.adjust(du, lastDts == Int64.min ? nil : lastDts + frameDur)
            var cto = rawPts - rawDts
            if cto < -(WRAP / 2) { cto += WRAP } else if cto > WRAP / 2 { cto -= WRAP }
            if cto < 0 || cto > 10 * 90_000 { cto = 0 }
            if lastDts != Int64.min {
                if d <= lastDts { d = lastDts + 1 }
                else if d - lastDts >= 1 && d - lastDts <= 2 * 90_000 { frameDur = d - lastDts }
            }
            lastDts = d
            minPts = min(minPts, d + cto)
            dts.append(d); cts.append(Int32(cto)); sizes.append(Int32(out.count))
            if key { sync.append(Int32(count)) }
            try w.write(self, out)
        }

        private func put(_ a: [UInt8], _ off: Int, _ len: Int) {
            out.append(UInt8(truncatingIfNeeded: len >> 24)); out.append(UInt8(truncatingIfNeeded: len >> 16))
            out.append(UInt8(truncatingIfNeeded: len >> 8)); out.append(UInt8(truncatingIfNeeded: len))
            out.append(contentsOf: a[off..<(off + len)])
        }

        override func presentationStart90() -> Int64 { minPts }
        override func mediaTime() -> Int64 { minPts - dts[0] }

        private func parseSps(_ s: [UInt8]) {
            let r = Bits(unescape(s, 1))
            do {
                let profile = try r.u(8); _ = try r.u(16); _ = try r.ue()
                var chroma = 1
                if [100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135].contains(profile) {
                    chroma = try r.ue(); if chroma == 3 { _ = try r.u(1) }
                    _ = try r.ue(); _ = try r.ue(); _ = try r.u(1)
                    if try r.u(1) == 1 {
                        for k in 0..<(chroma != 3 ? 8 : 12) {
                            let present = try r.u(1)
                            if present != 1 { continue }
                            var last = 8, nxt = 8
                            for _ in 0..<(k < 6 ? 16 : 64) {
                                if nxt != 0 { let delta = try r.se(); nxt = (last + delta + 256) % 256 }
                                last = nxt == 0 ? last : nxt
                            }
                        }
                    }
                }
                _ = try r.ue()
                switch try r.ue() {
                case 0: _ = try r.ue()
                case 1:
                    _ = try r.u(1); _ = try r.se(); _ = try r.se()
                    let n = try r.ue(); for _ in 0..<n { _ = try r.se() }
                default: break
                }
                _ = try r.ue(); _ = try r.u(1)
                let wMb = try r.ue() + 1, hMap = try r.ue() + 1
                let frameMbsOnly = try r.u(1)
                if frameMbsOnly == 0 { _ = try r.u(1) }
                _ = try r.u(1)
                var cl = 0, cr = 0, ct = 0, cb = 0
                if try r.u(1) == 1 { cl = try r.ue(); cr = try r.ue(); ct = try r.ue(); cb = try r.ue() }
                let cx = (chroma == 0 || chroma == 3) ? 1 : 2
                let cy = (chroma == 1 ? 2 : 1) * (2 - frameMbsOnly)
                width = wMb * 16 - cx * (cl + cr)
                height = (2 - frameMbsOnly) * hMap * 16 - cy * (ct + cb)
            } catch { /* bozuk SPS: boyut 0 kalır */ }
        }

        override func sampleEntry() -> [UInt8] {
            let s = sps!, p = pps!
            let avcC = ByteWriter.box("avcC") { w in
                w.u8(1); w.u8(Int(s[1])); w.u8(Int(s[2])); w.u8(Int(s[3]))
                w.u8(0xFF); w.u8(0xE1); w.u16(s.count); w.put(s)
                w.u8(1); w.u16(p.count); w.put(p)
            }
            return ByteWriter.box("avc1") { w in
                w.zeros(6); w.u16(1)
                w.u16(0); w.u16(0); w.zeros(12)
                w.u16(width); w.u16(height)
                w.u32(0x00480000); w.u32(0x00480000); w.u32(0); w.u16(1)
                w.zeros(32); w.u16(0x18); w.u16(-1)
                w.put(avcC)
            }
        }

        /// `from`'dan sonraki ilk 00 00 01'in ardındaki konum; yoksa -1.
        static func findStart(_ a: [UInt8], _ from: Int, _ end: Int) -> Int {
            var i = from
            while i + 2 < end {
                if a[i + 2] > 1 { i += 3; continue }
                if a[i] == 0 && a[i + 1] == 0 && a[i + 2] == 1 { return i + 3 }
                i += 1
            }
            return -1
        }
    }

    final class AudioTrack: Track {
        static let RATES = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]
        private var ts = 0
        override var timescale: Int { ts }
        override var isVideo: Bool { false }
        let clock = TsClock()
        private var profile = 1, srIdx = 4, channels = 2
        private var next = Int64.min
        private var first90: Int64 = 0
        private var carry: [UInt8] = []
        private var pendingPts: Int64 = -1

        override func lastSeconds() -> Double { (next == Int64.min || ts == 0) ? -1 : Double(next) / Double(ts) }

        func accept(_ u: PesUnit, _ w: Mp4Writer) throws {
            if u.pts >= 0 && carry.isEmpty { resync(u.pts) }
            carry.append(contentsOf: u.data)
            let c = carry
            let n = c.count
            var i = 0
            while i + 7 <= n {
                if c[i] != 0xFF || (c[i + 1] & 0xF6) != 0xF0 { i += 1; continue }
                let hdr = (c[i + 1] & 1) == 1 ? 7 : 9
                let len = ((Int(c[i + 3]) & 3) << 11) | (Int(c[i + 4]) << 3) | (Int(c[i + 5]) >> 5)
                if len <= hdr { i += 1; continue }
                if i + len > n { break }
                if ts == 0 {
                    profile = (Int(c[i + 2]) >> 6) & 3
                    srIdx = (Int(c[i + 2]) >> 2) & 0xF
                    channels = ((Int(c[i + 2]) & 1) << 2) | ((Int(c[i + 3]) >> 6) & 3)
                    ts = srIdx < AudioTrack.RATES.count ? AudioTrack.RATES[srIdx] : 44_100
                    if pendingPts >= 0 { let p = pendingPts; pendingPts = -1; resync(p) }
                }
                if next == Int64.min { i += len; continue }
                dts.append(next); cts.append(0); sizes.append(Int32(len - hdr))
                try w.write(self, Array(c[(i + hdr)..<(i + len)]))
                next += 1024
                i += len
            }
            carry = i < n ? Array(c[i..<n]) : []
        }

        private func resync(_ rawPts: Int64) {
            if ts == 0 { pendingPts = rawPts; return }
            let u = clock.unwrap(rawPts)
            let expected90: Int64? = next == Int64.min ? nil : next * 90_000 / Int64(ts)
            let adj = clock.adjust(u, expected90)
            let target = adj * Int64(ts) / 90_000
            if next == Int64.min { next = target; first90 = adj }
            else if target > next + 1024 { next = target }
        }

        override func presentationStart90() -> Int64 { first90 }
        override func mediaTime() -> Int64 { 0 }

        override func sampleEntry() -> [UInt8] {
            let asc = ((profile + 1) << 11) | (srIdx << 7) | (max(1, channels) << 3)
            let esds = ByteWriter.full("esds", 0, 0) { w in
                w.u8(0x03); w.u8(23); w.u16(id); w.u8(0)
                w.u8(0x04); w.u8(15); w.u8(0x40); w.u8(0x15)
                w.u8(0); w.u16(0); w.u32(0); w.u32(0)
                w.u8(0x05); w.u8(2); w.u16(asc)
                w.u8(0x06); w.u8(1); w.u8(2)
            }
            return ByteWriter.box("mp4a") { w in
                w.zeros(6); w.u16(1)
                w.u32(0); w.u32(0)
                w.u16(max(1, channels)); w.u16(16); w.u16(0); w.u16(0)
                w.u32(min(ts, 65535) << 16)
                w.put(esds)
            }
        }
    }

    // MARK: - Çıktı

    final class Mp4Writer {
        let url: URL
        let audioOnly: Bool
        private let fh: FileHandle
        private var buffer: [UInt8] = []
        private var pos: Int64 = 0
        private var mdatStart: Int64 = 0
        private var lastTrack: Track? = nil
        private var closed = false

        init(_ url: URL, _ audioOnly: Bool) throws {
            self.url = url; self.audioOnly = audioOnly
            fh = try FileIO.openForWriting(url, truncate: true)
            buffer.reserveCapacity(1 << 20)
            let ftyp: [UInt8]
            if audioOnly { ftyp = ByteWriter.box("ftyp") { w in w.str("M4A "); w.u32(0x200); w.str("M4A "); w.str("isom"); w.str("mp42") } }
            else { ftyp = ByteWriter.box("ftyp") { w in w.str("isom"); w.u32(0x200); w.str("isom"); w.str("iso2"); w.str("avc1"); w.str("mp41") } }
            try raw(ftyp)
            mdatStart = pos
            try raw([0, 0, 0, 1, 0x6D, 0x64, 0x61, 0x74, 0, 0, 0, 0, 0, 0, 0, 0])
        }

        private func raw(_ a: [UInt8]) throws {
            buffer.append(contentsOf: a)
            pos += Int64(a.count)
            if buffer.count >= 1 << 20 { try flush() }
        }

        private func flush() throws {
            if buffer.isEmpty { return }
            try withPool { try fh.write(contentsOf: Data(buffer)) }
            buffer.removeAll(keepingCapacity: true)
        }

        func write(_ t: Track, _ a: [UInt8]) throws {
            if lastTrack === t { t.chunkCounts[t.chunkCounts.count - 1] += 1 }
            else { t.chunkOffsets.append(pos); t.chunkCounts.append(1); lastTrack = t }
            try raw(a)
        }

        /// moov'u yazar, mdat boyutunu düzeltir; film süresi µs.
        func finish(_ tracks: [Track]) throws -> Int64 {
            let mdatEnd = pos
            let start90 = tracks.map { $0.presentationStart90() }.min()!
            struct T { let t: Track; let mediaDur: Int64; let delayMs: Int64; let presMs: Int64 }
            let info: [T] = tracks.map { t in
                let n = t.count
                let last: Int64 = n > 1 ? t.dts[n - 1] - t.dts[n - 2] : (t.isVideo ? 3750 : 1024)
                let mediaDur = t.dts[n - 1] - t.dts[0] + max(1, last)
                let delayMs = (t.presentationStart90() - start90) / 90
                let presMs = max(1, mediaDur - t.mediaTime()) * 1000 / Int64(t.timescale)
                return T(t: t, mediaDur: mediaDur, delayMs: delayMs, presMs: presMs)
            }
            let movieMs = info.map { $0.delayMs + $0.presMs }.max()!
            var body: [UInt8] = ByteWriter.full("mvhd", 1, 0) { w in
                w.u64(0); w.u64(0); w.u32(1000); w.u64(movieMs)
                w.u32(0x00010000); w.u16(0x0100); w.zeros(10); Mp4Writer.matrix(&w); w.zeros(24)
                w.u32(tracks.map { $0.id }.max()! + 1)
            }
            for i in info { body += trak(i.t, i.mediaDur, i.delayMs, i.presMs) }
            try raw(ByteWriter.box("moov", body))
            try flush()
            try fh.seek(toOffset: UInt64(mdatStart + 8))
            var w = ByteWriter(); w.u64(mdatEnd - mdatStart)
            try fh.write(contentsOf: Data(w.bytes))
            try fh.synchronize()
            try fh.close(); closed = true
            return movieMs * 1000
        }

        func abort() { if !closed { try? fh.close(); closed = true } }

        static func matrix(_ w: inout ByteWriter) {
            for v in [0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000] { w.u32(v) }
        }

        private func trak(_ t: Track, _ mediaDur: Int64, _ delayMs: Int64, _ presMs: Int64) -> [UInt8] {
            let vt = t as? VideoTrack
            var b = ByteWriter.full("tkhd", 1, 3) { w in
                w.u64(0); w.u64(0); w.u32(t.id); w.u32(0); w.u64(delayMs + presMs)
                w.zeros(8); w.u16(0); w.u16(0); w.u16(t.isVideo ? 0 : 0x0100); w.u16(0)
                Mp4Writer.matrix(&w); w.u32((vt?.width ?? 0) << 16); w.u32((vt?.height ?? 0) << 16)
            }
            b += ByteWriter.box("edts", ByteWriter.full("elst", 1, 0) { w in
                w.u32(delayMs > 0 ? 2 : 1)
                if delayMs > 0 { w.u64(delayMs); w.u64(-1); w.u32(0x00010000) }
                w.u64(presMs); w.u64(t.mediaTime()); w.u32(0x00010000)
            })
            var mdia = ByteWriter.full("mdhd", 1, 0) { w in w.u64(0); w.u64(0); w.u32(t.timescale); w.u64(mediaDur); w.u16(0x55C4); w.u16(0) }
            mdia += ByteWriter.full("hdlr", 0, 0) { w in
                w.u32(0); w.str(t.isVideo ? "vide" : "soun"); w.zeros(12); w.str(t.isVideo ? "VideoHandler" : "SoundHandler"); w.u8(0)
            }
            var minf: [UInt8]
            if t.isVideo { minf = ByteWriter.full("vmhd", 0, 1) { w in w.u64(0) } } else { minf = ByteWriter.full("smhd", 0, 0) { w in w.u32(0) } }
            minf += ByteWriter.box("dinf", ByteWriter.full("dref", 0, 0) { w in w.u32(1); w.put(ByteWriter.full("url ", 0, 1) { _ in }) })
            minf += stbl(t, mediaDur)
            mdia += ByteWriter.box("minf", minf)
            b += ByteWriter.box("mdia", mdia)
            return ByteWriter.box("trak", b)
        }

        private func stbl(_ t: Track, _ mediaDur: Int64) -> [UInt8] {
            let n = t.count
            var b = ByteWriter.full("stsd", 0, 0) { w in w.u32(1); w.put(t.sampleEntry()) }
            var stts = ByteWriter(); var entries = 0
            var runLen = 0; var runDur: Int64 = -1
            for i in 0..<n {
                let d = i + 1 < n ? t.dts[i + 1] - t.dts[i] : (mediaDur - (t.dts[n - 1] - t.dts[0]))
                let dd = d.clamped(1, Int64(Int32.max))
                if dd == runDur { runLen += 1 } else {
                    if runLen > 0 { stts.u32(runLen); stts.u32(Int(runDur)); entries += 1 }
                    runDur = dd; runLen = 1
                }
            }
            if runLen > 0 { stts.u32(runLen); stts.u32(Int(runDur)); entries += 1 }
            b += ByteWriter.full("stts", 0, 0) { w in w.u32(entries); w.put(stts.bytes) }
            if t.isVideo && t.cts.contains(where: { $0 != 0 }) {
                var c = ByteWriter(); var ce = 0
                var rl = 0; var rv = Int32.min
                for v in t.cts { if v == rv { rl += 1 } else { if rl > 0 { c.u32(rl); c.u32(Int(rv)); ce += 1 }; rv = v; rl = 1 } }
                if rl > 0 { c.u32(rl); c.u32(Int(rv)); ce += 1 }
                b += ByteWriter.full("ctts", 0, 0) { w in w.u32(ce); w.put(c.bytes) }
            }
            if t.isVideo { b += ByteWriter.full("stss", 0, 0) { w in w.u32(t.sync.count); for s in t.sync { w.u32(Int(s)) } } }
            var sc = ByteWriter(); var se = 0; var prev: Int32 = -1
            for (i, k) in t.chunkCounts.enumerated() where k != prev { sc.u32(i + 1); sc.u32(Int(k)); sc.u32(1); se += 1; prev = k }
            b += ByteWriter.full("stsc", 0, 0) { w in w.u32(se); w.put(sc.bytes) }
            b += ByteWriter.full("stsz", 0, 0) { w in w.u32(0); w.u32(n); for s in t.sizes { w.u32(Int(s)) } }
            b += ByteWriter.full("co64", 0, 0) { w in w.u32(t.chunkOffsets.count); for o in t.chunkOffsets { w.u64(o) } }
            return ByteWriter.box("stbl", b)
        }
    }

    // MARK: - Yardımcılar

    /// NAL'dan öykünme önleme baytlarını (00 00 03) çıkarır.
    static func unescape(_ a: [UInt8], _ from: Int) -> [UInt8] {
        var o: [UInt8] = []; o.reserveCapacity(a.count)
        var zeros = 0
        var i = from
        while i < a.count {
            let b = a[i]; i += 1
            if zeros >= 2 && b == 3 { zeros = 0; continue }
            o.append(b); zeros = b == 0 ? zeros + 1 : 0
        }
        return o
    }

    final class Bits {
        let a: [UInt8]; var bit = 0
        struct Bad: Error {}
        init(_ a: [UInt8]) { self.a = a }
        func u(_ n: Int) throws -> Int {
            var v = 0
            for _ in 0..<n {
                guard bit >> 3 < a.count else { throw Bad() }
                v = (v << 1) | ((Int(a[bit >> 3]) >> (7 - (bit & 7))) & 1); bit += 1
            }
            return v
        }
        func ue() throws -> Int {
            var z = 0
            while try u(1) == 0 { z += 1; if z > 31 { throw Bad() } }
            var extra = 0
            if z > 0 { extra = try u(z) }
            return ((1 << z) - 1) + extra
        }
        func se() throws -> Int { let k = try ue(); return k & 1 == 1 ? (k + 1) / 2 : -(k / 2) }
    }
}
