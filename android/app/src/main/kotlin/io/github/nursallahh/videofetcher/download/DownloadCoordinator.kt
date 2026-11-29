package io.github.nursallahh.videofetcher.download

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.core.util.FileNames
import io.github.nursallahh.videofetcher.core.util.Ids
import io.github.nursallahh.videofetcher.core.util.Relevance
import io.github.nursallahh.videofetcher.core.util.Urls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DownloadJob(
    val id: String,
    val candidate: MediaCandidate,
    val title: String,
    val qualityLabel: String,
    val state: JobState,
    val fraction: Double? = null,
    val downloadedBytes: Long = 0,
    val totalBytes: Long? = null,
    val message: String = "",
    val error: String? = null,
    val warnings: List<String> = emptyList(),
    val savedUri: Uri? = null,
    val savedLocation: String? = null,
    val mimeType: String? = null,
) {
    val isActive get() = state in setOf(JobState.Queued, JobState.Preparing, JobState.Downloading, JobState.Merging, JobState.Saving)
}

sealed interface EnqueueResult {
    data class Added(val id: String) : EnqueueResult
    data object Duplicate : EnqueueResult
}

/**
 * Uygulama ömrü boyunca yaşayan indirme yürütücüsü. Masaüstündeki `_downloadQueue` + `ExecuteDownloadJobAsync`
 * karşılığı, ama özyinelemeli çağrı yerine tek bir sıralı tüketici (TB-11). Durum, ekran döndürme ve
 * activity yeniden oluşturulmasından bağımsızdır; süreç [DownloadService] ile ön planda tutulur.
 */
class DownloadCoordinator(
    private val context: Context,
    private val pipeline: DownloadPipeline,
    private val saver: MediaStoreSaver,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _jobs = MutableStateFlow<List<DownloadJob>>(emptyList())
    val jobs: StateFlow<List<DownloadJob>> = _jobs.asStateFlow()
    private val queue = Channel<String>(Channel.UNLIMITED)
    private val running = mutableMapOf<String, Job>()

    init {
        scope.launch { for (id in queue) runJob(id) }
    }

    @Synchronized
    fun enqueue(candidate: MediaCandidate): EnqueueResult {
        // Art arda basma: aynı akış zaten sırada ya da iniyorsa yeniden eklenmez.
        if (_jobs.value.any { it.isActive && it.candidate.url == candidate.url }) return EnqueueResult.Duplicate
        val id = Ids.short()
        val label = Relevance.qualityLabel(candidate.resolution, candidate.url, candidate.protocol.name)
        _jobs.update { listOf(DownloadJob(id, candidate, candidate.title, label, JobState.Queued, message = "Sırada")) + it }
        queue.trySend(id)
        ContextCompat.startForegroundService(context, DownloadService.intent(context))
        return EnqueueResult.Added(id)
    }

    fun cancel(id: String) {
        val job = synchronized(this) { running[id] }
        if (job != null) job.cancel() else edit(id) { if (it.state == JobState.Queued) it.copy(state = JobState.Cancelled, message = "İptal edildi") else it }
    }

    fun cancelAll(reason: String) {
        _jobs.value.filter { it.state == JobState.Queued }.forEach { j -> edit(j.id) { it.copy(state = JobState.Cancelled, message = reason) } }
        synchronized(this) { running.values.toList() }.forEach { it.cancel() }
    }

    fun retry(id: String) {
        val old = _jobs.value.firstOrNull { it.id == id } ?: return
        _jobs.update { list -> list.filterNot { it.id == id } }
        enqueue(old.candidate)
    }

    fun dismiss(id: String) = _jobs.update { list -> list.filterNot { it.id == id && !it.isActive } }

    private fun edit(id: String, f: (DownloadJob) -> DownloadJob) = _jobs.update { list -> list.map { if (it.id == id) f(it) else it } }

    private suspend fun runJob(id: String) {
        val job = _jobs.value.firstOrNull { it.id == id } ?: return
        if (job.state != JobState.Queued) return
        val workDir = File(context.cacheDir, "work/$id")
        val worker = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var lastEmit = 0L
            try {
                edit(id) { it.copy(state = JobState.Preparing, message = "Hazırlanıyor") }
                val result = pipeline.run(job.candidate, workDir) { p ->
                    val now = System.currentTimeMillis()
                    if (now - lastEmit < 150 && p.fraction != 1.0) return@run // UI'yı boğmamak için ~7 güncelleme/sn
                    lastEmit = now
                    edit(id) { it.copy(state = p.state, fraction = p.fraction, downloadedBytes = p.downloadedBytes, totalBytes = p.totalBytes, message = p.message) }
                }
                edit(id) { it.copy(state = JobState.Saving, fraction = null, message = "Galeriye kaydediliyor") }
                val name = FileNames.buildOutputName(job.title, job.candidate.resolution.ifBlank { "Video" }, SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date()), result.extension)
                val saved = saver.save(result.file, name, result.mimeType)
                edit(id) {
                    it.copy(state = JobState.Done, fraction = 1.0, message = "Tamamlandı", warnings = result.warnings,
                        savedUri = saved.uri, savedLocation = saved.location, mimeType = result.mimeType, totalBytes = result.file.length())
                }
            } catch (e: CancellationException) {
                edit(id) { it.copy(state = JobState.Cancelled, fraction = null, message = "İptal edildi") }
            } catch (e: DownloadException) {
                Log.w(TAG, "İş $id başarısız: ${e.kind} ${Urls.redact(job.candidate.url)}")
                edit(id) { it.copy(state = JobState.Failed, fraction = null, error = e.message, message = "Hata") }
            } catch (e: Throwable) {
                Log.w(TAG, "İş $id beklenmeyen hata: ${e.javaClass.simpleName}")
                edit(id) { it.copy(state = JobState.Failed, fraction = null, error = "Beklenmeyen bir hata oluştu (${e.javaClass.simpleName}). Yeniden deneyin.", message = "Hata") }
            } finally {
                workDir.deleteRecursively()
            }
        }
        synchronized(this) { running[id] = worker }
        worker.start()
        worker.join()
        synchronized(this) { running.remove(id) }
    }

    companion object { private const val TAG = "VideoFetcher" }
}
