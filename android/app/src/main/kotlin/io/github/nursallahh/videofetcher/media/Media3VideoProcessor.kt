package io.github.nursallahh.videofetcher.media

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.TextureOverlay
import androidx.media3.effect.TextOverlay
import com.google.common.collect.ImmutableList
import android.graphics.Color as AndroidColor
import android.media.MediaMetadataRetriever
import android.text.SpannableString
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import io.github.nursallahh.videofetcher.core.util.Subtitles
import io.github.nursallahh.videofetcher.core.model.TimeRange
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.VideoEncoderSettings
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.VideoEffect
import io.github.nursallahh.videofetcher.core.pipeline.VideoProcessor
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * F12: masaüstündeki ffmpeg HDR→SDR (`zscale/tonemap`) ve "sinema iyileştirme" (`eq/unsharp`) karşılığı.
 * Media3 Transformer ile H.264'e yeniden kodlar. Transformer bir Looper iş parçacığında çalışmak zorunda olduğu için
 * ana iş parçacığında başlatılır, çağıran (IO) iş parçacığı sonucu bekler. İptal: iş parçacığı kesilirse dışa aktarım iptal edilir.
 *
 * HDR→SDR yalnızca API 29+ ve OpenGL ton eşlemeyi destekleyen cihazlarda çalışır; aksi halde açık bir hata döner.
 */
@OptIn(UnstableApi::class)
class Media3VideoProcessor(private val context: Context) : VideoProcessor {
    private val main = Handler(Looper.getMainLooper())

    override fun process(input: File, output: File, effect: VideoEffect, progress: (Double) -> Unit, burnIn: List<Subtitles.Cue>?) {
        if (effect == VideoEffect.None && burnIn.isNullOrEmpty()) { input.copyTo(output, overwrite = true); return }
        if (effect == VideoEffect.Shrink) {
            try { shrink(android.net.Uri.fromFile(input), output, progress, burnIn) }
            catch (e: DownloadException) {
                // İndirirken: küçültme yer kazandırmayacaksa video olduğu gibi kaydedilir (iş başarısız sayılmaz).
                if (e.kind != ErrorKind.Unsupported) throw e
                android.util.Log.i("VideoFetcher", "Küçültme atlandı: ${e.message}")
                input.copyTo(output, overwrite = true)
            }
            return
        }
        if (effect == VideoEffect.HdrToSdr && Build.VERSION.SDK_INT < 29) {
            throw DownloadException(ErrorKind.Unsupported, "HDR → SDR dönüştürme Android 10 ve üstünde desteklenir.")
        }
        export(output, progress, "Görüntü işlenemedi", MimeTypes.VIDEO_H264) {
            val videoEffects = mutableListOf<androidx.media3.common.Effect>()
            if (effect == VideoEffect.Cinema) {
                // ffmpeg eq=contrast=1.08:saturation=1.15 yaklaşık karşılığı
                videoEffects += Contrast(0.08f)
                videoEffects += HslAdjustment.Builder().adjustSaturation(15f).build()
            }
            if (!burnIn.isNullOrEmpty()) videoEffects += OverlayEffect(ImmutableList.of<TextureOverlay>(SubtitleOverlay(burnIn, videoHeight(input))))
            val item = EditedMediaItem.Builder(MediaItem.fromUri(android.net.Uri.fromFile(input)))
                .setEffects(Effects(emptyList(), videoEffects))
                .build()
            Composition.Builder(EditedMediaItemSequence(item))
                .apply { if (effect == VideoEffect.HdrToSdr) setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL) }
                .build()
        }
    }

    /**
     * MediaMuxer'ın başaramadığı dosyalar için MP4'e kap dönüştürme (ör. zaman damgası sıfırlanan TS, MP3 sesli TS).
     * Efekt olmadığı için Media3 görüntüyü yeniden kodlamadan taşır; MP4'e uymayan ses (MP3 vb.) AAC'ye çevrilir.
     * [audio] doluysa ayrı ses dosyası ikinci iz olarak eklenir.
     */
    fun transmux(video: File, audio: File?, output: File, trim: TimeRange?, progress: (Double) -> Unit = {}) {
        export(output, progress, "MP4'e dönüştürülemedi", null) {
            fun item(f: File, clip: Boolean) = MediaItem.Builder().setUri(android.net.Uri.fromFile(f)).apply {
                if (clip && trim != null) setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs((trim.startSeconds * 1000).toLong())
                        .apply { trim.endSeconds?.let { setEndPositionMs((it * 1000).toLong()) } }
                        .build(),
                )
            }.build()
            val videoSeq = EditedMediaItemSequence(EditedMediaItem.Builder(item(video, true)).setRemoveAudio(audio != null).build())
            if (audio == null) Composition.Builder(videoSeq).build()
            else Composition.Builder(listOf(videoSeq, EditedMediaItemSequence(EditedMediaItem.Builder(item(audio, true)).build()))).build()
        }
    }

    /** Transformer ana iş parçacığında çalışır; çağıran (IO) iş parçacığı bitişi bekler, kesilirse dışa aktarım iptal edilir. */
    private fun export(output: File, progress: (Double) -> Unit, errorPrefix: String, videoMime: String?, bitrate: Int? = null, build: () -> Composition) {
        val done = CountDownLatch(1)
        val error = AtomicReference<Throwable?>(null)
        val transformerRef = AtomicReference<Transformer?>(null)
        main.post {
            try {
                val composition = build()
                val t = Transformer.Builder(context)
                    .apply { if (videoMime != null) setVideoMimeType(videoMime) }
                    .apply {
                        if (bitrate != null) setEncoderFactory(
                            DefaultEncoderFactory.Builder(context)
                                .setRequestedVideoEncoderSettings(
                                    VideoEncoderSettings.Builder().setBitrate(bitrate)
                                        // Bazı kodlayıcılar varsayılan "sabit kalite" kipinde bit hızını yok sayıyor: değişken bit hızı istenir.
                                        .setBitrateMode(android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR).build(),
                                )
                                .setEnableFallback(true)
                                .build(),
                        )
                    }
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) { done.countDown() }
                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            error.set(exportException); done.countDown()
                        }
                    })
                    .build()
                transformerRef.set(t)
                t.start(composition, output.path)
                pollProgress(t, progress, done)
            } catch (e: Throwable) {
                error.set(e); done.countDown()
            }
        }
        try {
            while (!done.await(250, TimeUnit.MILLISECONDS)) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
            }
        } catch (e: InterruptedException) {
            main.post { runCatching { transformerRef.get()?.cancel() } }
            output.delete()
            throw e
        }
        error.get()?.let { e ->
            output.delete()
            throw DownloadException(ErrorKind.Remux, "$errorPrefix: ${e.message ?: e.javaClass.simpleName}. Bu cihaz bu işlemi desteklemiyor olabilir.", e)
        }
    }

    /**
     * "Küçült": H.265 (HEVC) ile yeniden kodlar; ses olduğu gibi kalır. Hedef bit hızı kaynağın ~%40'ı (alt sınır
     * çözünürlüğe göre: 1080p 2 Mbps, 720p 1,2 Mbps…), böylece 5,5 GB'lık 2 saatlik film ~2 GB olur ve görüntü
     * gözle neredeyse aynı kalır. Cihazda H.265 kodlayıcı yoksa H.264 ile ~%60'a indirilir.
     */
    fun shrink(input: android.net.Uri, output: File, progress: (Double) -> Unit, burnIn: List<Subtitles.Cue>? = null) {
        val (durationMs, height, size) = runCatching {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(context, input)
                Triple(
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 720,
                    runCatching { context.contentResolver.openFileDescriptor(input, "r")?.use { it.statSize } }.getOrNull() ?: 0L,
                )
            } finally { r.release() }
        }.getOrDefault(Triple(0L, 720, 0L))
        val hevc = runCatching { androidx.media3.transformer.EncoderUtil.getSupportedEncoders(MimeTypes.VIDEO_H265).isNotEmpty() }.getOrDefault(false)
        val totalBps = runCatching {
            val r = MediaMetadataRetriever()
            try { r.setDataSource(context, input); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() } finally { r.release() }
        }.getOrNull()
        val target = when (val d = io.github.nursallahh.videofetcher.core.util.ShrinkPlan.decide(size, durationMs, height, hevc, totalBps)) {
            is io.github.nursallahh.videofetcher.core.util.ShrinkPlan.Decision.Skip -> throw DownloadException(ErrorKind.Unsupported, d.reason)
            is io.github.nursallahh.videofetcher.core.util.ShrinkPlan.Decision.Go -> d.plan.videoBps
        }
        export(output, progress, "Küçültülemedi", if (hevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264, target.toInt()) {
            val effects = mutableListOf<androidx.media3.common.Effect>()
            if (!burnIn.isNullOrEmpty()) effects += OverlayEffect(ImmutableList.of<TextureOverlay>(SubtitleOverlay(burnIn, height)))
            Composition.Builder(EditedMediaItemSequence(EditedMediaItem.Builder(MediaItem.fromUri(input)).setEffects(Effects(emptyList(), effects)).build())).build()
        }
        // Kodlayıcı hedefi tutturamadıysa (bazı cihazlar bit hızını yok sayar) büyük dosya kaydedilmez.
        if (size > 0 && output.length() >= size * 0.92) {
            output.delete()
            throw DownloadException(ErrorKind.Unsupported, "Küçültme yer kazandırmadı (bu cihazın kodlayıcısı hedef boyutu tutturamadı); orijinal olduğu gibi kaldı.")
        }
    }

    private fun videoHeight(f: File): Int = runCatching {
        val r = MediaMetadataRetriever()
        try { r.setDataSource(f.path); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() } finally { r.release() }
    }.getOrNull() ?: 720

    /**
     * Altyazıyı görüntünün alt ortasına yakar: beyaz yazı, yarı saydam siyah zemin. Boş metin bitmap oluşturamadığı için
     * altyazı olmayan anlarda tek boşluk döner.
     */
    private class SubtitleOverlay(private val cues: List<Subtitles.Cue>, height: Int) : TextOverlay() {
        private val sizePx = maxOf(22, height / 16)
        private val settings = OverlaySettings.Builder()
            .setOverlayFrameAnchor(0f, -1f)
            .setBackgroundFrameAnchor(0f, -0.88f)
            .build()

        override fun getText(presentationTimeUs: Long): SpannableString {
            val ms = presentationTimeUs / 1000
            val text = cues.firstOrNull { ms in it.startMs until it.endMs }?.text?.replace(Regex("<[^>]+>"), "")?.trim().orEmpty()
            val s = SpannableString(if (text.isEmpty()) " " else " $text ")
            val end = s.length
            s.setSpan(ForegroundColorSpan(AndroidColor.WHITE), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (text.isNotEmpty()) s.setSpan(BackgroundColorSpan(0xAA000000.toInt()), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(AbsoluteSizeSpan(sizePx), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return s
        }

        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings
    }

    private fun pollProgress(t: Transformer, progress: (Double) -> Unit, done: CountDownLatch) {
        val holder = ProgressHolder()
        val tick = object : Runnable {
            override fun run() {
                if (done.count == 0L) return
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) progress(holder.progress / 100.0)
                main.postDelayed(this, 500)
            }
        }
        main.postDelayed(tick, 500)
    }
}
