# Änderungen und Teststand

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

**0.4-dev:** automatische Tests und Bau erfolgreich. Noch nicht auf einem Fernseher, hinter Traefik oder als Docker-Image getestet. Der Nachrichtenaustausch klappt lokal mit simulierten Geräten über den neuen Relay und über den Relay-Code von 0.3. Der alte Relay protokolliert aber IP-Adressen und Raum-IDs und begrenzt weder Geräte noch Nachrichten.

    python3 -m unittest discover -s relay/tests
    ./gradlew :app:testDebugUnitTest
