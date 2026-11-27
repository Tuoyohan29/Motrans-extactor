package ci.motrans.ussdbridge.wave

import android.content.Context
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import ci.motrans.ussdbridge.Extras
import ci.motrans.ussdbridge.agent.Agent
import org.json.JSONObject
import java.io.File

/** Etat partage de la variante wave (lu par le battement et l'ecran). */
object WaveState {
    @Volatile var allowedPackages: Set<String> = ci.motrans.ussdbridge.notif.NotificationFilter.DEFAULT_PACKAGES

    fun notificationsEnabled(context: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    fun accessibilityEnabled(): Boolean = WaveAccessibilityService.instance != null

    fun waveInstalled(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(WaveScreens.PACKAGE, 0) }.isSuccess

    fun lastHistoryPass(): Long = if (Agent.isReady()) Agent.prefs().getLong("wave_last_pass", 0) else 0
}

/**
 * Fil de lecture : un passage sur l'historique Wave Business toutes les 60 s, et surveillance des deux
 * lectures (notifications, accessibilite) toutes les 30 s -> alerte wave_reader_down si l'une tombe.
 * Les paiements lus partent dans la file persistante (payload wave_history, cle anti-doublon persistee).
 */
class WaveWorker(private val context: Context) : Extras {
    private val tag = "WaveWorker"
    @Volatile private var running = false
    private var thread: Thread? = null
    private val seenFile by lazy { File(Agent.dataDir(), "wave_seen.txt") }
    private val seenKeys = ArrayDeque<String>()

    override fun start() {
        running = true
        if (seenFile.exists()) seenFile.readLines().filter { it.isNotBlank() }.forEach { seenKeys.addLast(it) }
        thread = Thread({ loop() }, "wave-worker").also { it.isDaemon = true; it.start() }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
    }

    private fun loop() {
        var lastCycle = 0L
        var lastWatch = 0L
        while (running) {
            try {
                val now = System.currentTimeMillis()
                if (Agent.store.configured && !Agent.store.stopped) {
                    if (now - lastWatch >= WATCH_MS) { lastWatch = now; watch() }
                    if (now - lastCycle >= CYCLE_MS) { lastCycle = now; cycle() }
                }
                Thread.sleep(2_000)
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                Log.e(tag, "loop", e)
            }
        }
    }

    // Une lecture est-elle tombee ? Alerte (au plus une fois par raison et par 10 min).
    private fun watch() {
        val reasons = mutableListOf<Pair<String, String>>()
        if (!WaveState.notificationsEnabled(context)) reasons += "notifications_desactivees" to "lecture des notifications desactivee"
        if (!WaveState.accessibilityEnabled()) reasons += "accessibilite_desactivee" to "service d'accessibilite desactive"
        if (!WaveState.waveInstalled(context)) reasons += "wave_business_absent" to "Wave Business n'est pas installe"
        reasons.forEach { (reason, message) -> alert("wave_reader_down", reason, message) }
    }

    private fun alert(type: String, reason: String, message: String) {
        val p = Agent.prefs()
        val k = "wave_alert_${type}_$reason"
        val now = System.currentTimeMillis()
        if (now - p.getLong(k, 0) < ALERT_REPEAT_MS) return
        p.edit().putLong(k, now).apply()
        val payload = JSONObject().put("reason", reason).put("message", message)
        if (type == "wave_reader_down") {
            payload.put("notifications", WaveState.notificationsEnabled(context))
                .put("accessibility", WaveState.accessibilityEnabled())
                .put("waveInstalled", WaveState.waveInstalled(context))
        }
        Agent.event(type, null, payload)
        Agent.changed()
    }

    private fun cycle() {
        val svc = WaveAccessibilityService.instance ?: run { Log.w(tag, "cycle: service d'accessibilite non lie"); return }
        val reader = WaveReader(svc, WaveSink { kind, key, payload ->
            if (kind == "event") {
                Log.i(tag, "evenement historique $key")
                Agent.event("wave_history", null, payload, eventIdOf(key))
                remember(key)
            } else {
                Log.w(tag, "alerte lecteur $key : ${payload.optString("message")}")
                alert("wave_history_alert", key, payload.optString("message"))
            }
        })
        reader.seen.addAll(seenKeys)
        Log.i(tag, "cycle: debut")
        val (sent, failure) = reader.cycleSafe()
        Log.i(tag, "cycle: envoyes=$sent echec=$failure")
        if (failure == null) {
            Agent.prefs().edit().putLong("wave_last_pass", System.currentTimeMillis()).apply()
            // Un passage reussi efface les alertes d'historique : la prochaine panne sera reannoncee.
            Agent.prefs().all.keys.filter { it.startsWith("wave_alert_wave_history_alert_") }
                .forEach { Agent.prefs().edit().remove(it).apply() }
        }
        Agent.changed()
    }

    private fun remember(key: String) {
        seenKeys.addLast(key)
        while (seenKeys.size > 2000) seenKeys.removeFirst()
        seenFile.writeText(seenKeys.joinToString("\n"))
    }

    companion object {
        const val CYCLE_MS = 60_000L
        const val WATCH_MS = 30_000L
        const val ALERT_REPEAT_MS = 600_000L

        /** Meme identifiant d'evenement que le lecteur adb 006 : le serveur dedoublonne les deux sources. */
        fun eventIdOf(key: String): String = WaveReader.sha256("wave_history|$key").substring(0, 32)
    }
}
