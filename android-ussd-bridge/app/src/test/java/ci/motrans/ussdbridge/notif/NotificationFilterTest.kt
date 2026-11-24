package ci.motrans.ussdbridge.notif

import ci.motrans.ussdbridge.agent.AgentLoop
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationFilterTest {
    private val defaults = NotificationFilter.DEFAULT_PACKAGES

    @Test fun waveBusinessPasse() = assertTrue(NotificationFilter.allowed("com.wave.business", defaults))

    @Test fun autrePaquetIgnore() {
        assertFalse(NotificationFilter.allowed("com.whatsapp", defaults))
        assertFalse(NotificationFilter.allowed(null, defaults))
        assertFalse(NotificationFilter.allowed("com.wave.business.fake", defaults))
    }

    @Test fun listeVenueDuServeur() {
        val set = NotificationFilter.packagesFrom(JSONArray().put("com.wave.business").put("ci.autre"))!!
        assertTrue(NotificationFilter.allowed("ci.autre", set))
        assertNull(NotificationFilter.packagesFrom(JSONArray()))
        assertNull(NotificationFilter.packagesFrom(null))
    }

    @Test fun payloadTexteBrutSansAnalyse() {
        val text = "Paiement À DISTANCE reçu: Nom Prenom (07XXXXXX28) a payé 1F le 24/11/2026 10h05."
        val p = NotificationFilter.payload("com.wave.business", "transaction_receipts", "Paiement réussi!", text, null, 1000L, "iso")
        assertEquals(text, p.getString("text"))
        assertEquals("transaction_receipts", p.getString("channel"))
        assertTrue(p.isNull("bigText"))
        assertEquals(1000L, p.getLong("postTime"))
        assertEquals(setOf("package", "channel", "title", "text", "bigText", "postTime", "postedAt"), p.keySet())
    }

    @Test fun intervalleHeartbeat() {
        assertEquals(30_000L, AgentLoop.intervalMs(0))
        assertEquals(45_000L, AgentLoop.intervalMs(45))
        assertEquals(30_000L, AgentLoop.intervalMs(1))
        assertEquals(30_000L, AgentLoop.intervalMs(99999))
    }
}
