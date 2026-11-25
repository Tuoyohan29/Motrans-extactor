package ci.motrans.ussdbridge.wave

// Lecture PURE (aucun geste, aucun Android) des ecrans de Wave Business.
// Port fidele de wave_historique/screens.py (ordre 006).

data class Rect(val l: Int, val t: Int, val r: Int, val b: Int) {
    fun centerX() = (l + r) / 2
    fun centerY() = (t + b) / 2
    fun contains(x: Int, y: Int) = x in l until r && y in t until b
}

class UiNode(
    val text: String,
    val desc: String,
    val resourceId: String,
    val bounds: Rect?,
    val clickable: Boolean,
    val children: List<UiNode>,
) {
    /** Identifiant court : 'com.wave.business:id/amount' -> 'amount'. */
    val id: String get() = resourceId.substringAfterLast('/')

    /** Parcours en profondeur, noeud courant d'abord (ordre du dump). */
    fun walk(): Sequence<UiNode> = sequence {
        yield(this@UiNode)
        for (c in children) yieldAll(c.walk())
    }
}

data class HistoryEntry(val mainText: String, val amount: String, val subText: String, val bounds: Rect)

object WaveScreens {
    const val PACKAGE = "com.wave.business"
    const val HOME = "MerchantHomeActivity"
    const val RECEIPT = "MerchantReceiptActivity"
    const val LOCK = "RestrictedLockScreenActivity"

    // Boutons d'argent ou d'action : aucun appui ne doit jamais tomber dessus.
    val FORBIDDEN_TEXTS = listOf(
        "rembourser", "partager", "transfert", "payer marchand", "envoi de lien", "retrait",
        "encaisser", "coffre", "confirmer", "envoyer", "valider", "annuler la transaction",
    )

    fun texts(root: UiNode): List<String> = root.walk().map { it.text }.filter { it.isNotEmpty() }.toList()

    /** Type d'ecran d'apres le contenu : home / receipt / lock / other. */
    fun kind(root: UiNode): String {
        val ids = root.walk().map { it.id }.toSet()
        if ("user_history_item" in ids || ("settings" in ids && "amount" in ids)) return "home"
        if ("merchant_receipt_ammount" in ids) return "receipt"
        if (root.walk().any { it.text.lowercase().contains("code") }) return "lock"
        return "other"
    }

    /** Entrees visibles, du haut (recent) vers le bas. */
    fun historyEntries(root: UiNode): List<HistoryEntry> {
        val out = mutableListOf<HistoryEntry>()
        for (item in root.walk()) {
            if (item.id != "user_history_item") continue
            var main = ""
            var amount = ""
            var sub = ""
            for (n in item.walk()) when (n.id) {
                "main_text" -> main = n.text
                "amount" -> amount = n.text
                "sub_text" -> sub = n.text
            }
            val b = item.bounds
            if (main.isNotEmpty() && b != null) out += HistoryEntry(main, amount, sub, b)
        }
        return out.sortedBy { it.bounds.t }
    }

    fun entryText(e: HistoryEntry) = listOf(e.mainText, e.amount, e.subText).joinToString("\n")

    /** Detail d'un paiement (MerchantReceiptActivity) : libelle -> valeur, + 'montant' et 'libelle'. */
    fun receiptDetail(root: UiNode): Map<String, String> {
        val detail = linkedMapOf<String, String>()
        var label: String? = null
        val nodes = root.walk().toList()
        nodes.forEachIndexed { i, n ->
            when (n.id) {
                "attribute" -> label = n.text
                "Value" -> label?.takeIf { it.isNotEmpty() }?.let { detail[it] = n.text; label = null }
                "merchant_receipt_ammount" -> {
                    detail["montant"] = n.text
                    nodes.getOrNull(i + 1)?.text?.takeIf { it.isNotEmpty() }?.let { detail["libelle"] = it }
                }
            }
        }
        return detail
    }

    private fun bad(s: String): Boolean {
        val t = s.trim().lowercase()
        return FORBIDDEN_TEXTS.any { t.startsWith(it) }
    }

    /** Rectangles ou il est INTERDIT d'appuyer : boutons d'argent, Rembourser, Partager. */
    fun forbiddenRects(root: UiNode): List<Rect> {
        val rects = mutableListOf<Rect>()
        for (n in root.walk()) {
            val b = n.bounds ?: continue
            if (bad(n.text) || bad(n.desc) || "refund" in n.id.lowercase()) {
                rects += b
            } else if (n.clickable && n.walk().any { it !== n && (bad(it.text) || bad(it.desc)) }) {
                rects += b
            }
        }
        return rects
    }

    fun safePoint(root: UiNode, x: Int, y: Int): Boolean = forbiddenRects(root).none { it.contains(x, y) }
}
