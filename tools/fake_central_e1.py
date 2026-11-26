"""Faux serveur central pour tester l'appli Android (E1), sans argent.

Lancement sur le PC :
    python tools/fake_central_e1.py [--port 8080] [--scenario consultation|mtn_info]
Puis, telephone branche en USB :
    adb reverse tcp:8080 tcp:8080
et dans l'appli : URL http://127.0.0.1:8080, identifiant EXT-TEST, jeton `test-token`.

Il sert UNE operation de consultation (code USSD + recette, jamais de PIN), enregistre
chaque requete dans un journal (stdout + fichier) et applique le protocole
docs/PROTOCOLE.md : renvoi dans l'ordre accepte, eventId deja vu ignore.
Option --stop-after N : repond {"stop": true} au N-ieme heartbeat (test arret d'urgence).
"""
import argparse
import json
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOKEN = "test-token"
EXTRACTOR = "EXT-TEST"

SCENARIOS = {
    # MTN CI : *124# renvoie "code IHM non valide" (un ecran, bouton OK) : lecture seule.
    "consultation": {
        "operationId": "OP-CONSULT-001",
        "operator": "mtn",
        "type": "consultation",
        "ussdCode": "*124#",
        "parameters": {"simSlot": 0, "ussdTimeout": 30, "smsWaitSeconds": 0, "smsExpectedCount": 0},
        "recipe": {
            "nom": "mtn_124_consultation",
            "etapes": [
                {"composer": "*124#"},
                {"attendre": "IHM|Probl|non valide", "delai": 25},
                {"annuler": True},
            ],
        },
    },
    # Menu d'infos MTN, sans PIN : on lit l'ecran puis on annule.
    "mtn_info": {
        "operationId": "OP-CONSULT-002",
        "operator": "mtn",
        "type": "consultation",
        "ussdCode": "*155#",
        "parameters": {"simSlot": 0, "smsWaitSeconds": 0, "smsExpectedCount": 0},
        "recipe": {
            "nom": "mtn_155_lecture",
            "etapes": [{"composer": "*155#"}, {"attendre": ".+", "delai": 25}, {"annuler": True}],
        },
    },
}


class State:
    def __init__(self, scenario, stop_after, log_path):
        self.lock = threading.Lock()
        self.scenario = scenario
        self.served = False
        self.results = {}
        self.event_ids = set()
        self.heartbeats = 0
        self.stop_after = stop_after
        self.explore_codes = []
        self.log_path = log_path

    def log(self, line):
        stamp = time.strftime("%H:%M:%S")
        text = f"{stamp} {line}"
        try:
            print(text, flush=True)
        except UnicodeEncodeError:
            enc = getattr(sys.stdout, 'encoding', None) or 'ascii'
            print(text.encode(enc, 'replace').decode(enc), flush=True)
        with open(self.log_path, "a", encoding="utf-8") as f:
            f.write(text + "\n")


STATE = None


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def _send(self, code, payload=None):
        body = b"" if payload is None else json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _authorized(self):
        return self.headers.get("Authorization") == f"Bearer {TOKEN}"

    def _route(self):
        prefix = f"/extractors/{EXTRACTOR}/"
        if not self.path.startswith(prefix):
            return None
        return self.path[len(prefix):]

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n else b""
        return json.loads(raw.decode("utf-8")) if raw else {}

    def do_GET(self):
        route = self._route()
        if route is None or not self._authorized():
            return self._send(401 if route else 404, {"error": "refuse"})
        if route == "operations/next":
            with STATE.lock:
                if STATE.served or STATE.scenario is None:
                    STATE.log("GET operations/next -> 204")
                    return self._send(204)
                STATE.served = True
                op = STATE.scenario
            STATE.log(f"GET operations/next -> 200 {op['operationId']} (verrouillee)")
            return self._send(200, {"operation": op})
        self._send(404, {"error": "route inconnue"})

    def do_POST(self):
        route = self._route()
        if route is None or not self._authorized():
            return self._send(401 if route else 404, {"error": "refuse"})
        data = self._body()
        if route == "heartbeat":
            with STATE.lock:
                STATE.heartbeats += 1
                n = STATE.heartbeats
            info = data.get("deviceInfo", {})
            STATE.log(
                f"HEARTBEAT #{n} status={data.get('status')} op={data.get('currentOperation')} "
                f"errors={data.get('errors')} pending={data.get('pendingEvents')} "
                f"model={info.get('model')} sim={info.get('simOperator')} v={data.get('version')}"
            )
            stop = STATE.stop_after is not None and n >= STATE.stop_after
            reply = {"ok": True, "stop": stop}
            if STATE.explore_codes:
                reply["exploreCodes"] = STATE.explore_codes
                if n == 2:  # ordre d'exploration une seule fois (au 2e battement)
                    reply["explore"] = True
            return self._send(200, reply)
        if route == "events":
            eid = data.get("eventId")
            dup = eid in STATE.event_ids
            STATE.event_ids.add(eid)
            payload = json.dumps(data.get("payload"), ensure_ascii=False)
            if len(payload) > 2000:
                payload = payload[:2000] + "..."
            STATE.log(
                f"EVENT seq={data.get('seq')} {data.get('type')} op={data.get('operationId')} "
                f"id={str(eid)[:8]}{' (doublon ignore)' if dup else ''} payload={payload}"
            )
            return self._send(200, {"ok": True})
        if route.startswith("operations/") and route.endswith("/result"):
            op_id = route[len("operations/"):-len("/result")]
            STATE.results[op_id] = data
            STATE.log(f"RESULT {op_id} outcome={data.get('outcome')} {json.dumps(data, ensure_ascii=False)[:900]}")
            return self._send(200, {"ok": True})
        self._send(404, {"error": "route inconnue"})


def main():
    global STATE
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--scenario", default="consultation", choices=list(SCENARIOS) + ["aucun"])
    parser.add_argument("--stop-after", type=int, default=None)
    parser.add_argument("--explore", default="", help="codes racines USSD separes par des virgules (ordre explore)")
    parser.add_argument("--log", default="fake_central.log")
    args = parser.parse_args()
    scenario = None if args.scenario == "aucun" else dict(SCENARIOS[args.scenario])
    if scenario:
        scenario["operationId"] += time.strftime("-%H%M%S")  # unique : une operation deja traitee n'est jamais rejouee
    STATE = State(scenario, args.stop_after, args.log)
    STATE.explore_codes = [c for c in args.explore.split(",") if c]
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    STATE.log(f"faux central sur 127.0.0.1:{args.port}, scenario={args.scenario}, extracteur={EXTRACTOR}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
