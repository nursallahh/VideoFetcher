package io.github.nursallahh.videofetcher.core.dash

import io.github.nursallahh.videofetcher.core.model.DashManifest
import io.github.nursallahh.videofetcher.core.model.DashRepresentation
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.model.HlsSegment
import io.github.nursallahh.videofetcher.core.util.Urls
import org.w3c.dom.Element
import org.w3c.dom.Node
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil

/**
 * `DashManifestParser.cs` portu. Eklenenler:
 * - MPD/Period/AdaptationSet/Representation düzeyindeki BaseURL zinciri,
 * - F6: SegmentTemplate (`$Number$`, `$Number%05d$`, `$Time$`, `$RepresentationID$`, `$Bandwidth$`;
 *   süre tabanlı ya da SegmentTimeline) ve SegmentList açılımı,
 * - DTD/harici varlık çözümlemesi kapalı (XXE koruması).
 * Sınırlar: canlı (type="dynamic") MPD ve çok periyotlu içerikte yalnızca ilk periyot.
 */
object DashParser {
    private const val MAX_SEGMENTS = 50_000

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
        val isLive = root.getAttribute("type").equals("dynamic", true)
        val mpdDuration = parseIsoDuration(root.getAttribute("mediaPresentationDuration"))

        val mpdBase = childText(root, "BaseURL")?.let { Urls.resolve(baseUrl, it) } ?: baseUrl
        val videos = mutableListOf<DashRepresentation>()
        val audios = mutableListOf<DashRepresentation>()
        val texts = mutableListOf<SubtitleTrack>()
        val periods = children(root, "Period")

        periods.firstOrNull()?.let { period ->
            val periodDuration = parseIsoDuration(period.getAttribute("duration")) ?: mpdDuration ?: 0.0
            val periodBase = childText(period, "BaseURL")?.let { Urls.resolve(mpdBase, it) } ?: mpdBase
            for (adapt in children(period, "AdaptationSet")) {
                val mime = adapt.getAttribute("mimeType")
                val ct = adapt.getAttribute("contentType")
                val adaptBase = childText(adapt, "BaseURL")?.let { Urls.resolve(periodBase, it) } ?: periodBase
                val adaptTemplate = children(adapt, "SegmentTemplate").firstOrNull()
                val adaptList = children(adapt, "SegmentList").firstOrNull()
                // Metin izi (altyazı): yalnızca tek dosyalı WebVTT/SRT okunabilir (TTML/fMP4 metin desteklenmez).
                if (ct == "text" || mime.startsWith("text/") || mime.contains("ttml") || adapt.getAttribute("codecs").let { it == "wvtt" || it == "stpp" }) {
                    for (rep in children(adapt, "Representation")) {
                        val base = childText(rep, "BaseURL") ?: childText(adapt, "BaseURL") ?: continue
                        val url = Urls.resolve(adaptBase, base)
                        val p = Urls.pathOnly(url).lowercase()
                        val fmt = when { p.endsWith(".vtt") || mime.contains("vtt") -> "vtt"; p.endsWith(".srt") -> "srt"; else -> null } ?: continue
                        val lang = adapt.getAttribute("lang").ifBlank { rep.getAttribute("lang") }.ifBlank { "und" }
                        val label = childText(adapt, "Label") ?: adapt.getAttribute("label").ifBlank { lang }
                        texts += SubtitleTrack(lang, label, url, fmt)
                    }
                    continue
                }
                for (rep in children(adapt, "Representation")) {
                    val repMime = rep.getAttribute("mimeType").ifBlank { mime }
                    val isVideo = repMime.startsWith("video/", true) || ct == "video"
                    val isAudio = repMime.startsWith("audio/", true) || ct == "audio"
                    val codecs = rep.getAttribute("codecs").ifBlank { adapt.getAttribute("codecs") }.ifBlank { if (isVideo) "avc1" else "mp4a" }
                    val w = rep.getAttribute("width").ifBlank { adapt.getAttribute("width") }
                    val h = rep.getAttribute("height").ifBlank { adapt.getAttribute("height") }
                    val res = if (w.isNotBlank() && h.isNotBlank()) "${w}x$h" else "Auto"
                    val id = rep.getAttribute("id")
                    val bandwidth = rep.getAttribute("bandwidth").toLongOrNull()
                    val repBaseText = childText(rep, "BaseURL")
                    val repBase = repBaseText?.let { Urls.resolve(adaptBase, it) } ?: adaptBase

                    val repTemplate = children(rep, "SegmentTemplate").firstOrNull()
                    val repList = children(rep, "SegmentList").firstOrNull()
                    val segments: List<HlsSegment>? = when {
                        repTemplate != null || adaptTemplate != null ->
                            runCatching { expandTemplate(repTemplate, adaptTemplate, repBase, id, bandwidth, periodDuration) }.getOrNull()
                        repList != null || adaptList != null ->
                            runCatching { expandList(repList ?: adaptList!!, repBase) }.getOrNull()
                        else -> null
                    }
                    val segmented = repTemplate != null || adaptTemplate != null || repList != null || adaptList != null
                    val single = !segmented && (repBaseText != null || childText(adapt, "BaseURL") != null)
                    val dur = segments?.sumOf { it.durationSeconds }?.takeIf { it > 0 } ?: periodDuration
                    val r = DashRepresentation(repBase, codecs, res, bandwidth, single, id, if (segmented) segments else null, dur)
                    if (isVideo) videos += r else if (isAudio) audios += r
                }
            }
        }
        return DashManifest(
            isDrm, drmScheme,
            videos.sortedByDescending { it.bandwidthBps ?: 0 }, audios.sortedByDescending { it.bandwidthBps ?: 0 },
            periodCount = periods.size, isLive = isLive, subtitles = texts.distinctBy { it.url },
        )
    }

    /** Representation düzeyi öznitelikleri AdaptationSet düzeyindekileri ezer. */
    private fun attr(name: String, rep: Element?, adapt: Element?): String? =
        rep?.getAttribute(name)?.ifBlank { null } ?: adapt?.getAttribute(name)?.ifBlank { null }

    private fun expandTemplate(rep: Element?, adapt: Element?, base: String, repId: String, bandwidth: Long?, periodDuration: Double): List<HlsSegment> {
        val media = attr("media", rep, adapt) ?: error("SegmentTemplate@media yok")
        val init = attr("initialization", rep, adapt)
        val startNumber = attr("startNumber", rep, adapt)?.toLongOrNull() ?: 1L
        val timescale = attr("timescale", rep, adapt)?.toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val pto = attr("presentationTimeOffset", rep, adapt)?.toLongOrNull() ?: 0L
        val out = mutableListOf<HlsSegment>()
        var idx = 0
        if (init != null) out += HlsSegment(idx++, Urls.resolve(base, fill(init, repId, bandwidth, null, null)), 0.0)

        // rep/adapt burada SegmentTemplate öğeleridir; SegmentTimeline onların çocuğudur.
        val timeline = listOfNotNull(rep, adapt).firstNotNullOfOrNull { e -> children(e, "SegmentTimeline").firstOrNull() }
        if (timeline != null) {
            var number = startNumber
            var t = 0L
            val periodEnd = if (periodDuration > 0) pto + (periodDuration * timescale).toLong() else Long.MAX_VALUE
            val ss = children(timeline, "S")
            for ((si, s) in ss.withIndex()) {
                s.getAttribute("t").toLongOrNull()?.let { t = it }
                val d = s.getAttribute("d").toLongOrNull() ?: error("S@d yok")
                var r = s.getAttribute("r").toLongOrNull() ?: 0L
                if (r < 0) {
                    // r=-1: sonraki S'nin t'sine ya da periyot sonuna kadar tekrar.
                    val nextT = ss.getOrNull(si + 1)?.getAttribute("t")?.toLongOrNull() ?: periodEnd
                    r = if (nextT == Long.MAX_VALUE) 0 else maxOf(0L, ceil((nextT - t).toDouble() / d).toLong() - 1)
                }
                for (k in 0..r) {
                    out += HlsSegment(idx++, Urls.resolve(base, fill(media, repId, bandwidth, number, t)), d.toDouble() / timescale)
                    t += d; number++
                    if (out.size > MAX_SEGMENTS) error("Çok fazla segment")
                }
            }
        } else {
            val d = attr("duration", rep, adapt)?.toLongOrNull() ?: error("SegmentTemplate@duration yok")
            if (periodDuration <= 0) error("Periyot süresi bilinmiyor")
            val count = ceil(periodDuration * timescale / d).toLong()
            if (count > MAX_SEGMENTS) error("Çok fazla segment")
            for (k in 0 until count) {
                val segDur = minOf(d.toDouble() / timescale, periodDuration - k * d.toDouble() / timescale)
                out += HlsSegment(idx++, Urls.resolve(base, fill(media, repId, bandwidth, startNumber + k, pto + k * d)), segDur)
            }
        }
        return out
    }

    private fun expandList(list: Element, base: String): List<HlsSegment> {
        val out = mutableListOf<HlsSegment>()
        val timescale = list.getAttribute("timescale").toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val dur = list.getAttribute("duration").toLongOrNull()?.let { it.toDouble() / timescale } ?: 0.0
        var idx = 0
        children(list, "Initialization").firstOrNull()?.let { i ->
            val src = i.getAttribute("sourceURL").ifBlank { null }
            out += HlsSegment(idx++, src?.let { Urls.resolve(base, it) } ?: base, 0.0, parseRange(i.getAttribute("range")))
        }
        for (su in children(list, "SegmentURL")) {
            val m = su.getAttribute("media").ifBlank { null }
            out += HlsSegment(idx++, m?.let { Urls.resolve(base, it) } ?: base, dur, parseRange(su.getAttribute("mediaRange")))
        }
        return out
    }

    private fun parseRange(s: String?): LongRange? {
        val m = Regex("""^(\d+)-(\d+)$""").find(s?.trim() ?: return null) ?: return null
        return m.groupValues[1].toLong()..m.groupValues[2].toLong()
    }

    private val tokenRe = Regex("""\$(RepresentationID|Number|Bandwidth|Time)(%0(\d+)d)?\$|\$\$""")

    fun fill(template: String, repId: String, bandwidth: Long?, number: Long?, time: Long?): String =
        tokenRe.replace(template) { m ->
            if (m.value == "$$") return@replace "$"
            val raw: String = when (m.groupValues[1]) {
                "RepresentationID" -> repId
                "Number" -> number?.toString() ?: m.value
                "Bandwidth" -> bandwidth?.toString() ?: m.value
                "Time" -> time?.toString() ?: m.value
                else -> m.value
            }
            val width = m.groupValues[3].toIntOrNull()
            if (width != null && raw.all { it.isDigit() }) raw.padStart(width, '0') else raw
        }

    /** "PT1H2M3.5S", "P1DT2H" → saniye. */
    fun parseIsoDuration(s: String?): Double? {
        if (s.isNullOrBlank()) return null
        val m = Regex("""^P(?:(\d+(?:\.\d+)?)D)?(?:T(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?)?$""").find(s.trim()) ?: return null
        val (d, h, mi, se) = m.destructured
        return (d.toDoubleOrNull() ?: 0.0) * 86400 + (h.toDoubleOrNull() ?: 0.0) * 3600 + (mi.toDoubleOrNull() ?: 0.0) * 60 + (se.toDoubleOrNull() ?: 0.0)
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
