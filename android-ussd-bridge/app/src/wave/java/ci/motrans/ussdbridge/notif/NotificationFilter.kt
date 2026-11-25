package ci.motrans.ussdbridge.notif

import org.json.JSONArray
import org.json.JSONObject

// Filtre pur (testable sans Android) : seuls les paquets autorises passent.
// Le telephone n'analyse jamais le texte : il le transmet brut (X5).
object NotificationFilter {
    const val WAVE_BUSINESS = "com.wave.business"
    val DEFAULT_PACKAGES: Set<String> = setOf(WAVE_BUSINESS)

    fun allowed(pkg: String?, allowedPackages: Set<String>): Boolean =
        pkg != null && pkg in allowedPackages

    fun packagesFrom(json: JSONArray?): Set<String>? {
        if (json == null) return null
        val out = (0 until json.length()).map { json.optString(it) }.filter { it.isNotBlank() }.toSet()
        return out.ifEmpty { null }
    }

    // Charge utile de l'evenement payment_notification : texte brut uniquement.
    fun payload(
        pkg: String, channel: String?, title: String?, text: String?, bigText: String?,
        postTime: Long, iso: String,
    ): JSONObject = JSONObject()
        .put("package", pkg)
        .put("channel", channel ?: JSONObject.NULL)
        .put("title", title ?: JSONObject.NULL)
        .put("text", text ?: JSONObject.NULL)
        .put("bigText", bigText ?: JSONObject.NULL)
        .put("postTime", postTime)
        .put("postedAt", iso)
}
