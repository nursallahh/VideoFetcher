package io.github.nursallahh.videofetcher.player

import android.content.Context

/**
 * Oynatıcının küçük kayıtları (cihazda, SharedPreferences):
 * - kaldığı yer (dosya adresi → ms),
 * - izlendi işareti (%90'ı izlenen; depolama temizliğinde "İzlendi" olarak görünür),
 * - altyazı zamanlama kaydırması (dosya adresi → ms).
 */
class PlaybackStore(context: Context) {
    private val prefs = context.getSharedPreferences("playback", Context.MODE_PRIVATE)

    fun position(uri: String): Long = prefs.getLong("pos:$uri", 0L)

    /** Baştaki 5 sn ve sondaki %5 kaydedilmez: bitmiş video baştan açılır. */
    fun savePosition(uri: String, posMs: Long, durationMs: Long) {
        val e = prefs.edit()
        if (durationMs > 0 && posMs >= durationMs * 0.9) e.putBoolean("watched:$uri", true)
        if (posMs < 5_000 || (durationMs > 0 && posMs > durationMs * 0.95)) e.remove("pos:$uri") else e.putLong("pos:$uri", posMs)
        e.apply()
    }

    fun watched(uri: String): Boolean = prefs.getBoolean("watched:$uri", false)

    fun subtitleOffset(uri: String): Long = prefs.getLong("suboff:$uri", 0L)
    fun saveSubtitleOffset(uri: String, ms: Long) { prefs.edit().putLong("suboff:$uri", ms).apply() }

    fun forget(uri: String) { prefs.edit().remove("pos:$uri").remove("watched:$uri").remove("suboff:$uri").apply() }
}
