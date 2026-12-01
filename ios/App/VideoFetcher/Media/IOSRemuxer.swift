import Foundation
import AVFoundation
import VideoFetcherCore

/// iOS'ta kayıpsız birleştirme (Android'deki MediaMuxer/FallbackRemuxer karşılığı):
/// 1. MPEG-TS (HLS'in çoğu): saf Swift `TsToMp4` (yeniden kodlama yok, .vfcat dizinini doğrudan okur).
/// 2. MP4 / fMP4 / DASH / ayrı ses: AVMutableComposition + AVAssetExportSession "passthrough" (kayıpsız).
/// 3. Kırpma: aynı birleştirme, zaman aralığıyla (anahtar kareden başlar).
final class IOSRemuxer: Remuxer {
    var supportsSegmentIndex: Bool { true }

    func remux(_ video: URL, _ audio: URL?, _ output: URL, audioOnly: Bool, trim: TimeRange?, expectedSec: Double?,
               progress: @escaping (Double, String) -> Void) async throws -> RemuxReport {
        if trim == nil && TsToMp4.canRemux(video, audio) {
            do {
                let r = try TsToMp4.remux(video, audio, output, audioOnly: audioOnly) { progress($0, "Hızlı TS→MP4") }
                return RemuxReport(hasVideo: r.hasVideo, hasAudio: r.hasAudio, durationUs: r.durationUs, method: "Hızlı TS→MP4")
            } catch is TsToMp4.Unsupported {
                // HEVC/AC-3 gibi: aşağıdaki yola düşülür (TS'yi AVFoundation okuyamazsa çağıran .ts olarak kaydeder).
            }
        }
        let tmp = output.deletingLastPathComponent()
        let v = try materializeIfIndex(video, tmp, "v")
        let a = try audio.map { try materializeIfIndex($0, tmp, "a") }
        defer { if v != video { FileIO.delete(v) }; if let a, a != audio { FileIO.delete(a) } }
        if v.pathExtension == "ts" && trim == nil {
            // TsToMp4 desteklemedi; ffmpeg yok. Çağıran ham .ts kaydedecek.
            throw DownloadError(.Unsupported, "Bu TS akışının kodeği dönüştürülemiyor (HEVC/AC-3).")
        }
        return try await compose(v, a, output, audioOnly: audioOnly, trim: trim, progress: progress)
    }

    private func materializeIfIndex(_ f: URL, _ dir: URL, _ tag: String) throws -> URL {
        guard SegmentIndex.isIndex(f) else { return withMediaExtension(f, dir, tag) }
        let out = dir.appendingPathComponent("\(tag)_mat.\(SegmentIndex.containerExt(f) == "bin" ? "mp4" : SegmentIndex.containerExt(f))")
        try SegmentMerger.materialize(f, out)
        return out
    }

    /// AVFoundation dosya türünü uzantıdan anlar: ".bin" gibi adlar bağlanır.
    private func withMediaExtension(_ f: URL, _ dir: URL, _ tag: String) -> URL {
        let ext = f.pathExtension.lowercased()
        if ["mp4", "m4a", "m4v", "mov", "ts", "aac", "webm"].contains(ext) { return f }
        let kind = MediaClassifier.sniff(FileIO.readHead(f, 16))
        let link = dir.appendingPathComponent("\(tag)_link.\(kind == .WebM ? "webm" : "mp4")")
        FileIO.delete(link)
        if (try? FileManager.default.linkItem(at: f, to: link)) != nil { return link }
        return (try? FileManager.default.copyItem(at: f, to: link)) != nil ? link : f
    }

    func compose(_ video: URL, _ audio: URL?, _ output: URL, audioOnly: Bool, trim: TimeRange?, progress: @escaping (Double, String) -> Void) async throws -> RemuxReport {
        let vAsset = AVURLAsset(url: video, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let aAsset = audio.map { AVURLAsset(url: $0) }
        let vTracks = try await vAsset.loadTracks(withMediaType: .video)
        var aTracks = try await (aAsset ?? vAsset).loadTracks(withMediaType: .audio)
        if aTracks.isEmpty, aAsset != nil { aTracks = try await vAsset.loadTracks(withMediaType: .audio) }
        let dur = try await vAsset.load(.duration)
        var range = CMTimeRange(start: .zero, duration: dur)
        if let t = trim {
            let s = CMTime(seconds: t.startSeconds, preferredTimescale: 600)
            let e = t.endSeconds.map { CMTime(seconds: $0, preferredTimescale: 600) } ?? dur
            range = CMTimeRange(start: s, end: CMTimeMinimum(e, dur))
        }
        let comp = AVMutableComposition()
        var hasVideo = false, hasAudio = false
        if !audioOnly, let vt = vTracks.first, let ct = comp.addMutableTrack(withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid) {
            try ct.insertTimeRange(range, of: vt, at: .zero)
            ct.preferredTransform = try await vt.load(.preferredTransform)
            hasVideo = true
        }
        if let at = aTracks.first, let ct = comp.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid) {
            let aDur = try await at.load(.timeRange)
            let r = CMTimeRangeGetIntersection(range, otherRange: aDur)
            if r.duration > .zero { try ct.insertTimeRange(r, of: at, at: r.start - range.start); hasAudio = true }
        }
        if !hasVideo && !hasAudio { throw DownloadError(.Remux, "Dosyada okunabilir görüntü ya da ses izi yok.") }
        FileIO.delete(output)
        guard let ex = AVAssetExportSession(asset: comp, presetName: AVAssetExportPresetPassthrough) else {
            throw DownloadError(.Remux, "Dışa aktarma oturumu açılamadı.")
        }
        ex.outputURL = output
        ex.outputFileType = audioOnly ? .m4a : .mp4
        ex.shouldOptimizeForNetworkUse = true
        let ticker = Task { while !Task.isCancelled { progress(Double(ex.progress), "Kayıpsız birleştirme"); try? await Task.sleep(nanoseconds: 300_000_000) } }
        defer { ticker.cancel() }
        await withTaskCancellationHandler { await ex.export() } onCancel: { ex.cancelExport() }
        try Task.checkCancellation()
        if ex.status != .completed { throw DownloadError(.Remux, "Birleştirme başarısız: \(ex.error?.localizedDescription ?? "bilinmeyen hata")") }
        progress(1, "Kayıpsız birleştirme")
        return RemuxReport(hasVideo: hasVideo, hasAudio: hasAudio, durationUs: Int64(range.duration.seconds * 1_000_000), method: "AVFoundation")
    }
}
