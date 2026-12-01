import XCTest
@testable import VideoFetcherCore

/// Android `V07Tests` karşılığı: "resim sunucusu" hilesi, ad tahmini, altyazı kaydırma, eksik MP4 koruması, kopyasız dizin.
final class V07Tests: XCTestCase {
    var server: MockServer!
    var work: URL!
    override func setUp() { server = MockServer(Fixtures.root); work = tempDir("v07") }
    override func tearDown() { FileIO.delete(work) }

    func png(_ idat: Int) -> [UInt8] {
        var o: [UInt8] = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]
        func chunk(_ type: String, _ data: [UInt8]) { var w = ByteWriter(); w.u32(data.count); o += w.bytes; o += Array(type.utf8); o += data; o += [0, 0, 0, 0] }
        chunk("IHDR", [UInt8](repeating: 0, count: 13))
        var r = Rng(7)
        var d = (0..<idat).map { _ in UInt8(truncatingIfNeeded: r.next(8)) }
        var i = 0; while i < d.count { d[i] = 0x47; i += 188 }
        chunk("IDAT", d)
        chunk("IEND", [])
        return o
    }
    let jpeg: [UInt8] = [0xFF, 0xD8, 0xFF, 0xE0, 0, 16, 0x4A, 0x46, 0x49, 0x46, 0, 1, 1, 0, 0, 1, 0, 1, 0, 0, 0xFF, 0xD9]
    let gif: [UInt8] = Array("GIF89a".utf8) + [1, 0, 1, 0, 0, 0, 0, 0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0, 0x3B]
    func bmp() -> [UInt8] { var b = [UInt8](repeating: 0, count: 70); b[0] = 0x42; b[1] = 0x4D; b[2] = 70; return b }
    func ts() -> [UInt8] {
        let f = Fixtures.root.appendingPathComponent("hls/v/s000.ts")
        if FileIO.exists(f) { return bytesOf(f) }
        var b = [UInt8](repeating: 0, count: 188 * 20); var i = 0; while i < b.count { b[i] = 0x47; i += 188 }; return b
    }

    func testFakeImageHeadersAreStripped() {
        let t = ts()
        for (name, head) in [("png-70", png(20)), ("png-60k", png(60_000)), ("jpeg", jpeg), ("gif", gif), ("bmp", bmp())] {
            let d = head + t
            let p = SegmentMerger.payload(d, d.count)
            XCTAssertEqual(head.count, p?.0, "\(name): başlangıç")
            XCTAssertEqual(.Ts, p?.1, "\(name): kap")
        }
        var frag = ByteWriter(); frag.u32(24); frag.str("styp"); frag.str("msdh"); frag.u32(0); frag.str("msdh"); frag.str("msix")
        let d = png(5_000) + frag.bytes + [UInt8](repeating: 0, count: 100)
        XCTAssertEqual(.Fmp4, SegmentMerger.payload(d, d.count)?.1)
    }

    func makeImgHls() throws -> String {
        let src = Fixtures.root.appendingPathComponent("hls/v")
        let dir = Fixtures.root.appendingPathComponent("hlsimg")
        FileIO.delete(dir); FileIO.mkdirs(dir)
        let heads = [png(60_000), png(20), jpeg, gif, bmp()]
        let segs = FileIO.listFiles(src).filter { $0.lastPathComponent.hasSuffix(".ts") }.sorted { $0.lastPathComponent < $1.lastPathComponent }
        var pl = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:0\n"
        for (i, f) in segs.enumerated() {
            try Data(heads[i % heads.count] + bytesOf(f)).write(to: dir.appendingPathComponent("img\(i).png"))
            pl += "#EXTINF:2.0,\nimg\(i).png\n"
        }
        pl += "#EXT-X-ENDLIST\n"
        try FileIO.writeText(dir.appendingPathComponent("index.m3u8"), pl)
        return server.url("hlsimg/index.m3u8")
    }

    func testDisguisedHlsBecomesMp4WithVideo() async throws {
        try requireFfmpeg()
        let c = MediaCandidate(id: "t", url: try makeImgHls(), title: "Film", protocol: .Hls)
        let stats = JobStats()
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(c, work.appendingPathComponent("job"), { _ in }, DownloadOptions(resumable: false), stats: stats)
        let probe = try Ffmpeg.probe(res.file)
        print("HLS-resim: \(probe.streams) \(probe.duration) sn · yöntem \(stats.remuxMethod.get) · sahte başlık \(stats.fakeHeaders.value)")
        XCTAssertEqual("mp4", res.ext)
        XCTAssertTrue(probe.streams.contains { $0.contains("video") })
        XCTAssertGreaterThan(probe.duration, 10)
        XCTAssertFalse(res.warnings.contains { $0.hasPrefix("Ayrıntı") })
        XCTAssertEqual("Hızlı TS→MP4", stats.remuxMethod.get)
    }

    func testNamesFromHdfilmcehennemiStyleTitles() {
        func g(_ t: String?, _ og: String? = nil, _ h1: String? = nil, _ url: String? = nil) -> MediaNamer.Name { MediaNamer.guess(t, og, h1, url) }
        let host = "https://www.hdfilmcehennemi.nl/inception-baslangic-izle/"
        XCTAssertEqual("Başlangıç", g("Başlangıç - Inception izle | HDFilmCehennemi", "Başlangıç izle", "Benzer Filmler", host).title)
        XCTAssertEqual("Esaretin Bedeli", g("Esaretin Bedeli Full HD izle - HD Film Cehennemi", nil, "Yorumlar", "https://hdfilmcehennemi.nl/esaretin-bedeli-izle/").title)
        let s = g("Kızılcık Şerbeti 3. Sezon 12. Bölüm izle | HDFilmCehennemi", nil, nil, host)
        XCTAssertEqual("Kızılcık Şerbeti", s.title); XCTAssertEqual(3, s.season); XCTAssertEqual(12, s.episode)
        XCTAssertGreaterThanOrEqual(MediaNamer.similarity("Kızılcık Şerbeti", "Kizilcik Serbeti"), 0.75)
        XCTAssertLessThan(MediaNamer.similarity("Kızılcık Şerbeti", "The Sherbet Diaries"), 0.75)
    }

    func testSubtitleOffsetAndVtt() {
        let cues = [Subtitles.Cue(300, 1_500, "Bir"), Subtitles.Cue(2_000, 3_000, "<i>İki</i>")]
        let later = Subtitles.offset(cues, 500)
        XCTAssertEqual(800, later[0].startMs); XCTAssertEqual(2_500, later[1].startMs)
        let earlier = Subtitles.offset(cues, -1_000)
        XCTAssertEqual(0, earlier[0].startMs); XCTAssertEqual(500, earlier[0].endMs); XCTAssertEqual(1_000, earlier[1].startMs)
        XCTAssertEqual(1, Subtitles.offset(cues, -2_000).count)
        XCTAssertEqual("İki", Subtitles.at(cues, 2_100)); XCTAssertNil(Subtitles.at(cues, 1_800))
        let vtt = Subtitles.toVtt(cues)
        XCTAssertTrue(vtt.hasPrefix("WEBVTT")); XCTAssertTrue(vtt.contains("00:00:00.300 --> 00:00:01.500"))
        XCTAssertEqual(cues.count, Subtitles.parse(vtt).count)
    }

    /// Dönüştürücü başarılı görünür ama çıktı yalnız 10 sn (4 GB inip 300 MB MP4 çıkması durumu).
    final class ShortRemuxer: Remuxer {
        var supportsSegmentIndex: Bool { true }
        func remux(_ video: URL, _ audio: URL?, _ output: URL, audioOnly: Bool, trim: TimeRange?, expectedSec: Double?, progress: @escaping (Double, String) -> Void) async throws -> RemuxReport {
            let r = try await TestRemuxer().remux(video, audio, output, audioOnly: audioOnly, trim: trim, expectedSec: expectedSec, progress: progress)
            return RemuxReport(hasVideo: r.hasVideo, hasAudio: r.hasAudio, durationUs: 10_000_000, method: r.method)
        }
    }

    func testTruncatedMp4IsNotSavedFullTsKept() async throws {
        try requireFfmpeg()
        let c = MediaCandidate(id: "t", url: server.url("hls/v/index.m3u8"), title: "Film", protocol: .Hls)
        let res = try await DownloadPipeline(http: server, remuxer: ShortRemuxer()).run(c, work.appendingPathComponent("job"), { _ in }, DownloadOptions(resumable: false))
        XCTAssertEqual("ts", res.ext)
        XCTAssertTrue(res.warnings.contains { $0.contains("eksik") }, "\(res.warnings)")
        XCTAssertGreaterThan(FileIO.size(res.file), 100_000)
    }

    func testCopylessIndexMergeGivesSameVideo() async throws {
        try requireFfmpeg()
        let c = MediaCandidate(id: "t", url: try makeImgHls(), title: "Film", protocol: .Hls)
        let job = work.appendingPathComponent("jobidx")
        let res = try await DownloadPipeline(http: server, remuxer: TestRemuxer()).run(c, job, { _ in }, DownloadOptions(resumable: false))
        let probe = try Ffmpeg.probe(res.file)
        XCTAssertEqual("mp4", res.ext); XCTAssertTrue(probe.streams.contains { $0.contains("video") }); XCTAssertGreaterThan(probe.duration, 10)
        XCTAssertFalse(FileIO.exists(job.appendingPathComponent("video")), "segment klasörü silinmedi")
    }
}
