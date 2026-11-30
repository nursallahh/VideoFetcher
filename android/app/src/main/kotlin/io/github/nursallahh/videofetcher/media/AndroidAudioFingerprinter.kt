package io.github.nursallahh.videofetcher.media

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import io.github.nursallahh.videofetcher.core.util.AudioFingerprint
import java.nio.ByteOrder

/** Videonun bir zaman aralığındaki sesini MediaCodec ile çözüp parmak izi çıkarır (giriş/jenerik algılama). */
class AndroidAudioFingerprinter(private val context: Context) {

    fun print(uri: Uri, fromMs: Long, toMs: Long): AudioFingerprint.Print? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(context, uri, null)
            val idx = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            val fmt = ex.getTrackFormat(idx)
            ex.selectTrack(idx)
            ex.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
            c.configure(fmt, null, null, 0); c.start()
            var fp: AudioFingerprint? = null
            var isFloat = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false; var done = false; var idle = 0
            while (!done && idle < 400) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                if (!inputDone) {
                    val ii = c.dequeueInputBuffer(5_000)
                    if (ii >= 0) {
                        val n = ex.readSampleData(c.getInputBuffer(ii)!!, 0)
                        if (n < 0 || ex.sampleTime > toMs * 1000) { c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { c.queueInputBuffer(ii, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val oi = c.dequeueOutputBuffer(info, 5_000)
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = c.outputFormat
                        isFloat = Build.VERSION.SDK_INT >= 24 && of.containsKey(MediaFormat.KEY_PCM_ENCODING) && of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    oi >= 0 -> {
                        idle = 0
                        if (info.size > 0 && info.presentationTimeUs >= fromMs * 1000) {
                            if (fp == null) { val of = c.outputFormat; fp = AudioFingerprint(of.getInteger(MediaFormat.KEY_SAMPLE_RATE), of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) }
                            val ob = c.getOutputBuffer(oi)!!.order(ByteOrder.nativeOrder())
                            ob.position(info.offset); ob.limit(info.offset + info.size)
                            val shorts = if (isFloat) { val fb = ob.asFloatBuffer(); ShortArray(fb.remaining()) { (fb.get() * 32767f).toInt().coerceIn(-32768, 32767).toShort() } }
                                else { val sb = ob.asShortBuffer(); ShortArray(sb.remaining()).also { sb.get(it) } }
                            fp!!.feed(shorts, shorts.size, info.presentationTimeUs)
                        }
                        if (info.presentationTimeUs > toMs * 1000) done = true
                        c.releaseOutputBuffer(oi, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) done = true
                    }
                    else -> idle++
                }
            }
            return fp?.result()?.takeIf { it.size > 100 }
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }
            ex.release()
        }
    }

    fun durationMs(uri: Uri): Long = AndroidSpeechProbe(context).durationMs(uri)
}
