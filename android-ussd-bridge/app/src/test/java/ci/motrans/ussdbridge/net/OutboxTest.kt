package ci.motrans.ussdbridge.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class OutboxTest {
    private fun tmp(): File = File.createTempFile("outbox", ".jsonl").also { it.delete() }

    @Test
    fun renvoiDansLOrdreEtSArreteAuPremierEchec() {
        val file = tmp()
        val box = Outbox(file)
        (1..4).forEach { box.enqueue("events", JSONObject().put("seq", it)) }
        val seen = mutableListOf<Int>()
        var fail = true
        val sent = box.flush(Transport { _, body ->
            val seq = JSONObject(body).getInt("seq")
            if (seq == 3 && fail) SendResult.Retry else { seen += seq; SendResult.Ok }
        })
        assertEquals(2, sent)
        assertEquals(listOf(1, 2), seen)
        assertEquals(2, box.size)
        fail = false
        box.flush(Transport { _, body -> seen += JSONObject(body).getInt("seq"); SendResult.Ok })
        assertEquals(listOf(1, 2, 3, 4), seen) // jamais de saut ni de desordre
        assertEquals(0, box.size)
    }

    @Test
    fun survitAuRedemarrage() {
        val file = tmp()
        Outbox(file).apply {
            enqueue("events", JSONObject().put("seq", 1))
            enqueue("operations/OP-1/result", JSONObject().put("outcome", "EXECUTED"))
        }
        val again = Outbox(file)
        assertEquals(2, again.size)
        val paths = mutableListOf<String>()
        again.flush(Transport { path, _ -> paths += path; SendResult.Ok })
        assertEquals(listOf("events", "operations/OP-1/result"), paths)
        assertEquals(0, Outbox(file).size)
    }

    @Test
    fun autre4xxAbandonne_5xxRetente() {
        assertEquals(SendResult.Ok, CentralClient.classify(204))
        assertEquals(SendResult.Retry, CentralClient.classify(503))
        assertEquals(SendResult.Retry, CentralClient.classify(429))
        assertEquals(SendResult.Retry, CentralClient.classify(408))
        assertEquals(SendResult.Retry, CentralClient.classify(-1))
        assertEquals(SendResult.Drop(400), CentralClient.classify(400))
        val box = Outbox(tmp())
        box.enqueue("events", JSONObject())
        val dropped = mutableListOf<Int>()
        box.flush(Transport { _, _ -> SendResult.Drop(422) }) { _, code -> dropped += code }
        assertEquals(listOf(422), dropped)
        assertEquals(0, box.size)
    }
}
