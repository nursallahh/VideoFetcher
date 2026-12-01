import Foundation

/// `DashManifestParser.cs` / Android `DashParser.kt` portu: BaseURL zinciri, SegmentTemplate ($Number$, $Number%05d$,
/// $Time$, $RepresentationID$, $Bandwidth$; süre tabanlı ya da SegmentTimeline), SegmentList, metin izleri, DRM tespiti.
/// Sınırlar: canlı (dynamic) MPD ve çok periyotlu içerikte yalnızca ilk periyot.
public enum DashParser {
    static let MAX_SEGMENTS = 50_000

    struct Fail: Error { let msg: String }

    public static func parse(_ mpdXml: String, baseUrl: String) throws -> DashManifest {
        guard !mpdXml.isBlank else { throw DownloadError(.Unsupported, "Boş MPD") }
        let root = try XmlElement.parse(mpdXml)
        let protections = root.descendants("ContentProtection")
        let isDrm = !protections.isEmpty
        let drmScheme = protections.first?.attr("schemeIdUri").nilIfBlank
        let isLive = root.attr("type").eqIC("dynamic")
        let mpdDuration = parseIsoDuration(root.attr("mediaPresentationDuration"))
        let mpdBase = root.childText("BaseURL").map { Urls.resolve(baseUrl, $0) } ?? baseUrl
        var videos: [DashRepresentation] = []
        var audios: [DashRepresentation] = []
        var texts: [SubtitleTrack] = []
        let periods = root.kids("Period")

        if let period = periods.first {
            let periodDuration = parseIsoDuration(period.attr("duration")) ?? mpdDuration ?? 0
            let periodBase = period.childText("BaseURL").map { Urls.resolve(mpdBase, $0) } ?? mpdBase
            for adapt in period.kids("AdaptationSet") {
                let mime = adapt.attr("mimeType")
                let ct = adapt.attr("contentType")
                let adaptBase = adapt.childText("BaseURL").map { Urls.resolve(periodBase, $0) } ?? periodBase
                let adaptTemplate = adapt.kid("SegmentTemplate")
                let adaptList = adapt.kid("SegmentList")
                let codecsA = adapt.attr("codecs")
                if ct == "text" || mime.hasPrefix("text/") || mime.contains("ttml") || codecsA == "wvtt" || codecsA == "stpp" {
                    for rep in adapt.kids("Representation") {
                        guard let base = rep.childText("BaseURL") ?? adapt.childText("BaseURL") else { continue }
                        let url = Urls.resolve(adaptBase, base)
                        let p = Urls.pathOnly(url).lowercased()
                        let fmt: String? = (p.hasSuffix(".vtt") || mime.contains("vtt")) ? "vtt" : (p.hasSuffix(".srt") ? "srt" : nil)
                        guard let fmt else { continue }
                        let lang = adapt.attr("lang").ifBlank(rep.attr("lang")).ifBlank("und")
                        let label = adapt.childText("Label") ?? adapt.attr("label").ifBlank(lang)
                        texts.append(SubtitleTrack(language: lang, name: label, url: url, format: fmt))
                    }
                    continue
                }
                for rep in adapt.kids("Representation") {
                    let repMime = rep.attr("mimeType").ifBlank(mime)
                    let isVideo = repMime.startsWithIC("video/") || ct == "video"
                    let isAudio = repMime.startsWithIC("audio/") || ct == "audio"
                    let codecs = rep.attr("codecs").ifBlank(codecsA).ifBlank(isVideo ? "avc1" : "mp4a")
                    let w = rep.attr("width").ifBlank(adapt.attr("width"))
                    let h = rep.attr("height").ifBlank(adapt.attr("height"))
                    let res = (!w.isBlank && !h.isBlank) ? "\(w)x\(h)" : "Auto"
                    let id = rep.attr("id")
                    let bandwidth = Int64(rep.attr("bandwidth"))
                    let repBaseText = rep.childText("BaseURL")
                    let repBase = repBaseText.map { Urls.resolve(adaptBase, $0) } ?? adaptBase
                    let repTemplate = rep.kid("SegmentTemplate")
                    let repList = rep.kid("SegmentList")
                    var segments: [HlsSegment]? = nil
                    if repTemplate != nil || adaptTemplate != nil {
                        segments = try? expandTemplate(repTemplate, adaptTemplate, repBase, id, bandwidth, periodDuration)
                    } else if let l = repList ?? adaptList {
                        segments = try? expandList(l, repBase)
                    }
                    let segmented = repTemplate != nil || adaptTemplate != nil || repList != nil || adaptList != nil
                    let single = !segmented && (repBaseText != nil || adapt.childText("BaseURL") != nil)
                    let segSum = segments?.reduce(0.0) { $0 + $1.durationSeconds } ?? 0
                    let dur = segSum > 0 ? segSum : periodDuration
                    let r = DashRepresentation(url: repBase, codecs: codecs, resolution: res, bandwidthBps: bandwidth, isSingleFile: single,
                                               id: id, segments: segmented ? segments : nil, durationSeconds: dur)
                    if isVideo { videos.append(r) } else if isAudio { audios.append(r) }
                }
            }
        }
        func byBw(_ l: [DashRepresentation]) -> [DashRepresentation] {
            l.enumerated().sorted { a, b in
                let x = a.element.bandwidthBps ?? 0, y = b.element.bandwidthBps ?? 0
                return x != y ? x > y : a.offset < b.offset
            }.map { $0.element }
        }
        return DashManifest(isDrmProtected: isDrm, drmScheme: drmScheme, videoTracks: byBw(videos), audioTracks: byBw(audios),
                            periodCount: periods.count, isLive: isLive, subtitles: texts.distinctBy { $0.url })
    }

    private static func attr(_ name: String, _ rep: XmlElement?, _ adapt: XmlElement?) -> String? {
        rep?.attr(name).nilIfBlank ?? adapt?.attr(name).nilIfBlank
    }

    private static func expandTemplate(_ rep: XmlElement?, _ adapt: XmlElement?, _ base: String, _ repId: String, _ bandwidth: Int64?,
                                       _ periodDuration: Double) throws -> [HlsSegment] {
        guard let media = attr("media", rep, adapt) else { throw Fail(msg: "SegmentTemplate@media yok") }
        let initT = attr("initialization", rep, adapt)
        let startNumber = attr("startNumber", rep, adapt).flatMap { Int64($0) } ?? 1
        let timescale = attr("timescale", rep, adapt).flatMap { Int64($0) }.flatMap { $0 > 0 ? $0 : nil } ?? 1
        let pto = attr("presentationTimeOffset", rep, adapt).flatMap { Int64($0) } ?? 0
        var out: [HlsSegment] = []
        var idx = 0
        if let initT {
            out.append(HlsSegment(index: idx, url: Urls.resolve(base, fill(initT, repId, bandwidth, nil, nil)), durationSeconds: 0)); idx += 1
        }
        let timeline = [rep, adapt].compactMap { $0 }.lazy.compactMap { $0.kid("SegmentTimeline") }.first
        if let timeline {
            var number = startNumber
            var t: Int64 = 0
            let periodEnd: Int64 = periodDuration > 0 ? pto + Int64(periodDuration * Double(timescale)) : Int64.max
            let ss = timeline.kids("S")
            for (si, s) in ss.enumerated() {
                if let tt = Int64(s.attr("t")) { t = tt }
                guard let d = Int64(s.attr("d")), d > 0 else { throw Fail(msg: "S@d yok") }
                var r = Int64(s.attr("r")) ?? 0
                if r < 0 {
                    let nextT = ss[safe: si + 1].flatMap { Int64($0.attr("t")) } ?? periodEnd
                    r = nextT == Int64.max ? 0 : max(0, Int64((Double(nextT - t) / Double(d)).rounded(.up)) - 1)
                }
                var k: Int64 = 0
                while k <= r {
                    out.append(HlsSegment(index: idx, url: Urls.resolve(base, fill(media, repId, bandwidth, number, t)), durationSeconds: Double(d) / Double(timescale)))
                    idx += 1; t += d; number += 1; k += 1
                    if out.count > MAX_SEGMENTS { throw Fail(msg: "Çok fazla segment") }
                }
            }
        } else {
            guard let d = attr("duration", rep, adapt).flatMap({ Int64($0) }), d > 0 else { throw Fail(msg: "SegmentTemplate@duration yok") }
            if periodDuration <= 0 { throw Fail(msg: "Periyot süresi bilinmiyor") }
            let count = Int64((periodDuration * Double(timescale) / Double(d)).rounded(.up))
            if count > Int64(MAX_SEGMENTS) { throw Fail(msg: "Çok fazla segment") }
            var k: Int64 = 0
            while k < count {
                let segDur = min(Double(d) / Double(timescale), periodDuration - Double(k) * Double(d) / Double(timescale))
                out.append(HlsSegment(index: idx, url: Urls.resolve(base, fill(media, repId, bandwidth, startNumber + k, pto + k * d)), durationSeconds: segDur))
                idx += 1; k += 1
            }
        }
        return out
    }

    private static func expandList(_ list: XmlElement, _ base: String) throws -> [HlsSegment] {
        var out: [HlsSegment] = []
        let timescale = Int64(list.attr("timescale")).flatMap { $0 > 0 ? $0 : nil } ?? 1
        let dur = Int64(list.attr("duration")).map { Double($0) / Double(timescale) } ?? 0
        var idx = 0
        if let i = list.kid("Initialization") {
            let src = i.attr("sourceURL").nilIfBlank
            out.append(HlsSegment(index: idx, url: src.map { Urls.resolve(base, $0) } ?? base, durationSeconds: 0, byteRange: parseRange(i.attr("range"))))
            idx += 1
        }
        for su in list.kids("SegmentURL") {
            let m = su.attr("media").nilIfBlank
            out.append(HlsSegment(index: idx, url: m.map { Urls.resolve(base, $0) } ?? base, durationSeconds: dur, byteRange: parseRange(su.attr("mediaRange"))))
            idx += 1
        }
        return out
    }

    private static func parseRange(_ s: String?) -> ClosedRange<Int64>? {
        guard let s, let m = Rx(#"^(\d+)-(\d+)$"#).find(s.trimmed), let a = Int64(m[1]), let b = Int64(m[2]), b >= a else { return nil }
        return a...b
    }

    private static let tokenRe = Rx(#"\$(RepresentationID|Number|Bandwidth|Time)(%0(\d+)d)?\$|\$\$"#)

    public static func fill(_ template: String, _ repId: String, _ bandwidth: Int64?, _ number: Int64?, _ time: Int64?) -> String {
        tokenRe.replace(template) { m in
            if m.value == "$$" { return "$" }
            let raw: String
            switch m[1] {
            case "RepresentationID": raw = repId
            case "Number": raw = number.map { String($0) } ?? m.value
            case "Bandwidth": raw = bandwidth.map { String($0) } ?? m.value
            case "Time": raw = time.map { String($0) } ?? m.value
            default: raw = m.value
            }
            if let width = Int(m[3]), raw.allSatisfy({ $0.isNumber }) { return raw.padStart(width, "0") }
            return raw
        }
    }

    private static let isoRe = Rx(#"^P(?:(\d+(?:\.\d+)?)D)?(?:T(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?)?$"#)

    /// "PT1H2M3.5S", "P1DT2H" → saniye.
    public static func parseIsoDuration(_ s: String?) -> Double? {
        guard let s, !s.isBlank, let m = isoRe.find(s.trimmed) else { return nil }
        let d: Double = Double(m[1]) ?? 0
        let h: Double = Double(m[2]) ?? 0
        let mi: Double = Double(m[3]) ?? 0
        let sec: Double = Double(m[4]) ?? 0
        return d * 86400 + h * 3600 + mi * 60 + sec
    }
}
