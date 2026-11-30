package io.github.nursallahh.videofetcher.media

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import io.github.nursallahh.videofetcher.core.pipeline.SpeechProbe
import io.github.nursallahh.videofetcher.core.util.SubtitleSync
import java.io.File
import java.nio.ByteOrder

/**
 * Otomatik altyazı eşitleme için videonun sesinden konuşma işareti çıkarır.
 * Tüm film çözülmez: %20, %50 ve %80'den kısa bölümler (önce 45'er sn ≈ 2–4 sn çözme; gerekirse 2'şer dk).
 * Üç bölüm, sabit kaymayı da kare hızı farkından doğan kaymayı da ayırt etmeye yeter.
 */
class AndroidSpeechProbe(private val context: Context) : SpeechProbe {
    override fun windows(file: File, spanMs: Long): List<SubtitleSync.Window> = windows(spanMs) { it.setDataSource(file.path) }
    override fun durationMs(file: File): Long = duration { it.setDataSource(file.path) }

    fun windows(uri: Uri, spanMs: Long = 45_000): List<SubtitleSync.Window> = windows(spanMs) { it.setDataSource(context, uri, null) }
    fun durationMs(uri: Uri): Long = duration { it.setDataSource(context, uri, null) }

    private fun duration(source: (MediaExtractor) -> Unit): Long {
        val ex = MediaExtractor()
        return try {
            source(ex)
            (0 until ex.trackCount).maxOfOrNull { i -> ex.getTrackFormat(i).let { f -> if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) / 1000 else 0L } } ?: 0L
        } catch (_: Exception) { 0L } finally { ex.release() }
    }

    private fun windows(spanMs: Long, source: (MediaExtractor) -> Unit): List<SubtitleSync.Window> {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            source(ex)
            val idx = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return emptyList()
            val fmt = ex.getTrackFormat(idx)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val durationMs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) / 1000 else 0L
            ex.selectTrack(idx)
            val spans: List<Pair<Long, Long>> = when {
                durationMs <= 0 -> listOf(0L to spanMs * 3)
                durationMs <= spanMs * 4 -> listOf(0L to durationMs)
                else -> listOf(0.2, 0.5, 0.8).map { p -> val c = (durationMs * p).toLong(); (c - spanMs / 2) to (c + spanMs / 2) }
            }
            val c = MediaCodec.createDecoderByType(mime).also { codec = it }
            c.configure(fmt, null, null, 0)
            c.start()
            var meter: SubtitleSync.SpeechMeter? = null
            var isFloat = false
            val info = MediaCodec.BufferInfo()
            for ((from, to) in spans) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                ex.seekTo(from * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                c.flush()
                var inputDone = false
                var outPastEnd = false
                var idle = 0
                while (!outPastEnd && idle < 200) {
                    if (!inputDone) {
                        val ii = c.dequeueInputBuffer(5_000)
                        if (ii >= 0) {
                            val buf = c.getInputBuffer(ii)!!
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0 || ex.sampleTime > to * 1000) {
                                c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                            } else {
                                c.queueInputBuffer(ii, 0, n, ex.sampleTime, 0); ex.advance()
                            }
                        }
                    }
                    val oi = c.dequeueOutputBuffer(info, 5_000)
                    when {
                        oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = c.outputFormat
                            isFloat = Build.VERSION.SDK_INT >= 24 && of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                            meter = meter ?: SubtitleSync.SpeechMeter(of.getInteger(MediaFormat.KEY_SAMPLE_RATE), of.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                        }
                        oi >= 0 -> {
                            idle = 0
                            if (info.size > 0) {
                                if (meter == null) {
                                    val of = c.outputFormat
                                    meter = SubtitleSync.SpeechMeter(of.getInteger(MediaFormat.KEY_SAMPLE_RATE), of.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                                }
                                val ob = c.getOutputBuffer(oi)!!.order(ByteOrder.nativeOrder())
                                ob.position(info.offset); ob.limit(info.offset + info.size)
                                val shorts = if (isFloat) {
                                    val fb = ob.asFloatBuffer(); ShortArray(fb.remaining()) { (fb.get() * 32767f).toInt().coerceIn(-32768, 32767).toShort() }
                                } else {
                                    val sb = ob.asShortBuffer(); ShortArray(sb.remaining()).also { sb.get(it) }
                                }
                                if (info.presentationTimeUs >= from * 1000) meter!!.feed(shorts, shorts.size, info.presentationTimeUs)
                                if (info.presentationTimeUs > to * 1000) outPastEnd = true
                            }
                            c.releaseOutputBuffer(oi, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outPastEnd = true
                        }
                        else -> idle++
                    }
                }
            }
            val m = meter ?: return emptyList()
            return spans.mapNotNull { (from, to) -> m.window(from.coerceAtLeast(0), to) }
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }
            ex.release()
        }
    }
}
