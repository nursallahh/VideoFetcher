import Foundation

/// Kotlin dizge yardımcılarının Swift karşılıkları (port edilen kodun okunur kalması için).
public extension String {
    func substringBefore(_ d: String, _ missing: String? = nil) -> String {
        guard let r = range(of: d) else { return missing ?? self }
        return String(self[..<r.lowerBound])
    }
    func substringAfter(_ d: String, _ missing: String? = nil) -> String {
        guard let r = range(of: d) else { return missing ?? self }
        return String(self[r.upperBound...])
    }
    func substringBeforeLast(_ d: String, _ missing: String? = nil) -> String {
        guard let r = range(of: d, options: .backwards) else { return missing ?? self }
        return String(self[..<r.lowerBound])
    }
    func substringAfterLast(_ d: String, _ missing: String? = nil) -> String {
        guard let r = range(of: d, options: .backwards) else { return missing ?? self }
        return String(self[r.upperBound...])
    }
    func removingPrefix(_ p: String) -> String { hasPrefix(p) ? String(dropFirst(p.count)) : self }
    func removingSuffix(_ p: String) -> String { hasSuffix(p) ? String(dropLast(p.count)) : self }
    var isBlank: Bool { allSatisfy { $0.isWhitespace } }
    var isNotBlank: Bool { !isBlank }
    func ifBlank(_ f: @autoclosure () -> String) -> String { isBlank ? f() : self }
    func ifEmpty(_ f: @autoclosure () -> String) -> String { isEmpty ? f() : self }
    var nilIfBlank: String? { isBlank ? nil : self }
    var trimmed: String { trimmingCharacters(in: .whitespacesAndNewlines) }
    func trim(_ chars: Character...) -> String { trimChars(Set(chars)) }
    func trimChars(_ set: Set<Character>) -> String {
        var s = Substring(self)
        while let f = s.first, set.contains(f) { s = s.dropFirst() }
        while let l = s.last, set.contains(l) { s = s.dropLast() }
        return String(s)
    }
    func trimStart(_ chars: Character...) -> String {
        var s = Substring(self); let set = Set(chars)
        while let f = s.first, set.contains(f) { s = s.dropFirst() }
        return String(s)
    }
    func trimEnd(_ chars: Character...) -> String {
        var s = Substring(self); let set = Set(chars)
        while let l = s.last, set.contains(l) { s = s.dropLast() }
        return String(s)
    }
    func take(_ n: Int) -> String { String(prefix(max(0, n))) }
    func takeLast(_ n: Int) -> String { String(suffix(max(0, n))) }
    func padStart(_ n: Int, _ c: Character = " ") -> String { count >= n ? self : String(repeating: String(c), count: n - count) + self }
    func padEnd(_ n: Int, _ c: Character = " ") -> String { count >= n ? self : self + String(repeating: String(c), count: n - count) }
    func eqIC(_ o: String) -> Bool { caseInsensitiveCompare(o) == .orderedSame }
    func containsIC(_ o: String) -> Bool { range(of: o, options: .caseInsensitive) != nil }
    func startsWithIC(_ o: String) -> Bool { lowercased().hasPrefix(o.lowercased()) }
    func endsWithIC(_ o: String) -> Bool { lowercased().hasSuffix(o.lowercased()) }
    var utf8Count: Int { utf8.count }
    /// Kotlin `String.lines()`.
    var kLines: [String] { replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n").components(separatedBy: "\n") }
    var toIntOrNull: Int? { Int(self.trimmed) }
    var toInt64OrNull: Int64? { Int64(self.trimmed) }
    var toDoubleOrNull: Double? { Double(self.trimmed) }
    /// Türkçe kurallarıyla küçük harf (İ→i, I→ı).
    var lowercasedTR: String { lowercased(with: Locale(identifier: "tr_TR")) }
    /// İlk harf büyük (Türkçe kurallarıyla).
    var capitalizedFirstTR: String { isEmpty ? self : prefix(1).uppercased(with: Locale(identifier: "tr_TR")) + dropFirst() }
    func split(any separators: [String]) -> [String] {
        var parts = [self]
        for sep in separators { parts = parts.flatMap { $0.components(separatedBy: sep) } }
        return parts
    }
}

public extension Sequence {
    func distinctBy<K: Hashable>(_ key: (Element) -> K) -> [Element] {
        var seen = Set<K>(); var out: [Element] = []
        for e in self where seen.insert(key(e)).inserted { out.append(e) }
        return out
    }
    func sumOf(_ f: (Element) -> Double) -> Double { reduce(0) { $0 + f($1) } }
    func sumOfInt(_ f: (Element) -> Int64) -> Int64 { reduce(0) { $0 + f($1) } }
    func countWhere(_ f: (Element) -> Bool) -> Int { reduce(0) { $0 + (f($1) ? 1 : 0) } }
}

public extension Array {
    subscript(safe i: Int) -> Element? { i >= 0 && i < count ? self[i] : nil }
}

public extension Comparable {
    func clamped(_ lo: Self, _ hi: Self) -> Self { min(max(self, lo), hi) }
}

/// Monotonik milisaniye saati.
public func nowMs() -> Int64 { Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000) }
/// Duvar saati (Unix ms).
public func wallMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

/// Basit kilit yardımcısı.
public final class Locked<T>: @unchecked Sendable {
    private var value: T
    private let lock = NSLock()
    public init(_ v: T) { value = v }
    @discardableResult public func withLock<R>(_ f: (inout T) throws -> R) rethrows -> R {
        lock.lock(); defer { lock.unlock() }
        return try f(&value)
    }
    public var get: T { withLock { $0 } }
    public func set(_ v: T) { withLock { $0 = v } }
}

public final class AtomicInt64: @unchecked Sendable {
    private var v: Int64
    private let lock = NSLock()
    public init(_ v: Int64 = 0) { self.v = v }
    public var value: Int64 { lock.lock(); defer { lock.unlock() }; return v }
    @discardableResult public func add(_ d: Int64) -> Int64 { lock.lock(); defer { lock.unlock() }; v += d; return v }
    public func set(_ n: Int64) { lock.lock(); v = n; lock.unlock() }
    @discardableResult public func max(_ n: Int64) -> Int64 { lock.lock(); defer { lock.unlock() }; if n > v { v = n }; return v }
    /// Değeri büyütür ve `body`'yi aynı kilit altında çağırır: eşzamanlı yayınlar sıralı kalır, ilerleme geri gitmez.
    public func max(_ n: Int64, then body: (Int64) -> Void) { lock.lock(); defer { lock.unlock() }; if n > v { v = n }; body(v) }
    /// Mevcut değeri kilit altında okuyup `body`'yi çağırır.
    public func read(_ body: (Int64) -> Void) { lock.lock(); defer { lock.unlock() }; body(v) }
}

public final class AtomicInt: @unchecked Sendable {
    private var v: Int
    private let lock = NSLock()
    public init(_ v: Int = 0) { self.v = v }
    public var value: Int { lock.lock(); defer { lock.unlock() }; return v }
    @discardableResult public func add(_ d: Int) -> Int { lock.lock(); defer { lock.unlock() }; v += d; return v }
    @discardableResult public func increment() -> Int { add(1) }
    @discardableResult public func decrement() -> Int { add(-1) }
    public func set(_ n: Int) { lock.lock(); v = n; lock.unlock() }
    @discardableResult public func max(_ n: Int) -> Int { lock.lock(); defer { lock.unlock() }; if n > v { v = n }; return v }
}

public final class AtomicBool: @unchecked Sendable {
    private var v: Bool
    private let lock = NSLock()
    public init(_ v: Bool = false) { self.v = v }
    public var value: Bool { lock.lock(); defer { lock.unlock() }; return v }
    public func set(_ n: Bool) { lock.lock(); v = n; lock.unlock() }
}

/// Görevi `ms` milisaniye uyutur (iptal edilirse CancellationError fırlatır).
public func sleepMs(_ ms: Int64) async throws {
    if ms <= 0 { try Task.checkCancellation(); return }
    try await Task.sleep(nanoseconds: UInt64(ms) * 1_000_000)
}

/// Bağımlılıksız JSON çözücü (Kotlin `Json` portu). Türler her platformda aynı:
/// null → NSNull, Bool, Int64 (tam sayı), Double, String, [Any], [String: Any].
public enum Json {
    public static func decode(_ data: Data) -> Any? { decode(String(decoding: data, as: UTF8.self)) }
    public static func decode(_ s: String) -> Any? {
        var p = Parser(Array(s.unicodeScalars))
        guard let v = try? p.value() else { return nil }
        p.ws()
        return p.i == p.s.count ? v : nil
    }

    public static func encode(_ v: Any?) -> String { var out = ""; write(&out, v); return out }

    private static func write(_ out: inout String, _ v: Any?) {
        switch v {
        case nil, is NSNull: out += "null"
        case let b as Bool: out += b ? "true" : "false"
        case let i as Int: out += String(i)
        case let i as Int64: out += String(i)
        case let d as Double: out += d.isFinite ? String(d) : "null"
        case let s as String: quote(&out, s)
        case let m as [String: Any]:
            out += "{"; var first = true
            for k in m.keys.sorted() { if !first { out += "," }; first = false; quote(&out, k); out += ":"; write(&out, m[k]!) }
            out += "}"
        case let l as [Any]:
            out += "["; var first = true
            for x in l { if !first { out += "," }; first = false; write(&out, x) }
            out += "]"
        default: quote(&out, String(describing: v!))
        }
    }

    private static func quote(_ out: inout String, _ s: String) {
        out += "\""
        for ch in s.unicodeScalars {
            switch ch {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\t": out += "\\t"
            default:
                if ch.value < 0x20 { out += String(format: "\\u%04x", ch.value) } else { out.unicodeScalars.append(ch) }
            }
        }
        out += "\""
    }

    struct Bad: Error {}

    struct Parser {
        let s: [Unicode.Scalar]
        var i = 0
        init(_ s: [Unicode.Scalar]) { self.s = s }
        mutating func ws() { while i < s.count, s[i] == " " || s[i] == "\n" || s[i] == "\r" || s[i] == "\t" || s[i] == "\u{FEFF}" { i += 1 } }
        mutating func value() throws -> Any {
            ws()
            guard i < s.count else { throw Bad() }
            switch s[i] {
            case "{": return try obj()
            case "[": return try arr()
            case "\"": return try str()
            case "t": return try lit("true", true)
            case "f": return try lit("false", false)
            case "n": return try lit("null", NSNull())
            default:
                if s[i] == "-" || (s[i].value >= 48 && s[i].value <= 57) { return try num() }
                throw Bad()
            }
        }
        mutating func lit(_ w: String, _ v: Any) throws -> Any {
            let ws = Array(w.unicodeScalars)
            guard i + ws.count <= s.count, Array(s[i..<(i + ws.count)]) == ws else { throw Bad() }
            i += ws.count; return v
        }
        mutating func num() throws -> Any {
            let st = i
            while i < s.count, "0123456789+-.eE".unicodeScalars.contains(s[i]) { i += 1 }
            var t = ""; t.unicodeScalars.append(contentsOf: s[st..<i])
            if let l = Int64(t) { return l }
            if let d = Double(t) { return d }
            throw Bad()
        }
        mutating func str() throws -> String {
            i += 1
            var out = String.UnicodeScalarView()
            var pendingHigh: UInt32? = nil
            while true {
                guard i < s.count else { throw Bad() }
                let c = s[i]; i += 1
                if c == "\"" { return String(out) }
                if c == "\\" {
                    guard i < s.count else { throw Bad() }
                    let e = s[i]; i += 1
                    switch e {
                    case "n": out.append("\n"); case "r": out.append("\r"); case "t": out.append("\t")
                    case "b": out.append("\u{08}"); case "f": out.append("\u{0C}")
                    case "u":
                        guard i + 4 <= s.count else { throw Bad() }
                        var h = ""; h.unicodeScalars.append(contentsOf: s[i..<(i + 4)]); i += 4
                        guard let v = UInt32(h, radix: 16) else { throw Bad() }
                        if v >= 0xD800 && v < 0xDC00 { pendingHigh = v; continue }
                        if v >= 0xDC00 && v < 0xE000, let hi = pendingHigh {
                            pendingHigh = nil
                            if let sc = Unicode.Scalar(0x10000 + ((hi - 0xD800) << 10) + (v - 0xDC00)) { out.append(sc) }
                            continue
                        }
                        if let sc = Unicode.Scalar(v) { out.append(sc) }
                    default: out.append(e)
                    }
                } else { out.append(c) }
            }
        }
        mutating func arr() throws -> [Any] {
            i += 1; var out: [Any] = []; ws()
            if i < s.count, s[i] == "]" { i += 1; return out }
            while true {
                out.append(try value()); ws()
                guard i < s.count else { throw Bad() }
                let c = s[i]; i += 1
                if c == "," { continue }; if c == "]" { return out }
                throw Bad()
            }
        }
        mutating func obj() throws -> [String: Any] {
            i += 1; var out: [String: Any] = [:]; ws()
            if i < s.count, s[i] == "}" { i += 1; return out }
            while true {
                ws(); guard i < s.count, s[i] == "\"" else { throw Bad() }
                let k = try str(); ws()
                guard i < s.count, s[i] == ":" else { throw Bad() }
                i += 1
                out[k] = try value(); ws()
                guard i < s.count else { throw Bad() }
                let c = s[i]; i += 1
                if c == "," { continue }; if c == "}" { return out }
                throw Bad()
            }
        }
    }
}

public func jNum(_ v: Any?) -> Double? {
    if let i = v as? Int64 { return Double(i) }
    if let d = v as? Double { return d }
    if let i = v as? Int { return Double(i) }
    return nil
}
public func jInt(_ v: Any?) -> Int? { jNum(v).map { Int($0) } }
public func jInt64(_ v: Any?) -> Int64? {
    if let i = v as? Int64 { return i }
    return jNum(v).map { Int64($0) }
}
public func jStr(_ v: Any?) -> String? { v as? String }
public func jBool(_ v: Any?) -> Bool? { v as? Bool }
public func jMap(_ v: Any?) -> [String: Any]? { v as? [String: Any] }
public func jList(_ v: Any?) -> [Any] { (v as? [Any]) ?? [] }

/// URL sorgu bileşeni kodlaması (Java `URLEncoder.encode(s, "UTF-8")` gibi: boşluk → +).
public func urlEncode(_ s: String) -> String {
    let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._* ")
    let enc = s.addingPercentEncoding(withAllowedCharacters: allowed) ?? s
    return enc.replacingOccurrences(of: " ", with: "+")
}


/// Uzun dosya döngülerinde Foundation'ın otomatik bırakılan nesneleri (FileHandle okumaları) birikmesin.
/// Darwin'de bir otomatik bırakma havuzu; diğer sistemlerde doğrudan çağrı.
@inline(__always) public func withPool<T>(_ body: () throws -> T) rethrows -> T {
    #if canImport(ObjectiveC)
    return try autoreleasepool(invoking: body)
    #else
    return try body()
    #endif
}
