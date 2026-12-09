package dev.seo1.sd2drive.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.seo1.sd2drive.MainActivity
import dev.seo1.sd2drive.R
import dev.seo1.sd2drive.container
import dev.seo1.sd2drive.data.api.Job
import dev.seo1.sd2drive.data.repo.PiEvent
import dev.seo1.sd2drive.ui.components.formatBytes
import kotlinx.coroutines.Job as CoJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 업로드 중에만 도는 포그라운드 서비스 (앱 명세 §6).
 * 백그라운드에서도 SSE 연결을 유지해 진행률 알림을 갱신하고, 끝나면 결과 알림 1개를 남기고 멈춘다.
 * Android 15+ 의 dataSync 시간 제한에 걸리면 onTimeout 에서 "앱을 열어서 확인" 알림을 남기고 멈춘다.
 */
class UploadService : LifecycleService() {
    private var watcher: CoJob? = null
    private var finishedPosted = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        ensureChannels(this)
        val n = progressNotification(getString(R.string.notif_uploading), null, 0, 0)
        ServiceCompat.startForeground(
            this, NOTIF_PROGRESS, n,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        if (watcher?.isActive != true) watcher = lifecycleScope.launch { watch() }
        return START_NOT_STICKY
    }

    private suspend fun watch() {
        val repo = container.repo
        val store = container.store
        repo.setHoldBackground(true)
        // 결과 이벤트
        lifecycleScope.launch {
            repo.events.collect { ev ->
                if (ev is PiEvent.JobFinished) finish(ev.job)
            }
        }
        var seenUploading = false
        val startedAt = System.currentTimeMillis()
        var lastUpdate = 0L
        repo.live.collect { live ->
            if (live.uploading) {
                seenUploading = true
                val now = System.currentTimeMillis()
                if (now - lastUpdate >= 1_000 && store.notifyProgress.first()) {
                    lastUpdate = now
                    val p = live.progress
                    val pct = ((p?.fraction ?: 0f) * 100).toInt()
                    val text = p?.let {
                        getString(R.string.notif_progress_text, it.files_done, it.files_total, formatBytes(it.bytes_done), formatBytes(it.bytes_total))
                    }
                    notify(NOTIF_PROGRESS, progressNotification(getString(R.string.notif_uploading_pct, pct), text, 100, pct))
                }
            } else if (seenUploading || System.currentTimeMillis() - startedAt > 15_000) {
                // 업로드가 끝났거나(이벤트를 놓친 경우 포함) 시작되지 않음
                delay(1_500)
                if (!repo.live.value.uploading) {
                    val last = repo.live.value.lastJob
                    if (seenUploading && last != null) finish(last) else stop()
                }
            }
        }
    }

    private suspend fun finish(job: Job) {
        if (finishedPosted) return
        finishedPosted = true
        if (container.store.notifyDone.first()) {
            val title = getString(
                when (job.status) {
                    "done" -> R.string.notif_done
                    "partial" -> R.string.notif_partial
                    "cancelled" -> R.string.notif_cancelled
                    else -> R.string.notif_failed
                },
            )
            val text = job.error?.message
                ?: getString(R.string.notif_result_text, job.card_label ?: job.device_id, job.files_done, job.files_total, formatBytes(job.bytes_done))
            notify(NOTIF_RESULT, resultNotification(title, text))
        }
        stop()
    }

    private fun stop() {
        container.repo.setHoldBackground(false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+: dataSync 하루 6시간 제한
        notify(NOTIF_RESULT, resultNotification(getString(R.string.notif_timeout_title), getString(R.string.notif_timeout_text)))
        stop()
    }

    override fun onDestroy() {
        container.repo.setHoldBackground(false)
        super.onDestroy()
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(title: String, text: String?, max: Int, progress: Int): Notification =
        NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(max, progress, max == 0)
            .setContentIntent(contentIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun resultNotification(title: String, text: String): Notification =
        NotificationCompat.Builder(this, CH_RESULT)
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()

    private fun notify(id: Int, n: Notification) {
        if (NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            try {
                NotificationManagerCompat.from(this).notify(id, n)
            } catch (_: SecurityException) {
            }
        }
    }

    companion object {
        const val CH_PROGRESS = "upload_progress"
        const val CH_RESULT = "upload_result"
        const val NOTIF_PROGRESS = 1
        const val NOTIF_RESULT = 2

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, UploadService::class.java)) }
        }

        fun ensureChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CH_PROGRESS, context.getString(R.string.ch_progress), NotificationManager.IMPORTANCE_LOW),
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_RESULT, context.getString(R.string.ch_result), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
    }
}
