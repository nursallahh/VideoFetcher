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
import io.github.nursallahh.videofetcher.core.store.JobRecord
import io.github.nursallahh.videofetcher.core.util.Format
import kotlinx.coroutines.launch

/**
 * İndirme sürerken süreci ayakta tutan ön plan servisi (foregroundServiceType=dataSync).
 * Kuyrukta etkin iş kalmayınca kendini durdurur. Android 15'in dataSync süre sınırına ulaşılırsa
 * [onTimeout] çalışan işi parçalarını koruyarak duraklatır (F5); başarısız iş asla tamamlandı görünmez.
 */
class DownloadService : LifecycleService() {
    private val coordinator get() = (application as VideoFetcherApp).graph.coordinator
    private var observing = false
    private var lastNotify = 0L
    private var wake: android.os.PowerManager.WakeLock? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null

    /**
     * Telefon bilgisayardan farklı olarak ekran kapanınca / uygulama arka plandayken Wi-Fi'yi güç tasarrufuna alır
     * (hız 100 Mbps'den birkaç yüz KB/s'ye düşer) ve işlemciyi uyutur. İndirme sürerken ikisi de kilitlenir.
     */
    private fun holdLocks() {
        if (wake == null) runCatching {
            wake = (getSystemService(POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "VideoFetcher:download").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        }
        if (wifi == null) runCatching {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifi = wm.createWifiLock(mode, "VideoFetcher:download").apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
        runCatching { wake?.takeIf { it.isHeld }?.release() }; wake = null
        runCatching { wifi?.takeIf { it.isHeld }?.release() }; wifi = null
    }

    override fun onDestroy() { releaseLocks(); super.onDestroy() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_PAUSE_ALL) { coordinator.pauseAll(); return START_NOT_STICKY }
        ensureChannel(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildProgressNotification(null, null, "Hazırlanıyor", 0), type)
        holdLocks()
        if (!observing) {
            observing = true
            lifecycleScope.launch {
                coordinator.jobs.collect { jobs ->
                    val active = jobs.filter { it.isActive }
                    val current = active.firstOrNull { it.state in JobRecord.RUNNING }
                    if (current == null) {
                        jobs.filter { it.state == JobState.Done || it.state == JobState.Failed }.maxByOrNull { it.createdAtMs }?.let { postFinished(it) }
                        releaseLocks()
                        ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        // Bildirim en çok saniyede bir güncellenir (sistem sık güncellemeleri zaten yok sayar).
                        val now = System.currentTimeMillis()
                        if (now - lastNotify < 1_000) return@collect
                        lastNotify = now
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
        coordinator.pauseForSystem("Android arka plan süre sınırı: duraklatıldı, sürdürmek için dokunun")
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
        val cancel = PendingIntent.getService(this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_PAUSE_ALL), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title ?: "VideoFetcher")
            .setContentText(if (queued > 0) "$text • sırada $queued" else text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentIntent())
            .setProgress(100, ((fraction ?: 0.0) * 100).toInt(), fraction == null)
            .addAction(0, "Tümünü duraklat", cancel)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private var lastFinishedPosted: String? = null

    private fun postFinished(job: JobRecord) {
        if (lastFinishedPosted == job.id + job.state) return
        lastFinishedPosted = job.id + job.state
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
        private const val ACTION_PAUSE_ALL = "io.github.nursallahh.videofetcher.PAUSE_ALL"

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
