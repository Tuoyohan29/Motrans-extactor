# MoTrans USSD Bridge (application Android compagnon)

> **E1 (v0.2.0) : l'appli est maintenant l'agent complet, sans Termux** (décisions X3/X4).
> Elle parle directement au serveur central (`docs/PROTOCOLE.md`) : battement de cœur toutes
> les 15 s, `GET operations/next` quand elle est libre (une opération à la fois), événements
> et bilan renvoyés via une **file locale persistante** (ordre conservé, `eventId` unique,
> reprise après coupure). Réglage une seule fois à l'écran : URL, identifiant, jeton et PIN,
> chiffrés par une clé du **Android Keystore**. Le PIN n'est jamais affiché, envoyé ni
> journalisé : il n'est inséré qu'à l'étape `{PIN}` d'une recette.
>
> - **Recette** : fournie par le serveur dans `operation.recipe` (ou `parameters.recipe`),
>   mêmes étapes que `recettes/*.json` : `composer`, `attendre` (expression régulière, `delai`),
>   `repondre` (repères `{beneficiary}`, `{amount}`, `{param.X}`, `{PIN}`), `annuler`.
>   Sans recette : `ussdCode` (+ `parameters.steps`) puis annulation. L'appli envoie le
>   **texte brut** de chaque écran ; elle ne décide jamais du succès.
> - **SMS** : réception en direct (`RECEIVE_SMS`), texte brut envoyé en `SMS_RECEIVED`.
> - **Double SIM** : `parameters.simSlot` (0 ou 1) → `createForSubscriptionId` / compte d'appel.
> - **Robustesse** : service au premier plan + notification d'état, démarrage au boot,
>   arrêt d'urgence (`{"stop": true}` dans la réponse au heartbeat, persistant), reprise d'une
>   opération interrompue par un redémarrage (bilan `INTERRUPTED`, jamais de relance).
> - **Test** : `python tools/fake_central_e1.py` + `adb reverse tcp:8080 tcp:8080`
>   (URL `http://127.0.0.1:8080`, identifiant `EXT-TEST`, jeton `test-token`).
> - La passerelle locale `127.0.0.1:8765` (`/health`, `/ussd/*`) reste disponible pour le banc E0.
> - Le build exige un `local.properties` (`sdk.dir=...`) ; `gradle test` lance les tests unitaires.

Passerelle locale qui donne à l'Extracteur ce que Termux ne sait pas faire : **lire la
réponse USSD de l'opérateur** et **naviguer dans les menus**. Elle expose le contrat
`USSD_BACKEND=http` décrit dans [`../docs/PROTOCOLE.md`](../docs/PROTOCOLE.md).

Elle tourne sur le **même téléphone** que l'Extracteur et n'écoute que sur `127.0.0.1` :
aucune donnée ne sort de l'appareil (pas de permission `INTERNET`).

```
Extracteur (Termux, Python)  ──HTTP 127.0.0.1:8765──▶  USSD Bridge (cette appli)
   USSD_BACKEND=http                                      │
                                                          ├─ compose le code USSD (CALL_PHONE)
                                                          ├─ service d'accessibilité : lit le
                                                          │   dialogue USSD et renvoie les saisies
                                                          └─ renvoie {status, message} à l'Extracteur
```

## Contrat HTTP

| Méthode | Route | Corps | Réponse |
| --- | --- | --- | --- |
| GET | `/health` | — | `{ok, accessibility}` |
| POST | `/ussd/start` | `{code, simSlot?}` | `{sessionId, status, message, error}` |
| POST | `/ussd/reply` | `{sessionId, input}` | `{status, message, error}` |
| POST | `/ussd/cancel` | `{sessionId}` | `{}` |

`status` : `WAITING_INPUT` (menu / saisie attendue), `COMPLETED`, `TIMEOUT`, `FAILED`.
En-tête facultatif `X-Bridge-Token` si un jeton est configuré.

## Deux mécanismes

- **Service d'accessibilité activé** (recommandé) : capture le texte du dialogue USSD et
  peut renvoyer une saisie → **navigation dans les menus** (`start` + `reply`), donc
  l'exploration du catalogue fonctionne.
- **Sans accessibilité** : repli sur `TelephonyManager.sendUssdRequest` → une requête, une
  réponse capturée, **sans** navigation (`reply` renvoie une erreur).

## Installation

```bash
adb install -r MotransUssdBridge-debug.apk
```

Puis, dans l'application :
1. **Démarrer la passerelle** (accorde Téléphone + Notifications).
2. **Activer l'accessibilité** → activer « MoTrans USSD Bridge » dans la liste.
3. Laisser l'appli en tâche de fond (désactiver l'optimisation de batterie).

Côté Extracteur (`.env`) : `USSD_BACKEND=http` et `USSD_BRIDGE_URL=http://127.0.0.1:8765`.

## Construire soi-même

Nécessite le SDK Android (platform 34, build-tools 34) et un JDK 17+.

```bash
echo "sdk.dir=/chemin/vers/android-sdk" > local.properties
gradle :app:assembleDebug
# APK : app/build/outputs/apk/debug/app-debug.apk
```

`versionName 0.1.0`, `applicationId ci.motrans.ussdbridge`, minSdk 26, targetSdk 34.

## Limites (honnêtes)

- **Non testé sur un vrai téléphone** : la lecture du dialogue USSD par accessibilité
  dépend du constructeur (le paquet du dialogue, la présence d'un champ de saisie).
  `UssdAccessibilityService` couvre les cas courants (AOSP, Samsung, Oppo, Transsion) ;
  d'autres surcouches peuvent demander un ajustement de `dialogPackages` / des libellés
  de boutons.
- APK **debug** (signé avec la clé de debug) : pour une diffusion, générer un APK release
  signé avec votre propre clé.
- Le choix de la SIM (`simSlot`) sur un double-SIM n'est pas encore implémenté (SIM par
  défaut, comme Termux).
