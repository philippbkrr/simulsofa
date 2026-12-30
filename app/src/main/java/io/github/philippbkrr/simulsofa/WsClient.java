package io.github.philippbkrr.simulsofa;

import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimaler WebSocket-Client (ws:// und wss://), ohne Fremdbibliothek.
 * Verbindet sich selbststaendig neu (1 s, 2 s, 4 s ... hoechstens 10 s Abstand).
 */
final class WsClient {
    interface Listener {
        void onText(String text, long rxAt);
        void onState(boolean connected, String info);
    }

    private final URI uri;
    private final Listener listener;
    private final SecureRandom rnd = new SecureRandom();
    private volatile boolean running = true;
    private volatile Socket socket;
    private volatile OutputStream out;
    volatile boolean connected = false;
    volatile String lastError = "";

    WsClient(String url, Listener l) {
        uri = URI.create(url);
        listener = l;
        Thread t = new Thread(this::loop, "simulsofa-ws");
        t.setDaemon(true);
        t.start();
    }

    String url() { return uri.toString(); }

    void close() {
        running = false;
        Socket s = socket;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }

    /** Text senden; false, wenn gerade keine Verbindung besteht. */
    boolean send(String text) {
        OutputStream o = out;
        if (o == null || !connected) return false;
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        try {
            writeFrame(o, 0x1, data);
            return true;
        } catch (IOException e) {
            Log.w(Probe.TAG, "WS senden fehlgeschlagen: " + e.getMessage());
            dropSocket();
            return false;
        }
    }

    private synchronized void writeFrame(OutputStream o, int op, byte[] data) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(data.length + 14);
        b.write(0x80 | op);
        int n = data.length;
        if (n < 126) b.write(0x80 | n);
        else { b.write(0x80 | 126); b.write(n >> 8); b.write(n & 0xFF); }
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        b.write(mask);
        for (int i = 0; i < n; i++) b.write(data[i] ^ mask[i & 3]);
        o.write(b.toByteArray());
        o.flush();
    }

    private void dropSocket() {
        connected = false;
        Socket s = socket;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }

    private void loop() {
        long backoff = 1000;
        while (running) {
            try {
                connectOnce();
                backoff = 1000;
                readLoop();
            } catch (Exception e) {
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                Log.w(Probe.TAG, "WS-Verbindung: " + lastError);
            }
            boolean was = connected;
            connected = false;
            out = null;
            if (was || !lastError.isEmpty()) listener.onState(false, lastError);
            if (!running) break;
            SystemClock.sleep(backoff);
            backoff = Math.min(10000, backoff * 2);
        }
    }

    private void connectOnce() throws IOException {
        boolean tls = uri.getScheme().equalsIgnoreCase("wss");
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        Socket s;
        if (tls) {
            SSLSocket ss = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
            ss.connect(new InetSocketAddress(host, port), 8000);
            // SNI + Hostname-Pruefung
            javax.net.ssl.SSLParameters p = ss.getSSLParameters();
            p.setServerNames(java.util.Collections.singletonList(new javax.net.ssl.SNIHostName(host)));
            ss.setSSLParameters(p);
            ss.startHandshake();
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ss.getSession()))
                throw new IOException("Zertifikat passt nicht zu " + host);
            s = ss;
        } else {
            s = new Socket();
            s.connect(new InetSocketAddress(host, port), 8000);
        }
        s.setTcpNoDelay(true);
        s.setSoTimeout(20000);
        socket = s;
        OutputStream o = s.getOutputStream();
        byte[] keyBytes = new byte[16];
        rnd.nextBytes(keyBytes);
        String key = Base64.getEncoder().encodeToString(keyBytes);
        String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        String req = "GET " + path + " HTTP/1.1\r\nHost: " + host + (uri.getPort() > 0 ? ":" + port : "") + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\nUser-Agent: SimulSofa\r\n\r\n";
        o.write(req.getBytes(StandardCharsets.US_ASCII));
        o.flush();
        InputStream in = new BufferedInputStream(s.getInputStream());
        String status = readLine(in);
        if (!status.contains(" 101")) throw new IOException("Server antwortet: " + status);
        while (!readLine(in).isEmpty()) { /* Header ueberspringen */ }
        this.in = new DataInputStream(in);
        out = o;
        connected = true;
        lastError = "";
        listener.onState(true, "");
    }

    private DataInputStream in;

    private static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.append((char) c);
        }
        if (c == -1) throw new IOException("Verbindung beim Handshake beendet");
        return b.toString();
    }

    private void readLoop() throws IOException {
        DataInputStream d = in;
        while (running) {
            int b1 = d.readUnsignedByte(), b2 = d.readUnsignedByte();
            int op = b1 & 0x0F;
            long n = b2 & 0x7F;
            if (n == 126) n = d.readUnsignedShort();
            else if (n == 127) n = d.readLong();
            if (n < 0 || n > 65536) throw new IOException("Nachricht zu gross");
            byte[] mask = null;
            if ((b2 & 0x80) != 0) { mask = new byte[4]; d.readFully(mask); }
            byte[] data = new byte[(int) n];
            d.readFully(data);
            long rx = SystemClock.elapsedRealtime();
            if (mask != null) for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
            if (op == 0x1) listener.onText(new String(data, StandardCharsets.UTF_8), rx);
            else if (op == 0x9) writeFrame(out, 0xA, data);
            else if (op == 0x8) throw new IOException("Server hat Verbindung geschlossen");
        }
    }
}
