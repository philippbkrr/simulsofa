package io.github.philippbkrr.simulsofa;

import android.service.notification.NotificationListenerService;

/**
 * Leerer Listener. Er existiert nur, damit Android uns ueber MediaSessionManager
 * Zugriff auf die Wiedergabe-Sitzungen anderer Apps (Netflix, Prime, ...) gibt.
 * Solange das System ihn gebunden haelt, bleibt unser Prozess am Leben.
 */
public class ProbeListener extends NotificationListenerService {
    @Override public void onListenerConnected() { Probe.get(this); }
}
