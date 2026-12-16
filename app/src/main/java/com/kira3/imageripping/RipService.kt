package com.kira3.imageripping

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.kira3.imageripping.drive.OpticalDrive
import com.kira3.imageripping.rip.ChdConverter
import com.kira3.imageripping.rip.ChdResult
import com.kira3.imageripping.rip.SavedDiscFinder
import com.kira3.imageripping.rip.ConflictStage
import com.kira3.imageripping.rip.DatStore
import com.kira3.imageripping.rip.OverwriteChoice
import com.kira3.imageripping.rip.RedumpMatch
import com.kira3.imageripping.rip.RipProgress
import com.kira3.imageripping.rip.RipResult
import com.kira3.imageripping.rip.RipSession
import com.kira3.imageripping.rip.SafOutputTarget
import com.kira3.imageripping.usb.UsbDriveConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 吸い出し・CHD変換をフォアグラウンドサービスで実行する。画面を消したり別のアプリに切り替えても止まらないように、
 * 通知を出し、CPUのスリープを防ぐ。
 */
class RipService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var converting = false
    private var lastNotified = 0L
    private val notificationManager get() = getSystemService(NotificationManager::class.java)

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (job?.isActive == true) {
                Tasks.log(t(R.string.log_drive_detached))
                job?.cancel()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager.createNotificationChannels(listOf(
            NotificationChannel(CHANNEL_PROGRESS, getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CHANNEL_DONE, getString(R.string.channel_done), NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> job?.cancel() ?: stopSelf()
            ACTION_CONVERT -> {
                val folder = IntentCompat.getParcelableExtra(intent, EXTRA_FOLDER, Uri::class.java)
                val files = IntentCompat.getParcelableArrayListExtra(intent, EXTRA_FILES, Uri::class.java)
                if (folder != null && !files.isNullOrEmpty()) {
                    start(null, folder, false, files, intent.getStringExtra(EXTRA_SUBFOLDER))
                } else if (job == null) stopSelf()
            }
            ACTION_START -> {
                val device = IntentCompat.getParcelableExtra(intent, EXTRA_DEVICE, UsbDevice::class.java)
                val folder = IntentCompat.getParcelableExtra(intent, EXTRA_FOLDER, Uri::class.java)
                val useRedumpNames = intent.getBooleanExtra(EXTRA_REDUMP_NAMES, false)
                if (device != null && folder != null) start(device, folder, useRedumpNames) else stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun start(
        device: UsbDevice?, folder: Uri, useRedumpNames: Boolean,
        files: List<Uri> = emptyList(), subfolder: String? = null,
    ) {
        if (job != null) return
        converting = device == null
        lastNotified = 0L
        val type = if (converting) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        try {
            startForeground(NOTIFICATION_PROGRESS, progressNotification(null), type)
        } catch (e: RuntimeException) {
            Tasks.log(t(R.string.log_aborted, e.message ?: e.javaClass.simpleName))
            stopSelf()
            return
        }
        if (!Tasks.begin(if (converting) Tasks.Kind.CONVERT else Tasks.Kind.RIP)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpticaRip:rip")
            .apply { acquire(WAKE_LOCK_TIMEOUT_MS) }
        if (!converting) ContextCompat.registerReceiver(
            this, detachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        job = scope.launch {
            var result: RipResult? = null
            var conversion: ChdResult? = null
            var error: String? = null
            var cancelled = false
            try {
                withContext(Dispatchers.IO) {
                    if (device == null) {
                        val finder = SavedDiscFinder(contentResolver)
                        val source = finder.fromPicked(files).copy(folder = subfolder)
                        conversion = ChdConverter(
                            finder, contentResolver, SafOutputTarget(contentResolver, folder), cacheDir,
                            Tasks::log, ::onProgress, ::confirmOverwrite,
                        ).convert(source)
                    } else {
                        UsbDriveConnection.open(getSystemService(UsbManager::class.java), device).use { connection ->
                            result = RipSession(
                                drive = OpticalDrive(connection.transport),
                                output = SafOutputTarget(contentResolver, folder),
                                log = Tasks::log,
                                onProgress = ::onProgress,
                                confirmOverwrite = ::confirmOverwrite,
                                redump = runCatching { DatStore.forApp(this@RipService).loadIndex() }.getOrNull(),
                                useRedumpNames = useRedumpNames,
                                tempDir = cacheDir,
                            ).run()
                        }
                    }
                }
                Tasks.log("")
                Tasks.log(t(R.string.log_finished))
            } catch (e: CancellationException) {
                if (conversion == null && result == null) {
                    cancelled = true
                    Tasks.log(t(R.string.log_cancelled_cleaned))
                }
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
                Tasks.log("")
                Tasks.log(t(R.string.log_aborted, error))
            } finally {
                val outcome = when {
                    converting -> null
                    result != null -> Tasks.Outcome.Success(requireNotNull(result))
                    error != null -> Tasks.Outcome.Failed(error)
                    cancelled -> Tasks.Outcome.Cancelled
                    else -> null
                }
                Tasks.end(outcome, conversion)
                finish(result, conversion, error)
            }
        }
    }

    private fun finish(result: RipResult?, conversion: ChdResult?, error: String?) {
        if (!converting) unregisterReceiver(detachReceiver)
        wakeLock?.takeIf { it.isHeld }?.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (result != null || conversion != null || error != null) {
            notificationManager.notify(NOTIFICATION_DONE, doneNotification(result, conversion, error))
        }
        job = null
        stopSelf()
    }

    private suspend fun confirmOverwrite(conflicts: List<String>, stage: ConflictStage): OverwriteChoice {
        // アプリが裏にあっても気付けるよう、通知の文言を変えておく
        notificationManager.notify(NOTIFICATION_PROGRESS, progressNotification(null, getString(R.string.waiting_for_choice)))
        return Tasks.askOverwrite(conflicts, stage)
    }

    private fun onProgress(progress: RipProgress) {
        Tasks.progress(progress)
        val now = System.currentTimeMillis()
        if (now - lastNotified < 1_000) return
        lastNotified = now
        notificationManager.notify(NOTIFICATION_PROGRESS, progressNotification(progress))
    }

    private fun progressNotification(progress: RipProgress?, message: String? = null): Notification {
        val cancel = PendingIntent.getService(
            this, 0, Intent(this, RipService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        val text = progress?.let {
            val remaining = it.remainingSeconds?.toInt()?.let { s -> t(R.string.time_left, s / 60, s % 60) } ?: ""
            "%s  %.1f%%  %s".format(it.label, it.fraction * 100, remaining)
        } ?: message ?: getString(R.string.preparing)
        return NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(if (converting) R.string.progress_chd else R.string.ripping))
            .setContentText(text)
            .setProgress(1000, ((progress?.fraction ?: 0.0) * 1000).toInt(), progress == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, getString(R.string.cancel), cancel)
            .build()
    }

    private fun doneNotification(result: RipResult?, conversion: ChdResult?, error: String?): Notification {
        val (title, text) = when {
            conversion != null -> getString(R.string.convert_done_title) to conversion.path
            converting -> getString(R.string.convert_failed) to error.orEmpty()
            result == null -> getString(R.string.rip_failed) to (error ?: "")
            else -> {
                val errors = if (result.badSectors.isEmpty()) getString(R.string.no_errors)
                else getString(R.string.bad_sectors, result.badSectors.size)
                val redump = when (val match = result.redump) {
                    is RedumpMatch.Verified -> getString(R.string.redump_verified, match.game)
                    is RedumpMatch.Partial -> getString(R.string.redump_partial)
                    RedumpMatch.NotFound -> getString(R.string.redump_not_found)
                    null -> null
                }
                getString(R.string.rip_done, result.name) to listOfNotNull(redump, errors).joinToString(" / ")
            }
        }
        return NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
    }

    private fun openAppIntent() = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    override fun onTimeout(startId: Int, fgsType: Int) {
        job?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_CONVERT = "com.kira3.imageripping.action.CONVERT"
        private const val EXTRA_FILES = "files"
        private const val EXTRA_SUBFOLDER = "subfolder"
        private const val ACTION_START = "com.kira3.imageripping.action.START_RIP"
        private const val ACTION_CANCEL = "com.kira3.imageripping.action.CANCEL_RIP"
        private const val EXTRA_DEVICE = "device"
        private const val EXTRA_FOLDER = "folder"
        private const val EXTRA_REDUMP_NAMES = "redump_names"
        private const val CHANNEL_PROGRESS = "rip_progress"
        private const val CHANNEL_DONE = "rip_done"
        private const val NOTIFICATION_PROGRESS = 1
        private const val NOTIFICATION_DONE = 2
        /** 万一処理が終わらなくても電池を使い続けないための上限。 */
        private const val WAKE_LOCK_TIMEOUT_MS = 3 * 60 * 60 * 1000L

        fun start(context: Context, device: UsbDevice, folder: Uri, useRedumpNames: Boolean) {
            val intent = Intent(context, RipService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_DEVICE, device)
                .putExtra(EXTRA_FOLDER, folder)
                .putExtra(EXTRA_REDUMP_NAMES, useRedumpNames)
            ContextCompat.startForegroundService(context, intent)
        }

        fun convert(context: Context, folder: Uri, files: List<Uri>, subfolder: String?) {
            val intent = Intent(context, RipService::class.java)
                .setAction(ACTION_CONVERT)
                .putExtra(EXTRA_FOLDER, folder)
                .putExtra(EXTRA_SUBFOLDER, subfolder)
                .putParcelableArrayListExtra(EXTRA_FILES, ArrayList(files))
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, RipService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
