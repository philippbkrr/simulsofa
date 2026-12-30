package io.github.philippbkrr.simulsofa;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Raumcode: zufaellig, 10 Zeichen (rund 49 Bit). Selbst gewaehlte Namen sind nicht erlaubt, weil sie erratbar sind.
 * Der Server bekommt nie den Code, sondern nur die daraus abgeleitete Raum-ID. Filmtitel verlassen das Geraet nur als
 * Pruefsumme mit einem Schluessel, den der Server nicht kennt. Reines Java, damit es ohne Android testbar ist.
 */
final class RoomCode {
    static final String ALPHABET = "23456789abcdefghjkmnpqrstuvwxyz"; // ohne 0/o, 1/i/l
    static final int LENGTH = 10;
    static final int ITERATIONS = 100_000;
    private static final byte[] SALT = "simulsofa-room-v1".getBytes(StandardCharsets.US_ASCII);

    final String roomId;           // 32 Hex-Zeichen, geht an den Server
    private final byte[] titleKey; // bleibt auf den Geraeten

    private RoomCode(String roomId, byte[] titleKey) { this.roomId = roomId; this.titleKey = titleKey; }

    static String generate() {
        SecureRandom r = new SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < LENGTH; i++) b.append(ALPHABET.charAt(r.nextInt(ALPHABET.length())));
        return format(b.toString());
    }

    static String format(String code) { return code.substring(0, 5) + "-" + code.substring(5); }

    /** Eingabe bereinigen; null, wenn es kein gueltiger Code ist. */
    static String normalize(String input) {
        if (input == null) return null;
        String s = input.toLowerCase(Locale.ROOT).replaceAll("[\\s-]", "");
        if (s.length() != LENGTH) return null;
        for (int i = 0; i < s.length(); i++) if (ALPHABET.indexOf(s.charAt(i)) < 0) return null;
        return s;
    }

    static RoomCode derive(String input) throws GeneralSecurityException {
        String code = normalize(input);
        if (code == null) throw new IllegalArgumentException("Kein gueltiger Raumcode");
        byte[] k = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new PBEKeySpec(code.toCharArray(), SALT, ITERATIONS, 256)).getEncoded();
        return new RoomCode(hex(k, 16), Arrays.copyOfRange(k, 16, 32));
    }

    /** Pruefsumme eines Titels: gleich bei gleichem Titel, fuer den Server nicht lesbar. Leer, wenn es keinen Titel gibt. */
    String titleTag(String title) {
        if (title == null || title.isEmpty()) return "";
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(titleKey, "HmacSHA256"));
            return hex(m.doFinal(title.getBytes(StandardCharsets.UTF_8)), 8);
        } catch (GeneralSecurityException e) {
            return "";
        }
    }

    /** Serveradresse vervollstaendigen; null, wenn unbrauchbar. Unverschluesseltes ws:// nur mit allowPlain. */
    static String normalizeServer(String input, boolean allowPlain) {
        if (input == null || input.trim().isEmpty()) return null;
        String s = input.trim();
        if (!s.contains("://")) s = "wss://" + s;
        try {
            URI u = URI.create(s);
            String scheme = u.getScheme().toLowerCase(Locale.ROOT);
            if (u.getHost() == null || !(scheme.equals("wss") || (allowPlain && scheme.equals("ws")))) return null;
            String path = u.getRawPath() == null || u.getRawPath().isEmpty() || u.getRawPath().equals("/") ? "/ws" : u.getRawPath();
            return scheme + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + path;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String hex(byte[] b, int n) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < n; i++) s.append(String.format(Locale.ROOT, "%02x", b[i]));
        return s.toString();
    }
}
