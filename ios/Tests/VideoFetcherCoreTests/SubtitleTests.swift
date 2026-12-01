import XCTest
@testable import VideoFetcherCore

/// Android `SubtitleV05Tests`, `NamerTests`, `SubtitleV06Tests`, `SubtitleV011Tests` karşılıkları.
final class SubtitleTests: XCTestCase {
    var root: URL!
    var server: MockServer!
    var work: URL!
    override func setUp() { root = tempDir("subroot"); server = MockServer(root); work = tempDir("sub") }
    override func tearDown() { FileIO.delete(root); FileIO.delete(work) }

    // Python zipfile/gzip ile üretilmiş (deflate) gerçek arşivler: saf Swift inflate'i sınar.
    static let zipB64 = "UEsDBBQAAAAIALhkgV2DFtyMAwAAAAEAAAAKAAAAcmVhZG1lLnR4dKsAAFBLAwQUAAAACAC4ZIFdZ6tjxygAAAAuAAAABgAAAGVwLnNydDPkMjCwAiFDHQMDAwVdXTsFqICRjqmBAZdvalFGYlKiQsqfvMpELgBQSwECFAMUAAAACAC4ZIFdgxbcjAMAAAABAAAACgAAAAAAAAAAAAAAgAEAAAAAcmVhZG1lLnR4dFBLAQIUAxQAAAAIALhkgV1nq2PHKAAAAC4AAAAGAAAAAAAAAAAAAACAASsAAABlcC5zcnRQSwUGAAAAAAIAAgBsAAAAdwAAAAAA"
    static let packB64 = "UEsDBBQAAAAIALhkgV3K2XMRSAAAAH4AAAARAAAARGV4dGVyLlMwMUUwMS5zcnQz5DIwsAIhQx0DAwMFXV07BaiAEUiAyyk/pzRXwVChOLEks4iLywim3BhduQlYeWZ2Zl5yJheXMUydKbo6M7C60uTSvORSLgBQSwMEFAAAAAgAuGSBXeEBPOlIAAAAfgAAABEAAABEZXh0ZXIuUzAxRTAyLnNydDPkMjCwAiFDHQMDAwVdXTsFqIARSIDLKT+nNFfBSKE4sSSziIvLCKbcGF25CVh5ZnZmXnImF5cxTJ0pujozsLrS5NK85FIuAFBLAwQUAAAACAC4ZIFd+En5vkgAAAB+AAAAEQAAAERleHRlci5TMDFFMDMuc3J0M+QyMLACIUMdAwMDBV1dOwWogBFIgMspP6c0V8FYoTixJLOIi8sIptwYXbkJWHlmdmZeciYXlzFMnSm6OjOwutLk0rzkUi4AUEsBAhQDFAAAAAgAuGSBXcrZcxFIAAAAfgAAABEAAAAAAAAAAAAAAIABAAAAAERleHRlci5TMDFFMDEuc3J0UEsBAhQDFAAAAAgAuGSBXeEBPOlIAAAAfgAAABEAAAAAAAAAAAAAAIABdwAAAERleHRlci5TMDFFMDIuc3J0UEsBAhQDFAAAAAgAuGSBXfhJ+b5IAAAAfgAAABEAAAAAAAAAAAAAAIAB7gAAAERleHRlci5TMDFFMDMuc3J0UEsFBgAAAAADAAMAvQAAAGUBAAAAAA=="
    static let gzB64 = "H4sIAG2VDmsC/zPkMjCwAiFDHQMDAwVdXTsFqIARSIArJDW7KLFIoQSFGhUcFRwVHOGCXAC5HNVkOwQAAA=="
    static let cp1254B64 = "MQowMDowMDowMSwwMDAgLS0+IDAwOjAwOjAyLDAwMAreaW1kaSBnaWRpeW9ydXosIP3wZP1yCg=="
    func b64(_ s: String) -> [UInt8] { [UInt8](Data(base64Encoded: s)!) }

    func t(_ i: Int, _ add: Int = 0) -> String { "00:00:" + pad2(i * 2) + "," + String(add).padStart(3, "0") }
    var trText: String { (1...12).map { "\($0)\n\(t($0)) --> \(t($0, 900))\nBu bir deneme ve ben de seni çok iyi biliyorum, değil mi? Şimdi ne yapacağız \($0)" }.joined(separator: "\n\n") }
    var enText: String { (1...12).map { "\($0)\n\(t($0)) --> \(t($0, 900))\nI know you are right and this is what we have to do, okay \($0)" }.joined(separator: "\n\n") }
    var thumbText: String { "WEBVTT\n\n" + (0..<10).map { "00:00:0\($0).000 --> 00:00:0\($0).999\nsprite.jpg#xywh=\($0 * 160),0,160,90" }.joined(separator: "\n\n") }

    @discardableResult func put(_ path: String, _ text: String) -> String {
        let f = root.appendingPathComponent(path); FileIO.mkdirs(f.deletingLastPathComponent()); try? FileIO.writeText(f, text); return server.url(path)
    }
    func putBytes(_ path: String, _ b: [UInt8]) -> String {
        let f = root.appendingPathComponent(path); FileIO.mkdirs(f.deletingLastPathComponent()); try? Data(b).write(to: f); return server.url(path)
    }

    // V05
    func testTitleParsing() {
        XCTAssertEqual(OnlineSubtitles.Query(title: "Breaking Bad", season: 2, episode: 7), OnlineSubtitles.parse("Breaking Bad 2. Sezon 7. Bölüm İzle | DiziSitesi"))
        XCTAssertEqual(OnlineSubtitles.Query(title: "Dark", season: 1, episode: 3), OnlineSubtitles.parse("Dark S01E03 Türkçe Altyazılı"))
        XCTAssertEqual(OnlineSubtitles.Query(title: "Frieren", season: 1, episode: 12), OnlineSubtitles.parse("Frieren 12. Bölüm - AnimeSitesi"))
        XCTAssertEqual(OnlineSubtitles.Query(title: "Inception", season: nil, episode: nil), OnlineSubtitles.parse("Inception Full HD İzle"))
    }

    func testTurkishWindows1254IsDecoded() {
        let text = "1\n00:00:01,000 --> 00:00:02,000\nŞimdi gidiyoruz, ığdır\n"
        XCTAssertEqual(text, OnlineSubtitles.decode(b64(Self.cp1254B64), "tr"))
        XCTAssertEqual(text, OnlineSubtitles.decode(Array(text.utf8), "tr"))
    }

    func testZippedAndGzippedSubtitlesAreUnpacked() async throws {
        let text = try await OnlineSubtitles(server).download(SubtitleTrack(language: "tr", name: "x", url: putBytes("sub.zip", b64(Self.zipB64)), format: "online"))
        XCTAssertEqual(["Merhaba dünya"], Subtitles.parse(text).map { $0.text })
        let gz = try await OnlineSubtitles(server).download(SubtitleTrack(language: "en", name: "x", url: putBytes("sub.gz", b64(Self.gzB64)), format: "online"))
        XCTAssertEqual(1, Subtitles.parse(gz).count)
        XCTAssertTrue(gz.contains(String(repeating: "Tekrar tekrar tekrar ", count: 50)))
    }

    func testDashTextAdaptationSetBecomesSubtitle() throws {
        let mpd = """
        <?xml version="1.0"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT10S"><Period>
          <AdaptationSet mimeType="video/mp4"><Representation id="v" bandwidth="1000" width="640" height="360"><BaseURL>v.mp4</BaseURL></Representation></AdaptationSet>
          <AdaptationSet contentType="text" mimeType="text/vtt" lang="tr"><Label>Türkçe</Label><Representation id="s"><BaseURL>tr.vtt</BaseURL></Representation></AdaptationSet>
        </Period></MPD>
        """
        let m = try DashParser.parse(mpd, baseUrl: "https://x.com/a/manifest.mpd")
        XCTAssertEqual(1, m.videoTracks.count)
        XCTAssertEqual(1, m.subtitles.count)
        XCTAssertEqual("tr", m.subtitles[0].language); XCTAssertEqual("https://x.com/a/tr.vtt", m.subtitles[0].url); XCTAssertEqual("Türkçe", m.subtitles[0].name)
    }

    final class FakeEmbedded: EmbeddedSubtitleReader {
        func readTracks(_ file: URL) async -> [(String, [Subtitles.Cue])] {
            [("tur", (1...5).map { Subtitles.Cue(Int64($0) * 1000, Int64($0) * 1000 + 900, "Gömülü satır \($0)") })]
        }
    }

    func testEmbeddedSubtitleUsedWhenPageHasNone() async throws {
        let s = MockServer(Fixtures.root)
        let c = MediaCandidate(id: "t", url: s.url("media/big.mp4"), title: "Örnek", protocol: .DirectFile)
        let res = try await DownloadPipeline(http: s, remuxer: TestRemuxer(), embedded: FakeEmbedded()).run(c, work.appendingPathComponent("job"), { _ in }, DownloadOptions(resumable: false, subtitleLang: "tr"))
        XCTAssertTrue(FileIO.readText(res.subtitleFile!)!.contains("Gömülü satır"))
        let res2 = try await DownloadPipeline(http: s, remuxer: TestRemuxer()).run(c, work.appendingPathComponent("job2"), { _ in }, DownloadOptions(resumable: false))
        XCTAssertNil(res2.subtitleFile)
    }

    // Adlandırma (NamerTests)
    func g(_ t: String?, og: String? = nil, h1: String? = nil, url: String? = nil) -> MediaNamer.Name { MediaNamer.guess(t, og, h1, url) }
    func testSiteNameIsDroppedAndEpisodeFound() {
        let n = g("AnimeciX - Anime Bilgi ve Paylaşım Platformu", h1: "One Piece 1050. Bölüm", url: "https://animecix.tv/titles/1/one-piece/season/1/episode/1050")
        XCTAssertEqual("One Piece - S01E1050", n.display())
        XCTAssertEqual("One Piece/Sezon 01", n.folder())
    }
    func testTurkishSeasonEpisodeTitle() {
        XCTAssertEqual("Breaking Bad - S02E07", g("Breaking Bad 2. Sezon 7. Bölüm İzle | DiziSitesi", url: "https://dizisitesi.com/x").display())
    }
    func testSlugUsedWhenTitlesAreGeneric() {
        XCTAssertEqual("Kurulus Osman - S01E12", g("FilmSitesi - Ana Sayfa", url: "https://filmsitesi.com/izle/kurulus-osman-12-bolum").display())
    }
    func testMovieWithYear() {
        let n = g("Inception (2010) Türkçe Altyazılı Full HD İzle - FilmSitesi", url: "https://filmsitesi.com/inception")
        XCTAssertEqual("Inception (2010)", n.display()); XCTAssertNil(n.folder())
    }
    func testParseOwnDisplay() {
        let n = MediaNamer.parse("Dark - S01E03 - Gestern und Heute")
        XCTAssertEqual("Dark", n.title); XCTAssertEqual(3, n.episode); XCTAssertEqual("Gestern und Heute", n.episodeTitle)
    }

    // V06
    func testLanguageNormalizationAndDetection() {
        XCTAssertEqual("tr", SubtitleLang.normalize("tur")); XCTAssertEqual("tr", SubtitleLang.normalize("Türkçe"))
        XCTAssertEqual("en", SubtitleLang.normalize("English")); XCTAssertEqual("en", SubtitleLang.normalize("eng"))
        XCTAssertEqual("und", SubtitleLang.normalize("und")); XCTAssertEqual("und", SubtitleLang.normalize("Altyazı (und)"))
        XCTAssertEqual("tr", SubtitleLang.detect(Subtitles.parse(trText).map { $0.text }.joined(separator: " ")))
        XCTAssertEqual("en", SubtitleLang.detect(Subtitles.parse(enText).map { $0.text }.joined(separator: " ")))
        XCTAssertTrue(SubtitleLang.looksLikeThumbnails(thumbText))
    }

    func testEightUndTracksCollapse() {
        let segs = (1...6).map { SubtitleTrack(language: "und", name: "Altyazı (und)", url: "https://cdn.x.com/subs/tr/seg_\($0).vtt", format: "vtt") }
        let thumbs = SubtitleTrack(language: "und", name: "Altyazı (und)", url: "https://cdn.x.com/thumbs/sprite.vtt", format: "vtt")
        let real = SubtitleTrack(language: "und", name: "Altyazı (und)", url: "https://cdn.x.com/film/english.vtt", format: "vtt")
        let out = SubtitleLang.consolidate(segs + [thumbs, real, real])
        XCTAssertEqual([real.url], out.map { $0.url })
        XCTAssertEqual("en", out[0].language)
    }

    func testSiteTrackChosenByContentNotLabel() async {
        let c = MediaCandidate(id: "t", url: "https://x/v.mp4", title: "Film", protocol: .DirectFile, subtitles: [
            SubtitleTrack(language: "und", name: "Altyazı (und)", url: put("subs/a.vtt", thumbText), format: "vtt"),
            SubtitleTrack(language: "und", name: "Altyazı (und)", url: put("subs/b.srt", enText), format: "srt"),
            SubtitleTrack(language: "und", name: "Altyazı (und)", url: put("subs/c.srt", trText), format: "srt"),
        ])
        let r = SubtitleResolver(SubtitleFetcher(server), nil, OnlineSubtitles(server))
        let tr = await r.site(c, "tr"); XCTAssertTrue(tr?.cues.first?.text.hasPrefix("Bu bir deneme") ?? false)
        let en = await r.site(c, "en"); XCTAssertTrue(en?.cues.first?.text.hasPrefix("I know") ?? false)
        let lying = c.with { $0.subtitles = [SubtitleTrack(language: "tr", name: "Türkçe", url: put("subs/d.srt", enText), format: "srt")] }
        let none = await r.site(lying, "tr"); XCTAssertNil(none)
    }

    func testMovieHashMatchesReference() throws {
        let f = work.appendingPathComponent("z.bin"); try Data(count: 200_000).write(to: f)
        XCTAssertEqual(String(200_000, radix: 16).padStart(16, "0"), try OnlineSubtitles.movieHash(f))
    }

    func probeStreams(_ f: URL) throws -> String {
        try Ffmpeg.probeRaw(["-v", "error", "-show_entries", "stream=index,codec_type,codec_name:stream_tags=language", "-of", "compact", f.path])
    }
    func decodeErr(_ f: URL) throws -> String {
        let p = Process(); p.executableURL = URL(fileURLWithPath: Ffmpeg.ffmpeg!)
        p.arguments = ["-v", "error", "-i", f.path, "-map", "0:v", "-map", "0:a", "-f", "null", "-"]
        let pipe = Pipe(); p.standardOutput = pipe; p.standardError = pipe
        try p.run(); let d = pipe.fileHandleForReading.readDataToEndOfFile(); p.waitUntilExit()
        return String(decoding: d, as: UTF8.self).trimmed
    }

    func checkEmbedded(_ src: URL, _ label: String) throws {
        let cues = Subtitles.parse(trText)
        let out = work.appendingPathComponent("\(label).out.mp4")
        XCTAssertTrue(try Mp4SubtitleEmbedder.embed(src, out, cues, "tur", title: "Türkçe"), "\(label): gömülemedi")
        let streams = try probeStreams(out)
        print("MP4[\(label)] \(streams)")
        XCTAssertTrue(streams.contains("codec_name=mov_text"), "\(label): mov_text yok")
        XCTAssertTrue(streams.contains("tag:language=tur"), "\(label): dil yok")
        XCTAssertTrue(streams.contains("codec_name=h264") && streams.contains("codec_name=aac"))
        XCTAssertEqual("", try decodeErr(out), "\(label): çözme hatası")
        let srt = work.appendingPathComponent("\(label).srt")
        try Ffmpeg.run("-i", out.path, "-map", "0:s:0", srt.path)
        let back = Subtitles.parse(FileIO.readText(srt)!)
        XCTAssertEqual(cues.count, back.count)
        XCTAssertEqual(cues[3].text, Rx("<[^>]+>").replace(back[3].text, with: ""))
        XCTAssertEqual(cues[3].startMs, back[3].startMs)
    }

    func testEmbedsIntoMp4WithMoovAtEndAndAtFront() throws {
        try requireFfmpeg()
        let sample = Fixtures.root.appendingPathComponent("media/sample.mp4")
        let end = work.appendingPathComponent("end.mp4"); try Ffmpeg.run("-i", sample.path, "-c", "copy", end.path)
        let front = work.appendingPathComponent("front.mp4"); try Ffmpeg.run("-i", sample.path, "-c", "copy", "-movflags", "+faststart", front.path)
        try checkEmbedded(end, "moov-end")
        try checkEmbedded(front, "moov-front")
        let frag = work.appendingPathComponent("frag.mp4"); try Ffmpeg.run("-i", sample.path, "-c", "copy", "-movflags", "frag_keyframe+empty_moov", frag.path)
        XCTAssertFalse(try Mp4SubtitleEmbedder.embed(frag, work.appendingPathComponent("frag.out.mp4"), Subtitles.parse(trText), "tur"))
    }

    func testEmbedsInPlaceWithoutCopy() throws {
        try requireFfmpeg()
        let sample = Fixtures.root.appendingPathComponent("media/sample.mp4")
        for (label, flags) in [("end", [String]()), ("front", ["-movflags", "+faststart"])] {
            let f = work.appendingPathComponent("inplace-\(label).mp4")
            try Ffmpeg.run(["-i", sample.path, "-c", "copy"] + flags + [f.path])
            let before = FileIO.size(f)
            XCTAssertTrue(try Mp4SubtitleEmbedder.embedInPlace(f, Subtitles.parse(trText), "tur", title: "Türkçe"), "\(label): yerinde gömülemedi")
            XCTAssertGreaterThan(FileIO.size(f), before)
            let streams = try probeStreams(f)
            XCTAssertTrue(streams.contains("codec_name=mov_text") && streams.contains("tag:language=tur") && streams.contains("codec_name=h264"), "\(label): \(streams)")
            XCTAssertEqual("", try decodeErr(f))
            let srt = work.appendingPathComponent("inplace-\(label).srt"); try Ffmpeg.run("-i", f.path, "-map", "0:s:0", srt.path)
            XCTAssertEqual(Subtitles.parse(trText).count, Subtitles.parse(FileIO.readText(srt)!).count)
        }
    }

    func testPageGeneratedSubtitleAsDataUrl() async {
        let vtt = "WEBVTT\n\n" + (1...12).map { "00:00:" + pad2($0 * 2) + ".000 --> 00:00:" + pad2($0 * 2) + ".900\nBu bir deneme ve ben de seni çok iyi biliyorum, değil mi? \($0)" }.joined(separator: "\n\n")
        let data = "data:text/vtt;base64," + Data(vtt.utf8).base64EncodedString()
        let c = MediaCandidate(id: "t", url: "https://x/v.mp4", title: "Film", protocol: .DirectFile, subtitles: [SubtitleTrack(language: "und", name: "Altyazı (oynatıcı)", url: data, format: "vtt")])
        XCTAssertEqual(1, SubtitleLang.consolidate(c.subtitles).count)
        let r = await SubtitleResolver(SubtitleFetcher(server), nil, OnlineSubtitles(server)).site(c, "tr")
        XCTAssertEqual(12, r?.cues.count)
    }

    func testPipelinePicksTurkishFromUndTracksAndEmbeds() async throws {
        try requireFfmpeg()
        let s = MockServer(Fixtures.root)
        let subsDir = Fixtures.root.appendingPathComponent("subs"); FileIO.mkdirs(subsDir)
        try FileIO.writeText(subsDir.appendingPathComponent("p1.vtt"), thumbText)
        try FileIO.writeText(subsDir.appendingPathComponent("p2.srt"), enText)
        try FileIO.writeText(subsDir.appendingPathComponent("p3.srt"), trText)
        let c = MediaCandidate(id: "t", url: s.url("media/sample.mp4"), title: "Örnek Film", protocol: .DirectFile, subtitles: [
            SubtitleTrack(language: "und", name: "Altyazı (und)", url: s.url("subs/p1.vtt"), format: "vtt"),
            SubtitleTrack(language: "und", name: "Altyazı (und)", url: s.url("subs/p2.srt"), format: "srt"),
            SubtitleTrack(language: "und", name: "Altyazı (und)", url: s.url("subs/p3.srt"), format: "srt"),
        ])
        let res = try await DownloadPipeline(http: s, remuxer: TestRemuxer()).run(c, work.appendingPathComponent("job"), { _ in }, DownloadOptions(resumable: false, subtitleLang: "tr"))
        XCTAssertNotNil(res.subtitleFile, "gömülse de yan .srt kalır")
        XCTAssertTrue(try probeStreams(res.file).contains("tag:language=tur"))
        XCTAssertTrue(res.warnings.contains("Altyazı: Türkçe"), "\(res.warnings)")
        let none = try await DownloadPipeline(http: s, remuxer: TestRemuxer()).run(c, work.appendingPathComponent("job2"), { _ in }, DownloadOptions(resumable: false))
        XCTAssertNil(none.subtitleFile); XCTAssertFalse(try probeStreams(none.file).contains("mov_text"))
    }

    // V011
    func testCandidatesDiziyouStyle() {
        let c = SubtitleGuesser.candidates("https://storage.example.co/episodes/48213/play.m3u8?t=abc", "tr")
        XCTAssertEqual("https://storage.example.co/subtitles/48213/tr.vtt", c.first)
        XCTAssertTrue(c.contains("https://storage.example.co/episodes/48213/tr.vtt"))
        XCTAssertLessThanOrEqual(c.count, SubtitleGuesser.MAX)
        let q = SubtitleGuesser.candidates("https://cdn.x/video/abc/1080p/index.m3u8", "en")
        XCTAssertTrue(q.contains("https://cdn.x/subtitles/abc/en.vtt"), "\(q)")
    }

    func testGuesserFindsUnloadedTrackAndChecksLanguage() async {
        put("episodes/77/play.m3u8", "#EXTM3U\n")
        put("subtitles/77/tr.vtt", "WEBVTT\n\n" + trText.replacingOccurrences(of: ",", with: "."))
        put("subtitles/77/en.vtt", "WEBVTT\n\n" + enText.replacingOccurrences(of: ",", with: "."))
        let g = SubtitleGuesser(server)
        let tr = await g.find(server.url("episodes/77/play.m3u8"), [:], "tr")
        XCTAssertTrue(tr?.url.hasSuffix("/subtitles/77/tr.vtt") ?? false)
        let en = await g.find(server.url("episodes/77/play.m3u8"), [:], "en")
        XCTAssertTrue(en?.url.hasSuffix("/subtitles/77/en.vtt") ?? false)
        let none = await g.find(server.url("episodes/99/play.m3u8"), [:], "tr")
        XCTAssertNil(none)
        let cand = MediaCandidate(id: "x", url: server.url("episodes/77/play.m3u8"), title: "Dizi 1. Sezon 3. Bölüm", protocol: .Hls)
        let r = await SubtitleResolver(SubtitleFetcher(server), nil, OnlineSubtitles(server), g).site(cand, "tr")
        XCTAssertEqual(12, r?.cues.count)
    }

    func testGuesserRejectsWrongLanguageFile() async {
        put("episodes/5/play.m3u8", "#EXTM3U\n")
        put("subtitles/5/tr.vtt", "WEBVTT\n\n" + enText.replacingOccurrences(of: ",", with: "."))
        let r = await SubtitleGuesser(server).find(server.url("episodes/5/play.m3u8"), [:], "tr")
        XCTAssertNil(r)
    }

    func testParseYearAndEpisode() {
        let q = OnlineSubtitles.parse("Final Table (2026) 1. Sezon 3. Bölüm izle | diziyou")
        XCTAssertEqual("Final Table", q.title); XCTAssertEqual(1, q.season); XCTAssertEqual(3, q.episode); XCTAssertEqual(2026, q.year)
        let se = OnlineSubtitles.seOf("Show.S02E07.1080p.WEB"); XCTAssertEqual(2, se.0); XCTAssertEqual(7, se.1)
        let none = OnlineSubtitles.seOf("Movie.2019.1080p"); XCTAssertNil(none.0); XCTAssertNil(none.1)
    }

    func testDurationCheckRejectsOtherEpisodeOrShow() {
        func cues(_ endSec: Int64) -> [Subtitles.Cue] { [Subtitles.Cue(1000, 2000, "a"), Subtitles.Cue(endSec * 1000 - 2000, endSec * 1000, "b")] }
        XCTAssertTrue(SubtitleResolver.fitsDuration(cues(2500), 2600))
        XCTAssertFalse(SubtitleResolver.fitsDuration(cues(3600), 2600), "çok uzun")
        XCTAssertFalse(SubtitleResolver.fitsDuration(cues(900), 2600), "çok kısa")
        XCTAssertTrue(SubtitleResolver.fitsDuration(cues(900), 0), "süre bilinmiyor")
    }

    func testSeasonPackPicksRightEpisodeFromZip() async throws {
        let url = putBytes("pack.zip", b64(Self.packB64)) + "#ep=S01E03"
        let text = try await OnlineSubtitles(server).download(SubtitleTrack(language: "tr", name: "SubDL · Dexter S01", url: url, format: "online"))
        XCTAssertTrue(text.contains("Bolum 3")); XCTAssertFalse(text.contains("Bolum 1"))
    }

    /// Uçtan uca internet araması: gerçek biçimli IMDb öneri ve OpenSubtitles (Stremio v3) yanıtlarıyla.
    /// (Kaçışlı "\/" adresler, iç içe nesneler, sayı alanları, 3 harfli dil kodu.)
    func testOnlineSearchEndToEndWithRealisticResponses() async throws {
        let imdb = #"{"d":[{"i":{"height":1500,"imageUrl":"https:\/\/m.media-amazon.com\/images\/M\/x.jpg","width":1000},"id":"tt0903747","l":"Breaking Bad","q":"TV series","qid":"tvSeries","rank":15,"s":"Bryan Cranston, Aaron Paul","y":2008,"yr":"2008-2013"},{"id":"tt1232456","l":"Breaking Bad: Original Minisodes","qid":"tvMiniSeries","y":2009}],"q":"breaking bad","v":1}"#
        let subs = #"{"subtitles":[{"id":"1952","url":"https:\/\/subs5.strem.io\/en\/download\/file\/1952","SubEncoding":"UTF-8","lang":"tur","m":"i","g":"2"},{"id":"77","url":"https:\/\/subs5.strem.io\/en\/download\/file\/77","lang":"eng"}],"cacheMaxAge":14400}"#
        server.routes.withLock {
            $0["/suggestion/b/breaking+bad.json"] = { r in jsonResponse(imdb, r.url) }
            $0["/subtitles/series/tt0903747:2:7.json"] = { r in jsonResponse(subs, r.url) }
        }
        let found = await OnlineSubtitles(server).search("Breaking Bad 2. Sezon 7. Bölüm İzle | DiziSitesi", lang: "tr")
        XCTAssertEqual(1, found.count, "\(found.map { $0.name })")
        XCTAssertEqual("https://subs5.strem.io/en/download/file/1952", found.first?.url)
        XCTAssertEqual("online", found.first?.format)
        XCTAssertTrue(found.first?.name.hasPrefix("OpenSubtitles") == true)
        let en = await OnlineSubtitles(server).search("Breaking Bad S02E07", lang: "en")
        XCTAssertEqual(["https://subs5.strem.io/en/download/file/77"], en.map { $0.url })
    }
}
