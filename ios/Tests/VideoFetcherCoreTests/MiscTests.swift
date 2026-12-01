import XCTest
@testable import VideoFetcherCore

/// Adrese göre yanıt veren basit sahte istemci (JSON API testleri için).
final class FakeHttp: HttpFetcher, @unchecked Sendable {
    let requested = Locked<[String]>([])
    let handler: (String) -> (Int, [UInt8])?
    init(_ handler: @escaping (String) -> (Int, [UInt8])?) { self.handler = handler }
    init(text: @escaping (String) -> String?) { handler = { u in text(u).map { (200, Array($0.utf8)) } } }
    func open(_ url: String, headers: [String: String], method: String, range: ClosedRange<Int64>?) async throws -> HttpResponse {
        requested.withLock { $0.append(url) }
        guard let r = handler(url) else { return bytesResponse([], url, code: 404) }
        return bytesResponse(r.1, url, code: r.0)
    }
}

/// Android `V04FeatureTests`, `LabelAndSpeedTests`, `NamingStaleTitleTests`, `OnlineSearchTests` karşılıkları.
final class MiscTests: XCTestCase {
    var server: MockServer!
    var work: URL!
    override func setUp() { server = MockServer(Fixtures.root); work = tempDir("misc") }
    override func tearDown() { FileIO.delete(work) }

    func c(_ u: String) -> MediaCandidate { MediaCandidate(id: u, url: "https://x/\(u).mp4", title: "t", protocol: .DirectFile) }

    // V04
    func testQueueRunsUpToMaxConcurrentAndRespectsSchedule() {
        let q = DownloadQueue()
        let now: Int64 = 1_000_000
        guard case .added(let a) = q.add(c("a")), case .added(let b) = q.add(c("b"), notBeforeMs: now + 60_000), case .added(let d) = q.add(c("d")) else { return XCTFail() }
        XCTAssertEqual(a, q.next(onUnmeteredNetwork: true, wifiOnly: false, maxConcurrent: 2, nowMs: now)?.id)
        q.update(a) { $0.with { $0.state = .Downloading } }
        XCTAssertEqual(d, q.next(onUnmeteredNetwork: true, wifiOnly: false, maxConcurrent: 2, nowMs: now)?.id)
        q.update(d) { $0.with { $0.state = .Downloading } }
        XCTAssertNil(q.next(onUnmeteredNetwork: true, wifiOnly: false, maxConcurrent: 2, nowMs: now + 120_000), "iki iş çalışırken üçüncü başlamaz")
        XCTAssertEqual(now + 60_000, q.nextScheduledAt(nowMs: now))
        q.update(a) { $0.with { $0.state = .Done } }
        XCTAssertNil(q.next(onUnmeteredNetwork: true, wifiOnly: false, maxConcurrent: 2, nowMs: now + 1), "zamanı gelmeden başlamaz")
        XCTAssertEqual(b, q.next(onUnmeteredNetwork: true, wifiOnly: false, maxConcurrent: 2, nowMs: now + 60_000)?.id)
        XCTAssertEqual(now + 60_000, DownloadQueue.decode(q.encode()).get(b)?.notBeforeMs)
    }

    func testSettingsRoundTripNewFields() {
        var s = AppSettings(); s.maxConcurrent = 3; s.speedLimitKBps = 2048; s.nextEpisode = .Auto
        XCTAssertEqual(s, AppSettings.decode(s.encode()))
        XCTAssertEqual(1, AppSettings.decode(Data(#"{"maxConcurrent":0}"#.utf8)).maxConcurrent)
    }

    func testRateLimiterCapsThroughput() async throws {
        let limiter = RateLimiter(bytesPerSecond: 1024 * 1024)
        let size = FileIO.size(Fixtures.root.appendingPathComponent("media/big.mp4"))
        let dest = work.appendingPathComponent("x.bin")
        let t0 = nowMs()
        try await RangeDownloader(ThrottledFetcher(server, limiter)).download(server.url("media/big.mp4"), [:], dest, nil)
        let secs = Double(nowMs() - t0) / 1000
        let mbps = Double(size) / 1_048_576 / secs
        XCTAssertLessThan(mbps, 1.4, "hız sınırı aşıldı: \(mbps) MB/s")
        XCTAssertEqual(size, FileIO.size(dest))
        limiter.bytesPerSecond = 0
        let t1 = nowMs()
        try await RangeDownloader(ThrottledFetcher(server, limiter)).download(server.url("media/big.mp4"), [:], work.appendingPathComponent("y.bin"), nil)
        // Sınır kalkınca belirgin biçimde hızlanmalı. Android'de eşik secs/2; Windows CI'daki bellek içi sunucu
        // sınırsızken de yavaş olduğundan (≈2 MB/s) eşik secs×0,8 tutuldu.
        XCTAssertLessThan(Double(nowMs() - t1) / 1000, secs * 0.8)
    }

    func testEpisodesFoundFromLinksAndGuessed() {
        let cur = "https://site.tv/izle/dizi-adi-bolum-7"
        let links = [("https://site.tv/izle/dizi-adi-bolum-8", "8. Bölüm"), ("https://site.tv/izle/dizi-adi-bolum-6", "6. Bölüm"),
                     ("https://site.tv/izle/baska-dizi-bolum-8", "x"), ("https://site.tv/haber/2024", "y")]
        XCTAssertEqual([6, 7, 8], Episodes.fromLinks(cur, links).map { $0.number })
        XCTAssertEqual("https://site.tv/izle/dizi-adi-bolum-8", Episodes.next(cur, links)?.url)
        XCTAssertEqual("https://site.tv/izle/dizi-adi-bolum-8", Episodes.guessNext(cur))
        XCTAssertEqual("https://x.com/watch?ep=010&s=1", Episodes.guessNext("https://x.com/watch?ep=009&s=1"))
        XCTAssertEqual("https://x.com/show/season-1/episode-12/", Episodes.guessNext("https://x.com/show/season-1/episode-11/"))
        XCTAssertNil(Episodes.guessNext("https://x.com/hakkimizda"))
        XCTAssertNotNil(Episodes.next("https://x.com/anime/s01e03", []))
    }

    func testBurnSubtitlesPassesCuesToProcessor() async throws {
        try requireFfmpeg()
        guard case .streams(let list, _) = try await CandidateResolver(server).analyzeLink(server.url("hls/master_subs.m3u8")) else { return XCTFail() }
        let v = list.first { !$0.audioOnly }!
        let p = FfmpegProcessor()
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer(), processor: p)
            .run(v, work.appendingPathComponent("job"), { _ in }, DownloadOptions(subtitle: v.subtitles[0], resumable: false, burnSubtitles: true))
        XCTAssertEqual(1, p.calls)
        XCTAssertTrue(p.lastCues!.contains { $0.text.contains("Merhaba") })
        XCTAssertGreaterThan(FileIO.size(res.file), 0)
    }

    // Etiketler ve kapı
    func lc(_ id: String, _ url: String, _ res: String = "", size: Int64? = nil, audio: Bool = false, p: StreamProtocol = .DirectFile) -> MediaCandidate {
        MediaCandidate(id: id, url: url, title: "t", protocol: p, resolution: res, sizeBytes: size, audioOnly: audio)
    }

    func testQualityNamesAreHumanReadable() {
        XCTAssertEqual("1080p", Labels.quality(lc("a", "https://x/v.mp4", "1920x1080")))
        XCTAssertEqual("720p", Labels.quality(lc("a", "https://x/720p/index.m3u8", "HLS", p: .Hls)))
        XCTAssertEqual("Ses", Labels.quality(lc("a", "https://x/a.m4a", audio: true)))
        XCTAssertEqual("Video", Labels.quality(lc("a", "https://x/v.mp4")))
        XCTAssertEqual("MP4", Labels.format(lc("a", "https://x/v.mp4?token=1")))
        XCTAssertEqual("WEBM", Labels.format(lc("a", "https://x/v.webm")))
        XCTAssertEqual("HLS → MP4", Labels.format(lc("a", "https://x/i.m3u8", p: .Hls)))
    }

    func testUnknownResolutionsGetDistinctNamesBySize() {
        let m = Labels.qualities([lc("s", "https://x/1.mp4", size: 147), lc("l", "https://x/2.mp4", size: 389), lc("m", "https://x/3.mp4", size: 243)])
        XCTAssertEqual("Yüksek", m["l"]); XCTAssertEqual("Orta", m["m"]); XCTAssertEqual("Düşük", m["s"])
    }

    func testSubtitleNames() {
        XCTAssertEqual("Türkçe", Labels.subtitle(SubtitleTrack(language: "tr", name: "tr", url: "u", format: "vtt"), 0))
        XCTAssertEqual("Altyazı 2", Labels.subtitle(SubtitleTrack(language: "und", name: "und", url: "u", format: "vtt"), 1))
        XCTAssertEqual("Fansub", Labels.subtitle(SubtitleTrack(language: "", name: "Fansub", url: "u", format: "vtt"), 0))
    }

    func testGateRampsUpEvenForSlowLargeChunks() {
        let g = AdaptiveGate(16)
        for _ in 0..<30 { g.reportSuccess(6_000) }
        XCTAssertEqual(32, g.currentLimit)
        g.reportThrottle()
        XCTAssertEqual(16, g.currentLimit)
        XCTAssertGreaterThanOrEqual(AdaptiveGate(1).currentLimit, 4)
    }

    // Eski bölüm başlığı
    func testStaleTitleUrlWins() {
        XCTAssertEqual("Dexter - S01E05", MediaNamer.guess("Dexter 1. Sezon 4. Bölüm izle | Site", nil, nil, "https://site.com/dizi/dexter-1-sezon-5-bolum").display())
        XCTAssertEqual("Dexter - S02E08", MediaNamer.guess("Dexter S02E07 izle", nil, nil, "https://site.com/dexter/sezon-2-bolum-8").display())
    }
    func testMatchingTitleUnchanged() {
        XCTAssertEqual("Dexter - S01E05", MediaNamer.guess("Dexter 1. Sezon 5. Bölüm izle | Site", nil, nil, "https://site.com/dizi/dexter-1-sezon-5-bolum").display())
        XCTAssertEqual("Dexter - S01E05", MediaNamer.guess("Dexter 1. Sezon 5. Bölüm izle", nil, nil, "https://site.com/watch?id=8812").display())
    }
    func testUrlOnly() {
        XCTAssertEqual("Dexter - S01E05", MediaNamer.guess(nil, nil, nil, "https://site.com/dizi/dexter-1-sezon-5-bolum").display())
    }

    // Dexter 1x03 (gerçek servis biçimleriyle)
    func testParseAppFileNameKeepsEpisode() {
        for n in ["Dexter - S01E03 [1080p]", "Dexter - S01E03 - Popping Cherry", "Dexter 1. Sezon 3. Bölüm izle | dizisitesi", "Dexter.S01E03.1080p.WEB"] {
            let q = OnlineSubtitles.parse(n)
            XCTAssertEqual("Dexter", q.title, n); XCTAssertEqual(1, q.season, n); XCTAssertEqual(3, q.episode, n)
        }
    }

    func testDexterS01E03Turkish() async throws {
        let http = FakeHttp(text: { url in
            if url.contains("media-imdb.com/suggestion/d/dexter.json") {
                return #"{"d":[{"id":"tt33043892","l":"Dexter: Resurrection","q":"TV series","qid":"tvSeries","y":2025},{"id":"tt0773262","l":"Dexter","q":"TV series","qid":"tvSeries","y":2006},{"id":"nm0223315","l":"Larry Poindexter"},{"id":"tt14164730","l":"Dexter: New Blood","q":"TV mini-series","qid":"tvMiniSeries","y":2021}]}"#
            }
            if url.contains("strem.io/subtitles/series/tt0773262:1:3/videoHash=") {
                return #"{"subtitles":[{"id":"9","url":"https://subs5.strem.io/x/9","lang":"eng","subtitleFileName":"Dexter.S01E03.720p.srt"}]}"#
            }
            if url.contains("strem.io/subtitles/series/tt0773262:1:3.json") {
                return #"{"subtitles":[{"id":"1","url":"https://subs5.strem.io/x/1","lang":"spa","subtitleFileName":"dexter.s01e03.hdtv.srt"},{"id":"2","url":"https://subs5.strem.io/x/2","lang":"tur","subtitleFileName":"dexter.s01e03.hdtv.xvid-notv.srt","releaseFormat":"HDTV"},{"id":"3","url":"https://subs5.strem.io/x/3","lang":"tur","subtitleFileName":"Dexter.S01E03.1080p.NF.WEB-DL.srt","releaseFormat":"WEB-DL"},{"id":"4","url":"https://subs5.strem.io/x/4","lang":"eng","subtitleFileName":"Dexter.S01E03.srt"}]}"#
            }
            return nil
        })
        let f = work.appendingPathComponent("vid.mp4")
        try Data((0..<(300 * 1024)).map { UInt8(truncatingIfNeeded: $0) }).write(to: f)
        let hits = await OnlineSubtitles(http).search("Dexter - S01E03 [1080p]", lang: "tr", file: f)
        let req = http.requested.get
        XCTAssertFalse(hits.isEmpty, "istekler: \(req)")
        XCTAssertFalse(req.contains { $0.contains("tt33043892") }, "doğru dizi")
        XCTAssertEqual(["https://subs5.strem.io/x/3", "https://subs5.strem.io/x/2"], hits.map { $0.url })
        XCTAssertTrue(hits.allSatisfy { $0.language == "tr" })
        XCTAssertTrue(hits.first!.name.contains("NF.WEB-DL"), hits.first!.name)
    }

    func testSiteOf() {
        XCTAssertEqual("dizi.com.tr", Urls.siteOf("player.dizi.com.tr"))
        XCTAssertEqual("example.org", Urls.siteOf("a.b.example.org"))
        XCTAssertEqual("example.org", Urls.siteOf("www.example.org"))
        XCTAssertEqual("x.co.uk", Urls.siteOf("cdn.x.co.uk"))
        XCTAssertNil(Urls.siteOf(nil))
        XCTAssertNotEqual(Urls.siteOf("hdfilm.com"), Urls.siteOf("adsrv-click.net"))
    }

    func testNameFromPlayerOverlayWhenPageTitleIsGeneric() {
        let n = MediaNamer.guess("Movies & TV Shows", nil, "Dexter S1 · E4 · Let's Give the Boy a Hand", "https://cinelite.xyz/watch/1405?s=1&e=4")
        XCTAssertEqual("Dexter", n.title); XCTAssertEqual(1, n.season); XCTAssertEqual(4, n.episode)
    }
}
