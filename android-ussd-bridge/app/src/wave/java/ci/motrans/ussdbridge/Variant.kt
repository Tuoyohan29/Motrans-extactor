package ci.motrans.ussdbridge

import android.content.Context
import ci.motrans.ussdbridge.agent.Agent
import ci.motrans.ussdbridge.notif.NotificationFilter
import ci.motrans.ussdbridge.wave.WaveState
import ci.motrans.ussdbridge.wave.WaveWorker
import org.json.JSONObject

// Variante WAVE : notifications + historique Wave Business, lecture seule. Ni USSD, ni SMS, ni appel.
object Variant {
    const val ROLE = "wave"
    const val needsPin = false
    const val usesNotifications = true

    fun accessibilityEnabled(): Boolean = WaveState.accessibilityEnabled()

    fun runtimePermissions(): List<String> = emptyList()

    fun localErrors(context: Context): List<String> {
        val errors = mutableListOf<String>()
        if (Agent.store.stopped) errors += "arret d'urgence"
        if (!WaveState.accessibilityEnabled()) errors += "service d'accessibilite desactive"
        if (!WaveState.notificationsEnabled(context)) errors += "lecture des notifications desactivee"
        if (!WaveState.waveInstalled(context)) errors += "Wave Business absent"
        return errors
    }

    fun extendDevice(context: Context, device: JSONObject) {}

    // Etat des deux lectures, pour la presence du telephone Wave (X7).
    fun extendHeartbeat(context: Context, body: JSONObject) {
        val last = WaveState.lastHistoryPass()
        body.put(
            "reader",
            JSONObject()
                .put("notifications", WaveState.notificationsEnabled(context))
                .put("accessibility", WaveState.accessibilityEnabled())
                .put("waveInstalled", WaveState.waveInstalled(context))
                .put("lastHistoryPass", if (last == 0L) JSONObject.NULL else Agent.iso(last)),
        )
    }

    fun onHeartbeatReply(reply: JSONObject) {
        NotificationFilter.packagesFrom(
            reply.optJSONArray("notificationPackages") ?: reply.optJSONArray("allowedPackages"),
        )?.let { WaveState.allowedPackages = it }
    }

    fun onEmergencyStop() {}

    fun createExtras(context: Context): List<Extras> = listOf(WaveWorker(context.applicationContext))
}
