import Foundation

/// Android `core/model/Models.kt` portu.
public enum StreamProtocol: String, Codable, CaseIterable, Sendable { case DirectFile, Hls, Dash }

public enum JobState: String, Codable, CaseIterable, Sendable {
    case Queued, Preparing, Downloading, Merging, Saving, Done, Failed, Cancelled, Paused
}

/// Altyazı kaynağı. `format`: "vtt", "srt", "hls" (WebVTT segmentli HLS) ya da "online".
public struct SubtitleTrack: Codable, Hashable, Sendable {
    public var language: String
    public var name: String
    public var url: String
    public var format: String
    public init(language: String, name: String, url: String, format: String) {
        self.language = language; self.name = name; self.url = url; self.format = format
    }
}

public protocol KtCopy {}
public extension KtCopy {
    /// Kotlin `copy(...)` karşılığı: `c.with { $0.title = "x" }`.
    func with(_ f: (inout Self) -> Void) -> Self { var c = self; f(&c); return c }
}

public struct MediaCandidate: Codable, Hashable, Sendable, KtCopy {
    public var id: String
    public var url: String
    public var title: String
    public var `protocol`: StreamProtocol
    public var videoCodec: String = ""
    public var audioCodec: String = ""
    public var resolution: String = ""
    public var bandwidthBps: Int64? = nil
    public var headers: [String: String] = [:]
    public var durationSeconds: Double = 0
    public var relevanceScore: Int = 50
    public var separateAudioUrl: String? = nil
    public var prefetchedManifest: String? = nil
    public var masterUrl: String? = nil
    public var sizeBytes: Int64? = nil
    public var unsupportedReason: String? = nil
    public var audioOnly: Bool = false
    public var subtitles: [SubtitleTrack] = []
    public var dashVideoRepId: String? = nil
    public var dashAudioRepId: String? = nil
    /// Ses dili ("tr", "en", … ya da sitede "altyazılı" denen orijinal ses için "orig"); bilinmiyorsa nil.
    public var audioLanguage: String? = nil
    /// HLS'de seçilebilen ses izleri (aynı grupta birden çok dil varsa).
    public var audioRenditions: [AudioRendition]? = nil

    public init(id: String, url: String, title: String, protocol: StreamProtocol, videoCodec: String = "", audioCodec: String = "",
                resolution: String = "", bandwidthBps: Int64? = nil, headers: [String: String] = [:], durationSeconds: Double = 0,
                relevanceScore: Int = 50, separateAudioUrl: String? = nil, prefetchedManifest: String? = nil, masterUrl: String? = nil,
                sizeBytes: Int64? = nil, unsupportedReason: String? = nil, audioOnly: Bool = false, subtitles: [SubtitleTrack] = [],
                dashVideoRepId: String? = nil, dashAudioRepId: String? = nil) {
        self.id = id; self.url = url; self.title = title; self.protocol = `protocol`; self.videoCodec = videoCodec
        self.audioCodec = audioCodec; self.resolution = resolution; self.bandwidthBps = bandwidthBps; self.headers = headers
        self.durationSeconds = durationSeconds; self.relevanceScore = relevanceScore; self.separateAudioUrl = separateAudioUrl
        self.prefetchedManifest = prefetchedManifest; self.masterUrl = masterUrl; self.sizeBytes = sizeBytes
        self.unsupportedReason = unsupportedReason; self.audioOnly = audioOnly; self.subtitles = subtitles
        self.dashVideoRepId = dashVideoRepId; self.dashAudioRepId = dashAudioRepId
    }
}

public struct AudioRendition: Codable, Hashable, Sendable {
    public var language: String
    public var name: String
    public var url: String?
    public init(language: String, name: String, url: String?) { self.language = language; self.name = name; self.url = url }
}

/// Yakalanan kaynağın ses dili: önce akıştaki dil etiketi, sonra adres ve sayfa başlığındaki "dublaj / altyazılı" sözcükleri.
public enum AudioLanguage {
    static let dubRe = Rx(#"(?i)(t[üu]rk[çc]e[\s_-]*dubl|\btr[\s_-]*dubl|dublaj|dubbed|\bdub\b|tr-?dub)"#)
    static let subRe = Rx(#"(?i)(altyaz[ıi]l[ıi]|t[üu]rk[çc]e[\s_-]*altyaz|\baltyazi\b|orijinal|original[\s_-]*audio|\bsubbed\b|\bsub\b|tr-?sub)"#)

    /// `hls`: akıştaki LANGUAGE değeri; `hints`: kaynak adresi, çerçeve adresi, sayfa adresi ve başlığı (önce gelen önceliklidir).
    public static func guess(hls: String?, hints: [String?]) -> String? {
        if let h = hls.map({ SubtitleLang.normalize($0) }), !h.isBlank, h != "und" { return h }
        for raw in hints {
            guard let t = raw?.removingPercentEncoding ?? raw, !t.isBlank else { continue }
            let dub = dubRe.contains(t), sub = subRe.contains(t)
            if dub && !sub { return "tr" }
            if sub && !dub { return "orig" }
        }
        return nil
    }

    public static func label(_ code: String?) -> String {
        switch code {
        case nil: return "Ses dili ?"
        case "tr": return "Türkçe ses"
        case "orig": return "Orijinal ses"
        case "en": return "İngilizce ses"
        default: return "\(SubtitleLang.langName(code!)) ses"
        }
    }
    /// Tercihe göre sıra (küçük önde): "tr" Türkçe önce, "orig" orijinal/İngilizce önce, "any" fark etmez.
    public static func rank(_ code: String?, _ pref: String) -> Int {
        switch pref {
        case "tr": return code == "tr" ? 0 : (code == nil ? 1 : 2)
        case "orig": return (code == "orig" || code == "en") ? 0 : (code == nil ? 1 : (code == "tr" ? 3 : 2))
        default: return 0
        }
    }

    public static func short(_ code: String?) -> String {
        switch code { case nil: return "?"; case "orig": return "ORİJ"; default: return code!.uppercased() }
    }
}

/// `byteRange`: kapalı aralık (ilk...son bayt).
public struct HlsSegment: Codable, Hashable, Sendable {
    public var index: Int
    public var url: String
    public var durationSeconds: Double
    public var byteRange: ClosedRange<Int64>?
    public init(index: Int, url: String, durationSeconds: Double, byteRange: ClosedRange<Int64>? = nil) {
        self.index = index; self.url = url; self.durationSeconds = durationSeconds; self.byteRange = byteRange
    }
}

public struct HlsSubtitleTrack: Hashable, Sendable {
    public var language: String; public var name: String; public var url: String
}

public struct HlsPlaylist: Sendable {
    public var isMaster: Bool
    public var isEncrypted: Bool
    public var keyMethod: String?
    public var variants: [MediaCandidate]
    public var segments: [HlsSegment]
    public var subtitles: [HlsSubtitleTrack] = []
    public var isLive: Bool = false
    public var totalDurationSeconds: Double { segments.reduce(0) { $0 + $1.durationSeconds } }
}

public struct DashRepresentation: Sendable {
    public var url: String
    public var codecs: String
    public var resolution: String
    public var bandwidthBps: Int64?
    public var isSingleFile: Bool
    public var id: String = ""
    public var segments: [HlsSegment]? = nil
    public var durationSeconds: Double = 0
}

public struct DashManifest: Sendable {
    public var isDrmProtected: Bool
    public var drmScheme: String?
    public var videoTracks: [DashRepresentation]
    public var audioTracks: [DashRepresentation]
    public var periodCount: Int = 1
    public var isLive: Bool = false
    public var subtitles: [SubtitleTrack] = []
}

public struct DownloadProgress: Sendable, KtCopy {
    public var state: JobState
    public var fraction: Double?
    public var downloadedBytes: Int64 = 0
    public var totalBytes: Int64? = nil
    public var message: String = ""
    public init(_ state: JobState, _ fraction: Double?, _ downloadedBytes: Int64 = 0, _ totalBytes: Int64? = nil, _ message: String = "") {
        self.state = state; self.fraction = fraction; self.downloadedBytes = downloadedBytes; self.totalBytes = totalBytes; self.message = message
    }
}

public typealias ProgressListener = (DownloadProgress) -> Void

public enum ErrorKind: String, Codable, Sendable { case InvalidInput, Network, Http, NotFound, Unsupported, Drm, Storage, Remux, Cancelled, Timeout }

/// Kullanıcıya gösterilebilir Türkçe mesaj taşır; adreslerin sorgu kısmı mesaja girmez.
public struct DownloadError: Error, LocalizedError, CustomStringConvertible, Sendable {
    public let kind: ErrorKind
    public let message: String
    public let httpCode: Int?
    public let underlying: String?
    public init(_ kind: ErrorKind, _ message: String, httpCode: Int? = nil, underlying: Error? = nil) {
        self.kind = kind; self.message = message; self.httpCode = httpCode
        self.underlying = underlying.map { String(describing: $0) }
    }
    public var errorDescription: String? { message }
    public var description: String { message }
}

/// Kırpma aralığı (saniye). `endSeconds` nil ise sona kadar.
public struct TimeRange: Codable, Hashable, Sendable {
    public let startSeconds: Double
    public let endSeconds: Double?
    public init?(_ start: Double, _ end: Double?) {
        guard start >= 0, end == nil || end! > start else { return nil }
        startSeconds = start; endSeconds = end
    }
}

public enum VideoEffect: String, Codable, CaseIterable, Sendable { case None, HdrToSdr, Cinema, Shrink }

public struct DownloadOptions: Codable, Hashable, Sendable, KtCopy {
    public var trim: TimeRange? = nil
    public var effect: VideoEffect = .None
    public var subtitle: SubtitleTrack? = nil
    public var resumable: Bool = true
    public var burnSubtitles: Bool = false
    public var onlineSubtitleLang: String? = nil
    public var subtitleLang: String? = nil
    public var embedSubtitles: Bool = true
    public var autoSyncSubtitles: Bool = true
    public init(trim: TimeRange? = nil, effect: VideoEffect = .None, subtitle: SubtitleTrack? = nil, resumable: Bool = true,
                burnSubtitles: Bool = false, onlineSubtitleLang: String? = nil, subtitleLang: String? = nil,
                embedSubtitles: Bool = true, autoSyncSubtitles: Bool = true) {
        self.trim = trim; self.effect = effect; self.subtitle = subtitle; self.resumable = resumable; self.burnSubtitles = burnSubtitles
        self.onlineSubtitleLang = onlineSubtitleLang; self.subtitleLang = subtitleLang; self.embedSubtitles = embedSubtitles
        self.autoSyncSubtitles = autoSyncSubtitles
    }
}
