package ci.motrans.ussdbridge.recipe

import org.json.JSONArray
import org.json.JSONObject

// Une etape de recette (format des fichiers recettes/*.json, cles en francais).
sealed class Step {
    data class Dial(val code: String) : Step()
    data class Wait(val pattern: String, val timeoutSec: Int) : Step()
    data class Reply(val input: String) : Step()
    object Cancel : Step()
}

class RecipeException(val reason: String, message: String) : Exception(message)

// Recette envoyee par le serveur avec l'operation : `recipe.etapes` (ou `recipe.steps`).
// L'appli l'execute telle quelle ; elle ne decide jamais du succes.
data class Recipe(val name: String, val steps: List<Step>) {
    companion object {
        const val DEFAULT_WAIT_SEC = 20

        fun parse(json: JSONObject): Recipe {
            val array: JSONArray = json.optJSONArray("etapes") ?: json.optJSONArray("steps")
                ?: throw RecipeException("INVALID_OPERATION", "recette sans etapes")
            val steps = mutableListOf<Step>()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i)
                    ?: throw RecipeException("INVALID_OPERATION", "etape $i invalide")
                steps += when {
                    o.has("composer") -> Step.Dial(o.getString("composer"))
                    o.has("attendre") -> Step.Wait(
                        o.getString("attendre"),
                        o.optInt("delai", DEFAULT_WAIT_SEC),
                    )
                    o.has("repondre") -> Step.Reply(o.getString("repondre"))
                    o.optBoolean("annuler", false) -> Step.Cancel
                    else -> throw RecipeException("INVALID_OPERATION", "etape $i inconnue")
                }
            }
            if (steps.isEmpty() || steps[0] !is Step.Dial) {
                throw RecipeException("INVALID_OPERATION", "la recette doit commencer par composer")
            }
            return Recipe(json.optString("nom", "recette"), steps)
        }
    }
}
