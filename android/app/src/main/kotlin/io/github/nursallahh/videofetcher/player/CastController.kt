package io.github.nursallahh.videofetcher.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import io.github.nursallahh.videofetcher.core.util.Subtitles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Cast çerçevesinin istediği ayar sınıfı: Google'ın varsayılan medya alıcısı (ek kayıt gerektirmez). */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder().setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID).build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * TV'ye yansıtma (Chromecast, Google TV ve Chromecast destekli televizyonlar).
 * Cihazlar MediaRouter ile aranır; seçilince Cast oturumu açılır ve video yüklenir:
 * - indirilen dosya telefondaki [LocalMediaServer] üzerinden,
 * - sayfadaki video doğrudan kendi adresinden (bazı siteler TV'nin isteğini reddedebilir).
 * Altyazı WebVTT olarak ayrı iz eklenir ve açık gelir.
 */
class CastController(private val context: Context) {
    data class Device(val id: String, val name: String, val description: String?)
    data class Media(val title: String, val fileUri: Uri? = null, val url: String? = null, val mime: String = "video/mp4",
                     val cues: List<Subtitles.Cue>? = null, val subtitleLang: String = "tr", val startMs: Long = 0)

    private val server = LocalMediaServer(context)
    @Suppress("DEPRECATION")
    private val cast: CastContext? = runCatching { CastContext.getSharedInstance(context) }
        .onFailure { Log.w("VideoFetcher", "Cast kullanılamıyor: ${it.javaClass.simpleName}") }.getOrNull()
    private val router: MediaRouter? = runCatching { MediaRouter.getInstance(context) }.getOrNull()
    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)).build()

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    val devices: StateFlow<List<Device>> = _devices.asStateFlow()
    private val _connected = MutableStateFlow<String?>(null)
    /** Bağlı TV'nin adı (yoksa null). */
    val connected: StateFlow<String?> = _connected.asStateFlow()
    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    val available: Boolean get() = cast != null && router != null

    private var pending: Media? = null

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) { _status.value = "Bağlanıyor…" }
        override fun onSessionStarted(session: CastSession, sessionId: String) { onConnected(session) }
        override fun onSessionStartFailed(session: CastSession, error: Int) { _status.value = "TV'ye bağlanılamadı"; _connected.value = null }
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionEnded(session: CastSession, error: Int) { _connected.value = null; _status.value = null; server.stop() }
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) { onConnected(session) }
        override fun onSessionResumeFailed(session: CastSession, error: Int) { _connected.value = null }
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }

    init {
        cast?.sessionManager?.addSessionManagerListener(sessionListener, CastSession::class.java)
        cast?.sessionManager?.currentCastSession?.let { if (it.isConnected) _connected.value = it.castDevice?.friendlyName ?: "TV" }
    }

    /** Cihaz aramayı başlatır (seçim penceresi açıkken). Ana iş parçacığında çağrılmalı. */
    fun startDiscovery() {
        router?.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        refresh()
    }

    fun stopDiscovery() { router?.removeCallback(routerCallback) }

    private fun refresh() {
        val r = router ?: return
        _devices.value = r.routes.filter { !it.isDefault && it.matchesSelector(selector) && it.isEnabled }
            .map { Device(it.id, it.name, it.description) }
    }

    /** Cihazı seçer ve [media]'yı oynatır; oturum zaten açıksa doğrudan yükler. */
    fun play(deviceId: String?, media: Media) {
        pending = media
        val session = cast?.sessionManager?.currentCastSession
        if (session != null && session.isConnected && (deviceId == null || router?.selectedRoute?.id == deviceId)) { onConnected(session); return }
        val route = router?.routes?.firstOrNull { it.id == deviceId } ?: run { _status.value = "Cihaz bulunamadı"; return }
        _status.value = "Bağlanıyor…"
        route.select()
    }

    private fun onConnected(session: CastSession) {
        _connected.value = session.castDevice?.friendlyName ?: "TV"
        val m = pending ?: run { _status.value = null; return }
        pending = null
        val url = m.url ?: m.fileUri?.let { server.serveFile(it, m.mime) }
        if (url == null) { _status.value = "Telefon ve TV aynı Wi-Fi ağında olmalı"; return }
        val tracks = mutableListOf<MediaTrack>()
        m.cues?.takeIf { it.isNotEmpty() }?.let { cues ->
            server.serveText(Subtitles.toVtt(cues))?.let { vtt ->
                tracks += MediaTrack.Builder(1, MediaTrack.TYPE_TEXT)
                    .setName(if (m.subtitleLang == "en") "English" else "Türkçe")
                    .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                    .setContentId(vtt).setContentType("text/vtt").setLanguage(m.subtitleLang)
                    .build()
            }
        }
        val meta = com.google.android.gms.cast.MediaMetadata(com.google.android.gms.cast.MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE, m.title)
        }
        val info = MediaInfo.Builder(url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(m.mime)
            .setMetadata(meta)
            .setMediaTracks(tracks)
            .build()
        val req = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).setCurrentTime(m.startMs)
            .apply { if (tracks.isNotEmpty()) setActiveTrackIds(longArrayOf(1)) }.build()
        val client = session.remoteMediaClient ?: run { _status.value = "TV yanıt vermiyor"; return }
        client.load(req)
        _status.value = "TV'de oynatılıyor"
    }

    fun togglePause() {
        val c = cast?.sessionManager?.currentCastSession?.remoteMediaClient ?: return
        if (c.isPlaying) c.pause() else c.play()
    }

    fun seekBy(deltaMs: Long) {
        val c = cast?.sessionManager?.currentCastSession?.remoteMediaClient ?: return
        c.seek(MediaSeekOptions.Builder().setPosition(maxOf(0, c.approximateStreamPosition + deltaMs)).build())
    }

    /** Yansıtmayı bitirir; TV'deki konum döner (telefonda oradan devam etmek için). */
    fun stop(): Long {
        val session = cast?.sessionManager?.currentCastSession
        val pos = session?.remoteMediaClient?.approximateStreamPosition ?: 0L
        runCatching { cast?.sessionManager?.endCurrentSession(true) }
        server.stop()
        _connected.value = null; _status.value = null
        return pos
    }
}
