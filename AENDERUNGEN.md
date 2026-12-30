# Änderungen und Teststand

## 0.4.0-preview.1 (30.12.2026)

- **Eingabe:** Die Serveradresse lässt sich jetzt auch mit der Bildschirmtastatur eintragen. Vorher verschwand das Feld.
- **Pause am Follower:** wird auch kurz nach einem gemeinsamen Start erkannt und wiederholt, bis der Leader steht.
- **Verbindungslücke:** Pausiert der Leader in dieser Zeit, stellt sich der Follower danach auf dieselbe Stelle.

## 0.4-dev (30.12.2026)

- **Name:** SimulSofa statt des früheren Arbeitsnamens Couchlink. App-Kennung `io.github.philippbkrr.simulsofa`.
- **Räume:** zufälliger Code mit 10 Zeichen statt frei wählbarem Namen. Der Server sieht nur eine daraus abgeleitete ID und lässt höchstens 2 Geräte zu.
- **Relay:** begrenzt Verbindungen und Nachrichten, protokolliert weder IP-Adressen noch Räume. `docker-compose.yml` baut aus lesbarem Code.
- **Testbefehle per adb:** nur in der Debug-Version, dort nur für die adb-Shell (Berechtigung `DUMP`).
- **Heimnetz-Modus:** nur in der Debug-Version und nur, solange er eingeschaltet ist. Dort weiterhin ohne Prüfung des Absenders.
- **Server:** in der App einstellbar, Voreinstellung beim Bauen mit `-PrelayUrl=wss://…/ws`. Die Release-Version erlaubt nur `wss://`.
- **Filmtitel:** gehen nur noch als Prüfsumme an den Server.

Der Server sieht weiterhin den Namen der Streaming-App, Position, Play/Pause und die IP-Adresse der Verbindung. Version 0.4 kann sich nicht mit 0.3 verbinden, beide Geräte brauchen 0.4.

## Teststand

**0.3, Praxistest am 20.12.2026: bestanden.** Zwei echte Fernseher in zwei Haushalten über das Internet, YouTube. 53 Minuten am Stück ohne eine Korrektur, also unter der Korrekturschwelle von 80 ms, kein Verbindungsabbruch. In den ersten rund 5 s nach einem Start lagen die Geräte 13 bis 250 ms auseinander, nach einem Sprung 527 ms, danach unter 25 ms. Alle Werte stammen aus den Positionen, die YouTube meldet. Bild und Ton wurden nicht gemessen, und der laufende Versatz wurde nicht mitgeschrieben.

**0.4 im Emulator, 30.12.2026: bestanden, mit einer bekannten Lücke.** Zwei Android-TV-Emulatoren (Android 14), simulierter Player, Verbindung über einen Relay mit dem Code von 0.3. Noch auf keinem echten Fernseher und mit keiner echten Streaming-App getestet, Bild und Ton nicht gemessen.

| Messung | Fassung | Ergebnis |
|---|---|---|
| Pause, Play, ±10 s von beiden Seiten | 0.4-dev | 24 von 24 übertragen |
| 10 Minuten ungestört | 0.4-dev | Median 33 ms, höchstens 65 ms, 0 Korrekturen (Messfehler ±24 bis 33 ms, am Anfang bis ±87 ms) |
| Pause, Play, ±10 s nach den Korrekturen am Code | preview.1 | 8 von 8 übertragen |
| Pause am Follower kurz nach gemeinsamem Start | preview.1 | 8 von 8 |
| Pause am Follower rund um eine Korrektur | preview.1 | 7 von 11 |
| 20 s Verbindungsabbruch mit Pause am Leader | preview.1 | danach beide pausiert, 0 ms Versatz |

**Bekannter Fehler:** Drückt der Follower auf Pause, während SimulSofa die Wiedergabe selbst kurz anhält, laufen danach beide weiter. Noch einmal Pause drücken hilft.

Der neue Relay ist mit automatischen Tests und simulierten Geräten geprüft, aber noch nicht mit der App, hinter Traefik oder als Docker-Image. Der alte Relay protokolliert IP-Adressen und Raum-IDs und begrenzt weder Geräte noch Nachrichten.

    python3 -m unittest discover -s relay/tests
    ./gradlew :app:testDebugUnitTest
