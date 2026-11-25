"""Telephone pilote par adb. Seules operations : lire l'etat, reveiller, lancer Wave, appui, retour, glissement.

Aucune saisie de texte (jamais de code ni de PIN) : pas de `input text`.
"""
import os
import re
import shutil
import subprocess
import time

DEFAULT_ADB = "C:/Users/lapep/Android/Sdk/platform-tools/adb.exe"


class PhoneError(Exception):
    pass


class AdbPhone:
    def __init__(self, adb=None, serial=None, timeout=20):
        self.adb = adb or os.environ.get("WAVE_ADB") or (DEFAULT_ADB if os.path.exists(DEFAULT_ADB) else shutil.which("adb")) or "adb"
        self.serial = serial or os.environ.get("WAVE_SERIAL") or None
        self.timeout = timeout

    def _run(self, *args, binary=False):
        cmd = [self.adb] + (["-s", self.serial] if self.serial else []) + list(args)
        try:
            p = subprocess.run(cmd, capture_output=True, timeout=self.timeout)
        except (subprocess.TimeoutExpired, FileNotFoundError, OSError) as e:
            raise PhoneError(f"adb : {type(e).__name__}") from e
        if p.returncode != 0:
            raise PhoneError("adb : " + p.stderr.decode("utf-8", "replace").strip()[:200])
        return p.stdout if binary else p.stdout.decode("utf-8", "replace")

    def connected(self):
        try:
            out = self._run("devices")
        except PhoneError:
            return False
        rows = [l.split() for l in out.splitlines()[1:] if l.strip()]
        rows = [r for r in rows if not self.serial or r[0] == self.serial]
        return any(len(r) > 1 and r[1] == "device" for r in rows)

    def device_info(self):
        def prop(k):
            try:
                return self._run("shell", "getprop", k).strip()
            except PhoneError:
                return ""
        return {"deviceId": self.serial or "", "model": prop("ro.product.model"),
                "androidVersion": prop("ro.build.version.release"), "ussdBackend": "adb-wave-history"}

    def awake(self):
        return "mWakefulness=Awake" in self._run("shell", "dumpsys", "power")

    def locked(self):
        out = self._run("shell", "dumpsys", "window")
        return bool(re.search(r"(isStatusBarKeyguard|mShowingLockscreen|mDreamingLockscreen)=true", out)) or \
            "mKeyguardShowing=true" in out or "KeyguardShowing=true" in out

    def foreground(self):
        """'com.pkg/.Activity' de la fenetre au premier plan, ou None."""
        out = self._run("shell", "dumpsys", "window")
        m = re.search(r"mCurrentFocus=Window\{[^ ]+ [^ ]+ ([^\s}]+)", out)
        return m.group(1) if m else None

    def wake(self):
        self._run("shell", "input", "keyevent", "KEYCODE_WAKEUP")

    def launch(self, package):
        self._run("shell", "monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1")

    def tap(self, x, y):
        self._run("shell", "input", "tap", str(int(x)), str(int(y)))

    def back(self):
        self._run("shell", "input", "keyevent", "KEYCODE_BACK")

    def swipe(self, x1, y1, x2, y2, ms=300):
        self._run("shell", "input", "swipe", *map(lambda v: str(int(v)), (x1, y1, x2, y2, ms)))

    def dump(self):
        self._run("shell", "uiautomator", "dump", "/sdcard/wave_historique_dump.xml")
        return self._run("exec-out", "cat", "/sdcard/wave_historique_dump.xml", binary=True).decode("utf-8", "replace")

    def sleep(self, s):
        time.sleep(s)
