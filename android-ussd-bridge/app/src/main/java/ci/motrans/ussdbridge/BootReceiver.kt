package ci.motrans.ussdbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ci.motrans.ussdbridge.agent.Agent

// Redemarre l'agent apres un reboot (ou une mise a jour de l'appli) s'il est configure
// et qu'aucun arret d'urgence n'est en cours.
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Agent.init(context)
        if (Agent.store.configured && !Agent.store.stopped) {
            runCatching { BridgeForegroundService.start(context) }
        }
    }
}
