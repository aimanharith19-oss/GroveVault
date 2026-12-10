package org.grove.vault.core;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * FIDO "hybrid" transport (caBLE v2), authenticator (phone) side: lets Grove Vault act as the phone when a computer
 * shows a passkey QR code. Pure Java, so it is unit-tested on the desktop.
 *
 *  - QR: "FIDO:/" + digits (7 bytes ↔ 17 digits) of CBOR {0: desktop P-256 key (compressed), 1: 16-byte secret,
 *    2: known tunnel domains, 3: time, 4: linking, 5: "mc" (create) or "ga" (sign in)}.
 *  - Keys: HKDF-SHA256(secret, salt, info = 4-byte LE purpose): 1 = BLE advert key (64), 2 = tunnel id (16),
 *    3 = PSK (32, salt = the plaintext advert).
 *  - BLE advert (proves the phone is near the computer): AES-256-ECB of [0, nonce(10), routing id(3), domain(2, BE)],
 *    followed by 4 bytes of HMAC-SHA256, as service data 0xFFF9.
 *  - Tunnel: wss://cable.ua5v.com/cable/new/{tunnel id}, sub-protocol "fido.cable"; the server's routing id comes back
 *    in X-caBLE-Routing-ID.
 *  - Noise_KNpsk0_P256_AESGCM_SHA256 (prologue 0x01, the desktop is the initiator), then padded AES-GCM messages.
 */
public final class Cable {
    private Cable() {}

    public static final int EID_KEY = 1, TUNNEL_ID = 2, PSK = 3;
    public static final String[] DOMAINS = {"cable.ua5v.com", "cable.auth.com"};

    // ------------------------------------------------------------------ QR

    public static final class Qr {
        public byte[] peerIdentity; // desktop public key, uncompressed (65 bytes)
        public byte[] secret;       // 16 bytes
        public long knownDomains;
        public String requestType = "ga"; // "mc" = create a passkey, "ga" = sign in
        public boolean create() { return "mc".equals(requestType); }
    }

    public static Qr parseQr(String text) {
        if (text == null) return null;
        text = text.trim();
        if (text.length() < 7 || !text.substring(0, 6).equalsIgnoreCase("FIDO:/")) return null;
        byte[] b = digitsToBytes(text.substring(6));
        if (b == null) return null;
        Object o;
        try { o = cborDecode(b); } catch (Exception e) { return null; }
        if (!(o instanceof Map)) return null;
        Map<?, ?> m = (Map<?, ?>) o;
        Object pk = m.get(0L), sec = m.get(1L);
        if (!(pk instanceof byte[]) || !(sec instanceof byte[]) || ((byte[]) sec).length != 16) return null;
        Qr q = new Qr();
        try { q.peerIdentity = x962(decompress((byte[]) pk)); } catch (Exception e) { return null; }
        q.secret = (byte[]) sec;
        if (m.get(2L) instanceof Long) q.knownDomains = (Long) m.get(2L);
        if (m.get(5L) instanceof String) q.requestType = (String) m.get(5L);
        return q;
    }

    private static final int[] WIDTHS = {0, 3, 5, 8, 10, 13, 15, 17};

    public static byte[] digitsToBytes(String d) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = 0;
        try {
            while (i + 17 <= d.length()) {
                long v = Long.parseLong(d.substring(i, i + 17));
                if ((v >>> 56) != 0) return null;
                for (int j = 0; j < 7; j++) out.write((int) (v >>> (8 * j)) & 0xff);
                i += 17;
            }
            if (i < d.length()) {
                int rest = d.length() - i, n = -1;
                for (int k = 1; k < WIDTHS.length; k++) if (WIDTHS[k] == rest) n = k;
                if (n < 0) return null;
                long v = Long.parseLong(d.substring(i));
                if ((v >>> (8 * n)) != 0) return null;
                for (int j = 0; j < n; j++) out.write((int) (v >>> (8 * j)) & 0xff);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return out.toByteArray();
    }

    public static String bytesToDigits(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i += 7) {
            int n = Math.min(7, b.length - i);
            long v = 0;
            for (int j = 0; j < n; j++) v |= (b[i + j] & 0xffL) << (8 * j);
            String s = Long.toString(v);
            while (s.length() < WIDTHS[n]) s = "0" + s;
            sb.append(s);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ HKDF

    public static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int len) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt == null || salt.length == 0 ? new byte[32] : salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] t = new byte[0];
        for (int i = 1; out.size() < len; i++) {
            mac.update(t);
            mac.update(info);
            mac.update((byte) i);
            t = mac.doFinal();
            out.write(t, 0, t.length);
        }
        byte[] r = new byte[len];
        System.arraycopy(out.toByteArray(), 0, r, 0, len);
        return r;
    }

    public static byte[] derive(byte[] secret, byte[] nonce, int type, int len) throws Exception {
        return hkdf(secret, nonce, new byte[]{(byte) type, 0, 0, 0}, len);
    }

    // ------------------------------------------------------------------ P-256

    static final BigInteger P = new BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16);
    static final BigInteger B = new BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16);
    private static ECParameterSpec params;

    public static KeyPair newKey() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        if (params == null) params = ((ECPublicKey) kp.getPublic()).getParams();
        return kp;
    }

    static ECParameterSpec params() throws Exception {
        if (params == null) newKey();
        return params;
    }

    public static ECPoint decompress(byte[] c) {
        if (c.length != 33 || (c[0] != 2 && c[0] != 3)) throw new IllegalArgumentException("bad point");
        BigInteger x = new BigInteger(1, java.util.Arrays.copyOfRange(c, 1, 33));
        BigInteger rhs = x.pow(3).subtract(x.multiply(BigInteger.valueOf(3))).add(B).mod(P);
        BigInteger y = rhs.modPow(P.add(BigInteger.ONE).shiftRight(2), P);
        if (!y.multiply(y).mod(P).equals(rhs)) throw new IllegalArgumentException("not on curve");
        if (y.testBit(0) != (c[0] == 3)) y = P.subtract(y);
        return new ECPoint(x, y);
    }

    static byte[] fixed32(BigInteger v) {
        byte[] b = v.toByteArray(), out = new byte[32];
        if (b.length > 32) System.arraycopy(b, b.length - 32, out, 0, 32);
        else System.arraycopy(b, 0, out, 32 - b.length, b.length);
        return out;
    }

    public static byte[] x962(ECPoint p) {
        byte[] o = new byte[65];
        o[0] = 4;
        System.arraycopy(fixed32(p.getAffineX()), 0, o, 1, 32);
        System.arraycopy(fixed32(p.getAffineY()), 0, o, 33, 32);
        return o;
    }

    static ECPublicKey publicKey(byte[] x962) throws Exception {
        if (x962.length != 65 || x962[0] != 4) throw new IllegalArgumentException("bad key");
        ECPoint p = new ECPoint(new BigInteger(1, java.util.Arrays.copyOfRange(x962, 1, 33)), new BigInteger(1, java.util.Arrays.copyOfRange(x962, 33, 65)));
        // on-curve check (rejects invalid-curve points)
        BigInteger x = p.getAffineX(), y = p.getAffineY();
        if (!y.multiply(y).mod(P).equals(x.pow(3).subtract(x.multiply(BigInteger.valueOf(3))).add(B).mod(P))) throw new IllegalArgumentException("not on curve");
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(p, params()));
    }

    static byte[] ecdh(PrivateKey k, byte[] peerX962) throws Exception {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(k);
        ka.doPhase(publicKey(peerX962), true);
        return ka.generateSecret();
    }

    // ------------------------------------------------------------------ BLE advert

    public static byte[] eid(byte[] nonce10, byte[] routing3, int domain) {
        byte[] e = new byte[16];
        System.arraycopy(nonce10, 0, e, 1, 10);
        System.arraycopy(routing3, 0, e, 11, 3);
        e[14] = (byte) (domain >> 8);
        e[15] = (byte) domain;
        return e;
    }

    public static byte[] advert(byte[] eid, byte[] key64) throws Exception {
        Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(java.util.Arrays.copyOfRange(key64, 0, 32), "AES"));
        byte[] ct = c.doFinal(eid);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(java.util.Arrays.copyOfRange(key64, 32, 64), "HmacSHA256"));
        byte[] tag = mac.doFinal(ct), out = new byte[20];
        System.arraycopy(ct, 0, out, 0, 16);
        System.arraycopy(tag, 0, out, 16, 4);
        return out;
    }

    // ------------------------------------------------------------------ Noise

    static final class Noise {
        byte[] ck, h, key = new byte[32];
        int nonce;

        Noise(String name) {
            byte[] n = name.getBytes(StandardCharsets.UTF_8);
            ck = new byte[32];
            System.arraycopy(n, 0, ck, 0, n.length);
            h = ck.clone();
        }

        void mixHash(byte[] d) throws Exception {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(h);
            md.update(d);
            h = md.digest();
        }

        void mixKey(byte[] ikm) throws Exception {
            byte[] o = hkdf(ikm, ck, new byte[0], 64);
            ck = java.util.Arrays.copyOfRange(o, 0, 32);
            key = java.util.Arrays.copyOfRange(o, 32, 64);
            nonce = 0;
        }

        void mixKeyAndHash(byte[] ikm) throws Exception {
            byte[] o = hkdf(ikm, ck, new byte[0], 96);
            ck = java.util.Arrays.copyOfRange(o, 0, 32);
            mixHash(java.util.Arrays.copyOfRange(o, 32, 64));
            key = java.util.Arrays.copyOfRange(o, 64, 96);
            nonce = 0;
        }

        private byte[] nonceBytes() {
            byte[] n = new byte[12];
            n[0] = (byte) (nonce >>> 24); n[1] = (byte) (nonce >>> 16); n[2] = (byte) (nonce >>> 8); n[3] = (byte) nonce;
            nonce++;
            return n;
        }

        byte[] encryptAndHash(byte[] pt) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonceBytes()));
            c.updateAAD(h);
            byte[] ct = c.doFinal(pt);
            mixHash(ct);
            return ct;
        }

        byte[] decryptAndHash(byte[] ct) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonceBytes()));
            c.updateAAD(h);
            byte[] pt = c.doFinal(ct);
            mixHash(ct);
            return pt;
        }

        byte[][] split() throws Exception {
            byte[] o = hkdf(new byte[0], ck, new byte[0], 64);
            return new byte[][]{java.util.Arrays.copyOfRange(o, 0, 32), java.util.Arrays.copyOfRange(o, 32, 64)};
        }
    }

    /** Message encryption after the handshake: padded to 32 bytes, AES-256-GCM with counter nonces. */
    public static final class Crypter {
        private final byte[] readKey, writeKey;
        private int readSeq, writeSeq;

        Crypter(byte[] read, byte[] write) { readKey = read; writeKey = write; }

        private static byte[] nonce(int n) {
            byte[] b = new byte[12];
            b[8] = (byte) (n >>> 24); b[9] = (byte) (n >>> 16); b[10] = (byte) (n >>> 8); b[11] = (byte) n;
            return b;
        }

        public synchronized byte[] encrypt(byte[] msg) throws Exception {
            int padded = (msg.length + 1 + 31) / 32 * 32;
            byte[] p = new byte[padded];
            System.arraycopy(msg, 0, p, 0, msg.length);
            p[padded - 1] = (byte) (padded - msg.length - 1);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(writeKey, "AES"), new GCMParameterSpec(128, nonce(writeSeq++)));
            return c.doFinal(p);
        }

        public synchronized byte[] decrypt(byte[] ct) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(readKey, "AES"), new GCMParameterSpec(128, nonce(readSeq)));
            byte[] p = c.doFinal(ct);
            readSeq++;
            if (p.length == 0) throw new SecurityException("empty");
            int pad = p[p.length - 1] & 0xff;
            if (pad + 1 > p.length) throw new SecurityException("bad padding");
            return java.util.Arrays.copyOfRange(p, 0, p.length - pad - 1);
        }
    }

    public static final class Handshake {
        public byte[] response;
        public Crypter crypter;
    }

    /** Phone side of Noise_KNpsk0 (QR flow): the desktop's key is known from the QR code. */
    public static Handshake respond(byte[] psk, byte[] peerIdentity, byte[] in) throws Exception {
        if (in.length < 65 + 16) throw new SecurityException("short handshake");
        byte[] peerEph = java.util.Arrays.copyOfRange(in, 0, 65);
        byte[] ct = java.util.Arrays.copyOfRange(in, 65, in.length);
        publicKey(peerEph); // validates the point
        Noise n = new Noise("Noise_KNpsk0_P256_AESGCM_SHA256");
        n.mixHash(new byte[]{1});
        n.mixHash(peerIdentity);
        n.mixKeyAndHash(psk);
        n.mixHash(peerEph);
        n.mixKey(peerEph);
        if (n.decryptAndHash(ct).length != 0) throw new SecurityException("unexpected payload");
        KeyPair eph = newKey();
        byte[] ephPub = x962(((ECPublicKey) eph.getPublic()).getW());
        n.mixHash(ephPub);
        n.mixKey(ephPub);
        n.mixKey(ecdh(eph.getPrivate(), peerEph));
        n.mixKey(ecdh(eph.getPrivate(), peerIdentity));
        byte[] mine = n.encryptAndHash(new byte[0]);
        Handshake h = new Handshake();
        h.response = new byte[65 + mine.length];
        System.arraycopy(ephPub, 0, h.response, 0, 65);
        System.arraycopy(mine, 0, h.response, 65, mine.length);
        byte[][] k = n.split();
        h.crypter = new Crypter(k[0], k[1]);
        return h;
    }

    /** Desktop side (only used by tests, to check the phone side end to end). */
    public static final class Initiator {
        final Noise n = new Noise("Noise_KNpsk0_P256_AESGCM_SHA256");
        final KeyPair identity;
        KeyPair eph;

        public Initiator(KeyPair identity, byte[] psk) throws Exception {
            this.identity = identity;
            n.mixHash(new byte[]{1});
            n.mixHash(x962(((ECPublicKey) identity.getPublic()).getW()));
            n.mixKeyAndHash(psk);
        }

        public byte[] first() throws Exception {
            eph = newKey();
            byte[] e = x962(((ECPublicKey) eph.getPublic()).getW());
            n.mixHash(e);
            n.mixKey(e);
            byte[] ct = n.encryptAndHash(new byte[0]), out = new byte[65 + ct.length];
            System.arraycopy(e, 0, out, 0, 65);
            System.arraycopy(ct, 0, out, 65, ct.length);
            return out;
        }

        public Crypter finish(byte[] resp) throws Exception {
            byte[] re = java.util.Arrays.copyOfRange(resp, 0, 65);
            n.mixHash(re);
            n.mixKey(re);
            n.mixKey(ecdh(eph.getPrivate(), re));
            n.mixKey(ecdh(identity.getPrivate(), re));
            if (n.decryptAndHash(java.util.Arrays.copyOfRange(resp, 65, resp.length)).length != 0) throw new SecurityException("payload");
            byte[][] k = n.split();
            return new Crypter(k[1], k[0]);
        }
    }

    // ------------------------------------------------------------------ CTAP

    public static final int MSG_SHUTDOWN = 0, MSG_CTAP = 1;
    public static final int CMD_MAKE_CREDENTIAL = 1, CMD_GET_ASSERTION = 2, CMD_GET_INFO = 4;
    public static final int OK = 0, ERR_INVALID_CBOR = 0x12, ERR_CREDENTIAL_EXCLUDED = 0x19, ERR_UNSUPPORTED_ALGORITHM = 0x26,
            ERR_NO_CREDENTIALS = 0x2e, ERR_OPERATION_DENIED = 0x27;

    public static byte[] getInfo() {
        Map<Object, Object> m = new LinkedHashMap<Object, Object>();
        List<Object> v = new ArrayList<Object>();
        v.add("FIDO_2_0");
        v.add("FIDO_2_1");
        m.put(1L, v);
        m.put(3L, Passkey.AAGUID);
        Map<Object, Object> opt = new LinkedHashMap<Object, Object>();
        opt.put("rk", Boolean.TRUE);
        opt.put("uv", Boolean.TRUE);
        m.put(4L, opt);
        List<Object> t = new ArrayList<Object>();
        t.add("cable");
        t.add("hybrid");
        t.add("internal");
        m.put(9L, t);
        return cborEncode(m);
    }

    /** First message after the handshake: {1: getInfo, 3: ["ctap"]}. */
    public static byte[] postHandshake() {
        Map<Object, Object> m = new LinkedHashMap<Object, Object>();
        m.put(1L, getInfo());
        List<Object> f = new ArrayList<Object>();
        f.add("ctap");
        m.put(3L, f);
        return cborEncode(m);
    }

    public static byte[] reply(int status, byte[] cbor) {
        byte[] out = new byte[2 + (cbor == null ? 0 : cbor.length)];
        out[0] = MSG_CTAP;
        out[1] = (byte) status;
        if (cbor != null) System.arraycopy(cbor, 0, out, 2, cbor.length);
        return out;
    }

    // ------------------------------------------------------------------ CBOR

    public static Object cborDecode(byte[] b) throws Exception {
        int[] pos = {0};
        Object o = item(b, pos, 0);
        return o;
    }

    private static long arg(byte[] b, int[] pos, int info) {
        if (info < 24) return info;
        int n = info == 24 ? 1 : info == 25 ? 2 : info == 26 ? 4 : info == 27 ? 8 : -1;
        if (n < 0) throw new IllegalArgumentException("bad cbor");
        long v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | (b[pos[0]++] & 0xff);
        return v;
    }

    private static Object item(byte[] b, int[] pos, int depth) {
        if (depth > 16) throw new IllegalArgumentException("too deep");
        int ib = b[pos[0]++] & 0xff, major = ib >> 5, info = ib & 31;
        if (major == 7) {
            if (info == 20) return Boolean.FALSE;
            if (info == 21) return Boolean.TRUE;
            if (info == 22 || info == 23) return null;
            throw new IllegalArgumentException("unsupported simple");
        }
        long v = arg(b, pos, info);
        switch (major) {
            case 0: return v;
            case 1: return -1 - v;
            case 2:
            case 3: {
                if (v < 0 || v > b.length - pos[0]) throw new IllegalArgumentException("short");
                byte[] d = java.util.Arrays.copyOfRange(b, pos[0], pos[0] + (int) v);
                pos[0] += (int) v;
                return major == 2 ? (Object) d : new String(d, StandardCharsets.UTF_8);
            }
            case 4: {
                if (v > 10000) throw new IllegalArgumentException("big");
                List<Object> l = new ArrayList<Object>();
                for (long i = 0; i < v; i++) l.add(item(b, pos, depth + 1));
                return l;
            }
            case 5: {
                if (v > 10000) throw new IllegalArgumentException("big");
                Map<Object, Object> m = new LinkedHashMap<Object, Object>();
                for (long i = 0; i < v; i++) {
                    Object k = item(b, pos, depth + 1);
                    m.put(k, item(b, pos, depth + 1));
                }
                return m;
            }
            case 6: return item(b, pos, depth + 1); // ignore tags
        }
        throw new IllegalArgumentException("bad cbor");
    }

    public static byte[] cborEncode(Object o) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        enc(out, o);
        return out.toByteArray();
    }

    private static void head(ByteArrayOutputStream o, int major, long v) {
        int m = major << 5;
        if (v < 24) o.write(m | (int) v);
        else if (v < 256) { o.write(m | 24); o.write((int) v); }
        else if (v < 65536) { o.write(m | 25); o.write((int) (v >> 8)); o.write((int) v & 0xff); }
        else if (v < 4294967296L) { o.write(m | 26); for (int s = 24; s >= 0; s -= 8) o.write((int) (v >> s) & 0xff); }
        else { o.write(m | 27); for (int s = 56; s >= 0; s -= 8) o.write((int) (v >> s) & 0xff); }
    }

    @SuppressWarnings("unchecked")
    private static void enc(ByteArrayOutputStream o, Object x) {
        if (x instanceof Long || x instanceof Integer) {
            long v = ((Number) x).longValue();
            if (v >= 0) head(o, 0, v); else head(o, 1, -1 - v);
        } else if (x instanceof byte[]) {
            byte[] b = (byte[]) x;
            head(o, 2, b.length);
            o.write(b, 0, b.length);
        } else if (x instanceof String) {
            byte[] b = ((String) x).getBytes(StandardCharsets.UTF_8);
            head(o, 3, b.length);
            o.write(b, 0, b.length);
        } else if (x instanceof Boolean) {
            o.write((Boolean) x ? 0xf5 : 0xf4);
        } else if (x instanceof List) {
            List<Object> l = (List<Object>) x;
            head(o, 4, l.size());
            for (Object i : l) enc(o, i);
        } else if (x instanceof Map) {
            // canonical order: shorter encoded key first, then bytewise
            final List<byte[][]> entries = new ArrayList<byte[][]>();
            for (Map.Entry<Object, Object> e : ((Map<Object, Object>) x).entrySet())
                entries.add(new byte[][]{cborEncode(e.getKey()), cborEncode(e.getValue())});
            Collections.sort(entries, new Comparator<byte[][]>() {
                public int compare(byte[][] a, byte[][] b) {
                    if (a[0].length != b[0].length) return a[0].length - b[0].length;
                    for (int i = 0; i < a[0].length; i++) {
                        int d = (a[0][i] & 0xff) - (b[0][i] & 0xff);
                        if (d != 0) return d;
                    }
                    return 0;
                }
            });
            head(o, 5, entries.size());
            for (byte[][] e : entries) { o.write(e[0], 0, e[0].length); o.write(e[1], 0, e[1].length); }
        } else if (x == null) {
            o.write(0xf6);
        } else throw new IllegalArgumentException("cbor: " + x.getClass());
    }
}
