#!/bin/bash
# Saisie adb gardee : refuse d'agir si l'appli au premier plan n'est pas MoTrans.
export MSYS_NO_PATHCONV=1
ADB=/c/Users/lapep/Android/Sdk/platform-tools/adb.exe
focus_ok() { $ADB shell dumpsys window | grep mCurrentFocus | grep -q "${PKG:-ci.motrans.ussdbridge}/"; }
gtap() { focus_ok || { echo "FOCUS PERDU, arret"; exit 9; }; $ADB shell input tap "$1" "$2"; }
gtext() { focus_ok || { echo "FOCUS PERDU, arret"; exit 9; }; $ADB shell input text "$1"; }
gkey() { focus_ok || { echo "FOCUS PERDU, arret"; exit 9; }; $ADB shell input keyevent "$@"; }
# setf y texte : vide le champ puis saisit
setf() {
  gtap 360 "$1"; gkey KEYCODE_MOVE_END
  gkey $(printf "KEYCODE_DEL %.0s" $(seq 70))
  gtext "$2"; gkey KEYCODE_BACK; sleep 1
}
