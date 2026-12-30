# SimulSofa

**Two TVs, two homes, the same film at the same moment.** SimulSofa keeps the streaming apps on two Android TVs in sync over the internet. Everyone watches through their own subscription. Only control signals are sent (play, pause, position), never picture or sound.

[Deutsche Kurzfassung](#deutsche-kurzfassung)

> **Status: very early development (0.4.0-preview.1).** Setup usually needs a laptop with `adb`. The app's interface and most code comments are still in German.

## Why this exists

My best friend and I used to watch a film together every day. It was our routine. Then my friend moved to Hamburg, and we had to come up with something. We didn't find anything that worked for us on our TVs, so I built something myself.

I developed SimulSofa with the help of Claude, an AI by Anthropic. It is at a very early stage: expect rough edges and things that don't work yet. I have no commercial intentions with it. If you also have someone you miss watching films with, I'd be happy if you tried it, told me what breaks, or helped build it.

## How it works

The app reads and controls the media session that the streaming app publishes on Android. One TV is the leader, the other one the follower. Both connect to a small relay server and use it to compare their clocks. After a start or a seek, both wait until the other is ready and then start at an agreed time. Pause, play and seek work from either side.

## What works

| Item | Status |
|---|---|
| Android TV / Google TV | works on real devices |
| YouTube | synchronised in a real test between two homes |
| Prime Video, Apple TV app | position can be read and controlled |
| Netflix | does not work yet |
| Fire TV | not tested |
| Samsung, LG, Apple TV devices | not supported |

**Real-world test, 20 December 2026, version 0.3:** two TVs in two homes played YouTube for 53 minutes without a single correction, which means they stayed below the 80 ms correction threshold. In the first 5 seconds or so after a start they were 13 to 250 ms apart, after a seek 527 ms, then below 25 ms. These numbers come from the positions YouTube reports. Picture and sound were not measured.

**Version 0.4 has not run on a real TV yet.** It was tested with two Android TV emulators (Android 14) and a simulated player, not with a real streaming app. Play, pause and seek reached the other side every time. In a 10-minute run the two were 33 ms apart (median, measurement error up to about ±33 ms, higher at the start) without a correction. Details are in [AENDERUNGEN.md](AENDERUNGEN.md) (German).

Known problem: if the follower presses pause at the moment SimulSofa is correcting the playback itself, both may keep playing. Press pause again.

## Try it

Download the APK from the [releases page](https://github.com/philippbkrr/simulsofa/releases) and install it on both TVs:

```bash
adb connect <tv-ip>
adb install simulsofa-0.4.0-preview.1.apk
adb shell cmd notification allow_listener io.github.philippbkrr.simulsofa/io.github.philippbkrr.simulsofa.ProbeListener
```

The last command lets SimulSofa see and control playback in other apps. Then open SimulSofa on both TVs, enter the same server address and room code, and choose leader on one and follower on the other. The full guide is in [ANLEITUNG_ONLINE.md](ANLEITUNG_ONLINE.md) (German).

There is no public server. You need to run your own relay.

### Build it yourself

You need JDK 17 and the Android SDK with platform 34. Set `ANDROID_HOME` or create `local.properties`.

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

This is the debug build. It is signed differently, so uninstall the downloaded app first. It also contains test commands and the home network mode.

## Run your own relay

The relay is one Python file without dependencies. To try it locally:

```bash
PORT=8080 python3 relay/relay_ws.py
```

The address is then `ws://<your-ip>:8080/ws`. Only the debug build accepts `ws://`. The release build requires `wss://`, so the relay needs a reverse proxy with TLS. [relay/docker-compose.yml](relay/docker-compose.yml) contains an example for Traefik, which has not been tested in this version.

## Privacy and security

- The relay sees the name of the streaming app, position, play/pause and the IP address of each connection. It logs neither IP addresses nor rooms.
- Film titles are only sent as a keyed checksum. The key comes from the room code, which is never sent to the relay.
- Anyone who knows the room code can join and control playback. A room holds two devices.
- The debug build also has a home network mode that does not check who sends commands. Use it only in a network you trust.

Please report vulnerabilities as described in [SECURITY.md](SECURITY.md).

## Contributing

The easiest way to help is a device report: which TV and which streaming app work? You don't need to write code for that. See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[GNU Affero General Public License, version 3](LICENSE), with an [additional permission for Apple's App Store](LICENSE-EXCEPTION.md). If you distribute a modified version or offer it as a network service, you must make its source code available to its users.

SimulSofa is not affiliated with any streaming service. All trademarks belong to their owners.

## Deutsche Kurzfassung

### Warum es SimulSofa gibt

Mein bester Freund und ich haben jeden Tag zusammen einen Film geschaut, das war unsere feste Routine. Jetzt lebt er in Hamburg, und wir mussten uns etwas einfallen lassen. Wir haben nichts gefunden, das für uns am Fernseher funktioniert hat. Also habe ich selbst etwas entwickelt.

SimulSofa ist mit Hilfe von Claude entstanden, einer KI von Anthropic. Das Projekt steht noch ganz am Anfang: Rechne mit Ecken und Kanten und damit, dass manches noch nicht geht. Kommerzielle Absichten habe ich damit nicht. Wenn dir auch jemand zum Filmeschauen fehlt, probier es gern aus, sag mir, was nicht klappt, oder bau mit.

### Kurz erklärt

SimulSofa hält die Streaming-Apps auf zwei Android-Fernsehern in zwei Wohnungen synchron. Übertragen werden nur Play, Pause und Position, kein Bild und kein Ton. Jeder schaut über sein eigenes Abo.

Version 0.3 lief im Praxistest 53 Minuten YouTube ohne Korrektur. Version 0.4 ist im Emulator mit einem simulierten Player getestet, aber noch auf keinem echten Fernseher. Netflix geht noch nicht. Einen öffentlichen Server gibt es nicht, du brauchst einen eigenen.

- App herunterladen: [Vorabversion](https://github.com/philippbkrr/simulsofa/releases)
- Einrichten und verbinden: [ANLEITUNG_ONLINE.md](ANLEITUNG_ONLINE.md)
- Geräte und Streaming-Apps prüfen: [TESTANLEITUNG.md](TESTANLEITUNG.md)
- Änderungen und Teststand: [AENDERUNGEN.md](AENDERUNGEN.md)

Fehler und Geräteberichte sind auch auf Deutsch willkommen.
