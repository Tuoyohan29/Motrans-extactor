package ci.motrans.ussdbridge.net

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// Reponse brute du serveur.
data class HttpReply(val code: Int, val body: String)

// Client HTTP du serveur central (docs/PROTOCOLE.md). Toutes les routes sont sous
// {baseUrl}/extractors/{extractorId}/. Jamais de PIN dans ce qui passe ici.
class CentralClient(
    baseUrl: String,
    private val extractorId: String,
    private val token: String,
) : Transport {
    private val root = baseUrl.trim().trimEnd('/') + "/extractors/" + extractorId + "/"

    private fun call(method: String, path: String, body: String?): HttpReply {
        if (backoff.isBlocked()) throw java.io.IOException("attente apres Vercel Security Checkpoint")
        val reply = rawCall(method, path, body)
        if (Backoff.isCheckpoint(reply.code, reply.body)) backoff.onBlocked() else backoff.onSuccess()
        return reply
    }

    private fun rawCall(method: String, path: String, body: String?): HttpReply {
        val conn = URL(root + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("X-Extractor-Id", extractorId)
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return HttpReply(code, text)
        } finally {
            conn.disconnect()
        }
    }

    override fun post(path: String, body: String): SendResult {
        val reply = try { call("POST", path, body) } catch (e: Exception) { return SendResult.Retry }
        return classify(reply.code, reply.body)
    }

    // Heartbeat : la reponse peut contenir {"stop": true} (arret d'urgence).
    fun heartbeat(body: JSONObject): JSONObject? {
        val reply = try { call("POST", "heartbeat", body.toString()) } catch (e: Exception) { return null }
        if (reply.code !in 200..299) return null
        return runCatching { JSONObject(reply.body) }.getOrElse { JSONObject() }
    }

    // GET operations/next : operation, ou null (204 / erreur).
    fun nextOperation(): JSONObject? {
        val reply = try { call("GET", "operations/next", null) } catch (e: Exception) { return null }
        if (reply.code != 200) return null
        val json = runCatching { JSONObject(reply.body) }.getOrNull() ?: return null
        return json.optJSONObject("operation")
    }

    companion object {
        // Une seule attente pour tout le process (un seul serveur, une seule protection).
        val backoff = Backoff()

        fun classify(code: Int, body: String = ""): SendResult = when {
            code in 200..299 -> SendResult.Ok
            Backoff.isCheckpoint(code, body) -> SendResult.Retry
            code == -1 || code >= 500 || code == 408 || code == 429 -> SendResult.Retry
            else -> SendResult.Drop(code)
        }
    }
}
