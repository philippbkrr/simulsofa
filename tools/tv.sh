#!/bin/zsh
# SimulSofa – Helfer fuer echte Fernseher.
# Aufruf:  tools/tv.sh <befehl> <tv-ip> [weitere]
#   connect <ip>              Mit dem Fernseher verbinden (am TV die Abfrage bestaetigen)
#   install <ip>              App installieren, Zugriff freischalten, App starten
#   report  <ip> [name]       Bericht ueber die laufende Streaming-App speichern (z. B. name=netflix)
#   cmd     <ip> <befehl>     Beliebiger Befehl, z. B. pause, play, seek:600000, role:leader
#   synclog <ip>              Sync-Protokoll (CSV) vom Fernseher holen
#   online  <ip> <raumcode> <leader|follower>   Ueber den in der App eingetragenen Server verbinden
#   offline <ip>              Online-Sync beenden
#   events  <ip>              Ereignis-Protokoll (CSV) vom Fernseher holen
set -e
ADB=${ADB:-adb}
DIR=${0:A:h}
ROOT=${DIR:h}
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
OUT="$ROOT/ergebnisse"
mkdir -p "$OUT"
what=$1; ip=$2
[[ -z "$what" || -z "$ip" ]] && { sed -n '2,13p' "$0"; exit 1; }
dev="$ip"; [[ "$ip" == *:* ]] || dev="$ip:5555"
send() { $ADB -s "$dev" shell am broadcast -a io.github.philippbkrr.simulsofa.CMD -n io.github.philippbkrr.simulsofa/.CommandReceiver --es cmd "$1" >/dev/null; }
case $what in
  connect) $ADB connect "$dev"; echo "Falls am Fernseher eine Abfrage erscheint: 'Immer erlauben' waehlen und connect erneut ausfuehren." ;;
  install)
    $ADB -s "$dev" install -r "$APK"
    $ADB -s "$dev" shell cmd notification allow_listener io.github.philippbkrr.simulsofa/io.github.philippbkrr.simulsofa.ProbeListener
    $ADB -s "$dev" shell am start -n io.github.philippbkrr.simulsofa/.MainActivity >/dev/null
    echo "Installiert. Modell: $($ADB -s "$dev" shell getprop ro.product.model) / Android $($ADB -s "$dev" shell getprop ro.build.version.release)" ;;
  report)
    name=${3:-app}
    send report; sleep 1
    f="$OUT/bericht_${ip//[.:]/-}_${name}.txt"
    { echo "Geraet: $($ADB -s "$dev" shell getprop ro.product.model) (Android $($ADB -s "$dev" shell getprop ro.build.version.release))"
      $ADB -s "$dev" logcat -d -s SimulSofa | grep -A20 "BERICHT" | tail -20 | sed 's/^.*SimulSofa: //'
      echo "--- dumpsys media_session ---"
      $ADB -s "$dev" shell dumpsys media_session | grep -E "package=|state=|metadata" | head -20; } > "$f"
    cat "$f"; echo "\nGespeichert: $f" ;;
  cmd) send "$3" ;;
  synclog)
    f="$OUT/sync_${ip//[.:]/-}.csv"
    $ADB -s "$dev" exec-out run-as io.github.philippbkrr.simulsofa cat files/sync_log.csv > "$f"
    echo "Gespeichert: $f ($(wc -l < "$f") Zeilen)" ;;
  online)
    [[ -z "$3" || -z "$4" ]] && { echo "Aufruf: tools/tv.sh online <ip> <raumcode> <leader|follower>"; exit 1; }
    $ADB -s "$dev" shell am start -n io.github.philippbkrr.simulsofa/.MainActivity >/dev/null   # Vordergrund-Dienst darf nur aus der App starten
    sleep 1
    send "online:$3"; send "role:$4"
    echo "Online im Raum $3 als $4. Status steht in der App." ;;
  offline) send "role:off"; send offline ;;
  events)
    f="$OUT/events_${ip//[.:]/-}.csv"
    $ADB -s "$dev" exec-out run-as io.github.philippbkrr.simulsofa cat files/events.csv > "$f"
    echo "Gespeichert: $f ($(wc -l < "$f") Zeilen)" ;;
  *) sed -n '2,13p' "$0"; exit 1 ;;
esac
