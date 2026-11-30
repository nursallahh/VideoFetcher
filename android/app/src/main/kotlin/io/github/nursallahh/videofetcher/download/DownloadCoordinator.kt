package io.github.nursallahh.videofetcher.download

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.nursallahh.videofetcher.core.model.DownloadException
import io.github.nursallahh.videofetcher.core.model.DownloadOptions
import io.github.nursallahh.videofetcher.core.model.ErrorKind
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.pipeline.DownloadPipeline
import io.github.nursallahh.videofetcher.core.store.DownloadQueue
import io.github.nursallahh.videofetcher.core.store.EnqueueResult
import io.github.nursallahh.videofetcher.core.store.JobRecord
import io.github.nursallahh.videofetcher.core.util.FileNameTemplate
import io.github.nursallahh.videofetcher.core.util.MediaNamer
import io.github.nursallahh.videofetcher.core.util.Urls
import io.github.nursallahh.videofetcher.data.AtomicFiles
import io.github.nursallahh.videofetcher.data.NetworkMonitor
import io.github.nursallahh.videofetcher.data.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Uygulama ömrü boyunca yaşayan indirme yürütücüsü (masaüstündeki `_downloadQueue` + `ExecuteDownloadJobAsync`).
 * Kuyruk mantığı core'daki [DownloadQueue]'da (JVM testli); burası yürütme, kalıcılık ve Android entegrasyonu.
 *
 * - F5: sıra `filesDir/queue.json`'da; iş klasörleri `filesDir/work/{id}` (önbellek temizliğinde silinmez).
 *   Duraklatılan ya da ağ hatasıyla düşen iş, tamamlanan parçaları koruyarak kaldığı yerden devam eder.
 * - F3: ağ geri gelince ağ/zaman aşımı hatalı işler kendiliğinden yeniden sıraya girer.
 * - "Yalnızca Wi-Fi": ölçülen ağda (mobil veri) işler "Wi-Fi bekleniyor" durumunda bekler.
 * - Aynı anda en çok `AppSettings.maxConcurrent` iş (1–3); sıra kullanıcı tarafından yeniden düzenlenebilir.
 * - Zamanlanmış işler (`notBeforeMs`) zamanı gelince başlar; uygulama kapalıysa WorkManager ([ResumeWorker]) uyandırır.
 * - Uygulama arka plandayken ön plan servisi başlatılamazsa (Android 12+) iş WorkManager üzerinden sürer.
 */
class DownloadCoordinator(
    private val context: Context,
    private val pipeline: DownloadPipeline,
    private val saver: MediaStoreSaver,
    private val settings: SettingsRepository,
    private val network: NetworkMonitor,
    /** Dizi/film adını internetten doğrular (TVmaze, IMDb); ağ hatasında adı olduğu gibi döndürür. */
    private val refineName: (MediaNamer.Name) -> MediaNamer.Name = { it },
) {
    /** Video kaydedilince (giriş/jenerik analizi için); arka planda çalışacak işi başlatmalı, beklememeli. */
    @Volatile var onVideoSaved: ((android.net.Uri, String) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queueFile = File(context.filesDir, "queue.json")
    private val workRoot = File(context.filesDir, "work")
    private val queue = AtomicFiles.read(queueFile)?.let { runCatching { DownloadQueue.decode(it) }.getOrNull() } ?: DownloadQueue()
    private val _jobs = MutableStateFlow(queue.snapshot())
    val jobs: StateFlow<List<JobRecord>> = _jobs.asStateFlow()
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private val running = mutableMapOf<String, Job>()
    private val pausing = mutableSetOf<String>()
    /**
     * Süresi dolan / tek kullanımlık bağlantıyı tazeler: videonun sayfası görünmez tarayıcıda yeniden açılıp akış
     * yeniden yakalanır (ViewModel bağlar). null dönerse iş hata ile kalır.
     */
    @Volatile var relinker: (suspend (JobRecord) -> MediaCandidate?)? = null
    private val relinked = HashSet<String>()
    /** Ağ hatasıyla düşen işlerin otomatik yeniden deneme sayısı. */
    private val retries = HashMap<String, Int>()
    @Volatile private var lastPersist = 0L
    /** WorkManager işçisi süreci ayakta tutarken ön plan servisi şartı aranmaz. */
    @Volatile private var workerActive = false
    private var timer: Job? = null
    private var timerAt: Long? = null
    private val _finished = MutableSharedFlow<JobRecord>(extraBufferCapacity = 8)
    /** Biten işler (sonraki bölüm sorusu için). */
    val finished: SharedFlow<JobRecord> = _finished.asSharedFlow()

    init {
        queue.restoreAfterRestart()
        cleanupOrphans()
        publish(persist = true)
        scope.launch { for (k in kicks) schedule() }
        scope.launch {
            network.state.collect { st ->
                if (st.connected && settings.settings.value.autoRetryOnNetwork && queue.requeueNetworkFailures() > 0) publish(true)
                if (settings.settings.value.wifiOnly && !st.unmetered) pauseRunningForWifi()
                kick()
            }
        }
    }

    // ---------- Kullanıcı eylemleri ----------

    fun enqueue(
        candidate: MediaCandidate, options: DownloadOptions = DownloadOptions(), toFront: Boolean = false,
        notBeforeMs: Long? = null, pageUrl: String? = null,
    ): EnqueueResult {
        val r = queue.add(candidate, options, notBeforeMs, pageUrl)
        if (r is EnqueueResult.Added && toFront) {
            // "Şimdi indir": sıranın başına (çalışan işin hemen arkasına) taşı.
            while (true) {
                val snap = queue.snapshot()
                val i = snap.indexOfFirst { it.id == r.id }
                if (i <= 0 || snap[i - 1].state in JobRecord.RUNNING || !queue.move(r.id, -1)) break
            }
        }
        publish(true); kick()
        return r
    }

    fun pause(id: String) {
        val job = synchronized(this) { running[id]?.also { pausing += id } }
        queue.pause(id); publish(true)
        job?.cancel()
    }

    fun resume(id: String) { queue.resume(id); publish(true); kick() }
    fun retry(id: String) = resume(id)

    fun cancel(id: String) {
        val job = synchronized(this) { pausing -= id; running[id] }
        queue.cancel(id); publish(true)
        if (job != null) job.cancel() else File(workRoot, id).deleteRecursively()
    }

    fun remove(id: String) {
        if (synchronized(this) { running.containsKey(id) }) return
        File(workRoot, id).deleteRecursively()
        queue.remove(id); publish(true)
    }

    fun move(id: String, delta: Int) { if (queue.move(id, delta)) publish(true) }

    fun pauseAll() { queue.snapshot().filter { it.isActive }.forEach { pause(it.id) } }
    fun resumeAll() { queue.snapshot().filter { it.state == JobState.Paused || (it.state == JobState.Failed && it.errorKind in setOf(ErrorKind.Network, ErrorKind.Timeout)) }.forEach { queue.resume(it.id) }; publish(true); kick() }
    fun clearFinished() { queue.snapshot().filter { it.state == JobState.Cancelled || it.state == JobState.Done }.forEach { File(workRoot, it.id).deleteRecursively() }; queue.clearFinished(); publish(true) }

    /** Uygulama ön plana geldiğinde: arka planda başlatılamamış işler için (Android 12+ FGS kısıtı). */
    fun onAppForeground() = kick()

    /** Android 15 dataSync süre sınırı: çalışan iş sistem tarafından duraklatılır (parçalar korunur). */
    fun pauseForSystem(reason: String) {
        queue.snapshot().filter { it.state in JobRecord.RUNNING }.forEach { j ->
            val job = synchronized(this) { running[j.id]?.also { pausing += j.id } }
            queue.update(j.id) { it.copy(state = JobState.Paused, userPaused = true, message = reason) }
            job?.cancel()
        }
        publish(true)
    }

    // ---------- Yürütme ----------

    private fun kick() { kicks.trySend(Unit) }

    private fun pauseRunningForWifi() {
        queue.snapshot().filter { it.state in JobRecord.RUNNING }.forEach { j ->
            val job = synchronized(this) { running[j.id]?.also { pausing += j.id } }
            queue.update(j.id) { it.copy(state = JobState.Paused, userPaused = false, message = "Wi-Fi bekleniyor") }
            job?.cancel()
        }
        publish(true)
    }

    private fun schedule() {
        val st = network.state.value
        val s = settings.settings.value
        while (true) {
            val next = queue.next(onUnmeteredNetwork = st.unmetered, wifiOnly = s.wifiOnly, maxConcurrent = s.maxConcurrent) ?: break
            if (!st.connected) {
                queue.update(next.id) { it.copy(message = "Bağlantı bekleniyor") }
                ResumeWorker.whenOnline(context)
                break
            }
            if (!ensureService()) {
                queue.update(next.id) { it.copy(message = "Arka planda sürecek (ağ uygun olunca)") }
                ResumeWorker.whenOnline(context)
                break
            }
            queue.update(next.id) { it.copy(state = JobState.Preparing, message = "Hazırlanıyor", error = null, errorKind = null) }
            val worker = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { execute(next.id) }
            synchronized(this) { running[next.id] = worker }
            worker.invokeOnCompletion { synchronized(this) { running.remove(next.id) }; kick() }
            worker.start()
        }
        armTimer()
        publish(true)
    }

    /** En erken zamanlanmış iş için: uygulama açıkken coroutine, kapalıyken WorkManager. */
    private fun armTimer() {
        val at = queue.nextScheduledAt()
        if (at == timerAt) return
        timerAt = at
        timer?.cancel()
        if (at == null) { ResumeWorker.cancelScheduled(context); return }
        timer = scope.launch { kotlinx.coroutines.delay((at - System.currentTimeMillis()).coerceAtLeast(0)); timerAt = null; kick() }
        ResumeWorker.scheduleAt(context, at)
    }

    /**
     * WorkManager işçisinden çağrılır: süreç işçi sayesinde ayaktayken sıradaki işleri yürütür ve
     * sıra boşalana ya da [maxMs] dolana kadar bekler. true: iş kalmadı.
     */
    suspend fun drainFromWorker(maxMs: Long): Boolean {
        workerActive = true
        try {
            if (settings.settings.value.autoRetryOnNetwork) queue.requeueNetworkFailures()
            kick()
            val end = System.currentTimeMillis() + maxMs
            while (System.currentTimeMillis() < end) {
                kotlinx.coroutines.delay(2_000)
                val now = System.currentTimeMillis()
                val busy = queue.snapshot().any { it.state in JobRecord.RUNNING || (it.state == JobState.Queued && (it.notBeforeMs ?: 0L) <= now) }
                if (!busy) return true
            }
            return false
        } finally {
            workerActive = false
        }
    }

    private suspend fun execute(id: String) {
        val job = queue.get(id) ?: return
        val workDir = File(workRoot, id)
        try {
            // İlerleme olayları saniyede yüzlerce gelebilir (64 bağlantı × her 128 KB). Kuyruğu ve arayüzü her olayda
            // güncellemek indirme iş parçacıklarını kilitte bekletir; en çok 4 kez/sn (durum değişiminde hemen) yayınlanır.
            var lastEmit = 0L
            var lastState: JobState? = null
            val result = pipeline.run(job.candidate, workDir, { p ->
                val now = System.nanoTime()
                val stateChanged = p.state != lastState
                if (stateChanged || now - lastEmit > 250_000_000L || (p.fraction ?: 0.0) >= 1.0) {
                    lastEmit = now; lastState = p.state
                    queue.update(id) { it.copy(state = p.state, fraction = p.fraction ?: it.fraction, downloadedBytes = if (p.downloadedBytes > 0) p.downloadedBytes else it.downloadedBytes, totalBytes = p.totalBytes ?: it.totalBytes, message = p.message) }
                    publish(false)
                }
            }, job.options)
            queue.update(id) { it.copy(state = JobState.Saving, fraction = null, message = "Kaydediliyor") }
            publish(true)
            val s = settings.settings.value
            // Ad: "Dizi - S01E07 - Bölüm adı" / "Film (2010)"; diziler "Dizi/Sezon 01" klasörüne.
            val parsed = MediaNamer.parse(job.title)
            val nm = if (s.onlineNames) runCatching { refineName(parsed) }.getOrDefault(parsed) else parsed
            val title = nm.display()
            if (title != job.title) queue.update(id) { it.copy(title = title) }
            val subDir = if (s.seriesFolders) nm.folder() else null
            val base = FileNameTemplate.render(s.fileNameTemplate, title, FileNameTemplate.qualityTag(job.candidate), Urls.hostOf(job.candidate.masterUrl ?: job.candidate.url))
            val warnings = result.warnings.toMutableList()
            val withSrt = result.subtitleFile != null
            var tree = s.saveTreeUri
            val saved = try {
                saver.save(result.file, "$base.${result.extension}", result.mimeType, tree, subDir, inDownloads = withSrt)
            } catch (e: DownloadException) {
                if (tree == null) throw e
                warnings += "Seçilen klasöre yazılamadı (${e.message}); varsayılan klasöre kaydedildi."
                tree = null
                saver.save(result.file, "$base.${result.extension}", result.mimeType, null, subDir, inDownloads = withSrt)
            }
            result.subtitleFile?.let { srt ->
                // Altyazı videoyla aynı klasöre, videonun gerçek adıyla (çakışmada eklenen "(1)" dahil) kaydedilir.
                val videoBase = saved.displayName.substringBeforeLast('.')
                runCatching { saver.save(srt, "$videoBase.${result.subtitleLanguage ?: "tr"}.srt", "application/x-subrip", tree, subDir, inDownloads = true) }
                    .onFailure { warnings += "Altyazı dosyası kaydedilemedi." }
            }
            queue.update(id) {
                it.copy(state = JobState.Done, fraction = 1.0, message = "Tamamlandı", warnings = warnings,
                    savedUri = saved.uri.toString(), savedLocation = saved.location, mimeType = result.mimeType, totalBytes = result.file.length())
            }
            workDir.deleteRecursively()
            if (result.mimeType.startsWith("video")) runCatching { onVideoSaved?.invoke(saved.uri, saved.displayName) }
            queue.get(id)?.let { _finished.tryEmit(it) }
            synchronized(retries) { retries.remove(id) }
        } catch (e: CancellationException) {
            val pause = synchronized(this) { pausing.remove(id) }
            if (pause) {
                queue.update(id) { if (it.state == JobState.Paused) it else it.copy(state = JobState.Paused, userPaused = true, message = "Duraklatıldı") }
            } else {
                queue.update(id) { it.copy(state = JobState.Cancelled, fraction = null, message = "İptal edildi") }
                workDir.deleteRecursively()
            }
        } catch (e: DownloadException) {
            Log.w(TAG, "İş $id başarısız: ${e.kind} ${Urls.redact(job.candidate.url)}")
            val expired = e.kind == ErrorKind.NotFound || e.httpCode in setOf(401, 403, 410)
            val rl = relinker
            if (expired && rl != null && job.pageUrl != null && synchronized(relinked) { relinked.add(id) }) {
                queue.update(id) { it.copy(state = JobState.Preparing, message = "Bağlantının süresi dolmuş; sayfa yeniden açılıp video tazeleniyor…") }
                publish(false)
                scope.launch {
                    val fresh = runCatching { rl(job) }.getOrNull()
                    if (fresh != null) {
                        workDir.deleteRecursively()
                        queue.update(id) {
                            it.copy(candidate = fresh.copy(title = it.candidate.title, subtitles = (it.candidate.subtitles + fresh.subtitles).distinctBy { t -> t.url }),
                                state = JobState.Queued, error = null, errorKind = null, message = "Bağlantı tazelendi, yeniden başlıyor")
                        }
                    } else {
                        queue.update(id) { it.copy(state = JobState.Failed, error = (e.message ?: "") + " Sayfa yeniden açıldı ama video yeniden yakalanamadı; sayfayı açıp videoyu oynatın, sonra tekrar indirin.", errorKind = e.kind, message = "Hata") }
                    }
                    publish(true); kick()
                }
                return
            }
            queue.update(id) { it.copy(state = JobState.Failed, error = e.message, errorKind = e.kind, message = "Hata") }
            if (e.kind in setOf(ErrorKind.Network, ErrorKind.Timeout) && settings.settings.value.autoRetryOnNetwork) {
                // İnternet varken düşen iş (CDN anlık hatası) kullanıcıya bırakılmaz: 10 sn sonra kaldığı yerden, en çok 5 kez.
                val n = synchronized(retries) { (retries[id] ?: 0) + 1 }.also { synchronized(retries) { retries[id] = it } }
                if (network.state.value.connected && n <= 5) {
                    queue.update(id) { it.copy(message = "Yeniden deneniyor ($n/5)…") }
                    scope.launch {
                        kotlinx.coroutines.delay(10_000L * n)
                        queue.update(id) { if (it.state == JobState.Failed) it.copy(state = JobState.Queued, error = null, errorKind = null, message = "Kaldığı yerden devam ediyor") else it }
                        publish(true); kick()
                    }
                } else ResumeWorker.whenOnline(context)
            }
            if (!job.options.resumable || e.kind !in setOf(ErrorKind.Network, ErrorKind.Timeout, ErrorKind.Http)) workDir.deleteRecursively()
        } catch (e: Throwable) {
            Log.w(TAG, "İş $id beklenmeyen hata: ${e.javaClass.simpleName}")
            queue.update(id) { it.copy(state = JobState.Failed, error = "Beklenmeyen bir hata oluştu (${e.javaClass.simpleName}). Yeniden deneyin.", errorKind = null, message = "Hata") }
        } finally {
            publish(true)
        }
    }

    /** true: ön plan servisi çalışıyor ya da başlatıldı. Android 12+ arka plandan başlatma kısıtında false. */
    private fun ensureService(): Boolean = if (workerActive) true else try {
        ContextCompat.startForegroundService(context, DownloadService.intent(context)); true
    } catch (e: Exception) {
        val fgsDenied = Build.VERSION.SDK_INT >= 31 && e.javaClass.simpleName == "ForegroundServiceStartNotAllowedException"
        Log.w(TAG, "Ön plan servisi başlatılamadı: ${e.javaClass.simpleName}")
        if (!fgsDenied) throw e
        false
    }

    private fun cleanupOrphans() {
        val ids = queue.snapshot().filter { it.state !in setOf(JobState.Done, JobState.Cancelled) }.map { it.id }.toSet()
        workRoot.listFiles()?.filter { it.name !in ids }?.forEach { it.deleteRecursively() }
        File(context.cacheDir, "work").deleteRecursively() // v0.1'den kalan geçici klasör
    }

    private fun publish(persist: Boolean) {
        _jobs.value = queue.snapshot()
        val now = System.currentTimeMillis()
        if (persist || now - lastPersist > 2000) {
            lastPersist = now
            runCatching { AtomicFiles.write(queueFile, queue.encode()) }
        }
    }

    companion object { private const val TAG = "VideoFetcher" }
}
