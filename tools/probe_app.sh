#!/bin/zsh
# Testet eine laufende App: Bericht, Pause, Play, +30 s, jeweils mit Bericht.
# Hat die App eine eigene Sitzung mit Position, steuert die Probe-App sie direkt (Stufe-1-Test).
# Sonst werden Fernbedienungs-Tasten (MEDIA_PAUSE/PLAY/FAST_FORWARD) gesendet -> Wirkung nur am Bild sichtbar.
# Aufruf: tools/probe_app.sh <ip> <paket>
ip=$1; pkg=$2; D="$ip:5555"
s(){ adb -s $D shell am broadcast -a io.github.philippbkrr.simulsofa.CMD -n io.github.philippbkrr.simulsofa/.CommandReceiver --es cmd "$1" >/dev/null; }
rep(){ adb -s $D logcat -c; s report; sleep 1; adb -s $D logcat -d -s SimulSofa | sed 's/^.*SimulSofa: //' | grep -F "$pkg" || echo "  ($pkg: keine aktive Sitzung mit Status)"; }
echo "== $pkg: Start"; first=$(rep); echo "$first"
if [[ "$first" == *"Status=PLAYING"*"Position="[0-9]* ]]; then
  echo "-> Sitzung mit Position vorhanden: Steuerung ueber die Probe-App"
  s pause; sleep 3; echo "== nach pause"; rep
  s play; sleep 3; echo "== nach play"; rep
  s rel:30000; sleep 6; echo "== nach +30 s"; rep
else
  echo "-> Keine nutzbare Sitzung: Tastentest (bitte am Bild pruefen)"
  adb -s $D shell input keyevent KEYCODE_MEDIA_PAUSE; sleep 4; echo "== nach Taste PAUSE"; rep
  adb -s $D shell input keyevent KEYCODE_MEDIA_PLAY; sleep 4; echo "== nach Taste PLAY"; rep
fi
