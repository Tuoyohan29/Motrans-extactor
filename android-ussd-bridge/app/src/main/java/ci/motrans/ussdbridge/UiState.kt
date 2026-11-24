package ci.motrans.ussdbridge

import ci.motrans.ussdbridge.agent.Agent
import ci.motrans.ussdbridge.ussd.UssdController

// Etat affiche (voyant + notification). Lecture seule de l'agent : aucune logique metier ici.
enum class Etat { ON, OFF, BAD }

object UiState {
    /** Vert = en service, gris = arrete ou a regler, rouge = probleme. */
    fun etat(): Etat = when {
        !BridgeForegroundService.running || Agent.store.stopped || !Agent.store.configured -> Etat.OFF
        Agent.status == "ERROR" || Agent.status == "OFFLINE" || !UssdController.accessibilityEnabled -> Etat.BAD
        else -> Etat.ON
    }
}
