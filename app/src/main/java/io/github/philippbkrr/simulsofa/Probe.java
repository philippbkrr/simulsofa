package io.github.philippbkrr.simulsofa;

import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.security.SecureRandom;

/**
 * Kern der Test-App.
 *
 * 1) Bericht: Was verraet jede aktive Streaming-App (Position, Status, erlaubte Befehle)?
 * 2) Sync: Ein Geraet ist "leader", das andere "follower". Zwei Transportwege:
 *    - LAN:      UDP-Broadcast im Heimnetz (nur fuer Tests im selben Netz)
 *    - Internet: ueber einen Relay-Server (tools/relay_server.py). Beide Geraete verbinden sich von sich
 *                aus mit dem Server und treffen sich in einem Raum. Ein NTP-artiger Uhrabgleich mit dem
 *                Server rechnet die Laufzeit der Nachrichten heraus.
 *
 * Nachrichtenformat (UDP, Textzeilen, '|' getrennt):
 *   Client -> Server:  J|raum|id                      Beitreten / Keepalive
 *                      P|raum|id|t0                   Ping fuer Uhrabgleich
 *                      S|raum|id|spielt|pos|gesendetUm|paket|ereignis    Zustand des Leaders
 *   Server -> Client:  Q|t0|serverZeit                Pong
 *                      S|...                          weitergeleiteter Zustand
 *   LAN:               dieselbe S-Nachricht per Broadcast, gesendetUm = -1
 */
public final class Probe {
    static final String TAG = "SimulSofa";
    static final int LAN_PORT = 47800;
    static final long TICK_MS = 250;

    private static Probe instance;
    public static synchronized Probe get(Context c) {
        if (instance == null) instance = new Probe(c.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final MediaSessionManager msm;
    private final ComponentName listener;
    private final Handler handler;
    private final String deviceId = Long.toHexString(new SecureRandom().nextLong());

    // Einstellungen
    volatile String role = "off";
    volatile long thresholdMs = 1500;      // ab diesem Versatz sofort springen
    volatile long fineMs = 80;             // kleiner Versatz ab hier korrigieren (wie in den v3-Messungen)
    volatile String peerIp = null;         // LAN: optional direkte Adresse
    volatile String lockedPkg = null;      // gesteuerte App (automatisch oder per "app:<paket>")
    volatile boolean autoLock = true;

    // Internet-Modus
    volatile InetSocketAddress server = null;   // UDP-Relay (nur fuer Tests im Heimnetz)
    volatile WsClient ws = null;                // WebSocket-Relay ueber das Internet (wss://)
    volatile int roomMembers = 0;               // vom Server gemeldet: Geraete im Raum
    static final String DEFAULT_SERVER = BuildConfig.DEFAULT_SERVER;
    private final android.content.SharedPreferences prefs;
    volatile String room = null;                // Raum-ID auf dem Server (abgeleitet), nicht der Code
    private volatile String code = "";          // Raumcode zum Weitergeben
    private volatile RoomCode keys = null;
    private final ArrayDeque<long[]> clockSamples = new ArrayDeque<>(); // {rtt, offset}
    volatile long clockOffset = 0;         // serverZeit = elapsedRealtime + clockOffset
    volatile long clockRtt = -1;
    private long lastJoin = 0, lastPing = 0;
    private int pingCount = 0;

    // Sprung-Verzoegerung, geglaettet gelernt
    volatile long seekLeadMs = 0;
    private int seekLeadSamples = 0;

    volatile String syncMode = "v3";       // "v2" = hinterherspringen, "v3" = Wartepunkt-Koordination
    final SyncV3 v3 = new SyncV3(this);

    volatile String status = "";
    private boolean titleWarned = false;
    volatile String lastAction = "";

    private long cooldownUntil = 0;
    private boolean checkAfterSeek = false;
    private long smallDriftSince = 0;
    private long lastFineSeek = -100000;
    private long lastLeaderSend = 0;

    private volatile DatagramSocket socket;
    private WifiManager.MulticastLock multicastLock;
    private volatile Remote remote;

    // Leader: Ereignis-gesteuertes Senden ueber einen Callback auf die gesteuerte App
    private MediaController watched;
    private final MediaController.Callback watchCallback = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) {
            if (role.equals("leader")) {
                if (syncMode.equals("v3")) v3.leaderObserve(watched);
                sendLeaderState(true);
            }
        }
    };

    static final class Remote {
        final boolean playing; final long pos; final long sentAt; final String pkg; final long rxAt; final boolean event; final String title;
        final boolean busy; // Leader steckt in einem Wartepunkt / kurzem Halt
        Remote(boolean playing, long pos, long sentAt, String pkg, long rxAt, boolean event, String title, boolean busy) {
            this.playing = playing; this.pos = pos; this.sentAt = sentAt; this.pkg = pkg; this.rxAt = rxAt; this.event = event; this.title = title; this.busy = busy;
        }
    }

    private Probe(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("simulsofa", Context.MODE_PRIVATE);
        msm = c.getSystemService(MediaSessionManager.class);
        listener = new ComponentName(c, ProbeListener.class);
        HandlerThread t = new HandlerThread("simulsofa");
        t.start();
        handler = new Handler(t.getLooper());
        handler.post(tick);
        handler.post(this::restoreSettings);
    }

    /** Nach einem Neustart der App: zuletzt genutzten Raum und Rolle wieder aufnehmen. */
    private void restoreSettings() {
        String r = prefs.getString("room", null);
        String rl = prefs.getString("role", "off");
        if (RoomCode.normalize(r) != null && !rl.equals("off")) {
            Log.i(TAG, "Stelle letzten Raum wieder her, Rolle " + rl);
            if (goOnline(serverUrl(), r)) role = rl;
        }
    }

    boolean online() { return server != null || ws != null; }

    String serverUrl() { return prefs.getString("serverUrl", DEFAULT_SERVER); }
    String savedRoom() { return prefs.getString("room", ""); }
    String savedRole() { return prefs.getString("role", "off"); }

    /** Mit dem WebSocket-Relay verbinden und dem Raum beitreten. */
    boolean goOnline(String url, String r) {
        String target = RoomCode.normalizeServer(url, BuildConfig.DEBUG);
        String norm = RoomCode.normalize(r);
        RoomCode k;
        try {
            if (target == null) throw new IllegalArgumentException("Serveradresse fehlt oder ist nicht wss://");
            k = RoomCode.derive(norm);
        } catch (Exception e) {
            goOffline();
            lastAction = "Nicht verbunden: " + e.getMessage();
            return false;
        }
        WsClient old = ws;
        if (old != null) old.close();
        server = null;
        synchronized (clockSamples) { clockSamples.clear(); }
        clockRtt = -1; pingCount = 0; lastJoin = 0; lastPing = 0; roomMembers = 0;
        keys = k; code = RoomCode.format(norm); room = k.roomId;
        ws = new WsClient(target, new WsClient.Listener() {
            @Override public void onText(String text, long rxAt) { onIncoming(text, rxAt); }
            @Override public void onState(boolean connected, String info) {
                handler.post(() -> {
                    lastJoin = 0; lastPing = 0; pingCount = 0;
                    if (!connected) roomMembers = 0;
                    lastAction = connected ? "Mit Server verbunden" : "Server-Verbindung getrennt: " + info;
                    logEvent(connected ? "server_verbunden" : "server_getrennt", info);
                });
            }
        });
        prefs.edit().putString("serverUrl", target).putString("room", code).apply();
        SyncService.start(ctx);
        return true;
    }

    void goOffline() {
        WsClient old = ws;
        ws = null;
        if (old != null) old.close();
        server = null; room = null; roomMembers = 0; keys = null; code = "";
        prefs.edit().remove("room").apply();
        SyncService.stop(ctx);
    }

    // ---------- Sitzungen lesen ----------

    boolean hasAccess() {
        try { msm.getActiveSessions(listener); return true; } catch (SecurityException e) { return false; }
    }

    List<MediaController> sessions() {
        try { return msm.getActiveSessions(listener); } catch (SecurityException e) { return Collections.emptyList(); }
    }

    /**
     * Die zu steuernde App. Ist eine App festgelegt (lockedPkg), wird nur sie genommen.
     * Sonst: die spielende App; die erste spielende App wird bei aktivem Sync automatisch festgelegt,
     * damit z. B. ein pausiertes Spotify nicht versehentlich gesteuert wird.
     */
    MediaController primary() {
        List<MediaController> list = sessions();
        // Follower: immer die App nehmen, die der Leader nutzt, falls sie hier eine Sitzung hat
        // (sonst konnte die automatische Festlegung an einer anderen App haengen bleiben -> "anderer Inhalt")
        Remote rm = remote;
        if (role.equals("follower") && rm != null && !rm.pkg.isEmpty()) {
            for (MediaController c : list) if (c.getPackageName().equals(rm.pkg)) {
                if (autoLock) lockedPkg = rm.pkg;
                return c;
            }
        }
        String lock = lockedPkg;
        if (lock != null) {
            for (MediaController c : list) if (c.getPackageName().equals(lock)) return c;
            return null;
        }
        for (MediaController c : list) {
            PlaybackState s = c.getPlaybackState();
            if (s != null && s.getState() == PlaybackState.STATE_PLAYING) {
                if (autoLock && !role.equals("off")) {
                    lockedPkg = c.getPackageName();
                    Log.i(TAG, "Gesteuerte App festgelegt: " + lockedPkg);
                }
                return c;
            }
        }
        return list.isEmpty() ? null : list.get(0);
    }

    /** Aktuelle Position, hochgerechnet seit dem letzten Update der App. -1 = unbekannt. */
    static long estimate(PlaybackState s) {
        if (s == null || s.getPosition() == PlaybackState.PLAYBACK_POSITION_UNKNOWN) return -1;
        long pos = s.getPosition();
        if (s.getState() == PlaybackState.STATE_PLAYING) {
            pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
        }
        return pos;
    }

    static boolean isPlaying(PlaybackState s) { return s != null && s.getState() == PlaybackState.STATE_PLAYING; }

    static String stateName(PlaybackState s) {
        if (s == null) return "KEIN_STATUS";
        switch (s.getState()) {
            case PlaybackState.STATE_PLAYING: return "PLAYING";
            case PlaybackState.STATE_PAUSED: return "PAUSED";
            case PlaybackState.STATE_BUFFERING: return "BUFFERING";
            case PlaybackState.STATE_STOPPED: return "STOPPED";
            case PlaybackState.STATE_NONE: return "NONE";
            case PlaybackState.STATE_ERROR: return "ERROR";
            case PlaybackState.STATE_CONNECTING: return "CONNECTING";
            default: return "STATE_" + s.getState();
        }
    }

    static String actions(PlaybackState s) {
        if (s == null) return "-";
        long a = s.getActions();
        StringBuilder b = new StringBuilder();
        if ((a & PlaybackState.ACTION_PLAY) != 0) b.append("PLAY ");
        if ((a & PlaybackState.ACTION_PAUSE) != 0) b.append("PAUSE ");
        if ((a & PlaybackState.ACTION_PLAY_PAUSE) != 0) b.append("PLAY_PAUSE ");
        if ((a & PlaybackState.ACTION_SEEK_TO) != 0) b.append("SEEK_TO ");
        if ((a & PlaybackState.ACTION_FAST_FORWARD) != 0) b.append("FFWD ");
        if ((a & PlaybackState.ACTION_REWIND) != 0) b.append("REWIND ");
        if ((a & PlaybackState.ACTION_SET_PLAYBACK_SPEED) != 0) b.append("SPEED ");
        return b.length() == 0 ? "(keine)" : b.toString().trim();
    }

    static String fmt(long ms) {
        if (ms < 0) return "unbekannt";
        long s = ms / 1000;
        return String.format(Locale.ROOT, "%d:%02d:%02d.%03d", s / 3600, (s / 60) % 60, s % 60, ms % 1000);
    }

    String describe(MediaController c) {
        PlaybackState s = c.getPlaybackState();
        MediaMetadata m = c.getMetadata();
        String title = m == null ? null : m.getString(MediaMetadata.METADATA_KEY_TITLE);
        long dur = m == null ? -1 : m.getLong(MediaMetadata.METADATA_KEY_DURATION);
        long age = s == null ? -1 : SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime();
        return c.getPackageName()
                + " | Status=" + stateName(s)
                + " | Position=" + fmt(estimate(s))
                + " | Roh=" + (s == null ? "-" : s.getPosition())
                + " | Update-Alter=" + age + "ms"
                + " | Tempo=" + (s == null ? "-" : s.getPlaybackSpeed())
                + " | Befehle=" + actions(s)
                + " | Titel=" + (title == null ? "-" : title)
                + " | Laenge=" + (dur > 0 ? fmt(dur) : "-")
                + " | Metadaten=" + metaDump(m);
    }

    /** Alle Text-Metadaten, um zu sehen, ob eine App eine Inhalts-ID verraet. */
    static String metaDump(MediaMetadata m) {
        if (m == null) return "-";
        StringBuilder b = new StringBuilder();
        for (String k : m.keySet()) {
            CharSequence v = m.getText(k);
            if (v != null) b.append(k.replace("android.media.metadata.", "")).append('=').append(v).append("; ");
            else if (m.getLong(k) != 0) b.append(k.replace("android.media.metadata.", "")).append('=').append(m.getLong(k)).append("; ");
        }
        return b.toString();
    }

    /** Titel der gesteuerten App, fuer den Inhaltsabgleich ('|' entfernt). */
    static String titleOf(MediaController c) {
        MediaMetadata m = c == null ? null : c.getMetadata();
        String t = m == null ? null : m.getString(MediaMetadata.METADATA_KEY_TITLE);
        return t == null ? "" : t.replace('|', '/').trim();
    }

    /** Titel als Pruefsumme fuer Nachrichten; im reinen Heimnetz-Test (ohne Raumcode) leer. */
    String titleTag(MediaController c) {
        RoomCode k = keys;
        return k == null ? "" : k.titleTag(titleOf(c));
    }

    String report() {
        List<MediaController> list = sessions();
        StringBuilder b = new StringBuilder();
        b.append("BERICHT ").append(new java.util.Date()).append('\n');
        if (!hasAccess()) b.append("KEIN ZUGRIFF: Benachrichtigungszugriff fehlt.\n");
        else if (list.isEmpty()) b.append("Keine aktive Mediensitzung. Laeuft gerade ein Film?\n");
        for (MediaController c : list) b.append(describe(c)).append('\n');
        String out = b.toString();
        for (String line : out.split("\n")) Log.i(TAG, line);
        append("reports.txt", out);
        return out;
    }

    // ---------- Befehle ----------

    void command(String cmd) {
        handler.post(() -> {
            // Trenner: Leerzeichen oder ':' (adb shell zerlegt Leerzeichen, daher z. B. "seek:60000")
            String[] p = cmd.split("[\\s:]+");
            // Befehle mit Adresse (enthalten ':' in der URL): nur am ersten Leerzeichen trennen
            String[] sp = cmd.split("\\s+", 3);
            MediaController c = primary();
            try {
                switch (p[0]) {
                    case "report": report(); break;
                    case "pause": if (c != null) c.getTransportControls().pause(); break;
                    case "play": if (c != null) c.getTransportControls().play(); break;
                    case "seek": if (c != null) c.getTransportControls().seekTo(Long.parseLong(p[1])); break;
                    case "rel":
                        if (c != null) {
                            long now = estimate(c.getPlaybackState());
                            if (now >= 0) c.getTransportControls().seekTo(Math.max(0, now + Long.parseLong(p[1])));
                        }
                        break;
                    case "online":
                        // online:<code>  -> Standard-Server;  "online <code> <wss-url>" -> anderer Server
                        // Raumcode nicht ins Protokoll schreiben
                        if (goOnline(sp.length >= 3 ? sp[2] : serverUrl(), p[1])) lastAction = "Raum betreten";
                        return;
                    case "offline": goOffline(); break;
                    case "role":
                        if (!BuildConfig.DEBUG && !p[1].equals("off") && ws == null) break; // ohne Raum kein Sync
                        if (!p[1].equals("off") && !online()) openSocket(); else if (server == null) closeSocket();
                        role = p[1]; remote = null; seekLeadMs = 0; seekLeadSamples = 0;
                        prefs.edit().putString("role", role).apply();
                        if (autoLock) lockedPkg = null;
                        watch(null);
                        break;
                    case "app":
                        if (p[1].equals("auto")) { autoLock = true; lockedPkg = null; }
                        else { autoLock = false; lockedPkg = p[1]; }
                        break;
                    case "mode": syncMode = p[1]; break;
                    case "threshold": thresholdMs = Long.parseLong(p[1]); break;
                    case "fine": fineMs = Long.parseLong(p[1]); break;
                    case "peer": peerIp = p.length > 1 && !p[1].equals("none") ? p[1] : null; break;
                    case "server":
                        // server:<host>:<port>:<raum>  oder  server:off  (UDP-Relay, nur Entwicklerversion)
                        if (!BuildConfig.DEBUG) break;
                        if (p[1].equals("off")) { server = null; room = null; closeSocket(); }
                        else {
                            openSocket();
                            if (ws != null) { ws.close(); ws = null; }
                            String host = p[1]; int port = Integer.parseInt(p[2]); String r = p[3];
                            InetAddress addr = InetAddress.getByName(host);
                            synchronized (clockSamples) { clockSamples.clear(); }
                            clockRtt = -1; pingCount = 0; lastJoin = 0; lastPing = 0;
                            room = r;
                            server = new InetSocketAddress(addr, port);
                        }
                        break;
                    case "clearlog":
                        new File(ctx.getFilesDir(), "sync_log.csv").delete();
                        new File(ctx.getFilesDir(), "events.csv").delete();
                        break;
                    default: Log.w(TAG, "Unbekannter Befehl: " + cmd);
                }
                lastAction = "Befehl: " + cmd;
                Log.i(TAG, "Befehl ausgefuehrt: " + cmd);
            } catch (Exception e) {
                Log.e(TAG, "Befehl fehlgeschlagen: " + cmd, e);
            }
        });
    }

    // ---------- Netzwerk ----------

    /** Unverschluesselter Heimnetz-Weg ohne Pruefung des Absenders: nur Entwicklerversion und nur solange er genutzt wird. */
    private void openSocket() {
        if (!BuildConfig.DEBUG || socket != null) return;
        try {
            WifiManager wm = ctx.getSystemService(WifiManager.class);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("simulsofa");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
            DatagramSocket so = new DatagramSocket(null);
            so.setReuseAddress(true);
            so.setBroadcast(true);
            so.bind(new InetSocketAddress(LAN_PORT));
            socket = so;
            Thread rx = new Thread(() -> receiveLoop(so), "simulsofa-rx");
            rx.setDaemon(true);
            rx.start();
        } catch (Exception e) {
            Log.e(TAG, "UDP-Socket konnte nicht geoeffnet werden", e);
        }
    }

    private void closeSocket() {
        DatagramSocket so = socket;
        socket = null;
        if (so != null) so.close();
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
    }

    /** Serverzeit (ms) oder -1, solange noch kein Uhrabgleich da ist. */
    long serverNow() {
        return clockRtt < 0 ? -1 : SystemClock.elapsedRealtime() + clockOffset;
    }

    private void receiveLoop(DatagramSocket so) {
        byte[] buf = new byte[1024];
        while (!so.isClosed()) {
            try {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                so.receive(pkt);
                long t3 = SystemClock.elapsedRealtime();
                if (ws != null) continue; // im Internet-Modus nur ueber WebSocket
                onIncoming(new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8), t3);
            } catch (Exception e) {
                SystemClock.sleep(50);
            }
        }
    }

    /** Eingehende Nachricht (UDP oder WebSocket). t3 = Empfangszeit. */
    void onIncoming(String text, long t3) {
        try {
            String[] f = text.split("\\|");
            boolean onl = online();
            if ((f[0].equals("C") || f[0].equals("R") || f[0].equals("X") || f[0].equals("F") || f[0].equals("A")) && f.length >= 3) {
                if (f[2].equals(deviceId)) return;
                if (!onl ? !f[1].equals("lan") : !f[1].equals(room)) return;
                handler.post(() -> { try { v3.onMessage(f); } catch (Exception e) { Log.e(TAG, "v3-Nachricht", e); } });
            } else if (f[0].equals("Q") && f.length >= 3) {
                onPong(Long.parseLong(f[1]), Long.parseLong(f[2]), t3);
            } else if (f[0].equals("E") && f.length >= 2) {
                lastAction = f[1].equals("voll") ? "Raum ist voll" : "Server lehnt ab: " + f[1];
            } else if (f[0].equals("M") && f.length >= 3) {
                if (f[1].equals(room)) roomMembers = Integer.parseInt(f[2].trim());
            } else if (f[0].equals("S") && f.length >= 8) {
                // S|raum|id|spielt|pos|gesendetUm|paket|ereignis|...
                if (f[2].equals(deviceId)) return;
                if (!onl && !f[1].equals("lan")) return;
                if (onl && !f[1].equals(room)) return;
                Remote r = new Remote(f[3].equals("1"), Long.parseLong(f[4]), Long.parseLong(f[5]), f[6], t3, f[7].equals("1"),
                        f.length > 8 ? f[8].trim() : "", f.length > 9 && f[9].equals("1"));
                remote = r;
                if (r.event && role.equals("follower")) handler.post(this::step); // sofort reagieren
            }
        } catch (Exception e) {
            Log.w(TAG, "Nachricht nicht lesbar: " + text);
        }
    }

    /** NTP-artig: Offset aus der Messung mit der kleinsten Laufzeit der letzten 8 Pings. */
    private void onPong(long t0, long serverTime, long t3) {
        long rtt = t3 - t0;
        long offset = serverTime - (t0 + rtt / 2);
        synchronized (clockSamples) {
            clockSamples.addLast(new long[]{rtt, offset});
            while (clockSamples.size() > 8) clockSamples.removeFirst();
            long[] best = null;
            for (long[] s : clockSamples) if (best == null || s[0] < best[0]) best = s;
            clockOffset = best[1];
            clockRtt = best[0];
        }
    }

    /** An den Relay-Server: WebSocket, falls aktiv, sonst UDP. */
    private void sendServer(String msg) {
        WsClient w = ws;
        if (w != null) { w.send(msg); return; }
        InetSocketAddress srv = server;
        if (srv != null) sendRaw(msg, srv);
    }

    private void sendRaw(String msg, InetSocketAddress to) {
        DatagramSocket so = socket;
        if (so == null || to == null) return;
        byte[] data = msg.getBytes(StandardCharsets.UTF_8);
        try {
            so.send(new DatagramPacket(data, data.length, to));
        } catch (Exception e) {
            Log.w(TAG, "Senden fehlgeschlagen: " + e.getMessage());
        }
    }

    private void serverHousekeeping(long now) {
        if (!online()) return;
        if (ws != null && !ws.connected) return;
        if (now - lastJoin > 2000) { sendServer("J|" + room + "|" + deviceId); lastJoin = now; }
        long pingEvery = pingCount < 8 ? 300 : 3000; // zu Beginn schnell, dann alle 3 s
        if (now - lastPing > pingEvery) {
            sendServer("P|" + room + "|" + deviceId + "|" + SystemClock.elapsedRealtime());
            lastPing = now; pingCount++;
        }
    }

    /** Leader: aktuellen Zustand senden (periodisch und sofort bei jeder Aenderung). */
    private void sendLeaderState(boolean event) {
        MediaController c = primary();
        if (c == null) return;
        PlaybackState s = c.getPlaybackState();
        long pos = estimate(s);
        if (pos < 0) return;
        if (s != null && s.getState() == PlaybackState.STATE_BUFFERING) return; // beim Puffern nichts senden
        String pkg = c.getPackageName();
        boolean onl = online();
        String msg = "S|" + (!onl ? "lan" : room) + "|" + deviceId + "|" + (isPlaying(s) ? "1" : "0") + "|" + pos
                + "|" + (!onl ? -1 : serverNow()) + "|" + pkg + "|" + (event ? "1" : "0") + "|" + titleTag(c) + "|" + (v3.leaderBusy() ? "1" : "0");
        if (onl) {
            sendServer(msg);
        } else {
            try {
                sendRaw(msg, new InetSocketAddress(InetAddress.getByName("255.255.255.255"), LAN_PORT));
                if (peerIp != null) sendRaw(msg, new InetSocketAddress(InetAddress.getByName(peerIp), LAN_PORT));
            } catch (Exception e) {
                Log.w(TAG, "LAN-Senden fehlgeschlagen: " + e.getMessage());
            }
        }
        lastLeaderSend = SystemClock.elapsedRealtime();
    }

    private void watch(MediaController c) {
        if (watched != null && (c == null || !watched.getSessionToken().equals(c.getSessionToken()))) {
            watched.unregisterCallback(watchCallback);
            watched = null;
        }
        if (c != null && watched == null) {
            c.registerCallback(watchCallback, handler);
            watched = c;
        }
    }

    // ---------- Sync-Schleife ----------

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try { step(); } catch (Exception e) { Log.e(TAG, "Fehler in der Sync-Schleife", e); }
            handler.postDelayed(this, TICK_MS);
        }
    };

    private void learnSeekLead(long residual) {
        long sample = Math.max(0, Math.min(5000, seekLeadMs - residual));
        // Erste Messung uebernehmen, danach gleitender Mittelwert (40 % neu, 60 % alt)
        seekLeadMs = seekLeadSamples == 0 ? sample : Math.round(0.6 * seekLeadMs + 0.4 * sample);
        seekLeadSamples++;
    }

    private void step() {
        long now = SystemClock.elapsedRealtime();
        serverHousekeeping(now);

        MediaController c = primary();
        PlaybackState s = c == null ? null : c.getPlaybackState();
        long pos = estimate(s);
        boolean playing = isPlaying(s);
        String pkg = c == null ? "-" : c.getPackageName();

        StringBuilder st = new StringBuilder();
        st.append("Rolle: ").append(role).append("   Schwelle: ").append(thresholdMs).append(" ms   Vorhalt: ").append(seekLeadMs).append(" ms\n");
        WsClient w = ws;
        st.append("Verbindung: ").append(w != null
                ? (w.connected ? "Online, Raumcode " + code + ", Geraete im Raum: " + roomMembers : "Verbinde mit Server ... " + w.lastError)
                + (clockRtt < 0 ? "  (Uhrabgleich laeuft)" : "  Ping " + clockRtt + " ms")
                : server == null ? (socket == null ? "nicht verbunden" : "Heimnetz (Broadcast)") : "Server " + server.getHostString() + ":" + server.getPort() + " Raum " + room
                + (clockRtt < 0 ? "  (Uhrabgleich laeuft)" : "  Ping " + clockRtt + " ms")).append('\n');
        st.append("Zugriff: ").append(hasAccess() ? "ja" : "NEIN").append("   Geraete-ID: ").append(deviceId).append('\n');
        st.append("Gesteuerte App: ").append(pkg).append(lockedPkg != null ? " (festgelegt)" : "").append("   ").append(stateName(s)).append("   ").append(fmt(pos)).append('\n');

        if (role.equals("leader")) {
            watch(c);
            if (syncMode.equals("v3")) v3.leaderTick(c);
            if (c != null && now - lastLeaderSend >= 500) sendLeaderState(false);
        }

        Remote r = remote;
        if (role.equals("follower")) {
            if (r == null || now - r.rxAt > 3000) {
                st.append("Leader: nicht empfangen\n");
            } else if (online() && (r.sentAt < 0 || serverNow() < 0)) {
                st.append("Leader: warte auf Uhrabgleich\n");
            } else {
                // Position des Leaders jetzt: gemeldete Position + Zeit seit dem Senden (Serveruhr) bzw. seit Empfang (LAN)
                long age = online() ? serverNow() - r.sentAt : now - r.rxAt;
                long leaderPos = r.pos + (r.playing ? Math.max(0, age) : 0);
                st.append("Leader: ").append(r.pkg).append("   ").append(r.playing ? "PLAYING" : "PAUSED").append("   ").append(fmt(leaderPos))
                        .append("   Nachricht ").append(age).append(" ms alt\n");
                String myTitle = titleTag(c);
                // Gleiche App reicht. Titel koennen sich trotz gleichem Film unterscheiden (Sprache, Uebersetzung): nur Hinweis.
                boolean sameContent = r.pkg.equals(pkg);
                if (sameContent && !r.title.isEmpty() && !myTitle.isEmpty() && !r.title.equals(myTitle)) {
                    st.append("Hinweis: anderer Titel als beim Leader - Sync laeuft trotzdem\n");
                    if (!titleWarned) { titleWarned = true; logEvent("titel_abweichend", "-"); }
                }
                if (syncMode.equals("v3") && !sameContent) v3.followerTick(c, s, r, 0, false);
                if (c != null && !sameContent) {
                    // Nie einen anderen Film "synchronisieren": nur melden
                    st.append("ANDERER INHALT – kein Sync.\n  Leader: ").append(r.pkg)
                            .append("\n  Hier:   ").append(pkg).append('\n');
                    if (!lastAction.startsWith("anderer Inhalt")) {
                        lastAction = "anderer Inhalt";
                        logEvent("andere_app", "leader=" + r.pkg + ";hier=" + pkg);
                        logSync(0, pos, leaderPos, playing, r.playing, pkg, "anderer_inhalt", age);
                    }
                } else if (c != null && pos >= 0 && syncMode.equals("v3")) {
                    long drift = pos - leaderPos;
                    st.append("Versatz: ").append(drift).append(" ms\n");
                    String action = v3.followerTick(c, s, r, drift, true);
                    if (!action.isEmpty() && !action.equals("warte")) lastAction = action + " (Versatz " + drift + " ms)";
                    logSync(drift, pos, leaderPos, playing, r.playing, pkg, action.equals("warte") ? "" : action, age);
                } else if (c != null && pos >= 0) {
                    long drift = pos - leaderPos;
                    st.append("Versatz: ").append(drift).append(" ms\n");
                    String action = "";
                    boolean buffering = s != null && s.getState() == PlaybackState.STATE_BUFFERING;
                    if (now >= cooldownUntil && !buffering) {
                        if (checkAfterSeek && playing && r.playing) {
                            learnSeekLead(drift);
                            checkAfterSeek = false;
                        }
                        if (r.playing != playing) {
                            // Bei Abweichung gleich an die richtige Stelle, sonst nur Play/Pause
                            if (Math.abs(drift) > thresholdMs) {
                                long target = leaderPos + (r.playing ? seekLeadMs : 0);
                                c.getTransportControls().seekTo(Math.max(0, target));
                                action = "seek->" + target + " + ";
                            }
                            if (r.playing) c.getTransportControls().play(); else c.getTransportControls().pause();
                            action += r.playing ? "play" : "pause";
                            cooldownUntil = now + 1500;
                            checkAfterSeek = r.playing && action.startsWith("seek");
                        } else if (Math.abs(drift) > thresholdMs) {
                            long target = leaderPos + (r.playing ? seekLeadMs : 0);
                            c.getTransportControls().seekTo(Math.max(0, target));
                            action = "seek->" + target;
                            cooldownUntil = now + 3000;
                            checkAfterSeek = r.playing;
                            smallDriftSince = 0;
                        } else if (Math.abs(drift) > fineMs && playing && r.playing) {
                            // Kleiner, aber stabiler Versatz: einmal mit gelerntem Vorhalt nachspringen
                            if (smallDriftSince == 0) smallDriftSince = now;
                            else if (now - smallDriftSince > 4000 && now - lastFineSeek > 20000) {
                                long target = leaderPos + seekLeadMs;
                                c.getTransportControls().seekTo(Math.max(0, target));
                                action = "feinsprung->" + target;
                                cooldownUntil = now + 3000;
                                checkAfterSeek = true;
                                lastFineSeek = now;
                                smallDriftSince = 0;
                            }
                        } else {
                            smallDriftSince = 0;
                        }
                    }
                    if (!action.isEmpty()) lastAction = action + " (Versatz " + drift + " ms)";
                    logSync(drift, pos, leaderPos, playing, r.playing, pkg, action, age);
                }
            }
        }
        if (role.equals("leader") && !v3.partnerLine.isEmpty()) st.append(v3.partnerLine).append('\n');
        if (syncMode.equals("v3")) st.append(v3.describe()).append('\n');
        st.append("Letzte Aktion: ").append(lastAction);
        status = st.toString();
    }

    // ---------- Logging ----------

    private long lastLog = 0;

    private void logSync(long drift, long pos, long leaderPos, boolean playing, boolean leaderPlaying, String pkg, String action, long msgAge) {
        long now = SystemClock.elapsedRealtime();
        if (action.isEmpty() && now - lastLog < 240) return; // hoechstens 4 Zeilen pro Sekunde, Aktionen immer
        lastLog = now;
        File f = new File(ctx.getFilesDir(), "sync_log.csv");
        boolean header = !f.exists();
        try (PrintWriter w = new PrintWriter(new FileWriter(f, true))) {
            if (header) w.println("zeit_ms,paket,eigen_ms,leader_ms,versatz_ms,eigen_spielt,leader_spielt,schwelle_ms,vorhalt_ms,aktion,modus,ping_ms,nachricht_alter_ms,verfahren");
            w.println(System.currentTimeMillis() + "," + pkg + "," + pos + "," + leaderPos + "," + drift + ","
                    + (playing ? 1 : 0) + "," + (leaderPlaying ? 1 : 0) + "," + thresholdMs + "," + seekLeadMs + "," + action
                    + "," + (!online() ? "lan" : ws != null ? "wss" : "server") + "," + clockRtt + "," + msgAge + "," + syncMode);
        } catch (Exception e) {
            Log.w(TAG, "Log schreiben fehlgeschlagen", e);
        }
    }

    // ---------- Hilfen fuer SyncV3 ----------

    void post(Runnable r, long delayMs) { handler.postDelayed(r, delayMs); }

    /** Echte Media-Taste ans System senden (wie die Fernbedienung); geht an die aktive Medien-App. */
    void sendMediaKey(int keyCode) {
        android.media.AudioManager am = ctx.getSystemService(android.media.AudioManager.class);
        if (am == null) return;
        long t = SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, keyCode, 0));
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, keyCode, 0));
    }
    void removePosted(Runnable r) { handler.removeCallbacks(r); }

    /** Nachricht an alle anderen im Raum (Server) bzw. im Heimnetz (Broadcast). */
    void sendMsg(String kind, String rest) {
        boolean onl = online();
        String msg = kind + "|" + (!onl ? "lan" : room) + "|" + deviceId + "|" + rest;
        if (onl) { sendServer(msg); return; }
        try {
            sendRaw(msg, new InetSocketAddress(InetAddress.getByName("255.255.255.255"), LAN_PORT));
            if (peerIp != null) sendRaw(msg, new InetSocketAddress(InetAddress.getByName(peerIp), LAN_PORT));
        } catch (Exception e) {
            Log.w(TAG, "Senden fehlgeschlagen: " + e.getMessage());
        }
    }

    /** Ereignis-Protokoll (events.csv): Wandzeit, Serverzeit, Rolle, Ereignis, Details. */
    void logEvent(String type, String detail) {
        Log.i(TAG, "Ereignis " + type + " " + detail);
        // Follower: Ereignis zusaetzlich an den Leader, damit dort beide Protokolle liegen
        if (role.equals("follower") && online()) sendMsg("X", "log|" + type + "|" + detail.replace('|', '/'));
        File f = new File(ctx.getFilesDir(), "events.csv");
        boolean header = !f.exists();
        try (PrintWriter w = new PrintWriter(new FileWriter(f, true))) {
            if (header) w.println("zeit_ms,server_ms,rolle,ereignis,details");
            w.println(System.currentTimeMillis() + "," + serverNow() + "," + role + "," + type + "," + detail.replace(',', ';'));
        } catch (Exception e) {
            Log.w(TAG, "Ereignis schreiben fehlgeschlagen", e);
        }
    }

    private void append(String name, String text) {
        try (PrintWriter w = new PrintWriter(new FileWriter(new File(ctx.getFilesDir(), name), true))) {
            w.print(text);
        } catch (Exception e) {
            Log.w(TAG, "Datei schreiben fehlgeschlagen", e);
        }
    }
}
