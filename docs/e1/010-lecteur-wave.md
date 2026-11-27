# Ordre 010 : lecteur Wave Business (wave-1)
Cause de l'echec (historyOk:false, lastHistoryPassMs:null) : accessibility_service_config.xml sans `flagReportViewIds` -> tous les `resourceId` vides -> l'accueil Wave n'etait jamais reconnu (`ecran_inattendu : l'accueil Wave n'affiche pas l'historique`).
Corrections : flags `flagReportViewIds|flagIncludeNotImportantViews` ; attente (6 lectures) du rechargement de la liste apres le glissement de rafraichissement ; journaux WaveWorker/WaveReader.
Le lecteur clique chaque paiement de la liste, lit le detail, revient (garde-fous 007 intacts : gate/safePoint).
Exemption batterie : `dumpsys deviceidle whitelist +<pkg>` + appops RUN_ANY_IN_BACKGROUND/RUN_IN_BACKGROUND allow, pour les 2 applis.
Preuve : /paiements/wave/disponible = true, stable > 4 min (hors delai de grace) ; logcat `entrees=2 a_lire=0 deja_vues=2`.
