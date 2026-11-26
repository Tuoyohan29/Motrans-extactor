package ci.motrans.ussdbridge.explore

import ci.motrans.ussdbridge.recipe.Screen
import ci.motrans.ussdbridge.recipe.UssdPort
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

// Exploration des menus USSD d'un operateur. LECTURE SEULE.
//
// Garanties (par construction, verifiees par les tests) :
//  - on n'envoie que la touche d'une option NUMEROTEE lue dans un menu (jamais de saisie libre,
//    jamais de PIN, jamais de montant ni de numero) ;
//  - un ecran qui demande un PIN / une confirmation / une saisie est RELEVE puis la branche
//    s'arrete : on ne descend pas plus loin ;
//  - une option dont le libelle confirme, paie, achete, emprunte, ou affiche un prix
//    n'est JAMAIS selectionnee (elle est relevee comme feuille « non ouverte »).

data class UssdOption(val key: String, val label: String)

object ExploreGuard {
    // Mots d'arret : a completer depuis les releves reels (voir rapport 008).
    private val SCREEN_STOP = Regex(
        "\\b(confirm\\w*|valid(?:er|ez|ation)|pin|code secret|code pin|mot de passe|secret|" +
            "saisi\\w*|entrez|composez votre|tapez votre|montant|beneficiaire|numero du)\\b",
    )
    private val OPTION_STOP = Regex(
        "\\b(confirm\\w*|valid(?:er|ez|ation)|oui|accepter|ok|payer|paiement|achet\\w*|achat|souscri\\w*|" +
            "emprunt\\w*|avance|rembours\\w*|transfer\\w*|retrait\\w*|pin|code secret|secret|" +
            "retour|precedent|annuler|quitter|menu principal|accueil)\\b",
    )
    // « 500F », « 1 000 FCFA » : un prix dans le libelle => l'option peut acheter sans confirmation.
    private val PRICE = Regex("\\d\\s*(?:f|fcfa|cfa|xof)\\b")
    private val OPTION_LINE = Regex("^\\s*(\\d{1,2}|[#*])\\s*[.\\-):]\\s*(.+?)\\s*$")
    private val ERROR_SCREEN = Regex(
        "\\b(erreur|indisponible|probleme|invalide|impossible|reessayez|reessayer|surcharge|sature\\w*|" +
            "occupe|echec|non autorise|mmi|connection problem|try again)\\b",
    )
    val ROOT_CODE = Regex("^[*#][0-9*#]{1,20}#$")

    fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase()

    fun options(text: String): List<UssdOption> =
        text.lines().mapNotNull { OPTION_LINE.find(it)?.let { m -> UssdOption(m.groupValues[1], m.groupValues[2]) } }

    // Raison d'arret de la branche pour cet ecran, ou null.
    fun screenStop(screen: Screen): String? {
        val text = screen.text ?: return "ecran vide"
        val norm = normalize(text)
        SCREEN_STOP.find(norm)?.let { return "mot d'arret « ${it.value} »" }
        val opts = options(text)
        opts.firstOrNull { isConfirmLabel(it.label) }
            ?.let { return "option de confirmation « ${it.label} »" }
        if (opts.isEmpty()) return "saisie attendue ou ecran final"
        return null
    }

    // « Oui », « OK », « Confirmer... », « Valider », ou exactement « Payer » : ecran de confirmation.
    private val CONFIRM_FIRST_WORDS = setOf("oui", "accepter", "ok", "confirmer", "confirmez", "valider", "validez")

    private fun isConfirmLabel(label: String): Boolean {
        val words = normalize(label).split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        return words.isNotEmpty() && (words[0] in CONFIRM_FIRST_WORDS || words == listOf("payer"))
    }

    // Raison pour laquelle on ne selectionne PAS cette option, ou null si elle est sure.
    fun optionBlock(option: UssdOption): String? {
        if (!option.key.all { it.isDigit() }) return "touche non numerique"
        val norm = normalize(option.label)
        OPTION_STOP.find(norm)?.let { return "libelle « ${it.value} »" }
        if (PRICE.containsMatchIn(norm)) return "libelle avec un prix"
        return null
    }

    fun isErrorScreen(screen: Screen): Boolean {
        if (screen.status == "FAILED" || screen.status == "TIMEOUT") return true
        val text = screen.text ?: return true
        return ERROR_SCREEN.containsMatchIn(normalize(text))
    }
}

data class ExploreNode(
    val path: List<String>,
    val pathLabels: List<String>,
    val status: String,
    val text: String,
    val options: List<UssdOption>,
    val stopReason: String?,       // branche arretee ici (pourquoi)
    val blockedOptions: Map<String, String>, // touche -> raison de non-selection
) {
    fun toJson(): JSONObject = JSONObject()
        .put("path", JSONArray(path)).put("pathLabels", JSONArray(pathLabels))
        .put("depth", path.size).put("status", status).put("text", text)
        .put("options", JSONArray(options.map { JSONObject().put("key", it.key).put("label", it.label) }))
        .put("stopReason", stopReason ?: JSONObject.NULL)
        .put("blockedOptions", JSONObject(blockedOptions as Map<*, *>))
}

class ExploreResult(val rootCode: String) {
    val nodes = mutableListOf<ExploreNode>()
    var stoppedReason: String? = null
    var sessions = 0
}

class UssdExplorer(
    private val port: UssdPort,
    private val simSlot: Int?,
    private val stopRequested: () -> Boolean = { false },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val now: () -> Long = { System.currentTimeMillis() },
    private val maxDepth: Int = MAX_DEPTH,
    private val maxNodes: Int = MAX_NODES,
    private val minGapMs: Long = MIN_GAP_MS,
) {
    companion object {
        const val MAX_DEPTH = 6
        const val MAX_NODES = 80
        const val MIN_GAP_MS = 20_000L
        const val STEP_TIMEOUT_MS = 40_000L
    }

    private var lastSessionAt = 0L
    private var fatal: String? = null

    fun explore(root: String): ExploreResult {
        val result = ExploreResult(root)
        if (!ExploreGuard.ROOT_CODE.matches(root)) {
            result.stoppedReason = "code racine invalide"
            return result
        }
        val seen = HashSet<String>()
        visit(root, emptyList(), emptyList(), result, seen)
        result.stoppedReason = result.stoppedReason ?: fatal
        return result
    }

    private fun halted(result: ExploreResult): Boolean {
        if (fatal != null) return true
        if (stopRequested()) { fatal = "arret demande"; return true }
        if (result.nodes.size >= maxNodes) { fatal = "limite de $maxNodes ecrans"; return true }
        return false
    }

    // Rejoue le chemin depuis la racine (une session) et lit l'ecran atteint.
    private fun open(root: String, path: List<String>): Screen {
        val wait = lastSessionAt + minGapMs - now()
        if (lastSessionAt != 0L && wait > 0) sleep(wait)
        lastSessionAt = now()
        var screen = port.dial(root, simSlot, STEP_TIMEOUT_MS)
        for (key in path) {
            if (screen.text == null || screen.status != "WAITING_INPUT") break
            screen = port.reply(key, STEP_TIMEOUT_MS)
        }
        return screen
    }

    private fun visit(
        root: String, path: List<String>, labels: List<String>, result: ExploreResult, seen: MutableSet<String>,
    ) {
        if (halted(result)) return
        result.sessions++
        val screen = try { open(root, path) } finally { runCatching { port.cancel() } }
        val text = screen.text ?: ""
        if (ExploreGuard.isErrorScreen(screen)) {
            result.nodes += ExploreNode(path, labels, screen.status, text, emptyList(), "ecran d'erreur ou de saturation", emptyMap())
            fatal = "ecran d'erreur ou de saturation : ${text.take(80).ifEmpty { screen.error ?: screen.status }}"
            return
        }
        val opts = ExploreGuard.options(text)
        var stop = ExploreGuard.screenStop(screen)
        if (stop == null && path.size >= maxDepth) stop = "profondeur maximale $maxDepth"
        val blocked = linkedMapOf<String, String>()
        val safe = mutableListOf<UssdOption>()
        if (stop == null) {
            for (o in opts) {
                val why = ExploreGuard.optionBlock(o)
                if (why == null) safe += o else blocked[o.key] = why
            }
            // Meme menu atteint par un autre chemin : releve, pas redescendu.
            val sig = opts.joinToString("|") { ExploreGuard.normalize(it.label) }
            if (!seen.add(sig)) stop = "menu deja explore"
        }
        result.nodes += ExploreNode(path, labels, screen.status, text, opts, stop, blocked)
        if (stop != null) return
        for (o in safe) visit(root, path + o.key, labels + o.label, result, seen)
    }
}
