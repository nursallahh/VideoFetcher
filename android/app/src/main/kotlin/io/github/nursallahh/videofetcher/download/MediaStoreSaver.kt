package io.github.nursallahh.videofetcher.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.util.FileNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

data class SavedFile(val uri: Uri, val displayName: String, val location: String)

/**
 * Tamamlanan dosyayı kalıcı konuma taşır.
 * - Varsayılan: video → `Movies/VideoFetcher`, ses (F2) → `Music/VideoFetcher`, altyazı (F4) → `Download/VideoFetcher`
 *   (MediaStore Movies klasörüne medya dışı tür yazmaya izin vermediği için). API 29+ `IS_PENDING=1` ile yazılır;
 *   yalnızca kopya tamamlanınca görünür olur, hata olursa kayıt silinir. API 26–28: genel klasör + MediaScanner.
 * - F8: kullanıcı bir klasör seçtiyse (SAF ağaç URI'si) her şey oraya yazılır.
 * Aynı adlı dosyanın üzerine asla yazılmaz (masaüstündeki TB-9).
 */
class MediaStoreSaver(private val context: Context) {

    suspend fun save(source: File, displayName: String, mimeType: String, treeUri: String? = null): SavedFile = withContext(Dispatchers.IO) {
        if (!source.isFile || source.length() == 0L) throw DownloadException(ErrorKind.Storage, "Kaydedilecek dosya bulunamadı.")
        when {
            treeUri != null -> saveToTree(Uri.parse(treeUri), source, displayName, mimeType)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> saveQ(source, displayName, mimeType)
            else -> saveLegacy(source, displayName, mimeType)
        }
    }

    private fun kind(mime: String) = when {
        mime.startsWith("audio/") -> Triple(Environment.DIRECTORY_MUSIC, "Müzik", 1)
        mime.startsWith("video/") -> Triple(Environment.DIRECTORY_MOVIES, "Filmler", 0)
        else -> Triple(Environment.DIRECTORY_DOWNLOADS, "İndirilenler", 2)
    }

    private fun saveQ(source: File, displayName: String, mimeType: String): SavedFile {
        val resolver = context.contentResolver
        val (dir, label, k) = kind(mimeType)
        val collection = when (k) {
            0 -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            1 -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/$FOLDER")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try { resolver.insert(collection, values) } catch (e: Exception) { null }
            ?: throw DownloadException(ErrorKind.Storage, "Dosya cihaza eklenemedi. Depolama alanını kontrol edin.")
        try {
            resolver.openOutputStream(uri, "w")?.use { out -> source.inputStream().use { it.copyTo(out, 256 * 1024) } }
                ?: throw java.io.IOException("openOutputStream null")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw storageError(e)
        }
        // MediaStore çakışmada adı kendisi değiştirir (ör. "ad (1).mp4"); gerçek adı geri oku.
        val finalName = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: displayName
        return SavedFile(uri, finalName, "$label/$FOLDER/$finalName")
    }

    @Suppress("DEPRECATION")
    private suspend fun saveLegacy(source: File, displayName: String, mimeType: String): SavedFile {
        val (dirName, label, _) = kind(mimeType)
        val dir = File(Environment.getExternalStoragePublicDirectory(dirName), FOLDER)
        if (!dir.exists() && !dir.mkdirs()) throw DownloadException(ErrorKind.Storage, "$label klasörüne yazılamadı. Depolama iznini verip yeniden deneyin.")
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
        return SavedFile(uri, name, "$label/$FOLDER/$name")
    }

    /** F8: Storage Access Framework klasörüne yazma. İzin geri alındıysa açık hata verir; çağıran varsayılana dönebilir. */
    private fun saveToTree(tree: Uri, source: File, displayName: String, mimeType: String): SavedFile {
        val resolver = context.contentResolver
        val dirDoc = try {
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        } catch (e: Exception) {
            throw DownloadException(ErrorKind.Storage, "Seçilen kayıt klasörüne erişilemiyor. Ayarlar'dan klasörü yeniden seçin.", e)
        }
        val existing = runCatching { listNames(tree) }.getOrDefault(emptySet())
        val name = FileNames.uniqueName(displayName) { it in existing }
        val doc = try { DocumentsContract.createDocument(resolver, dirDoc, mimeType, name) } catch (e: Exception) { null }
            ?: throw DownloadException(ErrorKind.Storage, "Seçilen klasöre dosya oluşturulamadı. Klasör izni kaldırılmış olabilir; Ayarlar'dan yeniden seçin.")
        try {
            resolver.openOutputStream(doc, "w")?.use { out -> source.inputStream().use { it.copyTo(out, 256 * 1024) } }
                ?: throw java.io.IOException("openOutputStream null")
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, doc) }
            throw storageError(e)
        }
        return SavedFile(doc, name, "Seçilen klasör/$name")
    }

    private fun listNames(tree: Uri): Set<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = mutableSetOf<String>()
        context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) c.getString(0)?.let(out::add)
        }
        return out
    }

    private fun storageError(e: Exception): DownloadException {
        val noSpace = e.message?.contains("ENOSPC") == true || e.message?.contains("No space", ignoreCase = true) == true
        return DownloadException(ErrorKind.Storage, if (noSpace) "Cihazda yeterli boş alan yok. Yer açıp yeniden deneyin." else "Dosya kaydedilemedi (${e.javaClass.simpleName}).", e)
    }

    companion object { const val FOLDER = "VideoFetcher" }
}
