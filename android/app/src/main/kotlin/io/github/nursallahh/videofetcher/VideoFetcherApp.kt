package io.github.nursallahh.videofetcher

import android.app.Application
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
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
    val http = UrlConnectionFetcher()
    val resolver = CandidateResolver(http)
    val settings = SettingsRepository(app)
    val browser = BrowserRepository(app)
    val network = NetworkMonitor(app).also { it.start() }
    val extractor = ExtractorFactory.create(app)
    val pipeline = DownloadPipeline(http, MediaMuxerRemuxer(), processor = Media3VideoProcessor(app))
    val saver = MediaStoreSaver(app)
    val coordinator = DownloadCoordinator(app, pipeline, saver, settings, network)
    val library = LibraryRepository(app)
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
