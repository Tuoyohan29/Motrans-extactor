package ci.motrans.ussdbridge.explore

import ci.motrans.ussdbridge.recipe.Screen
import ci.motrans.ussdbridge.recipe.UssdPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Faux telephone : un arbre {chemin des touches -> texte}. Un chemin inconnu donne un ecran final.
private class TreePort(private val tree: Map<String, String>) : UssdPort {
    var path = ""
    val dials = mutableListOf<String>()
    val replies = mutableListOf<String>()
    private fun screen(): Screen {
        val text = tree[path] ?: return Screen("COMPLETED", "Fin.")
        return Screen("WAITING_INPUT", text)
    }
    override fun dial(code: String, simSlot: Int?, timeoutMs: Long): Screen { path = ""; dials += code; return screen() }
    override fun awaitNext(timeoutMs: Long) = Screen("TIMEOUT", null, "rien")
    override fun reply(input: String, timeoutMs: Long): Screen {
        replies += input
        path = if (path.isEmpty()) input else "$path/$input"
        return screen()
    }
    override fun cancel() {}
}

class UssdExplorerTest {
    private fun explorer(port: TreePort, sleeps: MutableList<Long> = mutableListOf(), clock: LongArray = longArrayOf(1000),
                         depth: Int = 6, nodes: Int = 80) =
        UssdExplorer(port, 0, sleep = { sleeps += it; clock[0] += it }, now = { clock[0] },
            maxDepth = depth, maxNodes = nodes)

    @Test
    fun n_envoie_jamais_une_option_de_confirmation_ou_de_prix() {
        val port = TreePort(mapOf(
            "" to "Menu\n1. Info compte\n2. Pass 500F\n3. Payer facture\n4. Emprunter",
            "1" to "Votre compte est actif.\n1. Details",
        ))
        val result = explorer(port).explore("#144#")
        assertTrue("seule la touche 1 doit partir : ${port.replies}", port.replies.all { it == "1" })
        assertTrue(port.replies.isNotEmpty())
        val root = result.nodes.first()
        assertEquals(setOf("2", "3", "4"), root.blockedOptions.keys)
    }

    @Test
    fun menu_avec_option_confirmer_ou_valider_ne_part_pas() {
        val port = TreePort(mapOf("" to "Achat\n1. Confirmer\n2. Valider\n3. Info"))
        val result = explorer(port).explore("*100#")
        assertTrue(port.replies.isEmpty())
        assertNotNull(result.nodes.single().stopReason)
    }

    @Test
    fun ecran_pin_ou_confirmation_arrete_la_branche_avant() {
        val port = TreePort(mapOf(
            "" to "Menu\n1. Solde\n2. Info",
            "1" to "Entrez votre code PIN\n1. Suite",
            "2" to "Confirmez l'achat de 1Go\n1. Suite",
        ))
        val result = explorer(port).explore("*100#")
        assertEquals(listOf("1", "2"), port.replies)
        val stopped = result.nodes.filter { it.path.isNotEmpty() }
        assertTrue(stopped.all { it.stopReason != null })
        assertEquals(3, result.nodes.size)
    }

    @Test
    fun menu_avec_options_oui_non_est_une_confirmation() {
        val screen = Screen("WAITING_INPUT", "Voulez-vous continuer ?\n1. Oui\n2. Non")
        assertNotNull(ExploreGuard.screenStop(screen))
    }

    @Test
    fun validite_n_est_pas_un_mot_d_arret_mais_pin_oui() {
        assertNull(ExploreGuard.optionBlock(UssdOption("1", "Validité des pass")))
        assertNull(ExploreGuard.optionBlock(UssdOption("2", "Mon solde")))
        assertNotNull(ExploreGuard.optionBlock(UssdOption("1", "Oui")))
        assertNotNull(ExploreGuard.optionBlock(UssdOption("1", "Saisir PIN")))
        assertNotNull(ExploreGuard.optionBlock(UssdOption("1", "Code secret")))
        assertNotNull(ExploreGuard.optionBlock(UssdOption("1", "1 000 FCFA - 5 Go")))
        assertNotNull(ExploreGuard.optionBlock(UssdOption("0", "Retour")))
        assertNotNull(ExploreGuard.optionBlock(UssdOption("#", "Suite")))
    }

    @Test
    fun seules_des_touches_numeriques_lues_dans_le_menu_sont_envoyees() {
        val port = TreePort(mapOf(
            "" to "Menu\n1. A\n2. B",
            "1" to "A\n1. A1\n2. A2", "2" to "B\n1. B1",
        ))
        explorer(port).explore("*100#")
        assertTrue(port.replies.isNotEmpty())
        assertTrue(port.replies.all { Regex("^[0-9]{1,2}$").matches(it) })
    }

    @Test
    fun profondeur_limitee() {
        // Arbre infini : chaque niveau propose 1 et 2 avec un libelle different.
        val tree = HashMap<String, String>()
        fun fill(p: String, d: Int) {
            if (d > 9) return
            tree[p] = "Niveau $p\n1. Alpha $d\n2. Beta $d"
            fill(if (p.isEmpty()) "1" else "$p/1", d + 1)
        }
        fill("", 0)
        val port = TreePort(tree)
        val result = explorer(port, depth = 3).explore("*100#")
        assertTrue(result.nodes.all { it.path.size <= 3 })
        assertTrue(port.replies.size < 100)
    }

    @Test
    fun profondeur_par_defaut_est_six() {
        assertEquals(6, UssdExplorer.MAX_DEPTH)
        assertEquals(20_000L, UssdExplorer.MIN_GAP_MS)
    }

    @Test
    fun ecran_d_erreur_arrete_toute_l_exploration() {
        val port = TreePort(mapOf(
            "" to "Menu\n1. A\n2. B",
            "1" to "Service indisponible, reessayez plus tard.",
            "2" to "B\n1. B1",
        ))
        val result = explorer(port).explore("*100#")
        assertTrue(result.stoppedReason!!.contains("erreur"))
        assertFalse(port.replies.contains("2"))
    }

    @Test
    fun une_session_toutes_les_20_secondes_au_plus() {
        val port = TreePort(mapOf("" to "Menu\n1. A\n2. B", "1" to "A\n1. X", "2" to "B\n1. Y"))
        val sleeps = mutableListOf<Long>()
        val clock = longArrayOf(1000)
        val starts = mutableListOf<Long>()
        val ex = UssdExplorer(object : UssdPort by port {
            override fun dial(code: String, simSlot: Int?, timeoutMs: Long): Screen { starts += clock[0]; return port.dial(code, simSlot, timeoutMs) }
        }, 0, sleep = { sleeps += it; clock[0] += it }, now = { clock[0] })
        ex.explore("*100#")
        assertTrue(starts.size >= 3)
        starts.zipWithNext().forEach { (a, b) -> assertTrue("ecart ${b - a}", b - a >= 20_000L) }
    }

    @Test
    fun arret_d_urgence_stoppe_l_exploration() {
        val port = TreePort(mapOf("" to "Menu\n1. A\n2. B"))
        var stop = false
        val clock = longArrayOf(1000)
        val ex = UssdExplorer(port, 0, stopRequested = { stop }, sleep = { clock[0] += it }, now = { clock[0] })
        stop = true
        val result = ex.explore("*100#")
        assertEquals(0, port.dials.size)
        assertEquals("arret demande", result.stoppedReason)
    }

    @Test
    fun code_racine_invalide_refuse() {
        val port = TreePort(emptyMap())
        val result = explorer(port).explore("0707070707")
        assertEquals(0, port.dials.size)
        assertEquals("code racine invalide", result.stoppedReason)
    }
}
