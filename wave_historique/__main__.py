"""Lancement : py -I -X utf8 wave_historique   (depuis la racine du depot ; Ctrl+C pour arreter)."""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from wave_historique.central import Central, load_env  # noqa: E402
from wave_historique.phone import AdbPhone  # noqa: E402
from wave_historique.reader import Reader  # noqa: E402


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    once = "--once" in argv
    env = load_env(os.environ.get("WAVE_ENV", ".env"))
    url = env.get("WAVE_CENTRAL_URL") or env.get("CENTRAL_URL")
    token = env.get("WAVE_TOKEN") or env.get("EXTRACTOR_TOKEN")
    ext = env.get("WAVE_EXTRACTOR_ID") or env.get("EXTRACTOR_ID")
    if not (url and token and ext):
        print("Il manque CENTRAL_URL, EXTRACTOR_TOKEN ou EXTRACTOR_ID dans .env", file=sys.stderr)
        return 2
    interval = int(env.get("WAVE_INTERVAL", "60"))
    central = Central(url, ext, token, state_path=env.get("WAVE_STATE", ".wave_historique_state.json"), log=lambda m: print(time.strftime("%H:%M:%S"), m, flush=True))
    phone = AdbPhone()
    reader = Reader(phone, central.sink)
    reader.seen = central.seen()
    print(f"lecteur Wave Business : extracteur {ext}, cycle {interval} s (Ctrl+C pour arreter)", flush=True)
    try:
        while True:
            n, problem = reader.cycle_safe()
            if problem is None:
                central.clear_alert("appli_fermee")
                for r in list(central.state["alerts"]):
                    central.clear_alert(r)
            central.save()
            central.flush()
            try:
                info = phone.device_info() if phone.connected() else {}
            except Exception:
                info = {}
            stop = central.heartbeat("IDLE" if problem is None else "ERROR", [problem] if problem else [], info)
            central.log(f"cycle : {n} paiement(s) envoye(s), {'ok' if problem is None else problem}")
            if stop:
                print("arret demande par le serveur", flush=True)
                return 0
            if once:
                return 0 if problem is None else 1
            time.sleep(interval)
    except KeyboardInterrupt:
        print("arret", flush=True)
        return 0


if __name__ == "__main__":
    sys.exit(main())
