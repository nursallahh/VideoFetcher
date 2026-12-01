import XCTest
@testable import VideoFetcherCore

/// Android `DownloadIntegrationTests.kt` karşılığı: sahte sunucu + ffmpeg ile üretilmiş gerçek medya.
/// HLS TS çıktıları uygulamadaki gibi saf Swift `TsToMp4` ile MP4'e çevrilir.
final class DownloadTests: XCTestCase {
    var server: MockServer!
    var work: URL!
    let log = ProgressLog()

    override func setUp() { server = MockServer(Fixtures.root); work = tempDir("work") }
    override func tearDown() { FileIO.delete(work) }

    func candidate(_ url: String, _ p: StreamProtocol = .DirectFile) -> MediaCandidate { MediaCandidate(id: "t", url: url, title: "Örnek Video", protocol: p) }
    var big: [UInt8] { bytesOf(Fixtures.root.appendingPathComponent("media/big.mp4")) }

    func testDirectParallelRangeDownloadIsByteExact() async throws {
        let out = try await RangeDownloader(server).download(server.url("media/big.mp4"), [:], work.appendingPathComponent("o.mp4"), log.listener)
        XCTAssertEqual(big, bytesOf(out))
        XCTAssertGreaterThanOrEqual(server.rangeRequests.value, 4, "paralel range kullanılmalı")
        XCTAssertFalse(FileIO.exists(URL(fileURLWithPath: out.path + ".part")))
        XCTAssertEqual(1.0, log.all.last!.fraction!, accuracy: 1e-9)
    }

    func testServerThatIgnoresRangeFallsBackWithoutCorruption() async throws {
        server.mode = .LyingRange
        let out = try await RangeDownloader(server, retryDelayMs: 10).download(server.url("media/big.mp4"), [:], work.appendingPathComponent("o.mp4"), nil)
        XCTAssertEqual(big, bytesOf(out))
    }

    func testNoRangeServerUsesSingleStreamWithProgress() async throws {
        server.mode = .NoRange
        let out = try await RangeDownloader(server).download(server.url("media/big.mp4"), [:], work.appendingPathComponent("o.mp4"), log.listener)
        XCTAssertEqual(big, bytesOf(out))
        XCTAssertGreaterThan(log.all.count, 3)
        XCTAssertTrue(log.fractionsMonotonic)
    }

    func testHeadRejectedStillDetectsRange() async throws {
        server.headMethodAllowed = false
        let p = try await RangeDownloader(server).probe(server.url("media/big.mp4"), [:])
        XCTAssertTrue(p.supportsRange); XCTAssertEqual(Int64(big.count), p.totalBytes)
    }

    func testFlakyConnectionRecoversByRetry() async throws {
        server.mode = .Flaky
        let out = try await RangeDownloader(server, retryDelayMs: 10).download(server.url("media/big.mp4"), [:], work.appendingPathComponent("o.mp4"), log.listener)
        XCTAssertEqual(big, bytesOf(out))
        XCTAssertEqual(1.0, log.all.last!.fraction!, accuracy: 1e-9)
    }

    func testNotFoundFailsCleanly() async throws {
        do {
            _ = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(candidate(server.url("media/yok.mp4")), work.appendingPathComponent("job"), { _ in })
            XCTFail("hata bekleniyordu")
        } catch let e as DownloadError { XCTAssertEqual(.NotFound, e.kind) }
        XCTAssertFalse(FileIO.exists(work.appendingPathComponent("job")), "iş klasörü temizlenmeli")
    }

    func testInsufficientStorageIsReportedBeforeDownloading() async throws {
        do {
            _ = try await RangeDownloader(server, freeSpace: { _ in 1024 * 1024 }).download(server.url("media/big.mp4"), [:], work.appendingPathComponent("o.mp4"), nil)
            XCTFail("hata bekleniyordu")
        } catch let e as DownloadError { XCTAssertEqual(.Storage, e.kind) }
        XCTAssertLessThanOrEqual(server.rangeRequests.value, 1)
        XCTAssertFalse(FileIO.exists(work.appendingPathComponent("o.mp4.part")))
    }

    func testCancellationRemovesPartialFiles() async throws {
        server.mode = .Slow
        let job = work.appendingPathComponent("job")
        let srv = server!, l = log.listener
        let t = Task { try await DownloadPipeline(http: srv, remuxer: TestRemuxer()).run(self.candidate(srv.url("media/big.mp4")), job, l) }
        try await eventually(10_000) { self.log.all.contains { ($0.fraction ?? 0) > 0.02 } }
        t.cancel()
        do { _ = try await t.value; XCTFail("iptal bekleniyordu") } catch {}
        try await sleepMs(300)
        XCTAssertFalse(FileIO.exists(job), "iptalde iş klasörü silinmeli")
    }

    func testRedirectIsFollowed() async throws {
        let out = try await RangeDownloader(server).download(server.url("redirect"), [:], work.appendingPathComponent("r.mp4"), nil)
        XCTAssertGreaterThan(FileIO.size(out), 0)
    }

    // MARK: ffmpeg gerektiren gerçek medya testleri

    func resolveStreams(_ url: String) async throws -> [MediaCandidate] {
        guard case .streams(let list, _) = try await CandidateResolver(server).analyzeLink(url) else { XCTFail("akış bekleniyordu"); return [] }
        return list.filter { !$0.audioOnly }
    }

    func testHlsMasterWithSeparateAudioProducesPlayableMp4() async throws {
        try requireFfmpeg()
        let streams = try await resolveStreams(server.url("hls/master.m3u8"))
        XCTAssertEqual(1, streams.count)
        let c = streams[0]
        XCTAssertEqual("640x360", c.resolution); XCTAssertEqual(900000, c.bandwidthBps)
        XCTAssertTrue(c.separateAudioUrl!.hasSuffix("/hls/a/index.m3u8"))
        XCTAssertTrue((11.0...13.0).contains(c.durationSeconds), "süre ≈ 12 sn")
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(c, work.appendingPathComponent("job"), log.listener)
        let pr = try Ffmpeg.probe(res.file)
        XCTAssertTrue(pr.streams.contains { $0.hasPrefix("h264") } && pr.streams.contains { $0.hasPrefix("aac") }, "\(pr.streams)")
        XCTAssertTrue((11.0...13.0).contains(pr.duration), "süre \(pr.duration)")
        XCTAssertEqual(true, res.hasAudio)
        XCTAssertTrue(log.fractionsMonotonic)
        XCTAssertEqual(1.0, log.all.last!.fraction!, accuracy: 1e-9)
    }

    func testHlsWithFakePngHeadersIsCleaned() async throws {
        try requireFfmpeg()
        let stats = JobStats()
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(candidate(server.url("hlsfake/index.m3u8"), .Hls), work.appendingPathComponent("job"), { _ in }, stats: stats)
        let pr = try Ffmpeg.probe(res.file)
        XCTAssertTrue(pr.streams.count == 2 && (11.0...13.0).contains(pr.duration), "\(pr.streams) \(pr.duration)")
        XCTAssertGreaterThan(stats.fakeHeaders.value, 0)
    }

    func testHlsFmp4IsRemuxed() async throws {
        try requireFfmpeg()
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(candidate(server.url("hlsfmp4/index.m3u8"), .Hls), work.appendingPathComponent("job"), { _ in })
        let pr = try Ffmpeg.probe(res.file)
        XCTAssertTrue(pr.streams.count == 2 && (11.0...13.0).contains(pr.duration), "\(pr.streams)")
    }

    func testHlsByteRangeSingleFile() async throws {
        try requireFfmpeg()
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(candidate(server.url("hlsbyterange/index.m3u8"), .Hls), work.appendingPathComponent("job"), { _ in })
        let pr = try Ffmpeg.probe(res.file)
        XCTAssertTrue(pr.streams.count == 2 && (11.0...13.0).contains(pr.duration), "\(pr.streams)")
        XCTAssertLessThan(Double(FileIO.size(res.file)), Double(FileIO.size(Fixtures.root.appendingPathComponent("media/sample.mp4"))) * 1.5)
    }

    func testHlsSegmentFailureMidwayRetriesAndCompletes() async throws {
        try requireFfmpeg()
        server.mode = .Flaky; server.flakyCutBytes = 4096
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer(), hls: HlsSegmentDownloader(server, retryDelayMs: 10))
            .run(candidate(server.url("hlsmuxed/index.m3u8"), .Hls), work.appendingPathComponent("job"), { _ in })
        XCTAssertTrue((11.0...13.0).contains(try Ffmpeg.probe(res.file).duration))
    }

    func testEncryptedHlsIsBlocked() async throws {
        try requireFfmpeg()
        guard case .protected = try await CandidateResolver(server).analyzeLink(server.url("hlsenc/index.m3u8")) else { return XCTFail("korumalı bekleniyordu") }
        do {
            _ = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(candidate(server.url("hlsenc/index.m3u8"), .Hls), work.appendingPathComponent("j"), { _ in })
            XCTFail()
        } catch let e as DownloadError { XCTAssertEqual(.Drm, e.kind) }
    }

    func testDashSingleFileVideoAndAudioAreMuxed() async throws {
        try requireFfmpeg()
        let streams = try await resolveStreams(server.url("dash/manifest.mpd"))
        XCTAssertEqual(1, streams.count)
        XCTAssertNil(streams[0].unsupportedReason)
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(streams[0], work.appendingPathComponent("job"), { _ in })
        let pr = try Ffmpeg.probe(res.file)
        XCTAssertTrue(pr.streams.count == 2 && (11.0...13.0).contains(pr.duration), "\(pr.streams)")
    }

    func testAnalyzeLinkDetectsDisguisedVideoAndWebPage() async throws {
        guard case .streams(let list, _) = try await CandidateResolver(server).analyzeLink(server.url("media/big_disguised.php")) else { return XCTFail() }
        XCTAssertEqual(.DirectFile, list[0].protocol)
        XCTAssertEqual(Int64(big.count), list[0].sizeBytes)
        guard case .webPage = try await CandidateResolver(server).analyzeLink(server.url("page.html")) else { return XCTFail("web sayfası bekleniyordu") }
        do { _ = try await CandidateResolver(server).analyzeLink("bu bir bağlantı değil"); XCTFail() } catch let e as DownloadError { XCTAssertEqual(.InvalidInput, e.kind) }
    }

    func testDirectMp4EndToEnd() async throws {
        try requireFfmpeg()
        let c = try await resolveStreams(server.url("media/sample.mp4"))[0]
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(c, work.appendingPathComponent("job"), { _ in })
        XCTAssertEqual(bytesOf(Fixtures.root.appendingPathComponent("media/sample.mp4")), bytesOf(res.file))
        XCTAssertEqual("video/mp4", res.mimeType)
    }

    /// Kapı: binlerce bekleyen yoklamadan uyandırılır, sınır aşılmaz, iptal edilen bekleyen yer tutmaz.
    func testGateQueuesWaitersWithoutExceedingLimit() async throws {
        let gate = AdaptiveGate(3, min: 1, max: 3)
        let peak = AtomicInt(), cur = AtomicInt(), done = AtomicInt()
        try await withThrowingTaskGroup(of: Void.self) { g in
            for _ in 0..<2000 {
                g.addTask {
                    try await gate.acquire()
                    let c = cur.increment(); peak.max(c)
                    await Task.yield()
                    cur.decrement(); done.increment()
                    gate.release()
                }
            }
            try await g.waitForAll()
        }
        XCTAssertEqual(2000, done.value)
        XCTAssertLessThanOrEqual(peak.value, 3)
        XCTAssertEqual(0, gate.activeCount.value)

        let one = AdaptiveGate(1, min: 1, max: 1)
        try await one.acquire()
        let waiter = Task { try await one.acquire() }
        try await sleepMs(50)
        waiter.cancel()
        do { try await waiter.value; XCTFail("iptal bekleniyordu") } catch is CancellationError {}
        one.release()
        try await one.acquire()   // iptal edilen bekleyen yeri kapmamış olmalı
        XCTAssertEqual(1, one.activeCount.value)
        one.release()
    }
}
