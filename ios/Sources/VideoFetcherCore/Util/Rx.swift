import Foundation

/// Kotlin `Regex` benzeri küçük sarmalayıcı (NSRegularExpression üzerinde; iOS, macOS, Windows ve Linux'ta aynı).
public struct RxMatch {
    /// Tüm eşleşmenin aralığı.
    public let range: Range<String.Index>
    /// 0: tüm eşleşme; eşleşmeyen grup "" olur (Kotlin `groupValues` gibi).
    public let groups: [String]
    public let groupRanges: [Range<String.Index>?]
    public var value: String { groups[0] }
    public subscript(_ i: Int) -> String { i < groups.count ? groups[i] : "" }
}

public final class Rx {
    public let re: NSRegularExpression

    public init(_ pattern: String, _ options: NSRegularExpression.Options = []) {
        // Desenler derleme zamanında sabit; hatalıysa geliştirme sırasında hemen görülsün.
        do { re = try NSRegularExpression(pattern: pattern, options: options) } catch {
            fatalError("Geçersiz düzenli ifade: \(pattern) — \(error)")
        }
    }

    private func convert(_ m: NSTextCheckingResult, in s: String) -> RxMatch {
        var groups: [String] = []
        var ranges: [Range<String.Index>?] = []
        for i in 0..<m.numberOfRanges {
            let r = m.range(at: i)
            if r.location != NSNotFound, let rr = Range(r, in: s) {
                groups.append(String(s[rr])); ranges.append(rr)
            } else {
                groups.append(""); ranges.append(nil)
            }
        }
        return RxMatch(range: ranges[0] ?? s.startIndex..<s.startIndex, groups: groups, groupRanges: ranges)
    }

    public func find(_ s: String) -> RxMatch? {
        let ns = NSRange(s.startIndex..<s.endIndex, in: s)
        guard let m = re.firstMatch(in: s, options: [], range: ns) else { return nil }
        return convert(m, in: s)
    }

    public func findAll(_ s: String) -> [RxMatch] {
        let ns = NSRange(s.startIndex..<s.endIndex, in: s)
        return re.matches(in: s, options: [], range: ns).map { convert($0, in: s) }
    }

    public func contains(_ s: String) -> Bool { find(s) != nil }

    /// Tüm dizgenin eşleşmesi (Kotlin `matches`).
    public func matchesWhole(_ s: String) -> Bool {
        guard let m = find(s) else { return false }
        return m.range.lowerBound == s.startIndex && m.range.upperBound == s.endIndex
            || findAll(s).contains { $0.range.lowerBound == s.startIndex && $0.range.upperBound == s.endIndex }
    }

    public func replace(_ s: String, _ transform: (RxMatch) -> String) -> String {
        let all = findAll(s)
        if all.isEmpty { return s }
        var out = ""
        var cur = s.startIndex
        for m in all {
            out += s[cur..<m.range.lowerBound]
            out += transform(m)
            cur = m.range.upperBound
        }
        out += s[cur...]
        return out
    }

    /// Düz metinle değiştirir ($ ve \ özel değildir).
    public func replace(_ s: String, with literal: String) -> String { replace(s) { _ in literal } }
}

extension String {
    func rxReplace(_ pattern: String, _ literal: String, _ options: NSRegularExpression.Options = []) -> String {
        Rx(pattern, options).replace(self, with: literal)
    }
}
