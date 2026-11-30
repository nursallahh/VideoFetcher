package io.github.nursallahh.videofetcher.core.pipeline

import io.github.nursallahh.videofetcher.core.model.MediaCandidate

/**
 * F11: masaüstündeki `YtDlpExtractorBridge` karşılığı. Yalnızca "full" flavor'da gerçek uygulaması var
 * (youtubedl-android); "lite" flavor'da [available] false döner. Dönen adaylar normal indirme hattından geçer
 * (doğrudan dosya ya da HLS), böylece devam ettirme, kırpma ve kayıt davranışı aynı kalır.
 */
interface ExternalExtractor {
    val available: Boolean
    val name: String
    suspend fun extract(pageUrl: String, headers: Map<String, String> = emptyMap()): List<MediaCandidate>
}

object NoExternalExtractor : ExternalExtractor {
    override val available = false
    override val name = "—"
    override suspend fun extract(pageUrl: String, headers: Map<String, String>): List<MediaCandidate> = emptyList()
}
