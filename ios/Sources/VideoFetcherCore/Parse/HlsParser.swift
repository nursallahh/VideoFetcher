import Foundation

/// `HlsManifestParser.cs` / Android `HlsParser.kt` portu: #EXT-X-BYTERANGE, MAP BYTERANGE, canlı yayın tespiti.
/// METHOD=NONE dışındaki her #EXT-X-KEY "şifreli" sayılır ve indirme engellenir.
public enum HlsParser {
    private static let bandwidthRe = Rx(#"(?:^|[,:])BANDWIDTH=(\d+)"#)
    private static let resolutionRe = Rx(#"RESOLUTION=(\d+x\d+)"#)
    private static let codecsRe = Rx(#"CODECS="([^"]+)""#)
    private static let keyMethodRe = Rx(#"METHOD=([A-Z0-9\-]+)"#)
    private static let groupIdRe = Rx(#"GROUP-ID=["']?([^"',\s]+)["']?"#)
    private static let uriRe = Rx(#"URI=["']?([^"',\s]+)["']?"#)
    private static let audioGroupRe = Rx(#"AUDIO=["']?([^"',\s]+)["']?"#)
    private static let languageRe = Rx(#"LANGUAGE="([^"]+)""#)
    private static let nameRe = Rx(#"NAME="([^"]+)""#)
    private static let mapByteRangeRe = Rx(#"BYTERANGE="(\d+)(?:@(\d+))?""#)

    public static func looksLikeHls(_ text: String?) -> Bool {
        guard let text else { return false }
        return text.trimStart("\u{FEFF}", " ", "\t", "\r", "\n", "\r\n").hasPrefix("#EXTM3U")
    }

    private static let avgBandwidthRe = Rx(#"AVERAGE-BANDWIDTH=(\d+)"#)

    /// Ana listede bu kalitenin ortalama bant genişliği (tepe değer yerine boyut tahmininde kullanılır).
    public static func averageBandwidth(_ master: String, _ variantUrl: String) -> Int64? {
        let lines = master.components(separatedBy: .newlines).map { $0.trimmed }
        for i in 0..<max(0, lines.count - 1) where lines[i].startsWithIC("#EXT-X-STREAM-INF:") {
            let next = lines[i + 1]
            if !next.isEmpty && (variantUrl.hasSuffix(next.substringBefore("?")) || variantUrl.contains(next)) {
                return avgBandwidthRe.find(lines[i]).flatMap { Int64($0[1]) }
            }
        }
        return nil
    }

    public static func parse(_ content: String, baseUrl: String, pageTitle: String, headers: [String: String]) throws -> HlsPlaylist {
        guard !content.isBlank else { throw DownloadError(.Unsupported, "Boş manifest") }
        let lines = content.components(separatedBy: CharacterSet(charactersIn: "\r\n")).map { $0.trimmed }.filter { !$0.isEmpty }
        let isMaster = lines.contains { $0.startsWithIC("#EXT-X-STREAM-INF:") }

        var keyMethod: String? = nil
        var isEncrypted = false
        for line in lines where line.startsWithIC("#EXT-X-KEY:") || line.startsWithIC("#EXT-X-SESSION-KEY:") {
            guard let m = keyMethodRe.find(line) else { continue }
            if !m[1].eqIC("NONE") { isEncrypted = true; keyMethod = m[1]; break }
        }

        if isMaster { return parseMaster(lines, baseUrl, pageTitle, headers, isEncrypted, keyMethod) }

        var segments: [HlsSegment] = []
        var nextDuration = 0.0
        var index = 0
        var pendingRange: (Int64, Int64?)? = nil
        var lastEndByUrl: [String: Int64] = [:]
        for line in lines {
            if line.startsWithIC("#EXT-X-MAP:") {
                guard let u = uriRe.find(line) else { continue }
                let url = Urls.resolve(baseUrl, u[1])
                var br: ClosedRange<Int64>? = nil
                if let m = mapByteRangeRe.find(line), let len = Int64(m[1]), len > 0 {
                    let off = Int64(m[2]) ?? 0
                    br = off...(off + len - 1)
                }
                segments.append(HlsSegment(index: index, url: url, durationSeconds: 0, byteRange: br)); index += 1
            } else if line.startsWithIC("#EXTINF:") {
                nextDuration = Double(String(line.dropFirst(8)).substringBefore(",").trimmed) ?? 0
            } else if line.startsWithIC("#EXT-X-BYTERANGE:") {
                let spec = line.substringAfter(":").trimmed
                if let len = Int64(spec.substringBefore("@")) {
                    let off = spec.contains("@") ? Int64(spec.substringAfter("@")) : nil
                    pendingRange = (len, off)
                }
            } else if line.hasPrefix("#") {
                continue
            } else {
                let url = Urls.resolve(baseUrl, line)
                var range: ClosedRange<Int64>? = nil
                if let pr = pendingRange, pr.0 > 0 {
                    let len = pr.0
                    let start = pr.1 ?? lastEndByUrl[url] ?? 0
                    lastEndByUrl[url] = start + len
                    range = start...(start + len - 1)
                }
                segments.append(HlsSegment(index: index, url: url, durationSeconds: nextDuration, byteRange: range)); index += 1
                nextDuration = 0; pendingRange = nil
            }
        }
        let isLive = !lines.contains { $0.startsWithIC("#EXT-X-ENDLIST") } && !lines.contains { $0.containsIC("PLAYLIST-TYPE:VOD") }
        return HlsPlaylist(isMaster: false, isEncrypted: isEncrypted, keyMethod: keyMethod, variants: [], segments: segments, isLive: isLive)
    }

    private static func parseMaster(_ lines: [String], _ baseUrl: String, _ pageTitle: String, _ headers: [String: String],
                                     _ isEncrypted: Bool, _ keyMethod: String?) -> HlsPlaylist {
        var audioGroups: [(String, String)] = []
        let audioLines = lines.enumerated().filter { $0.element.startsWithIC("#EXT-X-MEDIA:") && $0.element.containsIC("TYPE=AUDIO") }
            .sorted { a, b in
                let ad = a.element.containsIC("DEFAULT=YES"), bd = b.element.containsIC("DEFAULT=YES")
                if ad != bd { return ad }
                let aa = a.element.containsIC("AUTOSELECT=YES"), ba = b.element.containsIC("AUTOSELECT=YES")
                if aa != ba { return aa }
                return a.offset < b.offset
            }.map { $0.element }
        var groupLang: [String: String] = [:]
        var renditions: [String: [AudioRendition]] = [:]
        for line in audioLines {
            guard let g = groupIdRe.find(line) else { continue }
            let lang = languageRe.find(line)?[1]
            let name = nameRe.find(line)?[1] ?? (lang ?? "Ses")
            let url = uriRe.find(line).map { Urls.resolve(baseUrl, $0[1]) }
            if groupLang[g[1]] == nil, let lang { groupLang[g[1]] = lang }
            renditions[g[1], default: []].append(AudioRendition(language: lang.map { SubtitleLang.normalize($0) } ?? "und", name: name, url: url))
            if let url, !audioGroups.contains(where: { $0.0 == g[1] }) { audioGroups.append((g[1], url)) }
        }
        let subs: [HlsSubtitleTrack] = lines.filter { $0.startsWithIC("#EXT-X-MEDIA:") && $0.containsIC("TYPE=SUBTITLES") }.compactMap { line in
            guard let u = uriRe.find(line) else { return nil }
            let lang = languageRe.find(line)?[1] ?? "tr"
            let name = nameRe.find(line)?[1] ?? "HLS Altyazı (\(lang))"
            return HlsSubtitleTrack(language: lang, name: name, url: Urls.resolve(baseUrl, u[1]))
        }
        var variants: [MediaCandidate] = []
        if lines.count >= 2 {
            for i in 0..<(lines.count - 1) {
                let info = lines[i]
                guard info.startsWithIC("#EXT-X-STREAM-INF:") else { continue }
                let streamLine = lines[i + 1]
                if streamLine.hasPrefix("#") { continue }
                let audioAttr = audioGroupRe.find(info)?[1]
                let sepAudio = audioAttr.flatMap { a in audioGroups.first { $0.0 == a }?.1 } ?? audioGroups.first?.1
                let (v, a) = splitCodecs(codecsRe.find(info)?[1] ?? "avc1,mp4a")
                var vc = MediaCandidate(
                    id: Ids.short(), url: Urls.resolve(baseUrl, streamLine), title: pageTitle, protocol: .Hls,
                    videoCodec: v, audioCodec: a, resolution: resolutionRe.find(info)?[1] ?? "Auto",
                    bandwidthBps: bandwidthRe.find(info).flatMap { Int64($0[1]) }, headers: headers, separateAudioUrl: sepAudio)
                let group = audioAttr ?? audioGroups.first?.0
                if let g = group {
                    vc.audioLanguage = groupLang[g].map { SubtitleLang.normalize($0) }
                    if let chosen = sepAudio, let r = renditions[g]?.first(where: { $0.url == chosen }) { vc.audioLanguage = r.language }
                    let langs = Set((renditions[g] ?? []).map { $0.language })
                    if langs.count > 1 { vc.audioRenditions = renditions[g] }
                }
                variants.append(vc)
            }
        }
        // Kararlı sıralama: eşit bant genişliğinde listedeki sıra korunur.
        let sorted = variants.enumerated().sorted { a, b in
            let x = a.element.bandwidthBps ?? 0, y = b.element.bandwidthBps ?? 0
            return x != y ? x > y : a.offset < b.offset
        }.map { $0.element }
        return HlsPlaylist(isMaster: true, isEncrypted: isEncrypted, keyMethod: keyMethod, variants: sorted, segments: [], subtitles: subs)
    }

    public static func splitCodecs(_ raw: String) -> (String, String) {
        let parts = raw.components(separatedBy: ",").map { $0.trimmed }.filter { !$0.isEmpty }
        let v = parts.first { p in ["avc", "hev", "hvc", "vp09", "av01"].contains { p.hasPrefix($0) } } ?? "h264"
        let a = parts.first { p in ["mp4a", "opus", "ac-3", "ec-3"].contains { p.hasPrefix($0) } } ?? "aac"
        return (v, a)
    }
}
