package ci.motrans.ussdbridge.wave

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

// Garde-fous du lecteur Wave, sur les VRAIS dumps uiautomator de l'ordre 006 (tests/fixtures).
class WaveGuardTest {
    private val fixtures = File("../../tests/fixtures")

    private fun load(name: String): UiNode {
        val xml = File(fixtures, name).readText(Charsets.UTF_8)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(xml.substring(xml.indexOf("<hierarchy")).byteInputStream(Charsets.UTF_8))
        return convert(doc.documentElement)
    }

    private val boundsRe = Regex("\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]")

    private fun convert(e: Element): UiNode {
        val kids = (0 until e.childNodes.length).map { e.childNodes.item(it) }
            .filterIsInstance<Element>().filter { it.tagName == "node" }.map { convert(it) }
        val b = boundsRe.matchEntire(e.getAttribute("bounds"))?.groupValues?.drop(1)?.map { it.toInt() }
        return UiNode(
            e.getAttribute("text"), e.getAttribute("content-desc"), e.getAttribute("resource-id"),
            b?.let { Rect(it[0], it[1], it[2], it[3]) }, e.getAttribute("clickable") == "true", kids,
        )
    }

    private val home by lazy { load("wave_history_home.xml") }
    private val detail by lazy { load("wave_history_detail.xml") }
    private val lock by lazy { load("wave_history_lock.xml") }

    // ---- lecture des ecrans --------------------------------------------------------
    @Test fun entryFormat() {
        val e = WaveScreens.historyEntries(home)
        assertEquals(1, e.size)
        assertEquals("Vendu à Test S 07 00 00 00 00", e[0].mainText)
        assertEquals("2F", e[0].amount)
        assertEquals("25 nov., 08:50 • Test Client", e[0].subText)
    }

    @Test fun detailAndKinds() {
        val d = WaveScreens.receiptDetail(detail)
        assertEquals("T_GS7L6HFWA4VL7OZA", d["ID de transaction"])
        assertEquals("25 novembre 2026 08:50", d["Date et heure"])
        assertEquals("2F", d["Montant net"])
        assertEquals("07 00 00 00 00", d["Client"])
        assertEquals("home", WaveScreens.kind(home))
        assertEquals("receipt", WaveScreens.kind(detail))
        assertEquals("lock", WaveScreens.kind(lock))
    }

    // ---- appuis interdits ----------------------------------------------------------
    @Test fun rembourserAndPartagerAreForbidden() {
        for (label in listOf("Rembourser", "Partager")) {
            val n = detail.walk().first { it.text == label }
            assertFalse(label, WaveScreens.safePoint(detail, n.bounds!!.centerX(), n.bounds!!.centerY()))
        }
        assertFalse(WaveScreens.safePoint(detail, 110, 390)) // conteneur cliquable de Rembourser
    }

    @Test fun moneyButtonsOfHomeAreForbidden() {
        for (n in home.walk()) {
            if (n.text.lowercase() in listOf("transfert", "payer marchand", "envoi de lien", "retrait", "coffre")) {
                assertFalse(n.text, WaveScreens.safePoint(home, n.bounds!!.centerX(), n.bounds!!.centerY()))
            }
        }
        val e = WaveScreens.historyEntries(home)[0]
        assertTrue(WaveScreens.safePoint(home, e.bounds.centerX(), e.bounds.centerY()))
    }

    @Test fun identicalPaymentsGetDistinctKeys() {
        val e = WaveScreens.historyEntries(home)[0]
        val keys = WaveReader(FakePhone(), WaveSink { _, _, _ -> }).keys(listOf(e, e))
        assertEquals(2, keys.toSet().size)
    }

    // ---- le lecteur, telephone simule ----------------------------------------------
    inner class FakePhone(
        var cls: String? = WaveScreens.HOME,
        var pkg: String? = WaveScreens.PACKAGE,
        var awake: Boolean = true,
        var locked: Boolean = false,
        var stuckOnHome: Boolean = false,
    ) : WavePhone {
        val gestures = mutableListOf<String>()
        val taps = mutableListOf<Pair<Int, Int>>()
        override fun foreground() = pkg to cls
        override fun root() = if (cls == WaveScreens.RECEIPT) detail else home
        override fun tap(x: Int, y: Int) {
            gestures += "tap"; taps += x to y
            if (cls == WaveScreens.HOME && !stuckOnHome) cls = WaveScreens.RECEIPT
        }
        override fun back() { gestures += "back"; if (cls == WaveScreens.RECEIPT) cls = WaveScreens.HOME }
        override fun swipeDown() { gestures += "swipe" }
        override fun launch(pkg: String) { gestures += "launch:$pkg"; this.pkg = pkg; cls = WaveScreens.HOME }
        override fun awake() = awake
        override fun wake() { gestures += "wake"; awake = true }
        override fun locked() = locked
        override fun sleep(sec: Double) {}
    }

    private class Out {
        val events = mutableListOf<JSONObject>()
        val alerts = mutableListOf<String>()
        val sink = WaveSink { kind, key, payload -> if (kind == "event") events += payload else alerts += key }
    }

    @Test fun readsNewEntryOnceThenNothing() {
        val ph = FakePhone(); val out = Out(); val r = WaveReader(ph, out.sink)
        assertEquals(1 to null, r.cycleSafe())
        assertEquals(1, out.events.size)
        assertEquals("T_GS7L6HFWA4VL7OZA", out.events[0].getJSONObject("detail").getString("ID de transaction"))
        assertTrue(out.events[0].getString("text").contains("2F"))
        assertEquals(WaveScreens.HOME, ph.cls)
        val taps = ph.taps.size
        assertEquals(0 to null, r.cycleSafe())
        assertEquals(taps, ph.taps.size) // rien de nouveau : aucun appui
    }

    @Test fun tapsNeverOnForbiddenAndOnlyBackInDetail() {
        val ph = FakePhone(); val r = WaveReader(ph, Out().sink)
        r.cycleSafe()
        assertTrue(ph.taps.isNotEmpty())
        for ((x, y) in ph.taps) {
            assertTrue(WaveScreens.safePoint(home, x, y))
            assertTrue(WaveScreens.safePoint(detail, x, y)) // ni Rembourser ni Partager
        }
        assertTrue(ph.gestures.all { it in setOf("swipe", "tap", "back") })
        assertEquals("back", ph.gestures[ph.gestures.indexOf("tap") + 1]) // dans le detail : retour seul
    }

    @Test fun otherAppIsNeverTouchedOnlyWaveLaunched() {
        val ph = FakePhone(pkg = "com.whatsapp.w4b", cls = "HomeActivity"); val out = Out()
        WaveReader(ph, out.sink).cycleSafe()
        assertTrue(out.alerts.contains("appli_fermee"))
        assertEquals("launch:com.wave.business", ph.gestures.first()) // aucun geste avant le lancement
    }

    @Test fun lockedScreenAlertsAndDoesNothing() {
        val ph = FakePhone(locked = true); val out = Out()
        assertEquals(0 to "ecran_verrouille", WaveReader(ph, out.sink).cycleSafe())
        assertEquals(listOf("ecran_verrouille"), out.alerts)
        assertTrue(ph.gestures.isEmpty())
    }

    @Test fun waveCodeScreenWaitsThenAlertsNeverTypes() {
        val ph = FakePhone(cls = WaveScreens.LOCK); val out = Out()
        assertEquals(0 to "ecran_code_wave", WaveReader(ph, out.sink).cycleSafe())
        assertTrue(out.alerts.contains("ecran_code_wave"))
        assertTrue(ph.gestures.none { it == "tap" || it == "swipe" })
    }

    @Test fun unknownWaveScreenGoesBackWithAlert() {
        val ph = FakePhone(cls = RECEIPT_LIKE); val out = Out()
        // ecran Wave inconnu : touche retour seulement (jamais d'appui), jusqu'a l'accueil
        object : WavePhone by ph {
            override fun back() { ph.gestures += "back"; ph.cls = WaveScreens.HOME }
        }.let { WaveReader(it, out.sink).cycleSafe() }
        assertTrue(out.alerts.contains("ecran_inattendu"))
        assertTrue(ph.gestures.first() == "back")
    }

    @Test fun detailNotOpenedStopsAfterOneTap() {
        val ph = FakePhone(stuckOnHome = true); val out = Out()
        assertEquals(0 to "ecran_inattendu", WaveReader(ph, out.sink).cycleSafe())
        assertEquals(1, ph.taps.size)
        assertTrue(out.events.isEmpty())
    }

    @Test fun gateRefusesAGestureOutsideWave() {
        // Le premier plan change juste avant l'appui : le garde-fou doit refuser (aucun appui).
        val ph = FakePhone()
        var swiped = false
        val flaky = object : WavePhone by ph {
            override fun swipeDown() { swiped = true; ph.swipeDown() }
            override fun foreground() = if (swiped) "com.autre.appli" to "X" else ph.foreground()
        }
        val out = Out()
        assertEquals(0 to "hors_wave", WaveReader(flaky, out.sink).cycleSafe())
        assertTrue(ph.taps.isEmpty())
    }

    @Test fun seenKeysAreNotSentAgain() {
        val ph = FakePhone(); val out = Out(); val r = WaveReader(ph, out.sink)
        r.cycleSafe()
        val again = WaveReader(FakePhone(), out.sink).also { it.seen.addAll(r.seen) } // memoire persistee
        assertEquals(0 to null, again.cycleSafe())
        assertEquals(1, out.events.size)
    }

    companion object { const val RECEIPT_LIKE = "SettingsActivity" }
}
