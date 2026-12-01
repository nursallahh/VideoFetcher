import UIKit
import UniformTypeIdentifiers

/// Paylaş uzantısı: gelen bağlantıyı `videofetcher://add?url=…` ile ana uygulamaya iletir.
/// Uzantılar uygulama açamadığı durumda bağlantı panoya kopyalanır; uygulama açılınca panodaki bağlantıyı önerir.
final class ShareViewController: UIViewController {
    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        Task { await handle() }
    }

    private func handle() async {
        var found: String? = nil
        let items = (extensionContext?.inputItems as? [NSExtensionItem]) ?? []
        for item in items {
            for p in item.attachments ?? [] {
                if found == nil, p.hasItemConformingToTypeIdentifier(UTType.url.identifier),
                   let u = try? await p.loadItem(forTypeIdentifier: UTType.url.identifier) as? URL, u.scheme?.hasPrefix("http") == true {
                    found = u.absoluteString
                }
                if found == nil, p.hasItemConformingToTypeIdentifier(UTType.plainText.identifier),
                   let t = try? await p.loadItem(forTypeIdentifier: UTType.plainText.identifier) as? String {
                    found = Self.firstUrl(t)
                }
            }
            if found == nil, let t = item.attributedContentText?.string { found = Self.firstUrl(t) }
        }
        guard let link = found else { done(); return }
        UIPasteboard.general.string = link
        var comps = URLComponents(); comps.scheme = "videofetcher"; comps.host = "add"
        comps.queryItems = [URLQueryItem(name: "url", value: link)]
        if let url = comps.url { await openHostApp(url) }
        done()
    }

    /// Yanıtlayıcı zincirinde UIApplication'ı bulup açar (uzantılardan uygulama açmanın bilinen yolu).
    @MainActor private func openHostApp(_ url: URL) async {
        var r: UIResponder? = self
        while let cur = r {
            // open(_:options:completionHandler:) uzantı API'sinde kapalı; Objective-C seçicisiyle çağrılır.
            let sel = NSSelectorFromString("openURL:options:completionHandler:")
            if cur is UIApplication, cur.responds(to: sel) {
                typealias OpenFn = @convention(c) (AnyObject, Selector, URL, NSDictionary, AnyObject?) -> Void
                let fn = unsafeBitCast(cur.method(for: sel), to: OpenFn.self)
                fn(cur, sel, url, NSDictionary(), nil)
                return
            }
            r = cur.next
        }
        _ = await extensionContext?.open(url)
    }

    private func done() { DispatchQueue.main.async { self.extensionContext?.completeRequest(returningItems: nil) } }

    static func firstUrl(_ text: String) -> String? {
        guard let re = try? NSRegularExpression(pattern: "https?://[^\\s<>\"'`]+", options: [.caseInsensitive]),
              let m = re.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)), let r = Range(m.range, in: text) else { return nil }
        return String(text[r]).trimmingCharacters(in: CharacterSet(charactersIn: ".,;:!?»”’"))
    }
}
