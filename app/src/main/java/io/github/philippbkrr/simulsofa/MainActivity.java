package io.github.philippbkrr.simulsofa;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Schlichte, mit der TV-Fernbedienung bedienbare Oberflaeche. */
public class MainActivity extends Activity {
    private TextView statusView;
    private TextView reportView;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Probe probe;
    private EditText roomInput, serverInput;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        probe = Probe.get(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 32, 48, 32);
        root.setBackgroundColor(Color.rgb(18, 22, 24));

        TextView title = new TextView(this);
        title.setText("SimulSofa");
        title.setTextSize(28);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(18);
        statusView.setTextColor(Color.rgb(220, 230, 225));
        statusView.setPadding(0, 16, 0, 16);
        root.addView(statusView);

        // Online-Sync: Server und Raumcode eingeben, Rolle waehlen. Beide Seiten brauchen dieselben Angaben.
        LinearLayout row0 = row(); root.addView(row0);
        TextView rl = new TextView(this);
        rl.setText("Raumcode:");
        rl.setTextSize(18);
        rl.setTextColor(Color.WHITE);
        row0.addView(rl);
        roomInput = new EditText(this);
        roomInput.setSingleLine(true);
        roomInput.setTextColor(Color.WHITE);
        roomInput.setMinEms(10);
        roomInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        roomInput.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        String saved = probe.savedRoom();
        roomInput.setText(RoomCode.normalize(saved) == null ? "" : saved);
        row0.addView(roomInput);
        button(row0, "Neuer Code", () -> roomInput.setText(RoomCode.generate()));
        Button leaderBtn = button(row0, "Online als Leader", () -> goOnline("leader"));
        button(row0, "Online als Follower", () -> goOnline("follower"));
        button(row0, "Trennen", () -> { probe.command("role off"); probe.command("offline"); });

        LinearLayout rowS = row(); root.addView(rowS);
        TextView sl = new TextView(this);
        sl.setText("Server:");
        sl.setTextSize(18);
        sl.setTextColor(Color.WHITE);
        rowS.addView(sl);
        serverInput = new EditText(this);
        serverInput.setSingleLine(true);
        serverInput.setTextColor(Color.WHITE);
        serverInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        serverInput.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        serverInput.setText(probe.serverUrl());
        // Full width, so that "down" on the remote reaches the field from every button above it
        rowS.addView(serverInput, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        serverInput.setId(View.generateViewId());
        for (int i = 0; i < row0.getChildCount(); i++) row0.getChildAt(i).setNextFocusDownId(serverInput.getId());

        LinearLayout row1 = row(); root.addView(row1);
        button(row1, "Zugriff erlauben", this::openAccessSettings);
        button(row1, "Bericht", () -> reportView.setText(probe.report()));
        if (BuildConfig.DEBUG) button(row1, "Leader (Heimnetz)", () -> { probe.command("offline"); probe.command("role leader"); });
        if (BuildConfig.DEBUG) button(row1, "Follower (Heimnetz)", () -> { probe.command("offline"); probe.command("role follower"); });
        button(row1, "Sync aus", () -> probe.command("role off"));

        LinearLayout row2 = row(); root.addView(row2);
        button(row2, "Play", () -> probe.command("play"));
        button(row2, "Pause", () -> probe.command("pause"));
        button(row2, "-10 s", () -> probe.command("rel -10000"));
        button(row2, "+10 s", () -> probe.command("rel 10000"));

        reportView = new TextView(this);
        reportView.setTextSize(15);
        reportView.setTextColor(Color.rgb(180, 200, 190));
        reportView.setPadding(0, 16, 0, 0);
        ScrollView sv = new ScrollView(this);
        sv.addView(reportView);
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        // Tastatur nicht automatisch oeffnen; Fokus auf den ersten Knopf (Fernbedienung)
        // Pan instead of resize: when the keyboard shrank the window, the server field vanished and lost the focus
        getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);
        leaderBtn.requestFocus();
        refresh();
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.START);
        return r;
    }

    private Button button(LinearLayout parent, String label, Runnable action) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setOnClickListener(v -> action.run());
        parent.addView(btn);
        return btn;
    }

    private void goOnline(String role) {
        String r = RoomCode.normalize(roomInput.getText().toString());
        if (r == null) { reportView.setText("Bitte \"Neuer Code\" druecken oder den 10-stelligen Code der anderen Seite eingeben."); return; }
        String server = RoomCode.normalizeServer(serverInput.getText().toString(), BuildConfig.DEBUG);
        if (server == null) { reportView.setText("Bitte eine Serveradresse eingeben, z. B. wss://relay.example/ws."); return; }
        r = RoomCode.format(r);
        roomInput.setText(r);
        serverInput.setText(server);
        probe.command("online " + r + " " + server);
        probe.command("role " + role);
        reportView.setText("Verbinde mit " + server + ", Raumcode " + r + " als " + role + ".\n"
                + "Jetzt den Film in der Streaming-App starten. Beide Seiten brauchen denselben Code und Server, eine Seite Leader, die andere Follower.");
    }

    private void openAccessSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        } catch (ActivityNotFoundException e) {
            reportView.setText("Dieses Geraet hat keinen Einstellungsdialog dafuer.\nVom Mac aus freischalten:\n"
                    + "adb shell cmd notification allow_listener io.github.philippbkrr.simulsofa/io.github.philippbkrr.simulsofa.ProbeListener");
        }
    }

    private void refresh() {
        statusView.setText(probe.status.isEmpty() ? "Starte ..." : probe.status);
        ui.postDelayed(this::refresh, 500);
    }

    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
