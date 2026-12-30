"""python3 -m unittest discover -s relay/tests"""
import asyncio, base64, contextlib, hashlib, hmac, io, os, pathlib, struct, sys, unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
import relay_ws as R

ROOM, OTHER = "a" * 32, "b" * 32


class Conn:
    @classmethod
    async def open(cls, port, headers=""):
        c = cls()
        c.r, c.w = await asyncio.open_connection("127.0.0.1", port)
        key = base64.b64encode(os.urandom(16)).decode()
        c.w.write((f"GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n{headers}"
                   f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
        c.status = (await c.r.readuntil(b"\r\n\r\n")).split(b"\r\n")[0].decode()
        return c

    def send(self, text, masked=True):
        d = text.encode(); m = os.urandom(4) if masked else b""
        body = bytes(b ^ m[i & 3] for i, b in enumerate(d)) if masked else d
        n = len(d); bit = 0x80 if masked else 0
        head = bytes([0x81, bit | n]) if n < 126 else bytes([0x81, bit | 126]) + struct.pack("!H", n)
        self.w.write(head + m + body)

    async def recv(self, timeout=1.0):
        """Naechste Nachricht; None bei Trennung, Zeitueberschreitung wirft TimeoutError."""
        async def go():
            try:
                _, n = await self.r.readexactly(2)
                if n == 126:
                    n = struct.unpack("!H", await self.r.readexactly(2))[0]
                return (await self.r.readexactly(n)).decode()
            except (asyncio.IncompleteReadError, ConnectionError):
                return None
        return await asyncio.wait_for(go(), timeout)

    async def until(self, prefix):
        while True:
            m = await self.recv()
            if m is None or m.startswith(prefix):
                return m


class RelayTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        R.rooms.clear(); R.per_ip.clear(); R.stats.update({k: 0 for k in R.stats})
        self.srv = await asyncio.start_server(R.conn, "127.0.0.1", 0)
        self.port = self.srv.sockets[0].getsockname()[1]
        self.open = []

    async def asyncTearDown(self):
        for c in self.open:
            c.w.close()
        self.srv.close()
        await asyncio.sleep(0.05)

    async def client(self, headers=""):
        c = await Conn.open(self.port, headers); self.open.append(c); return c

    async def joined(self, cid, room=ROOM):
        c = await self.client(); c.send(f"J|{room}|{cid}")
        self.assertTrue((await c.recv()).startswith("M|")); return c

    async def test_forward_and_ping(self):
        a, b = await self.joined("a1"), await self.joined("b1")
        a.send(f"C|{ROOM}|a1|1|pause|5000|-")
        self.assertEqual(await b.until("C"), f"C|{ROOM}|a1|1|pause|5000|-")
        b.send(f"P|{ROOM}|b1|123")
        self.assertTrue((await b.until("Q")).startswith("Q|123|"))

    async def test_readable_room_names_are_refused(self):
        c = await self.client(); c.send("J|wohnzimmer-test|x1")
        self.assertEqual(await c.recv(), "E|raum")
        self.assertIsNone(await c.recv())

    async def test_third_device_is_refused_and_cannot_send(self):
        a, b = await self.joined("a1"), await self.joined("b1")
        c = await self.client(); c.send(f"C|{ROOM}|c1|1|pause|0|-")
        self.assertEqual(await c.recv(), "E|voll")
        b.send(f"P|{ROOM}|b1|7")
        self.assertTrue((await b.until("Q")).startswith("Q|7|"))
        with self.assertRaises(asyncio.TimeoutError):
            while True:
                self.assertFalse((await a.recv(0.3)).startswith("C|"))

    async def test_rooms_are_separate_and_fixed(self):
        a = await self.joined("a1"); b = await self.joined("b1", OTHER)
        a.send(f"C|{OTHER}|a1|1|pause|0|-")
        self.assertEqual(await a.until("E"), "E|raum")
        with self.assertRaises(asyncio.TimeoutError):
            while True:
                self.assertFalse((await b.recv(0.3)).startswith("C|"))

    async def test_reconnect_replaces_old_connection(self):
        await self.joined("a1"); await self.joined("b1")
        await self.joined("a1")
        self.assertEqual(len(R.rooms[ROOM]), 2)

    async def test_message_rate(self):
        a = await self.joined("a1")
        for i in range(200):
            a.send(f"P|{ROOM}|a1|{i}")
        self.assertEqual(await a.until("E"), "E|tempo")

    async def test_normal_traffic_is_not_limited(self):
        a, b = await self.joined("a1"), await self.joined("b1")
        for i in range(40):                 # 20/s, deutlich mehr als die App sendet
            a.send(f"S|{ROOM}|a1|1|{i}|0|p|0||0"); await asyncio.sleep(0.05)
        got = [await b.until("S") for _ in range(40)]
        self.assertTrue(all(got))

    async def test_connections_per_ip(self):
        for _ in range(R.MAX_CONN_IP):
            self.assertIn("101", (await self.client()).status)
        self.assertIn("429", (await self.client()).status)

    async def test_forwarded_for_is_ignored_without_proxy(self):
        await self.client("X-Forwarded-For: 9.9.9.9\r\n")
        self.assertNotIn("9.9.9.9", R.per_ip)

    async def test_unmasked_and_oversized_frames_disconnect(self):
        a = await self.client(); a.send(f"J|{ROOM}|a1", masked=False)
        self.assertIsNone(await a.recv())
        b = await self.client(); b.send(f"J|{ROOM}|b1|" + "x" * 3000)
        self.assertIsNone(await b.recv())

    async def test_log_has_no_ip_or_room(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            a = await self.joined("a1"); a.w.close(); await asyncio.sleep(0.1)
        self.assertNotIn("127.0.0.1", out.getvalue()); self.assertNotIn(ROOM, out.getvalue())
        self.assertEqual(R.rooms, {}); self.assertEqual(R.per_ip["127.0.0.1"][0], 0)

    def test_same_derivation_as_app(self):
        k = hashlib.pbkdf2_hmac("sha256", b"abcdefgh23", b"simulsofa-room-v1", 100_000, 32)
        src = (pathlib.Path(__file__).resolve().parents[2] / "app/src/test/java/io/github/philippbkrr/simulsofa/RoomCodeTest.java").read_text()
        self.assertIn(k[:16].hex(), src)
        self.assertIn(hmac.new(k[16:], b"Big Buck Bunny", "sha256").hexdigest()[:16], src)


if __name__ == "__main__":
    unittest.main()
