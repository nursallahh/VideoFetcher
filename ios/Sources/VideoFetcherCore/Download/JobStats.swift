import Foundation

/// İş başına teşhis sayaçları (görev yereli değişkenle taşınır; indiriciler varsa doldurur).
public final class JobStats: @unchecked Sendable {
    @TaskLocal public static var current: JobStats?

    public let requests = AtomicInt()
    public let denied = AtomicInt()
    public let throttled = AtomicInt()
    public let netErrors = AtomicInt()
    public let stalls = AtomicInt()
    public let peakConnections = AtomicInt()
    public let segments = AtomicInt()
    public let fakeHeaders = AtomicInt()
    public let mode = Locked("")
    public let downloadMs = AtomicInt64()
    public let mergeMs = AtomicInt64()
    public let remuxMs = AtomicInt64()
    public let embedMs = AtomicInt64()
    public let remuxMethod = Locked("")
    public let bytes = AtomicInt64()

    /// Son olaylar (hata kodları, takılmalar, bağlantı yenilemeleri): "Ayrıntılar" ekranında gösterilir.
    public let events = Locked<[String]>([])
    /// Protokol sayıları (h2, h3, http/1.1).
    public let protocols = Locked<[String: Int]>([:])
    private let t0 = nowMs()

    public init() {}

    public func peak(_ n: Int) { peakConnections.max(n) }

    /// Olay ekler (en çok 80; aynı ileti üst üste gelirse sayılır).
    public func note(_ s: String) {
        let t = (nowMs() - t0) / 1000
        let line = "\(t / 60):" + pad2(Int(t % 60)) + " " + s
        events.withLock { e in
            if let last = e.last, last.dropFirst(6).hasPrefix(s.prefix(40)) {
                let n = (Int(last.substringAfterLast("×", "1")) ?? 1) + 1
                e[e.count - 1] = line + " ×\(n)"
            } else { e.append(line) }
            if e.count > 80 { e.removeFirst(e.count - 80) }
        }
    }

    public func summary() -> String {
        let secs = Double(downloadMs.value) / 1000
        let speed = secs > 0 ? Double(bytes.value) / secs : 0
        let sp = speed >= 1_048_576 ? String(format: "%.1f MB/s", speed / 1_048_576) : String(format: "%.0f KB/s", speed / 1024)
        let dur = secs >= 60 ? "\(Int(secs / 60)) dk \(Int(secs.truncatingRemainder(dividingBy: 60))) sn" : "\(Int(secs)) sn"
        var s = "Ayrıntı: \(mode.get.ifBlank("indirme")) · \(dur) · ort. \(sp)"
        if peakConnections.value > 0 { s += " · en çok \(peakConnections.value) bağlantı" }
        if segments.value > 0 { s += " · \(segments.value) parça" }
        s += " · \(requests.value) istek"
        let pr = protocols.get
        if !pr.isEmpty { s += " · " + pr.sorted { $0.value > $1.value }.map { "\($0.key) ×\($0.value)" }.joined(separator: ", ") }
        var issues: [String] = []
        if denied.value > 0 { issues.append("ret(403) \(denied.value)") }
        if throttled.value > 0 { issues.append("yavaşla(429/503) \(throttled.value)") }
        if netErrors.value > 0 { issues.append("kopma \(netErrors.value)") }
        if stalls.value > 0 { issues.append("takılma \(stalls.value)") }
        if fakeHeaders.value > 0 { issues.append("sahte resim başlığı \(fakeHeaders.value)") }
        if !issues.isEmpty { s += " · " + issues.joined(separator: ", ") }
        return s
    }
}
