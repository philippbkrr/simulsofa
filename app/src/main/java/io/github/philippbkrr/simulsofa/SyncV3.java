package io.github.philippbkrr.simulsofa;

import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sync-Verfahren v3: Wartepunkt-Koordination (nach dem Muster von Jellyfin SyncPlay,
 * Apple AVPlaybackCoordinator und Microsoft Live Share).
 *
 *  - Pause:            Leader meldet "pause bei Position P". Follower pausiert und stellt sich exakt auf P.
 *  - Play und Sprung:  Leader haelt sich selbst an, sendet "prep P". Alle pausieren, springen auf P, laden.
 *                      Jeder meldet "bereit", sobald er fertig geladen hat (unterschiedliche Ladezeiten und
 *                      Internetgeschwindigkeiten fallen dadurch heraus). Dann legt der Leader einen Startzeitpunkt T
 *                      in Serverzeit fest; alle druecken zu T "Play", jeweils um die eigene, gemessene
 *                      Anlaufzeit des Geraets frueher.
 *  - Kleiner Restversatz: der Vorauslaufende haelt kurz an (kein Springen, also kein Nachladen).
 *  - Grosser Versatz oder Follower haengt beim Laden: Follower bittet den Leader um einen neuen Wartepunkt.
 *
 * Nachrichten (zusaetzlich zu S):
 *   C|raum|id|seq|pause|P|-        C|raum|id|seq|prep|P|-        C|raum|id|seq|play|P|T
 *   R|raum|id|seq                    (Follower bereit)
 *   X|raum|id|resync|-  /  X|raum|id|hold|ms   (Follower-Wunsch an den Leader)
 *   F|raum|id|spielt|pos|zustand     (Follower-Lebenszeichen, damit der Leader weiss, auf wen er wartet)
 *   A|raum|id|seq|was                (Follower bestaetigt ein C; der Leader wiederholt C alle 400 ms, bis alle bestaetigt haben)
 *   X|raum|id|upause|P / uplay|P / useek|P   (Bedienung am Follower: der Leader uebernimmt sie, dann laeuft alles wie gewohnt)
 */
final class SyncV3 {
    private final Probe p;

    SyncV3(Probe p) { this.p = p; }

    // ---------- gemessene Geraete-Eigenschaften ----------
    /** Zeit von play() bis die Wiedergabe tatsaechlich laeuft (ms), gleitender Mittelwert. */
    long playLatency = 0;
    /** Wie viele ms nach pause() noch gespielt wird. */
    long pauseLatency = 0;
    private int playLatN = 0, pauseLatN = 0;
    private long pendingPlayCall = -1, pendingPlayFrom = -1;
    private long pendingPauseCall = -1, pendingPausePos = -1;

    // ---------- Rueckgekoppeltes Lernen (Follower) ----------
    /** Wie viel frueher der Follower beim gemeinsamen Start Play drueckt (ms). Gelernt aus dem Ergebnis. */
    long startBias = 0;
    /** Tatsaechliche minus angeforderte Haltedauer: eigener Halt bzw. Halt des Leaders. */
    long kSelf = 0, kLeader = 0;
    private int startN = 0, kSelfN = 0, kLeaderN = 0;
    private long measureStartAt = -1;          // nach gemeinsamem Start: Ergebnis messen ab
    private String holdKind = null;            // "self" oder "leader"
    private long holdSent = 0, holdD1 = 0, holdMeasureAt = -1;
    private long lastPauseRetry = 0;
    private int pauseRetries = 0;
    private long stallPos = -2, stallSince = 0;

    // ---------- Leader ----------
    private int seq = 0;
    private String phase = "";                 // "", "PREP", "SCHEDULED", "HOLD"
    private int cycleSeq = -1;
    private long cyclePos = -1;
    private boolean cyclePosSent = false;
    private long cycleStarted = 0;
    private final Set<String> ready = new HashSet<>();
    private long maxFollowerBias = 0;
    private final Map<String, Long> followersSeen = new HashMap<>();
    private long suppressUntil = 0;            // eigene Aenderungen nicht als Nutzeraktion werten
    private boolean lastPlaying = false;
    private long lastPos = -1, lastPosAt = 0;
    private Runnable scheduled;
    volatile String partnerLine = "";
    private final java.util.Set<String> followerOther = new java.util.HashSet<>();
    private String lastPartnerInfo = "";
    // Wiederholung von C bis zur Bestaetigung
    private String pendingRest = null, pendingWhat = null;
    private int pendingSeq = -1, pendingResends = 0;
    private long pendingFirst = 0, pendingLast = 0;
    private final Set<String> acked = new HashSet<>();
    private long forceCycleAt = -1;

    boolean leaderBusy() { return !phase.isEmpty(); }

    // ---------- Follower ----------
    private int prepSeq = -1;
    private long prepPos = -1;
    private boolean prepReadySent = false;
    private long followerQuietUntil = 0;       // waehrend/nach Koordination keine Driftkorrektur
    private final List<Long> driftWin = new ArrayList<>();
    private long lastHold = -100000, lastResyncAsk = -100000;
    private long bufferingSince = 0;
    private long lastHeartbeat = 0;
    private long lastReadySent = 0;
    private long prepAt = 0, lastPrepFix = 0;
    private int prepFixes = 0;
    private int maxSeqSeen = -1;
    private String leaderId = null;
    private final Set<String> handled = new HashSet<>();
    // Bedienung am Follower erkennen
    private long ownCmdAt = -100000;           // letzter eigener Befehl an die App (durch den Sync)
    private boolean prevPlaying = false;
    private long prevPos = -1, prevAt = 0;
    private long userReqUntil = 0;
    private boolean ownPlayLast = false;       // last own command was play (not pause)
    private long userPauseAt = -1;             // the viewer paused here and the leader has not followed yet

    // ======================================================================
    // Messung der Anlauf- und Anhaltezeit (bei jeder Rolle)
    // ======================================================================

    void callPlay(MediaController c) {
        PlaybackState s = c.getPlaybackState();
        pendingPlayFrom = Probe.estimate(s);
        pendingPlayCall = SystemClock.elapsedRealtime();
        ownCmdAt = pendingPlayCall;
        ownPlayLast = true;
        prevPlaying = false;                   // count a pause only after the app has reported PLAYING again
        c.getTransportControls().play();
    }

    void callPause(MediaController c) {
        PlaybackState s = c.getPlaybackState();
        pendingPausePos = Probe.estimate(s);
        pendingPauseCall = Probe.isPlaying(s) ? SystemClock.elapsedRealtime() : -1;
        ownCmdAt = SystemClock.elapsedRealtime();
        ownPlayLast = false;
        userPauseAt = -1;
        c.getTransportControls().pause();
    }

    /** Aus den Zustandsmeldungen der App ablesen, wann play()/pause() wirklich gewirkt haben. */
    void learnLatency(PlaybackState s) {
        if (s == null) return;
        if (pendingPlayCall > 0 && s.getState() == PlaybackState.STATE_PLAYING && pendingPlayFrom >= 0) {
            // Die App meldet Position x zum Zeitpunkt u. Laeuft sie mit 1x, begann die Wiedergabe bei u - (x - start).
            long effectiveStart = s.getLastPositionUpdateTime() - (s.getPosition() - pendingPlayFrom);
            long lat = effectiveStart - pendingPlayCall;
            if (lat >= 0 && lat < 3000) {
                playLatency = playLatN == 0 ? lat : Math.round(0.7 * playLatency + 0.3 * lat);
                playLatN++;
                p.logEvent("anlaufzeit", lat + ";mittel=" + playLatency);
            } else {
                p.logEvent("anlaufzeit_verworfen", String.valueOf(lat));
            }
            pendingPlayCall = -1;
        }
        if (pendingPauseCall > 0 && s.getState() == PlaybackState.STATE_PAUSED && pendingPausePos >= 0) {
            long lat = s.getPosition() - pendingPausePos;
            if (lat >= 0 && lat < 3000) {
                pauseLatency = pauseLatN == 0 ? lat : Math.round(0.7 * pauseLatency + 0.3 * lat);
                pauseLatN++;
                p.logEvent("anhaltezeit", lat + ";mittel=" + pauseLatency);
            }
            pendingPauseCall = -1;
        }
    }

    /** Play zu Serverzeit T, um die eigene Anlaufzeit frueher. */
    private void schedulePlayAt(long serverT, int s) {
        cancelScheduled();
        // Der Leader ist die Referenz und startet genau zu T. Der Follower startet um startBias frueher;
        // startBias wird aus dem tatsaechlich erreichten Versatz gelernt (nicht aus den fruehen Meldungen der App).
        long localT = serverT - p.clockOffset - (p.role.equals("follower") ? startBias : 0);
        long delay = localT - SystemClock.elapsedRealtime();
        scheduled = () -> {
            scheduled = null;
            MediaController c = p.primary();
            if (c == null) return;
            callPlay(c);
            p.logEvent("play_ausgefuehrt", "seq=" + s + ";T=" + serverT + ";jetzt=" + p.serverNow() + ";startBias=" + startBias);
            if (p.role.equals("follower")) { measureStartAt = SystemClock.elapsedRealtime() + 2500; driftWin.clear(); }
            if (p.role.equals("leader") && phase.equals("SCHEDULED") && cycleSeq == s) {
                phase = "";
                suppressUntil = SystemClock.elapsedRealtime() + 1500;
                lastPos = -1;
            }
        };
        if (delay <= 0) {
            p.logEvent("play_verspaetet", "um " + (-delay) + " ms");
            p.post(scheduled, 0);
        } else {
            p.post(scheduled, delay);
        }
    }

    private void cancelScheduled() {
        if (scheduled != null) { p.removePosted(scheduled); scheduled = null; }
    }

    // ======================================================================
    // Leader
    // ======================================================================

    /** Bei jeder Zustandsaenderung der gesteuerten App (Callback) und in jedem Takt. */
    void leaderObserve(MediaController c) {
        if (c == null) return;
        PlaybackState s = c.getPlaybackState();
        learnLatency(s);
        long now = SystemClock.elapsedRealtime();
        long pos = Probe.estimate(s);
        if (s == null || pos < 0) return;
        boolean playing = Probe.isPlaying(s);
        boolean buffering = s.getState() == PlaybackState.STATE_BUFFERING;

        if (now < suppressUntil || !phase.isEmpty()) {
            lastPos = pos; lastPosAt = now; lastPlaying = playing;
            return;
        }
        if (buffering) { lastPos = pos; lastPosAt = now; return; } // Zustand merken, Entscheidung nach dem Laden
        if (lastPos >= 0) {
            long expected = lastPos + (lastPlaying ? now - lastPosAt : 0);
            long jump = pos - expected;
            if (lastPlaying && !playing) {
                sendC(++seq, "pause", pos, "-");
                p.logEvent("leader_pause", "pos=" + pos);
            } else if (!lastPlaying && playing) {
                startCycle(c, "play");
            } else if (playing && Math.abs(jump) > 1500) {
                startCycle(c, "sprung " + jump);
            } else if (!playing && Math.abs(jump) > 700) {
                sendC(++seq, "pause", pos, "-");
                p.logEvent("leader_sprung_pausiert", "pos=" + pos);
            }
        }
        lastPos = pos; lastPosAt = now; lastPlaying = playing;
    }

    private void startCycle(MediaController c, String reason) {
        cancelScheduled();
        long now = SystemClock.elapsedRealtime();
        if (activeFollowers(now).isEmpty()) { p.logEvent("leader_" + reason, "kein Follower, kein Wartepunkt"); return; }
        callPause(c);
        cycleSeq = ++seq;
        phase = "PREP";
        cyclePos = -1;
        cyclePosSent = false;
        cycleStarted = now;
        pauseRetries = 0;
        lastPauseRetry = now;
        ready.clear();
        maxFollowerBias = 0;
        p.logEvent("wartepunkt_start", "seq=" + cycleSeq + ";grund=" + reason);
    }

    private Set<String> activeFollowers(long now) {
        Set<String> out = new HashSet<>();
        // Follower mit anderer App/anderem Film nicht abwarten: sie koennen nie "bereit" melden
        for (Map.Entry<String, Long> e : followersSeen.entrySet())
            if (now - e.getValue() < 5000 && !followerOther.contains(e.getKey())) out.add(e.getKey());
        return out;
    }

    /** C senden und merken; wird wiederholt, bis alle aktiven Follower bestaetigt haben (hoechstens 8 s). */
    private void sendC(int s, String what, long pos, String extra) {
        pendingRest = s + "|" + what + "|" + pos + "|" + extra;
        pendingSeq = s; pendingWhat = what; pendingResends = 0;
        pendingFirst = pendingLast = SystemClock.elapsedRealtime();
        acked.clear();
        send("C", pendingRest);
    }

    private void resendPending(long now) {
        if (pendingRest == null) return;
        // Bestaetigen sollen alle verbundenen Follower, auch die mit anderer App (sie fuehren Befehle trotzdem aus)
        Set<String> act = new HashSet<>();
        for (Map.Entry<String, Long> e : followersSeen.entrySet()) if (now - e.getValue() < 5000) act.add(e.getKey());
        if (!act.isEmpty() && acked.containsAll(act)) {
            if (pendingResends > 0) p.logEvent("bestaetigt_nach_wiederholung", pendingWhat + ";seq=" + pendingSeq + ";wiederholungen=" + pendingResends);
            pendingRest = null; return;
        }
        if (now - pendingFirst > 8000) {
            p.logEvent("unbestaetigt", pendingWhat + ";seq=" + pendingSeq + ";wiederholungen=" + pendingResends);
            pendingRest = null; return;
        }
        if (now - pendingLast >= 400) {
            send("C", pendingRest);
            pendingLast = now; pendingResends++;
        }
    }

    void leaderTick(MediaController c) {
        leaderObserve(c);
        long now = SystemClock.elapsedRealtime();
        resendPending(now);
        if (c == null) return;
        if (forceCycleAt > 0 && now >= forceCycleAt) {
            forceCycleAt = -1;
            if (phase.isEmpty() && Probe.isPlaying(c.getPlaybackState())) startCycle(c, "follower_sprung");
        }
        if (phase.equals("PREP")) {
            PlaybackState s = c.getPlaybackState();
            if (!cyclePosSent) {
                // Position erst nehmen, wenn der Leader selbst wirklich steht (nicht puffert).
                // YouTube ignoriert pause() waehrend des Ladens -> alle 0,7 s wiederholen, nach 8 s abbrechen.
                if (s != null && s.getState() != PlaybackState.STATE_PAUSED && now - lastPauseRetry > 700) {
                    pauseRetries++;
                    if (pauseRetries % 2 == 1) p.sendMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE);
                    else c.getTransportControls().pause();
                    lastPauseRetry = now;
                    p.logEvent("prep_pause_wiederholt", "versuch=" + pauseRetries + ";zustand=" + Probe.stateName(s) + ";pos=" + Probe.estimate(s)
                            + ";app=" + c.getPackageName());
                }
                if (now - cycleStarted > 8000) {
                    p.logEvent("wartepunkt_abbruch", "seq=" + cycleSeq + ";leader stand nie still");
                    phase = "";
                    suppressUntil = now + 1500;
                    lastPos = -1;
                    if (s != null && s.getState() == PlaybackState.STATE_PAUSED) c.getTransportControls().play();
                    return;
                }
                // YouTube meldet manchmal "PLAYING", obwohl die Position steht -> als "steht" werten
                // Massgeblich ist die hochgerechnete Position: bewegt sie sich 1,5 s lang um weniger als 300 ms, steht das Video.
                long rawPos = Probe.estimate(s);
                if (Math.abs(rawPos - stallPos) > 300) { stallPos = rawPos; stallSince = now; }
                boolean frozen = s != null && s.getState() == PlaybackState.STATE_PLAYING
                        && (s.getPlaybackSpeed() == 0f || now - stallSince > 1500);
                if (frozen) p.logEvent("leader_steht_trotz_playing", "pos=" + rawPos);
                if (s != null && (s.getState() == PlaybackState.STATE_PAUSED || frozen)) {
                    cyclePos = frozen ? rawPos : Probe.estimate(s);
                    sendC(cycleSeq, "prep", cyclePos, "-");
                    cyclePosSent = true;
                    p.logEvent("wartepunkt_prep", "seq=" + cycleSeq + ";pos=" + cyclePos);
                }
                return;
            }
            boolean allReady = ready.containsAll(activeFollowers(now));
            // Live-Test 20.12.: 10 s Wartezeit fuehlte sich an wie "pausiert von selbst". Bereit kommt normal nach 0,2-2,2 s.
            boolean timeout = now - cycleStarted > 5000;
            if (allReady || timeout) {
                long rtt = Math.max(0, p.clockRtt);
                // Genug Vorlauf, damit auch der Follower mit dem groessten Startvorhalt rechtzeitig drueckt
                long T = p.serverNow() + Math.max(400, 3 * rtt) + 100 + maxFollowerBias;
                sendC(cycleSeq, "play", cyclePos, String.valueOf(T));
                phase = "SCHEDULED";
                p.logEvent("wartepunkt_play", "seq=" + cycleSeq + ";T=" + T + ";wartezeit=" + (now - cycleStarted) + (timeout ? ";TIMEOUT" : ""));
                schedulePlayAt(T, cycleSeq);
            }
        } else if (phase.equals("SCHEDULED") && now - cycleStarted > 20000) {
            phase = ""; // Sicherheitsnetz
        }
    }

    // ======================================================================
    // Follower
    // ======================================================================

    /**
     * @param drift eigene Position minus Leader-Position (ms), nur gueltig wenn beide spielen
     * @param leaderBusy Leader steckt in einem Wartepunkt
     */
    String followerTick(MediaController c, PlaybackState s, Probe.Remote r, long drift, boolean sameContent) {
        long now = SystemClock.elapsedRealtime();
        learnLatency(s);
        if (now - lastHeartbeat > 1000) {
            // Lebenszeichen mit App und Titel: der Leader zeigt sie an und protokolliert sie (Diagnose aus der Ferne)
            send("F", (Probe.isPlaying(s) ? "1" : "0") + "|" + Probe.estimate(s) + "|" + Probe.stateName(s)
                    + "|" + (c == null ? "-" : c.getPackageName()) + "|" + p.titleTag(c) + "|" + (sameContent ? "1" : "0"));
            lastHeartbeat = now;
        }
        if (c == null || !sameContent) { prevPos = -1; return ""; }
        boolean playing = Probe.isPlaying(s);
        boolean buffering = s != null && s.getState() == PlaybackState.STATE_BUFFERING;

        // Bedienung am Follower (Fernbedienung) erkennen und an den Leader weitergeben
        String user = detectUserAction(s, r, now, playing, buffering);
        if (user != null) return user;
        if (now < userReqUntil) { driftWin.clear(); return ""; }

        // Bereit-Meldung wiederholen, bis das Play kommt (falls eine Meldung verloren ging)
        if (prepSeq >= 0 && prepReadySent && now - lastReadySent > 600) {
            send("R", prepSeq + "|" + startBias);
            lastReadySent = now;
        }

        // Wartepunkt: melden, sobald fertig geladen und an der richtigen Stelle
        if (prepSeq >= 0 && !prepReadySent) {
            long pos = Probe.estimate(s);
            if (s != null && s.getState() == PlaybackState.STATE_PAUSED && pos >= 0 && Math.abs(pos - prepPos) < 400) {
                send("R", prepSeq + "|" + startBias);
                prepReadySent = true;
                lastReadySent = now;
                p.logEvent("bereit", "seq=" + prepSeq + ";pos=" + pos + ";soll=" + prepPos);
            } else if (s != null && now - prepAt > 1200 && now - lastPrepFix > 900) {
                // YouTube ignoriert pause()/seekTo() waehrend des Ladens: nachfassen (wie beim Leader)
                lastPrepFix = now; prepFixes++;
                if (s.getState() != PlaybackState.STATE_PAUSED && s.getState() != PlaybackState.STATE_BUFFERING) {
                    ownCmdAt = now;
                    if (prepFixes % 2 == 1) p.sendMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE);
                    else c.getTransportControls().pause();
                    p.logEvent("prep_pause_wiederholt", "zustand=" + Probe.stateName(s) + ";pos=" + pos);
                } else if (s.getState() == PlaybackState.STATE_PAUSED && pos >= 0 && Math.abs(pos - prepPos) >= 400 && prepFixes % 2 == 0) {
                    ownCmdAt = now;
                    c.getTransportControls().seekTo(prepPos);
                    p.logEvent("prep_sprung_wiederholt", "pos=" + pos + ";soll=" + prepPos);
                }
            }
            return "warte";
        }
        if (now < followerQuietUntil || r.busy || scheduled != null) { driftWin.clear(); return ""; }

        // Haengt der Follower beim Laden, waehrend der Leader spielt -> neuer Wartepunkt
        if (buffering && r.playing) {
            if (bufferingSince == 0) bufferingSince = now;
            if (now - bufferingSince > 800 && now - lastResyncAsk > 5000) {
                send("X", "resync|-");
                lastResyncAsk = now;
                p.logEvent("bitte_resync", "puffert");
                return "resync (puffert)";
            }
            return "";
        }
        bufferingSince = 0;

        // Zustand passt nicht (z. B. eine Nachricht ging verloren) -> angleichen
        if (r.playing != playing) {
            if (now - lastResyncAsk > 5000) {
                if (r.playing) { send("X", "resync|-"); p.logEvent("bitte_resync", "zustand"); }
                else { callPause(c); c.getTransportControls().seekTo(r.pos); }   // also catch up on a pause missed while offline
                lastResyncAsk = now;
                return r.playing ? "resync (zustand)" : "pause (zustand)";
            }
            return "";
        }
        if (!playing) { driftWin.clear(); return ""; }

        // Grosser Versatz -> Wartepunkt
        if (Math.abs(drift) > p.thresholdMs) {
            if (now - lastResyncAsk > 5000) {
                send("X", "resync|-");
                lastResyncAsk = now;
                p.logEvent("bitte_resync", "versatz=" + drift);
                driftWin.clear();
                return "resync (versatz " + drift + ")";
            }
            return "";
        }

        driftWin.add(drift);
        if (driftWin.size() > 12) driftWin.remove(0);

        // 1) Ergebnis des letzten gemeinsamen Starts auswerten -> startBias nachlernen
        if (measureStartAt > 0 && now >= measureStartAt) {
            Long d = stableDrift(8);
            if (d != null) {
                long before = startBias;
                // Follower liegt d ms vorn (d>0) -> naechstes Mal spaeter starten, d<0 -> frueher
                startBias = Math.max(-2000, Math.min(3000, startBias - (startN == 0 ? d : Math.round(0.4 * d))));
                startN++;
                measureStartAt = -1;
                p.logEvent("startkorrektur", "versatz=" + d + ";startBias " + before + "->" + startBias);
                if (Math.abs(d) >= p.fineMs) return startHold(c, d, now);
            }
            return "";
        }
        // 2) Ergebnis des letzten Halts auswerten -> kSelf / kLeader nachlernen
        if (holdKind != null && now >= holdMeasureAt) {
            Long d2 = stableDrift(8);
            if (d2 != null) {
                long effective = holdKind.equals("self") ? holdD1 - d2 : d2 - holdD1;
                long err = effective - holdSent;
                if (holdKind.equals("self")) { kSelf = kSelfN == 0 ? err : Math.round(0.4 * kSelf + 0.6 * err); kSelfN++; }
                else { kLeader = kLeaderN == 0 ? err : Math.round(0.4 * kLeader + 0.6 * err); kLeaderN++; }
                p.logEvent("haltkorrektur", holdKind + ";vorher=" + holdD1 + ";nachher=" + d2 + ";gesendet=" + holdSent
                        + ";wirkung=" + effective + ";kSelf=" + kSelf + ";kLeader=" + kLeader);
                holdKind = null;
                if (Math.abs(d2) >= p.fineMs) return startHold(c, d2, now);
            }
            return "";
        }
        // 3) Kleiner, stabiler Versatz -> der Vorauslaufende haelt kurz an (kein Springen, kein Nachladen)
        Long med = stableDrift(12);
        if (med != null && Math.abs(med) >= p.fineMs && now - lastHold > 6000) return startHold(c, med, now);
        return "";
    }

    /** Pause, Play oder Sprung am Follower, die nicht vom Sync kamen -> an den Leader melden. */
    private String detectUserAction(PlaybackState s, Probe.Remote r, long now, boolean playing, boolean buffering) {
        long pos = Probe.estimate(s);
        // Beim Laden die Erwartung einfrieren: ein Haenger ist keine Bedienung, ein Sprung (laedt danach) schon
        if (buffering) { prevAt = now; return null; }
        String out = null;
        boolean free = prepSeq < 0 && scheduled == null && !r.busy && now >= followerQuietUntil
                && now - ownCmdAt > 2500 && now >= userReqUntil && pos >= 0 && prevPos >= 0;
        if (free && !buffering) {
            long expected = prevPos + (prevPlaying ? now - prevAt : 0);
            long jump = pos - expected;
            if (Math.abs(jump) > 3000) {
                send("X", "useek|" + pos);
                out = "Sprung hier -> Leader springt mit";
                p.logEvent("follower_bedienung", "sprung;pos=" + pos + ";um=" + jump);
            } else if (!prevPlaying && playing && !r.playing) {
                send("X", "uplay|" + pos);
                out = "Play hier -> gemeinsamer Start";
                p.logEvent("follower_bedienung", "play;pos=" + pos);
            }
            if (out != null) { userReqUntil = now + 4000; driftWin.clear(); }
        }
        // Pause by the viewer: the app was playing, now it is paused, and the sync did not ask for it. This also counts
        // right after a joint start or a correction. It is repeated until the leader has paused.
        if (playing || !r.playing && !r.busy) userPauseAt = -1;
        else if (prevPlaying && (ownPlayLast || free) && prepSeq < 0 && scheduled == null) userPauseAt = now;
        if (out == null && userPauseAt >= 0) {
            boolean settled = free || now - userPauseAt >= 400;   // apps may flicker briefly after a start
            if (settled && !r.busy && now >= userReqUntil) {
                send("X", "upause|" + pos);
                userReqUntil = now + 1500;
                p.logEvent("follower_bedienung", "pause;pos=" + pos);
            }
            driftWin.clear();
            out = "Pause hier -> Leader pausiert";
        }
        prevPlaying = playing;
        prevPos = pos; prevAt = now;
        return out;
    }

    /** Der Vorauslaufende haelt kurz an. med = eigener Versatz (ms, >0: Follower vorn). */
    private String startHold(MediaController c, long med, long now) {
        {
            lastHold = now;
            long ms = Math.abs(med);
            driftWin.clear();
            if (med > 0) {
                holdKind = "self"; holdD1 = med; holdSent = ms;
                hold(c, ms);
                holdMeasureAt = SystemClock.elapsedRealtime() + Math.max(0, ms - kSelf) + 2500;
                p.logEvent("halt_selbst", "ms=" + ms + ";kSelf=" + kSelf);
                return "halt " + ms + " ms";
            } else {
                long send = Math.max(0, ms - kLeader);
                holdKind = "leader"; holdD1 = med; holdSent = send;
                send("X", "hold|" + send);
                followerQuietUntil = now + send + 3000;
                holdMeasureAt = now + send + 2500;
                p.logEvent("bitte_halt", "ms=" + send + ";versatz=" + med + ";kLeader=" + kLeader);
                return "leader haelt " + send + " ms";
            }
        }
    }

    /** Median der letzten n Messungen, falls sie innerhalb von 40 ms liegen (stabil), sonst null. */
    private Long stableDrift(int n) {
        if (driftWin.size() < n) return null;
        List<Long> last = new ArrayList<>(driftWin.subList(driftWin.size() - n, driftWin.size()));
        Collections.sort(last);
        if (last.get(n - 1) - last.get(0) > 40) return null;
        return last.get(n / 2);
    }

    /** Kurz anhalten: effektive Standzeit = (Play-Aufruf + Anlaufzeit) - (Pause-Aufruf + Anhaltezeit). */
    private void hold(MediaController c, long ms) {
        callPause(c);
        // Fuer den eigenen Halt zieht der Follower seinen gelernten Fehler kSelf ab; der Leader haelt genau ms
        // (der Follower hat kLeader bereits beim Anfordern abgezogen).
        long playAfter = Math.max(0, p.role.equals("follower") ? ms - kSelf : ms);
        followerQuietUntil = SystemClock.elapsedRealtime() + playAfter + 1000;
        if (p.role.equals("leader")) { phase = "HOLD"; suppressUntil = SystemClock.elapsedRealtime() + playAfter + 2000; }
        p.post(() -> {
            MediaController cc = p.primary();
            if (cc != null) callPlay(cc);
            if (phase.equals("HOLD")) { phase = ""; lastPos = -1; }
        }, playAfter);
    }

    // ======================================================================
    // Nachrichten
    // ======================================================================

    private void send(String kind, String rest) { p.sendMsg(kind, rest); }

    void onMessage(String[] f) {
        long now = SystemClock.elapsedRealtime();
        String kind = f[0], from = f[2];
        MediaController c = p.primary();
        if (p.role.equals("leader")) {
            if (kind.equals("F")) {
                followersSeen.put(from, now);
                if (f.length >= 9 && f[8].equals("0")) followerOther.add(from); else followerOther.remove(from);
                if (f.length >= 9) {
                    String mine = p.titleTag(c);
                    String info = f[6] + (f[7].isEmpty() || mine.isEmpty() ? "" : f[7].equals(mine) ? " / gleicher Titel" : " / anderer Titel") + (f.length >= 9 && f[8].equals("0") ? "  (ANDERER INHALT als hier)" : "");
                    partnerLine = "Partner " + from + ": " + f[5] + " " + Probe.fmt(Long.parseLong(f[4])) + "  " + info;
                    if (!info.equals(lastPartnerInfo)) { lastPartnerInfo = info; p.logEvent("partner_inhalt", "von=" + from + ";" + info); }
                } else {
                    partnerLine = "Partner " + from + ": " + (f.length >= 6 ? f[5] : "") + " (alte App-Version)";
                }
            } else if (kind.equals("X") && f.length >= 6 && f[3].equals("log")) {
                // Ereignis vom Follower: hier mitschreiben, damit beide Seiten auf einem Geraet liegen
                p.logEvent("partner_" + f[4], "von=" + from + ";" + f[5]);
            }
            else if (kind.equals("R") && f.length >= 4) {
                followersSeen.put(from, now);
                if (Integer.parseInt(f[3]) == cycleSeq) {
                    ready.add(from);
                    if (f.length >= 5) maxFollowerBias = Math.max(maxFollowerBias, Math.max(0, Long.parseLong(f[4])));
                }
                p.logEvent("bereit_empfangen", "von=" + from + ";seq=" + f[3]);
            } else if (kind.equals("A") && f.length >= 5) {
                followersSeen.put(from, now);
                if (Integer.parseInt(f[3]) == pendingSeq && f[4].equals(pendingWhat)) acked.add(from);
            } else if (kind.equals("X") && f.length >= 5 && phase.isEmpty() && c != null) {
                followersSeen.put(from, now);
                if (f[3].equals("upause")) {
                    if (Probe.isPlaying(c.getPlaybackState())) {
                        // Let leaderObserve report this pause even right after a start
                        suppressUntil = 0; lastPlaying = true; lastPos = Probe.estimate(c.getPlaybackState()); lastPosAt = now;
                        callPause(c);
                    }
                    p.logEvent("follower_pause_uebernommen", "pos=" + f[4]);
                } else if (f[3].equals("uplay")) {
                    if (!Probe.isPlaying(c.getPlaybackState())) callPlay(c);
                    p.logEvent("follower_play_uebernommen", "pos=" + f[4]);
                } else if (f[3].equals("useek")) {
                    long target = Long.parseLong(f[4]);
                    boolean wasPlaying = Probe.isPlaying(c.getPlaybackState());
                    c.getTransportControls().seekTo(target);
                    if (wasPlaying) forceCycleAt = now + 1000;
                    p.logEvent("follower_sprung_uebernommen", "pos=" + target);
                }
                else if (f[3].equals("resync")) startCycle(c, "follower_resync");
                else if (f[3].equals("hold")) { hold(c, Math.max(0, Math.min(5000, Long.parseLong(f[4])))); p.logEvent("halt_fuer_follower", "ms=" + f[4]); }
            }
            return;
        }
        if (!p.role.equals("follower") || !kind.equals("C") || f.length < 7) return;
        int s = Integer.parseInt(f[3]);
        String what = f[4];
        send("A", s + "|" + what);              // immer bestaetigen, auch Wiederholungen
        if (c == null) return;
        if (!from.equals(leaderId)) { leaderId = from; maxSeqSeen = -1; handled.clear(); }
        String key = s + ":" + what;
        if (handled.contains(key) || s < maxSeqSeen) return;   // schon erledigt oder veraltet
        if (s == maxSeqSeen && what.equals("prep") && handled.contains(s + ":play")) return;
        handled.add(key);
        if (handled.size() > 50) handled.clear();
        maxSeqSeen = Math.max(maxSeqSeen, s);
        userReqUntil = 0;                        // Antwort des Leaders ist da
        long pos = Long.parseLong(f[5]);
        switch (what) {
            case "pause":
                cancelScheduled(); prepSeq = -1;
                callPause(c);
                p.post(() -> {
                    MediaController cc = p.primary();
                    if (cc != null && Math.abs(Probe.estimate(cc.getPlaybackState()) - pos) > 150) { ownCmdAt = SystemClock.elapsedRealtime(); cc.getTransportControls().seekTo(pos); }
                }, 300);
                followerQuietUntil = now + 2000;
                p.logEvent("pause_empfangen", "seq=" + s + ";pos=" + pos);
                break;
            case "prep":
                cancelScheduled();
                callPause(c);
                prepSeq = s; prepPos = pos; prepReadySent = false;
                prepAt = now; prepFixes = 0; lastPrepFix = now;
                p.post(() -> {
                    MediaController cc = p.primary();
                    if (cc != null && Math.abs(Probe.estimate(cc.getPlaybackState()) - pos) > 100) { ownCmdAt = SystemClock.elapsedRealtime(); cc.getTransportControls().seekTo(pos); }
                }, 250);
                p.logEvent("prep_empfangen", "seq=" + s + ";pos=" + pos);
                break;
            case "play":
                long T = Math.min(Long.parseLong(f[6]), p.serverNow() + 15000); // nie laenger als 15 s warten
                if (prepSeq != s) p.logEvent("play_ohne_prep", "seq=" + s);
                prepSeq = -1;
                schedulePlayAt(T, s);
                followerQuietUntil = now + Math.max(0, T - p.serverNow()) + 2500;
                p.logEvent("play_empfangen", "seq=" + s + ";T=" + T + ";in=" + (T - p.serverNow()) + "ms");
                break;
        }
    }

    String describe() {
        return "v3  startBias " + startBias + " ms  kSelf " + kSelf + "  kLeader " + kLeader + "  (App-Meldung: Anlaufzeit " + playLatency + " ms (" + playLatN + "x)  Anhaltezeit " + pauseLatency + " ms (" + pauseLatN + "x)"
                + (phase.isEmpty() ? "" : "  Phase " + phase) + (prepSeq >= 0 ? "  Wartepunkt " + prepSeq + (prepReadySent ? " bereit" : " laedt") : "");
    }
}
