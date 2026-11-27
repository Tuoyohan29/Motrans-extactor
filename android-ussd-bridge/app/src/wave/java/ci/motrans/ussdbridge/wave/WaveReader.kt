package ci.motrans.ussdbridge.wave

import org.json.JSONObject
import java.security.MessageDigest

class Unexpected(val reason: String, val msg: String = reason) : Exception(msg)

/** Ce que le lecteur peut faire du telephone. Les seuls gestes : appui sur une entree, retour, glissement. */
interface WavePhone {
    /** (paquet, nom court de l'activite) au premier plan ; (null, null) si inconnu. */
    fun foreground(): Pair<String?, String?>
    fun root(): UiNode?
    fun tap(x: Int, y: Int)
    fun back()
    fun swipeDown()
    fun launch(pkg: String)
    fun awake(): Boolean
    fun wake()
    fun locked(): Boolean
    fun sleep(sec: Double)
}

/** (kind, reason/key, payload) : kind = "event" (un paiement) ou "alert". */
fun interface WaveSink { fun emit(kind: String, key: String, payload: JSONObject) }

/**
 * Un cycle de lecture de l'historique Wave Business. LECTURE SEULE.
 * Gestes (tous passes par [gate]) : appui sur une entree d'historique de l'accueil, retour, glissement
 * vers le bas pour rafraichir. Jamais de saisie de texte, jamais d'appui hors liste (safePoint).
 */
class WaveReader(
    private val phone: WavePhone,
    private val sink: WaveSink,
    private val wakeWait: Double = 1.5,
    private val navWait: Double = 0.8,
    private val lockWait: Double = 15.0,
    private val maxEntries: Int = 10,
) {
    val seen = linkedSetOf<String>()
    val taps = mutableListOf<Pair<Int, Int>>()

    private fun focus() = phone.foreground()

    private fun gate(vararg allowed: String) {
        val (pkg, cls) = focus()
        if (pkg != WaveScreens.PACKAGE) throw Unexpected("hors_wave", "premier plan : $pkg")
        if (cls !in allowed) throw Unexpected("ecran_inattendu", "activite $cls, attendue ${allowed.joinToString("/")}")
    }

    private fun waitActivity(name: String, tries: Int = 6): Boolean {
        repeat(tries) {
            if (focus() == WaveScreens.PACKAGE to name) return true
            phone.sleep(navWait)
        }
        return false
    }

    private fun recover(): Boolean {
        repeat(3) {
            val (pkg, cls) = focus()
            if (pkg != WaveScreens.PACKAGE) return false
            if (cls == WaveScreens.HOME) return true
            if (cls == WaveScreens.LOCK) return false
            phone.back()
            phone.sleep(navWait)
        }
        return focus() == WaveScreens.PACKAGE to WaveScreens.HOME
    }

    private fun prepare() {
        if (!phone.awake()) {
            phone.wake()
            phone.sleep(wakeWait)
        }
        if (phone.locked()) throw Unexpected("ecran_verrouille", "ecran verrouille : aucun code saisi")
        var (pkg, cls) = focus()
        if (cls == WaveScreens.LOCK) {
            var gone = false
            for (i in 0 until (lockWait / maxOf(navWait, 0.1)).toInt()) {
                phone.sleep(navWait)
                if (focus().second != WaveScreens.LOCK) { gone = true; break }
            }
            if (!gone) throw Unexpected("ecran_code_wave", "RestrictedLockScreenActivity persiste : aucun code saisi")
            focus().let { pkg = it.first; cls = it.second }
        }
        if (pkg != WaveScreens.PACKAGE) {
            sink.emit("alert", "appli_fermee", JSONObject().put("message", "Wave Business au second plan ou ferme (premier plan : $pkg)"))
            phone.launch(WaveScreens.PACKAGE) // lancement seulement ; aucun geste dans l'appli precedente
            phone.sleep(wakeWait * 2)
            if (!waitActivity(WaveScreens.HOME, 8)) {
                if (focus().second == WaveScreens.LOCK) throw Unexpected("ecran_code_wave", "RestrictedLockScreenActivity apres lancement")
                if (focus().first != WaveScreens.PACKAGE || !recover()) throw Unexpected("ecran_inattendu", "accueil Wave introuvable apres lancement")
            }
        } else if (cls != WaveScreens.HOME) {
            sink.emit("alert", "ecran_inattendu", JSONObject().put("message", "Wave sur $cls, retour accueil"))
            if (!recover()) throw Unexpected("ecran_inattendu", "retour accueil impossible")
        }
    }

    private fun homeRoot(): UiNode = phone.root() ?: throw Unexpected("ecran_inattendu", "contenu de l'ecran illisible")

    /** Cle d'une entree = hachage du texte + rang d'occurrence depuis le bas (memes paiements a la meme minute). */
    fun keys(entries: List<HistoryEntry>): List<String> {
        val counts = HashMap<String, Int>()
        val keys = arrayOfNulls<String>(entries.size)
        for (i in entries.indices.reversed()) {
            val h = sha256(WaveScreens.entryText(entries[i])).substring(0, 20)
            val n = (counts[h] ?: 0) + 1
            counts[h] = n
            keys[i] = "$h#$n"
        }
        return keys.map { it!! }
    }

    /** Nombre de paiements envoyes. Leve [Unexpected] si le cycle est interrompu. */
    fun runCycle(): Int {
        prepare()
        gate(WaveScreens.HOME)
        phone.swipeDown() // rafraichir : navigation, pas un bouton
        phone.sleep(navWait * 2)
        var root = homeRoot()
        // Apres le rafraichissement la liste se recharge : attendre qu'elle reapparaisse (6 lectures max).
        var waits = 0
        while (WaveScreens.kind(root) == "home" && WaveScreens.historyEntries(root).isEmpty() && waits++ < 6) {
            phone.sleep(navWait)
            gate(WaveScreens.HOME)
            root = homeRoot()
        }
        if (WaveScreens.kind(root) != "home") throw Unexpected("ecran_inattendu", "l'accueil Wave n'affiche pas l'historique")
        var sent = 0
        while (sent < maxEntries) {
            val entries = WaveScreens.historyEntries(root)
            val keys = keys(entries)
            val todo = entries.zip(keys).filter { it.second !in seen }
            android.util.Log.i("WaveReader", "entrees=${entries.size} a_lire=${todo.size} deja_vues=${seen.size}")
            if (todo.isEmpty()) break
            val (e, k) = todo.last() // le plus ancien non lu : l'ordre d'arrivee est conserve
            sent += readOne(root, e, k)
            root = homeRoot()
            if (WaveScreens.kind(root) != "home") throw Unexpected("ecran_inattendu", "retour a l'accueil non confirme")
        }
        gate(WaveScreens.HOME)
        return sent
    }

    private fun readOne(root: UiNode, entry: HistoryEntry, key: String): Int {
        val x = entry.bounds.centerX()
        val y = entry.bounds.centerY()
        if (!WaveScreens.safePoint(root, x, y)) throw Unexpected("appui_interdit", "le point d'appui touche un bouton interdit")
        gate(WaveScreens.HOME)
        taps += x to y
        phone.tap(x, y)
        if (!waitActivity(WaveScreens.RECEIPT)) throw Unexpected("ecran_inattendu", "le detail du paiement ne s'est pas ouvert")
        val droot = phone.root() ?: throw Unexpected("ecran_inattendu", "detail illisible")
        val detail = WaveScreens.receiptDetail(droot)
        gate(WaveScreens.RECEIPT) // retour par la touche, jamais d'appui dans le detail
        phone.back()
        phone.sleep(navWait)
        if (!waitActivity(WaveScreens.HOME)) throw Unexpected("ecran_inattendu", "le retour du detail n'a pas rejoint l'accueil")
        val detailJson = JSONObject()
        detail.forEach { (k, v) -> detailJson.put(k, v) }
        val payload = JSONObject()
            .put("source", "wave_business_history")
            .put("key", key)
            .put("text", WaveScreens.entryText(entry))
            .put("entry", JSONObject().put("mainText", entry.mainText).put("amount", entry.amount).put("subText", entry.subText))
            .put("detailText", WaveScreens.texts(droot).joinToString("\n"))
            .put("detail", detailJson)
        sink.emit("event", key, payload)
        seen += key
        return 1
    }

    /** runCycle + recuperation : (nombre envoye, raison d'echec ou null). */
    fun cycleSafe(): Pair<Int, String?> = try {
        runCycle() to null
    } catch (u: Unexpected) {
        sink.emit("alert", u.reason, JSONObject().put("message", u.msg))
        runCatching { if (focus().first == WaveScreens.PACKAGE) recover() }
        0 to u.reason
    }

    companion object {
        fun sha256(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
