package io.github.nursallahh.videofetcher.media

import android.media.MediaExtractor
import android.media.MediaFormat
import io.github.nursallahh.videofetcher.core.pipeline.EmbeddedSubtitleReader
import io.github.nursallahh.videofetcher.core.util.Subtitles
import java.io.File
import java.nio.ByteBuffer

/**
 * İndirilen dosyanın içindeki altyazı izini okur: MP4 tx3g (mov_text), MKV SubRip, MP4 içi WebVTT.
 * Örneklerin bitiş zamanı her zaman bilinmediği için bir sonraki satırın başlangıcı (en çok 7 sn) kullanılır.
 */
class AndroidEmbeddedSubtitles : EmbeddedSubtitleReader {
    companion object { val CHAPTER_NAMES = setOf("Başlangıç", "Giriş", "Bölüm", "Jenerik", "Sahne sonu", "Önceki bölümlerde") }

    override fun read(file: File): List<Subtitles.Cue> = readTracks(file).firstOrNull()?.second.orEmpty()

    /** Her altyazı izi ayrı okunur; dil kodu MP4/MKV'deki etiketten ("tur", "eng"). */
    override fun readTracks(file: File): List<Pair<String, List<Subtitles.Cue>>> = readTracks { it.setDataSource(file.path) }

    /** Cihazdaki (MediaStore) dosya için: oynatıcı ve küçültme bunu kullanır. */
    fun readTracks(context: android.content.Context, uri: android.net.Uri): List<Pair<String, List<Subtitles.Cue>>> =
        readTracks { it.setDataSource(context, uri, null) }

    private fun readTracks(source: (MediaExtractor) -> Unit): List<Pair<String, List<Subtitles.Cue>>> {
        val found = runCatching {
            val ex = MediaExtractor()
            try {
                source(ex)
                (0 until ex.trackCount).mapNotNull { i ->
                    val f = ex.getTrackFormat(i)
                    val m = f.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (m.startsWith("text/") || m == "application/x-subrip") Triple(i, m, f.getString(MediaFormat.KEY_LANGUAGE) ?: "und") else null
                }
            } finally { ex.release() }
        }.getOrDefault(emptyList())
        // Bölüm (chapter) izi altyazı değildir: tüm satırları bölüm adıysa atlanır.
        return found.take(8).mapNotNull { (i, mime, lang) -> readTrack(source, i, mime).takeIf { it.isNotEmpty() && !it.all { c -> c.text.trim() in CHAPTER_NAMES || c.text.isBlank() } }?.let { lang to it } }
    }

    private fun readTrack(source: (MediaExtractor) -> Unit, idx: Int, mime: String): List<Subtitles.Cue> {
        val ex = MediaExtractor()
        try {
            source(ex)
            ex.selectTrack(idx)
            val buf = ByteBuffer.allocate(512 * 1024)
            val raw = mutableListOf<Pair<Long, String>>()
            while (raw.size < 20_000) {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                val bytes = ByteArray(n)
                buf.position(0); buf.limit(n); buf.get(bytes)
                val text = if (mime.contains("3gpp") && n >= 2) {
                    val len = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
                    String(bytes, 2, minOf(len, n - 2), Charsets.UTF_8)
                } else String(bytes, Charsets.UTF_8)
                raw += ex.sampleTime / 1000 to text.replace(Regex("<[^>]+>"), "").trim()
                if (!ex.advance()) break
            }
            return raw.mapIndexedNotNull { i, (start, text) ->
                if (text.isBlank()) return@mapIndexedNotNull null
                val next = raw.getOrNull(i + 1)?.first ?: (start + 3_000)
                Subtitles.Cue(start, minOf(next, start + 7_000).coerceAtLeast(start + 500), text)
            }
        } catch (_: Exception) {
            return emptyList()
        } finally {
            ex.release()
        }
    }
}
