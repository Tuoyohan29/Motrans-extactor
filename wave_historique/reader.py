"""Un cycle de lecture de l'historique Wave Business. LECTURE SEULE.

Gestes autorises (tous passes par `_gate`) : appui sur une entree d'historique de l'accueil,
touche retour, glissement vers le bas (rafraichir). Rien d'autre. Jamais de saisie de texte.
"""
import hashlib

from . import screens as S
from .phone import PhoneError


class Unexpected(Exception):
    def __init__(self, reason, message=""):
        super().__init__(message or reason)
        self.reason = reason
        self.message = message or reason


class Reader:
    def __init__(self, phone, sink, wake_wait=1.5, nav_wait=0.8, lock_wait=15, max_entries=10):
        """sink(kind, reason, payload) : 'event' (un paiement) ou 'alert'."""
        self.phone, self.sink = phone, sink
        self.wake_wait, self.nav_wait, self.lock_wait, self.max_entries = wake_wait, nav_wait, lock_wait, max_entries
        self.seen = set()          # cles deja envoyees (rechargees depuis l'etat par l'appelant)
        self.taps = []             # journal des appuis (tests, preuve)

    # --- garde-fous -----------------------------------------------------------------
    def _focus(self):
        return S.activity_class(self.phone.foreground())

    def _gate(self, *allowed):
        """Avant CHAQUE geste : l'activite au premier plan doit etre com.wave.business/<attendue>."""
        pkg, cls = self._focus()
        if pkg != S.PACKAGE:
            raise Unexpected("hors_wave", f"premier plan : {pkg}")
        if cls not in allowed:
            raise Unexpected("ecran_inattendu", f"activite {cls}, attendue {'/'.join(allowed)}")

    def _wait_activity(self, name, tries=6):
        for _ in range(tries):
            if self._focus() == (S.PACKAGE, name):
                return True
            self.phone.sleep(self.nav_wait)
        return False

    def _recover(self):
        """Ecran Wave inconnu : touche retour (gate : paquet Wave) jusqu'a l'accueil, 3 fois max."""
        for _ in range(3):
            pkg, cls = self._focus()
            if pkg != S.PACKAGE:
                return False
            if cls == S.HOME_ACTIVITY:
                return True
            if cls == S.LOCK_ACTIVITY:
                return False
            self.phone.back()
            self.phone.sleep(self.nav_wait)
        return self._focus() == (S.PACKAGE, S.HOME_ACTIVITY)

    # --- preparation ----------------------------------------------------------------
    def _prepare(self):
        if not self.phone.connected():
            raise Unexpected("telephone_debranche", "adb ne voit aucun telephone")
        if not self.phone.awake():
            self.phone.wake()
            self.phone.sleep(self.wake_wait)
        if self.phone.locked():
            raise Unexpected("ecran_verrouille", "ecran verrouille : aucun code saisi")
        pkg, cls = self._focus()
        if cls == S.LOCK_ACTIVITY:
            for _ in range(int(self.lock_wait / max(self.nav_wait, 0.1))):
                self.phone.sleep(self.nav_wait)
                if self._focus()[1] != S.LOCK_ACTIVITY:
                    break
            else:
                raise Unexpected("ecran_code_wave", "RestrictedLockScreenActivity persiste : aucun code saisi")
            pkg, cls = self._focus()
        if pkg != S.PACKAGE:
            self.sink("alert", "appli_fermee", {"message": f"Wave Business au second plan ou ferme (premier plan : {pkg})"})
            self.phone.launch(S.PACKAGE)  # lancement seulement ; aucun geste dans l'appli precedente
            self.phone.sleep(self.wake_wait * 2)
            if not self._wait_activity(S.HOME_ACTIVITY, 8):
                if self._focus()[1] == S.LOCK_ACTIVITY:
                    raise Unexpected("ecran_code_wave", "RestrictedLockScreenActivity apres lancement")
                if self._focus()[0] != S.PACKAGE or not self._recover():
                    raise Unexpected("ecran_inattendu", "accueil Wave introuvable apres lancement")
        elif cls != S.HOME_ACTIVITY:
            self.sink("alert", "ecran_inattendu", {"message": f"Wave sur {cls}, retour accueil"})
            if not self._recover():
                raise Unexpected("ecran_inattendu", "retour accueil impossible")

    # --- lecture --------------------------------------------------------------------
    def _home_root(self):
        return S.parse_dump(self.phone.dump())

    @staticmethod
    def _keys(entries):
        """Cle d'une entree = hachage du texte + rang d'occurrence en partant du bas (paiements
        identiques a la meme minute distingues). Le serveur dedoublonne ensuite par ID de transaction."""
        counts, keys = {}, [None] * len(entries)
        for i in range(len(entries) - 1, -1, -1):
            h = hashlib.sha256(S.entry_text(entries[i]).encode("utf-8")).hexdigest()[:20]
            counts[h] = counts.get(h, 0) + 1
            keys[i] = f"{h}#{counts[h]}"
        return keys

    def run_cycle(self):
        """Retourne le nombre de paiements envoyes. Leve Unexpected si le cycle est interrompu."""
        self._prepare()
        # rafraichir : glissement vers le bas depuis le haut de la liste (navigation, pas un bouton)
        self._gate(S.HOME_ACTIVITY)
        self.phone.swipe(360, 600, 360, 1100)
        self.phone.sleep(self.nav_wait * 2)
        root = self._home_root()
        if S.kind(root) != "home":
            raise Unexpected("ecran_inattendu", "l'accueil Wave n'affiche pas l'historique")
        sent = 0
        while sent < self.max_entries:
            entries = S.history_entries(root)
            keys = self._keys(entries)
            todo = [(e, k) for e, k in zip(entries, keys) if k not in self.seen]
            if not todo:
                break
            e, k = todo[-1]  # le plus ancien non lu : l'ordre d'arrivee est conserve
            sent += self._read_one(root, e, k)
            root = self._home_root()
            if S.kind(root) != "home":
                raise Unexpected("ecran_inattendu", "retour a l'accueil non confirme")
        self._gate(S.HOME_ACTIVITY)
        return sent

    def _read_one(self, root, entry, key):
        x, y = S.center(entry["bounds"])
        if not S.safe_point(root, x, y):
            raise Unexpected("appui_interdit", "le point d'appui touche un bouton interdit")
        self._gate(S.HOME_ACTIVITY)
        self.taps.append((x, y))
        self.phone.tap(x, y)
        if not self._wait_activity(S.RECEIPT_ACTIVITY):
            raise Unexpected("ecran_inattendu", "le detail du paiement ne s'est pas ouvert")
        droot = S.parse_dump(self.phone.dump())
        detail = S.receipt_detail(droot)
        # retour par la touche, jamais d'appui dans le detail
        self._gate(S.RECEIPT_ACTIVITY)
        self.phone.back()
        self.phone.sleep(self.nav_wait)
        if not self._wait_activity(S.HOME_ACTIVITY):
            raise Unexpected("ecran_inattendu", "le retour du detail n'a pas rejoint l'accueil")
        payload = {
            "source": "wave_business_history",
            "key": key,
            "text": S.entry_text(entry),
            "entry": {"mainText": entry["mainText"], "amount": entry["amount"], "subText": entry["subText"]},
            "detailText": "\n".join(S.texts(droot)),
            "detail": detail,
        }
        self.sink("event", key, payload)
        self.seen.add(key)
        return 1

    def cycle_safe(self):
        """run_cycle + recuperation : en cas d'ecran inattendu, alerte et retour accueil."""
        try:
            return self.run_cycle(), None
        except Unexpected as u:
            self.sink("alert", u.reason, {"message": u.message})
            try:
                if self.phone.connected() and self._focus()[0] == S.PACKAGE:
                    self._recover()
            except PhoneError:
                pass
            return 0, u.reason
        except PhoneError as e:
            self.sink("alert", "adb_erreur", {"message": str(e)})
            return 0, "adb_erreur"
