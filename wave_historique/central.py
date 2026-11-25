"""Envoi vers motrans-api : evenements (file persistante), battement, alertes. Aucun jeton dans les journaux."""
import hashlib
import json
import os
import time
import urllib.error
import urllib.request

VERSION = "0.1.0-wave-historique"
ALERT_REPEAT_SEC = 600


def load_env(path=".env"):
    """Lit un .env simple (CLE=valeur) ; les variables du processus gardent la priorite."""
    env = {}
    if os.path.exists(path):
        for line in open(path, encoding="utf-8"):
            line = line.split("#", 1)[0].strip()
            if "=" in line:
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip().strip('"').strip("'")
    env.update({k: v for k, v in os.environ.items() if k.startswith(("WAVE_", "CENTRAL_", "EXTRACTOR_"))})
    return env


def iso(ts=None):
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(ts))


class Central:
    def __init__(self, url, extractor_id, token, state_path=".wave_historique_state.json", timeout=15, log=print):
        self.root = url.rstrip("/") + f"/extractors/{extractor_id}/"
        self.extractor_id, self._token, self.timeout, self.log = extractor_id, token, timeout, log
        self.state_path = state_path
        self.state = {"seen": [], "pending": [], "seq": 0, "alerts": {}}
        if os.path.exists(state_path):
            try:
                self.state.update(json.load(open(state_path, encoding="utf-8")))
            except (OSError, ValueError):
                pass

    # --- etat persistant ------------------------------------------------------------
    def save(self):
        tmp = self.state_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(self.state, f, ensure_ascii=False)
        os.replace(tmp, self.state_path)

    def seen(self):
        return set(self.state["seen"])

    def sink(self, kind, key, payload):
        """Appelee par le lecteur : met un evenement en file (persistee avant tout envoi)."""
        if kind == "event":
            self._enqueue("wave_history", payload, event_id=hashlib.sha256(("wave_history|" + key).encode()).hexdigest()[:32])
            self.state["seen"] = (self.state["seen"] + [key])[-2000:]
        else:  # alerte : key = raison ; non repetee avant 10 min
            now = time.time()
            if now - self.state["alerts"].get(key, 0) < ALERT_REPEAT_SEC:
                return
            self.state["alerts"][key] = now
            self._enqueue("wave_history_alert", {"reason": key, **payload})
            self.log(f"ALERTE {key} : {payload.get('message', '')}")
        self.save()

    def clear_alert(self, reason):
        if reason in self.state["alerts"]:
            del self.state["alerts"][reason]

    def _enqueue(self, type_, payload, event_id=None):
        self.state["seq"] += 1
        self.state["pending"].append({
            "eventId": event_id or hashlib.sha256(f"{type_}|{time.time_ns()}|{self.state['seq']}".encode()).hexdigest()[:32],
            "extractorId": self.extractor_id, "operationId": None, "type": type_,
            "seq": self.state["seq"], "occurredAt": iso(), "payload": payload,
        })

    # --- HTTP -----------------------------------------------------------------------
    def _post(self, route, body):
        req = urllib.request.Request(
            self.root + route, data=json.dumps(body, ensure_ascii=False).encode("utf-8"), method="POST",
            headers={"Content-Type": "application/json", "Authorization": f"Bearer {self._token}",
                     "X-Extractor-Id": self.extractor_id})
        with urllib.request.urlopen(req, timeout=self.timeout) as r:
            raw = r.read()
        return json.loads(raw) if raw else {}

    def flush(self):
        """Envoie la file dans l'ordre ; s'arrete a la premiere erreur (reessai au cycle suivant)."""
        sent = 0
        while self.state["pending"]:
            try:
                self._post("events", self.state["pending"][0])
            except (urllib.error.URLError, OSError, ValueError) as e:
                self.log(f"envoi differe ({type(e).__name__}) ; {len(self.state['pending'])} en attente")
                break
            self.state["pending"].pop(0)
            sent += 1
        self.save()
        return sent

    def heartbeat(self, status, errors, device_info):
        """Retourne True si le serveur demande l'arret ({"stop": true})."""
        body = {"extractorId": self.extractor_id, "status": status, "lastSeen": iso(),
                "currentOperation": None, "errors": errors, "deviceInfo": device_info,
                "pendingEvents": len(self.state["pending"]), "version": VERSION}
        try:
            return bool(self._post("heartbeat", body).get("stop"))
        except (urllib.error.URLError, OSError, ValueError) as e:
            self.log(f"battement non envoye ({type(e).__name__})")
            return False
