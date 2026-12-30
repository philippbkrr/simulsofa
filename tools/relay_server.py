"""SimulSofa Relay-Server (UDP).

Beide Fernseher verbinden sich von sich aus mit diesem Server (geht durch jeden Heimrouter),
treffen sich in einem Raum und tauschen darueber ihren Zustand aus. Zusaetzlich beantwortet der
Server Pings fuer den Uhrabgleich.

Nachrichten:  J|raum|id  (Beitritt/Keepalive)   P|raum|id|t0 -> Q|t0|serverzeit
              S/C/R/X/F|raum|id|...  (Zustand, Befehle, Bereit-Meldungen: an alle anderen im Raum)

Zum Testen kann eine Internet-Strecke simuliert werden (gilt fuer jede Richtung, also pro Paket):
  python3 relay_server.py --port 47900 --delay 25 --jitter 15 --loss 0.02
"""
import argparse, asyncio, random, time

def now_ms() -> int:
    return int(time.monotonic() * 1000)

class Relay(asyncio.DatagramProtocol):
    def __init__(self, delay, jitter, loss):
        self.delay, self.jitter, self.loss = delay, jitter, loss
        self.rooms = {}      # raum -> {id: (addr, zuletzt_gesehen)}
        self.stats = {"in": 0, "out": 0, "lost": 0}

    def connection_made(self, transport):
        self.transport = transport

    def _later(self, fn):
        """Simulierte Netzstrecke: Verlust und Verzoegerung mit Schwankung."""
        if random.random() < self.loss:
            self.stats["lost"] += 1
            return
        d = max(0.0, self.delay + random.uniform(-self.jitter, self.jitter)) / 1000
        asyncio.get_running_loop().call_later(d, fn)

    def datagram_received(self, data, addr):
        self.stats["in"] += 1
        # Eingangsstrecke (Client -> Server) simulieren
        self._later(lambda: self._handle(data, addr))

    def _send(self, msg: bytes, addr):
        # Ausgangsstrecke (Server -> Client) simulieren
        def go():
            self.transport.sendto(msg, addr)
            self.stats["out"] += 1
        self._later(go)

    def _handle(self, data, addr):
        try:
            f = data.decode().split("|")
        except UnicodeDecodeError:
            return
        if len(f) < 3:
            return
        kind, room, cid = f[0], f[1], f[2]
        members = self.rooms.setdefault(room, {})
        if kind in ("J", "P", "S", "C", "R", "X", "F"):
            if cid not in members:
                print(f"{time.strftime('%H:%M:%S')} Raum {room}: {cid} von {addr[0]}:{addr[1]} beigetreten", flush=True)
            members[cid] = (addr, time.monotonic())
        if kind == "P" and len(f) >= 4:
            # Serverzeit moeglichst spaet stempeln: erst beim tatsaechlichen Absenden
            def pong():
                self.transport.sendto(f"Q|{f[3]}|{now_ms()}".encode(), addr)
                self.stats["out"] += 1
            self._later(pong)
        elif kind in ("S", "C", "R", "X", "F"):  # alles Weitere an die anderen im Raum
            for other, (oaddr, seen) in list(members.items()):
                if other != cid and time.monotonic() - seen < 10:
                    self._send(data, oaddr)

async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=47900)
    ap.add_argument("--delay", type=float, default=0, help="Einweg-Verzoegerung in ms (pro Richtung)")
    ap.add_argument("--jitter", type=float, default=0, help="+/- Schwankung in ms")
    ap.add_argument("--loss", type=float, default=0, help="Paketverlust 0..1")
    a = ap.parse_args()
    loop = asyncio.get_running_loop()
    proto = Relay(a.delay, a.jitter, a.loss)
    await loop.create_datagram_endpoint(lambda: proto, local_addr=("0.0.0.0", a.port))
    print(f"Relay laeuft auf UDP {a.port}  (Strecke: {a.delay}+/-{a.jitter} ms je Richtung, Verlust {a.loss*100:.0f} %)", flush=True)
    while True:
        await asyncio.sleep(30)
        print(f"{time.strftime('%H:%M:%S')} Pakete rein {proto.stats['in']}, raus {proto.stats['out']}, verloren {proto.stats['lost']}", flush=True)

if __name__ == "__main__":
    asyncio.run(main())
