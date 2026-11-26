import json
import unittest
from pathlib import Path

DOSSIER = Path(__file__).resolve().parent.parent / "recettes" / "mtn"
CLES = {"composer", "attendre", "repondre", "annuler"}


class RecettesMtn(unittest.TestCase):
    def test_format_serveur(self):
        for chemin in sorted(DOSSIER.glob("*.json")):
            r = json.loads(chemin.read_text(encoding="utf-8"))
            etapes = r["etapes"]
            self.assertTrue(etapes, chemin.name)
            self.assertIn("composer", etapes[0], chemin.name)
            for e in etapes:
                self.assertTrue(set(e) & CLES, chemin.name)

    def test_racines_interdites(self):
        for chemin in DOSSIER.glob("*.json"):
            if chemin.name == "consultation_menu_info.json":
                continue  # modele E0 historique, banc seulement
            for e in json.loads(chemin.read_text(encoding="utf-8"))["etapes"]:
                code = e.get("composer", "")
                self.assertNotIn(code, ("*133#", "*155#"), chemin.name)


if __name__ == "__main__":
    unittest.main()
