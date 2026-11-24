# MEMOIRE-AGENT (Motrans extracteur)
- 24/11/2026 ordre 002 E0 : banc `tools/banc_adb.py`, branche `e0-banc-adb`. Python : `C:/Users/lapep/AppData/Local/Programs/Python/Python314/python.exe` (pas dans le PATH). Tests : `python -m unittest discover -s tests -t .`.
- Le dialogue USSD est lu via uiautomator ; details et codes testes dans `docs/e0/README.md`.
- `*133#` = creation de PIN, `*155#` = emprunt : ne jamais y repondre. Tester uniquement des menus info.
- adb a perdu le telephone en cours de seance (USB) : verifier `adb devices` d'abord. Compositions faites : 3 sur 30.
- Captures PNG non versionnees (fond d'ecran personnel).
