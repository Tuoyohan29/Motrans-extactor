import os
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer

from tools import fake_central_e1 as fc
from wave_historique import screens as S
from wave_historique.central import Central
from wave_historique.reader import Reader

FIX = os.path.join(os.path.dirname(__file__), "fixtures")


def fx(name):
    return open(os.path.join(FIX, name), encoding="utf-8").read()


HOME, DETAIL, LOCK = fx("wave_history_home.xml"), fx("wave_history_detail.xml"), fx("wave_history_lock.xml")
HOME_FOCUS = "com.wave.business/.MerchantHomeActivity"
RECEIPT_FOCUS = "com.wave.business/.MerchantReceiptActivity"


class FakePhone:
    """Telephone scripte : accueil <-> detail, journal de tous les gestes."""

    def __init__(self, home=HOME, detail=DETAIL, focus=HOME_FOCUS, awake=True, locked=False, connected=True):
        self.home, self.detail, self.focus = home, detail, focus
        self.is_awake, self.is_locked, self.is_connected = awake, locked, connected
        self.gestures = []

    def connected(self): return self.is_connected
    def awake(self): return self.is_awake
    def locked(self): return self.is_locked
    def foreground(self): return self.focus
    def wake(self): self.gestures.append(("wake",)); self.is_awake = True
    def launch(self, pkg): self.gestures.append(("launch", pkg)); self.focus = HOME_FOCUS
    def sleep(self, s): pass
    def device_info(self): return {"model": "FAKE"}
    def dump(self): return self.detail if self.focus == RECEIPT_FOCUS else self.home
    def swipe(self, *a): self.gestures.append(("swipe",) + a)

    def tap(self, x, y):
        self.gestures.append(("tap", x, y))
        if self.focus == HOME_FOCUS:
            self.focus = RECEIPT_FOCUS

    def back(self):
        self.gestures.append(("back",))
        if self.focus == RECEIPT_FOCUS:
            self.focus = HOME_FOCUS


def make(phone):
    out = []
    return Reader(phone, lambda k, r, p: out.append((k, r, p))), out


def alerts(out):
    return [a for k, a, _ in out if k == "alert"]


class ParseTests(unittest.TestCase):
    def test_entry_format(self):
        e = S.history_entries(S.parse_dump(HOME))
        self.assertEqual(len(e), 1)
        self.assertEqual(e[0]["mainText"], "Vendu à Test S 07 00 00 00 00")
        self.assertEqual(e[0]["amount"], "2F")
        self.assertEqual(e[0]["subText"], "25 nov., 08:50 • Test Client")

    def test_detail(self):
        d = S.receipt_detail(S.parse_dump(DETAIL))
        self.assertEqual(d["ID de transaction"], "T_GS7L6HFWA4VL7OZA")
        self.assertEqual(d["Date et heure"], "25 novembre 2026 08:50")
        self.assertEqual(d["Montant des frais Wave"], "0F")
        self.assertEqual(d["Montant net"], "2F")
        self.assertEqual(d["Client"], "07 00 00 00 00")
        self.assertIn("Effectué", d["Statut"])

    def test_kinds(self):
        self.assertEqual(S.kind(S.parse_dump(HOME)), "home")
        self.assertEqual(S.kind(S.parse_dump(DETAIL)), "receipt")
        self.assertEqual(S.kind(S.parse_dump(LOCK)), "lock")

    def test_forbidden_rects_on_detail(self):
        root = S.parse_dump(DETAIL)
        for label in ("Rembourser", "Partager"):
            n = [n for n in root.iter("node") if n.get("text") == label][0]
            x, y = S.center(S.parse_bounds(n.get("bounds")))
            self.assertFalse(S.safe_point(root, x, y), label)
        self.assertFalse(S.safe_point(root, 110, 390))  # conteneur cliquable de Rembourser

    def test_entry_center_is_safe_on_home(self):
        root = S.parse_dump(HOME)
        x, y = S.center(S.history_entries(root)[0]["bounds"])
        self.assertTrue(S.safe_point(root, x, y))
        for n in root.iter("node"):
            if (n.get("text") or "").lower() in ("transfert", "payer marchand", "envoi de lien", "retrait", "coffre"):
                bx, by = S.center(S.parse_bounds(n.get("bounds")))
                self.assertFalse(S.safe_point(root, bx, by), n.get("text"))

    def test_identical_payments_get_distinct_keys(self):
        e = S.history_entries(S.parse_dump(HOME))[0]
        self.assertEqual(len(set(Reader._keys([e, dict(e)]))), 2)


class ReaderTests(unittest.TestCase):
    def test_reads_new_entry_once(self):
        ph = FakePhone()
        r, out = make(ph)
        self.assertEqual(r.cycle_safe(), (1, None))
        ev = [o for o in out if o[0] == "event"]
        self.assertEqual(len(ev), 1)
        self.assertEqual(ev[0][2]["detail"]["ID de transaction"], "T_GS7L6HFWA4VL7OZA")
        self.assertIn("2F", ev[0][2]["text"])
        self.assertEqual(ph.focus, HOME_FOCUS)
        taps = len([g for g in ph.gestures if g[0] == "tap"])
        self.assertEqual(r.cycle_safe(), (0, None))  # rien de nouveau : aucun appui
        self.assertEqual(len([g for g in ph.gestures if g[0] == "tap"]), taps)

    def test_taps_never_on_forbidden_nodes(self):
        ph = FakePhone()
        r, _ = make(ph)
        r.cycle_safe()
        home_root, detail_root = S.parse_dump(HOME), S.parse_dump(DETAIL)
        taps = [g for g in ph.gestures if g[0] == "tap"]
        self.assertTrue(taps)
        for _, x, y in taps:
            self.assertTrue(S.safe_point(home_root, x, y))
            self.assertTrue(S.safe_point(detail_root, x, y))  # ni Rembourser ni Partager
        self.assertTrue({g[0] for g in ph.gestures} <= {"swipe", "tap", "back"})
        self.assertEqual(ph.gestures[ph.gestures.index(taps[0]) + 1], ("back",))  # dans le detail : retour seul

    def test_alert_when_not_wave_then_launch_only(self):
        ph = FakePhone(focus="com.whatsapp.w4b/.HomeActivity")
        r, out = make(ph)
        r.cycle_safe()
        self.assertIn("appli_fermee", alerts(out))
        self.assertEqual(ph.gestures[0], ("launch", "com.wave.business"))

    def test_no_gesture_in_other_app(self):
        ph = FakePhone(focus="com.whatsapp.w4b/.HomeActivity")
        ph.launch = lambda pkg: ph.gestures.append(("launch", pkg))  # le lancement echoue
        r, out = make(ph)
        self.assertEqual(r.cycle_safe()[1], "ecran_inattendu")
        self.assertEqual([g[0] for g in ph.gestures], ["launch"])

    def test_disconnected(self):
        ph = FakePhone(connected=False)
        r, out = make(ph)
        self.assertEqual(r.cycle_safe()[1], "telephone_debranche")
        self.assertEqual(ph.gestures, [])
        self.assertIn("telephone_debranche", alerts(out))

    def test_locked_screen(self):
        ph = FakePhone(locked=True)
        r, out = make(ph)
        self.assertEqual(r.cycle_safe()[1], "ecran_verrouille")
        self.assertEqual(ph.gestures, [])

    def test_restricted_lock_screen_waits_never_types(self):
        ph = FakePhone(focus="com.wave.business/.RestrictedLockScreenActivity")
        r, out = make(ph)
        self.assertEqual(r.cycle_safe()[1], "ecran_code_wave")
        self.assertEqual(ph.gestures, [])

    def test_restricted_lock_screen_passes_alone(self):
        ph = FakePhone(focus="com.wave.business/.RestrictedLockScreenActivity")
        calls = {"n": 0}

        def fg():
            calls["n"] += 1
            if calls["n"] == 4:
                ph.focus = HOME_FOCUS
            return ph.focus
        ph.foreground = fg
        r, out = make(ph)
        self.assertEqual(r.cycle_safe(), (1, None))

    def test_unknown_wave_screen_goes_back_with_alert(self):
        ph = FakePhone(focus="com.wave.business/.SettingsActivity")
        ph.back = lambda: (ph.gestures.append(("back",)), setattr(ph, "focus", HOME_FOCUS))
        r, out = make(ph)
        r.cycle_safe()
        self.assertIn("ecran_inattendu", alerts(out))
        self.assertEqual(ph.gestures[0], ("back",))

    def test_detail_not_opened_stops_after_one_tap(self):
        class Stuck(FakePhone):
            def tap(self, x, y):
                self.gestures.append(("tap", x, y))  # l'ecran ne change pas
        ph = Stuck()
        r, out = make(ph)
        self.assertEqual(r.cycle_safe()[1], "ecran_inattendu")
        self.assertEqual([g[0] for g in ph.gestures].count("tap"), 1)


class CentralTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        fc.STATE = fc.State(None, None, os.path.join(self.tmp, "central.log"))
        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), fc.Handler)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.url = "http://127.0.0.1:%d" % self.srv.server_address[1]

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()

    def central(self, token=fc.TOKEN):
        return Central(self.url, fc.EXTRACTOR, token, state_path=os.path.join(self.tmp, "st.json"), log=lambda m: None)

    def test_end_to_end(self):
        c = self.central()
        r = Reader(FakePhone(), c.sink)
        self.assertEqual(r.cycle_safe(), (1, None))
        self.assertEqual(c.flush(), 1)
        self.assertFalse(c.heartbeat("IDLE", [], {"model": "FAKE"}))
        self.assertEqual(fc.STATE.heartbeats, 1)
        self.assertEqual(len(fc.STATE.event_ids), 1)
        log = open(fc.STATE.log_path, encoding="utf-8").read()
        self.assertIn("wave_history", log)
        self.assertIn("T_GS7L6HFWA4VL7OZA", log)
        self.assertNotIn(fc.TOKEN, log)
        c2 = self.central()  # redemarrage : l'etat persiste, aucun doublon
        r2 = Reader(FakePhone(), c2.sink)
        r2.seen = c2.seen()
        self.assertEqual(r2.cycle_safe(), (0, None))

    def test_bad_token_keeps_event_pending(self):
        c = self.central(token="mauvais")
        Reader(FakePhone(), c.sink).cycle_safe()
        self.assertEqual(c.flush(), 0)
        self.assertEqual(len(c.state["pending"]), 1)
        c._token = fc.TOKEN
        self.assertEqual(c.flush(), 1)
        self.assertEqual(c.state["pending"], [])

    def test_alert_throttled_and_sent(self):
        c = self.central()
        c.sink("alert", "telephone_debranche", {"message": "x"})
        c.sink("alert", "telephone_debranche", {"message": "x"})
        self.assertEqual(len(c.state["pending"]), 1)
        c.flush()
        self.assertEqual(c.state["pending"], [])

    def test_stop_from_server(self):
        fc.STATE.stop_after = 1
        self.assertTrue(self.central().heartbeat("IDLE", [], {}))


if __name__ == "__main__":
    unittest.main()
