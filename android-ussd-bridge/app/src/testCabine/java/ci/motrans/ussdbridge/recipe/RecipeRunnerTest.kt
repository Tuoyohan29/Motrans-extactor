package ci.motrans.ussdbridge.recipe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakePort(private val script: MutableList<Screen>) : UssdPort {
    val dialed = mutableListOf<String>()
    val replies = mutableListOf<String>()
    var cancelled = 0
    override fun dial(code: String, simSlot: Int?, timeoutMs: Long): Screen { dialed += code; return script.removeAt(0) }
    override fun awaitNext(timeoutMs: Long): Screen = if (script.isEmpty()) Screen("TIMEOUT", null, "rien") else script.removeAt(0)
    override fun reply(input: String, timeoutMs: Long): Screen { replies += input; return script.removeAt(0) }
    override fun cancel() { cancelled++ }
}

private class Recorder : RunListener {
    val started = mutableListOf<String>()
    val screens = mutableListOf<String>()
    override fun onUssdStarted(code: String, simSlot: Int?, stepsMasked: List<String>) { started += code + "|" + stepsMasked.joinToString(",") }
    override fun onScreen(index: Int, screen: Screen) { screens += screen.text ?: "" }
}

class RecipeRunnerTest {
    private fun recipe(vararg steps: String) =
        Recipe.parse(JSONObject("""{"nom":"t","etapes":[${steps.joinToString(",")}]}"""))

    private fun op(extra: String = "") =
        JSONObject("""{"operationId":"OP-1","operator":"mtn","beneficiary":"0707070707","amount":500,"parameters":{"simSlot":0,"code":"12"}$extra}""")

    private fun menu(text: String) = Screen("WAITING_INPUT", text)

    @Test
    fun consultationDeBoutEnBout() {
        val port = FakePort(mutableListOf(menu("XTRATIME\n1.Info")))
        val rec = Recorder()
        val out = RecipeRunner(port, { null }, rec).run(
            op(), recipe("""{"composer":"*155#"}""", """{"attendre":"xtratime","delai":1}""", """{"annuler":true}"""), 0,
        )
        assertTrue(out is RunOutcome.Executed)
        assertEquals(listOf("*155#"), port.dialed)
        assertEquals(1, port.cancelled)
        assertEquals(listOf("XTRATIME\n1.Info"), rec.screens) // texte brut transmis tel quel
    }

    @Test
    fun repereRemplaceParLesChampsDeLOperation() {
        val port = FakePort(mutableListOf(menu("Menu"), menu("Numero ?"), menu("Montant ?"), menu("Confirmer ?")))
        val out = RecipeRunner(port, { null }, Recorder()).run(
            op(),
            recipe(
                """{"composer":"*144#"}""", """{"repondre":"1"}""", """{"repondre":"{beneficiary}"}""",
                """{"repondre":"{amount}"}""", """{"annuler":true}""",
            ),
            null,
        )
        assertTrue(out is RunOutcome.Executed)
        assertEquals(listOf("1", "0707070707", "500"), port.replies)
    }

    @Test
    fun pinInsereSeulementALEtapePinEtMasqueAilleurs() {
        val port = FakePort(mutableListOf(menu("Menu"), menu("PIN ?")))
        val rec = Recorder()
        val out = RecipeRunner(port, { "00000" }, rec).run(
            op(), recipe("""{"composer":"*100#"}""", """{"repondre":"{PIN}"}""", """{"annuler":true}"""), null,
        )
        assertTrue(out is RunOutcome.Executed)
        assertEquals(listOf("00000"), port.replies)           // envoye au telephone seulement
        assertFalse(rec.started.joinToString().contains("00000"))
        assertTrue(rec.started.single().contains("***"))        // masque dans l'evenement
        val log = (out as RunOutcome.Executed).log.joinToString()
        assertFalse(log.contains("00000"))
    }

    @Test
    fun pinAbsentRefuseAvantDeComposer() {
        val port = FakePort(mutableListOf())
        val out = RecipeRunner(port, { null }, Recorder()).run(
            op(), recipe("""{"composer":"*100#"}""", """{"repondre":"{PIN}"}"""), null,
        )
        assertEquals("MISSING_SECRET", (out as RunOutcome.NotExecuted).reason)
        assertTrue(port.dialed.isEmpty())
    }

    @Test
    fun pinNonNumeriqueRefuse() {
        val port = FakePort(mutableListOf())
        val out = RecipeRunner(port, { "12a4" }, Recorder()).run(
            op(), recipe("""{"composer":"*100#"}""", """{"repondre":"{PIN}"}"""), null,
        )
        assertEquals("INVALID_SECRET", (out as RunOutcome.NotExecuted).reason)
        assertTrue(port.dialed.isEmpty())
    }

    @Test
    fun repereInconnuRefuseAvantDeComposer() {
        val port = FakePort(mutableListOf())
        val out = RecipeRunner(port, { null }, Recorder()).run(
            op(), recipe("""{"composer":"*144*{inconnu}#"}"""), null,
        )
        assertEquals("UNKNOWN_PLACEHOLDER", (out as RunOutcome.NotExecuted).reason)
        assertTrue(port.dialed.isEmpty())
    }

    @Test
    fun valeurNonNumeriqueRefusee() {
        val port = FakePort(mutableListOf())
        val bad = JSONObject("""{"operationId":"OP-2","operator":"mtn","beneficiary":"07*1#"}""")
        val out = RecipeRunner(port, { null }, Recorder()).run(
            bad, recipe("""{"composer":"*144*{beneficiary}#"}"""), null,
        )
        assertEquals("UNKNOWN_PLACEHOLDER", (out as RunOutcome.NotExecuted).reason)
    }

    @Test
    fun repereParametreViaParam() {
        val port = FakePort(mutableListOf(menu("ok")))
        RecipeRunner(port, { null }, Recorder()).run(op(), recipe("""{"composer":"*1*{param.code}#"}""", """{"annuler":true}"""), null)
        assertEquals(listOf("*1*12#"), port.dialed)
    }

    @Test
    fun ecranAttenduAbsentDonneInterrompuEtAnnule() {
        val port = FakePort(mutableListOf(menu("Autre chose")))
        val out = RecipeRunner(port, { null }, Recorder()).run(
            op(), recipe("""{"composer":"*155#"}""", """{"attendre":"XTRATIME","delai":1}""", """{"annuler":true}"""), null,
        )
        assertTrue(out is RunOutcome.Interrupted)
        assertEquals("USSD_SENT", (out as RunOutcome.Interrupted).phase)
        assertTrue(port.cancelled >= 1)
    }

    @Test
    fun attendreAccepteUnEcranQuiArriveEnsuite() {
        val port = FakePort(mutableListOf(menu("Patientez"), menu("Votre solde")))
        val out = RecipeRunner(port, { null }, Recorder()).run(
            op(), recipe("""{"composer":"*155#"}""", """{"attendre":"solde","delai":5}""", """{"annuler":true}"""), null,
        )
        assertTrue(out is RunOutcome.Executed)
        assertEquals(2, (out as RunOutcome.Executed).screens.size)
    }

    @Test
    fun echecDuLancementEstNonExecute() {
        val port = FakePort(mutableListOf(Screen("FAILED", null, "permission")))
        val out = RecipeRunner(port, { null }, Recorder()).run(op(), recipe("""{"composer":"*155#"}"""), null)
        assertEquals("USSD_LAUNCH_FAILED", (out as RunOutcome.NotExecuted).reason)
    }

    @Test
    fun delaiDepasseApresComposerEstInterrompuPasNonExecute() {
        val port = FakePort(mutableListOf(Screen("TIMEOUT", null, "pas de reponse")))
        val out = RecipeRunner(port, { null }, Recorder()).run(op(), recipe("""{"composer":"*155#"}"""), null)
        assertTrue(out is RunOutcome.Interrupted) // le code est peut-etre parti : ne pas relancer
    }

    @Test
    fun arretDUrgenceInterromptAvantLEtape() {
        val port = FakePort(mutableListOf(menu("Menu")))
        var stop = false
        val runner = RecipeRunner(port, { null }, object : RunListener {
            override fun onUssdStarted(code: String, simSlot: Int?, stepsMasked: List<String>) {}
            override fun onScreen(index: Int, screen: Screen) { stop = true }
        }, { stop })
        val out = runner.run(op(), recipe("""{"composer":"*155#"}""", """{"repondre":"1"}"""), null)
        assertTrue(out is RunOutcome.Interrupted)
        assertTrue(port.replies.isEmpty())
    }

    @Test
    fun recetteInvalide() {
        val bad = listOf(
            """{"etapes":[]}""",
            """{"etapes":[{"repondre":"1"}]}""",
            """{"etapes":[{"composer":"*1#"},{"truc":1}]}""",
            """{"nom":"x"}""",
        )
        bad.forEach {
            val failed = runCatching { Recipe.parse(JSONObject(it)) }.exceptionOrNull()
            assertTrue(it, failed is RecipeException)
        }
    }
}
