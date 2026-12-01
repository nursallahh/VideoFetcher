import XCTest
@testable import VideoFetcherCore

/// Android `CdnSimTests.kt` karşılığı: bağlantı başına hız sınırı, eşzamanlı bağlantı sınırı (429/403/kopma),
/// rastgele kesilme, takılma, yük altında Range'i yok sayma, dönen ETag. Her denemede: dosya birebir doğru mu,
/// ilerleme geri gitti mi, fazladan ne kadar veri çekildi.
final class CdnSimTests: XCTestCase {
    var work: URL!
    override func setUp() { work = tempDir("cdn") }
    override func tearDown() { FileIO.delete(work) }

    struct Run { let secs: Double; let mbps: Double; let overfetch: Double; let monotonic: Bool; let peak: Int }

    func run(_ cdn: Cdn, _ label: String, resume: Bool = true, stallMs: Int64 = 8_000) async throws -> Run {
        let dest = work.appendingPathComponent("\(label).mp4")
        let log = ProgressLog()
        let t0 = nowMs()
        try await RangeDownloader(cdn, retryDelayMs: 50, stallMs: stallMs).download(cdn.url, [:], dest, log.listener, resume: resume)
        let secs = Double(nowMs() - t0) / 1000
        XCTAssertTrue(bytesOf(dest) == cdn.data, "\(label): içerik bozuk")
        let r = Run(secs: secs, mbps: Double(cdn.size) / 1_048_576 / secs, overfetch: Double(cdn.served.value) / Double(cdn.size),
                    monotonic: log.bytesMonotonic, peak: cdn.peak.value)
        print("CDN[\(label)] \(f1(r.secs)) sn · \(f1(r.mbps)) MB/s · fazladan ×\(f2(r.overfetch)) · geri gitmedi=\(r.monotonic) · en çok \(r.peak) bağlantı · \(cdn.requests.value) istek")
        FileIO.delete(dest)
        return r
    }

    func testPerConnectionCapScalesWithChannels() async throws {
        let cdn = Cdn(24 * 1024 * 1024)
        let r = try await run(cdn, "hız-sınırlı")
        XCTAssertGreaterThan(r.mbps, 10, "paralel indirme ölçeklenmedi")
        XCTAssertTrue(r.monotonic)
        XCTAssertLessThan(r.overfetch, 1.1)
    }

    func testConnectionLimitWith429DoesNotFailOrRestart() async throws {
        let cdn = Cdn(16 * 1024 * 1024); cdn.maxConcurrent = 8; cdn.overLimit = "429"; cdn.perConnBytesPerSec = 4 * 1024 * 1024
        let r = try await run(cdn, "8-bağlantı-429")
        XCTAssertTrue(r.monotonic); XCTAssertLessThan(r.overfetch, 1.15)
    }

    func testConnectionLimitWith403IsTreatedAsThrottle() async throws {
        let cdn = Cdn(16 * 1024 * 1024); cdn.maxConcurrent = 6; cdn.overLimit = "403"; cdn.perConnBytesPerSec = 4 * 1024 * 1024
        let r = try await run(cdn, "6-bağlantı-403")
        XCTAssertTrue(r.monotonic); XCTAssertLessThan(r.overfetch, 1.15)
    }

    func testConnectionResetsAndCutsRecover() async throws {
        let cdn = Cdn(16 * 1024 * 1024); cdn.maxConcurrent = 12; cdn.overLimit = "reset"; cdn.cutProbability = 0.15; cdn.perConnBytesPerSec = 4 * 1024 * 1024
        let r = try await run(cdn, "kopmalar", stallMs: 1_500)
        XCTAssertTrue(r.monotonic); XCTAssertLessThan(r.overfetch, 1.4)
    }

    func testStalledConnectionsAreCutAndResumed() async throws {
        let cdn = Cdn(16 * 1024 * 1024); cdn.stallProbability = 0.10; cdn.perConnBytesPerSec = 4 * 1024 * 1024
        let r = try await run(cdn, "takılmalar", stallMs: 1_500)
        XCTAssertTrue(r.monotonic); XCTAssertLessThan(r.overfetch, 1.1)
        XCTAssertLessThan(r.secs, 20, "takılan bağlantı beklendi")
    }

    func testExpiredLinkFailsClearlyAndKeepsPartial() async throws {
        let cdn = Cdn(48 * 1024 * 1024); cdn.perConnBytesPerSec = 1 * 1024 * 1024
        let dest = work.appendingPathComponent("exp.mp4")
        let log = ProgressLog()
        let l = log.listener
        let t = Task { try await RangeDownloader(cdn, retryDelayMs: 50).download(cdn.url, [:], dest, l, resume: true) }
        try await eventually(30_000) { log.all.contains { ($0.fraction ?? 0) > 0.05 } }
        let t0 = nowMs(); cdn.expired.set(true)
        do { _ = try await t.value; XCTFail("hata bekleniyordu") } catch let e as DownloadError {
            XCTAssertEqual(403, e.httpCode)
        }
        let secs = Double(nowMs() - t0) / 1000
        XCTAssertLessThan(secs, 60, "çok uzun denedi")
        XCTAssertTrue(FileIO.exists(work.appendingPathComponent("exp.mp4.part")), "inen kısım silindi")
    }

    func runHls(_ cdn: Cdn, _ label: String, _ segSize: Int) async throws -> Run {
        var segs: [HlsSegment] = []
        for i in 0..<(cdn.size / segSize) {
            let lo = Int64(i * segSize), hi = Int64((i + 1) * segSize - 1)
            segs.append(HlsSegment(index: i, url: cdn.url, durationSeconds: 4, byteRange: lo...hi))
        }
        let dir = work.appendingPathComponent(label)
        let log = ProgressLog()
        let t0 = nowMs()
        let files = try await HlsSegmentDownloader(cdn, retryDelayMs: 50, stallMs: 1_500).download(segs, [:], dir, log.listener)
        let secs = Double(nowMs() - t0) / 1000
        var joined: [UInt8] = []; joined.reserveCapacity(cdn.size)
        for f in files { joined += bytesOf(f) }
        XCTAssertTrue(joined == cdn.data, "\(label): içerik bozuk")
        let r = Run(secs: secs, mbps: Double(cdn.size) / 1_048_576 / secs, overfetch: Double(cdn.served.value) / Double(cdn.size), monotonic: log.bytesMonotonic, peak: cdn.peak.value)
        print("HLS[\(label)] \(f1(r.secs)) sn · \(f1(r.mbps)) MB/s · fazladan ×\(f2(r.overfetch)) · en çok \(r.peak) bağlantı")
        return r
    }

    func testHlsScalesAndSurvivesLimitsCutsAndStalls() async throws {
        let fast = Cdn(16 * 1024 * 1024); fast.perConnBytesPerSec = 256 * 1024
        let r1 = try await runHls(fast, "hls-hızlı", 256 * 1024)
        XCTAssertTrue(r1.monotonic); XCTAssertGreaterThanOrEqual(r1.peak, 32, "HLS kanal")
        let hard = Cdn(8 * 1024 * 1024); hard.maxConcurrent = 10; hard.overLimit = "403"; hard.cutProbability = 0.1; hard.stallProbability = 0.05; hard.perConnBytesPerSec = 2 * 1024 * 1024
        let r2 = try await runHls(hard, "hls-zor", 256 * 1024)
        XCTAssertTrue(r2.monotonic); XCTAssertLessThan(r2.secs, 45)
    }

    func testOneBadSegmentDoesNotStopOthersAndOrderIsKept() async throws {
        let cdn = Cdn(8 * 1024 * 1024); cdn.perConnBytesPerSec = 4 * 1024 * 1024
        cdn.badStart = 37 * 128 * 1024; cdn.badCount.set(30)
        let r = try await runHls(cdn, "hls-bozuk-kanal", 128 * 1024)
        XCTAssertTrue(r.monotonic)
        let d = Cdn(16 * 1024 * 1024); d.perConnBytesPerSec = 4 * 1024 * 1024
        d.badStart = 5 * 1024 * 1024; d.badCount.set(30)
        let r2 = try await run(d, "bozuk-kanal")
        XCTAssertTrue(r2.monotonic)
    }

    func testSourceRacePicksFastestMirror() async throws {
        let slow = Cdn(8 * 1024 * 1024), fast = Cdn(8 * 1024 * 1024)
        slow.perConnBytesPerSec = 300 * 1024; fast.perConnBytesPerSec = 3 * 1024 * 1024
        // İki sunucuyu tek istemcide birleştir: adrese göre yönlendir.
        final class Two: HttpFetcher {
            let a: Cdn, b: Cdn
            init(_ a: Cdn, _ b: Cdn) { self.a = a; self.b = b }
            func open(_ url: String, headers: [String: String], method: String, range: ClosedRange<Int64>?) async throws -> HttpResponse {
                try await (url.contains("slow") ? a : b).open(url, headers: headers, method: method, range: range)
            }
        }
        let a = MediaCandidate(id: "yavaş", url: "http://slow.test/video.mp4", title: "Film", protocol: .DirectFile)
        let b = MediaCandidate(id: "hızlı", url: "http://fast.test/video.mp4", title: "Film", protocol: .DirectFile)
        let r = await SourceRace(Two(slow, fast)).rank([a, b])
        XCTAssertEqual("hızlı", r.first?.candidateId)
    }

    func testManyChannelsOnFastCdn() async throws {
        // Bağlantı başına 512 KB/s, sınırsız eşzamanlılık, 160 MB: hız ancak 100+ kanalla elde edilir (Kotlin testiyle aynı ölçek).
        let cdn = Cdn(160 * 1024 * 1024); cdn.perConnBytesPerSec = 512 * 1024
        let r = try await run(cdn, "100+kanal")
        XCTAssertGreaterThanOrEqual(r.peak, 96, "yeterince kanal açılmadı")
        XCTAssertTrue(r.monotonic); XCTAssertLessThan(r.overfetch, 1.05)
        XCTAssertGreaterThan(r.mbps, 25, "yavaş")
    }

    func testRangeIgnoredUnderLoadDoesNotRestartFromZero() async throws {
        let cdn = Cdn(16 * 1024 * 1024); cdn.ignoreRangeUnderLoadProbability = 0.05; cdn.perConnBytesPerSec = 8 * 1024 * 1024
        let r = try await run(cdn, "yükte-200")
        XCTAssertTrue(r.monotonic)
        XCTAssertLessThan(r.overfetch, 3.0, "baştan başladı")
    }

    func testRotatingEtagStillResumes() async throws {
        let cdn = Cdn(16 * 1024 * 1024); cdn.rotatingEtag = true; cdn.perConnBytesPerSec = 512 * 1024
        let dest = work.appendingPathComponent("etag.mp4")
        let log = ProgressLog()
        let l = log.listener
        let t = Task { try await RangeDownloader(cdn, retryDelayMs: 50).download(cdn.url, [:], dest, l, resume: true) }
        try await eventually(60_000) { log.all.contains { ($0.fraction ?? 0) > 0.4 } }
        t.cancel(); _ = try? await t.value
        let before = cdn.served.value
        cdn.perConnBytesPerSec = 16 * 1024 * 1024
        try await RangeDownloader(cdn, retryDelayMs: 50).download(cdn.url, [:], dest, nil, resume: true)
        XCTAssertTrue(bytesOf(dest) == cdn.data)
        let again = Double(cdn.served.value - before) / Double(cdn.size)
        print("CDN[etag-dönen] devamda yeniden çekilen ×\(f2(again))")
        XCTAssertLessThan(again, 0.8, "farklı ETag yüzünden baştan indirdi")
    }

    /// Hiç veri göndermeyen sunucu: indirici sonsuza kadar beklemez; bağlantıları yeniler, sonra 408 ile durur
    /// (uygulama bu hatada videoyu sayfadan tazeler).
    func testSilentServerIsDetected() async throws {
        let cdn = Cdn(4 * 1024 * 1024); cdn.perConnBytesPerSec = 4 * 1024 * 1024
        var segs: [HlsSegment] = []
        for i in 0..<16 {
            let lo = Int64(i) * 262_144, hi = Int64(i + 1) * 262_144 - 1
            segs.append(HlsSegment(index: i, url: cdn.url, durationSeconds: 4, byteRange: lo...hi))
        }
        cdn.hangOpen.set(true)
        let stats = JobStats()
        let t0 = nowMs()
        do {
            _ = try await JobStats.$current.withValue(stats) {
                try await HlsSegmentDownloader(cdn, retryDelayMs: 50, stallMs: 600, quietResetMs: 1_000).download(segs, [:], work.appendingPathComponent("sessiz"), nil)
            }
            XCTFail("hata bekleniyordu")
        } catch let e as DownloadError {
            XCTAssertEqual(408, e.httpCode, e.message)
        }
        XCTAssertLessThan(nowMs() - t0, 20_000)
        XCTAssertTrue(stats.events.get.contains { $0.contains("veri yok") }, "\(stats.events.get)")
        // Aynısı doğrudan dosyada.
        let t1 = nowMs()
        do {
            _ = try await RangeDownloader(cdn, retryDelayMs: 50, stallMs: 600, quietResetMs: 1_000).download(cdn.url, [:], work.appendingPathComponent("sessiz.mp4"), nil)
            XCTFail("hata bekleniyordu")
        } catch let e as DownloadError {
            XCTAssertEqual(408, e.httpCode, e.message)
        }
        XCTAssertLessThan(nowMs() - t1, 20_000)
    }
}
