package io.github.nursallahh.videofetcher.player

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.util.Log
import io.github.nursallahh.videofetcher.VideoFetcherApp

/**
 * Ses koruması ve ses hafızası:
 * - Telefon sesi yüksekken (≥ %75) oynatma başlarsa ses %60'a indirilir: aniden yüksek sese maruz kalınmaz.
 * - Uygulama oynatıcısında ani yüksek seslere (patlama, reklam, müzik girişi) sınırlayıcı uygulanır.
 * - Sitelerdeki oynatıcıların ses düzeyi (oynatıcının adresine göre) hatırlanır; uygulama yeniden açılınca uygulanır.
 */
object VolumeGuard {
    private const val LOUD = 0.75
    private const val SAFE = 0.60

    private fun settings(ctx: Context) = (ctx.applicationContext as VideoFetcherApp).graph.settings.settings.value

    fun enabled(ctx: Context) = settings(ctx).volumeGuard
    fun remembers(ctx: Context) = settings(ctx).rememberSiteVolume

    /** Telefonun medya sesi yüksek mi. */
    fun systemLoud(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return am.getStreamVolume(AudioManager.STREAM_MUSIC).toDouble() / max >= LOUD
    }

    /** Ses yüksekse güvenli düzeye indirir; indirdiyse yeni yüzdeyi döndürür. */
    fun lowerIfLoud(ctx: Context): Int? {
        if (!enabled(ctx) || !systemLoud(ctx)) return null
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = Math.round(max * SAFE).toInt().coerceAtLeast(1)
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        return target * 100 / max
    }

    /**
     * Oynatıcının ses oturumuna sınırlayıcı (Android 9+): −10 dB üzerindeki ani tepeler bastırılır, genel ses
     * biraz yükseltilir; konuşmalar duyulur, patlamalar kulak tırmalamaz.
     */
    fun attachLimiter(ctx: Context, audioSessionId: Int): Any? {
        if (!enabled(ctx) || Build.VERSION.SDK_INT < 28 || audioSessionId <= 0) return null
        return try {
            val cfg = DynamicsProcessing.Config.Builder(DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                false, 0, false, 0, false, 0, true).build()
            DynamicsProcessing(0, audioSessionId, cfg).apply {
                setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1f, 80f, 10f, -10f, 3f))
                setEnabled(true)
            }
        } catch (e: Exception) {
            Log.w("VideoFetcher", "Ses sınırlayıcı açılamadı: ${e.javaClass.simpleName}")
            null
        }
    }

    fun release(effect: Any?) { runCatching { (effect as? android.media.audiofx.AudioEffect)?.release() } }

    // ---- sitelerdeki oynatıcılar

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("site_volume", Context.MODE_PRIVATE)

    /** Bu oynatıcı adresi için kayıtlı ses (0..1); yoksa son ayarlanan. */
    fun siteVolume(ctx: Context, host: String?): Float? {
        if (!remembers(ctx)) return null
        val p = prefs(ctx)
        val key = host?.lowercase()?.removePrefix("www.").orEmpty()
        val v = if (key.isNotEmpty() && p.contains(key)) p.getFloat(key, -1f) else p.getFloat("_last", -1f)
        return v.takeIf { it in 0f..1f }
    }

    fun saveSiteVolume(ctx: Context, host: String?, volume: Float) {
        if (!remembers(ctx) || volume !in 0f..1f) return
        val key = host?.lowercase()?.removePrefix("www.").orEmpty()
        prefs(ctx).edit().apply { if (key.isNotEmpty()) putFloat(key, volume); putFloat("_last", volume) }.apply()
    }
}
