# E0 — banc d'essai adb (24/11/2026)

Outil : `tools/banc_adb.py` (`--essai`, `--recette`, `--sim 0|1`). adb : `ADB_PATH` dans `.env`.

## Constats sur le SM-A032F (MTN CI, slot 0 par defaut)
- Le dialogue USSD est lisible par `uiautomator dump /dev/tty` (paquet `com.android.phone`).
  Message : `android:id/message` (texte simple) ou `com.android.phone:id/message` (menu avec saisie).
  Boutons `android:id/button1` (Envoyer/OK) et `button2` (Annuler) ; champ `...:id/input_field`.
- Pendant l'attente reseau le dialogue affiche « Execution du code USSD... » : ignore par `lire_ecran`.
- Le dialogue expire seul apres ~1-2 min ; le dump doit suivre vite la composition.
- `*133#` (MoMo) : « Entrez votre nouveau code secret MoMo » (creation de PIN) -> annule, aucune saisie.
- `*124#` : « Probleme de connexion ou code IHM non valide » (un seul bouton OK).
- `*155#` : menu MTN XTRATIME (emprunt de credit) -> refuse par le garde-fou, annule. Option 7 « Plus d'infos » non explore.
- Selection SIM : extras `slot` envoyes mais NON verifies (telephone deconnecte avant l'essai). Comptes : sub 3 = slot 0 (defaut, MTN CI), sub 1 = slot 1 (« Loteny Telecom », PLMN 61205).
- Les captures PNG (fond d'ecran personnel) ne sont pas versionnees (.gitignore) ; textes masques seuls.

## Etat
Coupure : le telephone n'est plus vu par adb (USB). `--essai` complet (2 ecrans) NON valide ; a refaire.
