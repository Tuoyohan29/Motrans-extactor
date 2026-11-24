package ci.motrans.ussdbridge.recipe

import org.json.JSONObject

// Un ecran USSD : texte BRUT tel qu'affiche, et s'il attend une saisie.
data class Screen(val status: String, val text: String?, val error: String? = null)

// Ce que l'executeur utilise du telephone (reel : UssdController ; tests : faux).
interface UssdPort {
    fun dial(code: String, simSlot: Int?, timeoutMs: Long): Screen
    fun awaitNext(timeoutMs: Long): Screen
    fun reply(input: String, timeoutMs: Long): Screen
    fun cancel()
}

// Le PIN vit dans le Keystore ; l'executeur ne le recoit que par ce fournisseur.
fun interface PinProvider { fun pin(): String? }

// Evenements emis vers le serveur (la file d'envoi les numerote).
interface RunListener {
    fun onUssdStarted(code: String, simSlot: Int?, stepsMasked: List<String>)
    fun onScreen(index: Int, screen: Screen)
}

sealed class RunOutcome {
    // Le code est parti, toutes les etapes sont passees. Ne veut PAS dire "reussi".
    data class Executed(val screens: List<Screen>, val log: List<String>) : RunOutcome()
    // Rien n'est parti chez l'operateur.
    data class NotExecuted(val reason: String, val detail: String) : RunOutcome()
    // Le code est parti mais la suite est inconnue : ne pas relancer.
    data class Interrupted(
        val phase: String,
        val detail: String,
        val screens: List<Screen>,
        val log: List<String>,
    ) : RunOutcome()
}

class RecipeRunner(
    private val port: UssdPort,
    private val pinProvider: PinProvider,
    private val listener: RunListener,
    private val stopRequested: () -> Boolean = { false },
) {
    companion object {
        const val PIN_MASK = "***"
        private val SAFE_VALUE = Regex("^\\+?[0-9]{1,20}$")
        private val PLACEHOLDER = Regex("\\{([A-Za-z0-9_.]+)\\}")
        private val PIN_NAMES = setOf("PIN", "secret.pin")
    }

    private fun usesPin(template: String) =
        PLACEHOLDER.findAll(template).any { it.groupValues[1] in PIN_NAMES }

    // Remplace {champ} par la valeur de l'operation (chiffres uniquement) ou {PIN}.
    // masked = vrai : le PIN n'est pas lu, il est remplace par ***.
    internal fun resolve(template: String, operation: JSONObject, masked: Boolean): String {
        val params = operation.optJSONObject("parameters") ?: JSONObject()
        return PLACEHOLDER.replace(template) { m ->
            val name = m.groupValues[1]
            if (name in PIN_NAMES) {
                if (masked) return@replace PIN_MASK
                val pin = pinProvider.pin()
                if (pin.isNullOrEmpty()) throw RecipeException("MISSING_SECRET", "PIN absent du telephone")
                if (!pin.all { it.isDigit() }) throw RecipeException("INVALID_SECRET", "PIN invalide")
                return@replace pin
            }
            val key = name.removePrefix("param.")
            val raw: Any = when {
                key != "parameters" && key != "recipe" && operation.has(key) && !operation.isNull(key) -> operation.get(key)
                params.has(key) && !params.isNull(key) -> params.get(key)
                else -> throw RecipeException("UNKNOWN_PLACEHOLDER", "repere inconnu : {$name}")
            }
            val text = raw.toString()
            if (!SAFE_VALUE.matches(text)) {
                throw RecipeException("UNKNOWN_PLACEHOLDER", "valeur non numerique pour {$name}")
            }
            text
        }
    }

    fun run(operation: JSONObject, recipe: Recipe, simSlot: Int?): RunOutcome {
        val steps = recipe.steps
        val masked: List<String>
        try {
            // Tout repere doit se resoudre AVANT de composer ; le PIN doit exister.
            masked = steps.map {
                when (it) {
                    is Step.Dial -> resolve(it.code, operation, true)
                    is Step.Reply -> resolve(it.input, operation, true)
                    is Step.Wait -> "attendre:${it.pattern}"
                    Step.Cancel -> "annuler"
                }
            }
            steps.forEach {
                val template = when (it) {
                    is Step.Dial -> it.code
                    is Step.Reply -> it.input
                    else -> return@forEach
                }
                if (usesPin(template)) resolve(template, operation, false)
            }
        } catch (e: RecipeException) {
            return RunOutcome.NotExecuted(e.reason, e.message ?: "")
        }

        val screens = mutableListOf<Screen>()
        val log = mutableListOf<String>()
        var current: Screen? = null
        var launched = false

        fun interrupted(detail: String): RunOutcome {
            runCatching { port.cancel() }
            return RunOutcome.Interrupted(if (launched) "USSD_SENT" else "USSD_LAUNCHING", detail, screens, log)
        }
        fun record(screen: Screen) {
            screens += screen
            listener.onScreen(screens.size - 1, screen)
            current = screen
        }

        for ((i, step) in steps.withIndex()) {
            if (stopRequested()) return interrupted("arret d'urgence")
            try {
                when (step) {
                    is Step.Dial -> {
                        val code = resolve(step.code, operation, false)
                        listener.onUssdStarted(masked[i], simSlot, masked)
                        launched = true
                        val screen = port.dial(code, simSlot, 40_000L)
                        log += "composer ${masked[i]} -> ${screen.status}"
                        if (screen.text == null) {
                            return if (screen.status == "FAILED") {
                                RunOutcome.NotExecuted("USSD_LAUNCH_FAILED", screen.error ?: "echec du lancement")
                            } else {
                                interrupted("${screen.status}: ${screen.error ?: ""}")
                            }
                        }
                        record(screen)
                    }
                    is Step.Wait -> {
                        val regex = Regex(step.pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                        var matched = current?.text?.let { regex.containsMatchIn(it) } == true
                        val deadline = System.currentTimeMillis() + step.timeoutSec * 1000L
                        while (!matched) {
                            val left = deadline - System.currentTimeMillis()
                            if (left <= 0 || stopRequested()) break
                            val next = port.awaitNext(left)
                            val text = next.text ?: break
                            record(next)
                            matched = regex.containsMatchIn(text)
                        }
                        log += "attendre /${step.pattern}/ -> ${if (matched) "ok" else "absent"}"
                        if (!matched) return interrupted("ecran attendu absent : ${step.pattern}")
                    }
                    is Step.Reply -> {
                        val input = resolve(step.input, operation, false)
                        val screen = port.reply(input, 40_000L)
                        log += "repondre ${masked[i]} -> ${screen.status}"
                        if (screen.text == null) return interrupted("${screen.status}: ${screen.error ?: ""}")
                        record(screen)
                    }
                    Step.Cancel -> {
                        port.cancel()
                        log += "annuler"
                    }
                }
            } catch (e: RecipeException) {
                return if (launched) interrupted(e.message ?: e.reason)
                else RunOutcome.NotExecuted(e.reason, e.message ?: "")
            }
        }
        return RunOutcome.Executed(screens, log)
    }
}
