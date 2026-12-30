"""A/B-Test der Sync-Verfahren auf zwei echten Android-TV-Geraeten.

Ablauf je Verfahren (v2, v3):
  1. Auf beiden Geraeten dasselbe YouTube-Video oeffnen, Leader bei 0:30, Follower bei 0:10.
  2. Sync ueber den Relay-Server einschalten, 25 s einschwingen lassen.
  3. Zwei Runden am Leader wie mit der Fernbedienung: Pause (6 s) -> Play -> 22 s -> +60 s -> 22 s -> -20 s -> 22 s.
  4. Protokolle beider Geraete holen.

Auswertung (alles aus den Positionen, die die Apps melden):
  - Einschwingzeit je Aktion: Zeit bis der Versatz 2 s lang durchgehend <= 200 ms ist.
  - Versatz im ruhigen Lauf: alle Messungen >= 10 s nach einer Aktion, beide spielen.
  - Pause-Genauigkeit: Versatz, solange beide pausiert sind.
  - Kosten fuer den Zuschauer: Standzeit des Leaders durch Wartepunkte (nur v3).

Aufruf:  python3 -I tools/experiment.py <leader-ip> <follower-ip> <server-ip>:<port> [v2 v3]
"""
import csv, io, json, statistics, subprocess, sys, time

LEADER, FOLLOWER, SERVER = sys.argv[1], sys.argv[2], sys.argv[3]
MODES = sys.argv[4:] or ["v2", "v3"]
VIDEO = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"
PKG = "com.google.android.youtube.tv"
OUT = "ergebnisse"


def adb(ip, *args, capture=False):
    cmd = ["adb", "-s", f"{ip}:5555", *args]
    if capture:
        return subprocess.run(cmd, capture_output=True, check=False).stdout
    subprocess.run(cmd, capture_output=True, check=False)


def probe(ip, command):
    adb(ip, "shell", "am", "broadcast", "-a", "io.github.philippbkrr.simulsofa.CMD", "-n",
        "io.github.philippbkrr.simulsofa/.CommandReceiver", "--es", "cmd", command)


def key(ip, code):
    adb(ip, "shell", "input", "keyevent", code)


def now_ms():
    return int(time.time() * 1000)


def clock_offset(ip):
    """Uhr des Geraets minus Mac-Uhr (ms); Minimum der Laufzeit aus 5 Messungen."""
    best = None
    for _ in range(5):
        t0 = now_ms()
        tv = int(adb(ip, "shell", "date", "+%s%3N", capture=True).decode().strip())
        t1 = now_ms()
        if best is None or t1 - t0 < best[0]:
            best = (t1 - t0, tv - (t0 + t1) // 2)
    return best[1]


def read_csv(ip, name):
    data = adb(ip, "exec-out", "run-as", "io.github.philippbkrr.simulsofa", "cat", f"files/{name}", capture=True)
    try:
        return list(csv.DictReader(io.StringIO(data.decode())))
    except Exception:
        return []


def run(mode):
    print(f"\n=== Verfahren {mode} ===", flush=True)
    host, port = SERVER.split(":")
    for ip in (LEADER, FOLLOWER):
        probe(ip, "role:off")
        probe(ip, f"app:{PKG}")
        probe(ip, f"server:{host}:{port}:abtest-{mode}")
        probe(ip, f"mode:{mode}")
        probe(ip, "fine:" + ("300" if mode == "v2" else "80"))
        probe(ip, "clearlog")
        adb(ip, "shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", VIDEO, PKG)
    time.sleep(15)
    probe(LEADER, "seek:30000")
    probe(FOLLOWER, "seek:10000")
    time.sleep(4)
    actions = []

    def act(name, fn):
        actions.append((name, now_ms()))
        print(f"  {time.strftime('%H:%M:%S')} {name}", flush=True)
        fn()

    act("sync_an", lambda: (probe(LEADER, "role:leader"), probe(FOLLOWER, "role:follower")))
    time.sleep(25)
    for _ in range(int(__import__("os").environ.get("RUNDEN", "2"))):
        act("pause", lambda: key(LEADER, "KEYCODE_MEDIA_PAUSE"))
        time.sleep(6)
        act("play", lambda: key(LEADER, "KEYCODE_MEDIA_PLAY"))
        time.sleep(22)
        act("vor_60s", lambda: probe(LEADER, "rel:60000"))
        time.sleep(22)
        act("zurueck_20s", lambda: probe(LEADER, "rel:-20000"))
        time.sleep(22)
    probe(FOLLOWER, "role:off")
    probe(LEADER, "role:off")
    off = clock_offset(FOLLOWER)
    rows = read_csv(FOLLOWER, "sync_log.csv")
    ev_f = read_csv(FOLLOWER, "events.csv")
    ev_l = read_csv(LEADER, "events.csv")
    for name, data in (("sync", rows), ("events_follower", ev_f), ("events_leader", ev_l)):
        with open(f"{OUT}/abtest_{mode}_{name}.json", "w") as fh:
            json.dump(data, fh)
    with open(f"{OUT}/abtest_{mode}_actions.json", "w") as fh:
        json.dump({"actions": actions, "follower_clock_offset_ms": off}, fh)
    return analyze(mode, rows, actions, off, ev_f, ev_l)


def pct(vals, q):
    vals = sorted(vals)
    return vals[min(len(vals) - 1, int(len(vals) * q))] if vals else None


def analyze(mode, rows, actions, off, ev_f, ev_l):
    # Zeilen auf Mac-Zeit umrechnen
    pts = []
    for r in rows:
        try:
            t = int(r["zeit_ms"]) - off
            pts.append((t, int(r["versatz_ms"]), r["eigen_spielt"] == "1", r["leader_spielt"] == "1", r["aktion"]))
        except (KeyError, ValueError):
            pass
    act_times = [t for _, t in actions]
    res = {"verfahren": mode, "aktionen": {}}
    for i, (name, t_act) in enumerate(actions):
        t_end = actions[i + 1][1] if i + 1 < len(actions) else t_act + 30000
        seg = [p for p in pts if t_act <= p[0] < t_end]
        if name == "pause":
            paused = [abs(d) for t, d, me, ld, _ in seg if not me and not ld and t > t_act + 2000]
            res["aktionen"].setdefault(name, []).append({"versatz_pausiert_ms": statistics.median(paused) if paused else None})
            continue
        settle = None
        run_start = None
        for t, d, me, ld, _ in seg:
            ok = me and ld and abs(d) <= 200
            if ok:
                run_start = run_start or t
                if t - run_start >= 2000:
                    settle = run_start - t_act
                    break
            else:
                run_start = None
        res["aktionen"].setdefault(name, []).append({"einschwingzeit_ms": settle})
    steady = [abs(d) for t, d, me, ld, _ in pts
              if me and ld and all(t - a >= 10000 or t < a for a in act_times) and t > act_times[0]]
    res["ruhiger_lauf"] = {"n": len(steady), "median_ms": pct(steady, 0.5), "p90_ms": pct(steady, 0.9),
                            "max_ms": max(steady) if steady else None}
    res["korrekturen_follower"] = sum(1 for p in pts if p[4])
    waits = [int(e["details"].split("wartezeit=")[1].split(";")[0]) for e in ev_l
             if e.get("ereignis") == "wartepunkt_play" and "wartezeit=" in e.get("details", "")]
    res["wartepunkte"] = {"anzahl": len(waits), "wartezeit_ms": waits}
    lat = {}
    for who, ev in (("leader", ev_l), ("follower", ev_f)):
        a = [int(e["details"].split(";")[0]) for e in ev if e.get("ereignis") == "anlaufzeit"]
        b = [int(e["details"].split(";")[0]) for e in ev if e.get("ereignis") == "anhaltezeit"]
        lat[who] = {"anlaufzeit_ms": a, "anhaltezeit_ms": b}
    res["geraete_messungen"] = lat
    res["verspaetete_starts"] = [e["details"] for e in ev_l + ev_f if e.get("ereignis") == "play_verspaetet"]
    print(json.dumps(res, indent=1, ensure_ascii=False), flush=True)
    return res


if __name__ == "__main__":
    results = [run(m) for m in MODES]
    with open(f"{OUT}/abtest_ergebnis.json", "w") as fh:
        json.dump(results, fh, indent=1, ensure_ascii=False)
