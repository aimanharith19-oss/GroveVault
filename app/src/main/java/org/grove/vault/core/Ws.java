package org.grove.vault.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Minimal secure WebSocket client (RFC 6455, binary messages) for the passkey tunnel. */
public final class Ws {
    public final Map<String, String> headers = new LinkedHashMap<String, String>();
    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final SecureRandom rnd = new SecureRandom();

    private Ws(Socket s) throws IOException {
        socket = s;
        in = s.getInputStream();
        out = s.getOutputStream();
    }

    /**
     * Opens wss://host/path. proxy ("host:port") is only for testing behind an HTTP proxy; null on phones.
     */
    public static Ws connect(String host, String path, String protocol, SSLSocketFactory factory, String proxy) throws IOException {
        Socket raw;
        if (proxy != null) {
            String[] hp = proxy.split(":");
            raw = new Socket(hp[0], Integer.parseInt(hp[1]));
            OutputStream o = raw.getOutputStream();
            o.write(("CONNECT " + host + ":443 HTTP/1.1\r\nHost: " + host + ":443\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            o.flush();
            String status = readHead(raw.getInputStream()).split("\r\n")[0];
            if (!status.contains(" 200")) throw new IOException("proxy: " + status);
        } else {
            raw = new Socket(host, 443);
        }
        raw.setSoTimeout(60000);
        SSLSocket s = (SSLSocket) (factory == null ? (SSLSocketFactory) SSLSocketFactory.getDefault() : factory).createSocket(raw, host, 443, true);
        javax.net.ssl.SSLParameters p = s.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS"); // check the certificate is for this host
        s.setSSLParameters(p);
        s.startHandshake();
        Ws ws = new Ws(s);
        byte[] k = new byte[16];
        ws.rnd.nextBytes(k);
        String key = Base64.getEncoder().encodeToString(k);
        String req = "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n"
                + (protocol != null ? "Sec-WebSocket-Protocol: " + protocol + "\r\n" : "") + "\r\n";
        ws.out.write(req.getBytes(StandardCharsets.US_ASCII));
        ws.out.flush();
        String head = readHead(ws.in);
        String[] lines = head.split("\r\n");
        if (lines.length == 0 || !lines[0].contains(" 101")) {
            s.close();
            throw new IOException("tunnel: " + (lines.length > 0 ? lines[0] : "no answer"));
        }
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) ws.headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), lines[i].substring(c + 1).trim());
        }
        try {
            String expect = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
            if (!expect.equals(ws.headers.get("sec-websocket-accept"))) throw new IOException("bad websocket accept");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        return ws;
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int last4 = 0;
        while (true) {
            int c = in.read();
            if (c < 0) throw new EOFException("closed");
            b.write(c);
            last4 = (last4 << 8) | c;
            if (last4 == 0x0D0A0D0A) break;
            if (b.size() > 16384) throw new IOException("header too long");
        }
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    public synchronized void send(byte[] data) throws IOException {
        frame(0x2, data);
    }

    private synchronized void frame(int opcode, byte[] data) throws IOException {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | opcode);
        int n = data.length;
        if (n < 126) f.write(0x80 | n);
        else if (n < 65536) { f.write(0x80 | 126); f.write(n >> 8); f.write(n & 0xff); }
        else { f.write(0x80 | 127); for (int s = 56; s >= 0; s -= 8) f.write((int) ((long) n >> s) & 0xff); }
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        f.write(mask, 0, 4);
        for (int i = 0; i < n; i++) f.write(data[i] ^ mask[i & 3]);
        out.write(f.toByteArray());
        out.flush();
    }

    /** Next binary message, or null when the other side closed the tunnel. */
    public byte[] receive() throws IOException {
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        while (true) {
            int b0 = in.read(), b1 = in.read();
            if (b0 < 0 || b1 < 0) return null;
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0f;
            long len = b1 & 0x7f;
            if (len == 126) len = (read1() << 8) | read1();
            else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | read1(); }
            if (len > 1 << 20) throw new IOException("message too big");
            byte[] mask = null;
            if ((b1 & 0x80) != 0) { mask = new byte[4]; readFully(mask); }
            byte[] p = new byte[(int) len];
            readFully(p);
            if (mask != null) for (int i = 0; i < p.length; i++) p[i] ^= mask[i & 3];
            if (op == 0x8) { try { frame(0x8, new byte[0]); } catch (IOException ignored) {} return null; }
            if (op == 0x9) { frame(0xA, p); continue; }
            if (op == 0xA) continue;
            msg.write(p, 0, p.length);
            if (fin) return msg.toByteArray();
        }
    }

    private int read1() throws IOException {
        int c = in.read();
        if (c < 0) throw new EOFException();
        return c;
    }

    private void readFully(byte[] b) throws IOException {
        int got = 0;
        while (got < b.length) {
            int n = in.read(b, got, b.length - got);
            if (n < 0) throw new EOFException();
            got += n;
        }
    }

    public void close() {
        try { frame(0x8, new byte[0]); } catch (Exception ignored) {}
        try { socket.close(); } catch (Exception ignored) {}
    }
}
