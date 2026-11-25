package ci.motrans.ussdbridge.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import ci.motrans.ussdbridge.agent.Agent
import org.json.JSONObject
import java.util.UUID

// SMS en direct : le texte BRUT part au serveur en evenement SMS_RECEIVED.
// Le telephone n'analyse rien (parseurs cote serveur, X3 §2).
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        Agent.init(context)
        if (!Agent.store.configured) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (parts.isEmpty()) return
        // Un SMS long arrive en plusieurs morceaux de meme expediteur : on les recolle.
        val sender = parts[0].originatingAddress ?: ""
        val body = parts.joinToString("") { it.messageBody ?: "" }
        val receivedAt = parts[0].timestampMillis.takeIf { it > 0 } ?: System.currentTimeMillis()
        val smsId = UUID.randomUUID().toString().replace("-", "")

        val current = Agent.currentOperation
        val (attribution, operationId) = when {
            current != null -> "DURING_OPERATION" to current
            Agent.lastOperationId != null &&
                System.currentTimeMillis() - Agent.lastOperationAt <= Agent.LATE_SMS_GRACE_MS ->
                "AFTER_OPERATION" to Agent.lastOperationId
            else -> "NONE" to null
        }
        if (current != null) {
            Agent.smsIds.add(smsId)
            Agent.smsDuringOperation.incrementAndGet()
        }
        Agent.event(
            "SMS_RECEIVED", operationId,
            JSONObject().put("attribution", attribution).put(
                "sms",
                JSONObject().put("smsId", smsId).put("sender", sender).put("address", sender)
                    .put("body", body).put("receivedAt", Agent.iso(receivedAt)),
            ),
        )
        Agent.changed()
    }
}
