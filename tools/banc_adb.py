"""Banc d'essai E0 : piloter le dialogue USSD du téléphone depuis le PC via adb.

AUCUNE opération d'argent. Jamais de PIN. Voir docs/e0/README.md.

    python tools/banc_adb.py --essai           # compose, lit 2 écrans MTN, annule
    python tools/banc_adb.py --recette recettes/mtn/xxx.json

Chemin adb : variable d'environnement ou ligne `ADB_PATH=...` du fichier .env.
Limites de sécurité : 1 code USSD / 30 s, 30 compositions max par séance.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import quote

RACINE = Path(__file__).resolve().parent.parent
DELAI_ENTRE_CODES = 30      # secondes (anti-blocage opérateur)
MAX_COMPOSITIONS = 30       # par séance
PKG_USSD = ("com.android.phone", "com.samsung.android.incallui", "com.android.server.telecom")

# États renvoyés par lire_ecran()
OK, TIMEOUT, AUCUN = "OK", "TIMEOUT", "AUCUN_DIALOGUE"

# Texte transitoire du dialogue pendant l'attente réseau : pas un vrai écran.
ATTENTE = re.compile(r"ex[ée]cution du code|running ussd|ussd code running", re.I)

# Un écran qui demande un PIN / un paiement => on annule, on ne répond jamais.
MOTS_INTERDITS = re.compile(
    r"\b(pin|code secret|mot de passe|confirm\w*|valider|montant|transf\w+|retrait|"
    r"achat|achet\w+|payer|paiement|emprunt\w*|xtratime|avance|nouveau code|envoyer\s+\d)\b", re.I)


class BancErreur(RuntimeError):
    pass


# ---------------------------------------------------------------- extraction pure
def _bounds(noeud):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", noeud.get("bounds", ""))
    return tuple(int(x) for x in m.groups()) if m else None


def _centre(noeud):
    b = _bounds(noeud)
    return ((b[0] + b[2]) // 2, (b[1] + b[3]) // 2) if b else None


def analyser_dump(xml_texte):
    """Analyse un dump uiautomator. Retourne un dict :
    {dialogue: bool, texte: str, champ: (x,y)|None, envoyer: (x,y)|None, annuler: (x,y)|None}
    Le « dialogue USSD » = fenêtre du paquet téléphone contenant android:id/message."""
    debut = xml_texte.find("<?xml")
    if debut < 0:
        debut = xml_texte.find("<hierarchy")
    if debut < 0:
        return {"dialogue": False, "texte": "", "champ": None, "envoyer": None, "annuler": None}
    fin = xml_texte.rfind("</hierarchy>")
    if fin >= 0:
        xml_texte = xml_texte[debut:fin + len("</hierarchy>")]
    else:
        xml_texte = xml_texte[debut:]
    racine = ET.fromstring(xml_texte)
    noeuds = list(racine.iter("node"))
    msg = [n for n in noeuds if n.get("resource-id", "").endswith(":id/message")
           and n.get("package", "") in PKG_USSD]
    if not msg:
        return {"dialogue": False, "texte": "", "champ": None, "envoyer": None, "annuler": None}
    texte = "\n".join(n.get("text", "") for n in msg).strip()
    paquet = msg[0].get("package")
    champ = envoyer = annuler = None
    for n in noeuds:
        if n.get("package") != paquet:
            continue
        rid, cls = n.get("resource-id", ""), n.get("class", "")
        if cls.endswith("EditText") or rid.endswith("input_field"):
            champ = _centre(n)
        elif rid == "android:id/button1":
            envoyer = _centre(n)
        elif rid == "android:id/button2":
            annuler = _centre(n)
    return {"dialogue": True, "texte": texte, "champ": champ, "envoyer": envoyer, "annuler": annuler}


def masquer(texte):
    """Masque numéros de téléphone et montants avant stockage."""
    texte = re.sub(r"\b(?:\+?225 ?)?(\d{2})\d{6}(\d{2})\b", r"\1XXXXXX\2", texte)
    texte = re.sub(r"\d[\d .,]*\s?(F\s?CFA|FCFA|CFA|XOF|F)\b", "XXXX FCFA", texte, flags=re.I)
    return texte


def encoder_ussd(code):
    return quote(code, safe="*")  # '#' -> %23


# ---------------------------------------------------------------- adb
def _chemin_adb():
    p = os.environ.get("ADB_PATH")
    env = RACINE / ".env"
    if not p and env.exists():
        for ligne in env.read_text(encoding="utf-8").splitlines():
            if ligne.strip().startswith("ADB_PATH="):
                p = ligne.split("=", 1)[1].strip().strip('"')
    return p or "adb"


class Banc:
    def __init__(self, adb=None, serie=None, dossier_ecrans=None, delai_codes=DELAI_ENTRE_CODES):
        self.adb = adb or _chemin_adb()
        self.serie = serie
        self.dossier = Path(dossier_ecrans) if dossier_ecrans else None
        self.delai_codes = delai_codes
        self.compositions = 0
        self._derniere = 0.0
        self.n_ecran = 0

    def _adb(self, *args, brut=False, timeout=30):
        cmd = [self.adb] + (["-s", self.serie] if self.serie else []) + list(args)
        r = subprocess.run(cmd, capture_output=True, timeout=timeout)
        if r.returncode != 0:
            raise BancErreur("adb %s : %s" % (" ".join(args[:3]), r.stderr.decode("utf-8", "replace")[:200]))
        return r.stdout if brut else r.stdout.decode("utf-8", "replace")

    def _shell(self, cmd):
        return self._adb("shell", cmd)

    def reveiller(self):
        if "Asleep" in self._shell("dumpsys power | grep mWakefulness="):
            self._shell("input keyevent KEYCODE_WAKEUP")
            time.sleep(1)

    def composer(self, code, sim=None):
        """Compose un code USSD. sim = 0/1 (slot) ou None (SIM par défaut du téléphone).
        Respecte 30 s entre deux codes et 30 compositions max."""
        if self.compositions >= MAX_COMPOSITIONS:
            raise BancErreur("limite de %d compositions atteinte" % MAX_COMPOSITIONS)
        attente = self.delai_codes - (time.time() - self._derniere)
        if self._derniere and attente > 0:
            print("  (attente %ds avant prochain code)" % attente, flush=True)
            time.sleep(attente)
        self.reveiller()
        self._shell("input keyevent KEYCODE_HOME")  # fond neutre pour les captures
        cmd = "am start -a android.intent.action.CALL -d tel:%s" % encoder_ussd(code)
        if sim is not None:
            # extras reconnus selon les constructeurs ; slot 0-indexé
            cmd += " --ei com.android.phone.extra.slot %d --ei slot_id %d --ei simSlot %d --ei slot %d" % ((sim,) * 4)
        sortie = self._shell(cmd)
        if "Error" in sortie:
            raise BancErreur("composition refusée : " + sortie[:200])
        self.compositions += 1
        self._derniere = time.time()

    def dump(self):
        for _ in range(3):
            x = self._adb("exec-out", "uiautomator", "dump", "/dev/tty")
            if "<hierarchy" in x:
                return x
            time.sleep(1)
        raise BancErreur("uiautomator dump vide")

    def lire_ecran(self, attente=15, changement_de=None):
        """Attend un dialogue USSD (max `attente` s). Retourne (etat, texte, dump_xml).
        Si changement_de est donné, attend que le texte soit différent de celui-ci."""
        fin = time.time() + attente
        x = ""
        while time.time() < fin:
            x = self.dump()
            a = analyser_dump(x)
            if a["dialogue"] and a["texte"] and a["texte"] != changement_de and not ATTENTE.search(a["texte"]):
                return OK, a["texte"], x
            time.sleep(1)
        a = analyser_dump(x) if x else {"dialogue": False}
        return (TIMEOUT if a["dialogue"] else AUCUN), "", x

    def repondre(self, texte):
        """Saisit `texte` dans le champ et appuie sur Envoyer. Refuse tout texte ressemblant à un PIN."""
        if re.fullmatch(r"\d{4,}", texte) and texte not in ("0000000",):
            # chiffres seuls >= 4 : suspect (PIN / montant). Les choix de menu sont 1-2 chiffres.
            raise BancErreur("réponse refusée par sécurité (ressemble à un PIN/montant)")
        a = analyser_dump(self.dump())
        if not (a["dialogue"] and a["champ"] and a["envoyer"]):
            raise BancErreur("pas de champ de saisie / bouton Envoyer")
        self._shell("input tap %d %d" % a["champ"])
        time.sleep(0.5)
        self._shell("input text %s" % quote(texte, safe=""))
        time.sleep(0.5)
        a = analyser_dump(self.dump())  # le clavier peut avoir déplacé les boutons
        if not a["envoyer"]:
            raise BancErreur("bouton Envoyer introuvable après saisie")
        self._shell("input tap %d %d" % a["envoyer"])

    def annuler(self):
        a = analyser_dump(self.dump())
        if a["dialogue"] and a["annuler"]:
            self._shell("input tap %d %d" % a["annuler"])
        elif a["dialogue"] and a["envoyer"]:  # simple message « OK »
            self._shell("input tap %d %d" % a["envoyer"])
        else:
            self._shell("input keyevent KEYCODE_BACK")
        time.sleep(1)
        return not analyser_dump(self.dump())["dialogue"]

    def capturer(self, nom, operateur="mtn"):
        """Enregistre texte brut (masqué) + capture PNG de l'écran courant."""
        if not self.dossier:
            return
        d = self.dossier / operateur
        d.mkdir(parents=True, exist_ok=True)
        png = self._adb("exec-out", "screencap", "-p", brut=True)
        (d / (nom + ".png")).write_bytes(png)

    def enregistrer(self, nom, texte, operateur="mtn"):
        if not self.dossier:
            return
        d = self.dossier / operateur
        d.mkdir(parents=True, exist_ok=True)
        (d / (nom + ".txt")).write_text(masquer(texte) + "\n", encoding="utf-8")

    def verifier_sur(self, texte):
        """Lève BancErreur si l'écran demande un PIN / une confirmation : annule d'abord."""
        if MOTS_INTERDITS.search(texte):
            self.annuler()
            raise BancErreur("écran sensible (PIN/confirmation) : annulé -> " + masquer(texte)[:80])


# ---------------------------------------------------------------- recettes
def executer_recette(banc, recette, sim=None):
    """Étapes : {"composer": code} | {"attendre": "regex"} | {"repondre": "1"} | {"annuler": true}.
    {PIN} est refusé : le banc E0 ne saisit jamais de PIN."""
    dernier = None
    for i, e in enumerate(recette["etapes"], 1):
        if "composer" in e:
            banc.composer(e["composer"], sim)
        elif "attendre" in e:
            etat, texte, _ = banc.lire_ecran(e.get("delai", 15), changement_de=dernier)
            if etat != OK:
                raise BancErreur("étape %d : %s" % (i, etat))
            if not re.search(e["attendre"], texte, re.I | re.S):
                banc.annuler()
                raise BancErreur("étape %d : écran inattendu" % i)
            banc.verifier_sur(texte)
            dernier = texte
            nom = "%s_%02d" % (recette["nom"], i)
            banc.enregistrer(nom, texte)
            banc.capturer(nom)
        elif "repondre" in e:
            if "{PIN}" in e["repondre"]:
                raise BancErreur("{PIN} interdit en E0")
            banc.repondre(e["repondre"])
        elif e.get("annuler"):
            banc.annuler()
    return True


def essai(banc, sim=None):
    """--essai : code de consultation sans argent, 2 écrans, annulation."""
    print("compose *880# ... (menu Mobile Money, lecture seule)")
    banc.composer("*880#", sim)
    etat, t1, _ = banc.lire_ecran(20)
    print("écran 1 :", etat, "|", masquer(t1).replace("\n", " / ")[:120])
    if etat != OK:
        banc.annuler()
        return 1
    banc.verifier_sur(t1)
    banc.enregistrer("essai_01", t1)
    banc.capturer("essai_01")
    banc.repondre("1")  # 1 = premier sous-menu ; vérifié ensuite par verifier_sur
    etat, t2, _ = banc.lire_ecran(20, changement_de=t1)
    print("écran 2 :", etat, "|", masquer(t2).replace("\n", " / ")[:120])
    if etat == OK:
        banc.enregistrer("essai_02", t2)
        banc.capturer("essai_02")
        banc.verifier_sur(t2)
    ok = banc.annuler()
    print("annulation :", "OK" if ok else "ÉCHEC")
    return 0 if (etat == OK and ok) else 1


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--essai", action="store_true")
    p.add_argument("--recette")
    p.add_argument("--sim", type=int, help="slot SIM 0 ou 1 (défaut : SIM par défaut)")
    p.add_argument("--ecrans", default=str(RACINE / "docs" / "e0" / "ecrans"))
    a = p.parse_args()
    banc = Banc(dossier_ecrans=a.ecrans)
    if a.essai:
        return essai(banc, a.sim)
    if a.recette:
        r = json.loads(Path(a.recette).read_text(encoding="utf-8"))
        executer_recette(banc, r, a.sim)
        print("recette OK")
        return 0
    p.print_help()
    return 2


if __name__ == "__main__":
    sys.exit(main())
