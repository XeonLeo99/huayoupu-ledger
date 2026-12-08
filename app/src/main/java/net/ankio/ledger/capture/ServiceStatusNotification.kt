package net.ankio.ledger.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import net.ankio.ledger.R
import net.ankio.ledger.ledger
import net.ankio.ledger.ui.MainActivity

/**
 * Persistent low-priority status notification shown while background capture/notification services
 * are active and the user has enabled the status-bar running indicator.
 */
object ServiceStatusNotification {
    internal const val CHANNEL_ID = "service_running_status"
    internal const val NOTIFICATION_ID = 4702

    fun sync(context: Context) {
        val app = runCatching { context.ledger }.getOrNull() ?: return
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        if (!app.channels.statusNotification() || !manager.areNotificationsEnabled()) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        val accessibilityConnected = ScreenCaptureService.current != null
        val notificationRunning = PaymentNotificationService.connected &&
            app.channels.enabled(ChannelSettings.Channel.NOTIFICATION) &&
            app.channels.permitted(ChannelSettings.Channel.NOTIFICATION)
        if (!accessibilityConnected && !notificationRunning) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        publish(app, accessibilityConnected, notificationRunning)
    }

    internal fun publish(
        context: Context,
        accessibilityConnected: Boolean,
        notificationRunning: Boolean,
    ): Boolean {
        val app = runCatching { context.ledger }.getOrNull() ?: return false
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val channel = ensureChannel(app, manager)
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) {
            manager.cancel(NOTIFICATION_ID)
            return false
        }
        val activeModes = buildList {
            if (accessibilityConnected && app.channels.automaticEnabled()) add("支付自动识别")
            if (accessibilityConnected && app.channels.enabled(ChannelSettings.Channel.OCR)) add("摇一摇")
            if (notificationRunning) add("通知识别")
        }
        val title = if (accessibilityConnected) "花有谱 · 记账服务运行中" else "花有谱 · 通知监听运行中"
        val subtitle = if (activeModes.isNotEmpty()) {
            "已启用：${activeModes.joinToString(" / ")} · 点击返回应用"
        } else {
            "无障碍服务已连接 · 点击返回应用"
        }
        val intent = Intent(app, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val notification = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.huayoupu_notification_small)
            .setColor(app.getColor(R.color.huayoupu_coral))
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(
                PendingIntent.getActivity(
                    app,
                    NOTIFICATION_ID,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setLocalOnly(true)
            .build()
        return runCatching { manager.notify(NOTIFICATION_ID, notification); true }.getOrDefault(false)
    }

    private fun ensureChannel(context: Context, manager: NotificationManager): NotificationChannel {
        manager.getNotificationChannel(CHANNEL_ID)?.let { return it }
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "后台运行状态图标", NotificationManager.IMPORTANCE_LOW).apply {
                description = "开启无障碍或自动识别后在顶部状态栏保持运行图标"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
        return manager.getNotificationChannel(CHANNEL_ID)
    }
}
