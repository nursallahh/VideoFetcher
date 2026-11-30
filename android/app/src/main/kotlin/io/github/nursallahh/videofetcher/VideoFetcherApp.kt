package io.github.nursallahh.videofetcher

import android.app.Application
import io.github.nursallahh.videofetcher.core.net.RateLimiter
import io.github.nursallahh.videofetcher.core.util.MediaNamer
import io.github.nursallahh.videofetcher.core.net.ThrottledFetcher
import io.github.nursallahh.videofetcher.net.OkHttpFetcher
import io.github.nursallahh.videofetcher.data.VaultRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import io.github.nursallahh.videofetcher.core.pipeline.CandidateResolver
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.data.BrowserRepository
import io.github.nursallahh.videofetcher.data.NetworkMonitor
import io.github.nursallahh.videofetcher.data.SettingsRepository
import io.github.nursallahh.videofetcher.download.DownloadCoordinator
import io.github.nursallahh.videofetcher.download.MediaStoreSaver
import io.github.nursallahh.videofetcher.extractor.ExtractorFactory
import io.github.nursallahh.videofetcher.library.LibraryRepository
import io.github.nursallahh.videofetcher.media.AndroidEmbeddedSubtitles
import io.github.nursallahh.videofetcher.media.FallbackRemuxer
import io.github.nursallahh.videofetcher.media.Media3VideoProcessor
import io.github.nursallahh.videofetcher.media.MediaMuxerRemuxer

/** Masaüstündeki `ServiceCollectionExtensions.AddVideoFetcherCore` karşılığı: elle kurulan tekil nesneler. */
class AppGraph(app: Application) {
    /** Ayarlardaki hız sınırı; tüm indirme okumaları bundan geçer. */
    val limiter = RateLimiter()
    private val raw = OkHttpFetcher()
    val http = ThrottledFetcher(raw, limiter)
    val resolver = CandidateResolver(raw)
    val settings = SettingsRepository(app)
    val browser = BrowserRepository(app)
    val network = NetworkMonitor(app).also { it.start() }
    val extractor = ExtractorFactory.create(app)
    val media3 = Media3VideoProcessor(app)
    val pipeline = DownloadPipeline(http, FallbackRemuxer(MediaMuxerRemuxer(), media3), processor = media3, embedded = AndroidEmbeddedSubtitles(),
        speech = io.github.nursallahh.videofetcher.media.AndroidSpeechProbe(app))
    val saver = MediaStoreSaver(app)
    val coordinator = DownloadCoordinator(app, pipeline, saver, settings, network) { MediaNamer.refine(http, it) }
    val library = LibraryRepository(app)
    val vault = VaultRepository(app)
    /** TV'ye yansıtma: ilk kullanımda (ana iş parçacığında) kurulur; Google Play hizmetleri yoksa "available" false olur. */
    val cast by lazy { io.github.nursallahh.videofetcher.player.CastController(app) }
    val playback by lazy { io.github.nursallahh.videofetcher.player.PlaybackStore(app) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** Giriş/jenerik bulucu (dizi ve anime); ses çözme ağır olduğu için analizler sırayla yapılır. */
    val intro by lazy { io.github.nursallahh.videofetcher.player.IntroAnalyzer(app, http) }
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val introDispatcher = Dispatchers.IO.limitedParallelism(1)

    init {
        coordinator.onVideoSaved = { uri, name -> scope.launch(introDispatcher) { runCatching { intro.analyze(uri, name) } } }
        scope.launch { settings.settings.collect { limiter.bytesPerSecond = it.speedLimitKBps * 1024L } }
        scope.launch { settings.settings.collect { io.github.nursallahh.videofetcher.core.util.OnlineSubtitles.keys = io.github.nursallahh.videofetcher.core.util.OnlineSubtitles.Keys(it.subdlKey, it.wyzieKey) } }
    }
}

class VideoFetcherApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        // HttpURLConnection'ın bağlantı havuzu varsayılan 5 boşta bağlantı tutar; paralel indirmede (16–32 bağlantı)
        // her parça için yeni TLS el sıkışması yapılmasın diye havuz büyütülür.
        System.setProperty("http.maxConnections", "32")
        graph = AppGraph(this)
    }
}
