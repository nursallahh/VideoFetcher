package io.github.nursallahh.videofetcher.library

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.nursallahh.videofetcher.download.MediaStoreSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LibraryItem(val uri: Uri, val name: String, val sizeBytes: Long, val dateAddedSec: Long, val mimeType: String, val durationMs: Long)

/**
 * Masaüstündeki `OnRefreshLibraryClick` (Videos klasöründeki son 40 mp4) karşılığı: MediaStore sorgusu.
 * API 29+ izin gerektirmez çünkü uygulama yalnızca kendi eklediği kayıtları görür;
 * uygulama yeniden kurulursa eski dosyalar listelenmeyebilir (sahiplik kaybolur).
 */
class LibraryRepository(private val context: Context) {
    /** Filmler/VideoFetcher (video) ve Müzik/VideoFetcher (F2 ses) klasörlerindeki kayıtlar, yeniden eskiye. */
    suspend fun list(limit: Int = 150): List<LibraryItem> = withContext(Dispatchers.IO) {
        val q = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val video = if (q) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val audio = if (q) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        (query(video, Environment.DIRECTORY_MOVIES, MediaStore.Video.VideoColumns.DURATION, limit) +
            query(audio, Environment.DIRECTORY_MUSIC, MediaStore.Audio.AudioColumns.DURATION, limit))
            .sortedByDescending { it.dateAddedSec }.take(limit)
    }

    private fun query(collection: Uri, dir: String, durationCol: String, limit: Int): List<LibraryItem> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.MIME_TYPE, durationCol,
        )
        val (selection, args) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" to arrayOf("$dir/${MediaStoreSaver.FOLDER}%")
        } else {
            @Suppress("DEPRECATION")
            "${MediaStore.MediaColumns.DATA} LIKE ?" to arrayOf("%/$dir/${MediaStoreSaver.FOLDER}/%")
        }
        val out = mutableListOf<LibraryItem>()
        runCatching {
            context.contentResolver.query(collection, projection, selection, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val id = c.getLong(0)
                    out += LibraryItem(ContentUris.withAppendedId(collection, id), c.getString(1) ?: "video", c.getLong(2), c.getLong(3), c.getString(4) ?: "video/mp4", c.getLong(5))
                }
            }
        }
        return out
    }

    /** true: silindi. API 30+ sahibi olunmayan dosyada SecurityException fırlar; çağıran silme isteği başlatır. */
    suspend fun delete(uri: Uri): Boolean = withContext(Dispatchers.IO) { context.contentResolver.delete(uri, null, null) > 0 }
}
