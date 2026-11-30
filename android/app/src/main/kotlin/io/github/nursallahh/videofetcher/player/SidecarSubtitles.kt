package io.github.nursallahh.videofetcher.player

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import io.github.nursallahh.videofetcher.core.util.OnlineSubtitles
import io.github.nursallahh.videofetcher.core.util.SubtitleLang
import io.github.nursallahh.videofetcher.core.util.Subtitles
import io.github.nursallahh.videofetcher.download.MediaStoreSaver
import java.io.File

/** Videonun yanındaki aynı adlı .srt dosyaları ("Film [1080p].tr.srt"): bulma, okuma, zamanlaması düzeltilmiş hâlini kaydetme. */
object SidecarSubtitles {
    data class Track(val label: String, val lang: String, val cues: List<Subtitles.Cue>, val fileUri: Uri? = null)

    fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    /** Videonun adıyla başlayan .srt dosyaları (uygulamanın kaydettikleri). */
    fun find(context: Context, videoUri: Uri): List<Track> {
        val base = displayName(context, videoUri)?.substringBeforeLast('.') ?: return emptyList()
        val files = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Files.getContentUri("external")
        val out = mutableListOf<Track>()
        runCatching {
            context.contentResolver.query(files, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("$base.%"), null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (!name.startsWith("$base.") || !name.endsWith(".srt", true)) continue
                    val uri = ContentUris.withAppendedId(files, c.getLong(0))
                    val lang = SubtitleLang.normalize(name.removeSuffix(".srt").substringAfterLast('.'))
                    val text = readText(context, uri, lang) ?: continue
                    val cues = Subtitles.parse(text).takeIf { it.isNotEmpty() } ?: continue
                    out += Track("${langName(lang)} (.srt)", lang, cues, uri)
                }
            }
        }
        return out
    }

    fun readText(context: Context, uri: Uri, lang: String = "tr"): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { OnlineSubtitles.decode(it.readBytes(), lang) }
    }.getOrNull()

    fun langName(lang: String) = when (lang) { "tr" -> "Türkçe"; "en" -> "İngilizce"; "und" -> "Altyazı"; else -> lang.uppercase() }

    /**
     * Zamanlaması düzeltilmiş altyazıyı kaydeder: yan dosya varsa üzerine yazılır, yoksa videonun adıyla
     * İndirilenler/VideoFetcher'e yeni .srt oluşturulur. Dönen: kaydedilen yerin açıklaması.
     */
    suspend fun save(context: Context, videoUri: Uri, track: Track, cues: List<Subtitles.Cue>): String {
        val text = Subtitles.toSrt(cues)
        track.fileUri?.let { u ->
            val ok = runCatching { context.contentResolver.openOutputStream(u, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null }.getOrDefault(false)
            if (ok) return "Altyazı dosyası güncellendi"
        }
        val base = displayName(context, videoUri)?.substringBeforeLast('.') ?: "video"
        val tmp = File(context.cacheDir, "sub_${System.currentTimeMillis()}.srt").apply { writeText(text, Charsets.UTF_8) }
        return try {
            val saved = MediaStoreSaver(context).save(tmp, "$base.${track.lang.takeIf { it != "und" } ?: "tr"}.srt", "application/x-subrip", inDownloads = true)
            "Kaydedildi: ${saved.location}"
        } finally { tmp.delete() }
    }
}
