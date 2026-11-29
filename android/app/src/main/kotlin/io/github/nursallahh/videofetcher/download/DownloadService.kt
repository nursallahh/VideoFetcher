package io.github.nursallahh.videofetcher.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.github.nursallahh.videofetcher.MainActivity
import io.github.nursallahh.videofetcher.R
import io.github.nursallahh.videofetcher.VideoFetcherApp
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.util.Format
import kotlinx.coroutines.launch

/**
 * İndirme sürerken süreci ayakta tutan ön plan servisi (foregroundServiceType=dataSync).
 * Kuyrukta etkin iş kalmayınca kendini durdurur. Android 15'in dataSync süre sınırına ulaşılırsa
 * [onTimeout] etkin işleri "zaman aşımı" ile iptal eder; başarısız iş asla tamamlandı görünmez.
 */
class DownloadService : LifecycleService() {
    private val coordinator get() = (application as VideoFetcherApp).graph.coordinator
    private var observing = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_CANCEL_ALL) { coordinator.cancelAll("İptal edildi"); return START_NOT_STICKY }
        ensureChannel(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildProgressNotification(null, null, "Hazırlanıyor", 0), type)
        if (!observing) {
            observing = true
            lifecycleScope.launch {
                coordinator.jobs.collect { jobs ->
                    val active = jobs.filter { it.isActive }
                    val current = active.lastOrNull { it.state != JobState.Queued } ?: active.lastOrNull()
                    if (current == null) {
                        jobs.firstOrNull()?.let { postFinished(it) }
                        ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        val text = buildString {
                            append(current.message.ifBlank { "İndiriliyor" })
                            current.fraction?.let { append(" • %").append((it * 100).toInt()) }
                            if (current.downloadedBytes > 0) append(" • ").append(Format.bytes(current.downloadedBytes))
                        }
                        notify(buildProgressNotification(current.title, current.fraction, text, active.size - 1))
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        coordinator.cancelAll("Android arka plan süre sınırına ulaşıldı. İndirmeyi yeniden başlatın.")
        stopSelf()
    }

    private fun notify(n: Notification) = post(NOTIF_ID, n)

    /** Android 13+ bildirim izni reddedildiyse sessizce atlanır; indirme yine sürer. */
    private fun post(id: Int, n: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        runCatching { NotificationManagerCompat.from(this).notify(id, n) }
    }

    private fun contentIntent() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun buildProgressNotification(title: String?, fraction: Double?, text: String, queued: Int): Notification {
        val cancel = PendingIntent.getService(this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL_ALL), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title ?: "VideoFetcher")
            .setContentText(if (queued > 0) "$text • sırada $queued" else text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentIntent())
            .setProgress(100, ((fraction ?: 0.0) * 100).toInt(), fraction == null)
            .addAction(0, "Tümünü iptal et", cancel)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun postFinished(job: DownloadJob) {
        val (title, text) = when (job.state) {
            JobState.Done -> "İndirildi" to (job.savedLocation ?: job.title)
            JobState.Failed -> "İndirilemedi" to (job.error ?: job.title)
            JobState.Cancelled -> return
            else -> return
        }
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("$title: ${job.title}")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()
        post(DONE_NOTIF_ID, n)
    }

    companion object {
        const val CHANNEL_ID = "downloads"
        private const val NOTIF_ID = 1001
        private const val DONE_NOTIF_ID = 1002
        private const val ACTION_CANCEL_ALL = "io.github.nursallahh.videofetcher.CANCEL_ALL"

        fun intent(context: Context) = Intent(context, DownloadService::class.java)

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, context.getString(R.string.channel_downloads), NotificationManager.IMPORTANCE_LOW).apply {
                    description = context.getString(R.string.channel_downloads_desc)
                })
            }
        }
    }
}
