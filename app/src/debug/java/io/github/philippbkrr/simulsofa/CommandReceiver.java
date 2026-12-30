package io.github.philippbkrr.simulsofa;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Steuerung vom Mac aus, z. B.:
 *   adb shell am broadcast -a io.github.philippbkrr.simulsofa.CMD -n io.github.philippbkrr.simulsofa/.CommandReceiver --es cmd report
 * Befehle (Trenner Leerzeichen oder :): report | pause | play | seek:<ms> | rel:<ms> | role:leader|follower|off
 *   | app:<paket>|auto | threshold:<ms> | fine:<ms> | peer:<ip> | server:<host>:<port>:<raum> | server:off | clearlog
 */
public class CommandReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String cmd = intent.getStringExtra("cmd");
        if (cmd != null) Probe.get(context).command(cmd.trim());
    }
}
