package ci.motrans.ussdbridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import ci.motrans.ussdbridge.agent.Agent
import ci.motrans.ussdbridge.agent.OperationWorker
import ci.motrans.ussdbridge.explore.ExploreWorker
import ci.motrans.ussdbridge.http.BridgeHttpServer
import ci.motrans.ussdbridge.ussd.UssdController
import org.json.JSONObject

// Variante CABINE : USSD, SMS, exploration. Aucune lecture de Wave Business.
object Variant {
    const val ROLE = "cabine"
    const val needsPin = true
    const val usesNotifications = false

    fun accessibilityEnabled(): Boolean = UssdController.accessibilityEnabled

    fun runtimePermissions(): List<String> = listOf(
        Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE, Manifest.permission.RECEIVE_SMS,
    )

    fun localErrors(context: Context): List<String> {
        val errors = mutableListOf<String>()
        if (Agent.store.stopped) errors += "arret d'urgence"
        if (!UssdController.accessibilityEnabled) errors += "service d'accessibilite desactive"
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            errors += "permission telephone refusee"
        }
        return errors
    }

    fun extendDevice(context: Context, device: JSONObject) {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        device.put("simOperator", tm.simOperatorName).put("networkOperator", tm.networkOperatorName)
            .put("ussdBackend", "android")
    }

    fun extendHeartbeat(context: Context, body: JSONObject) {}
    fun onHeartbeatReply(reply: JSONObject) { ExploreWorker.onHeartbeatReply(reply) }
    fun onEmergencyStop() { UssdController.cancel() }

    fun createExtras(context: Context): List<Extras> = listOf(
        object : Extras {
            private val server = BridgeHttpServer(context.applicationContext)
            override fun start() { runCatching { server.start() } }
            override fun stop() { server.stop() }
        },
        OperationWorker(context),
        ExploreWorker(context),
    )
}
