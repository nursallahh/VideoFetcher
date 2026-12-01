import XCTest
@testable import VideoFetcherCore

/// Android `FeatureTests.kt` karşılığı: yol haritasındaki F1–F12 özelliklerinin çekirdek kısmı.
final class FeatureTests: XCTestCase {
    var server: MockServer!
    var work: URL!
    override func setUp() { server = MockServer(Fixtures.root); work = tempDir("feat") }
    override func tearDown() { FileIO.delete(work) }

    func cand(_ url: String, _ p: StreamProtocol = .DirectFile) -> MediaCandidate { MediaCandidate(id: "t", url: url, title: "Örnek", protocol: p) }
    func streams(_ url: String) async throws -> [MediaCandidate] {
        guard case .streams(let l, _) = try await CandidateResolver(server).analyzeLink(url) else { XCTFail("akış yok"); return [] }
        return l
    }
    func pipeline(_ p: VideoProcessor? = nil) -> DownloadPipeline { DownloadPipeline(http: server, remuxer: TestRemuxer(), processor: p) }

    // F1
    func testF1LinkExtractorFindsUrlInSharedText() {
        XCTAssertEqual("https://ornek.com/v/1.m3u8?a=1", LinkExtractor.firstUrl("Şuna bak: https://ornek.com/v/1.m3u8?a=1. Harika!"))
        XCTAssertEqual("https://tr.wikipedia.org/wiki/Film_(tür)", LinkExtractor.firstUrl("(https://tr.wikipedia.org/wiki/Film_(tür))"))
        XCTAssertEqual("https://ornek.com", LinkExtractor.firstUrl("ornek.com"))
        XCTAssertNil(LinkExtractor.firstUrl("bağlantı yok burada"))
        XCTAssertNil(LinkExtractor.firstUrl(nil))
    }

    // F5: gerçek byte-range devam
    func testF5ParallelResumeSkipsCompletedChunks() async throws {
        server.mode = .Slow; server.slowDelayMs = 4
        let dest = work.appendingPathComponent("o.mp4")
        let stateFile = URL(fileURLWithPath: dest.path + ".part.state")
        let srv = server!
        let t = Task { try await RangeDownloader(srv).download(srv.url("media/big.mp4"), [:], dest, nil, resume: true) }
        try await eventually(30_000) {
            let done = FileIO.readText(stateFile)?.substringAfter("done=").substringBefore("\n") ?? ""
            return done.components(separatedBy: ",").countWhere { !$0.isBlank } >= 2
        }
        t.cancel(); _ = try? await t.value
        XCTAssertTrue(FileIO.exists(stateFile), "devam durumu korunmalı")
        let before = server.bytesServed.value
        server.mode = .Range
        let out = try await RangeDownloader(server).download(server.url("media/big.mp4"), [:], dest, nil, resume: true)
        let after = server.bytesServed.value - before
        let src = bytesOf(Fixtures.root.appendingPathComponent("media/big.mp4"))
        XCTAssertEqual(src, bytesOf(out))
        XCTAssertLessThan(Double(after), Double(src.count) * 0.75, "ikinci çalıştırma tamamını yeniden indirmemeli")
        XCTAssertFalse(FileIO.exists(stateFile))
    }

    func testF5ResumeRestartsWhenFileChangedOnServer() async throws {
        let dir = Fixtures.root.appendingPathComponent("media")
        let changing = dir.appendingPathComponent("changing.bin")
        var bytes = bytesOf(dir.appendingPathComponent("big.mp4"))
        try Data(bytes).write(to: changing)
        defer { FileIO.delete(changing) }
        server.mode = .Slow; server.slowDelayMs = 4
        let dest = work.appendingPathComponent("c.bin")
        let log = ProgressLog(); let l = log.listener
        let srv = server!
        let t = Task { try await RangeDownloader(srv).download(srv.url("media/changing.bin"), [:], dest, l, resume: true) }
        try await eventually(20_000) { log.all.contains { ($0.fraction ?? 0) > 0.3 } }
        t.cancel(); _ = try? await t.value
        bytes[1_000_000] = bytes[1_000_000] &+ 1; bytes[8_000_000] = 7
        try Data(bytes).write(to: changing)
        server.mode = .Range
        let out = try await RangeDownloader(server).download(server.url("media/changing.bin"), [:], dest, nil, resume: true)
        XCTAssertEqual(bytes, bytesOf(out))
    }

    func testF5SingleStreamResumeUsesOpenEndedRange() async throws {
        try requireFfmpeg()
        server.mode = .Slow; server.slowDelayMs = 15
        let src = Fixtures.root.appendingPathComponent("media/sample.mp4")
        XCTAssertLessThan(FileIO.size(src), RangeDownloader.chunkSizeFor(0))
        let dest = work.appendingPathComponent("s.mp4")
        let log = ProgressLog(); let l = log.listener
        let srv = server!
        let t = Task { try await RangeDownloader(srv).download(srv.url("media/sample.mp4"), [:], dest, l, resume: true) }
        try await eventually(20_000) { log.all.contains { ($0.fraction ?? 0) > 0.4 } }
        t.cancel(); _ = try? await t.value
        let before = server.bytesServed.value
        server.mode = .Range
        let out = try await RangeDownloader(server).download(server.url("media/sample.mp4"), [:], dest, nil, resume: true)
        XCTAssertEqual(bytesOf(src), bytesOf(out))
        XCTAssertLessThan(Double(server.bytesServed.value - before), Double(FileIO.size(src)) * 0.8)
    }

    func testF5HlsResumeDoesNotRefetchCompletedSegments() async throws {
        try requireFfmpeg()
        let job = work.appendingPathComponent("job")
        let opts = DownloadOptions(resumable: true)
        let log = ProgressLog(); let l = log.listener
        let srv = server!
        let segNames = FileIO.listFiles(Fixtures.root.appendingPathComponent("hlsmuxed")).filter { $0.pathExtension == "ts" }.map { $0.lastPathComponent }.sorted()
        // İlk iki segment hemen iner, kalanlar iptal edilene kadar susar: iptal her makinede yarıda yapılır.
        let stall: (MockRequest) -> HttpResponse? = { r in
            let b = [UInt8](repeating: 0x47, count: 188 * 64)
            return HttpResponse(code: 200, headers: ["Content-Type": "video/mp2t", "Content-Length": "\(b.count)"],
                                body: MemBody(b, 0, b.count - 1, stallAt: 0), finalUrl: r.url)
        }
        srv.routes.withLock { for n in segNames.dropFirst(2) { $0["/hlsmuxed/" + n] = stall } }
        let c = cand(srv.url("hlsmuxed/index.m3u8"), .Hls)
        let t = Task { try await DownloadPipeline(http: srv, remuxer: TestRemuxer()).run(c, job, l, opts) }
        func doneSegments(_ m: String) -> Int {   // "Parça 2/6 • …" → 2 ("Parça listesi alınıyor" → 0)
            guard m.hasPrefix("Parça "), let slash = m.firstIndex(of: "/") else { return 0 }
            return Int(m[m.index(m.startIndex, offsetBy: 6)..<slash]) ?? 0
        }
        try await eventually(30_000) { log.all.contains { doneSegments($0.message) >= 2 } }
        t.cancel(); _ = try? await t.value
        srv.routes.withLock { $0.removeAll() }
        XCTAssertTrue(FileIO.exists(job), "iş klasörü korunmalı")
        func tsHits() -> Int { srv.pathHits.get.filter { $0.key.hasSuffix(".ts") }.values.reduce(0, +) }
        let hitsBefore = tsHits()
        let res = try await DownloadPipeline(http: srv, remuxer: TestRemuxer()).run(c, job, { _ in }, opts)
        let hitsAfter = tsHits() - hitsBefore
        XCTAssertLessThanOrEqual(hitsAfter, segNames.count - 2, "ikinci çalıştırmada \(hitsAfter) / \(segNames.count) segment istendi")
        XCTAssertTrue((11.0...13.0).contains(try Ffmpeg.probe(res.file).duration))
    }

    // F5/F3: kalıcı kuyruk
    func testF5QueueOrderingPauseResumeAndPersistence() {
        let q = DownloadQueue()
        guard case .added(let a) = q.add(cand("https://x/a.mp4").with { $0.headers = ["Cookie": "gizli=1", "Referer": "https://x/"] }) else { return XCTFail() }
        XCTAssertEqual(.duplicate, q.add(cand("https://x/a.mp4")))
        guard case .added(let b) = q.add(cand("https://x/b.mp4")) else { return XCTFail() }
        guard case .added(let c) = q.add(cand("https://x/a.mp4").with { $0.audioOnly = true }) else { return XCTFail() }
        XCTAssertEqual(a, q.next(onUnmeteredNetwork: true, wifiOnly: false)?.id)
        XCTAssertTrue(q.move(b, -1))
        XCTAssertEqual(b, q.next(onUnmeteredNetwork: true, wifiOnly: false)?.id)
        q.pause(b)
        XCTAssertEqual(a, q.next(onUnmeteredNetwork: true, wifiOnly: false)?.id)
        q.update(a) { $0.with { $0.state = .Downloading; $0.fraction = 0.4 } }
        XCTAssertNil(q.next(onUnmeteredNetwork: true, wifiOnly: false), "aynı anda tek iş")
        let restored = DownloadQueue.decode(q.encode())
        restored.restoreAfterRestart()
        let ja = restored.get(a)!
        XCTAssertEqual(.Queued, ja.state)
        XCTAssertEqual(0.4, ja.fraction!, accuracy: 1e-9)
        XCTAssertNil(ja.candidate.headers["Cookie"], "çerez kalıcı sıraya yazılmamalı")
        XCTAssertEqual("https://x/", ja.candidate.headers["Referer"])
        XCTAssertEqual(.Paused, restored.get(b)!.state)
        XCTAssertTrue(restored.get(c)!.candidate.audioOnly)
        restored.resume(b)
        XCTAssertEqual(.Queued, restored.get(b)!.state)
    }

    func testF3WifiOnlyAndNetworkRequeue() {
        let q = DownloadQueue()
        guard case .added(let a) = q.add(cand("https://x/a.mp4")) else { return XCTFail() }
        XCTAssertNil(q.next(onUnmeteredNetwork: false, wifiOnly: true))
        XCTAssertEqual(.Paused, q.get(a)!.state)
        XCTAssertEqual("Wi-Fi bekleniyor", q.get(a)!.message)
        XCTAssertEqual(a, q.next(onUnmeteredNetwork: true, wifiOnly: true)?.id)
        q.update(a) { $0.with { $0.state = .Failed; $0.errorKind = .Network; $0.error = "koptu" } }
        guard case .added(let b) = q.add(cand("https://x/b.mp4")) else { return XCTFail() }
        q.update(b) { $0.with { $0.state = .Failed; $0.errorKind = .NotFound } }
        XCTAssertEqual(1, q.requeueNetworkFailures())
        XCTAssertEqual(.Queued, q.get(a)!.state)
        XCTAssertEqual(.Failed, q.get(b)!.state)
    }

    // F6: segmentli DASH
    func testF6TemplateFillAndIsoDuration() {
        XCTAssertEqual("v_00042_720.m4s", DashParser.fill("v_$Number%05d$_$Bandwidth$.m4s", "r1", 720, 42, nil))
        XCTAssertEqual("r1/t1800000.m4s", DashParser.fill("$RepresentationID$/t$Time$.m4s", "r1", nil, nil, 1800000))
        XCTAssertEqual("a$b", DashParser.fill("a$$b", "", nil, nil, nil))
        XCTAssertEqual(3723.5, DashParser.parseIsoDuration("PT1H2M3.5S")!, accuracy: 1e-9)
        XCTAssertEqual(86400.0 + 7200, DashParser.parseIsoDuration("P1DT2H")!, accuracy: 1e-9)
    }

    func testF6TimelineRepeatExpansion() throws {
        let mpd = #"<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" mediaPresentationDuration="PT10S"><Period><AdaptationSet mimeType="video/mp4"><SegmentTemplate timescale="1000" initialization="i_$RepresentationID$.mp4" media="s_$Time$.m4s"><SegmentTimeline><S t="0" d="2000" r="3"/><S d="2000" r="-1"/></SegmentTimeline></SegmentTemplate><Representation id="v1" bandwidth="1" width="2" height="2"/></AdaptationSet></Period></MPD>"#
        let segs = try DashParser.parse(mpd, baseUrl: "https://c/x/m.mpd").videoTracks[0].segments!
        XCTAssertEqual("https://c/x/i_v1.mp4", segs[0].url)
        XCTAssertEqual(["s_0.m4s", "s_2000.m4s", "s_4000.m4s", "s_6000.m4s", "s_8000.m4s"], segs.dropFirst().map { $0.url.substringAfterLast("/") })
    }

    func dashEndToEnd(_ dir: String) async throws {
        try requireFfmpeg()
        let all = try await streams(server.url("\(dir)/manifest.mpd"))
        let v = all.first { !$0.audioOnly }!
        XCTAssertNil(v.unsupportedReason)
        XCTAssertTrue((11.0...13.0).contains(v.durationSeconds), "süre \(v.durationSeconds)")
        let res = try await pipeline().run(v, work.appendingPathComponent("job"), { _ in })
        let pr = try Ffmpeg.probe(res.file)
        XCTAssertTrue(pr.streams.contains { $0.hasPrefix("h264") } && pr.streams.contains { $0.hasPrefix("aac") }, "\(pr.streams)")
        XCTAssertTrue((11.0...13.0).contains(pr.duration), "süre \(pr.duration)")
    }
    func testF6SegmentedDashTimeline() async throws { try await dashEndToEnd("dashtl") }
    func testF6SegmentedDashNumber() async throws { try await dashEndToEnd("dashnum") }
    func testF6SegmentedDashSegmentList() async throws { try await dashEndToEnd("dashlist") }

    // F2: yalnızca ses
    func testF2AudioOnlyFromSeparateGroup() async throws {
        try requireFfmpeg()
        let a = try await streams(server.url("hls/master.m3u8")).first { $0.audioOnly }!
        XCTAssertTrue(a.url.hasSuffix("/hls/a/index.m3u8"))
        // Çözümleyici boyut için birkaç parçayı yoklar (HEAD); sayaç indirme öncesinde sıfırlanır.
        server.pathHits.withLock { $0.removeAll() }
        let res = try await pipeline().run(a, work.appendingPathComponent("job"), { _ in })
        XCTAssertEqual("m4a", res.ext); XCTAssertEqual("audio/mp4", res.mimeType)
        let pr = try Ffmpeg.probe(res.file)
        XCTAssertEqual(["aac,audio"], pr.streams)
        XCTAssertTrue((11.0...13.0).contains(pr.duration))
        XCTAssertEqual(0, server.pathHits.get.filter { $0.key.hasPrefix("/hls/v/") && $0.key.hasSuffix(".ts") }.count, "video segmentleri indirilmemeli")
    }

    func testF2AudioOnlyFromMuxedStreamAndDash() async throws {
        try requireFfmpeg()
        let a = try await streams(server.url("hlsmuxed/index.m3u8")).first { $0.audioOnly }!
        let res = try await pipeline().run(a, work.appendingPathComponent("job"), { _ in })
        XCTAssertEqual(["aac,audio"], try Ffmpeg.probe(res.file).streams)
        let d = try await streams(server.url("dashtl/manifest.mpd")).first { $0.audioOnly }!
        let res2 = try await pipeline().run(d, work.appendingPathComponent("job2"), { _ in })
        XCTAssertEqual(["aac,audio"], try Ffmpeg.probe(res2.file).streams)
    }

    // F9: kırpma
    func testF9HlsTrimSelectsOnlyOverlappingSegments() throws {
        let segs = [HlsSegment(index: 0, url: "init", durationSeconds: 0)] + (1...6).map { HlsSegment(index: $0, url: "s\($0)", durationSeconds: 2) }
        let (picked, local) = try HlsTrim.select(segs, TimeRange(5, 7.5))
        XCTAssertEqual(["init", "s3", "s4"], picked.map { $0.url })
        XCTAssertEqual(1.0, local!.startSeconds, accuracy: 1e-9); XCTAssertEqual(3.5, local!.endSeconds!, accuracy: 1e-9)
        XCTAssertThrowsError(try HlsTrim.select(segs, TimeRange(100, nil))) { XCTAssertEqual(.InvalidInput, ($0 as? DownloadError)?.kind) }
    }

    func testF9TrimHlsAndDirect() async throws {
        try requireFfmpeg()
        let v = try await streams(server.url("hlsmuxed/index.m3u8")).first { !$0.audioOnly }!
        let res = try await pipeline().run(v, work.appendingPathComponent("job"), { _ in }, DownloadOptions(trim: TimeRange(4, 8), resumable: false))
        let d = try Ffmpeg.probe(res.file).duration
        XCTAssertTrue((3.5...6.5).contains(d), "kırpılmış süre \(d)")
        let segHits = server.pathHits.get.filter { $0.key.hasPrefix("/hlsmuxed/") && $0.key.hasSuffix(".ts") }.count
        XCTAssertTrue((2...4).contains(segHits), "yalnızca kesişen segmentler: \(segHits)")
        let direct = try await pipeline().run(cand(server.url("media/sample.mp4")), work.appendingPathComponent("j2"), { _ in }, DownloadOptions(trim: TimeRange(2, 6), resumable: false))
        XCTAssertTrue((3.5...6.5).contains(try Ffmpeg.probe(direct.file).duration))
    }

    func testF9ClockParsing() {
        XCTAssertEqual(83, Clock.parse("1:23")!, accuracy: 1e-9)
        XCTAssertEqual(3723, Clock.parse("01:02:03")!, accuracy: 1e-9)
        XCTAssertEqual(83.5, Clock.parse("1:23,5")!, accuracy: 1e-9)
        XCTAssertEqual(90, Clock.parse(" 90 ")!, accuracy: 1e-9)
        for s in ["", "1:", "1:75", "a:b", "-3", "1:2:3:4", nil] { XCTAssertNil(Clock.parse(s), s ?? "nil") }
    }

    // F4: altyazı
    func testF4VttParsingOffsetsAndSrt() {
        let vtt = "WEBVTT\n\nNOTE yorum\n\n1\n00:01.000 --> 00:02.000 align:start\n<v Ali>Merhaba</v> &amp; hoş geldin\n\n00:00:03.000 --> 00:00:04.500\nİki\nsatır\n"
        let cues = Subtitles.parse(vtt)
        XCTAssertEqual(2, cues.count)
        XCTAssertEqual("Merhaba & hoş geldin", cues[0].text)
        let srt = Subtitles.toSrt(cues)
        XCTAssertTrue(srt.hasPrefix("1\n00:00:01,000 --> 00:00:02,000\nMerhaba & hoş geldin\n\n2\n00:00:03,000 --> 00:00:04,500\nİki\nsatır"), srt)
        let shifted = Subtitles.shift(cues, TimeRange(1.5, 3.5)!)
        XCTAssertEqual([0, 1500], shifted.map { $0.startMs })
        XCTAssertEqual([500, 2000], shifted.map { $0.endMs })
        XCTAssertEqual(2, Subtitles.parse(srt).count)
    }

    func testF4HlsSubtitleTrackSavedAsSrt() async throws {
        try requireFfmpeg()
        let v = try await streams(server.url("hls/master_subs.m3u8")).first { !$0.audioOnly }!
        XCTAssertEqual(1, v.subtitles.count)
        let sub = v.subtitles[0]
        XCTAssertEqual("tr", sub.language); XCTAssertEqual("hls", sub.format)
        let res = try await pipeline().run(v, work.appendingPathComponent("job"), { _ in }, DownloadOptions(subtitle: sub, resumable: false, embedSubtitles: false))
        let srt = FileIO.readText(res.subtitleFile!)!
        XCTAssertTrue(srt.contains("Merhaba <b>dünya</b>") && srt.contains("Üçüncü"), srt)
        XCTAssertTrue(srt.contains("00:00:06,500 --> 00:00:07,500"), srt)
        XCTAssertEqual("tr", res.subtitleLanguage)
    }

    func testF4BrokenSubtitleDoesNotFailDownload() async throws {
        try requireFfmpeg()
        let res = try await pipeline().run(cand(server.url("media/sample.mp4")), work.appendingPathComponent("job"), { _ in },
                                           DownloadOptions(subtitle: SubtitleTrack(language: "tr", name: "x", url: server.url("yok.vtt"), format: "vtt"), resumable: false))
        XCTAssertNil(res.subtitleFile)
        XCTAssertTrue(res.warnings.contains { $0.hasPrefix("Altyazı indirilemedi") })
    }

    // F7 / F8
    func testF7PresetPicksClosestAtOrBelowCap() {
        func c(_ res: String, _ bw: Int64, audio: Bool = false, bad: String? = nil) -> MediaCandidate {
            MediaCandidate(id: res, url: "u\(res)\(audio)", title: "t", protocol: .Hls, resolution: res, bandwidthBps: bw, unsupportedReason: bad, audioOnly: audio)
        }
        let list = [c("3840x2160", 9, bad: "x"), c("1920x1080", 5), c("1280x720", 3), c("854x480", 1), c("Ses", 0, audio: true)]
        XCTAssertEqual("1920x1080", QualityPreset.pick(list, .Best)?.resolution)
        XCTAssertEqual("1280x720", QualityPreset.pick(list, .P720)?.resolution)
        XCTAssertEqual("Ses", QualityPreset.pick(list, .AudioOnly)?.resolution)
        XCTAssertNil(QualityPreset.pick(list, .Ask))
        XCTAssertEqual("854x480", QualityPreset.pick([c("854x480", 1)], .P720)?.resolution)
        XCTAssertEqual("1280x720", QualityPreset.pick([c("1280x720", 1)], .P480)?.resolution)
    }

    func testF8FileNameTemplate() {
        var comps = DateComponents(); comps.year = 2026; comps.month = 11; comps.day = 29; comps.hour = 21; comps.minute = 5; comps.second = 9
        var cal = Calendar(identifier: .gregorian); cal.timeZone = .current
        let now = cal.date(from: comps)!
        XCTAssertEqual("Çılgın Şöför_ B1_720p_2026-11-29_210509", FileNameTemplate.render(FileNameTemplate.LEGACY_DEFAULT, title: "Çılgın Şöför: B1", quality: "720p", host: "x.com", now: now))
        XCTAssertEqual("Dark - S01E03 [1080p]", FileNameTemplate.render(FileNameTemplate.DEFAULT, title: "Dark - S01E03", quality: "1080p", host: "x.com", now: now))
        XCTAssertEqual("x.com - Film", FileNameTemplate.render("{site} - {title}", title: "Film", quality: "", host: "x.com", now: now))
        XCTAssertEqual("Film", FileNameTemplate.render("{başlık}_{bilinmeyen}", title: "Film", quality: "", host: nil, now: now).substringBefore("_{"))
        XCTAssertEqual("video", FileNameTemplate.render("{kalite}", title: "", quality: "", host: nil, now: now))
    }

    // F10
    func testF10BrowserStoreTabsBookmarksHistory() {
        let b = BrowserStore()
        let t1 = b.openTab("https://a.com"); let t2 = b.openTab("https://b.com")
        XCTAssertEqual(t2.id, b.active()?.id)
        b.closeTab(t2.id); XCTAssertEqual(t1.id, b.active()?.id)
        for i in 0..<400 { b.recordVisit("https://a.com/\(i)", "Sayfa \(i)") }
        b.recordVisit("https://a.com/399", "aynı")
        XCTAssertEqual(BrowserStore.MAX_HISTORY, b.history().count)
        XCTAssertEqual("https://a.com/399", b.history().first?.url)
        XCTAssertTrue(b.toggleBookmark("https://a.com", "A")); XCTAssertTrue(b.isBookmarked("https://a.com"))
        let r = BrowserStore.decode(b.encode())
        XCTAssertEqual(1, r.tabs().count); XCTAssertEqual(1, r.bookmarks().count); XCTAssertEqual(300, r.history().count)
        XCTAssertFalse(r.toggleBookmark("https://a.com", "A"))
        for i in 0..<20 { r.openTab("https://t\(i).com") }
        XCTAssertEqual(BrowserStore.MAX_TABS, r.tabs().count)
    }

    func testSettingsAndJsonRoundTrip() {
        var s = AppSettings(); s.preset = .P1080; s.wifiOnly = true; s.fileNameTemplate = "{title}"; s.saveToPhotos = true; s.adBlock = false
        XCTAssertEqual(s, AppSettings.decode(s.encode()))
        XCTAssertEqual(AppSettings(), AppSettings.decode(Data("bozuk{".utf8)))
        XCTAssertEqual(AppSettings().fileNameTemplate, AppSettings.decode(Data(#"{"fileNameTemplate":"{başlık}_{kalite}_{tarih}_{saat}","wifiOnly":true}"#.utf8)).fileNameTemplate)
        let v: [String: Any] = ["a": [Int64(1), 2.5, true, NSNull(), "ç\"\\\n\u{0001}"] as [Any], "b": ["x": "y"]]
        let back = Json.decode(Json.encode(v)) as? [String: Any]
        let arr = back?["a"] as? [Any]
        XCTAssertEqual(arr?[0] as? Int64, 1); XCTAssertEqual(arr?[1] as? Double, 2.5); XCTAssertEqual(arr?[2] as? Bool, true)
        XCTAssertTrue(arr?[3] is NSNull); XCTAssertEqual(arr?[4] as? String, "ç\"\\\n\u{0001}")
        XCTAssertEqual((back?["b"] as? [String: Any])?["x"] as? String, "y")
    }

    // F12
    func testF12EffectUsesProcessorOrFailsClearly() async throws {
        try requireFfmpeg()
        let p = FfmpegProcessor()
        let res = try await pipeline(p).run(cand(server.url("media/sample.mp4")), work.appendingPathComponent("job"), { _ in }, DownloadOptions(effect: .Cinema, resumable: false))
        XCTAssertEqual(1, p.calls)
        XCTAssertTrue((11.0...13.0).contains(try Ffmpeg.probe(res.file).duration))
        do {
            _ = try await pipeline().run(cand(server.url("media/sample.mp4")), work.appendingPathComponent("j2"), { _ in }, DownloadOptions(effect: .HdrToSdr, resumable: false))
            XCTFail()
        } catch let e as DownloadError { XCTAssertEqual(.Unsupported, e.kind) }
    }
}
