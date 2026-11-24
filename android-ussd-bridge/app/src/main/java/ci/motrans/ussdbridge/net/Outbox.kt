package ci.motrans.ussdbridge.net

import org.json.JSONObject
import java.io.File

// Resultat d'un envoi HTTP vers le serveur.
sealed class SendResult {
    object Ok : SendResult()
    object Retry : SendResult()           // 5xx, 408, 429, reseau coupe : on garde et on renvoie
    data class Drop(val code: Int) : SendResult() // autre 4xx : abandon (journalise)
}

fun interface Transport { fun post(path: String, body: String): SendResult }

// File d'envoi persistante (une ligne JSON par envoi), renvoyee DANS L'ORDRE.
// Survit au redemarrage de l'appli : on ne perd ni evenement ni bilan.
class Outbox(private val file: File) {
    private val lock = Any()
    private val items = ArrayDeque<JSONObject>()

    init {
        if (file.exists()) {
            file.readLines().forEach { line ->
                if (line.isNotBlank()) runCatching { items.addLast(JSONObject(line)) }
            }
        }
    }

    val size: Int get() = synchronized(lock) { items.size }

    fun enqueue(path: String, body: JSONObject) {
        synchronized(lock) {
            items.addLast(JSONObject().put("path", path).put("body", body))
            persist()
        }
    }

    // Envoie tant que ca passe. S'arrete au premier "Retry" pour garder l'ordre.
    // Retourne le nombre d'envois acquittes ou abandonnes.
    fun flush(transport: Transport, onDrop: (String, Int) -> Unit = { _, _ -> }): Int {
        var done = 0
        while (true) {
            val head = synchronized(lock) { items.firstOrNull() } ?: return done
            val result = try {
                transport.post(head.getString("path"), head.getJSONObject("body").toString())
            } catch (e: Exception) {
                SendResult.Retry
            }
            when (result) {
                SendResult.Ok -> {}
                is SendResult.Drop -> onDrop(head.getString("path"), result.code)
                SendResult.Retry -> return done
            }
            synchronized(lock) {
                if (items.firstOrNull() === head) items.removeFirst()
                persist()
            }
            done++
        }
    }

    private fun persist() {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(items.joinToString("\n") { it.toString() })
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }
}
