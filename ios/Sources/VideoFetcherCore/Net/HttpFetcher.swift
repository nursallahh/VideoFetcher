import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Yanıt gövdesi: parça parça okunur; `nil` dosya sonu.
public protocol ByteSource: AnyObject {
    func read(max: Int) async throws -> Data?
    /// Okumayı başka görevden keser (takılan bağlantı); bekleyen `read` hata fırlatır.
    func cancel()
}

public final class HttpResponse {
    public let code: Int
    /// Başlık adları küçük harfle.
    public let headers: [String: String]
    public let body: ByteSource?
    public let finalUrl: String

    public init(code: Int, headers: [String: String], body: ByteSource?, finalUrl: String) {
        self.code = code; self.finalUrl = finalUrl; self.body = body
        var h: [String: String] = [:]
        for (k, v) in headers { h[k.lowercased()] = v }
        self.headers = h
    }

    public func header(_ name: String) -> String? { headers[name.lowercased()] }
    public var contentLength: Int64? { header("Content-Length").flatMap { Int64($0.trimmed) }.flatMap { $0 >= 0 ? $0 : nil } }
    public var contentType: String { header("Content-Type") ?? "" }
    /// "bytes 0-99/1234" → (0, 99, 1234); toplam "*" ise nil.
    public var contentRange: (first: Int64, last: Int64, total: Int64?)? {
        guard let h = header("Content-Range"), let m = HttpResponse.crRe.find(h),
              let a = Int64(m[1]), let b = Int64(m[2]) else { return nil }
        return (a, b, Int64(m[3]))
    }
    private static let crRe = Rx(#"bytes\s+(\d+)-(\d+)/(\d+|\*)"#)

    public func close() { body?.cancel() }
    public func abort() { body?.cancel() }

    /// Gövdenin tamamı (en çok `max` bayt).
    public func readAll(max: Int = 8 << 20) async throws -> Data {
        guard let body else { return Data() }
        var out = Data()
        while out.count < max {
            guard let chunk = try await body.read(max: min(256 * 1024, max - out.count)) else { break }
            out.append(chunk)
        }
        if out.count > max { out = out.prefix(max) }
        return out
    }
}

/// Ağ soyutlaması: uygulamada URLSession, testlerde bellek içi sahte sunucu.
public protocol HttpFetcher: AnyObject {
    /// `range`: kapalı bayt aralığı; `rangeFrom`: açık uçlu ("bytes=N-").
    func open(_ url: String, headers: [String: String], method: String, range: ClosedRange<Int64>?) async throws -> HttpResponse
}

/// Bir isteği keser; kesme, eylem atanmadan önce istenirse atandığı anda uygulanır.
public final class AbortHandle: @unchecked Sendable {
    private let lock = NSLock()
    private var action: (() -> Void)?
    private var aborted = false
    public init() {}
    public func set(_ a: @escaping () -> Void) {
        lock.lock(); let was = aborted; if !was { action = a }; lock.unlock()
        if was { a() }
    }
    public func abort() {
        lock.lock(); aborted = true; let a = action; action = nil; lock.unlock()
        a?()
    }
}

/// Dosyaya indirilmiş yanıt. Başlık adları küçük harfle.
public struct FetchedFile: Sendable {
    public let code: Int
    public let headers: [String: String]
    public let bytes: Int64
    public let finalUrl: String
    public init(code: Int, headers: [String: String], bytes: Int64, finalUrl: String) {
        var h: [String: String] = [:]
        for (k, v) in headers { h[k.lowercased()] = v }
        self.code = code; self.headers = h; self.bytes = bytes; self.finalUrl = finalUrl
    }
    public var contentLength: Int64? { headers["content-length"].flatMap { Int64($0.trimmed) }.flatMap { $0 >= 0 ? $0 : nil } }
}

/// Yanıtı doğrudan dosyaya indirebilen istemci (iOS'ta URLSession indirme görevi: tamponlama ve geri basınç
/// işletim sistemindedir). `progress` yalnızca 2xx yanıtın gövdesi için çağrılır. Yanıt 2xx değilse gövde yazılmaz.
public protocol FileFetching: AnyObject {
    func fetchFile(_ url: String, headers: [String: String], range: ClosedRange<Int64>?, to dest: URL,
                   abort: AbortHandle, progress: @escaping (Int64) -> Void) async throws -> FetchedFile
}

public extension HttpFetcher {
    /// Dosyaya indirir: istemci `FileFetching` ise onun yoluyla, değilse akıştan okuyarak.
    func download(_ url: String, headers: [String: String], range: ClosedRange<Int64>?, to dest: URL,
                  abort: AbortHandle, progress: @escaping (Int64) -> Void) async throws -> FetchedFile {
        if let ff = self as? FileFetching { return try await ff.fetchFile(url, headers: headers, range: range, to: dest, abort: abort, progress: progress) }
        return try await streamToFile(url, headers: headers, range: range, to: dest, abort: abort, progress: progress)
    }

    func streamToFile(_ url: String, headers: [String: String], range: ClosedRange<Int64>?, to dest: URL,
                      abort: AbortHandle, progress: @escaping (Int64) -> Void) async throws -> FetchedFile {
        // Yanıt başlığı beklenirken de kesilebilsin: istek ayrı bir görevde açılır.
        let opener = Task { try await self.open(url, headers: headers, method: "GET", range: range) }
        abort.set { opener.cancel() }
        let r: HttpResponse
        do { r = try await withTaskCancellationHandler { try await opener.value } onCancel: { opener.cancel() } }
        catch is CancellationError where !Task.isCancelled { throw DownloadError(.Timeout, "Sunucu yanıt başlığını göndermedi.") }
        defer { r.close() }
        abort.set { r.abort() }
        guard (200...299).contains(r.code) else { return FetchedFile(code: r.code, headers: r.headers, bytes: 0, finalUrl: r.finalUrl) }
        let out = try FileIO.openForWriting(dest, truncate: true)
        defer { try? out.close() }
        var written: Int64 = 0
        if let input = r.body {
            while let d = try await input.read(max: RangeDownloader.BUFFER) {
                try Task.checkCancellation()
                try withPool { try out.write(contentsOf: d) }; written += Int64(d.count)
                progress(Int64(d.count))
            }
        }
        return FetchedFile(code: r.code, headers: r.headers, bytes: written, finalUrl: r.finalUrl)
    }
}

public extension HttpFetcher {
    func open(_ url: String, headers: [String: String] = [:]) async throws -> HttpResponse {
        try await open(url, headers: headers, method: "GET", range: nil)
    }

    /// Manifest gibi küçük metinler (en çok `maxBytes`).
    func fetchText(_ url: String, _ headers: [String: String], maxBytes: Int = 8 << 20) async throws -> String {
        let r = try await open(url, headers: headers, method: "GET", range: nil)
        defer { r.close() }
        guard (200...299).contains(r.code) else { throw httpError(r.code, url) }
        let d = try await r.readAll(max: maxBytes)
        return String(decoding: d, as: UTF8.self)
    }

    func fetchData(_ url: String, _ headers: [String: String], maxBytes: Int = 8 << 20) async throws -> Data {
        let r = try await open(url, headers: headers, method: "GET", range: nil)
        defer { r.close() }
        guard (200...299).contains(r.code) else { throw httpError(r.code, url) }
        return try await r.readAll(max: maxBytes)
    }

    /// JSON API (başarısızlıkta nil).
    func json(_ url: String, _ headers: [String: String], maxBytes: Int = 2 << 20) async -> Any? {
        guard let r = try? await open(url, headers: headers, method: "GET", range: nil) else { return nil }
        defer { r.close() }
        guard (200...299).contains(r.code), let d = try? await r.readAll(max: maxBytes) else { return nil }
        return Json.decode(d)
    }
}

public func httpError(_ code: Int, _ url: String) -> DownloadError {
    switch code {
    case 401, 403: return DownloadError(.Http, "Sunucu erişimi reddetti (HTTP \(code)). Bağlantının süresi dolmuş olabilir; videoyu tarayıcıda yeniden açıp tekrar yakalayın.", httpCode: code)
    case 404, 410: return DownloadError(.NotFound, "Dosya sunucuda bulunamadı (HTTP \(code)).", httpCode: code)
    case 416: return DownloadError(.Http, "Sunucu istenen aralığı kabul etmedi (HTTP 416).", httpCode: code)
    case 429, 503: return DownloadError(.Http, "Sunucu şu an yoğun (HTTP \(code)). Biraz bekleyip yeniden deneyin.", httpCode: code)
    default: return DownloadError(.Http, "Sunucu hata döndürdü (HTTP \(code)): \(Urls.redact(url))", httpCode: code)
    }
}

// MARK: - URLSession uygulaması

/// URLSession tabanlı akışlı istemci (iOS, macOS, Windows, Linux).
/// - `Accept-Encoding: identity`: sıkıştırma Content-Length/Range'i bozmasın.
/// - Yönlendirmeler URLSession tarafından izlenir; `finalUrl` son adrestir.
public final class URLSessionFetcher: NSObject, HttpFetcher, FileFetching, URLSessionDataDelegate, URLSessionDownloadDelegate, @unchecked Sendable {
    public static let defaultUA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1"

    /// Oturum havuzu. HTTP/2'de bir oturum aynı sunucuya TEK TCP bağlantısı açar ve bütün istekleri onun içinde
    /// çoğullar: 64 "bağlantı" aslında tek akış olur ve kayıplı Wi-Fi'da tek TCP akışı ~50 Mbit/sn'de tıkanır.
    /// İstekler oturumlara sırayla dağıtılır; her oturum kendi TCP bağlantısını açar (HTTP/1.1'de fark etmez).
    private var sessions: [URLSession] = []
    private let rr = AtomicInt()
    private let userAgent: String
    private let lock = NSLock()
    private var streams: [ObjectIdentifier: StreamState] = [:]
    private var downloads: [ObjectIdentifier: DownloadState] = [:]
    private var taskStats: [ObjectIdentifier: JobStats] = [:]
    private let connectTimeout: TimeInterval
    public static let defaultSessions = 24

    /// HTTP/3 (QUIC) kullanma. Bir QUIC bağlantısı onlarca isteği tek UDP akışında taşır; bazı modem/operatörlerde bu akış
    /// düşünce içindeki bütün istekler aynı anda "-1005 bağlantı koptu" ile ölüyor (Ayrıntılar'da topluca görülen hata).
    /// Herkese açık bir "h3 kapalı" ayarı yok: URLSession sunucunun Alt-Svc başlığını görünce h3'e geçiyor. Bu yüzden
    /// oturumlar geçici (ephemeral) açılır, h3 kullanan oturum hemen emekliye ayrılır ve yerine taze bir oturum açılır;
    /// taze oturum ilk isteklerini yine TCP ile yapar.
    public static var avoidHTTP3 = true
    /// Bir oturuma verilecek en çok istek: Alt-Svc öğrenilmeden önce oturum yenilenir (el sıkışma maliyeti 1/N).
    public static var requestsPerSession = 12

    private var sessionUses: [Int] = []
    private var retired = Set<ObjectIdentifier>()
    private var queues: [OperationQueue] = []
    private let maxPerHost: Int
    private let readTimeout: TimeInterval

    private func makeSession(_ i: Int) -> URLSession {
        let cfg = Self.avoidHTTP3 ? URLSessionConfiguration.ephemeral : URLSessionConfiguration.default
        cfg.httpMaximumConnectionsPerHost = maxPerHost
        cfg.timeoutIntervalForRequest = readTimeout
        cfg.timeoutIntervalForResource = 7 * 24 * 3600
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.urlCache = nil
        cfg.httpCookieStorage = nil
        cfg.httpShouldSetCookies = false
        return URLSession(configuration: cfg, delegate: self, delegateQueue: queues[i])
    }

    public init(userAgent: String = URLSessionFetcher.defaultUA, connectTimeout: TimeInterval = 15, readTimeout: TimeInterval = 30, maxPerHost: Int = 128,
                sessions: Int = URLSessionFetcher.defaultSessions) {
        self.userAgent = userAgent
        self.connectTimeout = connectTimeout
        self.maxPerHost = maxPerHost
        self.readTimeout = readTimeout
        super.init()
        for i in 0..<max(1, sessions) {
            let q = OperationQueue(); q.maxConcurrentOperationCount = 1
            queues.append(q)
            self.sessions.append(makeSession(i))
            sessionUses.append(0)
        }
    }

    deinit { for s in sessions { s.invalidateAndCancel() } }

    private func nextSession() -> URLSession {
        let i = (rr.increment() & Int.max) % sessions.count
        lock.lock(); defer { lock.unlock() }
        var s = sessions[i]
        if Self.avoidHTTP3 && (sessionUses[i] >= Self.requestsPerSession || retired.contains(ObjectIdentifier(s))) {
            retired.remove(ObjectIdentifier(s))
            s.finishTasksAndInvalidate()          // süren istekler biter, yeni istek yeni oturuma gider
            s = makeSession(i); sessions[i] = s; sessionUses[i] = 0
        }
        sessionUses[i] += 1
        return s
    }

    private func track(_ task: URLSessionTask) {
        if let st = JobStats.current { lock.lock(); taskStats[ObjectIdentifier(task)] = st; lock.unlock() }
    }

    #if !canImport(FoundationNetworking)
    /// Hangi protokolle (h2, h3, http/1.1) indirildiği: Ayrıntılar'da gösterilir.
    public func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
        let p = metrics.transactionMetrics.last?.networkProtocolName ?? ""
        lock.lock()
        let st = taskStats.removeValue(forKey: ObjectIdentifier(task))
        if Self.avoidHTTP3 && p.hasPrefix("h3") { retired.insert(ObjectIdentifier(session)) }
        lock.unlock()
        guard let st, !p.isBlank else { return }
        st.protocols.withLock { $0[p, default: 0] += 1 }
    }
    #endif

    private func request(_ url: String, _ headers: [String: String], _ method: String, _ range: ClosedRange<Int64>?) throws -> URLRequest {
        guard let u = URL(string: url), let scheme = u.scheme?.lowercased(), scheme == "http" || scheme == "https" else {
            throw DownloadError(.InvalidInput, "Bağlantı adresi geçersiz.")
        }
        var req = URLRequest(url: u)
        req.httpMethod = method
        req.timeoutInterval = connectTimeout * 2
        req.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        for (k, v) in headers {
            let lk = k.lowercased()
            if lk == "host" || lk == "content-length" || lk == "accept-encoding" || lk == "range" { continue }
            req.setValue(v, forHTTPHeaderField: k)
        }
        if let range { req.setValue("bytes=\(range.lowerBound)-\(range.upperBound)", forHTTPHeaderField: "Range") }
        return req
    }

    public func fetchFile(_ url: String, headers: [String: String], range: ClosedRange<Int64>?, to dest: URL,
                          abort: AbortHandle, progress: @escaping (Int64) -> Void) async throws -> FetchedFile {
        let req = try request(url, headers, "GET", range)
        let task = nextSession().downloadTask(with: req)
        track(task)
        let st = DownloadState(dest: dest, originalUrl: url, progress: progress)
        lock.lock(); downloads[ObjectIdentifier(task)] = st; lock.unlock()
        abort.set { task.cancel() }
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<FetchedFile, Error>) in
                st.setContinuation(cont)
                task.resume()
            }
        } onCancel: { task.cancel() }
    }

    public func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
                           totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        guard let st = download(downloadTask) else { return }
        let code = (downloadTask.response as? HTTPURLResponse)?.statusCode ?? 200
        if (200...299).contains(code) { st.progress(bytesWritten) }
    }

    public func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        guard let st = download(downloadTask) else { return }
        let http = downloadTask.response as? HTTPURLResponse
        let code = http?.statusCode ?? 200
        var headers: [String: String] = [:]
        for (k, v) in http?.allHeaderFields ?? [:] { headers[String(describing: k)] = String(describing: v) }
        // Geçici dosya bu çağrı bitince silinir: hemen taşınmalı.
        var bytes: Int64 = 0
        var moveError: Error? = nil
        if (200...299).contains(code) {
            FileIO.delete(st.dest)
            do { try FileManager.default.moveItem(at: location, to: st.dest); bytes = FileIO.size(st.dest) } catch { moveError = error }
        }
        st.finished(FetchedFile(code: code, headers: headers, bytes: bytes, finalUrl: downloadTask.response?.url?.absoluteString ?? st.originalUrl), moveError)
    }

    private func download(_ task: URLSessionTask) -> DownloadState? {
        lock.lock(); defer { lock.unlock() }
        return downloads[ObjectIdentifier(task)]
    }

    /// İndirme görevinin sonucu; `didComplete` ile devam ettirilir.
    final class DownloadState: @unchecked Sendable {
        let dest: URL
        let originalUrl: String
        let progress: (Int64) -> Void
        private let lock = NSLock()
        private var cont: CheckedContinuation<FetchedFile, Error>?
        private var result: FetchedFile?
        private var moveError: Error?
        init(dest: URL, originalUrl: String, progress: @escaping (Int64) -> Void) { self.dest = dest; self.originalUrl = originalUrl; self.progress = progress }
        func setContinuation(_ c: CheckedContinuation<FetchedFile, Error>) { lock.lock(); cont = c; lock.unlock() }
        func finished(_ r: FetchedFile, _ e: Error?) { lock.lock(); result = r; moveError = e; lock.unlock() }
        func complete(_ error: Error?) {
            lock.lock(); let c = cont; cont = nil; let r = result; let me = moveError; lock.unlock()
            guard let c else { return }
            if let me { c.resume(throwing: DownloadError(.Storage, "İnen parça kaydedilemedi: \(me.localizedDescription)")); return }
            if let error { c.resume(throwing: URLSessionFetcher.mapError(error)); return }
            if let r { c.resume(returning: r) } else { c.resume(throwing: DownloadError(.Network, "Sunucu yanıt vermedi.")) }
        }
    }

    static func mapError(_ e: Error) -> Error {
        if let d = e as? DownloadError { return d }
        let ns = e as NSError
        if ns.domain == NSURLErrorDomain {
            switch ns.code {
            case NSURLErrorCancelled: return DownloadError(.Network, "Bağlantı kesildi.", underlying: e)
            case NSURLErrorTimedOut: return DownloadError(.Timeout, "Sunucu zamanında yanıt vermedi. Daha sonra yeniden deneyin.", underlying: e)
            case NSURLErrorCannotFindHost, NSURLErrorDNSLookupFailed:
                return DownloadError(.Network, "Sunucu bulunamadı. İnternet bağlantınızı kontrol edin.", underlying: e)
            case NSURLErrorNotConnectedToInternet: return DownloadError(.Network, "İnternet bağlantısı yok.", underlying: e)
            case NSURLErrorNetworkConnectionLost:
                return DownloadError(.Network, "Bağlantı yolda koptu (-1005); yeniden deneniyor.", underlying: e)
            default: break
            }
        }
        return DownloadError(.Network, "Ağ bağlantısı kurulamadı (\(ns.code)). Bağlantınızı kontrol edip yeniden deneyin.", underlying: e)
    }

    public func open(_ url: String, headers: [String: String], method: String, range: ClosedRange<Int64>?) async throws -> HttpResponse {
        let req = try request(url, headers, method, range)
        let task = nextSession().dataTask(with: req)
        track(task)
        let st = StreamState(task: task)
        lock.lock(); streams[ObjectIdentifier(task)] = st; lock.unlock()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<HttpResponse, Error>) in
                st.setResponseContinuation(cont, originalUrl: url)
                task.resume()
            }
        } onCancel: {
            task.cancel()
        }
    }

    private func state(_ task: URLSessionTask) -> StreamState? {
        lock.lock(); defer { lock.unlock() }
        return streams[ObjectIdentifier(task)]
    }

    public func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                           completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        state(dataTask)?.didReceive(response)
        completionHandler(.allow)
    }

    public func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        state(dataTask)?.didReceive(data)
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        let st = streams.removeValue(forKey: ObjectIdentifier(task))
        let dl = downloads.removeValue(forKey: ObjectIdentifier(task))
        lock.unlock()
        st?.didComplete(error)
        dl?.complete(error)
    }

    /// Akış durumu: yanıt başlığı bir devamla, gövde parçaları bir kuyrukla aktarılır.
    final class StreamState: ByteSource, @unchecked Sendable {
        private let lock = NSLock()
        private let task: URLSessionDataTask
        private var responseCont: CheckedContinuation<HttpResponse, Error>?
        private var originalUrl = ""
        private var chunks: [Data] = []
        private var buffered = 0
        private var finished = false
        private var failure: Error?
        private var readCont: CheckedContinuation<Data?, Error>?
        private var readMax = Int.max
        private var suspended = false
        private static let highWater = 16 << 20

        init(task: URLSessionDataTask) { self.task = task }

        func setResponseContinuation(_ c: CheckedContinuation<HttpResponse, Error>, originalUrl: String) {
            lock.lock(); responseCont = c; self.originalUrl = originalUrl; lock.unlock()
        }

        func didReceive(_ response: URLResponse) {
            lock.lock(); let c = responseCont; responseCont = nil; lock.unlock()
            guard let c else { return }
            let http = response as? HTTPURLResponse
            var headers: [String: String] = [:]
            for (k, v) in http?.allHeaderFields ?? [:] { headers[String(describing: k)] = String(describing: v) }
            let isHead = task.originalRequest?.httpMethod == "HEAD"
            c.resume(returning: HttpResponse(code: http?.statusCode ?? 200, headers: headers, body: isHead ? nil : self,
                                             finalUrl: response.url?.absoluteString ?? originalUrl))
        }

        func didReceive(_ data: Data) {
            lock.lock()
            if let rc = readCont {
                readCont = nil
                var d = data
                if d.count > readMax { chunks.append(d.subdata(in: readMax..<d.count)); buffered += d.count - readMax; d = d.subdata(in: 0..<readMax) }
                lock.unlock(); rc.resume(returning: d); return
            }
            chunks.append(data); buffered += data.count
            // Okuyan yavaşsa bellek şişmesin: tampon dolunca akış duraklatılır.
            if buffered > StreamState.highWater && !suspended { suspended = true; task.suspend() }
            lock.unlock()
        }

        func didComplete(_ error: Error?) {
            lock.lock()
            finished = true
            if let error { failure = mapError(error) }
            let rc = readCont; readCont = nil
            let resp = responseCont; responseCont = nil
            let f = failure
            lock.unlock()
            if let resp { resp.resume(throwing: f ?? DownloadError(.Network, "Sunucu yanıt vermedi.")) }
            if let rc { if let f { rc.resume(throwing: f) } else { rc.resume(returning: nil) } }
        }

        private func mapError(_ e: Error) -> Error { URLSessionFetcher.mapError(e) }

        func read(max: Int) async throws -> Data? {
            try Task.checkCancellation()
            return try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { (c: CheckedContinuation<Data?, Error>) in
                    lock.lock()
                    if !chunks.isEmpty {
                        var d = chunks.removeFirst()
                        if d.count > max { chunks.insert(d.subdata(in: max..<d.count), at: 0); d = d.subdata(in: 0..<max) }
                        buffered -= d.count
                        if suspended && buffered < StreamState.highWater / 4 { suspended = false; task.resume() }
                        lock.unlock(); c.resume(returning: d); return
                    }
                    if finished { let f = failure; lock.unlock(); if let f { c.resume(throwing: f) } else { c.resume(returning: nil) }; return }
                    readCont = c; readMax = Swift.max(1, max)
                    if suspended { suspended = false; task.resume() }
                    lock.unlock()
                }
            } onCancel: { [weak self] in self?.cancel() }
        }

        func cancel() {
            lock.lock()
            let wasSuspended = suspended; suspended = false
            lock.unlock()
            if wasSuspended { task.resume() }
            task.cancel()
        }
    }
}
