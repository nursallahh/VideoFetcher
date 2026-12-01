import XCTest
@testable import VideoFetcherCore

/// Gerçek ağ üzerinden uçtan uca indirme: iOS'taki istemcinin (URLSessionFetcher: HLS parçaları indirme göreviyle,
/// doğrudan dosya akışla) gerçek bir CDN'de 96–128 bağlantıyla takılmadan bitirdiğini doğrular.
/// Yalnızca `VF_NET_TESTS=1` iken çalışır (CI'da macOS); site erişilemezse atlanır.
final class NetworkTests: XCTestCase {
    var work: URL!
    override func setUpWithError() throws {
        guard ProcessInfo.processInfo.environment["VF_NET_TESTS"] == "1" else { throw XCTSkip("VF_NET_TESTS=1 değil: gerçek ağ testi atlandı") }
        work = tempDir("net")
    }
    override func tearDown() { if let work { FileIO.delete(work) } }

    func testRealHlsWith96ConnectionsCompletesWithoutStall() async throws {
        let http = URLSessionFetcher()
        let master = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        guard let text = try? await http.fetchText(master, [:]) else { throw XCTSkip("test akışına erişilemedi") }
        var parsed = try HlsParser.parse(text, baseUrl: master, pageTitle: "test", headers: [:])
        if parsed.isMaster {
            let best = parsed.variants.max { ($0.bandwidthBps ?? 0) < ($1.bandwidthBps ?? 0) }!
            parsed = try HlsParser.parse(try await http.fetchText(best.url, [:]), baseUrl: best.url, pageTitle: "test", headers: [:])
        }
        let segs = Array(parsed.segments.prefix(150))
        XCTAssertGreaterThan(segs.count, 20)
        let stats = JobStats()
        let log = ProgressLog()
        let t0 = nowMs()
        let files = try await JobStats.$current.withValue(stats) {
            try await HlsSegmentDownloader(http, stallMs: 8_000, maxChannels: 96).download(segs, [:], work.appendingPathComponent("hls"), log.listener)
        }
        let secs = Double(nowMs() - t0) / 1000
        let bytes = files.reduce(Int64(0)) { $0 + FileIO.size($1) }
        print("NET-HLS \(segs.count) parça · \(Format.bytes(bytes)) · \(f1(secs)) sn · \(f1(Double(bytes) / 1_048_576 / secs)) MB/s · \(stats.summary())")
        for e in stats.events.get { print("NET-HLS olay: \(e)") }
        XCTAssertEqual(segs.count, files.count)
        XCTAssertTrue(files.allSatisfy { FileIO.size($0) > 0 })
        XCTAssertTrue(log.bytesMonotonic)
        XCTAssertLessThan(secs, 180, "çok yavaş ya da takıldı")
        // TS parçası 0x47 eşitleme baytıyla başlar.
        XCTAssertEqual(0x47, bytesOf(files[0]).first)
    }

    func testRealDirectFileWithManyConnectionsMatchesSize() async throws {
        let http = URLSessionFetcher()
        let url = "https://download.blender.org/peach/bigbuckbunny_movies/BigBuckBunny_320x180.mp4"
        let rd = RangeDownloader(http, stallMs: 8_000)
        guard let probe = try? await rd.probe(url, [:]), let total = probe.totalBytes, probe.supportsRange else { throw XCTSkip("test dosyasına erişilemedi") }
        let stats = JobStats()
        let log = ProgressLog()
        let t0 = nowMs()
        let out = try await JobStats.$current.withValue(stats) {
            try await rd.download(url, [:], work.appendingPathComponent("bbb.mp4"), log.listener)
        }
        let secs = Double(nowMs() - t0) / 1000
        print("NET-MP4 \(Format.bytes(total)) · \(f1(secs)) sn · \(f1(Double(total) / 1_048_576 / secs)) MB/s · \(stats.summary())")
        for e in stats.events.get { print("NET-MP4 olay: \(e)") }
        XCTAssertEqual(total, FileIO.size(out))
        XCTAssertTrue(log.bytesMonotonic)
        XCTAssertLessThan(secs, 240, "çok yavaş ya da takıldı")
        XCTAssertEqual(Array("ftyp".utf8), Array(bytesOf(out)[4..<8]))
    }
}
