package org.grove.vault;

import android.Manifest;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import org.grove.vault.core.Cable;
import org.grove.vault.core.Card;
import org.grove.vault.core.Field;
import org.grove.vault.core.Passkey;
import org.grove.vault.core.Ws;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * "Passkey QR code": when a computer shows a QR code to create a passkey or sign in with a phone, scan it here and
 * Grove Vault does the rest itself (FIDO hybrid / caBLE v2 — see core/Cable): it proves it's near the computer with
 * a Bluetooth advert, meets the computer through the tunnel server, and answers with a passkey from the vault.
 * Works without Android's own QR passkey support.
 */
public class HybridActivity extends BaseActivity {
    private static final int REQ_PERM = 51, REQ_IMAGE = 52, REQ_BT = 53;
    // computers look for the phone's advert under either of these (FIDO's and Google's caBLE ids)
    private static final ParcelUuid FIDO_UUID = ParcelUuid.fromString("0000fff9-0000-1000-8000-00805f9b34fb");
    private static final ParcelUuid GOOGLE_UUID = ParcelUuid.fromString("0000fde2-0000-1000-8000-00805f9b34fb");
    private final List<AdvertiseCallback> adverts = new ArrayList<AdvertiseCallback>();
    private volatile boolean advertising;
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView status;
    private FrameLayout cameraBox;
    @SuppressWarnings("deprecation")
    private android.hardware.Camera camera;
    private volatile boolean decoding, scanning;
    private Cable.Qr pendingQr;
    private volatile Ws ws;
    private BluetoothLeAdvertiser advertiser;
    private volatile boolean finished;

    @Override
    protected void render() {
        if (status != null) return;
        LinearLayout root = Ui.screen(this);
        root.addView(Ui.topBar(this, "Passkey QR code", true));
        TextView intro = Ui.text(this, "On your computer, choose to use a phone for the passkey (\"Use a phone or tablet\"), then scan the QR code it shows. Bluetooth must be on, on both devices.", 14, Ui.SUB, false);
        intro.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), Ui.dp(this, 12));
        root.addView(intro);
        cameraBox = new FrameLayout(this);
        cameraBox.setBackground(Ui.round(0xFF000000, Ui.dp(this, Ui.R_CARD)));
        cameraBox.setClipToOutline(true);
        root.addView(cameraBox, Ui.margins(this, Ui.MATCH, Ui.dp(this, 300), 16, 0, 16, 12));
        status = Ui.text(this, "", 15, Ui.TEXT, false);
        status.setGravity(Gravity.CENTER);
        status.setPadding(Ui.dp(this, 20), Ui.dp(this, 4), Ui.dp(this, 20), Ui.dp(this, 12));
        root.addView(status);
        LinearLayout btns = Ui.horizontal(this);
        btns.setGravity(Gravity.CENTER);
        btns.addView(Ui.flatButton(this, "Screenshot", new View.OnClickListener() {
            public void onClick(View v) {
                Session.pickerStarted();
                startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), REQ_IMAGE);
            }
        }));
        View gap = new View(this);
        btns.addView(gap, Ui.lp(Ui.dp(this, 12), 1));
        btns.addView(Ui.flatButton(this, "Paste link", new View.OnClickListener() {
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                CharSequence t = cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0 ? cm.getPrimaryClip().getItemAt(0).coerceToText(HybridActivity.this) : null;
                got(t == null ? null : t.toString());
            }
        }));
        root.addView(btns);

        Intent in = getIntent();
        if (in != null && in.getData() != null && "fido".equalsIgnoreCase(in.getData().getScheme())) got(in.getDataString());
        else startCamera();
    }

    // ------------------------------------------------------------------ scanning

    private boolean has(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    @SuppressWarnings("deprecation")
    private void startCamera() {
        if (!has(Manifest.permission.CAMERA)) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERM);
            return;
        }
        status.setText("Point the camera at the QR code");
        final SurfaceView sv = new SurfaceView(this);
        cameraBox.removeAllViews();
        cameraBox.addView(sv, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder h) {
                try {
                    camera = android.hardware.Camera.open();
                    android.hardware.Camera.Parameters p = camera.getParameters();
                    if (p.getSupportedFocusModes().contains(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                        p.setFocusMode(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                    android.hardware.Camera.Size best = null;
                    for (android.hardware.Camera.Size s : p.getSupportedPreviewSizes())
                        if (s.width <= 1920 && (best == null || s.width * s.height > best.width * best.height)) best = s;
                    if (best != null) p.setPreviewSize(best.width, best.height);
                    camera.setParameters(p);
                    camera.setDisplayOrientation(90);
                    camera.setPreviewDisplay(h);
                    scanning = true;
                    camera.setPreviewCallback(new android.hardware.Camera.PreviewCallback() {
                        public void onPreviewFrame(final byte[] data, android.hardware.Camera c) {
                            if (!scanning || decoding) return;
                            decoding = true;
                            final android.hardware.Camera.Size s = c.getParameters().getPreviewSize();
                            new Thread(new Runnable() {
                                public void run() {
                                    String text = decode(new PlanarYUVLuminanceSource(data, s.width, s.height, 0, 0, s.width, s.height, false));
                                    decoding = false;
                                    if (text != null && scanning) {
                                        scanning = false;
                                        final String t = text;
                                        main.post(new Runnable() { public void run() { got(t); } });
                                    }
                                }
                            }).start();
                        }
                    });
                    camera.startPreview();
                } catch (Exception e) {
                    status.setText("Camera unavailable. Use a screenshot of the QR code instead.");
                }
            }
            public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}
            public void surfaceDestroyed(SurfaceHolder h) { stopCamera(); }
        });
    }

    @SuppressWarnings("deprecation")
    private void stopCamera() {
        scanning = false;
        if (camera != null) {
            try { camera.setPreviewCallback(null); camera.stopPreview(); camera.release(); } catch (Exception ignored) {}
            camera = null;
        }
    }

    static String decode(LuminanceSource src) {
        Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, java.util.Collections.singletonList(BarcodeFormat.QR_CODE));
        try {
            Result r = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(src)), hints);
            return r.getText();
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_IMAGE && res == RESULT_OK && data != null && data.getData() != null) {
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 1;
                Bitmap b = BitmapFactory.decodeStream(getContentResolver().openInputStream(data.getData()), null, o);
                int[] px = new int[b.getWidth() * b.getHeight()];
                b.getPixels(px, 0, b.getWidth(), 0, 0, b.getWidth(), b.getHeight());
                String t = decode(new RGBLuminanceSource(b.getWidth(), b.getHeight(), px));
                if (t == null) Ui.toast(this, "No QR code found in that picture");
                else { stopCamera(); got(t); }
            } catch (Exception e) {
                Ui.toast(this, "Couldn't read that picture");
            }
        } else if (req == REQ_BT) {
            if (pendingQr != null) start(pendingQr);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_PERM) return;
        if (pendingQr != null) start(pendingQr);
        else if (has(Manifest.permission.CAMERA)) startCamera();
        else status.setText("Camera permission is off. Use a screenshot or paste the link instead.");
    }

    // ------------------------------------------------------------------ session

    private void got(String text) {
        Cable.Qr q = Cable.parseQr(text);
        if (q == null) {
            Ui.toast(this, "That isn't a passkey QR code");
            if (camera == null && has(Manifest.permission.CAMERA)) startCamera();
            else scanning = true;
            return;
        }
        stopCamera();
        cameraBox.setVisibility(View.GONE);
        start(q);
    }

    private void start(final Cable.Qr q) {
        pendingQr = q;
        if (Build.VERSION.SDK_INT >= 31 && (!has(Manifest.permission.BLUETOOTH_ADVERTISE) || !has(Manifest.permission.BLUETOOTH_CONNECT))) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT}, REQ_PERM);
            return;
        }
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        if (ad == null) { fail("This phone has no Bluetooth"); return; }
        if (!ad.isEnabled()) {
            status.setText("Turn on Bluetooth to continue");
            try { startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT); } catch (Exception e) { fail("Turn on Bluetooth, then scan again"); }
            return;
        }
        advertiser = ad.getBluetoothLeAdvertiser();
        if (advertiser == null) { fail("This phone can't send the Bluetooth signal the computer needs"); return; }
        pendingQr = null;
        status.setText(q.create() ? "Connecting to create a passkey…" : "Connecting to sign in…");
        new Thread(new Runnable() {
            public void run() { session(q); }
        }, "grove-hybrid").start();
    }

    private void say(final String s) {
        main.post(new Runnable() { public void run() { if (status != null) status.setText(s); } });
    }

    private void fail(final String s) {
        main.post(new Runnable() {
            public void run() {
                stopAdvert();
                if (finished) return;
                finished = true;
                status.setText(s);
                status.setTextColor(Ui.DANGER);
            }
        });
    }

    private void session(Cable.Qr q) {
        // The tunnel server drops a waiting phone after ~30 s. The computer keeps its QR valid for a few minutes,
        // so start a fresh tunnel + Bluetooth advert a few times before giving up.
        Boolean r = once(q, 1);
        if (r == null && !finished) fail("Your computer didn't connect.\n\nCheck Bluetooth is on on the computer (Settings → Bluetooth & devices), keep the phone close to it, and scan a new QR code.");
    }

    /** One attempt. null = nobody connected in time (try again); TRUE/FALSE = connected and finished. */
    private Boolean once(Cable.Qr q, int attempt) {
        try {
            byte[] tunnelId = Cable.derive(q.secret, new byte[0], Cable.TUNNEL_ID, 16);
            byte[] eidKey = Cable.derive(q.secret, new byte[0], Cable.EID_KEY, 64);
            ws = Ws.connect(Cable.DOMAINS[0], "/cable/new/" + hex(tunnelId), "fido.cable", null, null);
            String routing = ws.headers.get("x-cable-routing-id");
            if (routing == null || routing.length() != 6) throw new IllegalStateException("The tunnel server didn't answer properly");
            byte[] nonce = new byte[10];
            new SecureRandom().nextBytes(nonce);
            byte[] eid = Cable.eid(nonce, unhex(routing), 0);
            final byte[] advert = Cable.advert(eid, eidKey);
            byte[] psk = Cable.derive(q.secret, eid, Cable.PSK, 32);
            main.post(new Runnable() { public void run() { startAdvert(advert); } });
            say("Starting Bluetooth signal…");
            byte[] first;
            try {
                first = ws.receive();
            } catch (java.io.IOException e) {
                first = null; // the server gave up waiting
            }
            if (first == null) {
                ws.close();
                main.post(new Runnable() { public void run() { stopAdvert(); } });
                Thread.sleep(500);
                return null;
            }
            Cable.Handshake hs = Cable.respond(psk, q.peerIdentity, first);
            ws.send(hs.response);
            ws.send(hs.crypter.encrypt(Cable.postHandshake()));
            main.post(new Runnable() { public void run() { stopAdvert(); } });
            say("Connected");
            while (true) {
                byte[] m = ws.receive();
                if (m == null) break;
                byte[] p = hs.crypter.decrypt(m);
                if (p.length == 0 || p[0] == Cable.MSG_SHUTDOWN) break;
                if (p[0] != Cable.MSG_CTAP || p.length < 2) continue;
                byte[] body = java.util.Arrays.copyOfRange(p, 2, p.length);
                byte[] reply;
                switch (p[1]) {
                    case Cable.CMD_GET_INFO: reply = Cable.reply(Cable.OK, Cable.getInfo()); break;
                    case Cable.CMD_MAKE_CREDENTIAL: reply = makeCredential(body); break;
                    case Cable.CMD_GET_ASSERTION: reply = getAssertion(body); break;
                    default: reply = Cable.reply(0x01, null); // invalid command
                }
                ws.send(hs.crypter.encrypt(reply));
                if (reply[1] == Cable.OK && p[1] != Cable.CMD_GET_INFO) say("Done ✓ You can close this.");
            }
            ws.close();
            main.post(new Runnable() {
                public void run() {
                    if (!finished) { finished = true; if (!status.getText().toString().startsWith("Done")) status.setText("Finished"); }
                }
            });
            return Boolean.TRUE;
        } catch (Exception e) {
            if (ws != null) ws.close();
            String m = e.getMessage();
            if (e instanceof java.io.IOException) m = "The connection dropped (" + (m == null ? "network" : m) + "). Scan a new QR code to try again.";
            fail(m == null ? "Connection failed" : m);
            return Boolean.FALSE;
        }
    }

    private void startAdvert(byte[] advert) {
        if (advertiser == null) return;
        stopAdvert();
        AdvertiseSettings st = new AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).setConnectable(false).setTimeout(0).build();
        final int[] failed = {0};
        for (ParcelUuid u : new ParcelUuid[]{FIDO_UUID, GOOGLE_UUID}) {
            // the UUID is listed as well as carrying the data: computers (Windows too) filter their Bluetooth scan on it
            AdvertiseData d = new AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
                    .addServiceUuid(u).addServiceData(u, advert).build();
            AdvertiseCallback cb = new AdvertiseCallback() {
                @Override
                public void onStartSuccess(AdvertiseSettings in) {
                    advertising = true;
                    say("Bluetooth signal on ✓\nWaiting for your computer to connect… Keep the phone near it.");
                }

                @Override
                public void onStartFailure(int code) {
                    // one of the two may fail on phones that allow only one advert at a time; that's fine
                    if (++failed[0] == 2 && !advertising) fail("Bluetooth signal couldn't start (error " + code + "). Turn Bluetooth off and on, then try again.");
                }
            };
            try {
                advertiser.startAdvertising(st, d, cb);
                adverts.add(cb);
            } catch (SecurityException e) {
                fail("Bluetooth permission is off");
                return;
            }
        }
    }

    private void stopAdvert() {
        for (AdvertiseCallback cb : adverts) try { if (advertiser != null) advertiser.stopAdvertising(cb); } catch (Exception ignored) {}
        adverts.clear();
        advertising = false;
    }

    // ------------------------------------------------------------------ CTAP: create / sign in

    private interface Ask { void ask(Ui.Cb<Object> done); }

    /** Runs a question on the UI thread and waits (on the session thread) for the answer; null = cancelled. */
    private Object askUser(final Ask a) throws InterruptedException {
        final Object[] out = new Object[1];
        final CountDownLatch l = new CountDownLatch(1);
        main.post(new Runnable() {
            public void run() {
                a.ask(new Ui.Cb<Object>() {
                    public void on(Object o) { out[0] = o; l.countDown(); }
                });
            }
        });
        if (!l.await(3, TimeUnit.MINUTES)) return null;
        return out[0];
    }

    private void verify(String title, final Ui.Cb<Object> done, final Object value) {
        if (Build.VERSION.SDK_INT >= 30) {
            int auth = android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG | android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL;
            android.hardware.biometrics.BiometricManager bm = getSystemService(android.hardware.biometrics.BiometricManager.class);
            if (bm != null && bm.canAuthenticate(auth) == android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS) {
                new android.hardware.biometrics.BiometricPrompt.Builder(this).setTitle(title).setSubtitle("Grove Vault").setAllowedAuthenticators(auth).build()
                        .authenticate(new android.os.CancellationSignal(), getMainExecutor(), new android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                            @Override
                            public void onAuthenticationSucceeded(android.hardware.biometrics.BiometricPrompt.AuthenticationResult r) { done.on(value); }

                            @Override
                            public void onAuthenticationError(int code, CharSequence msg) { done.on(null); }
                        });
                return;
            }
        }
        done.on(value); // the vault is unlocked already
    }

    @SuppressWarnings("unchecked")
    private byte[] makeCredential(byte[] body) throws Exception {
        Map<Object, Object> m;
        try { m = (Map<Object, Object>) Cable.cborDecode(body); } catch (Exception e) { return Cable.reply(Cable.ERR_INVALID_CBOR, null); }
        final byte[] cdh = (byte[]) m.get(1L);
        Map<Object, Object> rp = (Map<Object, Object>) m.get(2L), user = (Map<Object, Object>) m.get(3L);
        if (cdh == null || rp == null || user == null || !(rp.get("id") instanceof String)) return Cable.reply(Cable.ERR_INVALID_CBOR, null);
        boolean es256 = false;
        if (m.get(4L) instanceof List) for (Object o : (List<Object>) m.get(4L))
            if (o instanceof Map && Long.valueOf(-7).equals(((Map<Object, Object>) o).get("alg"))) es256 = true;
        if (!es256) return Cable.reply(Cable.ERR_UNSUPPORTED_ALGORITHM, null);
        final String rpId = (String) rp.get("id");
        final byte[] userId = user.get("id") instanceof byte[] ? (byte[]) user.get("id") : new byte[0];
        final String userName = user.get("name") instanceof String ? (String) user.get("name") : "";
        final String displayName = user.get("displayName") instanceof String ? (String) user.get("displayName") : userName;
        if (m.get(5L) instanceof List) for (Object o : (List<Object>) m.get(5L)) {
            if (!(o instanceof Map) || !(((Map<Object, Object>) o).get("id") instanceof byte[])) continue;
            byte[] id = (byte[]) ((Map<Object, Object>) o).get("id");
            for (Card c : Session.vault().activeCards()) for (Passkey p : c.passkeys())
                if (java.util.Arrays.equals(p.credentialId, id)) return Cable.reply(Cable.ERR_CREDENTIAL_EXCLUDED, null);
        }
        say("Your computer wants to save a passkey for " + rpId);
        // where to save: an existing login for this site/username, or a new card
        final List<Card> cands = new ArrayList<Card>();
        String site = Card.baseDomain(rpId);
        for (Card c : Session.vault().activeCards()) {
            if (c.template) continue;
            boolean siteMatch = false;
            for (Field f : c.fields) if (Field.WEBSITE.equals(f.type) && f.value.length() > 0 && Card.baseDomain(Card.domainOf(f.value)).equalsIgnoreCase(site)) siteMatch = true;
            boolean userMatch = userName.length() > 0 && c.login().trim().equalsIgnoreCase(userName.trim());
            if (siteMatch || (userMatch && c.password().length() > 0)) cands.add(c);
        }
        Object pick = askUser(new Ask() {
            public void ask(final Ui.Cb<Object> done) {
                String[] items = new String[cands.size() + 1];
                for (int i = 0; i < cands.size(); i++) items[i] = "Add to “" + cands.get(i).title + "”" + (cands.get(i).login().length() > 0 ? " (" + cands.get(i).login() + ")" : "");
                items[cands.size()] = "New card “" + rpId + "”";
                AlertDialog d = Ui.dialog(HybridActivity.this, "Save passkey for " + rpId + (userName.length() > 0 ? " · " + userName : ""))
                        .setItems(items, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface di, final int w) {
                                verify("Create passkey for " + rpId, done, Integer.valueOf(w));
                            }
                        }).setNegativeButton("Cancel", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface di, int w) { done.on(null); }
                        }).create();
                d.setOnCancelListener(new DialogInterface.OnCancelListener() {
                    public void onCancel(DialogInterface di) { done.on(null); }
                });
                d.show();
            }
        });
        if (pick == null) { say("Cancelled"); return Cable.reply(Cable.ERR_OPERATION_DENIED, null); }
        final int w = (Integer) pick;
        final Passkey p = Passkey.generate(rpId, userName, displayName, userId);
        Object saved = askUser(new Ask() {
            public void ask(Ui.Cb<Object> done) {
                Card target = w < cands.size() ? cands.get(w) : null;
                if (target == null) {
                    target = new Card();
                    target.title = rpId;
                    target.icon = "web";
                    target.color = Math.abs(rpId.hashCode()) % Ui.CARD_COLORS.length;
                    target.fields.add(new Field("Login", userName.contains("@") ? Field.EMAIL : Field.LOGIN, userName));
                    target.fields.add(new Field("Website", Field.WEBSITE, "https://" + rpId));
                    Session.vault().cards.add(target);
                }
                for (java.util.Iterator<Field> it = target.fields.iterator(); it.hasNext(); ) {
                    Field f = it.next();
                    if (!Field.PASSKEY.equals(f.type)) continue;
                    Passkey old = Passkey.decode(f.value);
                    if (old != null && old.rpId.equalsIgnoreCase(rpId) && old.userName.equalsIgnoreCase(userName)) it.remove();
                }
                target.fields.add(p.toField());
                target.modified = System.currentTimeMillis();
                done.on(Session.saveOrToast(HybridActivity.this) ? Boolean.TRUE : null);
            }
        });
        if (saved == null) return Cable.reply(Cable.ERR_OPERATION_DENIED, null);
        return Cable.reply(Cable.OK, p.ctapMakeCredentialResponse());
    }

    @SuppressWarnings("unchecked")
    private byte[] getAssertion(byte[] body) throws Exception {
        Map<Object, Object> m;
        try { m = (Map<Object, Object>) Cable.cborDecode(body); } catch (Exception e) { return Cable.reply(Cable.ERR_INVALID_CBOR, null); }
        if (!(m.get(1L) instanceof String) || !(m.get(2L) instanceof byte[])) return Cable.reply(Cable.ERR_INVALID_CBOR, null);
        final String rpId = (String) m.get(1L);
        final byte[] cdh = (byte[]) m.get(2L);
        List<byte[]> allow = null;
        if (m.get(3L) instanceof List) {
            allow = new ArrayList<byte[]>();
            for (Object o : (List<Object>) m.get(3L))
                if (o instanceof Map && ((Map<Object, Object>) o).get("id") instanceof byte[]) allow.add((byte[]) ((Map<Object, Object>) o).get("id"));
        }
        final List<Passkey> found = new ArrayList<Passkey>();
        final List<Card> owners = new ArrayList<Card>();
        for (Card c : Session.vault().activeCards()) for (Passkey p : c.passkeys()) {
            if (!p.rpId.equalsIgnoreCase(rpId)) continue;
            boolean ok = allow == null || allow.isEmpty();
            if (!ok) for (byte[] id : allow) if (java.util.Arrays.equals(id, p.credentialId)) ok = true;
            if (ok) { found.add(p); owners.add(c); }
        }
        if (found.isEmpty()) { say("No passkey for " + rpId + " in Grove Vault"); return Cable.reply(Cable.ERR_NO_CREDENTIALS, null); }
        say("Your computer wants to sign in to " + rpId);
        Object pick = askUser(new Ask() {
            public void ask(final Ui.Cb<Object> done) {
                String[] items = new String[found.size()];
                for (int i = 0; i < found.size(); i++) items[i] = owners.get(i).title + (found.get(i).userName.length() > 0 ? " (" + found.get(i).userName + ")" : "");
                AlertDialog d = Ui.dialog(HybridActivity.this, "Sign in to " + rpId + " on your computer?")
                        .setItems(items, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface di, int w) { verify("Sign in to " + rpId, done, Integer.valueOf(w)); }
                        }).setNegativeButton("Cancel", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface di, int w) { done.on(null); }
                        }).create();
                d.setOnCancelListener(new DialogInterface.OnCancelListener() {
                    public void onCancel(DialogInterface di) { done.on(null); }
                });
                d.show();
            }
        });
        if (pick == null) { say("Cancelled"); return Cable.reply(Cable.ERR_OPERATION_DENIED, null); }
        Usage.record(this, owners.get((Integer) pick).id);
        return Cable.reply(Cable.OK, found.get((Integer) pick).ctapGetAssertionResponse(cdh));
    }

    // ------------------------------------------------------------------

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02X", x));
        return s.toString();
    }

    static byte[] unhex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (isFinishing()) cleanup();
    }

    @Override
    protected void onDestroy() {
        cleanup();
        super.onDestroy();
    }

    private void cleanup() {
        stopCamera();
        stopAdvert();
        if (ws != null) ws.close();
    }
}
