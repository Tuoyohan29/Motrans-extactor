# MEMOIRE-AGENT (Motrans extracteur)
- 24/11/2026 ordre 002 E0 : banc `tools/banc_adb.py`, branche `e0-banc-adb`. Python : `C:/Users/lapep/AppData/Local/Programs/Python/Python314/python.exe` (pas dans le PATH). Tests : `python -m unittest discover -s tests -t .`.
- Le dialogue USSD est lu via uiautomator ; details et codes testes dans `docs/e0/README.md`.
- `*133#` = creation de PIN, `*155#` = emprunt : ne jamais y repondre. Tester uniquement des menus info.
- adb a perdu le telephone en cours de seance (USB) : verifier `adb devices` d'abord. Compositions faites : 3 sur 30.
- Captures PNG non versionnees (fond d'ecran personnel).
- 24/11/2026 ordre 003 E1 : branche `e1-agent-android` ; appli = agent complet (client serveur, file persistante, recettes, SMS, PIN Keystore, boot). Faux serveur : `tools/fake_central_e1.py` (l'ancien `fake_central.py` sert au flux Termux : ne pas ecraser).
- Build Gradle tres lent (5-10 min, machine partagee) : toujours en arriere-plan, `--console=plain`, sortie dans /tmp/*.log, timeout max 7200000. Ne JAMAIS `taskkill java.exe` (tue les builds des autres agents). `gradle wrapper` a bloque.
- Le telephone SM-A032F est verrouille par un code (screencap vide, keyguard) : sans deverrouillage par le Patron, pas de test sur appareil. Ne pas deviner le code. Apres reinstall, l'accessibilite de l'appli est a reactiver a la main.
- Bash du harnais : un gros heredoc `<<'EOF'` avec des apostrophes a plante ; utiliser l'outil Write pour les fichiers.
