package io.github.philippbkrr.simulsofa.testplayer;

import android.app.Activity;
import android.graphics.Color;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.widget.TextView;

import java.util.Locale;

/**
 * Simulierter Film-Player fuer den Emulator: zeigt eine laufende Filmzeit an und veroeffentlicht
 * eine MediaSession wie eine Streaming-App. Ein Sprung dauert wie beim Streaming eine Weile
 * (Puffern), standardmaessig 800 ms.
 */
public class PlayerActivity extends Activity {
    static final long DURATION = 2L * 60 * 60 * 1000; // 2-Stunden-Film
    static final long SEEK_BUFFER_MS = 800;

    private MediaSession session;
    private TextView clock;
    private final Handler h = new Handler(Looper.getMainLooper());

    private long basePos = 0;          // Filmzeit beim letzten Zustandswechsel
    private long baseAt = 0;           // elapsedRealtime dazu
    private boolean playing = false;
    private boolean buffering = false;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        clock = new TextView(this);
        clock.setTextSize(96);
        clock.setTextColor(Color.WHITE);
        clock.setBackgroundColor(Color.BLACK);
        clock.setGravity(Gravity.CENTER);
        setContentView(clock);

        session = new MediaSession(this, "testplayer");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { setPlaying(true); }
            @Override public void onPause() { setPlaying(false); }
            @Override public void onSeekTo(long pos) { seek(pos); }
        });
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Testfilm (simuliert)")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, DURATION).build());
        session.setActive(true);
        setPlaying(true);
        tick();
    }

    long position() {
        if (!playing || buffering) return basePos;
        return Math.min(DURATION, basePos + SystemClock.elapsedRealtime() - baseAt);
    }

    void setPlaying(boolean p) {
        basePos = position();
        baseAt = SystemClock.elapsedRealtime();
        playing = p;
        publish();
    }

    void seek(long target) {
        boolean wasPlaying = playing;
        basePos = Math.max(0, Math.min(DURATION, target));
        buffering = true;
        publish();
        h.postDelayed(() -> {
            buffering = false;
            baseAt = SystemClock.elapsedRealtime();
            playing = wasPlaying;
            publish();
        }, SEEK_BUFFER_MS);
    }

    void publish() {
        int state = buffering ? PlaybackState.STATE_BUFFERING : playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SEEK_TO)
                .setState(state, position(), (playing && !buffering) ? 1f : 0f, SystemClock.elapsedRealtime())
                .build());
    }

    private int n = 0;
    private void tick() {
        long p = position();
        clock.setText(String.format(Locale.ROOT, "%d:%02d:%02d.%d%s", p / 3600000, (p / 60000) % 60, (p / 1000) % 60, (p / 100) % 10,
                buffering ? "\nPuffert ..." : playing ? "" : "\nPause"));
        if (++n % 50 == 0) publish(); // wie echte Apps: Position nur alle paar Sekunden melden
        h.postDelayed(this::tick, 100);
    }

    @Override protected void onDestroy() { h.removeCallbacksAndMessages(null); session.release(); super.onDestroy(); }
}
