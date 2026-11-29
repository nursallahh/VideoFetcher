package io.github.nursallahh.videofetcher

import android.app.Application
import io.github.nursallahh.videofetcher.core.net.UrlConnectionFetcher
import io.github.nursallahh.videofetcher.core.pipeline.CandidateResolver
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.download.DownloadCoordinator
import io.github.nursallahh.videofetcher.download.MediaStoreSaver
import io.github.nursallahh.videofetcher.library.LibraryRepository
import io.github.nursallahh.videofetcher.media.MediaMuxerRemuxer
import java.io.File

/** Masaüstündeki `ServiceCollectionExtensions.AddVideoFetcherCore` karşılığı: elle kurulan tekil nesneler. */
class AppGraph(app: Application) {
    val http = UrlConnectionFetcher()
    val resolver = CandidateResolver(http)
    val pipeline = DownloadPipeline(http, MediaMuxerRemuxer())
    val saver = MediaStoreSaver(app)
    val coordinator = DownloadCoordinator(app, pipeline, saver)
    val library = LibraryRepository(app)
}

class VideoFetcherApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        // Önceki oturumdan (süreç öldürülmüşse) kalan yarım iş klasörlerini temizle.
        File(cacheDir, "work").deleteRecursively()
        graph = AppGraph(this)
    }
}
