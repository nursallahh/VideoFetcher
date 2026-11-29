package io.github.nursallahh.videofetcher.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.util.FileNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume

data class SavedFile(val uri: Uri, val displayName: String, val location: String)

/**
 * Tamamlanan dosyayı kalıcı konuma taşır (masaüstündeki `Videos\VideoFetcher` karşılığı: `Movies/VideoFetcher`).
 * - API 29+: MediaStore, `IS_PENDING=1` ile yazılır; yalnızca kopya tamamlanınca görünür olur. Hata olursa kayıt silinir.
 * - API 26–28: genel Filmler klasörü + MediaScanner (WRITE_EXTERNAL_STORAGE gerekir).
 * Aynı adlı dosyanın üzerine asla yazılmaz (masaüstündeki TB-9).
 */
class MediaStoreSaver(private val context: Context) {

    suspend fun save(source: File, displayName: String, mimeType: String): SavedFile = withContext(Dispatchers.IO) {
        if (!source.isFile || source.length() == 0L) throw DownloadException(ErrorKind.Storage, "Kaydedilecek dosya bulunamadı.")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveQ(source, displayName, mimeType) else saveLegacy(source, displayName, mimeType)
    }

    private fun saveQ(source: File, displayName: String, mimeType: String): SavedFile {
        val resolver = context.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$FOLDER")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try { resolver.insert(collection, values) } catch (e: Exception) { null }
            ?: throw DownloadException(ErrorKind.Storage, "Video galeriye eklenemedi. Depolama alanını kontrol edin.")
        try {
            resolver.openOutputStream(uri, "w")?.use { out -> source.inputStream().use { it.copyTo(out, 256 * 1024) } }
                ?: throw IOException("openOutputStream null")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw storageError(e)
        }
        // MediaStore çakışmada adı kendisi değiştirir (ör. "ad (1).mp4"); gerçek adı geri oku.
        val finalName = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: displayName
        return SavedFile(uri, finalName, "Filmler/$FOLDER/$finalName")
    }

    @Suppress("DEPRECATION")
    private suspend fun saveLegacy(source: File, displayName: String, mimeType: String): SavedFile {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
        if (!dir.exists() && !dir.mkdirs()) throw DownloadException(ErrorKind.Storage, "Filmler klasörüne yazılamadı. Depolama iznini verip yeniden deneyin.")
        val name = FileNames.uniqueName(displayName) { File(dir, it).exists() }
        val target = File(dir, name)
        try {
            source.inputStream().use { input -> target.outputStream().use { input.copyTo(it, 256 * 1024) } }
        } catch (e: Exception) {
            target.delete(); throw storageError(e)
        }
        val uri = suspendCancellableCoroutine<Uri?> { cont ->
            MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf(mimeType)) { _, u -> if (cont.isActive) cont.resume(u) }
        } ?: Uri.fromFile(target)
        return SavedFile(uri, name, "Filmler/$FOLDER/$name")
    }

    private fun storageError(e: Exception): DownloadException {
        val noSpace = e.message?.contains("ENOSPC") == true || e.message?.contains("No space", ignoreCase = true) == true
        return DownloadException(ErrorKind.Storage, if (noSpace) "Cihazda yeterli boş alan yok. Yer açıp yeniden deneyin." else "Dosya kaydedilemedi (${e.javaClass.simpleName}).", e)
    }

    companion object { const val FOLDER = "VideoFetcher" }
}
