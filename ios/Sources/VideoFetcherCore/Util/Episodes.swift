import Foundation

/// Dizi bölümlerini bulma: aynı adres kalıbında yalnızca bölüm numarası değişen bağlantılar.
public enum Episodes {
    public struct Episode: Hashable, Sendable { public let url: String; public let number: Int; public let title: String }

    private static let keyed = Rx(#"(?i)(b[öo]l[üu]m|bolum|episode|ep|e|part|chapter|bl)([-_./= ]?)(\d{1,4})(?!\d)"#)
    private static let trailing = Rx(#"(?<=[-_/=])(\d{1,4})(?=(?:[-_/.?#&]|$))"#)

    /// UTF-16 konumlarıyla (NSString) numara yuvası.
    private struct Slot { let loc: Int; let len: Int; let number: Int; let digits: Int }

    private static func utf16Range(_ s: String, _ r: Range<String.Index>) -> (Int, Int) {
        let lo = s.utf16.distance(from: s.utf16.startIndex, to: r.lowerBound)
        let len = s.utf16.distance(from: r.lowerBound, to: r.upperBound)
        return (lo, len)
    }

    private static func slot(_ url: String) -> Slot? {
        let cut = url.substringBefore("#")
        if let m = keyed.findAll(cut).last, let gr = m.groupRanges[3] {
            let (lo, len) = utf16Range(cut, gr)
            return Slot(loc: lo, len: len, number: Int(m[3]) ?? 0, digits: m[3].count)
        }
        let path = Urls.pathOnly(cut)
        guard let m = trailing.findAll(path).last else { return nil }
        let (lo, len) = utf16Range(path, m.range)
        return Slot(loc: lo, len: len, number: Int(m.value) ?? 0, digits: m.value.count)
    }

    private static func replacing(_ s: String, _ sl: Slot, _ with: String) -> String {
        (s as NSString).replacingCharacters(in: NSRange(location: sl.loc, length: sl.len), with: with)
    }

    private static func template(_ url: String, _ s: Slot) -> String { replacing(url.substringBefore("#"), s, "{n}").lowercased() }

    public static func numberOf(_ url: String) -> Int? { slot(url)?.number }

    public static func fromLinks(_ current: String, _ links: [(String, String)]) -> [Episode] {
        guard let cs = slot(current) else { return [] }
        let tpl = template(current, cs)
        var found: [Int: Episode] = [cs.number: Episode(url: current, number: cs.number, title: "Bölüm \(cs.number)")]
        for (url, text) in links {
            guard let s = slot(url), template(url, s) == tpl, found[s.number] == nil else { continue }
            let t = text.trimmed.take(60)
            found[s.number] = Episode(url: url, number: s.number, title: t.isBlank ? "Bölüm \(s.number)" : t)
        }
        return found.values.sorted { $0.number < $1.number }
    }

    /// Numarayı bir artırarak tahmin edilen sonraki bölüm (sıfır dolgusu korunur).
    public static func guessNext(_ current: String) -> String? {
        guard let s = slot(current) else { return nil }
        let next = String(s.number + 1).padStart(s.digits, "0")
        return replacing(current, s, next)
    }

    public static func next(_ current: String, _ links: [(String, String)]) -> Episode? {
        guard let n = numberOf(current) else { return nil }
        if let e = fromLinks(current, links).first(where: { $0.number > n }) { return e }
        return guessNext(current).map { Episode(url: $0, number: n + 1, title: "Bölüm \(n + 1)") }
    }
}
