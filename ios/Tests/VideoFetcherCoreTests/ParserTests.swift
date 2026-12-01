import XCTest
@testable import VideoFetcherCore

/// Android `ParserTests.kt` karşılığı (C# masaüstü testlerinden gelenler dahil).
final class ParserTests: XCTestCase {
    let noHeaders: [String: String] = [:]

    func testMasterPlaylistVariantsOrderedByBandwidth() throws {
        let m3u8 = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
        720p/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=3840x2160,CODECS="hvc1.1.6.L150,mp4a.40.2"
        4k/index.m3u8
        """
        let r = try HlsParser.parse(m3u8, baseUrl: "https://cdn.example.com/hls/master.m3u8", pageTitle: "Test", headers: noHeaders)
        XCTAssertTrue(r.isMaster); XCTAssertFalse(r.isEncrypted)
        XCTAssertEqual(2, r.variants.count)
        XCTAssertEqual("3840x2160", r.variants[0].resolution)
        XCTAssertEqual("https://cdn.example.com/hls/4k/index.m3u8", r.variants[0].url)
        XCTAssertEqual("hvc1.1.6.L150", r.variants[0].videoCodec)
    }

    func testMasterPlaylistSubtitleTrack() throws {
        let m3u8 = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Türkçe",LANGUAGE="tr",URI="subs/tr.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,SUBTITLES="subs"
        1080p/index.m3u8
        """
        let r = try HlsParser.parse(m3u8, baseUrl: "https://cdn.example.com/hls/master.m3u8", pageTitle: "Test", headers: noHeaders)
        XCTAssertEqual(1, r.subtitles.count)
        XCTAssertEqual("tr", r.subtitles[0].language)
        XCTAssertEqual("https://cdn.example.com/hls/subs/tr.m3u8", r.subtitles[0].url)
    }

    func testAverageBandwidthDoesNotShadowBandwidth() throws {
        let r = try HlsParser.parse("#EXTM3U\n#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=500000,BANDWIDTH=900000,RESOLUTION=640x360\nv.m3u8\n",
                                    baseUrl: "https://x.com/m.m3u8", pageTitle: "T", headers: noHeaders)
        XCTAssertEqual(900000, r.variants[0].bandwidthBps)
    }

    func testSeparateAudioGroupPrefersDefault() throws {
        let m3u8 = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="en",URI="en.m3u8"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="tr",DEFAULT=YES,URI="tr.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO="a"
        v.m3u8
        """
        let r = try HlsParser.parse(m3u8, baseUrl: "https://x.com/h/m.m3u8", pageTitle: "T", headers: noHeaders)
        XCTAssertEqual("https://x.com/h/tr.m3u8", r.variants[0].separateAudioUrl)
    }

    func testAesAndSampleAesAreBlocked() throws {
        for m in ["AES-128", "SAMPLE-AES"] {
            let r = try HlsParser.parse("#EXTM3U\n#EXT-X-KEY:METHOD=\(m),URI=\"k\"\n#EXTINF:2,\na.ts\n", baseUrl: "https://x.com/i.m3u8", pageTitle: "T", headers: noHeaders)
            XCTAssertTrue(r.isEncrypted, m); XCTAssertEqual(m, r.keyMethod)
        }
        let none = try HlsParser.parse("#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:2,\na.ts\n#EXT-X-ENDLIST", baseUrl: "https://x.com/i.m3u8", pageTitle: "T", headers: noHeaders)
        XCTAssertFalse(none.isEncrypted)
    }

    func testMediaPlaylistSegmentsMapAndDuration() throws {
        let r = try HlsParser.parse("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4.004,\ns1.m4s\n#EXTINF:3.5,\ns2.m4s\n#EXT-X-ENDLIST\n",
                                    baseUrl: "https://x.com/p/i.m3u8", pageTitle: "T", headers: noHeaders)
        XCTAssertEqual(3, r.segments.count)
        XCTAssertEqual("https://x.com/p/init.mp4", r.segments[0].url)
        XCTAssertEqual(7.504, r.totalDurationSeconds, accuracy: 1e-9)
        XCTAssertFalse(r.isLive)
    }

    func testByteRangeSegmentsAreParsed() throws {
        let r = try HlsParser.parse("#EXTM3U\n#EXTINF:2,\n#EXT-X-BYTERANGE:1000@0\nall.ts\n#EXTINF:2,\n#EXT-X-BYTERANGE:500\nall.ts\n#EXT-X-ENDLIST\n",
                                    baseUrl: "https://x.com/i.m3u8", pageTitle: "T", headers: noHeaders)
        XCTAssertEqual(0...999, r.segments[0].byteRange)
        XCTAssertEqual(1000...1499, r.segments[1].byteRange)
    }

    func testLiveWithoutEndlist() throws {
        XCTAssertTrue(try HlsParser.parse("#EXTM3U\n#EXTINF:2,\na.ts\n", baseUrl: "https://x.com/i.m3u8", pageTitle: "T", headers: noHeaders).isLive)
    }

    func testDashSeparatesVideoAudioAndDetectsDrm() throws {
        let mpd = """
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011">
          <Period>
            <AdaptationSet mimeType="video/mp4" contentType="video">
              <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed" />
              <Representation id="1" bandwidth="5000000" width="1920" height="1080" codecs="av01.0.08M.08"><BaseURL>video_1080p.mp4</BaseURL></Representation>
            </AdaptationSet>
            <AdaptationSet mimeType="audio/webm" contentType="audio">
              <Representation id="2" bandwidth="160000" codecs="opus"><BaseURL>audio.webm</BaseURL></Representation>
            </AdaptationSet>
          </Period>
        </MPD>
        """
        let r = try DashParser.parse(mpd, baseUrl: "https://cdn.example.com/dash/manifest.mpd")
        XCTAssertTrue(r.isDrmProtected)
        XCTAssertEqual(1, r.videoTracks.count); XCTAssertEqual(1, r.audioTracks.count)
        XCTAssertEqual("av01.0.08M.08", r.videoTracks[0].codecs)
        XCTAssertEqual("https://cdn.example.com/dash/video_1080p.mp4", r.videoTracks[0].url)
        XCTAssertTrue(r.videoTracks[0].isSingleFile)
    }

    func testDashSegmentTemplateIsNotSingleFile() throws {
        let mpd = #"<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet mimeType="video/mp4"><SegmentTemplate media="v_$Number$.m4s" initialization="init.mp4"/><Representation id="1" bandwidth="1" width="1" height="1"/></AdaptationSet></Period></MPD>"#
        XCTAssertFalse(try DashParser.parse(mpd, baseUrl: "https://x.com/m.mpd").videoTracks[0].isSingleFile)
    }

    func testDashRejectsDoctypeEntities() {
        let xxe = #"<?xml version="1.0"?><!DOCTYPE MPD [<!ENTITY x SYSTEM "file:///etc/passwd">]><MPD><Period><BaseURL>&x;</BaseURL></Period></MPD>"#
        XCTAssertThrowsError(try DashParser.parse(xxe, baseUrl: "https://x.com/m.mpd"))
    }

    func testTsSyncOffsetSkipsFakeHeader() {
        var buf = [UInt8](repeating: 0, count: 600)
        buf[0] = 0x89; buf[1] = 0x50; buf[2] = 0x4E; buf[3] = 0x47
        buf[20] = 0x47; buf[20 + 188] = 0x47; buf[20 + 376] = 0x47
        XCTAssertEqual(20, SegmentMerger.findMpegTsSyncOffset(buf, buf.count))
    }

    func testClassifierAndInputNormalization() {
        XCTAssertEqual(.Hls, MediaClassifier.classify("https://a.com/x/master.m3u8?token=1"))
        XCTAssertEqual(.Dash, MediaClassifier.classify("https://a.com/m.mpd"))
        XCTAssertEqual(.DirectFile, MediaClassifier.classify("https://a.com/v.mp4"))
        XCTAssertNil(MediaClassifier.classify("https://a.com/seg1.ts"))
        XCTAssertEqual(.DirectFile, MediaClassifier.classify("https://a.com/stream", "video/mp4"))
        XCTAssertTrue(MediaClassifier.isSubtitle("https://a.com/tr.vtt?x=1"))
        XCTAssertEqual("https://ornek.com/a", MediaClassifier.normalizeUserInput("  ornek.com/a "))
        XCTAssertNil(MediaClassifier.normalizeUserInput("kedi videosu"))
        XCTAssertNil(MediaClassifier.normalizeUserInput(""))
        XCTAssertTrue(MediaClassifier.isBlockedAdHost("securepubads.g.doubleclick.net"))
        XCTAssertFalse(MediaClassifier.isBlockedAdHost("cdn.example.com"))
    }

    func testFileNamesKeepTurkishAndStripInvalid() {
        XCTAssertEqual("Çılgın Şöför_ Bölüm 1", FileNames.sanitize("Çılgın Şöför: Bölüm 1"))
        XCTAssertEqual("a_b_c", FileNames.sanitize("a/b\\c"))
        XCTAssertEqual("video", FileNames.sanitize("  ...  "))
        XCTAssertEqual("video", FileNames.sanitize("CON"))
        XCTAssertLessThanOrEqual(FileNames.sanitize(String(repeating: "ğ", count: 200)).utf8.count, 120)
        XCTAssertEqual("Film_720p_235959.mp4", FileNames.buildOutputName("Film", "1280x720", "235959", "mp4"))
        let existing: Set<String> = ["a.mp4", "a (2).mp4"]
        XCTAssertEqual("a (3).mp4", FileNames.uniqueName("a.mp4") { existing.contains($0) })
        XCTAssertEqual("b.mp4", FileNames.uniqueName("b.mp4") { existing.contains($0) })
    }

    func testRelevanceAndLabelsMatchDesktop() {
        XCTAssertEqual(100, Relevance.score(2400, 5_000_000, "https://cdn/x/1080/index.m3u8", "1920x1080"))
        XCTAssertLessThan(Relevance.score(30, nil, "https://ads.example/preroll/ad.m3u8"), 40)
        XCTAssertEqual("S01E05 Dizi Adı", Relevance.displayTitle("1. Sezon 5. Bölüm Dizi Adı izle | Site"))
        XCTAssertEqual("1080p Full HD", Relevance.qualityLabel("1920x1080", "", "Hls"))
        XCTAssertEqual("720p HD", Relevance.qualityLabel("HLS", "https://c/v/720p/index.m3u8", "Hls"))
        XCTAssertEqual("Otomatik (HLS)", Relevance.qualityLabel("HLS", "https://c/v/index.m3u8", "Hls"))
    }

    func testRedactionHidesQueryTokens() {
        let r = Urls.redact("https://cdn.example.com/v/master.m3u8?token=SECRET&sig=abc")
        XCTAssertFalse(r.contains("SECRET")); XCTAssertTrue(r.hasPrefix("https://cdn.example.com/"))
    }

    func testAudioLanguageFromHlsAndHints() throws {
        let master = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Türkçe",LANGUAGE="tur",DEFAULT=YES,AUTOSELECT=YES,URI="tr/a.m3u8"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",LANGUAGE="en",URI="en/a.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,AUDIO="aud"
        v1080.m3u8
        """
        let p = try HlsParser.parse(master, baseUrl: "https://cdn.test/x/master.m3u8", pageTitle: "Film", headers: [:])
        XCTAssertEqual("tr", p.variants.first?.audioLanguage)
        XCTAssertEqual(["tr", "en"], p.variants.first?.audioRenditions?.map { $0.language })
        XCTAssertEqual("https://cdn.test/x/tr/a.m3u8", p.variants.first?.separateAudioUrl)

        XCTAssertEqual("tr", AudioLanguage.guess(hls: nil, hints: ["https://site.test/dizi/the-office-1-sezon-2-bolum-turkce-dublaj"]))
        XCTAssertEqual("orig", AudioLanguage.guess(hls: nil, hints: ["https://site.test/film/inception-turkce-altyazili-izle"]))
        XCTAssertEqual("orig", AudioLanguage.guess(hls: "und", hints: [nil, "Inception Türkçe Altyazılı Full HD İzle"]))
        XCTAssertNil(AudioLanguage.guess(hls: nil, hints: ["https://site.test/film/inception-izle", "Inception İzle"]))
        // Hem dublaj hem altyazı geçiyorsa (sayfada iki seçenek) karar bir sonraki ipucuna kalır.
        XCTAssertEqual("tr", AudioLanguage.guess(hls: nil, hints: ["Dublaj ve Altyazılı seçenekleri", "https://player.test/embed/123?dil=tr-dublaj"]))
        XCTAssertEqual("en", AudioLanguage.guess(hls: "eng", hints: ["dublaj"]))
    }

    func testHlsSizeIsMeasuredFromSegmentsNotPeakBandwidth() async throws {
        // 10 parça × 4 sn, her parça 500 KB → ≈ 5 MB; BANDWIDTH=8 Mbps (tepe) 40 MB derdi.
        let segs = (0..<10).map { HlsSegment(index: $0, url: "https://cdn.test/s\($0).ts", durationSeconds: 4) }
        let http = FakeSizes(500_000)
        let sz = await CandidateResolver.measureSize(http, segs, [:])
        XCTAssertEqual(5_000_000, sz)
        let ranged = (0..<3).map { HlsSegment(index: $0, url: "x", durationSeconds: 4, byteRange: Int64($0 * 100)...Int64($0 * 100 + 99)) }
        let sz2 = await CandidateResolver.measureSize(http, ranged, [:])
        XCTAssertEqual(300, sz2)
    }
}

/// HEAD'e sabit Content-Length dönen sahte istemci.
final class FakeSizes: HttpFetcher {
    let size: Int64
    init(_ s: Int64) { size = s }
    func open(_ url: String, headers: [String: String], method: String, range: ClosedRange<Int64>?) async throws -> HttpResponse {
        HttpResponse(code: 200, headers: ["Content-Length": "\(size)"], body: nil, finalUrl: url)
    }
}
