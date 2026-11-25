package ci.motrans.ussdbridge.agent

import android.content.Context
import android.util.Log
import ci.motrans.ussdbridge.Extras
import ci.motrans.ussdbridge.Variant
import ci.motrans.ussdbridge.net.CentralClient
import ci.motrans.ussdbridge.recipe.Recipe
import ci.motrans.ussdbridge.recipe.RecipeException
import ci.motrans.ussdbridge.recipe.RecipeRunner
import ci.motrans.ussdbridge.recipe.RunListener
import ci.motrans.ussdbridge.recipe.RunOutcome
import ci.motrans.ussdbridge.recipe.Screen
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

// Variante cabine : prise et execution d'une operation a la fois (USSD + SMS).
// Le telephone ne decide jamais du succes d'un transfert.
class OperationWorker(private val context: Context) : Extras {
    private val tag = "OperationWorker"
    @Volatile private var running = false
    private var worker: Thread? = null

    private fun client(): CentralClient? {
        val s = Agent.store
        return if (s.configured) CentralClient(s.serverUrl, s.extractorId, s.token) else null
    }

    private fun localErrors() = Variant.localErrors(context)

    override fun start() {
        running = true
        recoverInterrupted()
        worker = Thread({ workerLoop() }, "agent-worker").also { it.isDaemon = true; it.start() }
    }

    override fun stop() {
        running = false
        worker?.interrupt()
    }

    private fun workerLoop() {
        while (running) {
            try {
                val c = client()
                if (c != null && Agent.currentOperation == null && localErrors().isEmpty()) {
                    val op = c.nextOperation()
                    if (op != null) execute(op)
                }
                Thread.sleep(POLL_MS)
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                Log.e(tag, "worker", e)
                Agent.currentOperation = null
            }
        }
    }

    // Si l'appli a ete tuee pendant une operation : etat inconnu, on le dit au serveur.
    private fun recoverInterrupted() {
        val id = Agent.persistedCurrentOp ?: return
        val result = baseResult(id, "INTERRUPTED")
            .put("phase", "USSD_SENT").put("ussdSent", JSONObject.NULL)
            .put("detail", "l'appli a redemarre pendant l'operation")
        finish(id, result, "OPERATION_INTERRUPTED")
        Agent.persistedCurrentOp = null
    }

    private fun baseResult(id: String, outcome: String) = JSONObject()
        .put("operationId", id).put("extractorId", Agent.store.extractorId).put("outcome", outcome)

    private fun finish(id: String, result: JSONObject, eventType: String) {
        File(Agent.resultsDir(), "${safeName(id)}.json").writeText(result.toString())
        Agent.event(eventType, id, result)
        Agent.result(id, result)
        trimResults()
    }

    private fun safeName(id: String) = id.replace(Regex("[^A-Za-z0-9_.-]"), "_")

    private fun trimResults() {
        val files = Agent.resultsDir().listFiles()?.sortedBy { it.lastModified() } ?: return
        files.dropLast(200).forEach { it.delete() }
    }

    private fun execute(op: JSONObject) {
        val id = op.optString("operationId")
        if (!Regex("^[A-Za-z0-9_.:-]{1,128}$").matches(id) || op.optString("operator").isEmpty()) {
            if (id.isNotEmpty() && Regex("^[A-Za-z0-9_.:-]{1,128}$").matches(id)) {
                finish(id, notExecuted(id, "INVALID_OPERATION", "operator manquant"), "OPERATION_FAILED")
            }
            return
        }
        // Deja traitee : jamais reexecutee, on renvoie le bilan deja etabli.
        val known = File(Agent.resultsDir(), "${safeName(id)}.json")
        if (known.exists()) {
            val old = JSONObject(known.readText())
            Agent.result(id, old)
            return
        }
        val expires = op.optString("expiresAt")
        if (expires.isNotEmpty() && runCatching { Instant.parse(expires).isBefore(Instant.now()) }.getOrDefault(false)) {
            finish(id, notExecuted(id, "EXPIRED", "operation expiree"), "OPERATION_FAILED")
            return
        }

        Agent.currentOperation = id
        Agent.persistedCurrentOp = id
        Agent.status = "BUSY"
        Agent.smsDuringOperation.set(0)
        Agent.smsIds.clear()
        Agent.changed()
        val started = System.currentTimeMillis()
        Agent.event("OPERATION_STARTED", id, JSONObject().put("operation", scrub(op)).put("ussdBackend", "android"))

        val params = op.optJSONObject("parameters") ?: JSONObject()
        val simSlot = if (params.has("simSlot") && !params.isNull("simSlot")) params.optInt("simSlot") else null
        var result: JSONObject
        var eventType: String
        try {
            val recipe = recipeOf(op)
            val runner = RecipeRunner(
                AndroidUssdPort(context),
                { Agent.store.pin() },
                object : RunListener {
                    override fun onUssdStarted(code: String, simSlot: Int?, stepsMasked: List<String>) {
                        Agent.event(
                            "USSD_STARTED", id,
                            JSONObject().put("code", code).put("steps", JSONArray(stepsMasked))
                                .put("backend", "android").put("simSlot", simSlot ?: JSONObject.NULL)
                                .put("responseCaptured", true),
                        )
                    }

                    override fun onScreen(index: Int, screen: Screen) {
                        Agent.event(
                            "USSD_RESPONSE", id,
                            JSONObject().put("index", index).put("sessionStatus", screen.status)
                                .put("error", screen.error ?: JSONObject.NULL)
                                .put("response", JSONObject().put("text", screen.text ?: "")),
                        )
                    }
                },
                { Agent.store.stopped },
            )
            when (val outcome = runner.run(op, recipe, simSlot)) {
                is RunOutcome.Executed -> {
                    val waited = waitSms(params)
                    result = baseResult(id, "EXECUTED")
                        .put("ussd", ussdBlock(outcome.screens, outcome.log))
                        .put("sms", smsBlock(params, waited))
                    eventType = "OPERATION_FINISHED"
                }
                is RunOutcome.NotExecuted -> {
                    result = notExecuted(id, outcome.reason, outcome.detail)
                    eventType = "OPERATION_FAILED"
                }
                is RunOutcome.Interrupted -> {
                    result = baseResult(id, "INTERRUPTED").put("phase", outcome.phase)
                        .put("ussdSent", true).put("detail", outcome.detail)
                        .put("ussd", ussdBlock(outcome.screens, outcome.log))
                    eventType = "OPERATION_INTERRUPTED"
                }
            }
        } catch (e: RecipeException) {
            result = notExecuted(id, e.reason, e.message ?: "")
            eventType = "OPERATION_FAILED"
        } catch (e: Exception) {
            Log.e(tag, "execute", e)
            // Inconnu : on ne pretend rien. Le USSD est peut-etre parti.
            result = baseResult(id, "INTERRUPTED").put("phase", "USSD_SENT")
                .put("ussdSent", JSONObject.NULL).put("detail", "erreur interne : ${e.javaClass.simpleName}")
            eventType = "OPERATION_INTERRUPTED"
        }
        result.put("durationMs", System.currentTimeMillis() - started)
        finish(id, result, eventType)
        Agent.lastOperationId = id
        Agent.lastOperationAt = System.currentTimeMillis()
        Agent.persistedCurrentOp = null
        Agent.currentOperation = null
        Agent.status = "IDLE"
        Agent.changed()
    }

    private fun recipeOf(op: JSONObject): Recipe {
        val params = op.optJSONObject("parameters")
        val json = op.optJSONObject("recipe") ?: params?.optJSONObject("recipe")
        if (json != null) return Recipe.parse(json)
        // Sans recette : code seul (+ steps eventuels), lecture puis annulation.
        val code = op.optString("ussdCode")
        if (code.isEmpty()) throw RecipeException("INVALID_OPERATION", "ni recette ni ussdCode")
        val steps = JSONArray().put(JSONObject().put("composer", code)).put(JSONObject().put("attendre", ".+"))
        params?.optJSONArray("steps")?.let { arr ->
            for (i in 0 until arr.length()) {
                steps.put(JSONObject().put("repondre", arr.getString(i))).put(JSONObject().put("attendre", ".+"))
            }
        }
        steps.put(JSONObject().put("annuler", true))
        return Recipe.parse(JSONObject().put("nom", "ussdCode").put("etapes", steps))
    }

    // Attend les SMS de l'operation (fenetre fermee des que le nombre attendu est recu).
    private fun waitSms(params: JSONObject): Long {
        val maxSec = params.optInt("smsWaitSeconds", 0)
        val expected = params.optInt("smsExpectedCount", 1)
        if (maxSec <= 0) return 0
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxSec * 1000L &&
            Agent.smsDuringOperation.get() < expected && !Agent.store.stopped
        ) Thread.sleep(500)
        return (System.currentTimeMillis() - start) / 1000
    }

    private fun smsBlock(params: JSONObject, waited: Long) = JSONObject()
        .put("receivedIds", JSONArray(Agent.smsIds.toList()))
        .put("expected", params.optInt("smsExpectedCount", 1))
        .put("waitedSeconds", waited)

    private fun ussdBlock(screens: List<Screen>, log: List<String>): JSONObject {
        val transcript = JSONArray()
        screens.forEachIndexed { i, s ->
            transcript.put(JSONObject().put("index", i).put("status", s.status).put("text", s.text ?: ""))
        }
        return JSONObject()
            .put("sessionStatus", screens.lastOrNull()?.status ?: "UNKNOWN")
            .put("transcript", transcript)
            .put("log", JSONArray(log))
    }

    private fun notExecuted(id: String, reason: String, detail: String) =
        baseResult(id, "NOT_EXECUTED").put("reason", reason).put("detail", detail)

    // L'operation renvoyee dans OPERATION_STARTED ne contient pas de secret.
    private fun scrub(op: JSONObject): JSONObject {
        val copy = JSONObject(op.toString())
        copy.remove("secret")
        return copy
    }

    companion object {
        const val POLL_MS = 5_000L
    }
}
