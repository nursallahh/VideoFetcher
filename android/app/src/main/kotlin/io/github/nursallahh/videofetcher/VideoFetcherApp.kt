package io.github.nursallahh.videofetcher

import android.app.Application
import io.github.nursallahh.videofetcher.core.net.RateLimiter
import io.github.nursallahh.videofetcher.core.net.ThrottledFetcher
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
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
import io.github.nursallahh.videofetcher.media.Media3VideoProcessor
import io.github.nursallahh.videofetcher.media.MediaMuxerRemuxer

/** Masaüstündeki `ServiceCollectionExtensions.AddVideoFetcherCore` karşılığı: elle kurulan tekil nesneler. */
class AppGraph(app: Application) {
    /** Ayarlardaki hız sınırı; tüm indirme okumaları bundan geçer. */
    val limiter = RateLimiter()
    private val raw = UrlConnectionFetcher()
    val http = ThrottledFetcher(raw, limiter)
    val resolver = CandidateResolver(raw)
    val settings = SettingsRepository(app)
    val browser = BrowserRepository(app)
    val network = NetworkMonitor(app).also { it.start() }
    val extractor = ExtractorFactory.create(app)
    val pipeline = DownloadPipeline(http, MediaMuxerRemuxer(), processor = Media3VideoProcessor(app))
    val saver = MediaStoreSaver(app)
    val coordinator = DownloadCoordinator(app, pipeline, saver, settings, network)
    val library = LibraryRepository(app)
    val vault = VaultRepository(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        scope.launch { settings.settings.collect { limiter.bytesPerSecond = it.speedLimitKBps * 1024L } }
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
