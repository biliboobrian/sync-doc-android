package app.syncdoc.android

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * Background sync through the platform JobScheduler (no WorkManager dependency):
 * a periodic job every 15 min, plus one-shot jobs when the app asks for it.
 */
class SyncJob : JobService() {
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        stopped = false
        thread(name = "syncdoc-sync") {
            val retry = runSync(applicationContext) { stopped }
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        return true // reschedule
    }

    companion object {
        private const val PERIODIC_ID = 1
        private const val NOW_ID = 2
        private val lock = ReentrantLock()

        fun schedule(ctx: Context) {
            val p = Prefs(ctx)
            val js = ctx.getSystemService(JobScheduler::class.java)
            if (!p.configured) { js.cancelAll(); return }
            js.schedule(
                JobInfo.Builder(PERIODIC_ID, ComponentName(ctx, SyncJob::class.java))
                    .setPeriodic(15 * 60 * 1000L)
                    .setRequiredNetworkType(if (p.wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build()
            )
        }

        /** Sync as soon as there is a network (manual or app opened: Wi-Fi rule not applied). */
        fun runNow(ctx: Context) {
            if (!Prefs(ctx).configured) return
            ctx.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(NOW_ID, ComponentName(ctx, SyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .build()
            )
        }

        fun cancelAll(ctx: Context) = ctx.getSystemService(JobScheduler::class.java).cancelAll()

        /** Runs one sync cycle. Returns true if it should be retried later. */
        fun runSync(ctx: Context, shouldStop: () -> Boolean): Boolean {
            if (!lock.tryLock()) return false // another cycle is running
            val p = Prefs(ctx)
            try {
                if (!p.configured) return false
                if (!hasStorageAccess(ctx)) {
                    p.setStatus(ctx.getString(R.string.status_need_permission), error = true)
                    return false
                }
                p.setStatus(ctx.getString(R.string.status_syncing), syncing = true)
                val state = SyncState.load(File(ctx.filesDir, "state.json"), p.server, p.folder)
                val engine = SyncEngine(
                    Api(p.server, p.token), p.root, state, Build.MODEL ?: "Android",
                    progress = { p.setStatus(it, syncing = true) }, shouldStop = shouldStop,
                )
                try {
                    engine.run()
                } finally {
                    if (engine.changedLocal.isNotEmpty()) {
                        MediaScannerConnection.scanFile(ctx, engine.changedLocal.toTypedArray(), null, null)
                    }
                    if (engine.conflicts.isNotEmpty()) notifyConflicts(ctx, engine.conflicts)
                    engine.newServerRoot?.let { notifyRootChanged(ctx, it) }
                }
                return if (engine.failures > 0) {
                    p.setStatus(ctx.getString(R.string.status_partial, engine.failures), error = true, done = true)
                    true
                } else {
                    p.setStatus(ctx.getString(R.string.status_ok), done = true)
                    false
                }
            } catch (e: SyncEngine.StoppedException) {
                p.setStatus(ctx.getString(R.string.status_paused))
                return true
            } catch (e: UnauthorizedException) {
                p.setStatus(e.message!!, error = true)
                return false
            } catch (e: IOException) {
                val msg = if (SyncEngine.isFatal(e)) ctx.getString(R.string.status_offline) else (e.message ?: "erreur")
                p.setStatus(msg, error = true)
                return true
            } catch (e: Exception) {
                android.util.Log.e(SyncEngine.TAG, "sync failed", e)
                p.setStatus(e.toString(), error = true)
                return true
            } finally {
                lock.unlock()
            }
        }

        private fun notifyRootChanged(ctx: Context, root: String) {
            ensureChannel(ctx)
            val pi = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            val text = ctx.getString(R.string.root_changed_text, root)
            val n = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_cloud)
                .setContentTitle(ctx.getString(R.string.root_changed_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(2, n) }
        }

        private fun notifyConflicts(ctx: Context, names: List<String>) {
            ensureChannel(ctx)
            val pi = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_cloud)
                .setContentTitle(ctx.getString(R.string.conflict_title))
                .setContentText(names.joinToString(", "))
                .setStyle(Notification.BigTextStyle().bigText(ctx.getString(R.string.conflict_text) + "\n" + names.joinToString("\n")))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(1, n) }
        }
    }
}
