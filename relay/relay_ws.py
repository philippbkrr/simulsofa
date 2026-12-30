"""SimulSofa Relay (WebSocket), nur Python-Standardbibliothek.

Laeuft hinter Traefik (TLS) als wss://<host>/ws. Ein Fernseher verbindet sich, tritt einem Raum bei
und bekommt alle Nachrichten der anderen im Raum. Pings werden fuer den Uhrabgleich beantwortet.

Nachrichten (Text, '|' getrennt, wie beim UDP-Relay):
  J|raum|id              Beitritt / Keepalive        -> M|raum|anzahl an alle im Raum
  P|raum|id|t0           Ping                        -> Q|t0|serverzeit
  S/C/R/X/F/A|raum|id|...                            -> an alle anderen im Raum
Der Server antwortet mit E|grund und trennt, wenn er etwas ablehnt (voll, raum, tempo, viele).
GET /  liefert eine kurze Statusseite (Healthcheck).

Schutz: Raeume haben eine 128-Bit-ID, die die App aus einem zufaelligen Code ableitet; lesbare Namen werden abgelehnt.
Ein Raum fasst MAX_ROOM Geraete. Verbindungen und Nachrichten sind begrenzt. IP-Adressen liegen nur fuer diese
Begrenzung im Speicher, weder sie noch Raum-IDs werden protokolliert.
"""
import asyncio, base64, hashlib, os, re, struct, time

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
FORWARD = set("SCRXFA")
MAX_MSG = 2048
ROOM_ID = re.compile(r"[0-9a-f]{32}")
CLIENT_ID = re.compile(r"[0-9a-z]{1,32}")
MAX_ROOM = int(os.environ.get("MAX_ROOM", "2"))          # Geraete je Raum
MAX_CONN = int(os.environ.get("MAX_CONN", "500"))        # Verbindungen insgesamt
MAX_CONN_IP = int(os.environ.get("MAX_CONN_IP", "10"))   # gleichzeitig je IP
NEW_PER_MIN = int(os.environ.get("NEW_PER_MIN", "30"))   # neue Verbindungen je IP und Minute
MSG_RATE = float(os.environ.get("MSG_RATE", "30"))       # Nachrichten je Sekunde und Verbindung
MSG_BURST = 60
MAX_BACKLOG = 64 * 1024                                  # ungesendete Bytes, bevor getrennt wird
TRUST_PROXY = os.environ.get("TRUST_PROXY") == "1"       # X-Forwarded-For auswerten

class Refused(Exception):
    """Anfrage abgelehnt; der Text geht als E|grund an den Client."""

def now_ms():
    return int(time.monotonic() * 1000)

def log(*a):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), *a, flush=True)

class Client:
    def __init__(self, w):
        self.w, self.room, self.cid = w, None, None
        self.tokens, self.refilled = MSG_BURST, time.monotonic()

    def spend(self):
        """Tempolimit (Token-Bucket)."""
        now = time.monotonic()
        self.tokens = min(MSG_BURST, self.tokens + (now - self.refilled) * MSG_RATE)
        self.refilled = now
        if self.tokens < 1:
            raise Refused("tempo")
        self.tokens -= 1

    def send(self, text):
        data = text.encode()
        n = len(data)
        head = bytes([0x81, n]) if n < 126 else bytes([0x81, 126]) + struct.pack("!H", n)
        try:
            if self.w.transport.get_write_buffer_size() > MAX_BACKLOG:
                self.w.transport.abort(); return
            self.w.write(head + data)
        except Exception:
            pass

rooms = {}      # raum -> set(Client)
stats = {"in": 0, "out": 0, "conn": 0, "refused": 0}
per_ip = {}     # ip -> [offene Verbindungen, Beginn des Minutenfensters, neue im Fenster]

def admit(ip):
    now = time.monotonic()
    if len(per_ip) > 10000:
        for k in [k for k, v in per_ip.items() if v[0] == 0 and now - v[1] > 60]:
            del per_ip[k]
    e = per_ip.setdefault(ip, [0, now, 0])
    if now - e[1] > 60:
        e[1], e[2] = now, 0
    e[2] += 1
    if stats["conn"] >= MAX_CONN or e[0] >= MAX_CONN_IP or e[2] > NEW_PER_MIN:
        stats["refused"] += 1
        return False
    e[0] += 1
    return True

def release(ip):
    e = per_ip[ip]
    e[0] -= 1

def members(room):
    return rooms.get(room, set())

def announce(room):
    m = members(room)
    for c in m:
        c.send(f"M|{room}|{len(m)}")

def leave(c):
    if c.room and c in members(c.room):
        rooms[c.room].discard(c)
        if rooms[c.room]:
            announce(c.room)
        else:
            del rooms[c.room]

def join(c, room, cid):
    if not ROOM_ID.fullmatch(room) or not CLIENT_ID.fullmatch(cid):
        raise Refused("raum")
    for o in list(members(room)):       # dasselbe Geraet nach Verbindungsabbruch: alte Verbindung ersetzen
        if o.cid == cid:
            leave(o)
            o.w.transport.abort()
    if len(members(room)) >= MAX_ROOM:
        raise Refused("voll")
    c.room, c.cid = room, cid
    rooms.setdefault(room, set()).add(c)
    announce(room)

def handle(c, text):
    stats["in"] += 1
    c.spend()
    f = text.split("|")
    if len(f) < 3:
        return
    kind, room, cid = f[0], f[1], f[2]
    if c.room is None:
        join(c, room, cid)
    elif (c.room, c.cid) != (room, cid):
        raise Refused("raum")           # Raum und Kennung stehen je Verbindung fest
    if kind == "P" and len(f) >= 4:
        c.send(f"Q|{f[3][:20]}|{now_ms()}")
        stats["out"] += 1
    elif kind == "J":
        c.send(f"M|{room}|{len(members(room))}")
    elif kind in FORWARD:
        for o in list(members(room)):
            if o is not c:
                o.send(text)
                stats["out"] += 1

async def read_frame(r):
    b1, b2 = await r.readexactly(2)
    op, masked, n = b1 & 0x0F, b2 & 0x80, b2 & 0x7F
    if not masked or not b1 & 0x80 or (op >= 8 and n > 125):
        raise ValueError("ungueltiger Rahmen")   # RFC 6455: Clients maskieren; Fragmente braucht das Protokoll nicht
    if n == 126:
        n = struct.unpack("!H", await r.readexactly(2))[0]
    elif n == 127:
        n = struct.unpack("!Q", await r.readexactly(8))[0]
    if n > MAX_MSG:
        raise ValueError("zu gross")
    mask = await r.readexactly(4)
    data = bytearray(await r.readexactly(n))
    for i in range(n):
        data[i] ^= mask[i & 3]
    return op, bytes(data)

async def conn(r, w):
    try:
        req = await asyncio.wait_for(r.readuntil(b"\r\n\r\n"), 10)
    except Exception:
        w.close(); return
    lines = req.decode(errors="replace").split("\r\n")
    hdr = {}
    for l in lines[1:]:
        if ":" in l:
            k, v = l.split(":", 1); hdr[k.strip().lower()] = v.strip()
    ip = (w.get_extra_info("peername") or ("?",))[0]
    if TRUST_PROXY and hdr.get("x-forwarded-for"):
        ip = hdr["x-forwarded-for"].split(",")[-1].strip()   # letzter Eintrag stammt vom eigenen Proxy
    if hdr.get("upgrade", "").lower() != "websocket" or "sec-websocket-key" not in hdr:
        body = ("SimulSofa Relay laeuft.\n").encode()
        w.write(b"HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                + str(len(body)).encode() + b"\r\nConnection: close\r\n\r\n" + body)
        await w.drain(); w.close(); return
    if not admit(ip):
        w.write(b"HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        await w.drain(); w.close(); return
    acc = base64.b64encode(hashlib.sha1((hdr["sec-websocket-key"] + GUID).encode()).digest()).decode()
    w.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
             f"Sec-WebSocket-Accept: {acc}\r\n\r\n").encode())
    sock = w.get_extra_info("socket")
    if sock is not None:
        try:
            import socket; sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except Exception:
            pass
    c = Client(w)
    stats["conn"] += 1
    try:
        while True:
            op, data = await asyncio.wait_for(read_frame(r), 30)  # Client pingt alle 3 s
            if op == 0x1:
                handle(c, data.decode(errors="replace"))
            elif op == 0x9:
                w.write(bytes([0x8A, len(data)]) + data)
            elif op == 0x8:
                break
            await w.drain()
    except Refused as e:
        stats["refused"] += 1
        c.send(f"E|{e}")
    except Exception:
        pass
    finally:
        stats["conn"] -= 1
        release(ip)
        leave(c)
        try:
            w.close()
        except Exception:
            pass

async def main():
    port = int(os.environ.get("PORT", "8080"))
    srv = await asyncio.start_server(conn, "0.0.0.0", port)
    log(f"SimulSofa Relay (WebSocket) auf Port {port}")
    async with srv:
        while True:
            await asyncio.sleep(300)
            log(f"Status: Verbindungen {stats['conn']}, Raeume {len(rooms)}, Nachrichten rein {stats['in']}, raus {stats['out']}, abgelehnt {stats['refused']}")

if __name__ == "__main__":
    asyncio.run(main())
