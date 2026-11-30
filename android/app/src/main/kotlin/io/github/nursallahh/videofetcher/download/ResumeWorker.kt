package io.github.nursallahh.videofetcher.download

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.nursallahh.videofetcher.MainActivity
import io.github.nursallahh.videofetcher.R
import io.github.nursallahh.videofetcher.VideoFetcherApp
import java.util.concurrent.TimeUnit

/**
 * Uygulama kapalıyken indirmeyi sürdürür:
 * - ağ geri geldiğinde (bağlantı koptuğu için duran ya da arka planda başlatılamayan işler),
 * - zamanlanmış bir indirmenin saati geldiğinde.
 *
 * Mümkünse ön plan bildirimiyle (uzun süreli iş) çalışır; Android 12+ bunu arka planda reddederse
 * WorkManager'ın kendi süresi (~10 dk) içinde ilerler ve kalan iş için kendini yeniden kurar.
 * İndirmeler kaldığı yerden devam ettiği için yarıda kesilmek veri kaybettirmez.
 */
class ResumeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val graph = (applicationContext as VideoFetcherApp).graph
        val foreground = runCatching { setForeground(getForegroundInfo()) }.isSuccess
        val drained = graph.coordinator.drainFromWorker(if (foreground) 6 * 60 * 60_000L else 9 * 60_000L)
        if (!drained) whenOnline(applicationContext, replace = true)
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        DownloadService.ensureChannel(applicationContext)
        val open = PendingIntent.getActivity(
            applicationContext, 0, Intent(applicationContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(applicationContext, DownloadService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("İndirmeler sürüyor")
            .setContentText("Uygulama kapalıyken kaldığı yerden devam ediyor")
            .setOngoing(true).setSilent(true).setContentIntent(open)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIF_ID, n)
    }

    companion object {
        private const val NOTIF_ID = 1003
        private const val ONLINE = "vf-resume-online"
        private const val SCHEDULED = "vf-resume-scheduled"
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Ağ bağlıyken (hemen ya da bağlantı gelince) bir kez çalışır. */
        fun whenOnline(context: Context, replace: Boolean = false) {
            val req = OneTimeWorkRequestBuilder<ResumeWorker>().setConstraints(online).build()
            runCatching { WorkManager.getInstance(context).enqueueUniqueWork(ONLINE, if (replace) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP, req) }
        }

        /** En erken zamanlanmış indirmenin saatinde. */
        fun scheduleAt(context: Context, atMs: Long) {
            val delay = (atMs - System.currentTimeMillis()).coerceAtLeast(0)
            val req = OneTimeWorkRequestBuilder<ResumeWorker>().setConstraints(online).setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
            runCatching { WorkManager.getInstance(context).enqueueUniqueWork(SCHEDULED, ExistingWorkPolicy.REPLACE, req) }
        }

        fun cancelScheduled(context: Context) { runCatching { WorkManager.getInstance(context).cancelUniqueWork(SCHEDULED) } }
    }
}
