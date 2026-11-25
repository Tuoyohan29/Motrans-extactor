package ci.motrans.ussdbridge.agent

import android.content.Context
import ci.motrans.ussdbridge.recipe.Screen
import ci.motrans.ussdbridge.recipe.UssdPort
import ci.motrans.ussdbridge.ussd.UssdController
import ci.motrans.ussdbridge.ussd.UssdScreen

// Branche l'executeur de recettes sur le vrai telephone.
class AndroidUssdPort(private val context: Context) : UssdPort {
    private fun map(s: UssdScreen) = Screen(s.status, s.message, s.error)

    override fun dial(code: String, simSlot: Int?, timeoutMs: Long) =
        map(UssdController.start(context, code, simSlot, timeoutMs))

    override fun awaitNext(timeoutMs: Long) = map(UssdController.awaitNext(timeoutMs))

    override fun reply(input: String, timeoutMs: Long) = map(UssdController.reply(input, timeoutMs))

    override fun cancel() = UssdController.cancel()
}
