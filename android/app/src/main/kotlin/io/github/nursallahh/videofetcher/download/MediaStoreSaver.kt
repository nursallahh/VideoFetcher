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

    /** [subDir]: "Dizi Adı/Sezon 01" gibi alt klasör (dizileri düzenlemek için). */
    /**
     * [inDownloads]: video da İndirilenler/VideoFetcher'e konur. Android 10+ .srt dosyasını Filmler klasörüne yazmaya
     * izin vermez; altyazılı videolar .srt ile aynı klasörde dursun diye (oynatıcılar aynı adlı .srt'yi kendiliğinden açar).
     */
    suspend fun save(source: File, displayName: String, mimeType: String, treeUri: String? = null, subDir: String? = null, inDownloads: Boolean = false): SavedFile = withContext(Dispatchers.IO) {
        if (!source.isFile || source.length() == 0L) throw DownloadException(ErrorKind.Storage, "Kaydedilecek dosya bulunamadı.")
        val sub = subDir?.split('/')?.map { FileNames.sanitize(it).trim() }?.filter { it.isNotBlank() && it != "." && it != ".." }?.joinToString("/")?.ifBlank { null }
        when {
            treeUri != null -> saveToTree(Uri.parse(treeUri), source, displayName, mimeType, sub)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> saveQ(source, displayName, mimeType, sub, inDownloads)
            else -> saveLegacy(source, displayName, mimeType, sub, inDownloads)
        }
    }

    private fun kind(mime: String, inDownloads: Boolean = false) = when {
        inDownloads -> Triple(Environment.DIRECTORY_DOWNLOADS, "İndirilenler", 2)
        mime.startsWith("audio/") -> Triple(Environment.DIRECTORY_MUSIC, "Müzik", 1)
        mime.startsWith("video/") -> Triple(Environment.DIRECTORY_MOVIES, "Filmler", 0)
        else -> Triple(Environment.DIRECTORY_DOWNLOADS, "İndirilenler", 2)
    }

    private fun saveQ(source: File, displayName: String, mimeType: String, sub: String?, inDownloads: Boolean = false): SavedFile {
        val resolver = context.contentResolver
        val (dir, label, k) = kind(mimeType, inDownloads)
        val collection = when (k) {
            0 -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            1 -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/$FOLDER" + (sub?.let { "/$it" } ?: ""))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try { resolver.insert(collection, values) } catch (e: Exception) { null }
            ?: throw DownloadException(ErrorKind.Storage, "Dosya cihaza eklenemedi. Depolama alanını kontrol edin.")
        try {
            // Çekirdek düzeyinde kopya (FileChannel): büyük dosyada akış kopyasından belirgin hızlı.
            val fast = runCatching {
                resolver.openFileDescriptor(uri, "w")?.use { pfd ->
                    java.io.FileOutputStream(pfd.fileDescriptor).channel.use { out ->
                        java.io.FileInputStream(source).channel.use { inp ->
                            val size = inp.size(); var pos = 0L
                            while (pos < size) { val n = out.transferFrom(inp, pos, size - pos); if (n <= 0) break; pos += n }
                            pos == size
                        }
                    }
                } ?: false
            }.getOrDefault(false)
            if (!fast) resolver.openOutputStream(uri, "wt")?.use { out -> source.inputStream().use { it.copyTo(out, 1 shl 20) } }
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
        return SavedFile(uri, finalName, "$label/$FOLDER/" + (sub?.let { "$it/" } ?: "") + finalName)
    }

    @Suppress("DEPRECATION")
    private suspend fun saveLegacy(source: File, displayName: String, mimeType: String, sub: String?, inDownloads: Boolean = false): SavedFile {
        val (dirName, label, _) = kind(mimeType, inDownloads)
        val dir = File(Environment.getExternalStoragePublicDirectory(dirName), FOLDER + (sub?.let { "/$it" } ?: ""))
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
        return SavedFile(uri, name, "$label/$FOLDER/" + (sub?.let { "$it/" } ?: "") + name)
    }

    /** F8: Storage Access Framework klasörüne yazma. İzin geri alındıysa açık hata verir; çağıran varsayılana dönebilir. */
    private fun saveToTree(tree: Uri, source: File, displayName: String, mimeType: String, sub: String?): SavedFile {
        val resolver = context.contentResolver
        var dirId = try {
            DocumentsContract.getTreeDocumentId(tree)
        } catch (e: Exception) {
            throw DownloadException(ErrorKind.Storage, "Seçilen kayıt klasörüne erişilemiyor. Ayarlar'dan klasörü yeniden seçin.", e)
        }
        // Alt klasörleri bul ya da oluştur ("Dizi/Sezon 01"); olmazsa dosya seçilen klasörün kendisine yazılır.
        sub?.split('/')?.forEach { part -> dirId = runCatching { childDirId(tree, dirId, part) }.getOrDefault(dirId) }
        val dirDoc = DocumentsContract.buildDocumentUriUsingTree(tree, dirId)
        val existing = runCatching { listNames(tree, dirId) }.getOrDefault(emptySet())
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
        return SavedFile(doc, name, "Seçilen klasör/" + (sub?.let { "$it/" } ?: "") + name)
    }

    private fun childDirId(tree: Uri, parentId: String, name: String): String {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name && c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) return c.getString(0)
        }
        val created = DocumentsContract.createDocument(context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, parentId), DocumentsContract.Document.MIME_TYPE_DIR, name)
            ?: error("Klasör oluşturulamadı")
        return DocumentsContract.getDocumentId(created)
    }

    private fun listNames(tree: Uri, parentId: String): Set<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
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
