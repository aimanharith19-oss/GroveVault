package org.grove.vault;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.view.View;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Chrome-based browsers (Chrome, Vivaldi, Brave, Edge, Opera) stopped supporting the old "compatibility" autofill in
 * 2025: they only fill from Grove Vault when "Autofill using another service" is switched on in the browser itself.
 * This shows each installed one, whether it's on, and opens the browser's setting.
 */
public final class BrowserSetup {
    private BrowserSetup() {}

    static final String[][] CHROMIUM = {
            {"com.android.chrome", "Chrome"}, {"com.chrome.beta", "Chrome Beta"}, {"com.vivaldi.browser", "Vivaldi"},
            {"com.vivaldi.browser.snapshot", "Vivaldi Snapshot"}, {"com.brave.browser", "Brave"}, {"com.microsoft.emmx", "Edge"},
            {"com.opera.browser", "Opera"}};

    static boolean installed(Activity a, String pkg) {
        try { a.getPackageManager().getPackageInfo(pkg, 0); return true; } catch (Exception e) { return false; }
    }

    /** 1 = on, 0 = off, -1 = unknown (older browser version). */
    static int state(Activity a, String pkg) {
        Cursor cur = null;
        try {
            Uri u = new Uri.Builder().scheme("content").authority(pkg + ".AutofillThirdPartyModeContentProvider").path("autofill_third_party_mode").build();
            cur = a.getContentResolver().query(u, new String[]{"autofill_third_party_state"}, null, null, null);
            if (cur == null || !cur.moveToFirst()) return -1;
            return cur.getInt(0) == 1 ? 1 : 0;
        } catch (Exception e) {
            return -1;
        } finally {
            if (cur != null) cur.close();
        }
    }

    static void open(Activity a, String pkg, String name) {
        Intent i = new Intent(Intent.ACTION_APPLICATION_PREFERENCES);
        i.addCategory(Intent.CATEGORY_DEFAULT);
        i.addCategory(Intent.CATEGORY_APP_BROWSER);
        i.addCategory(Intent.CATEGORY_PREFERENCE);
        i.setPackage(pkg);
        try {
            a.startActivity(i);
            Ui.toast(a, "Choose “Autofill using another service”");
        } catch (Exception e) {
            Intent l = a.getPackageManager().getLaunchIntentForPackage(pkg);
            if (l != null) a.startActivity(l);
            Ui.toast(a, "In " + name + ": Settings → Autofill services → Autofill using another service");
        }
    }

    /** Rows for the Autofill settings page. Returns how many Chrome-based browsers still have it off. */
    public static int addRows(final Activity a, LinearLayout c) {
        int off = 0;
        for (final String[] b : CHROMIUM) {
            if (!installed(a, b[0])) continue;
            int st = state(a, b[0]);
            if (st != 1) off++;
            c.addView(Ui.row(a, b[1] + (st == 1 ? "  ✓" : ""), st == 1 ? "Uses Grove Vault for autofill"
                    : st == 0 ? "Off: tap, then choose “Autofill using another service”" : "Tap and choose “Autofill using another service” (if your version has it)",
                    new View.OnClickListener() {
                        public void onClick(View v) { open(a, b[0], b[1]); }
                    }));
        }
        final Map<String, String> mine = Trust.userBrowsers(a);
        for (final String pkg : new ArrayList<String>(mine.keySet())) {
            c.addView(Ui.row(a, CardActivity.appName(a, pkg) + "  (trusted browser)", "You trusted it to show websites. Tap to stop trusting it", new View.OnClickListener() {
                public void onClick(View v) {
                    Ui.confirm(a, "Stop trusting?", "Grove Vault will no longer match websites in " + CardActivity.appName(a, pkg) + ".", "Stop", new Runnable() {
                        public void run() { Trust.setUserBrowser(a, pkg, "", false); a.recreate(); }
                    });
                }
            }));
        }
        return off;
    }
}
