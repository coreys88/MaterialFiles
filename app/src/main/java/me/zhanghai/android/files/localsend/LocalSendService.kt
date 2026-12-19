/*
 * Files+: keeps a LocalSend transfer running and visible while the app is in the background.
 */

package me.zhanghai.android.files.localsend

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.NotificationIds
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.app.notificationManager
import me.zhanghai.android.files.compat.stopForegroundCompat
import me.zhanghai.android.files.util.NotificationChannelTemplate
import me.zhanghai.android.files.util.NotificationTemplate
import me.zhanghai.android.files.util.WakeWifiLock
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.valueCompat

val localSendNotificationTemplate =
    NotificationTemplate(
        NotificationChannelTemplate(
            "local_send",
            R.string.local_send_title,
            NotificationManagerCompat.IMPORTANCE_LOW,
            showBadge = false
        ),
        colorRes = R.color.color_primary,
        smallIcon = R.drawable.notification_icon,
        ongoing = true,
        onlyAlertOnce = true,
        category = NotificationCompat.CATEGORY_PROGRESS,
        priority = NotificationCompat.PRIORITY_LOW
    )

class LocalSendService : Service() {
    private lateinit var wakeWifiLock: WakeWifiLock
    private var isStarted = false

    private val observer = Observer<LocalSendManager.State> { onStateChanged(it) }

    override fun onCreate() {
        super.onCreate()

        wakeWifiLock = WakeWifiLock(LocalSendService::class.java.simpleName)
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            LocalSendManager.cancelTransfer()
        }
        startForeground(
            NotificationIds.LOCAL_SEND,
            createNotification(LocalSendManager.stateLiveData.valueCompat.transfer)
        )
        wakeWifiLock.isAcquired = true
        if (!isStarted) {
            isStarted = true
            LocalSendManager.stateLiveData.observeForever(observer)
        } else {
            onStateChanged(LocalSendManager.stateLiveData.valueCompat)
        }
        return START_NOT_STICKY
    }

    private fun onStateChanged(state: LocalSendManager.State) {
        val transfer = state.transfer
        if (transfer?.isActive == true) {
            notificationManager.notify(NotificationIds.LOCAL_SEND, createNotification(transfer))
            return
        }
        stopForegroundCompat(ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()

        LocalSendManager.stateLiveData.removeObserver(observer)
        wakeWifiLock.isAcquired = false
    }

    private fun createNotification(transfer: LocalSendManager.Transfer?): Notification {
        val contentIntent = LocalSendActivity::class.createIntent()
            .putExtra(LocalSendActivity.EXTRA_SEND, transfer?.isSending == true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val builder = localSendNotificationTemplate.createBuilder(this)
            .setContentTitle(getString(R.string.local_send_title))
            .setContentIntent(
                PendingIntent.getActivity(
                    this, LocalSendActivity::class.hashCode(), contentIntent, flags
                )
            )
            .addAction(
                R.drawable.stop_icon_white_24dp, getString(android.R.string.cancel),
                PendingIntent.getService(
                    this, LocalSendService::class.hashCode(),
                    LocalSendService::class.createIntent().setAction(ACTION_CANCEL), flags
                )
            )
        if (transfer != null) {
            builder.setContentTitle(transfer.getTitle(this))
                .setContentText(transfer.fileName)
                .setProgress(
                    1000, transfer.permille, transfer.status != LocalSendManager.Status.RUNNING
                )
        }
        return builder.build()
    }

    companion object {
        private const val ACTION_CANCEL = "cancel"

        fun start() {
            try {
                ContextCompat.startForegroundService(
                    application, LocalSendService::class.createIntent()
                )
            } catch (e: IllegalStateException) {
                // Not allowed from the background; the transfer runs as long as the app does.
                e.printStackTrace()
            }
        }
    }
}
