package app.e2ee.chat

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * Keeps the SSE connection alive while the app is in the background.
 *
 * Declared as `remoteMessaging`: that type is not subject to the 6 hour/day
 * quota Android 15 puts on `dataSync`. No wake locks, no alarms, no polling —
 * one socket and a 60 s server heartbeat.
 */
class ChatService : Service() {

    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannels(this)
        startForeground(SERVICE_ID, Notifications.serviceNotification(this))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        EngineProvider.get(this).start()
        return START_STICKY
    }

    override fun onDestroy() {
        EngineProvider.get(this).stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val SERVICE_ID = 1001

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, ChatService::class.java))
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ChatService::class.java)) }
        }
    }
}
