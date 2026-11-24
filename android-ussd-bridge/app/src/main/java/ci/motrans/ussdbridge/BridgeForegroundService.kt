package ci.motrans.ussdbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import ci.motrans.ussdbridge.agent.Agent
import ci.motrans.ussdbridge.agent.AgentLoop
import ci.motrans.ussdbridge.http.BridgeHttpServer

// Service au premier plan : garde l'agent (client du serveur) et la passerelle locale
// /health vivants, avec une notification d'etat.
class BridgeForegroundService : Service() {
    private var server: BridgeHttpServer? = null
    private var loop: AgentLoop? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastText = ""


    override fun onCreate() {
        super.onCreate()
        Agent.init(this)
        running = true
        createChannel()
        val notification = buildNotification(statusText())
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motrans:agent").also { it.acquire() }
        server = BridgeHttpServer(applicationContext).also { runCatching { it.start() } }
        Agent.onStateChanged = { updateNotification() }
        loop = AgentLoop(applicationContext).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        Agent.onStateChanged = null
        loop?.stop()
        server?.stop()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun statusText(): String {
        val res = when (UiState.etat()) {
            Etat.ON -> R.string.notif_text
            Etat.OFF -> R.string.notif_text_stop
            Etat.BAD -> R.string.notif_text_bad
        }
        return getString(res, Agent.outbox.size)
    }

    private fun updateNotification() {
        val text = statusText()
        if (text == lastText) return
        lastText = text
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title) + " — " + text)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "bridge"
        private const val NOTIF_ID = 1
        @Volatile var running = false

        fun start(context: Context) {
            context.startForegroundService(Intent(context, BridgeForegroundService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeForegroundService::class.java))
        }
    }
}
