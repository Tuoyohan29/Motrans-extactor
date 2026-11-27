package ci.motrans.ussdbridge.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CheckpointTest {
    private val html = "<!DOCTYPE html><html><title>Vercel Security Checkpoint</title></html>"

    @Test
    fun htmlEtCodesSontDesReessais() {
        assertEquals(SendResult.Retry, CentralClient.classify(403, html))
        assertEquals(SendResult.Retry, CentralClient.classify(429, html))
        assertEquals(SendResult.Retry, CentralClient.classify(503, html))
        assertEquals(SendResult.Retry, CentralClient.classify(403, "Vercel Security Checkpoint"))
        // un vrai 403 JSON de l'API reste un abandon
        assertEquals(SendResult.Drop(403), CentralClient.classify(403, "{\"error\":\"forbidden\"}"))
    }

    @Test
    fun attenteCroissanteAvecPlafondEtAlea() {
        var now = 1_000_000L
        val b = Backoff({ now }, { 0.0 })
        val waits = (1..6).map { b.onBlocked(); val r = b.remainingMs(); now += r; r }
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 300_000L, 300_000L, 300_000L), waits)
        b.onBlocked()
        assertTrue(b.isBlocked())
        b.onSuccess()
        assertFalse(b.isBlocked())
        val j = Backoff({ now }, { 0.2 })
        j.onBlocked()
        assertEquals(36_000L, j.remainingMs())
    }

    @Test
    fun evenementsGardesPuisRenvoyesAuRetour() {
        val blocked = java.util.concurrent.atomic.AtomicBoolean(true)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val thread = Thread {
            while (!server.isClosed) {
                try {
                    val s = server.accept()
                    s.use {
                        calls.incrementAndGet()
                        val inp = it.getInputStream()
                        val buf = ByteArray(8192)
                        inp.read(buf) // requete (petite) lue d'un bloc
                        val (code, body) = if (blocked.get()) 403 to html else 200 to "{}"
                        val bytes = body.toByteArray()
                        it.getOutputStream().write(("HTTP/1.1 $code X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray() + bytes)
                    }
                } catch (e: Exception) { }
            }
        }.also { it.isDaemon = true; it.start() }
        try {
            val client = CentralClient("http://127.0.0.1:${server.localPort}", "ext-1", "t")
            val box = Outbox(File.createTempFile("outbox", ".jsonl").also { it.delete() })
            (1..3).forEach { box.enqueue("events", JSONObject().put("seq", it)) }
            assertEquals(0, box.flush(client))
            assertEquals(3, box.size)                 // rien de perdu
            assertTrue(CentralClient.backoff.isBlocked())
            val n = calls.get()
            assertEquals(0, box.flush(client))        // pendant l'attente : aucune requete
            assertEquals(n, calls.get())
            blocked.set(false)
            CentralClient.backoff.onSuccess()         // fin de l'attente
            assertEquals(3, box.flush(client))
            assertEquals(0, box.size)
        } finally {
            CentralClient.backoff.onSuccess()
            server.close()
        }
    }
}
