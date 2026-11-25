package ci.motrans.ussdbridge.notif

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import ci.motrans.ussdbridge.agent.Agent
import ci.motrans.ussdbridge.wave.WaveState

// Lit les notifications de paiement (Wave Business). Ne touche jamais a la notification :
// ni ouverture, ni effacement. Texte brut envoye au serveur dans la file persistante.
class PaymentNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() { connected = true }
    override fun onListenerDisconnected() { connected = false }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        Agent.init(this)
        if (!Agent.store.configured) return
        if (!NotificationFilter.allowed(sbn.packageName, WaveState.allowedPackages)) return
        val extras = sbn.notification.extras
        val payload = NotificationFilter.payload(
            sbn.packageName,
            sbn.notification.channelId,
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            sbn.postTime,
            Agent.iso(sbn.postTime),
        )
        Agent.event("payment_notification", null, payload)
        Agent.changed()
    }

    companion object {
        @Volatile var connected = false
    }
}
