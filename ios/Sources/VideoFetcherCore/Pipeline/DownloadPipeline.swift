import Foundation

/// Kayıpsız kap dönüştürücü. iOS'ta `TsToMp4` + AVFoundation; testlerde ffmpeg ya da `TsToMp4`.
public protocol Remuxer: AnyObject {
    /// `expectedSec`: kaynağın bilinen süresi; `progress`: (0..1, yöntem adı).
    func remux(_ video: URL, _ audio: URL?, _ output: URL, audioOnly: Bool, trim: TimeRange?, expectedSec: Double?,
               progress: @escaping (Double, String) -> Void) async throws -> RemuxReport
    /// true: `.vfcat` segment dizinini doğrudan okuyabilir (birleştirme kopyası gerekmez).
    var supportsSegmentIndex: Bool { get }
}

/// İndirilen dosyanın içindeki (gömülü) altyazı izleri; iOS'ta AVAssetReader.
public protocol EmbeddedSubtitleReader: AnyObject {
    func readTracks(_ file: URL) async -> [(String, [Subtitles.Cue])]
}

/// Videonun birkaç bölümünden konuşma işareti (otomatik altyazı eşitleme); iOS'ta AVAssetReader ile PCM.
public protocol SpeechProbe: AnyObject {
    func windows(_ file: URL, spanMs: Int64) async throws -> [SubtitleSync.Window]
    func durationMs(_ file: URL) async -> Int64
}

/// Yeniden kodlama gerektiren efektler (HDR→SDR, sinema, küçült, altyazı yakma); iOS'ta AVAssetExportSession / AVAssetWriter.
public protocol VideoProcessor: AnyObject {
    func process(_ input: URL, _ output: URL, _ effect: VideoEffect, progress: @escaping (Double) -> Void, burnIn: [Subtitles.Cue]?) async throws
}

public struct RemuxReport: Sendable {
    public let hasVideo: Bool, hasAudio: Bool
    public var videoMime: String? = nil, audioMime: String? = nil
    public var durationUs: Int64 = -1
    public var method: String = ""
    public init(hasVideo: Bool, hasAudio: Bool, videoMime: String? = nil, audioMime: String? = nil, durationUs: Int64 = -1, method: String = "") {
        self.hasVideo = hasVideo; self.hasAudio = hasAudio; self.videoMime = videoMime; self.audioMime = audioMime; self.durationUs = durationUs; self.method = method
    }
}

public struct PipelineResult: Sendable, KtCopy {
    public var file: URL
    public var mimeType: String
    public var ext: String
    public var hasAudio: Bool?
    public var warnings: [String]
    public var subtitleFile: URL? = nil
    public var subtitleLanguage: String? = nil
}

/// `ExecuteDownloadJobAsync` akışının platformdan bağımsız kısmı. Çıktı `workDir` içinde kalır.
/// `resumable=false` iken hata/iptalde ara dosyalar silinir; true iken korunur. Başarısız iş asla dosya döndürmez.
public final class DownloadPipeline: @unchecked Sendable {
    let http: HttpFetcher
    let remuxer: Remuxer
    let range: RangeDownloader
    let hls: HlsSegmentDownloader
    let processor: VideoProcessor?
    let subtitles: SubtitleFetcher
    let embedded: EmbeddedSubtitleReader?
    let online: OnlineSubtitles
    let resolver: SubtitleResolver
    let speech: SpeechProbe?

    public init(http: HttpFetcher, remuxer: Remuxer, range: RangeDownloader? = nil, hls: HlsSegmentDownloader? = nil, processor: VideoProcessor? = nil,
                embedded: EmbeddedSubtitleReader? = nil, speech: SpeechProbe? = nil, resolver: SubtitleResolver? = nil) {
        self.http = http; self.remuxer = remuxer
        self.range = range ?? RangeDownloader(http)
        self.hls = hls ?? HlsSegmentDownloader(http)
        self.processor = processor
        self.subtitles = SubtitleFetcher(http)
        self.embedded = embedded
        self.online = OnlineSubtitles(http)
        self.resolver = resolver ?? SubtitleResolver(SubtitleFetcher(http), embedded, OnlineSubtitles(http), SubtitleGuesser(http))
        self.speech = speech
    }

    public func run(_ candidate: MediaCandidate, _ workDir: URL, _ listener: @escaping ProgressListener,
                    _ options: DownloadOptions = DownloadOptions(resumable: false), stats: JobStats = JobStats()) async throws -> PipelineResult {
        try await JobStats.$current.withValue(stats) { try await runInner(candidate, workDir, listener, options, stats) }
    }

    private func runInner(_ candidate: MediaCandidate, _ workDir: URL, _ listener: @escaping ProgressListener, _ options: DownloadOptions,
                          _ stats: JobStats) async throws -> PipelineResult {
        if let r = candidate.unsupportedReason { throw DownloadError(.Unsupported, r) }
        let burn = options.burnSubtitles && !candidate.audioOnly
        if (options.effect != .None || burn) && processor == nil {
            throw DownloadError(.Unsupported, "Bu cihazda görüntü işleme (efekt / altyazı yakma) yapılamıyor.")
        }
        FileIO.mkdirs(workDir)
        let progress = MonotonicProgress(listener)
        let effectShare: Double = candidate.audioOnly ? 0 : (options.effect == .Shrink ? 0.5 : ((options.effect != .None || burn) ? 0.3 : 0))
        // Altyazı, video inerken paralel aranır (site → internet, dosyaya gerek olmadan): indirme bitince beklenmez.
        let earlyLangs = (options.subtitle == nil && !candidate.audioOnly)
            ? (options.subtitleLang ?? options.onlineSubtitleLang ?? "").components(separatedBy: ",").map { $0.trimmed }.filter { !$0.isBlank } : []
        let allowOnline = options.onlineSubtitleLang != nil
        let resolver = self.resolver
        let early: Task<SubtitleResolver.Found?, Never>? = earlyLangs.isEmpty ? nil : Task {
            for l in earlyLangs {
                if let f = await resolver.site(candidate, l) { return f }
                if allowOnline, let f = await resolver.online(candidate.title, nil, l, candidate.durationSeconds) { return f }
            }
            return nil
        }
        defer { early?.cancel() }
        do {
            progress.scale(0, 1 - effectShare)
            let t0 = nowMs()
            var result: PipelineResult
            switch candidate.protocol {
            case .DirectFile: result = try await direct(candidate, workDir, progress, options)
            case .Hls: result = try await hlsJob(candidate, workDir, progress, options)
            case .Dash: result = try await dashJob(candidate, workDir, progress, options)
            }
            stats.downloadMs.set(nowMs() - t0); stats.bytes.set(FileIO.size(result.file))
            var cues: [Subtitles.Cue]? = nil
            var embedCues: ([Subtitles.Cue], String)? = nil
            let isVideo = !candidate.audioOnly && result.mimeType.hasPrefix("video")
            let wantLang = options.subtitleLang ?? (options.subtitle == nil ? options.onlineSubtitleLang : nil)
            var found: SubtitleResolver.Found? = nil
            do {
                if let sub = options.subtitle {
                    let cs = Subtitles.parse(try await subtitles.fetchText(sub, candidate.headers))
                    if cs.isEmpty { throw DownloadError(.Unsupported, "Altyazı dosyasında okunabilir satır bulunamadı.") }
                    found = SubtitleResolver.Found(cues: cs, lang: SubtitleLang.fromHints(sub), source: .Site, label: "Seçilen altyazı")
                } else if let wl = wantLang, isVideo {
                    progress.emit(DownloadProgress(.Merging, nil, 0, nil, "\(SubtitleLang.langName(wl)) altyazı aranıyor…"))
                    let ts = nowMs()
                    found = await early?.value
                    if found == nil {
                        // Paralel arama bulamadı: dosyanın içindeki izler ve dosya karmasıyla internet.
                        for l in wl.components(separatedBy: ",").map({ $0.trimmed }).filter({ !$0.isBlank }) {
                            if let f = await resolver.embedded(result.file, l) { found = f; break }
                            if allowOnline, let f = await resolver.online(candidate.title, result.file, l, candidate.durationSeconds) { found = f; break }
                        }
                    }
                    stats.note("Altyazı: \(found.map { "\($0.label) (\(SubtitleLang.langName($0.lang)))" } ?? "bulunamadı") · indirme sonrası \((nowMs() - ts) / 1000) sn")
                }
            } catch is CancellationError { throw CancellationError()
            } catch {
                result.warnings.append("Altyazı indirilemedi (\((error as? DownloadError)?.message ?? "\(error)")); video altyazısız kaydedildi.")
            }
            if let found {
                var list = options.trim.map { Subtitles.shift(found.cues, $0) } ?? found.cues
                var syncNote: String? = nil
                if found.source == .Online, let speech, options.autoSyncSubtitles {
                    progress.emit(DownloadProgress(.Merging, nil, 0, nil, "Altyazı sese göre eşitleniyor…"))
                    let tsync = nowMs()
                    defer { stats.note("Altyazı eşitleme \((nowMs() - tsync) / 1000) sn") }
                    let dur = await speech.durationMs(result.file)
                    let file = result.file
                    if let r = try? await SubtitleSync.estimateAdaptive(list, dur, { span in try await speech.windows(file, spanMs: span) }) {
                        if r.changes { list = SubtitleSync.apply(list, r); syncNote = "sese göre eşitlendi (\(r.describe()))" } else { syncNote = "sesle uyumlu" }
                    }
                }
                let srt = workDir.appendingPathComponent("subtitle.srt")
                try FileIO.writeText(srt, Subtitles.toSrt(list))
                result.subtitleFile = srt; result.subtitleLanguage = found.lang
                _ = syncNote
                if burn { cues = list } else if options.embedSubtitles && isVideo { embedCues = (list, found.lang) }
            } else if let wl = wantLang, isVideo, options.subtitle == nil {
                result.warnings.append("\(SubtitleLang.langName(wl)) altyazı bulunamadı" + (options.onlineSubtitleLang == nil ? " (internetten arama ayarı kapalı)." : " (sitede, videoda ve internette)."))
            }
            if effectShare > 0 && (options.effect != .None || cues != nil) {
                result = try await applyEffect(result, workDir, progress, options.effect, 1 - effectShare, cues)
            }
            if let ec = embedCues {
                let list = ec.0, lang = ec.1
                let ext = result.file.pathExtension.lowercased()
                if ["mp4", "m4v", "mov"].contains(ext) {
                    progress.emit(DownloadProgress(.Merging, nil, 0, nil, "Altyazı videoya ekleniyor"))
                    let t1 = nowMs()
                    var ok = (try? Mp4SubtitleEmbedder.embedInPlace(result.file, list, SubtitleLang.iso3(lang), title: SubtitleLang.langName(lang))) ?? false
                    if !ok {
                        let tmp = result.file.deletingLastPathComponent().appendingPathComponent(result.file.deletingPathExtension().lastPathComponent + ".sub." + ext)
                        ok = ((try? Mp4SubtitleEmbedder.embed(result.file, tmp, list, SubtitleLang.iso3(lang), title: SubtitleLang.langName(lang))) ?? false)
                            && FileIO.size(tmp) > FileIO.size(result.file)
                        if ok { FileIO.rename(tmp, result.file) } else { FileIO.delete(tmp) }
                    }
                    stats.embedMs.set(nowMs() - t1)
                }
            }
            if let l = result.subtitleLanguage { result.warnings.append("Altyazı: \(SubtitleLang.langName(l))") }
            return result
        } catch {
            if !options.resumable || ((error as? DownloadError).map { [.Drm, .Unsupported, .NotFound].contains($0.kind) } ?? false) {
                FileIO.delete(workDir)
            }
            throw error
        }
    }

    private func applyEffect(_ r: PipelineResult, _ dir: URL, _ p: MonotonicProgress, _ effect: VideoEffect, _ from: Double, _ cues: [Subtitles.Cue]?) async throws -> PipelineResult {
        if r.mimeType != "video/mp4" { throw DownloadError(.Unsupported, "Görüntü efekti yalnızca MP4 çıktıya uygulanabilir.") }
        p.scale(from, 1)
        let msg: String
        switch effect {
        case .HdrToSdr: msg = "HDR → SDR dönüştürülüyor"
        case .Cinema: msg = "Sinema iyileştirmesi uygulanıyor"
        case .Shrink: msg = "Küçültülüyor (H.265) — uzun sürebilir"
        case .None: msg = "Altyazı videoya yazılıyor"
        }
        p.emit(DownloadProgress(.Merging, 0, 0, nil, msg))
        let out = dir.appendingPathComponent("output_fx.mp4")
        do {
            try await processor!.process(r.file, out, effect, progress: { f in p.emit(DownloadProgress(.Merging, f, 0, nil, "Görüntü işleniyor")) }, burnIn: cues)
        } catch let e as DownloadError { FileIO.delete(out); throw e
        } catch is CancellationError { FileIO.delete(out); throw CancellationError()
        } catch { FileIO.delete(out); throw DownloadError(.Remux, "Görüntü efekti uygulanamadı: \(error)", underlying: error) }
        FileIO.delete(r.file)
        return r.with { $0.file = out }
    }

    private func direct(_ c: MediaCandidate, _ dir: URL, _ p: MonotonicProgress, _ o: DownloadOptions) async throws -> PipelineResult {
        let lp: ProgressListener = { p.onProgress($0) }
        if let audioUrl = c.separateAudioUrl, !c.audioOnly {
            p.phase(0, 0.75)
            p.emit(DownloadProgress(.Preparing, nil, 0, nil, "Bağlantı yoklanıyor"))
            let v = try await range.download(c.url, c.headers, dir.appendingPathComponent("direct_video.bin"), lp, resume: o.resumable)
            p.phase(0.75, 0.9)
            let a = try await range.download(audioUrl, c.headers, dir.appendingPathComponent("direct_audio.bin"), lp, resume: o.resumable)
            return try await finalize(v, a, dir, p, c, o, expectedSec: c.durationSeconds > 0 ? c.durationSeconds : nil)
        }
        let needsRemux = c.audioOnly || o.trim != nil
        p.phase(0, needsRemux ? 0.9 : 1)
        p.emit(DownloadProgress(.Preparing, nil, 0, nil, "Bağlantı yoklanıyor"))
        let raw = try await range.download(c.url, c.headers, dir.appendingPathComponent("direct.bin"), lp, resume: o.resumable)
        let kind = MediaClassifier.sniff(FileIO.readHead(raw, 16))
        if kind == .Html { throw DownloadError(.Unsupported, "Bağlantı video yerine bir web sayfası döndürdü. Sayfayı tarayıcıda açıp videoyu oradan yakalayın.") }
        if needsRemux { return try await finalize(raw, nil, dir, p, c, o, expectedSec: c.durationSeconds > 0 ? c.durationSeconds : nil) }
        let (ext, mime) = kind == .WebM ? ("webm", "video/webm") : ("mp4", "video/mp4")
        let out = dir.appendingPathComponent("output.\(ext)")
        FileIO.rename(raw, out)
        return PipelineResult(file: out, mimeType: mime, ext: ext, hasAudio: nil, warnings: [])
    }

    private func hlsJob(_ c: MediaCandidate, _ dir: URL, _ p: MonotonicProgress, _ o: DownloadOptions) async throws -> PipelineResult {
        var warnings: [String] = []
        p.emit(DownloadProgress(.Preparing, nil, 0, nil, "Parça listesi alınıyor"))
        var text: String
        if let m = c.prefetchedManifest, HlsParser.looksLikeHls(m) { text = m } else { text = try await http.fetchText(c.url, c.headers) }
        var base = c.url
        var parsed = try HlsParser.parse(text, baseUrl: base, pageTitle: c.title, headers: c.headers)
        var sepAudio = c.audioOnly ? nil : c.separateAudioUrl
        if parsed.isMaster {
            let pick = c.audioOnly ? parsed.variants.min { ($0.bandwidthBps ?? Int64.max) < ($1.bandwidthBps ?? Int64.max) } : parsed.variants.first
            guard let pick else { throw DownloadError(.Unsupported, "HLS listesinde video yok.") }
            if c.audioOnly, let a = pick.separateAudioUrl { base = a } else {
                if sepAudio == nil && !c.audioOnly { sepAudio = pick.separateAudioUrl }
                base = pick.url
            }
            text = try await http.fetchText(base, c.headers)
            parsed = try HlsParser.parse(text, baseUrl: base, pageTitle: c.title, headers: c.headers)
        }
        if parsed.isEncrypted { throw DownloadError(.Drm, "Bu içerik şifreli (\(parsed.keyMethod ?? "")). Korumalı içerik indirilemez.") }
        if parsed.segments.isEmpty { throw DownloadError(.Unsupported, "HLS segment listesi boş.") }
        if parsed.isLive { warnings.append("Canlı yayın: yalnızca şu an listede bulunan bölüm indirildi.") }
        let (segments, localTrim) = try HlsTrim.select(parsed.segments, o.trim)
        let audioWeight = sepAudio != nil ? 0.2 : 0
        p.phase(0, 0.9 - audioWeight)
        let (videoMerged, vc) = try await downloadAndMerge(segments, c, dir, "video", p)
        var audioMerged: URL? = nil
        if let sa = sepAudio {
            let aParsed = try HlsParser.parse(try await http.fetchText(sa, c.headers), baseUrl: sa, pageTitle: c.title, headers: c.headers)
            if aParsed.isEncrypted { throw DownloadError(.Drm, "Ses akışı şifreli. Korumalı içerik indirilemez.") }
            if !aParsed.segments.isEmpty {
                p.phase(0.9 - audioWeight, 0.9)
                let (aSegs, _) = try HlsTrim.select(aParsed.segments, o.trim)
                audioMerged = try await downloadAndMerge(aSegs, c, dir, "audio", p).0
            }
        }
        var effective = o; effective.trim = localTrim
        do {
            var r = try await finalize(videoMerged, audioMerged, dir, p, c, effective, expectedSec: segments.reduce(0.0) { $0 + $1.durationSeconds })
            r.warnings = warnings + r.warnings
            FileIO.delete(dir.appendingPathComponent("video")); FileIO.delete(dir.appendingPathComponent("audio"))
            return r
        } catch is CancellationError { throw CancellationError()
        } catch {
            // MP4'e çevrilemezse ve ayrı ses/kırpma yoksa ham .ts yine oynatılabilir (VLC gibi): açıkça belirterek kaydet.
            if vc == .Ts && audioMerged == nil && localTrim == nil && !c.audioOnly && FileIO.exists(videoMerged) {
                warnings.append("MP4'e dönüştürülemedi (\((error as? DownloadError)?.message ?? "\(error)")); dosya .ts olarak kaydedildi. VLC gibi oynatıcılarla açılabilir.")
                var raw = videoMerged
                if SegmentIndex.isIndex(videoMerged) {
                    raw = dir.appendingPathComponent("video_merged.ts")
                    try SegmentMerger.materialize(videoMerged, raw)
                    FileIO.delete(dir.appendingPathComponent("video"))
                }
                return PipelineResult(file: raw, mimeType: "video/mp2t", ext: "ts", hasAudio: nil, warnings: warnings)
            }
            throw (error as? DownloadError) ?? DownloadError(.Remux, "Video MP4 olarak birleştirilemedi: \(error)", underlying: error)
        }
    }

    /// Birleştirilmiş dosya ve `.done` işareti varsa segmentler yeniden indirilmez.
    private func downloadAndMerge(_ segments: [HlsSegment], _ c: MediaCandidate, _ dir: URL, _ name: String, _ p: MonotonicProgress) async throws -> (URL, SegmentMerger.Container) {
        let marker = dir.appendingPathComponent("\(name)_merged.done")
        if FileIO.exists(marker), let ext = FileIO.readText(marker)?.trimmed {
            let f = dir.appendingPathComponent("\(name)_merged.\(ext)")
            let ok = FileIO.isFile(f) && FileIO.size(f) > 0 && (!SegmentIndex.isIndex(f) || SegmentIndex.read(f).allSatisfy { FileIO.isFile($0.file) })
            if ok {
                p.emit(DownloadProgress(.Downloading, 1, FileIO.size(f), FileIO.size(f), "Önceden indirilmiş parçalar kullanılıyor"))
                let cext = ext.removingSuffix(".vfcat")
                return (f, SegmentMerger.Container.allCases.first { $0.ext == cext } ?? .Unknown)
            }
        }
        let segs = try await hls.download(segments, c.headers, dir.appendingPathComponent(name), { p.onProgress($0) })
        let tm = nowMs()
        let merged: (URL, SegmentMerger.Container)
        if remuxer.supportsSegmentIndex {
            p.emit(DownloadProgress(.Merging, nil, 0, nil, "Parçalar sıraya diziliyor"))
            merged = try SegmentMerger.writeIndex(segs, dir.appendingPathComponent("\(name)_merged"))
        } else {
            p.emit(DownloadProgress(.Merging, nil, 0, nil, "Parçalar birleştiriliyor"))
            merged = try SegmentMerger.merge(segs, dir.appendingPathComponent("\(name)_merged")) { f in
                p.emit(DownloadProgress(.Merging, nil, 0, nil, "Parçalar birleştiriliyor · %\(Int(f * 100))"))
            }
            FileIO.delete(dir.appendingPathComponent(name))
        }
        JobStats.current?.mergeMs.add(nowMs() - tm)
        try FileIO.writeText(marker, merged.0.lastPathComponent.removingPrefix("\(name)_merged."))
        return merged
    }

    private func dashJob(_ c: MediaCandidate, _ dir: URL, _ p: MonotonicProgress, _ o: DownloadOptions) async throws -> PipelineResult {
        var manifest: String? = nil
        if let m = c.prefetchedManifest, m.containsIC("<MPD") { manifest = m } else if let mu = c.masterUrl { manifest = try await http.fetchText(mu, c.headers) }
        let dash = manifest.flatMap { try? DashParser.parse($0, baseUrl: c.masterUrl ?? c.url) }
        let videoRep = dash?.videoTracks.first { c.dashVideoRepId != nil && $0.id == c.dashVideoRepId }
        let audioRep = dash?.audioTracks.first { c.dashAudioRepId != nil && $0.id == c.dashAudioRepId }
        if c.audioOnly {
            p.phase(0, 0.9)
            guard let a = try await fetchDashRep(audioRep, c.url, c, dir, "audio", p, o) else { throw DownloadError(.Unsupported, "DASH ses akışı bulunamadı.") }
            let r = try await finalize(a, nil, dir, p, c, o)
            FileIO.delete(dir.appendingPathComponent("dash_audio"))
            return r
        }
        let audioUrl = c.separateAudioUrl
        p.phase(0, audioUrl != nil ? 0.75 : 0.9)
        guard let video = try await fetchDashRep(videoRep, c.url, c, dir, "video", p, o) else { throw DownloadError(.Unsupported, "DASH görüntü akışı bulunamadı.") }
        var audio: URL? = nil
        if audioUrl != nil || audioRep != nil {
            p.phase(0.75, 0.9)
            audio = try await fetchDashRep(audioRep, audioUrl, c, dir, "audio", p, o)
        }
        let r = try await finalize(video, audio, dir, p, c, o)
        FileIO.delete(dir.appendingPathComponent("dash_video")); FileIO.delete(dir.appendingPathComponent("dash_audio"))
        return r
    }

    private func fetchDashRep(_ rep: DashRepresentation?, _ fallbackUrl: String?, _ c: MediaCandidate, _ dir: URL, _ name: String, _ p: MonotonicProgress,
                              _ o: DownloadOptions) async throws -> URL? {
        if let segs = rep?.segments {
            if segs.isEmpty { throw DownloadError(.Unsupported, "DASH segment listesi boş.") }
            return try await downloadAndMerge(segs, c, dir, "dash_\(name)", p).0
        }
        guard let url = rep?.url ?? fallbackUrl else { return nil }
        return try await range.download(url, c.headers, dir.appendingPathComponent("dash_\(name).mp4"), { p.onProgress($0) }, resume: o.resumable)
    }

    private func finalize(_ video: URL, _ audio: URL?, _ dir: URL, _ p: MonotonicProgress, _ c: MediaCandidate, _ o: DownloadOptions,
                          expectedSec: Double? = nil) async throws -> PipelineResult {
        p.phase(0.9, 1)
        p.emit(DownloadProgress(.Merging, 0, 0, nil, c.audioOnly ? "Ses ayıklanıyor (kayıpsız)" : (o.trim != nil ? "Kırpılıyor (kayıpsız)" : "MP4 olarak birleştiriliyor (kayıpsız)")))
        let ext = c.audioOnly ? "m4a" : "mp4"
        let out = dir.appendingPathComponent("output.\(ext)")
        let exp = (o.trim == nil && (expectedSec ?? 0) > 5) ? expectedSec : nil
        let report: RemuxReport
        do {
            let t0 = nowMs()
            let lastEmit = AtomicInt64(0)
            report = try await remuxer.remux(video, audio, out, audioOnly: c.audioOnly, trim: o.trim, expectedSec: exp) { f, how in
                let now = nowMs()
                if now - lastEmit.value >= 400 {
                    lastEmit.set(now)
                    let pct = Int((f * 100).clamped(0, 100))
                    p.emit(DownloadProgress(.Merging, f.clamped(0, 1), 0, nil, "\(how) · %\(pct)"))
                }
            }
            JobStats.current?.remuxMs.set(nowMs() - t0); JobStats.current?.remuxMethod.set(report.method)
        } catch let e as DownloadError { FileIO.delete(out); throw e
        } catch is CancellationError { FileIO.delete(out); throw CancellationError()
        } catch { FileIO.delete(out); throw DownloadError(.Remux, "Dosya birleştirilemedi: \(error)", underlying: error) }
        var warnings: [String] = []
        if let exp, report.durationUs >= 0, Double(report.durationUs) < exp * 0.9 * 1_000_000 {
            FileIO.delete(out)
            throw DownloadError(.Remux, "MP4'e eksik dönüştü (\(Format.duration(Double(report.durationUs) / 1e6)) / \(Format.duration(exp)))")
        }
        if c.audioOnly && !report.hasAudio { FileIO.delete(out); throw DownloadError(.Unsupported, "Bu akışta ses izi bulunamadı.") }
        if !c.audioOnly && !report.hasVideo && audio == nil { FileIO.delete(out); throw DownloadError(.Remux, "Birleştirilen dosyada video izi bulunamadı.") }
        if !c.audioOnly && !report.hasAudio { warnings.append("Bu akışta ses izi bulunamadı; video sessiz kaydedildi.") }
        if o.trim != nil { warnings.append("Kırpma anahtar kareden başlar; başlangıç birkaç saniye erken olabilir.") }
        FileIO.delete(video); if let audio { FileIO.delete(audio) }
        p.emit(DownloadProgress(.Merging, 1, 0, nil, "Birleştirildi"))
        return PipelineResult(file: out, mimeType: c.audioOnly ? "audio/mp4" : "video/mp4", ext: ext, hasAudio: report.hasAudio, warnings: warnings)
    }
}

/// HLS'te kırpma aralığıyla kesişen segmentleri seçer; yerel (ilk seçilen segmente göre) aralığı döndürür.
public enum HlsTrim {
    public static func select(_ segments: [HlsSegment], _ trim: TimeRange?) throws -> ([HlsSegment], TimeRange?) {
        guard let trim else { return (segments, nil) }
        if !segments.contains(where: { $0.durationSeconds > 0 }) { return (segments, trim) }
        let firstIndex = segments.first!.index
        let initSegs = segments.filter { $0.durationSeconds == 0 && $0.index == firstIndex }
        let media = segments.filter { s in !initSegs.contains(s) }
        var t = 0.0
        var picked: [HlsSegment] = []
        var firstStart: Double? = nil
        for s in media {
            let sStart = t, sEnd = t + s.durationSeconds
            t = sEnd
            if sEnd <= trim.startSeconds { continue }
            if let e = trim.endSeconds, sStart >= e { break }
            if firstStart == nil { firstStart = sStart }
            picked.append(s)
        }
        if picked.isEmpty { throw DownloadError(.InvalidInput, "Kırpma aralığı videonun süresi dışında.") }
        let off = firstStart ?? 0
        let local = TimeRange(max(0, trim.startSeconds - off), trim.endSeconds.map { $0 - off })
        return (initSegs + picked, local)
    }
}

/// Aşamaları tek bir 0..1 ilerlemeye eşler ve geri gitmesini engeller (bayt sayacı da geri gitmez).
public final class MonotonicProgress: @unchecked Sendable {
    private let target: ProgressListener
    private let lock = NSLock()
    private var outerStart = 0.0, outerEnd = 1.0, start = 0.0, end = 1.0, mx = 0.0
    private var bytesBase: Int64 = 0, phaseBytes: Int64 = 0, maxBytes: Int64 = 0

    public init(_ target: @escaping ProgressListener) { self.target = target }

    public func scale(_ from: Double, _ to: Double) { lock.lock(); outerStart = from; outerEnd = to; start = 0; end = 1; lock.unlock() }
    public func phase(_ from: Double, _ to: Double) {
        lock.lock()
        if from != start || to != end { bytesBase += phaseBytes; phaseBytes = 0 }
        start = from; end = to
        lock.unlock()
    }
    public func emit(_ p: DownloadProgress) { onProgress(p) }

    public func onProgress(_ progress: DownloadProgress) {
        lock.lock()
        if progress.downloadedBytes > 0 { phaseBytes = max(phaseBytes, progress.downloadedBytes) }
        let bytes = max(maxBytes, bytesBase + phaseBytes); maxBytes = bytes
        let total = bytesBase == 0 ? progress.totalBytes : nil
        var out = progress
        out.downloadedBytes = bytes; out.totalBytes = total
        if let f = progress.fraction {
            let inner = start + (end - start) * f.clamped(0, 1)
            let mapped = max(outerStart + (outerEnd - outerStart) * inner, mx)
            mx = mapped
            out.fraction = mapped
        } else {
            out.fraction = mx > 0 ? mx : nil
        }
        lock.unlock()
        target(out)
    }
}
