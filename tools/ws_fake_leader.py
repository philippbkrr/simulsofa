"""Simulierter Leader ueber das WebSocket-Relay (fuer Tests ohne zweites Geraet).

Spielt einen virtuellen Film und fuehrt das v3-Protokoll aus: S-Zustand alle 500 ms, Wartepunkt
(prep -> warten auf R -> play zu Serverzeit T), C wird bis zur Bestaetigung (A) wiederholt.
Uebernimmt Bedienung vom Follower (X upause/uplay/useek). Gibt alles mit Zeitstempel aus.

  python3 -I tools/ws_fake_leader.py wss://relay.example/ws abcde-fgh23 \
      --pkg com.google.android.youtube.tv --start 30000 --script "20:pause,28:play,50:jump60000,75:jump-20000,100:end"
  --drop 0.3   verwirft 30 % der eigenen C-Nachrichten beim ersten Senden (prueft die Wiederholung)
"""
import argparse, base64, hashlib, hmac, os, random, socket, ssl, struct, threading, time
from urllib.parse import urlparse

def mono(): return int(time.monotonic() * 1000)

class WS:
    def __init__(self, url):
        u = urlparse(url)
        port = u.port or (443 if u.scheme == "wss" else 80)
        s = socket.create_connection((u.hostname, port), 8)
        if u.scheme == "wss":
            s = ssl.create_default_context().wrap_socket(s, server_hostname=u.hostname)
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        key = base64.b64encode(os.urandom(16)).decode()
        s.sendall((f"GET {u.path or '/'} HTTP/1.1\r\nHost: {u.hostname}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                   f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            buf += s.recv(1024)
        if b" 101" not in buf.split(b"\r\n")[0]:
            raise SystemExit("Handshake fehlgeschlagen: " + buf.decode(errors="replace"))
        self.s, self.rest, self.lock = s, buf.split(b"\r\n\r\n", 1)[1], threading.Lock()

    def send(self, text):
        d = text.encode(); m = os.urandom(4); n = len(d)
        h = bytes([0x81, 0x80 | n]) if n < 126 else bytes([0x81, 0x80 | 126]) + struct.pack("!H", n)
        with self.lock:
            self.s.sendall(h + m + bytes(b ^ m[i & 3] for i, b in enumerate(d)))

    def _read(self, n):
        while len(self.rest) < n:
            chunk = self.s.recv(4096)
            if not chunk: raise EOFError
            self.rest += chunk
        out, self.rest = self.rest[:n], self.rest[n:]
        return out

    def recv(self):
        b1, b2 = self._read(2)
        n = b2 & 0x7F
        if n == 126: n = struct.unpack("!H", self._read(2))[0]
        data = self._read(n)
        return b1 & 0x0F, data.decode(errors="replace")

ap = argparse.ArgumentParser()
ap.add_argument("url"); ap.add_argument("room")
ap.add_argument("--pkg", default="io.github.philippbkrr.simulsofa.testplayer")
ap.add_argument("--start", type=int, default=30000)
ap.add_argument("--script", default="20:pause,28:play,50:jump60000,75:jump-20000,100:end")
ap.add_argument("--drop", type=float, default=0.0)
ap.add_argument("--title", default="")
a = ap.parse_args()

# Wie RoomCode.java: der Server sieht nur die abgeleitete Raum-ID und Titel nur als Pruefsumme
_k = hashlib.pbkdf2_hmac("sha256", a.room.lower().replace("-", "").encode(), b"simulsofa-room-v1", 100_000, 32)
a.room = _k[:16].hex()
a.title = hmac.new(_k[16:], a.title.encode(), "sha256").hexdigest()[:16] if a.title else ""

ws = WS(a.url)
ID = "fake" + hex(random.randint(0, 0xFFFF))[2:]
T0 = time.monotonic()
def log(*x): print(f"{time.monotonic()-T0:7.2f}s", *x, flush=True)

lock = threading.RLock()
st = {"playing": False, "base": a.start, "base_t": mono(), "busy": False}
clock = {"offset": 0, "rtt": None}
samples = []
seq = [0]
pending = {"rest": None, "seq": -1, "what": None, "acked": set(), "first": 0, "last": 0, "n": 0}
ready = set(); followers = {}
cycle = {"seq": -1, "pos": 0, "t": 0}

def pos():
    with lock:
        return int(st["base"] + ((mono() - st["base_t"]) if st["playing"] else 0))
def set_state(playing, p=None):
    with lock:
        st["base"] = pos() if p is None else p; st["base_t"] = mono(); st["playing"] = playing
def server_now(): return mono() + clock["offset"] if clock["rtt"] is not None else -1
def send(kind, rest): ws.send(f"{kind}|{a.room}|{ID}|{rest}")

def sendC(s, what, p, extra="-"):
    rest = f"{s}|{what}|{p}|{extra}"
    pending.update(rest=rest, seq=s, what=what, acked=set(), first=mono(), last=mono(), n=0)
    if random.random() < a.drop:
        log(f"C {what} seq={s} absichtlich verworfen (Test der Wiederholung)")
    else:
        send("C", rest)
    log(f"-> C {what} seq={s} pos={p} {extra}")

def start_cycle(reason):
    with lock:
        set_state(False)
        seq[0] += 1
        cycle.update(seq=seq[0], pos=pos(), t=mono())
        ready.clear(); st["busy"] = True
    log(f"Wartepunkt seq={seq[0]} ({reason}) pos={cycle['pos']}")
    sendC(cycle["seq"], "prep", cycle["pos"])

def active():
    return {f for f, t in followers.items() if mono() - t < 5000}

def ticker():
    last_s = last_p = 0; pings = 0
    while True:
        now = mono()
        if now - last_p > (300 if pings < 8 else 3000):
            send("P", str(mono())); last_p = now; pings += 1
        if now - last_s > 500:
            send("S", f"{1 if st['playing'] else 0}|{pos()}|{server_now()}|{a.pkg}|0|{a.title}|{1 if st['busy'] else 0}")
            last_s = now
        with lock:
            if pending["rest"]:
                act = active()
                if act and pending["acked"] >= act:
                    log(f"   bestaetigt: {pending['what']} seq={pending['seq']} nach {pending['n']} Wiederholungen von {sorted(pending['acked'])}")
                    pending["rest"] = None
                elif now - pending["first"] > 8000:
                    log(f"   UNBESTAETIGT: {pending['what']} seq={pending['seq']}"); pending["rest"] = None
                elif now - pending["last"] >= 400:
                    send("C", pending["rest"]); pending["last"] = now; pending["n"] += 1
            if st["busy"] and cycle["seq"] >= 0 and pending.get("what") != "play":
                allr = ready >= active() and active()
                if allr or now - cycle["t"] > 10000:
                    T = server_now() + max(400, 3 * (clock["rtt"] or 0)) + 100
                    log(f"alle bereit ({sorted(ready)}) nach {now-cycle['t']} ms" if allr else "TIMEOUT beim Warten auf bereit")
                    sendC(cycle["seq"], "play", cycle["pos"], str(T))
                    def go(s=cycle["seq"]):
                        set_state(True, cycle["pos"]); st["busy"] = False; log(f"Leader spielt (seq={s}) Serverzeit {server_now()}")
                    threading.Timer(max(0, T - server_now()) / 1000, go).start()
                    cycle["seq"] = -1
        time.sleep(0.05)

def receiver():
    while True:
        try:
            op, text = ws.recv()
        except EOFError:
            log("Verbindung getrennt"); os._exit(1)
        t3 = mono()
        f = text.split("|")
        if f[0] == "Q":
            rtt = t3 - int(f[1]); off = int(f[2]) - (int(f[1]) + rtt // 2)
            samples.append((rtt, off)); del samples[:-8]
            b = min(samples); clock["rtt"], clock["offset"] = b
        elif f[0] == "M":
            log(f"Server: {f[2]} Geraete im Raum")
        elif len(f) >= 3 and f[2] != ID:
            frm = f[2]
            with lock:
                if f[0] in "FRAX": followers[frm] = mono()
                if f[0] == "A" and int(f[3]) == pending["seq"] and f[4] == pending["what"]:
                    pending["acked"].add(frm)
                elif f[0] == "R":
                    if int(f[3]) == cycle["seq"] and frm not in ready:
                        ready.add(frm); log(f"<- bereit von {frm} seq={f[3]}")
                elif f[0] == "X":
                    if f[3] == "log":
                        if f[4] not in ("anlaufzeit", "anhaltezeit"): log(f"   [Follower-Ereignis] {f[4]} {f[5] if len(f) > 5 else ''}")
                        continue
                    log(f"<- X {f[3]} {f[4]} von {frm}")
                    if not st["busy"]:
                        if f[3] == "upause" and st["playing"]:
                            set_state(False); seq[0] += 1; sendC(seq[0], "pause", pos())
                        elif f[3] == "uplay" and not st["playing"]:
                            start_cycle("follower_play")
                        elif f[3] == "useek":
                            set_state(st["playing"], int(f[4]))
                            if st["playing"]: start_cycle("follower_sprung")
                            else: seq[0] += 1; sendC(seq[0], "pause", pos())
                        elif f[3] == "hold" and st["playing"]:
                            ms = int(f[4]); set_state(False); st["busy"] = True
                            def resume(): set_state(True); st["busy"] = False
                            threading.Timer(ms / 1000, resume).start()
                        elif f[3] == "resync":
                            start_cycle("follower_resync")

threading.Thread(target=receiver, daemon=True).start()
threading.Thread(target=ticker, daemon=True).start()
send("J", "")
log(f"Fake-Leader {ID} im Raum {a.room}, Paket {a.pkg}")
time.sleep(2)
set_state(False)
start_cycle("start")
for item in a.script.split(","):
    at, ev = item.split(":")
    while time.monotonic() - T0 < float(at): time.sleep(0.05)
    while st["busy"]: time.sleep(0.05)
    log(f"== Aktion: {ev}  (Ping {clock['rtt']} ms)")
    if ev == "end": break
    if ev == "pause":
        set_state(False); seq[0] += 1; sendC(seq[0], "pause", pos())
    elif ev == "play":
        start_cycle("play")
    elif ev.startswith("jump"):
        set_state(st["playing"], pos() + int(ev[4:]))
        if st["playing"]: start_cycle("sprung")
        else: seq[0] += 1; sendC(seq[0], "pause", pos())
    elif ev == "wait":
        pass
time.sleep(1)
log("fertig")
