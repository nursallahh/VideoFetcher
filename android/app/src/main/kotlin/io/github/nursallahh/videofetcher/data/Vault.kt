package io.github.nursallahh.videofetcher.data

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.FileProvider
import io.github.nursallahh.videofetcher.core.util.Ids
import io.github.nursallahh.videofetcher.core.util.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class VaultItem(val id: String, val name: String, val mimeType: String, val sizeBytes: Long, val addedMs: Long)

/**
 * Şifreli kasa: dosyalar uygulamanın özel klasöründe AES-256-GCM ile şifreli durur. Anahtar Android Keystore'da
 * üretilir ve cihazdan çıkarılamaz. Kasaya erişim arayüzde parmak izi / ekran kilidi ile açılır.
 *
 * Biçim (`.vfv`): "VFV1", ardından parçalar: [uzunluk:int][iv:12][şifreli+etiket]. İlk parça meta veridir
 * (ad, tür, boyut — adlar da şifreli), sonrakiler 1 MiB'lik içerik parçaları. Her parça ayrı doğrulanır.
 */
class VaultRepository(private val context: Context) {
    private val dir = File(context.filesDir, "vault").apply { mkdirs() }
    private val openDir = File(context.cacheDir, "vault_open")

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun writeChunk(out: DataOutputStream, key: SecretKey, data: ByteArray, len: Int) {
        val c = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key) }
        val enc = c.doFinal(data, 0, len)
        out.writeInt(enc.size); out.write(c.iv); out.write(enc)
    }

    private fun readChunk(inp: DataInputStream, key: SecretKey): ByteArray? {
        val n = try { inp.readInt() } catch (_: EOFException) { return null }
        require(n in 16..(CHUNK + 64)) { "Bozuk kasa dosyası" }
        val iv = ByteArray(12).also { inp.readFully(it) }
        val enc = ByteArray(n).also { inp.readFully(it) }
        return Cipher.getInstance(TRANSFORM).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv)) }.doFinal(enc)
    }

    private fun meta(f: File, key: SecretKey): VaultItem? = runCatching {
        DataInputStream(f.inputStream().buffered()).use { inp ->
            val magic = ByteArray(4).also { inp.readFully(it) }
            require(String(magic) == MAGIC)
            val m = Json.decode(String(readChunk(inp, key)!!)) as Map<*, *>
            VaultItem(f.nameWithoutExtension, m["name"] as String, m["mime"] as String, (m["size"] as Number).toLong(), (m["added"] as Number).toLong())
        }
    }.getOrNull()

    suspend fun list(): List<VaultItem> = withContext(Dispatchers.IO) {
        val k = key()
        dir.listFiles { f -> f.extension == "vfv" }.orEmpty().mapNotNull { meta(it, k) }.sortedByDescending { it.addedMs }
    }

    /** [source] içeriğini şifreleyip kasaya ekler. Kaynağı silmek çağıranın işidir (izin gerektirebilir). */
    suspend fun add(source: Uri, name: String, mime: String): VaultItem = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(source) ?: error("Dosya açılamadı")
        input.use { add(it, name, mime) }
    }

    private fun add(input: InputStream, name: String, mime: String): VaultItem {
        val k = key()
        val id = Ids.short()
        val tmp = File(dir, "$id.part")
        var size = 0L
        DataOutputStream(tmp.outputStream().buffered()).use { out ->
            out.write(MAGIC.toByteArray())
            val now = System.currentTimeMillis()
            // Boyut başta bilinmiyor: meta parçası sonda yeniden yazılamayacağı için önce içerik geçici olarak, sonra birleştirilir.
            val body = File(dir, "$id.body")
            DataOutputStream(body.outputStream().buffered()).use { b ->
                val buf = ByteArray(CHUNK)
                while (true) {
                    var filled = 0
                    while (filled < CHUNK) { val r = input.read(buf, filled, CHUNK - filled); if (r < 0) break; filled += r }
                    if (filled == 0) break
                    writeChunk(b, k, buf, filled); size += filled
                    if (filled < CHUNK) break
                }
            }
            val metaBytes = Json.encode(mapOf("name" to name, "mime" to mime, "size" to size, "added" to now)).toByteArray()
            writeChunk(out, k, metaBytes, metaBytes.size)
            body.inputStream().use { it.copyTo(out) }
            body.delete()
        }
        val f = File(dir, "$id.vfv")
        if (!tmp.renameTo(f)) { tmp.delete(); error("Kasaya yazılamadı") }
        return VaultItem(id, name, mime, size, System.currentTimeMillis())
    }

    /** Oynatmak için geçici olarak çözer; uygulama arka plana geçince [clearOpened] ile silinir. */
    suspend fun openForViewing(item: VaultItem): Uri = withContext(Dispatchers.IO) {
        openDir.mkdirs()
        val out = File(openDir, item.name.replace(Regex("""[\\/:*?"<>|]"""), "_"))
        decryptTo(item, out)
        FileProvider.getUriForFile(context, "${context.packageName}.files", out)
    }

    suspend fun decryptTo(item: VaultItem, out: File) = withContext(Dispatchers.IO) {
        val k = key()
        DataInputStream(File(dir, "${item.id}.vfv").inputStream().buffered()).use { inp ->
            inp.readFully(ByteArray(4)); readChunk(inp, k) // meta
            out.outputStream().buffered().use { o -> while (true) { val c = readChunk(inp, k) ?: break; o.write(c) } }
        }
    }

    suspend fun delete(item: VaultItem) = withContext(Dispatchers.IO) { File(dir, "${item.id}.vfv").delete() }

    fun clearOpened() { openDir.deleteRecursively() }

    private companion object {
        const val ALIAS = "videofetcher_vault"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val MAGIC = "VFV1"
        const val CHUNK = 1 shl 20
    }
}
