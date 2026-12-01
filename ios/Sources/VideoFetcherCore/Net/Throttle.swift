import Foundation

/// Tüm indirmeler için ortak hız sınırı (jeton kovası). `bytesPerSecond` 0 ise sınır yok.
public final class RateLimiter: @unchecked Sendable {
    private let lock = NSLock()
    private var available = 0.0
    private var lastNs = DispatchTime.now().uptimeNanoseconds
    private var _rate: Int64
    public var bytesPerSecond: Int64 {
        get { lock.lock(); defer { lock.unlock() }; return _rate }
        set { lock.lock(); _rate = newValue; lock.unlock() }
    }

    public init(bytesPerSecond: Int64 = 0) { _rate = bytesPerSecond }

    /// `n` bayt okunduktan sonra çağrılır; sınırı aşıyorsa gereken süre kadar bekletir.
    public func consume(_ n: Int) async {
        let wait: Int64 = {
            lock.lock(); defer { lock.unlock() }
            let rate = _rate
            if rate <= 0 || n <= 0 { return 0 }
            let now = DispatchTime.now().uptimeNanoseconds
            available = min(Double(rate), available + Double(now - lastNs) / 1e9 * Double(rate))
            lastNs = now
            available -= Double(n)
            return available >= 0 ? 0 : Int64(-available * 1000.0 / Double(rate))
        }()
        if wait > 0 { try? await sleepMs(min(wait, 2_000)) }
    }
}

/// `inner` istemcisinin gövdelerini `limiter` üzerinden okur.
public final class ThrottledFetcher: HttpFetcher, FileFetching {
    private let inner: HttpFetcher
    private let limiter: RateLimiter
    public init(_ inner: HttpFetcher, _ limiter: RateLimiter) { self.inner = inner; self.limiter = limiter }

    public func open(_ url: String, headers: [String: String], method: String, range: ClosedRange<Int64>?) async throws -> HttpResponse {
        let r = try await inner.open(url, headers: headers, method: method, range: range)
        guard let body = r.body else { return r }
        return HttpResponse(code: r.code, headers: r.headers, body: Throttled(body, limiter), finalUrl: r.finalUrl)
    }

    /// Sınır yokken iç istemcinin dosyaya indirme yolu kullanılır; sınır varken akıştan okunup sınırlanır.
    public func fetchFile(_ url: String, headers: [String: String], range: ClosedRange<Int64>?, to dest: URL,
                          abort: AbortHandle, progress: @escaping (Int64) -> Void) async throws -> FetchedFile {
        if limiter.bytesPerSecond <= 0, let ff = inner as? FileFetching {
            return try await ff.fetchFile(url, headers: headers, range: range, to: dest, abort: abort, progress: progress)
        }
        return try await streamToFile(url, headers: headers, range: range, to: dest, abort: abort, progress: progress)
    }

    final class Throttled: ByteSource {
        let inner: ByteSource; let limiter: RateLimiter
        init(_ i: ByteSource, _ l: RateLimiter) { inner = i; limiter = l }
        func read(max: Int) async throws -> Data? {
            let d = try await inner.read(max: max)
            if let d { await limiter.consume(d.count) }
            return d
        }
        func cancel() { inner.cancel() }
    }
}
