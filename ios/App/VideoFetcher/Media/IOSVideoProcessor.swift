import Foundation
import AVFoundation
import CoreImage
import QuartzCore
import UIKit
import VideoFetcherCore

/// Yeniden kodlama gerektiren işlemler (Android'deki Media3 Transformer karşılığı):
/// - HDR → SDR: BT.709 SDR çıkışa ton eşleme (AVVideoComposition renk özellikleri)
/// - Sinema: kontrast/doygunluk + keskinlik (CIFilter)
/// - Küçült: H.265 (donanım), hedef bit hızı `ShrinkPlan` ile; asla büyütmez
/// - Altyazı yakma: Core Animation katmanlarıyla görüntüye yazar
final class IOSVideoProcessor: VideoProcessor {
    func process(_ input: URL, _ output: URL, _ effect: VideoEffect, progress: @escaping (Double) -> Void, burnIn: [Subtitles.Cue]?) async throws {
        let asset = AVURLAsset(url: input)
        guard let vt = try await asset.loadTracks(withMediaType: .video).first else { throw DownloadError(.Unsupported, "Videoda görüntü izi yok.") }
        let size = try await vt.load(.naturalSize)
        let transform = try await vt.load(.preferredTransform)
        let fps = try await vt.load(.nominalFrameRate)
        let duration = try await asset.load(.duration)
        let rect = CGRect(origin: .zero, size: size).applying(transform)
        let renderSize = CGSize(width: abs(rect.width), height: abs(rect.height))

        var composition: AVMutableVideoComposition? = nil
        if effect == .Cinema {
            composition = try await AVMutableVideoComposition.videoComposition(with: asset) { req in
                var img = req.sourceImage.clampedToExtent()
                img = img.applyingFilter("CIColorControls", parameters: [kCIInputContrastKey: 1.08, kCIInputSaturationKey: 1.15])
                img = img.applyingFilter("CIUnsharpMask", parameters: [kCIInputRadiusKey: 2.0, kCIInputIntensityKey: 0.6])
                req.finish(with: img.cropped(to: req.sourceImage.extent), context: nil)
            }
        } else {
            let c = try await AVMutableVideoComposition.videoComposition(withPropertiesOf: asset)
            composition = c
        }
        if effect == .HdrToSdr {
            composition?.colorPrimaries = AVVideoColorPrimaries_ITU_R_709_2
            composition?.colorTransferFunction = AVVideoTransferFunction_ITU_R_709_2
            composition?.colorYCbCrMatrix = AVVideoYCbCrMatrix_ITU_R_709_2
        }
        if let cues = burnIn, !cues.isEmpty, let comp = composition, effect != .Cinema {
            comp.renderSize = renderSize
            comp.animationTool = Self.subtitleTool(cues, renderSize, duration)
        }

        if effect == .Shrink {
            let srcSize = FileIO.size(input)
            let hevc = AVAssetExportSession.allExportPresets().contains(AVAssetExportPresetHEVCHighestQuality)
            switch ShrinkPlan.decide(sizeBytes: srcSize, durationMs: Int64(duration.seconds * 1000), height: Int(min(renderSize.width, renderSize.height)), hevc: hevc) {
            case .skip(let why): throw DownloadError(.Unsupported, why)
            case .go(let plan):
                try await Self.writeWithBitrate(asset, output, plan.videoBps, hevc: hevc, composition: composition, renderSize: renderSize, fps: fps, duration: duration, progress: progress)
                if FileIO.size(output) >= srcSize { FileIO.delete(output); throw DownloadError(.Unsupported, "Küçültme yer kazandırmadı; orijinal korunuyor.") }
            }
            return
        }

        let preset = effect == .HdrToSdr ? AVAssetExportPresetHighestQuality : AVAssetExportPresetHighestQuality
        guard let ex = AVAssetExportSession(asset: asset, presetName: preset) else { throw DownloadError(.Remux, "Dışa aktarma açılamadı.") }
        FileIO.delete(output)
        ex.outputURL = output; ex.outputFileType = .mp4; ex.videoComposition = composition
        let ticker = Task { while !Task.isCancelled { progress(Double(ex.progress)); try? await Task.sleep(nanoseconds: 300_000_000) } }
        defer { ticker.cancel() }
        await withTaskCancellationHandler { await ex.export() } onCancel: { ex.cancelExport() }
        try Task.checkCancellation()
        if ex.status != .completed { throw DownloadError(.Remux, "Görüntü işlenemedi: \(ex.error?.localizedDescription ?? "?")") }
        progress(1)
    }

    /// Altyazı satırları zamanlı CATextLayer'lar olarak (görünürlük anahtar kareleriyle).
    static func subtitleTool(_ cues: [Subtitles.Cue], _ size: CGSize, _ duration: CMTime) -> AVVideoCompositionCoreAnimationTool {
        let parent = CALayer(); parent.frame = CGRect(origin: .zero, size: size)
        let video = CALayer(); video.frame = parent.frame
        parent.addSublayer(video)
        let fontSize = max(18, size.height / 18)
        for c in cues {
            let t = CATextLayer()
            t.string = NSAttributedString(string: c.text, attributes: [
                .font: UIFont.boldSystemFont(ofSize: fontSize), .foregroundColor: UIColor.white,
                .strokeColor: UIColor.black, .strokeWidth: -3,
            ])
            t.alignmentMode = .center; t.isWrapped = true; t.contentsScale = 2
            t.frame = CGRect(x: size.width * 0.05, y: size.height * 0.04, width: size.width * 0.9, height: fontSize * 3.2)
            t.opacity = 0
            let a = CAKeyframeAnimation(keyPath: "opacity")
            a.values = [0, 1, 1, 0]
            let total = max(0.001, duration.seconds)
            let s = Double(c.startMs) / 1000 / total, e = Double(c.endMs) / 1000 / total
            a.keyTimes = [0, NSNumber(value: s), NSNumber(value: e), 1].map { NSNumber(value: min(1, max(0, $0.doubleValue))) }
            a.calculationMode = .discrete
            a.duration = total
            a.beginTime = AVCoreAnimationBeginTimeAtZero
            a.isRemovedOnCompletion = false; a.fillMode = .both
            t.add(a, forKey: "show")
            parent.addSublayer(t)
        }
        return AVVideoCompositionCoreAnimationTool(postProcessingAsVideoLayer: video, in: parent)
    }

    /// AVAssetReader → AVAssetWriter ile hedef bit hızında yeniden kodlama (H.265, yoksa H.264). Ses kopyalanmaz, AAC'ye yeniden kodlanır.
    static func writeWithBitrate(_ asset: AVAsset, _ output: URL, _ bps: Int64, hevc: Bool, composition: AVVideoComposition?, renderSize: CGSize,
                                 fps: Float, duration: CMTime, progress: @escaping (Double) -> Void) async throws {
        FileIO.delete(output)
        let reader = try AVAssetReader(asset: asset)
        let writer = try AVAssetWriter(outputURL: output, fileType: .mp4)
        let vTracks = try await asset.loadTracks(withMediaType: .video)
        let aTracks = try await asset.loadTracks(withMediaType: .audio)
        let vOut = AVAssetReaderVideoCompositionOutput(videoTracks: vTracks, videoSettings: [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange])
        vOut.videoComposition = composition
        reader.add(vOut)
        let vIn = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: hevc ? AVVideoCodecType.hevc : AVVideoCodecType.h264,
            AVVideoWidthKey: Int(renderSize.width), AVVideoHeightKey: Int(renderSize.height),
            AVVideoCompressionPropertiesKey: [AVVideoAverageBitRateKey: bps, AVVideoExpectedSourceFrameRateKey: max(1, Int(fps.rounded()))],
        ])
        vIn.expectsMediaDataInRealTime = false
        writer.add(vIn)
        var aOut: AVAssetReaderTrackOutput? = nil, aIn: AVAssetWriterInput? = nil
        if let at = aTracks.first {
            let o = AVAssetReaderTrackOutput(track: at, outputSettings: [AVFormatIDKey: kAudioFormatLinearPCM])
            reader.add(o); aOut = o
            let i = AVAssetWriterInput(mediaType: .audio, outputSettings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVNumberOfChannelsKey: 2, AVSampleRateKey: 48_000, AVEncoderBitRateKey: 128_000])
            i.expectsMediaDataInRealTime = false
            writer.add(i); aIn = i
        }
        guard reader.startReading(), writer.startWriting() else { throw DownloadError(.Remux, "Kodlayıcı başlatılamadı: \(writer.error?.localizedDescription ?? reader.error?.localizedDescription ?? "?")") }
        writer.startSession(atSourceTime: .zero)
        let total = max(0.001, duration.seconds)
        func pump(_ input: AVAssetWriterInput, _ out: AVAssetReaderOutput, _ isVideo: Bool) async {
            await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
                let q = DispatchQueue(label: isVideo ? "vf.shrink.v" : "vf.shrink.a")
                input.requestMediaDataWhenReady(on: q) {
                    while input.isReadyForMoreMediaData {
                        if Task.isCancelled { reader.cancelReading(); input.markAsFinished(); c.resume(); return }
                        guard let sb = out.copyNextSampleBuffer() else { input.markAsFinished(); c.resume(); return }
                        if isVideo { progress(min(0.99, CMSampleBufferGetPresentationTimeStamp(sb).seconds / total)) }
                        if !input.append(sb) { reader.cancelReading(); input.markAsFinished(); c.resume(); return }
                    }
                }
            }
        }
        await withTaskGroup(of: Void.self) { g in
            g.addTask { await pump(vIn, vOut, true) }
            if let aIn, let aOut { g.addTask { await pump(aIn, aOut, false) } }
        }
        try Task.checkCancellation()
        await writer.finishWriting()
        if writer.status != .completed || reader.status == .failed {
            FileIO.delete(output)
            throw DownloadError(.Remux, "Küçültme başarısız: \(writer.error?.localizedDescription ?? reader.error?.localizedDescription ?? "?")")
        }
        progress(1)
    }
}
