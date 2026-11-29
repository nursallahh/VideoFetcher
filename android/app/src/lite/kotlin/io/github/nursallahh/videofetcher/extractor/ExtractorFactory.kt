package io.github.nursallahh.videofetcher.extractor

import android.content.Context
import io.github.nursallahh.videofetcher.core.pipeline.ExternalExtractor
import io.github.nursallahh.videofetcher.core.pipeline.NoExternalExtractor

/** "lite" flavor: yt-dlp yok (MIT lisansı korunur, APK küçük kalır). */
object ExtractorFactory {
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context): ExternalExtractor = NoExternalExtractor
}
