package ci.motrans.ussdbridge.agent

import android.content.Context
import ci.motrans.ussdbridge.net.Outbox
import ci.motrans.ussdbridge.secure.SecureStore
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

// Etat partage de l'agent : file d'envoi persistante, numerotation des evenements,
// compteur de SMS. Singleton (le recepteur de SMS et le service le partagent).
object Agent {
    const val VERSION = "0.2.0"

    @Volatile private var ready = false
    lateinit var store: SecureStore
        private set
    lateinit var outbox: Outbox
        private set
    private lateinit var dir: File
    private lateinit var meta: android.content.SharedPreferences

    // --- etat lisible par l'ecran et la notification ---
    @Volatile var status: String = "OFFLINE"          // IDLE | BUSY | ERROR | OFFLINE
    @Volatile var currentOperation: String? = null
    @Volatile var lastError: String? = null
    @Volatile var lastHeartbeatOk: Long = 0
    @Volatile var lastOperationId: String? = null
    @Volatile var lastOperationAt: Long = 0
    @Volatile var onStateChanged: (() -> Unit)? = null

    // --- SMS de l'operation en cours ---
    val smsDuringOperation = AtomicInteger(0)
    val smsIds = java.util.Collections.synchronizedList(mutableListOf<String>())

    // Intervalle de heartbeat impose par le serveur (defaut 30 s).
    @Volatile var heartbeatMs: Long = 30_000L

    const val LATE_SMS_GRACE_MS = 120_000L

    @Synchronized
    fun init(context: Context) {
        if (ready) return
        val app = context.applicationContext
        store = SecureStore(app)
        dir = File(app.filesDir, "agent").also { it.mkdirs() }
        outbox = Outbox(File(dir, "outbox.jsonl"))
        meta = app.getSharedPreferences("agent_meta", Context.MODE_PRIVATE)
        ready = true
    }

    fun isReady(): Boolean = ready
    fun dataDir(): File = dir

    fun resultsDir(): File = File(dir, "results").also { it.mkdirs() }

    // Operation en cours persistee : si l'appli meurt, on le saura au redemarrage.
    var persistedCurrentOp: String?
        get() = meta.getString("current_op", null)
        set(v) { meta.edit().apply { if (v == null) remove("current_op") else putString("current_op", v) }.commit() }

    @Synchronized
    private fun nextSeq(): Long {
        val n = meta.getLong("seq", 0) + 1
        meta.edit().putLong("seq", n).commit()
        return n
    }

    fun nowIso(): String = iso(System.currentTimeMillis())

    fun iso(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))

    // Construit et met en file un evenement (eventId unique, seq croissant).
    fun event(type: String, operationId: String?, payload: JSONObject, eventId: String? = null) {
        val body = JSONObject()
            .put("eventId", eventId ?: UUID.randomUUID().toString().replace("-", ""))
            .put("extractorId", store.extractorId)
            .put("operationId", operationId ?: JSONObject.NULL)
            .put("type", type)
            .put("seq", nextSeq())
            .put("occurredAt", nowIso())
            .put("payload", payload)
        outbox.enqueue("events", body)
    }

    fun result(operationId: String, body: JSONObject) {
        outbox.enqueue("operations/$operationId/result", body)
    }

    // Petit stockage cle/valeur persistant pour les variantes (cles deja lues, dates d'alerte).
    fun prefs(): android.content.SharedPreferences = meta

    fun changed() { onStateChanged?.invoke() }

    fun summary(): String = when {
        !store.configured -> "A configurer (serveur, identifiant, jeton)"
        store.stopped -> "ARRET D'URGENCE"
        status == "BUSY" -> "Operation ${currentOperation ?: ""} en cours"
        status == "ERROR" -> "Erreur : ${lastError ?: "?"}"
        status == "IDLE" -> "Pret (en attente d'operation)" + if (outbox.size > 0) " - ${outbox.size} en file" else ""
        else -> "Hors ligne" + if (outbox.size > 0) " - ${outbox.size} en file" else ""
    }
}
