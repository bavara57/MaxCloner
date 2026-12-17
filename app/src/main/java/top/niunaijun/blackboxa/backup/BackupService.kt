package top.niunaijun.blackboxa.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.maxcloner.backup.job.Progress
import com.maxcloner.backup.job.ProgressSink
import com.maxcloner.backup.job.ThrottledProgress
import top.niunaijun.blackboxa.R
import top.niunaijun.blackboxa.view.backup.BackupActivity

/** Process-wide place where the screen and the service meet. Holds at most one running job. */
object JobHub {
    interface Listener {
        fun onProgress(job: Job, p: Progress?)
        fun onFinished(job: Job, result: JobResult)
    }

    private val lock = Any()
    private val listeners = ArrayList<Listener>()
    @Volatile var current: Job? = null
        private set
    @Volatile var lastProgress: Progress? = null
        private set
    @Volatile var lastResult: JobResult? = null
        private set
    @Volatile private var pending: Job? = null
    private var recovering = false
    @Volatile var startedAt: Long = 0
        private set

    val running: Boolean get() = current != null

    fun addListener(l: Listener) = synchronized(lock) { listeners.add(l) }
    fun removeListener(l: Listener) = synchronized(lock) { listeners.remove(l) }

    /** Queues [job] and starts the service. Returns false when another job is already running. */
    fun submit(context: Context, job: Job): Boolean {
        synchronized(lock) {
            if (current != null || pending != null || recovering) return false
            pending = job
            lastResult = null
            lastProgress = null
        }
        val i = Intent(context, BackupService::class.java)
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        return true
    }

    /**
     * Crash recovery rolls back any unfinished restore it finds on disk, so it must never run while a real
     * restore is in flight, and no job may start while it runs. Returns false when it must not run now.
     */
    fun tryBeginRecovery(): Boolean = synchronized(lock) {
        if (current != null || pending != null || recovering) false else { recovering = true; true }
    }

    fun endRecovery() = synchronized(lock) { recovering = false }

    internal fun take(): Job? = synchronized(lock) {
        val j = pending
        pending = null
        current = j
        startedAt = System.currentTimeMillis()
        j
    }

    internal fun progress(job: Job, p: Progress) {
        lastProgress = p
        val ls = synchronized(lock) { ArrayList(listeners) }
        ls.forEach { it.onProgress(job, p) }
    }

    internal fun finished(job: Job, r: JobResult) {
        job.wipe()
        lastResult = r
        current = null
        val ls = synchronized(lock) { ArrayList(listeners) }
        ls.forEach { it.onFinished(job, r) }
    }

    fun cancelCurrent() {
        current?.cancel?.cancel()
    }
}

/**
 * Runs backup / verify / restore jobs in the foreground so Android does not kill them when the user leaves
 * the screen. The job itself decides what is safe to cancel (a restore cannot be cancelled once it starts
 * swapping data in; that step takes seconds and stopping half way is the dangerous option).
 */
class BackupService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            JobHub.cancelCurrent()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, buildNotification("…", null))
        val job = JobHub.take()
        if (job == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "maxcloner:backup").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        Thread({
            val sink = ThrottledProgress(ProgressSink { p ->
                JobHub.progress(job, p)
                notify(buildNotification(job.title, p))
            }, 500)
            val result = try {
                job.run(applicationContext, sink)
            } catch (t: Throwable) {
                Jobs.fromException(job.title, t)
            }
            JobHub.finished(job, result)
            notify(buildDone(job.title, result))
            try {
                wake?.release()
            } catch (_: Exception) {
            }
            stopForeground(false)
            stopSelf()
        }, "mcb-job").start()
        return START_NOT_STICKY
    }

    private fun nm() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun notify(n: Notification) = nm().notify(NOTIF_ID, n)

    private fun builder(): Notification.Builder {
        if (Build.VERSION.SDK_INT >= 26) {
            nm().createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.bk_channel), NotificationManager.IMPORTANCE_LOW))
        }
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        val open = PendingIntent.getActivity(this, 0, Intent(this, BackupActivity::class.java), pendingFlags())
        return b.setSmallIcon(R.mipmap.ic_launcher).setContentIntent(open)
    }

    private fun pendingFlags() = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_UPDATE_CURRENT

    private fun buildNotification(title: String, p: Progress?): Notification {
        val b = builder().setContentTitle(title).setOngoing(true)
        if (p != null) {
            val pct = (p.fraction * 100).toInt()
            b.setContentText(stageText(p) + (if (p.bytesTotal > 0) " $pct%" else "")).setProgress(100, pct, p.bytesTotal <= 0)
        }
        val cancel = PendingIntent.getService(this, 1, Intent(this, BackupService::class.java).setAction(ACTION_CANCEL), pendingFlags())
        @Suppress("DEPRECATION")
        b.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.bk_cancel), cancel)
        return b.build()
    }

    private fun buildDone(title: String, r: JobResult): Notification =
        builder().setContentTitle(title).setContentText(if (r.ok) getString(R.string.bk_done) else if (r.cancelled) getString(R.string.bk_cancelled) else getString(R.string.bk_failed))
            .setOngoing(false).setAutoCancel(true).build()

    private fun stageText(p: Progress) = getString(
        when (p.stage) {
            com.maxcloner.backup.job.Stage.PREPARING -> R.string.bk_stage_preparing
            com.maxcloner.backup.job.Stage.CHECKING_SPACE -> R.string.bk_stage_space
            com.maxcloner.backup.job.Stage.SCANNING -> R.string.bk_stage_scan
            com.maxcloner.backup.job.Stage.WRITING -> R.string.bk_stage_write
            com.maxcloner.backup.job.Stage.VERIFYING -> R.string.bk_stage_verify
            com.maxcloner.backup.job.Stage.EXTRACTING -> R.string.bk_stage_extract
            com.maxcloner.backup.job.Stage.FINALIZING -> R.string.bk_stage_finalize
            com.maxcloner.backup.job.Stage.DONE -> R.string.bk_done
        },
    )

    override fun onDestroy() {
        try {
            wake?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "mcb_backup"
        private const val NOTIF_ID = 4107
        private const val ACTION_CANCEL = "com.maxcloner.app.action.CANCEL_BACKUP"
    }
}
