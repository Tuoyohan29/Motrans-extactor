package ci.motrans.ussdbridge.agent

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import ci.motrans.ussdbridge.Extras
import ci.motrans.ussdbridge.Variant
import ci.motrans.ussdbridge.net.CentralClient
import org.json.JSONArray
import org.json.JSONObject

// Boucle commune : battement (toutes les 30 s, avec le role) + envoi de la file persistante.
// Le travail propre a la variante (operations USSD / lecture Wave) vient de Variant.createExtras.
class AgentLoop(private val context: Context) {
    private val tag = "AgentLoop"
    @Volatile private var running = false
    private var flusher: Thread? = null
    private var extras: List<Extras> = emptyList()

    fun start() {
        if (running) return
        running = true
        Agent.init(context)
        extras = Variant.createExtras(context).onEach { it.start() }
        flusher = Thread({ flusherLoop() }, "agent-flusher").also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        flusher?.interrupt()
        extras.forEach { runCatching { it.stop() } }
    }

    private fun client(): CentralClient? {
        val s = Agent.store
        return if (s.configured) CentralClient(s.serverUrl, s.extractorId, s.token) else null
    }

    private fun flusherLoop() {
        var lastBeat = 0L
        while (running) {
            try {
                val c = client()
                if (c != null) {
                    if (System.currentTimeMillis() - lastBeat >= Agent.heartbeatMs) {
                        lastBeat = System.currentTimeMillis()
                        heartbeat(c)
                    }
                    if (Agent.outbox.size > 0 && !CentralClient.backoff.isBlocked()) {
                        Agent.outbox.flush(c) { path, code -> Log.w(tag, "envoi abandonne ($code) : $path") }
                    }
                } else {
                    Agent.status = "OFFLINE"
                }
                Agent.changed()
                Thread.sleep(2_000)
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                Log.e(tag, "flusher", e)
            }
        }
    }

    private fun currentStatus(errors: List<String>): String = when {
        errors.isNotEmpty() -> "ERROR"
        Agent.currentOperation != null -> "BUSY"
        else -> "IDLE"
    }

    private fun heartbeat(c: CentralClient) {
        val errors = Variant.localErrors(context)
        val status = currentStatus(errors)
        Agent.status = status
        Agent.lastError = errors.firstOrNull()
        val device = JSONObject()
            .put("deviceId", Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID))
            .put("model", Build.MODEL)
            .put("androidVersion", Build.VERSION.RELEASE)
        Variant.extendDevice(context, device)
        val body = JSONObject()
            .put("extractorId", Agent.store.extractorId)
            .put("role", Variant.ROLE)
            .put("status", status)
            .put("lastSeen", Agent.nowIso())
            .put("currentOperation", Agent.currentOperation ?: JSONObject.NULL)
            .put("errors", JSONArray(errors))
            .put("deviceInfo", device)
            .put("health", JSONObject().put("ok", errors.isEmpty()).put("critical", JSONArray(errors)).put("warnings", JSONArray()))
            .put("pendingEvents", Agent.outbox.size)
            .put("version", Agent.VERSION)
        Variant.extendHeartbeat(context, body)
        val reply = c.heartbeat(body)
        if (reply == null) {
            Agent.status = "OFFLINE"
            return
        }
        Agent.lastHeartbeatOk = System.currentTimeMillis()
        Agent.heartbeatMs = intervalMs(reply.optInt("heartbeatIntervalSec", 0))
        Variant.onHeartbeatReply(reply)
        if (reply.optBoolean("stop", false) && !Agent.store.stopped) {
            Log.w(tag, "arret d'urgence recu du serveur")
            Agent.store.stopped = true
            Variant.onEmergencyStop()
        }
    }

    companion object {
        // Intervalle serveur en secondes -> ms ; absent ou hors 5..600 s : defaut 30 s.
        fun intervalMs(sec: Int): Long = if (sec in 30..600) sec * 1000L else 30_000L
    }
}
