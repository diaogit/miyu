package app.e2ee.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Notifications, kept deliberately quiet: one silent persistent channel for the
 * foreground service and one normal channel for messages. No notifications when
 * the app is on screen, when the conversation is muted, or inside the quiet
 * window.
 */
object Notifications {
    private const val CHANNEL_SERVICE = "service"
    private const val CHANNEL_MESSAGES = "messages"
    private const val SERVICE_ID = 1001

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "后台接收", NotificationManager.IMPORTANCE_MIN).apply {
                description = "保持一条连接以接收消息"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MESSAGES, "新消息", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "收到新消息时提醒"
                setShowBadge(true)
            },
        )
    }

    fun serviceNotification(context: Context): Notification {
        ensureChannels(context)
        val intent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("密语")
            .setContentText("正在接收消息")
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(intent)
            .build()
    }

    fun notifyService(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.notify(SERVICE_ID, serviceNotification(context))
    }

    fun cancelService(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(SERVICE_ID)
    }

    /** Posts one notification per conversation; the body never carries plaintext by default. */
    fun notifyMessage(
        context: Context,
        conversationId: String,
        title: String,
        subtitle: String,
        showContent: Boolean,
        content: String?,
    ) {
        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val intent = PendingIntent.getActivity(
            context,
            conversationId.hashCode(),
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_CONVERSATION, conversationId)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val body = when {
            !showContent -> "发来一条消息"
            content.isNullOrBlank() -> "发来一条消息"
            else -> content
        }

        val notification = Notification.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body)
            .setSubText(subtitle)
            .setAutoCancel(true)
            .setContentIntent(intent)
            .build()

        manager.notify(conversationId.hashCode(), notification)
    }
}
