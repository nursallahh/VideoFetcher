import Foundation
#if canImport(FoundationXML)
import FoundationXML
#endif

/// Küçük DOM (MPD ve Podnapisi XML'i için). DOCTYPE içeren belge reddedilir (XXE koruması).
public final class XmlElement {
    public let name: String
    public var attrs: [String: String]
    public var children: [XmlElement] = []
    public var text = ""
    weak var parent: XmlElement?
    init(_ name: String, _ attrs: [String: String]) { self.name = name; self.attrs = attrs }

    public func attr(_ n: String) -> String { attrs[n] ?? "" }
    public func kids(_ local: String) -> [XmlElement] { children.filter { $0.name == local } }
    public func kid(_ local: String) -> XmlElement? { children.first { $0.name == local } }
    public func childText(_ local: String) -> String? { kid(local)?.text.trimmed.nilIfBlank }
    public func descendants(_ local: String) -> [XmlElement] {
        var out: [XmlElement] = []
        func walk(_ e: XmlElement) { for c in e.children { if c.name == local { out.append(c) }; walk(c) } }
        walk(self); return out
    }
    /// Tüm alt metin (DOM `textContent`).
    public var textContent: String { text + children.map { $0.textContent }.joined() }

    public static func parse(_ xml: String) throws -> XmlElement {
        if xml.range(of: "<!DOCTYPE", options: .caseInsensitive) != nil || xml.range(of: "<!ENTITY", options: .caseInsensitive) != nil {
            throw DownloadError(.Unsupported, "XML içinde DOCTYPE/ENTITY bildirimi reddedildi.")
        }
        let b = Builder()
        let p = XMLParser(data: Data(xml.utf8))
        p.shouldProcessNamespaces = true
        p.shouldResolveExternalEntities = false
        p.delegate = b
        guard p.parse(), let root = b.root else { throw DownloadError(.Unsupported, "XML okunamadı.") }
        return root
    }

    final class Builder: NSObject, XMLParserDelegate {
        var root: XmlElement?
        var stack: [XmlElement] = []
        func parser(_ parser: XMLParser, didStartElement elementName: String, namespaceURI: String?, qualifiedName qName: String?, attributes attributeDict: [String: String] = [:]) {
            // Ad alanı önekini at ("cenc:pssh" → "pssh"); öznitelik adlarında da.
            let local = elementName.substringAfterLast(":")
            var attrs: [String: String] = [:]
            for (k, v) in attributeDict { attrs[k.contains(":") && !k.hasPrefix("xmlns") ? k.substringAfterLast(":") : k] = v }
            let e = XmlElement(local, attrs)
            if let p = stack.last { e.parent = p; p.children.append(e) } else { root = e }
            stack.append(e)
        }
        func parser(_ parser: XMLParser, didEndElement elementName: String, namespaceURI: String?, qualifiedName qName: String?) { _ = stack.popLast() }
        func parser(_ parser: XMLParser, foundCharacters string: String) { stack.last?.text += string }
        func parser(_ parser: XMLParser, foundCDATA CDATABlock: Data) { stack.last?.text += String(decoding: CDATABlock, as: UTF8.self) }
    }
}
