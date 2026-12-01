import Foundation
import AVFoundation
import UIKit
import VideoFetcherCore

/// Dosyanın içindeki altyazı izleri (tx3g/mov_text, WebVTT): AVAssetReader ile örnekler okunur.
final class IOSEmbeddedSubtitles: EmbeddedSubtitleReader {
    func readTracks(_ file: URL) async -> [(String, [Subtitles.Cue])] {
        let asset = AVURLAsset(url: file)
        var out: [(String, [Subtitles.Cue])] = []
        var tracks: [AVAssetTrack] = []
        for type in [AVMediaType.subtitle, .text, .closedCaption] { tracks += (try? await asset.loadTracks(withMediaType: type)) ?? [] }
        for t in tracks {
            guard let reader = try? AVAssetReader(asset: asset) else { continue }
            let o = AVAssetReaderTrackOutput(track: t, outputSettings: nil)
            guard reader.canAdd(o) else { continue }
            reader.add(o)
            guard reader.startReading() else { continue }
            var cues: [Subtitles.Cue] = []
            while let sb = o.copyNextSampleBuffer() {
                let pts = CMSampleBufferGetPresentationTimeStamp(sb), dur = CMSampleBufferGetDuration(sb)
                guard let bb = CMSampleBufferGetDataBuffer(sb) else { continue }
                var len = 0; var ptr: UnsafeMutablePointer<Int8>? = nil
                guard CMBlockBufferGetDataPointer(bb, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &len, dataPointerOut: &ptr) == noErr, let ptr, len >= 2 else { continue }
                let bytes = UnsafeRawBufferPointer(start: ptr, count: len)
                let n = Int(bytes[0]) << 8 | Int(bytes[1])
                guard n > 0, n + 2 <= len else { continue }
                let text = String(decoding: bytes[2..<(2 + n)], as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
                if text.isEmpty { continue }
                let s = Int64(pts.seconds * 1000), e = Int64((pts + dur).seconds * 1000)
                if e > s { cues.append(Subtitles.Cue(s, e, text)) }
            }
            if cues.isEmpty { continue }
            let tag: String? = (try? await t.load(.extendedLanguageTag)) ?? nil
            let code: String? = (try? await t.load(.languageCode)) ?? nil
            out.append((tag ?? code ?? "und", cues))
        }
        return out
    }
}

/// Ses çözme yardımcıları (16 bit PCM): altyazı eşitleme ve giriş parmak izi için.
enum AudioDecode {
    /// `[fromMs, toMs)` aralığını mono 16 kHz (eşitleme) ya da 11 kHz (parmak izi) PCM olarak verir.
    static func pcm(_ file: URL, fromMs: Int64, toMs: Int64, sampleRate: Double, _ sink: ([Int16], Int64) -> Void) async throws {
        let asset = AVURLAsset(url: file)
        guard let at = try await asset.loadTracks(withMediaType: .audio).first else { throw DownloadError(.Unsupported, "Ses izi yok") }
        let reader = try AVAssetReader(asset: asset)
        reader.timeRange = CMTimeRange(start: CMTime(value: fromMs, timescale: 1000), end: CMTime(value: toMs, timescale: 1000))
        let o = AVAssetReaderTrackOutput(track: at, outputSettings: [
            AVFormatIDKey: kAudioFormatLinearPCM, AVLinearPCMBitDepthKey: 16, AVLinearPCMIsFloatKey: false,
            AVLinearPCMIsBigEndianKey: false, AVLinearPCMIsNonInterleaved: false, AVNumberOfChannelsKey: 1, AVSampleRateKey: sampleRate,
        ])
        reader.add(o)
        guard reader.startReading() else { throw DownloadError(.Unsupported, reader.error?.localizedDescription ?? "Ses okunamadı") }
        while let sb = o.copyNextSampleBuffer() {
            try Task.checkCancellation()
            let pts = CMSampleBufferGetPresentationTimeStamp(sb)
            guard let bb = CMSampleBufferGetDataBuffer(sb) else { continue }
            let len = CMBlockBufferGetDataLength(bb)
            var arr = [Int16](repeating: 0, count: len / 2)
            arr.withUnsafeMutableBytes { _ = CMBlockBufferCopyDataBytes(bb, atOffset: 0, dataLength: len, destination: $0.baseAddress!) }
            sink(arr, Int64(pts.seconds * 1_000_000))
        }
    }

    static func durationMs(_ file: URL) async -> Int64 {
        guard let d = try? await AVURLAsset(url: file).load(.duration), d.isNumeric else { return 0 }
        return Int64(d.seconds * 1000)
    }
}

/// Konuşma işareti (otomatik altyazı eşitleme): videonun %20, %50, %80'inden `spanMs` uzunluğunda bölümler.
final class IOSSpeechProbe: SpeechProbe {
    func durationMs(_ file: URL) async -> Int64 { await AudioDecode.durationMs(file) }

    func windows(_ file: URL, spanMs: Int64) async throws -> [SubtitleSync.Window] {
        let total = await durationMs(file)
        if total <= 0 { return [] }
        var out: [SubtitleSync.Window] = []
        for p in [0.2, 0.5, 0.8] {
            let c = Int64(Double(total) * p)
            let from = max(0, c - spanMs / 2), to = min(total, from + spanMs)
            let meter = SubtitleSync.SpeechMeter(sampleRate: 16_000, channels: 1)
            try await AudioDecode.pcm(file, fromMs: from, toMs: to, sampleRate: 16_000) { pcm, pts in meter.feed(pcm, pcm.count, pts) }
            if let w = meter.window(from, to) { out.append(w) }
        }
        return out
    }
}

/// Giriş/jenerik için ses parmak izi.
enum IOSFingerprinter {
    static func print(_ file: URL, fromMs: Int64, toMs: Int64) async throws -> AudioFingerprint.Print {
        let fp = AudioFingerprint(inRate: AudioFingerprint.RATE, channels: 1)
        try await AudioDecode.pcm(file, fromMs: fromMs, toMs: toMs, sampleRate: Double(AudioFingerprint.RATE)) { pcm, pts in fp.feed(pcm, pcm.count, pts) }
        return fp.result()
    }
}

/// Küçük resim ve süre (Dosyalarım listesi).
enum Thumbnails {
    private static let cache = NSCache<NSURL, UIImage>()
    static func image(_ file: URL, at seconds: Double = 3) async -> UIImage? {
        if let c = cache.object(forKey: file as NSURL) { return c }
        let g = AVAssetImageGenerator(asset: AVURLAsset(url: file))
        g.appliesPreferredTrackTransform = true
        g.maximumSize = CGSize(width: 320, height: 320)
        guard let cg = try? await g.image(at: CMTime(seconds: seconds, preferredTimescale: 600)).image else { return nil }
        let img = UIImage(cgImage: cg)
        cache.setObject(img, forKey: file as NSURL)
        return img
    }
}
