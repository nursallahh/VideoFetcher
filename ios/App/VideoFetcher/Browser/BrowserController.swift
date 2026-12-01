import Foundation
import AVFoundation
import WebKit
import SwiftUI
import VideoFetcherCore

/// Sayfadaki medya yakalayıcı (Android `MediaSniffer` karşılığı). WKWebView ağ isteklerini uygulamaya vermediği için:
/// - Belge başında enjekte edilen betik fetch/XHR yanıtlarını, <video>/<track> öğelerini, metin izlerini ve
///   kaynak zamanlama girdilerini (yerel HLS oynatıcının .m3u8 adresleri) iletir (tüm çerçevelerde, iframe dahil).
/// - Reklam/açılır pencere alan adları WKContentRuleList ile engellenir.
/// - İndirme başlıkları: Referer (çerçeve adresi), Origin, User-Agent ve siteye ait çerezler.
@MainActor final class BrowserController: NSObject, ObservableObject, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler {
    let webView: WKWebView
    @Published var url: String = ""
    @Published var title: String = ""
    @Published var progress: Double = 0
    @Published var canGoBack = false
    @Published var canGoForward = false
    @Published var loading = false

    var onCandidate: ((MediaCandidate) -> Void)?
    var onSubtitle: ((SubtitleTrack) -> Void)?
    var onDrm: ((String) -> Void)?
    var onPageChanged: ((String) -> Void)?
    var onTitle: ((String) -> Void)?
    var onLinks: (([(String, String)]) -> Void)?
    var onMeta: ((String, String?, String?) -> Void)?
    var onNotice: ((String) -> Void)?
    var onAdBlocked: ((String) -> Void)?
    /// Görünmez tarayıcı: sayfa yüklenince videoları sessizce oynat (bölüm sayfasında akışın görünmesi için).
    var autoplay = false

    private var seen = Set<String>()
    private var committedUrl = ""
    private var userAgent = URLSessionFetcher.defaultUA
    private var observers: [NSKeyValueObservation] = []
    static var sharedRules: WKContentRuleList?

    init(hidden: Bool = false) {
        let cfg = WKWebViewConfiguration()
        cfg.allowsInlineMediaPlayback = true
        cfg.mediaTypesRequiringUserActionForPlayback = hidden ? [] : [.audio]
        cfg.allowsAirPlayForMediaPlayback = true
        cfg.websiteDataStore = .default()
        let uc = WKUserContentController()
        cfg.userContentController = uc
        webView = WKWebView(frame: CGRect(x: 0, y: 0, width: hidden ? 2 : 400, height: hidden ? 2 : 600), configuration: cfg)
        super.init()
        uc.add(WeakHandler(self), name: "vf")
        uc.addUserScript(WKUserScript(source: Self.prefsScript(), injectionTime: .atDocumentStart, forMainFrameOnly: false))
        uc.addUserScript(WKUserScript(source: Self.snifferJS, injectionTime: .atDocumentStart, forMainFrameOnly: false))
        if let r = Self.sharedRules, SettingsStore.shared.value.adBlock { uc.add(r) }
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        #if DEBUG
        if #available(iOS 16.4, *) { webView.isInspectable = true }
        #endif
        observers.append(webView.observe(\.estimatedProgress) { [weak self] w, _ in Task { @MainActor in self?.progress = w.estimatedProgress } })
        observers.append(webView.observe(\.canGoBack) { [weak self] w, _ in Task { @MainActor in self?.canGoBack = w.canGoBack } })
        observers.append(webView.observe(\.canGoForward) { [weak self] w, _ in Task { @MainActor in self?.canGoForward = w.canGoForward } })
        observers.append(webView.observe(\.isLoading) { [weak self] w, _ in Task { @MainActor in self?.loading = w.isLoading } })
        // Tek sayfa uygulamaları (history.pushState) ve sayfa içi bölüm geçişleri: gezinme olayı gelmez, adres ve başlık değişir.
        observers.append(webView.observe(\.url) { [weak self] w, _ in let u = w.url?.absoluteString ?? ""; Task { @MainActor in self?.urlChanged(u) } })
        observers.append(webView.observe(\.title) { [weak self] w, _ in let t = w.title ?? ""; Task { @MainActor in self?.titleChanged(t) } })
        webView.evaluateJavaScript("navigator.userAgent") { [weak self] r, _ in if let ua = r as? String { Task { @MainActor in self?.userAgent = ua } } }
    }

    static let snifferJS: String = {
        guard let u = Bundle.main.url(forResource: "sniffer", withExtension: "js"), let s = try? String(contentsOf: u, encoding: .utf8) else { return "" }
        return s
    }()

    /// Ses tercihleri (Android'de köprü çağrısıydı; burada belge başında değer olarak verilir).
    static func prefsScript() -> String {
        let vols = VolumeMemory.all()
        let json = Json.encode(vols.mapValues { $0 as Any })
        let loud = VolumeMemory.systemLoud() && SettingsStore.shared.value.volumeGuard
        return "window.__vfVolumes = \(json); window.__vfLoud = \(loud ? "true" : "false");"
    }

    /// Reklam engelleme kuralları (bir kez derlenir).
    static func prepareRules() async {
        // url-filter bir düzenli ifade ve JSON dizesi: "." → "\\." (JSON içinde iki ters bölü).
        let rules = MediaClassifier.blockedAdDomains.map { d -> String in
            let esc = d.replacingOccurrences(of: ".", with: "\\\\.").replacingOccurrences(of: "/", with: "\\/")
            return "{\"trigger\":{\"url-filter\":\"" + esc + "\",\"load-type\":[\"third-party\"]},\"action\":{\"type\":\"block\"}}"
        }
        let json = "[" + rules.joined(separator: ",") + "]"
        sharedRules = try? await WKContentRuleListStore.default().compileContentRuleList(forIdentifier: "vf-adblock", encodedContentRuleList: json)
    }

    func load(_ s: String) {
        seen.removeAll()
        guard let u = URL(string: s) else { return }
        webView.load(URLRequest(url: u))
    }
    func reload() { seen.removeAll(); webView.reload() }
    func stop() { webView.stopLoading() }

    // MARK: Gezinme

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        seen.removeAll()
        let u = webView.url?.absoluteString ?? ""
        committedUrl = Self.pageKey(u)
        url = u
        onPageChanged?(u)
    }

    /// Adresin parça (#) dışındaki kısmı: aynı sayfada çapa değişimi yeni sayfa sayılmaz.
    static func pageKey(_ u: String) -> String { u.substringBefore("#") }

    private func urlChanged(_ u: String) {
        guard u.hasPrefix("http") else { return }
        let key = Self.pageKey(u)
        if key == committedUrl { return }
        committedUrl = key
        seen.removeAll()
        url = u
        onPageChanged?(u)
        // Önceki bölümün kaynak kayıtları yeniden bildirilmesin.
        webView.evaluateJavaScript("try{performance.clearResourceTimings()}catch(e){}", completionHandler: nil)
        Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard let self, Self.pageKey(self.webView.url?.absoluteString ?? "") == key else { return }
            self.collectMeta()
        }
    }

    private func titleChanged(_ t: String) {
        let t = t.trimmed
        guard !t.isBlank, t != title else { return }
        title = t
        onTitle?(t)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        let t = webView.title ?? ""
        if !t.isBlank { title = t; onTitle?(t) }
        url = webView.url?.absoluteString ?? url
        collectMeta()
        if autoplay { webView.evaluateJavaScript("(function(){try{document.querySelectorAll('video').forEach(function(v){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){})});}catch(e){}})()") }
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async -> WKNavigationActionPolicy {
        guard let u = action.request.url else { return .cancel }
        let host = u.host
        if SettingsStore.shared.value.adBlock, MediaClassifier.isBlockedAdHost(host) { onAdBlocked?(host ?? ""); return .cancel }
        // Doğrudan medya bağlantısına gidiliyorsa sayfa yerine aday olarak yakala.
        if action.targetFrame?.isMainFrame == true, let proto = MediaClassifier.classify(u.absoluteString), proto != .DirectFile || u.pathExtension.lowercased() == "mp4" {
            emit(u.absoluteString, proto, frameUrl: webView.url?.absoluteString, prefetched: nil)
        }
        if let scheme = u.scheme?.lowercased(), !["http", "https", "about", "data", "blob", "javascript"].contains(scheme) { return .cancel }
        return .allow
    }

    func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse) async -> WKNavigationResponsePolicy {
        if let r = response.response as? HTTPURLResponse, let u = r.url {
            let mime = r.mimeType ?? ""
            if let proto = MediaClassifier.classify(u.absoluteString, mime) {
                emit(u.absoluteString, proto, frameUrl: webView.url?.absoluteString, prefetched: nil)
                if !response.canShowMIMEType { return .cancel }
            }
        }
        return .allow
    }

    /// Açılır pencereler (window.open / target=_blank): reklam değilse aynı görünümde açılır.
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let u = action.request.url, !(SettingsStore.shared.value.adBlock && MediaClassifier.isBlockedAdHost(u.host)), action.navigationType == .linkActivated {
            webView.load(action.request)
        } else if let h = action.request.url?.host { onAdBlocked?(h) }
        return nil
    }

    // MARK: Betik mesajları

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let s = message.body as? String, s.count < 6 << 20, let o = Json.decode(s) as? [String: Any] else { return }
        let frameUrl = message.frameInfo.request.url?.absoluteString
        switch jStr(o["type"]) {
        case "drm_detected": onDrm?((jStr(o["keySystem"]) ?? "EME").take(80))
        case "volume": if let h = jStr(o["host"]), let v = jNum(o["volume"]) { VolumeMemory.save(h.take(120), Float(v)) }
        case "volume_lowered": onNotice?("Telefon sesi yüksek: videonun sesi biraz kısıldı")
        case "media_manifest":
            if let u = jStr(o["url"]), u.hasPrefix("http"), let c = jStr(o["content"]), !c.isBlank {
                emit(u, jStr(o["protocol"]) == "dash" ? .Dash : .Hls, frameUrl: frameUrl, prefetched: c)
            }
        case "subtitle_track":
            if let u = jStr(o["url"]), u.hasPrefix("http") { emitSubtitle(u, jStr(o["lang"])?.take(16).nilIfBlank, jStr(o["label"])?.take(80).nilIfBlank) }
        case "subtitle_text":
            if let t = jStr(o["text"]), t.count >= 50 && t.count <= 4_000_000 {
                let data = "data:text/vtt;base64," + Data(t.utf8).base64EncodedString()
                emitSubtitle(data, jStr(o["lang"])?.take(16).nilIfBlank, jStr(o["label"])?.take(80).nilIfBlank)
            }
        case "video_element_src", "resource":
            if let u = jStr(o["url"]), u.hasPrefix("http") {
                if MediaClassifier.isSubtitle(u) { emitSubtitle(u, nil, nil) }
                else if let p = MediaClassifier.classify(u) { emit(u, p, frameUrl: frameUrl, prefetched: nil) }
                else if jStr(o["type"]) == "video_element_src" { emit(u, .DirectFile, frameUrl: frameUrl, prefetched: nil) }
            }
        default: break
        }
    }

    private func mediaKey(_ u: String) -> String { (Urls.hostOf(u) ?? "") + Urls.pathOnly(u) }

    private func emit(_ url: String, _ proto: VideoFetcherCore.StreamProtocol, frameUrl: String?, prefetched: String?) {
        if MediaClassifier.isBlockedAdHost(Urls.hostOf(url)) { return }
        let key = mediaKey(url) + (prefetched != nil ? "#m" : "")
        if seen.contains(key) { return }
        seen.insert(key)
        let pageUrl = webView.url?.absoluteString ?? url
        let referer = (frameUrl?.hasPrefix("http") == true ? frameUrl! : pageUrl)
        Task {
            let headers = await self.headers(for: url, referer: referer)
            let title = self.title.isBlank ? self.titleFromUrl(url) : self.title
            let c = MediaCandidate(id: Ids.short(), url: url, title: title, protocol: proto, resolution: proto == .Hls ? "HLS" : (proto == .Dash ? "DASH" : ""),
                                   headers: headers, prefetchedManifest: prefetched)
            self.onCandidate?(c)
        }
    }

    private func emitSubtitle(_ url: String, _ lang: String?, _ label: String?) {
        let key = "sub:" + (url.hasPrefix("data:") ? String(url.hashValue) : url)
        if seen.contains(key) { return }
        seen.insert(key)
        let fmt = Urls.pathOnly(url).lowercased().hasSuffix(".srt") ? "srt" : "vtt"
        onSubtitle?(SubtitleTrack(language: lang ?? "und", name: label ?? "", url: url, format: fmt))
    }

    private func titleFromUrl(_ u: String) -> String {
        let last = Urls.pathOnly(u).substringAfterLast("/")
        return (last.contains(".") ? last.substringBeforeLast(".") : last).ifBlank(Urls.hostOf(u) ?? "Video")
    }

    /// İndirme başlıkları: yalnızca güvenli olanlar; çerezler WKWebView çerez deposundan, medya sunucusuna göre.
    func headers(for mediaUrl: String, referer: String) async -> [String: String] {
        var h: [String: String] = ["Referer": referer, "User-Agent": userAgent]
        if let ref = URL(string: referer), let scheme = ref.scheme, let host = ref.host { h["Origin"] = "\(scheme)://\(host)" + (ref.port.map { ":\($0)" } ?? "") }
        let cookies = await webView.configuration.websiteDataStore.httpCookieStore.allCookies()
        if let mh = URL(string: mediaUrl)?.host?.lowercased() {
            let matching = cookies.filter { c in
                let d = c.domain.lowercased().trimStart(".")
                return mh == d || mh.hasSuffix("." + d)
            }
            if !matching.isEmpty { h["Cookie"] = matching.map { "\($0.name)=\($0.value)" }.joined(separator: "; ") }
        }
        return h
    }

    private func collectMeta() {
        let pageUrl = webView.url?.absoluteString ?? ""
        let meta = "JSON.stringify({og:((document.querySelector('meta[property=\"og:title\"]')||{}).content||''),h1:((document.querySelector('h1')||{}).textContent||'').trim()})"
        webView.evaluateJavaScript(meta) { [weak self] r, _ in
            guard let s = r as? String, let o = Json.decode(s) as? [String: Any] else { return }
            Task { @MainActor in self?.onMeta?(pageUrl, jStr(o["og"])?.nilIfBlank, jStr(o["h1"])?.nilIfBlank) }
        }
        let links = "JSON.stringify(Array.from(document.querySelectorAll('a[href]')).slice(0,1500).map(function(a){return [a.href,(a.textContent||'').trim().slice(0,100)]}))"
        webView.evaluateJavaScript(links) { [weak self] r, _ in
            guard let s = r as? String else { return }
            let list = jList(Json.decode(s)).compactMap { e -> (String, String)? in
                let a = jList(e); guard a.count == 2, let u = a[0] as? String, let t = a[1] as? String else { return nil }; return (u, t)
            }
            Task { @MainActor in self?.onLinks?(list) }
        }
    }

    /// WKUserContentController betik işleyicisini güçlü tutar; döngüyü kırmak için zayıf aracı.
    final class WeakHandler: NSObject, WKScriptMessageHandler {
        weak var target: (any WKScriptMessageHandler)?
        init(_ t: any WKScriptMessageHandler) { target = t }
        func userContentController(_ c: WKUserContentController, didReceive m: WKScriptMessage) { target?.userContentController(c, didReceive: m) }
    }
}

/// Sitelerdeki oynatıcıların ses düzeyi hafızası ve "telefon sesi yüksek" kontrolü.
@MainActor enum VolumeMemory {
    static func all() -> [String: Double] { (UserDefaults.standard.dictionary(forKey: "siteVolumes") as? [String: Double]) ?? [:] }
    static func save(_ host: String, _ v: Float) {
        guard SettingsStore.shared.value.rememberSiteVolume, v >= 0, v <= 1 else { return }
        var m = all(); m[host] = Double(v); UserDefaults.standard.set(m, forKey: "siteVolumes")
    }
    static func systemLoud() -> Bool {
        AVAudioSessionVolume.current() >= 0.8
    }
}

enum AVAudioSessionVolume { static func current() -> Float { AVAudioSession.sharedInstance().outputVolume } }

/// SwiftUI sarmalayıcı.
struct WebViewHost: UIViewRepresentable {
    let controller: BrowserController
    func makeUIView(context: Context) -> WKWebView { controller.webView }
    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
