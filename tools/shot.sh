#!/bin/zsh
# Bildschirmfoto vom TV (entfernt Text, den manche TV-Firmware vor das PNG schreibt). Aufruf: tools/shot.sh <ip> <datei.png>
adb -s "$1:5555" exec-out screencap -p | python3 -I -c 'import sys;d=sys.stdin.buffer.read();i=d.find(b"\x89PNG");sys.stdout.buffer.write(d[i:])' > "$2"
