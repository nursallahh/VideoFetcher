package io.github.nursallahh.videofetcher.core.dash

import io.github.nursallahh.videofetcher.core.model.DashManifest
import io.github.nursallahh.videofetcher.core.model.DashRepresentation
import io.github.nursallahh.videofetcher.core.util.Urls
import org.w3c.dom.Element
import org.w3c.dom.Node
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * `DashManifestParser.cs` portu. Eklenenler:
 * - MPD/Period/AdaptationSet düzeyindeki BaseURL zinciri,
 * - SegmentTemplate/SegmentList içeren temsillerin `isSingleFile=false` işaretlenmesi
 *   (masaüstü bunları yt-dlp'ye bırakıyordu; Android v1 yalnızca tek dosyalı temsilleri indirir),
 * - DTD/harici varlık çözümlemesi kapalı (XXE koruması).
 */
object DashParser {
    fun parse(mpdXml: String, baseUrl: String): DashManifest {
        require(mpdXml.isNotBlank()) { "Boş MPD" }
        val f = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
            isExpandEntityReferences = false
        }
        val doc = f.newDocumentBuilder().parse(mpdXml.byteInputStream(Charsets.UTF_8))
        val root = doc.documentElement

        val protections = descendants(root, "ContentProtection")
        val isDrm = protections.isNotEmpty()
        val drmScheme = protections.firstOrNull()?.getAttribute("schemeIdUri")?.ifBlank { null }

        val mpdBase = childText(root, "BaseURL")?.let { Urls.resolve(baseUrl, it) } ?: baseUrl
        val videos = mutableListOf<DashRepresentation>()
        val audios = mutableListOf<DashRepresentation>()

        for (period in children(root, "Period")) {
            val periodBase = childText(period, "BaseURL")?.let { Urls.resolve(mpdBase, it) } ?: mpdBase
            for (adapt in children(period, "AdaptationSet")) {
                val mime = adapt.getAttribute("mimeType")
                val ct = adapt.getAttribute("contentType")
                val adaptBase = childText(adapt, "BaseURL")?.let { Urls.resolve(periodBase, it) } ?: periodBase
                val adaptSegmented = children(adapt, "SegmentTemplate").isNotEmpty() || children(adapt, "SegmentList").isNotEmpty()
                for (rep in children(adapt, "Representation")) {
                    val repMime = rep.getAttribute("mimeType").ifBlank { mime }
                    val isVideo = repMime.startsWith("video/", true) || ct == "video"
                    val isAudio = repMime.startsWith("audio/", true) || ct == "audio"
                    val codecs = rep.getAttribute("codecs").ifBlank { adapt.getAttribute("codecs") }.ifBlank { if (isVideo) "avc1" else "mp4a" }
                    val w = rep.getAttribute("width").ifBlank { adapt.getAttribute("width") }
                    val h = rep.getAttribute("height").ifBlank { adapt.getAttribute("height") }
                    val res = if (w.isNotBlank() && h.isNotBlank()) "${w}x$h" else "Auto"
                    val repBaseText = childText(rep, "BaseURL")
                    val url = repBaseText?.let { Urls.resolve(adaptBase, it) } ?: adaptBase
                    val segmented = adaptSegmented || children(rep, "SegmentTemplate").isNotEmpty() || children(rep, "SegmentList").isNotEmpty()
                    val single = !segmented && (repBaseText != null || childText(adapt, "BaseURL") != null)
                    val r = DashRepresentation(url, codecs, res, rep.getAttribute("bandwidth").toLongOrNull(), single)
                    if (isVideo) videos += r else if (isAudio) audios += r
                }
            }
        }
        return DashManifest(isDrm, drmScheme, videos.sortedByDescending { it.bandwidthBps ?: 0 }, audios.sortedByDescending { it.bandwidthBps ?: 0 })
    }

    private fun children(e: Element, local: String): List<Element> {
        val out = mutableListOf<Element>()
        val nl = e.childNodes
        for (i in 0 until nl.length) {
            val n = nl.item(i)
            if (n.nodeType == Node.ELEMENT_NODE && (n.localName ?: n.nodeName) == local) out += n as Element
        }
        return out
    }

    private fun childText(e: Element, local: String): String? = children(e, local).firstOrNull()?.textContent?.trim()?.ifBlank { null }

    private fun descendants(e: Element, local: String): List<Element> {
        val nl = e.getElementsByTagNameNS("*", local)
        val out = (0 until nl.length).map { nl.item(it) as Element }
        if (out.isNotEmpty()) return out
        val nl2 = e.getElementsByTagName(local)
        return (0 until nl2.length).map { nl2.item(it) as Element }
    }
}
