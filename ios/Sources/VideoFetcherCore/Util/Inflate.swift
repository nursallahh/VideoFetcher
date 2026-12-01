import Foundation

/// Bağımlılıksız DEFLATE (RFC 1951) çözücü + gzip ve ZIP okuyucu. Altyazı arşivleri (zip/gz) için;
/// iOS, macOS ve Windows'ta aynı çalışır (Foundation'ın zlib erişimi platforma göre farklı).
public enum Inflate {
    public struct Bad: Error {}

    private struct Huffman {
        var counts = [UInt16](repeating: 0, count: 16)
        var symbols: [UInt16]
        init(_ lengths: [UInt8]) {
            symbols = [UInt16](repeating: 0, count: lengths.count)
            for l in lengths { counts[Int(l)] += 1 }
            counts[0] = 0
            var offs = [UInt16](repeating: 0, count: 16)
            for i in 1..<16 { offs[i] = offs[i - 1] + counts[i - 1] }
            for (s, l) in lengths.enumerated() where l != 0 { symbols[Int(offs[Int(l)])] = UInt16(s); offs[Int(l)] += 1 }
        }
    }

    private struct Reader {
        let d: [UInt8]
        var pos: Int
        var bitBuf: UInt32 = 0
        var bitCnt = 0
        init(_ d: [UInt8], _ start: Int) { self.d = d; pos = start }
        mutating func bits(_ n: Int) throws -> Int {
            while bitCnt < n {
                guard pos < d.count else { throw Bad() }
                bitBuf |= UInt32(d[pos]) << UInt32(bitCnt); pos += 1; bitCnt += 8
            }
            let v = Int(bitBuf & ((1 << UInt32(n)) - 1))
            bitBuf >>= UInt32(n); bitCnt -= n
            return v
        }
        mutating func decode(_ h: Huffman) throws -> Int {
            var code = 0, first = 0, index = 0
            for len in 1..<16 {
                code |= try bits(1)
                let count = Int(h.counts[len])
                if code - count < first { return Int(h.symbols[index + (code - first)]) }
                index += count; first += count; first <<= 1; code <<= 1
            }
            throw Bad()
        }
        mutating func alignByte() { bitBuf = 0; bitCnt = 0 }
    }

    private static let lBase: [Int] = [3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258]
    private static let lExtra: [Int] = [0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0]
    private static let dBase: [Int] = [1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577]
    private static let dExtra: [Int] = [0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13]

    /// Ham DEFLATE akışı; `start` konumundan başlar.
    public static func inflate(_ d: [UInt8], start: Int = 0, maxOut: Int = 64 << 20) throws -> [UInt8] {
        var r = Reader(d, start)
        var out: [UInt8] = []
        out.reserveCapacity(min(maxOut, d.count * 4))
        var final = 0
        repeat {
            final = try r.bits(1)
            let type = try r.bits(2)
            switch type {
            case 0:
                r.alignByte()
                guard r.pos + 4 <= d.count else { throw Bad() }
                let len = Int(d[r.pos]) | (Int(d[r.pos + 1]) << 8)
                r.pos += 4
                guard r.pos + len <= d.count else { throw Bad() }
                out.append(contentsOf: d[r.pos..<(r.pos + len)]); r.pos += len
            case 1:
                var l = [UInt8](repeating: 8, count: 288)
                for i in 144..<256 { l[i] = 9 }
                for i in 256..<280 { l[i] = 7 }
                try block(&r, &out, Huffman(l), Huffman([UInt8](repeating: 5, count: 30)), maxOut)
            case 2:
                let hlit = try r.bits(5) + 257, hdist = try r.bits(5) + 1, hclen = try r.bits(4) + 4
                let order = [16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15]
                var cl = [UInt8](repeating: 0, count: 19)
                for i in 0..<hclen { cl[order[i]] = UInt8(try r.bits(3)) }
                let clh = Huffman(cl)
                var lens: [UInt8] = []
                while lens.count < hlit + hdist {
                    let sym = try r.decode(clh)
                    if sym < 16 { lens.append(UInt8(sym)) }
                    else if sym == 16 { guard let p = lens.last else { throw Bad() }; let n = 3 + (try r.bits(2)); lens += [UInt8](repeating: p, count: n) }
                    else if sym == 17 { let n = 3 + (try r.bits(3)); lens += [UInt8](repeating: 0, count: n) }
                    else { let n = 11 + (try r.bits(7)); lens += [UInt8](repeating: 0, count: n) }
                }
                try block(&r, &out, Huffman(Array(lens[0..<hlit])), Huffman(Array(lens[hlit..<(hlit + hdist)])), maxOut)
            default: throw Bad()
            }
        } while final == 0
        return out
    }

    private static func block(_ r: inout Reader, _ out: inout [UInt8], _ lit: Huffman, _ dist: Huffman, _ maxOut: Int) throws {
        while true {
            let sym = try r.decode(lit)
            if sym < 256 { out.append(UInt8(sym)) }
            else if sym == 256 { return }
            else {
                let li = sym - 257
                guard li < lBase.count else { throw Bad() }
                let len = lBase[li] + (try r.bits(lExtra[li]))
                let di = try r.decode(dist)
                guard di < dBase.count else { throw Bad() }
                let dd = dBase[di] + (try r.bits(dExtra[di]))
                guard dd <= out.count else { throw Bad() }
                let from = out.count - dd
                for k in 0..<len { out.append(out[from + k]) }
            }
            if out.count > maxOut { throw Bad() }
        }
    }

    /// gzip (RFC 1952).
    public static func gunzip(_ d: [UInt8]) throws -> [UInt8] {
        guard d.count >= 18, d[0] == 0x1F, d[1] == 0x8B, d[2] == 8 else { throw Bad() }
        let flg = d[3]
        var p = 10
        if flg & 4 != 0 { guard p + 2 <= d.count else { throw Bad() }; p += 2 + (Int(d[p]) | (Int(d[p + 1]) << 8)) }
        if flg & 8 != 0 { while p < d.count && d[p] != 0 { p += 1 }; p += 1 }
        if flg & 16 != 0 { while p < d.count && d[p] != 0 { p += 1 }; p += 1 }
        if flg & 2 != 0 { p += 2 }
        return try inflate(d, start: p)
    }

    public struct ZipEntry { public let name: String; public let data: [UInt8] }

    /// ZIP yerel başlıklarını sırayla okur (stored / deflate). Veri tanımlayıcılı girişlerde merkezi dizine bakılır.
    public static func unzip(_ d: [UInt8]) throws -> [ZipEntry] {
        func u16(_ i: Int) -> Int { Int(d[i]) | (Int(d[i + 1]) << 8) }
        func u32(_ i: Int) -> Int { u16(i) | (u16(i + 2) << 16) }
        // Merkezi dizin (boyutlar burada güvenilir)
        var central: [(String, Int, Int, Int, Int)] = [] // ad, yöntem, sıkışık boyut, yerel başlık konumu, açık boyut
        if d.count >= 22 {
            var e = d.count - 22
            while e >= max(0, d.count - 65_557) {
                if u32(e) == 0x06054b50 { break }
                e -= 1
            }
            if e >= 0 && e + 22 <= d.count && u32(e) == 0x06054b50 {
                let n = u16(e + 10)
                var p = u32(e + 16)
                for _ in 0..<n {
                    guard p + 46 <= d.count, u32(p) == 0x02014b50 else { break }
                    let method = u16(p + 10), csize = u32(p + 20), usize = u32(p + 24)
                    let nl = u16(p + 28), el = u16(p + 30), cl = u16(p + 32), off = u32(p + 42)
                    guard p + 46 + nl <= d.count else { break }
                    let name = String(decoding: d[(p + 46)..<(p + 46 + nl)], as: UTF8.self)
                    central.append((name, method, csize, off, usize))
                    p += 46 + nl + el + cl
                }
            }
        }
        var out: [ZipEntry] = []
        for (name, method, csize, off, _) in central {
            guard off + 30 <= d.count, u32(off) == 0x04034b50 else { continue }
            let start = off + 30 + u16(off + 26) + u16(off + 28)
            if name.hasSuffix("/") { continue }
            guard start + csize <= d.count else { continue }
            let raw = Array(d[start..<(start + csize)])
            if method == 0 { out.append(ZipEntry(name: name, data: raw)) }
            else if method == 8, let x = try? inflate(raw) { out.append(ZipEntry(name: name, data: x)) }
        }
        if out.isEmpty && central.isEmpty { throw Bad() }
        return out
    }
}
