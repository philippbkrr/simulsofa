# SimulSofa: Testanleitung

Gilt für die Debug-Version ab 0.4. Nur sie enthält die Testbefehle per `adb` und den Heimnetz-Modus. Der Teststand steht in `AENDERUNGEN.md`.

Du brauchst einen Computer mit `adb` und `zsh` im selben WLAN wie der Fernseher, eine Streaming-App und für Test B einen zweiten Fernseher mit derselben App. `192.168.178.42` steht unten für die IP-Adresse deines Fernsehers.

## 1. Vorbereiten (je Fernseher)

1. **Einstellungen → System → Info**: 7-mal auf „Build“ klicken. Danach in den **Entwickleroptionen** „USB-Debugging“ einschalten. Bei „Kabelloses Debugging“ zuerst mit `adb pair IP:PORT` koppeln.
2. **Falls „Couchlink Probe“ installiert ist:** dort „Trennen“ drücken und die App deinstallieren. Sonst steuern beide Apps denselben Film.

   ```bash
   adb -s 192.168.178.42:5555 uninstall de.couchlink.probe
   ```

3. Verbinden, die Abfrage am Fernseher bestätigen und installieren:

   ```bash
   tools/tv.sh connect 192.168.178.42
   tools/tv.sh install 192.168.178.42
   ```

In SimulSofa muss danach **„Zugriff: ja“** stehen. `install` nimmt die APK aus `app/build/outputs/apk/debug/`. Selbst bauen geht mit `./gradlew :app:assembleDebug`, mit `-PrelayUrl=wss://relay.example/ws` ist der Server schon eingetragen.

## 2. Test A: Welche Streaming-Apps funktionieren?

Ein Fernseher reicht. Einen Film starten, dann:

```bash
tools/tv.sh report 192.168.178.42 youtube
tools/tv.sh cmd 192.168.178.42 pause
tools/tv.sh cmd 192.168.178.42 play
tools/tv.sh cmd 192.168.178.42 rel:30000
```

Der letzte Befehl springt 30 s vor. Notiere, ob im Bericht eine Position steht (Zahl statt „unbekannt“) und ob Pause, Play und Springen klappen.

## 3. Test B: Zwei Fernseher über das Internet

**Follower wird der Fernseher, den du per `adb` erreichst.** Nur der Follower schreibt den Versatz laufend mit, etwa viermal pro Sekunde.

1. Auf dem Follower alte Protokolle löschen:

   ```bash
   tools/tv.sh cmd 192.168.178.42 clearlog
   ```

2. Auf beiden Fernsehern dieselbe Serveradresse eintragen. Auf einer Seite „Neuer Code“ drücken, auf der anderen denselben Code eintippen.
3. Eine Seite drückt „Online als Leader“, die andere „Online als Follower“. Beide müssen **„Geräte im Raum: 2“** und einen Ping anzeigen.
4. Auf beiden denselben Film in derselben Streaming-App öffnen. Der Leader startet.
5. Diese Punkte durchgehen, jeweils mit Uhrzeit notieren und dazwischen mindestens 30 s laufen lassen:

   | Nr. | Aktion | Erwartet |
   |---|---|---|
   | 1 | Leader startet den Film | beide laufen gemeinsam los |
   | 2 | Leader pausiert und startet wieder | Follower folgt |
   | 3 | Follower pausiert und startet wieder | Leader folgt |
   | 4 | Leader spult 5 min vor | beide warten und laufen dann gemeinsam weiter |
   | 5 | Follower spult 1 min zurück | wie 4 |
   | 6 | Follower: WLAN 20 s aus, dann wieder an | verbindet sich neu und gleicht sich an |
   | 7 | mindestens 45 min ohne Eingriff laufen lassen | kein Abbruch, möglichst keine Korrektur |

6. Vor dem Trennen die Protokolle des Followers holen:

   ```bash
   tools/tv.sh synclog 192.168.178.42
   tools/tv.sh events 192.168.178.42
   ```

   Sie liegen in `ergebnisse/`. Wenn der Leader auch per `adb` erreichbar ist, dort ebenfalls `events` holen.
7. Auf beiden Seiten „Trennen“ drücken.

`sync_….csv` enthält den Versatz in der Spalte `versatz_ms`. Er beruht auf den Positionen, die die Streaming-App meldet, und sagt nichts darüber, wann Bild und Ton tatsächlich erscheinen. Dafür beide Geräte gleichzeitig filmen oder die Ausgabe messen.

## 4. Heimnetz-Modus (nur zum Entwickeln)

Er prüft nicht, wer Befehle schickt. Nur in einem Netz nutzen, dem du vertraust.

1. In SimulSofa auf einem Gerät „Leader (Heimnetz)“ drücken, auf dem anderen „Follower (Heimnetz)“.
2. Steht dort „Leader: nicht empfangen“, blockiert der Router vermutlich Broadcasts. Dann beim Follower die Adresse des Leaders setzen:

   ```bash
   tools/tv.sh cmd 192.168.178.42 peer:192.168.178.43
   ```

3. Mit „Sync aus“ beenden.

## 5. Aufräumen

```bash
adb -s 192.168.178.42:5555 uninstall io.github.philippbkrr.simulsofa
```

Danach „USB-Debugging“ am Fernseher wieder ausschalten.
