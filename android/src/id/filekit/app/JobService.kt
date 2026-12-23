package id.filekit.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import id.filekit.app.core.jobs.JobEngine
import id.filekit.app.core.jobs.JobRecord
import id.filekit.app.core.jobs.JobState
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.JobText

/**
 * Foreground service that keeps FileKit alive while jobs run, with a progress notification
 * and a cancel action. Stops itself when the engine is idle.
 */
class JobService : Service() {

    private val listener = JobEngine.Listener { finished -> onChanged(finished) }
    private lateinit var notifications: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        JobEngine.init(this)
        notifications = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val texts = BaseActivity.wrap(this)
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, texts.getString(R.string.jobs), NotificationManager.IMPORTANCE_LOW),
            )
        }
        JobEngine.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra(EXTRA_CANCEL)?.let(JobEngine::cancel)
        val notification = buildProgress()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (JobEngine.isIdle) stopSelfNow()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        JobEngine.removeListener(listener)
        super.onDestroy()
    }

    private fun onChanged(finished: JobRecord?) {
        if (finished != null) notifyFinished(finished)
        if (JobEngine.isIdle) stopSelfNow() else notifications.notify(NOTIFICATION_ID, buildProgress())
    }

    private fun stopSelfNow() {
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()
    }

    /** Channels came with Android 8; before that a notification has a priority of its own. */
    @Suppress("DEPRECATION")
    private fun builder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)

    private fun buildProgress(): Notification {
        val texts = BaseActivity.wrap(this)
        val job = JobEngine.snapshot().firstOrNull()
        val builder = builder()
            .setSmallIcon(R.drawable.ic_tool_convert)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openJobs())
        if (job == null) return builder.setContentTitle(texts.getString(R.string.jobs)).build()

        val progress = job.progress
        val percent = ((progress?.overall ?: 0f) * 100).toInt()
        builder.setContentTitle(JobText.title(texts, job.record))
            .setContentText(
                progress?.let { texts.getString(R.string.job_progress, it.fileIndex + 1, it.fileCount, it.fileName) }
                    ?: JobText.state(texts, job.record.state),
            )
            .setProgress(100, percent, progress == null)
            .addAction(
                @Suppress("DEPRECATION") Notification.Action.Builder(0, texts.getString(R.string.cancel_job), cancelIntent(job.record.id)).build(),
            )
        return builder.build()
    }

    private fun notifyFinished(record: JobRecord) {
        if (record.state == JobState.CANCELLED) return
        val texts = BaseActivity.wrap(this)
        val text = JobText.summary(texts, record)
        notifications.notify(
            record.id.hashCode(),
            builder()
                .setSmallIcon(R.drawable.ic_tool_convert)
                .setContentTitle(JobText.title(texts, record))
                .setContentText(text.substringBefore('\n'))
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openJobs())
                .build(),
        )
    }

    private fun openJobs(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, JobsActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun cancelIntent(id: String): PendingIntent = PendingIntent.getService(
        this, id.hashCode(), Intent(this, JobService::class.java).putExtra(EXTRA_CANCEL, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private companion object {
        const val CHANNEL = "jobs"
        const val NOTIFICATION_ID = 1
        const val EXTRA_CANCEL = "cancel"
    }
}
