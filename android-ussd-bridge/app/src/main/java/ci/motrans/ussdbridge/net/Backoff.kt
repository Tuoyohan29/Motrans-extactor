package ci.motrans.ussdbridge.net

import kotlin.random.Random

// Attente croissante apres un « Vercel Security Checkpoint » (page HTML 403/429/503) :
// 30 s, 1 min, 2 min, 5 min (plafond), + un peu d'alea (0..20 %). Partage par tous les appels
// du process : pendant l'attente, aucune requete ne part (pas de boucle serrée).
class Backoff(
    private val clock: () -> Long = System::currentTimeMillis,
    private val jitter: () -> Double = { Random.nextDouble() * 0.2 },
) {
    private var failures = 0
    @Volatile private var blockedUntil = 0L

    @Synchronized fun onBlocked() {
        val base = STEPS_MS[minOf(failures, STEPS_MS.size - 1)]
        failures++
        blockedUntil = clock() + base + (base * jitter()).toLong()
    }

    @Synchronized fun onSuccess() { failures = 0; blockedUntil = 0L }

    fun isBlocked(): Boolean = clock() < blockedUntil
    fun remainingMs(): Long = maxOf(0L, blockedUntil - clock())

    companion object {
        val STEPS_MS = longArrayOf(30_000L, 60_000L, 120_000L, 300_000L)

        // Page de protection (et non une reponse de notre API JSON) ?
        fun isCheckpoint(code: Int, body: String): Boolean {
            if (code != 403 && code != 429 && code != 503) return false
            val t = body.trimStart().lowercase()
            return "vercel security checkpoint" in t || t.startsWith("<!doctype") || t.startsWith("<html") || "<html" in t
        }
    }
}
