import org.grove.vault.core.*;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.util.*;

/** Checks the passkey QR (hybrid) protocol: digit codec, QR parsing, Noise handshake both ways, CTAP replies,
 *  and (with "live") a real round trip through Google's tunnel server cable.ua5v.com. */
public class CableTest {
    static void check(boolean b, String m) { if (!b) throw new AssertionError(m); System.out.println("ok  " + m); }

    public static void main(String[] a) throws Exception {
        check(Cable.bytesToDigits(new byte[]{0x61, 0x62, (byte) 0xff}).equals("16736865"), "digit codec test vector");
        byte[] rt = new byte[40]; new Random(1).nextBytes(rt);
        check(Arrays.equals(Cable.digitsToBytes(Cable.bytesToDigits(rt)), rt), "digit codec round trip");

        // a desktop identity and a QR code like Chrome's
        KeyPair desk = Cable.newKey();
        byte[] deskPub = Cable.x962(((ECPublicKey) desk.getPublic()).getW());
        byte[] comp = new byte[33]; comp[0] = (byte) (2 + (deskPub[64] & 1)); System.arraycopy(deskPub, 1, comp, 1, 32);
        byte[] secret = new byte[16]; new SecureRandom().nextBytes(secret);
        Map<Object, Object> qm = new LinkedHashMap<Object, Object>();
        qm.put(0L, comp); qm.put(1L, secret); qm.put(2L, 2L); qm.put(3L, System.currentTimeMillis() / 1000); qm.put(4L, false); qm.put(5L, "mc");
        String qr = "FIDO:/" + Cable.bytesToDigits(Cable.cborEncode(qm));
        Cable.Qr q = Cable.parseQr(qr);
        check(q != null && Arrays.equals(q.peerIdentity, deskPub) && Arrays.equals(q.secret, secret) && q.create(), "QR parsed (point decompressed)");

        // advert decrypts back
        byte[] eidKey = Cable.derive(secret, new byte[0], Cable.EID_KEY, 64);
        byte[] nonce = new byte[10]; new SecureRandom().nextBytes(nonce);
        byte[] eid = Cable.eid(nonce, new byte[]{1, 2, 3}, 0);
        byte[] adv = Cable.advert(eid, eidKey);
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding");
        c.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(Arrays.copyOf(eidKey, 32), "AES"));
        check(adv.length == 20 && Arrays.equals(c.doFinal(Arrays.copyOf(adv, 16)), eid), "BLE advert encrypts the EID");

        byte[] psk = Cable.derive(secret, eid, Cable.PSK, 32);
        Cable.Initiator ini = new Cable.Initiator(desk, psk);
        Cable.Handshake hs = Cable.respond(psk, q.peerIdentity, ini.first());
        Cable.Crypter dc = ini.finish(hs.response);
        Map<?, ?> post = (Map<?, ?>) Cable.cborDecode(dc.decrypt(hs.crypter.encrypt(Cable.postHandshake())));
        Map<?, ?> info = (Map<?, ?>) Cable.cborDecode((byte[]) post.get(1L));
        check(((List<?>) info.get(1L)).contains("FIDO_2_0"), "handshake both ways + getInfo readable by the desktop");
        byte[] back = hs.crypter.decrypt(dc.encrypt(new byte[]{1, 4}));
        check(back.length == 2 && back[1] == 4, "desktop → phone message");
        boolean wrong = false;
        try { Cable.respond(Cable.derive(new byte[16], eid, Cable.PSK, 32), q.peerIdentity, new Cable.Initiator(desk, psk).first()); } catch (Exception e) { wrong = true; }
        check(wrong, "wrong secret is refused");

        // CTAP replies verify like a browser would
        Passkey pk = Passkey.generate("example.com", "harith", "Harith", new byte[]{9, 9});
        byte[] cdh = Passkey.sha256("client".getBytes());
        Map<?, ?> ga = (Map<?, ?>) Cable.cborDecode(pk.ctapGetAssertionResponse(cdh));
        byte[] ad = (byte[]) ga.get(2L), sig = (byte[]) ga.get(3L);
        Map<?, ?> mc = (Map<?, ?>) Cable.cborDecode(pk.ctapMakeCredentialResponse());
        byte[] mad = (byte[]) mc.get(2L);
        int cl = ((mad[53] & 0xff) << 8) | (mad[54] & 0xff);
        Map<?, ?> cose = (Map<?, ?>) Cable.cborDecode(Arrays.copyOfRange(mad, 55 + cl, mad.length));
        byte[] x = (byte[]) cose.get(-2L), y = (byte[]) cose.get(-3L);
        byte[] pub = new byte[65]; pub[0] = 4; System.arraycopy(x, 0, pub, 1, 32); System.arraycopy(y, 0, pub, 33, 32);
        java.security.spec.ECPoint pt = new java.security.spec.ECPoint(new java.math.BigInteger(1, x), new java.math.BigInteger(1, y));
        PublicKey pkey = KeyFactory.getInstance("EC").generatePublic(new java.security.spec.ECPublicKeySpec(pt, ((ECPublicKey) desk.getPublic()).getParams()));
        Signature s = Signature.getInstance("SHA256withECDSA"); s.initVerify(pkey); s.update(ad); s.update(cdh);
        check("none".equals(mc.get(1L)) && s.verify(sig), "makeCredential key verifies the getAssertion signature");

        if (a.length > 0 && a[0].equals("live")) live(a.length > 1 ? a[1] : null, secret, desk, q, pk);
        System.out.println("CableTest: all passed");
    }

    /** Phone and desktop both talk through cable.ua5v.com, like a real sign-in. */
    static void live(String proxy, byte[] secret, final KeyPair desk, final Cable.Qr q, Passkey pk) throws Exception {
        javax.net.ssl.SSLSocketFactory f = proxyTrust();
        byte[] tunnelId = Cable.derive(secret, new byte[0], Cable.TUNNEL_ID, 16);
        String tid = hex(tunnelId).toUpperCase();
        final Ws phone = Ws.connect("cable.ua5v.com", "/cable/new/" + tid, "fido.cable", f, proxy);
        String routing = phone.headers.get("x-cable-routing-id");
        check(routing != null && routing.length() == 6, "tunnel server gave routing id " + routing);
        byte[] nonce = new byte[10]; new SecureRandom().nextBytes(nonce);
        final byte[] eid = Cable.eid(nonce, unhex(routing), 0);
        final byte[] psk = Cable.derive(secret, eid, Cable.PSK, 32);
        Ws desktop = Ws.connect("cable.ua5v.com", "/cable/connect/" + routing.toUpperCase() + "/" + tid, "fido.cable", f, proxy);
        Cable.Initiator ini = new Cable.Initiator(desk, psk);
        desktop.send(ini.first());
        Cable.Handshake hs = Cable.respond(psk, q.peerIdentity, phone.receive());
        phone.send(hs.response);
        phone.send(hs.crypter.encrypt(Cable.postHandshake()));
        Cable.Crypter dc = ini.finish(desktop.receive());
        Map<?, ?> post = (Map<?, ?>) Cable.cborDecode(dc.decrypt(desktop.receive()));
        check(post.containsKey(1L), "live: handshake + getInfo through the real tunnel");
        Map<Object, Object> req = new LinkedHashMap<Object, Object>();
        req.put(1L, "example.com"); req.put(2L, Passkey.sha256("c".getBytes()));
        byte[] body = Cable.cborEncode(req), frame = new byte[body.length + 2];
        frame[0] = 1; frame[1] = 2; System.arraycopy(body, 0, frame, 2, body.length);
        desktop.send(dc.encrypt(frame));
        byte[] got = hs.crypter.decrypt(phone.receive());
        check(got[0] == 1 && got[1] == 2, "live: phone received a sign-in request");
        phone.send(hs.crypter.encrypt(Cable.reply(Cable.OK, pk.ctapGetAssertionResponse((byte[]) ((Map<?, ?>) Cable.cborDecode(Arrays.copyOfRange(got, 2, got.length))).get(2L)))));
        byte[] r = dc.decrypt(desktop.receive());
        check(r[0] == 1 && r[1] == 0 && ((Map<?, ?>) Cable.cborDecode(Arrays.copyOfRange(r, 2, r.length))).containsKey(3L), "live: desktop got the signed answer");
        phone.close();
        desktop.close();
    }

    static javax.net.ssl.SSLSocketFactory proxyTrust() throws Exception {
        String bundle = System.getProperty("user.home") + "/.ccr/ca-bundle.crt";
        if (!new java.io.File(bundle).exists()) return null;
        java.security.KeyStore ks = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        ks.load(null, null);
        int i = 0;
        for (java.security.cert.Certificate cert : java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(new java.io.FileInputStream(bundle)))
            ks.setCertificateEntry("c" + i++, cert);
        javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx.getSocketFactory();
    }

    static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format("%02x", x)); return s.toString(); }
    static byte[] unhex(String h) { byte[] b = new byte[h.length() / 2]; for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16); return b; }
}
