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
import androidx.media3.effect.StaticOverlaySettings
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
import androidx.media3.transformer.Composition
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
        if (effect == VideoEffect.HdrToSdr && Build.VERSION.SDK_INT < 29) {
            throw DownloadException(ErrorKind.Unsupported, "HDR → SDR dönüştürme Android 10 ve üstünde desteklenir.")
        }
        val done = CountDownLatch(1)
        val error = AtomicReference<Throwable?>(null)
        val transformerRef = AtomicReference<Transformer?>(null)

        main.post {
            try {
                val videoEffects = mutableListOf<androidx.media3.common.Effect>()
                if (effect == VideoEffect.Cinema) {
                    // ffmpeg eq=contrast=1.08:saturation=1.15 yaklaşık karşılığı
                    videoEffects += Contrast(0.08f)
                    videoEffects += HslAdjustment.Builder().adjustSaturation(15f).build()
                }
                if (!burnIn.isNullOrEmpty()) videoEffects += OverlayEffect(ImmutableList.of(SubtitleOverlay(burnIn, videoHeight(input))))
                val item = EditedMediaItem.Builder(MediaItem.fromUri(android.net.Uri.fromFile(input)))
                    .setEffects(Effects(emptyList(), videoEffects))
                    .build()
                val composition = Composition.Builder(EditedMediaItemSequence(item))
                    .apply { if (effect == VideoEffect.HdrToSdr) setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL) }
                    .build()
                val t = Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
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
            throw DownloadException(ErrorKind.Remux, "Görüntü işlenemedi: ${e.message ?: e.javaClass.simpleName}. Bu cihaz bu işlemi desteklemiyor olabilir.", e)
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
        private val settings = StaticOverlaySettings.Builder()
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
