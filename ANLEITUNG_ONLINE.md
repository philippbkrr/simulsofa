# SimulSofa: zu zweit über das Internet schauen

SimulSofa überträgt nur Steuersignale (Play, Pause, Position), kein Bild und keinen Ton. Jeder schaut über sein eigenes Abo.

## Was ihr braucht

- Auf beiden Seiten einen Fernseher oder Stick mit **Android TV oder Google TV**. Samsung, LG und Apple TV gehen noch nicht, Fire TV ist ungetestet.
- Dieselbe Streaming-App. Lesen und Steuern klappt mit **YouTube, Prime Video und Apple TV**, Netflix geht noch nicht.
- Die App von der [Download-Seite](https://github.com/philippbkrr/simulsofa/releases).
- Die Adresse eines SimulSofa-Servers, siehe `relay/`.
- Für die Einrichtung meistens einen Laptop mit `adb` im selben WLAN.

## Einrichten (einmal je Fernseher)

1. **Einstellungen → System → Info**: 7-mal auf „Build“ klicken. Danach unter **Entwickleroptionen** „USB-Debugging“ einschalten. Neuere Geräte zeigen „Kabelloses Debugging“; dort zuerst mit `adb pair IP:PORT` koppeln.
2. Am Laptop, mit der IP-Adresse des Fernsehers:

```
adb connect 192.168.178.42
adb install simulsofa-0.4.0-preview.1.apk
adb shell cmd notification allow_listener io.github.philippbkrr.simulsofa/io.github.philippbkrr.simulsofa.ProbeListener
```

Der letzte Befehl erlaubt SimulSofa, die Wiedergabe der Streaming-App zu sehen und zu steuern. Auf manchen Geräten reicht dafür der Knopf „Zugriff erlauben“ in der App.

**Umstieg von „Couchlink Probe“:** SimulSofa ist für Android eine neue App und ersetzt die alte nicht. In der alten App „Trennen“ drücken und sie deinstallieren, sonst steuern beide denselben Film. Die Freigabe oben ist für SimulSofa neu nötig.

## Verbinden

1. Auf beiden Fernsehern SimulSofa öffnen. Oben muss **„Zugriff: ja“** stehen.
2. Auf beiden Seiten dieselbe **Serveradresse** eintragen, zum Beispiel `wss://relay.example/ws`.
3. Eine Person drückt **„Neuer Code“** und gibt den 10-stelligen Code nur an die andere weiter, die ihn eintippt. Wer den Code kennt, kann mitsteuern.
4. Eine Seite drückt **„Online als Leader“**, die andere **„Online als Follower“**. In beiden Apps steht dann „Geräte im Raum: 2“.
5. Beide öffnen denselben Film in derselben App. Der Leader startet, beide laufen gemeinsam los.
6. Pause, Play und Spulen gehen auf beiden Seiten. Am Ende **„Trennen“** drücken.

## Wenn etwas nicht geht

| Anzeige | Bedeutung |
|---|---|
| „Verbinde mit Server …“ mit Fehlertext | Kein Internet, falsche Adresse oder Server nicht erreichbar |
| „Geräte im Raum: 1“ | Code oder Serveradresse sind nicht gleich |
| „Raum ist voll“ | Es sind schon zwei Geräte im Raum. Nach einem Verbindungsabbruch bis zu 30 s warten |
| „Leader: nicht empfangen“ | Auf der anderen Seite ist niemand Leader |
| „ANDERER INHALT – kein Sync“ | Unterschiedliche Streaming-App |
| „Zugriff: NEIN“ | Freischaltung fehlt, siehe Einrichten |

Der Teststand steht in `AENDERUNGEN.md`.
