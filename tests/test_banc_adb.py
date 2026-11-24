import unittest
from pathlib import Path

from tools.banc_adb import MOTS_INTERDITS, analyser_dump, encoder_ussd, masquer

FIX = Path(__file__).parent / "fixtures"


def lire(nom):
    return (FIX / nom).read_text(encoding="utf-8")


class TestAnalyseDump(unittest.TestCase):
    def test_menu_avec_saisie(self):
        a = analyser_dump(lire("dump_mtn_menu_155.xml"))
        self.assertTrue(a["dialogue"])
        self.assertIn("XTRATIME", a["texte"])
        self.assertIn("7:Plus d'infos", a["texte"])
        self.assertEqual(a["champ"], (360, 714))
        self.assertEqual(a["envoyer"], (505, 828))
        self.assertEqual(a["annuler"], (213, 828))

    def test_message_simple_bouton_ok(self):
        a = analyser_dump(lire("dump_mtn_erreur_mmi.xml"))
        self.assertTrue(a["dialogue"])
        self.assertIn("non valide", a["texte"])
        self.assertIsNone(a["champ"])
        self.assertEqual(a["envoyer"], (360, 1396))

    def test_pas_de_dialogue(self):
        xml = ('<?xml version="1.0"?><hierarchy rotation="0"><node resource-id="x" '
               'package="com.whatsapp.w4b" text="salut" bounds="[0,0][1,1]"/></hierarchy>')
        self.assertFalse(analyser_dump(xml)["dialogue"])

    def test_sortie_adb_avec_suffixe(self):
        x = lire("dump_mtn_erreur_mmi.xml") + "\nUI hierchary dumped to: /dev/tty\n"
        self.assertTrue(analyser_dump(x)["dialogue"])

    def test_vide(self):
        self.assertFalse(analyser_dump("")["dialogue"])


class TestOutils(unittest.TestCase):
    def test_encodage(self):
        self.assertEqual(encoder_ussd("*155#"), "*155%23")

    def test_masquage(self):
        self.assertEqual(masquer("Tel 0712345678"), "Tel 07XXXXXX78")
        self.assertIn("XXXX FCFA", masquer("Solde 12 500 FCFA"))

    def test_garde_fou(self):
        for t in ("Entrez votre PIN", "Entrez votre nouveau code secret MoMo",
                  "Empruntez jusqu'a XXXX", "Confirmer le transfert"):
            self.assertTrue(MOTS_INTERDITS.search(t), t)
        self.assertFalse(MOTS_INTERDITS.search("Problème de connexion"))


if __name__ == "__main__":
    unittest.main()
