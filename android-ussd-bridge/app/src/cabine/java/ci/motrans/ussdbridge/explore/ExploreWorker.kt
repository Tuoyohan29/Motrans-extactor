package ci.motrans.ussdbridge.explore

import android.content.Context
import android.telephony.TelephonyManager
import android.util.Log
import ci.motrans.ussdbridge.Extras
import ci.motrans.ussdbridge.Variant
import ci.motrans.ussdbridge.agent.Agent
import ci.motrans.ussdbridge.agent.AndroidUssdPort
import ci.motrans.ussdbridge.ussd.UssdController
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// Lance l'exploration des menus USSD : a la demande (reponse de heartbeat `explore: true`)
// et une fois par semaine. Les codes racines viennent du serveur (`exploreCodes`), memorises.
// Ne tourne jamais pendant une operation (Agent.currentOperation) ; tout est en lecture seule.
class ExploreWorker(private val context: Context) : Extras {
    @Volatile private var running = false
    private var thread: Thread? = null

    override fun start() {
        running = true
        thread = Thread({ loop() }, "agent-explore").also { it.isDaemon = true; it.start() }
    }

    override fun stop() { running = false; thread?.interrupt() }

    private fun loop() {
        while (running) {
            try {
                Thread.sleep(CHECK_MS)
                if (!Agent.isReady() || !Agent.store.configured || Agent.store.stopped) continue
                val codes = codes()
                if (codes.isEmpty()) continue
                val due = prefs().getBoolean(KEY_REQUESTED, false) ||
                    System.currentTimeMillis() - prefs().getLong(KEY_LAST, 0) >= WEEK_MS
                if (!due || Agent.currentOperation != null || Variant.localErrors(context).isNotEmpty()) continue
                prefs().edit().putBoolean(KEY_REQUESTED, false).putLong(KEY_LAST, System.currentTimeMillis()).commit()
                runAll(codes)
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                Log.e(TAG, "explore", e)
                if (Agent.currentOperation == MARK) Agent.currentOperation = null
            }
        }
    }

    private fun runAll(codes: List<String>) {
        Agent.currentOperation = MARK
        Agent.status = "BUSY"
        Agent.changed()
        try {
            for (code in codes) {
                if (Agent.store.stopped) break
                val simSlot = if (prefs().contains(KEY_SIM)) prefs().getInt(KEY_SIM, 0) else null
                val result = UssdExplorer(AndroidUssdPort(context), simSlot, { Agent.store.stopped || !running })
                    .explore(code)
                send(result, simSlot)
                // Une exploration qui s'arrete sur une erreur n'enchaine pas la suivante tout de suite.
                if (result.stoppedReason?.startsWith("ecran d'erreur") == true) break
            }
        } finally {
            runCatching { UssdController.cancel() }
            Agent.currentOperation = null
            Agent.status = "IDLE"
            Agent.changed()
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun operatorName(simSlot: Int?): String = try {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val subId = UssdController.subscriptionId(context, simSlot)
        (if (subId != null) tm.createForSubscriptionId(subId) else tm).simOperatorName ?: ""
    } catch (e: Exception) { "" }

    private fun send(result: ExploreResult, simSlot: Int?) {
        val payload = JSONObject()
            .put("operator", operatorName(simSlot))
            .put("sim", simSlot ?: JSONObject.NULL)
            .put("date", Agent.nowIso())
            .put("rootCode", result.rootCode)
            .put("sessions", result.sessions)
            .put("stoppedReason", result.stoppedReason ?: JSONObject.NULL)
            .put("nodes", JSONArray(result.nodes.map { it.toJson() }))
        runCatching {
            File(Agent.dataDir(), "ussd_tree_${System.currentTimeMillis()}.json").writeText(payload.toString())
        }
        Agent.event("ussd_tree", null, payload)
    }

    private fun prefs() = Agent.prefs()

    private fun codes(): List<String> {
        val raw = prefs().getString(KEY_CODES, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).map { arr.optString(it) }.filter { ExploreGuard.ROOT_CODE.matches(it) }
    }

    companion object {
        private const val TAG = "ExploreWorker"
        const val MARK = "explore"
        const val CHECK_MS = 30_000L
        const val WEEK_MS = 7L * 24 * 3600 * 1000
        private const val KEY_CODES = "explore_codes"
        private const val KEY_REQUESTED = "explore_requested"
        private const val KEY_LAST = "explore_last"
        private const val KEY_SIM = "explore_sim"

        // Reponse de heartbeat : { exploreCodes: ["#144#"], exploreSimSlot: 0, explore: true }.
        fun onHeartbeatReply(reply: JSONObject) {
            if (!Agent.isReady()) return
            val edit = Agent.prefs().edit()
            reply.optJSONArray("exploreCodes")?.let { edit.putString(KEY_CODES, it.toString()) }
            if (reply.has("exploreSimSlot") && !reply.isNull("exploreSimSlot")) edit.putInt(KEY_SIM, reply.optInt("exploreSimSlot"))
            if (reply.optBoolean("explore", false)) edit.putBoolean(KEY_REQUESTED, true)
            edit.apply()
        }
    }
}
