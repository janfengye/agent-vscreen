package com.kilon.agentvscreen.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.kilon.agentvscreen.R
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.tr
import com.kilon.agentvscreen.ui.MainActivity
import com.kilon.agentvscreen.ui.mb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keeps the app alive while [Downloads] run, and shows them in the notification shade. Ends with the last one. */
class DownloadService : Service() {
    companion object {
        private const val CHANNEL = "agent_vscreen_downloads"
        private const val NOTE_ID = 7051
        private const val DONE_ID = 7052
        private const val CANCEL = "com.kilon.agentvscreen.DOWNLOAD_CANCEL"

        /** Called as the user taps, so the app is in front and may start it. Without it a download still runs while the app is open. */
        internal fun start(ctx: Context, id: String) {
            forget(ctx, id)
            runCatching { ctx.startForegroundService(Intent(ctx, DownloadService::class.java)) }.onFailure { AppLogger.warning("Downloads", "service: ${it.message}") }
        }

        /** Take back the word that [id] has ended. */
        internal fun forget(ctx: Context, id: String) { ctx.getSystemService(NotificationManager::class.java)?.cancel(id, DONE_ID) }

        /** How [item] ended, for a user who has left the app. */
        internal fun ended(ctx: Context, item: Downloads.Item, state: Downloads.State) {
            if (AppFront.visible) return
            val text = when (state) { is Downloads.State.Done -> item.done; is Downloads.State.Failed -> state.why; else -> return }
            quiet("download-ended") {
                val open = item.takeIf { state is Downloads.State.Done }?.next(ctx) ?: page(ctx, item)
                ctx.getSystemService(NotificationManager::class.java)?.notify(item.id, DONE_ID, builder(ctx, item.title, text).setAutoCancel(true)
                    .setContentIntent(PendingIntent.getActivity(ctx, DONE_ID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
            }
        }

        private fun page(ctx: Context, item: Downloads.Item?) = Intent(ctx, MainActivity::class.java)
            .apply { item?.let { putExtra(MainActivity.EXTRA_PAGE, it.page) } }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        private fun builder(ctx: Context, title: String, text: String): NotificationCompat.Builder {
            ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(NotificationChannel(CHANNEL, tr(S.download_channel), NotificationManager.IMPORTANCE_LOW))
            return NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text).setOnlyAlertOnce(true)
        }

        internal fun progress(ctx: Context, running: List<Pair<Downloads.Item, Downloads.State>>): Notification {
            val loading = running.mapNotNull { it.second as? Downloads.State.Loading }
            val got = loading.sumOf { it.got }; val total = loading.sumOf { it.total }
            val text = if (total > 0L) tr(S.update_progress, mb(got), mb(total)) else tr(S.live_connecting)
            return builder(ctx, running.joinToString(" · ") { it.first.title }.ifEmpty { tr(S.download_channel) }, text)
                .setOngoing(true).setProgress(1_000, if (total > 0L) (got * 1_000 / total).toInt() else 0, total <= 0L)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(PendingIntent.getActivity(ctx, NOTE_ID, page(ctx, running.firstOrNull()?.first), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .addAction(0, tr(S.app_picker_cancel), PendingIntent.getService(ctx, NOTE_ID, Intent(ctx, DownloadService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE))
                .build()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var last = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        last = startId
        // Owed for every start, also when nothing runs any more.
        runCatching { startForeground(NOTE_ID, progress(this, Downloads.running()), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
            .onFailure { AppLogger.warning("Downloads", "foreground: ${it.message}"); stopSelf(); return START_NOT_STICKY }
        if (intent?.action == CANCEL) Downloads.running().forEach { Downloads.cancel(it.first.id) }
        if (job?.isActive != true) job = scope.launch {
            while (true) {
                val now = Downloads.running()
                if (now.isEmpty()) break
                quiet("download-note") { getSystemService(NotificationManager::class.java)?.notify(NOTE_ID, progress(this@DownloadService, now)) }
                delay(500)
            }
            // Not when another start is on its way: that one is owed a foreground service.
            if (stopSelfResult(last)) stopForeground(STOP_FOREGROUND_REMOVE)
        }
        return START_NOT_STICKY
    }

    /** Android 15 gives such a service six hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
