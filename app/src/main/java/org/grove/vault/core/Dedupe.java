package org.grove.vault.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Finds logins that are really the same account (same username and same password, e.g. one card per website of a
 * single sign-on) and combines them into one card. Passkey-only cards (created before they could be attached to a
 * login) join the login with the same username on the same site.
 */
public final class Dedupe {
    private Dedupe() {}

    static String norm(String s) { return s == null ? "" : s.trim().toLowerCase(Locale.ROOT); }

    /**
     * Groups of 2+ cards that are the same thing; the first card of each group is the one that will be kept.
     * Same thing = (a) same username and password, (b) same username on the same site (an old copy with an older
     * password, or a passkey saved on its own card), or (c) an exact copy (same title and same contents, e.g. a note
     * or bank card imported twice).
     */
    public static List<List<Card>> groups(Vault v) {
        final List<Card> cs = new ArrayList<Card>();
        for (Card c : v.activeCards()) if (!c.template) cs.add(c);
        int n = cs.size();
        final int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        Map<String, Integer> seen = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < n; i++) {
            Card c = cs.get(i);
            String user = norm(c.login());
            java.util.List<String> keys = new ArrayList<String>();
            if (c.password().length() > 0) keys.add("p\u0000" + user + "\u0000" + c.password());
            if (user.length() > 0) {
                for (Field f : c.fields)
                    if (Field.WEBSITE.equals(f.type) && f.value.length() > 0) keys.add("s\u0000" + user + "\u0000" + Card.baseDomain(Card.domainOf(f.value)));
                for (String a : c.apps) keys.add("a\u0000" + user + "\u0000" + a);
                for (Passkey p : c.passkeys()) keys.add("s\u0000" + user + "\u0000" + Card.baseDomain(p.rpId));
            }
            keys.add("x\u0000" + signature(c));
            for (String k : keys) {
                Integer o = seen.get(k);
                if (o == null) seen.put(k, i);
                else union(parent, o, i);
            }
        }
        Map<Integer, List<Card>> by = new LinkedHashMap<Integer, List<Card>>();
        for (int i = 0; i < n; i++) {
            int r = find(parent, i);
            List<Card> g = by.get(r);
            if (g == null) by.put(r, g = new ArrayList<Card>());
            g.add(cs.get(i));
        }
        List<List<Card>> out = new ArrayList<List<Card>>();
        for (List<Card> g : by.values()) {
            if (g.size() < 2) continue;
            Card keep = g.get(0);
            for (Card c : g) if (better(c, keep)) keep = c;
            g.remove(keep);
            g.add(0, keep);
            out.add(g);
        }
        return out;
    }

    /** Title + every filled-in field value, for spotting exact copies. */
    static String signature(Card c) {
        List<String> vals = new ArrayList<String>();
        for (Field f : c.fields) if (f.value.trim().length() > 0) vals.add(f.type + "=" + f.value.trim());
        java.util.Collections.sort(vals);
        return norm(c.title) + "|" + c.notes.trim() + "|" + vals;
    }

    private static int find(int[] p, int i) {
        while (p[i] != i) i = p[i] = p[p[i]];
        return i;
    }

    private static void union(int[] p, int a, int b) {
        a = find(p, a);
        b = find(p, b);
        if (a != b) p[b] = a;
    }

    private static boolean better(Card a, Card b) {
        if (a.favorite != b.favorite) return a.favorite;
        boolean ap = a.password().length() > 0, bp = b.password().length() > 0;
        if (ap != bp) return ap;
        if (a.fields.size() != b.fields.size()) return a.fields.size() > b.fields.size();
        return a.modified > b.modified;
    }

    /** Combines group[1..] into group[0]; the others go to the Trash (so it can be undone). Returns the kept card. */
    public static Card merge(List<Card> group) {
        Card keep = group.get(0);
        // the most recently changed password wins; the others are kept in the password's history
        Card newest = null;
        for (Card c : group) if (c.password().length() > 0 && (newest == null || c.modified > newest.modified)) newest = c;
        Field kp = null;
        for (Field f : keep.fields) if (Field.PASSWORD.equals(f.type) && f.value.length() > 0) { kp = f; break; }
        if (newest != null && kp == null) {
            for (Field f : keep.fields) if (Field.PASSWORD.equals(f.type)) { kp = f; break; }
            if (kp == null) keep.fields.add(kp = new Field("Password", Field.PASSWORD, ""));
        }
        if (kp != null) {
            java.util.List<String> older = new ArrayList<String>();
            for (Card c : group) {
                String p = c.password();
                if (p.length() > 0 && newest != null && !p.equals(newest.password()) && !older.contains(p)) older.add(p);
            }
            if (newest != null && !kp.value.equals(newest.password())) kp.value = newest.password();
            for (String p : older) {
                boolean have = false;
                for (Field.HistoryEntry h : kp.history) if (h.value.equals(p)) have = true;
                if (!have) kp.history.add(new Field.HistoryEntry(p, System.currentTimeMillis()));
            }
            while (kp.history.size() > 20) kp.history.remove(kp.history.size() - 1);
        }
        for (int i = 1; i < group.size(); i++) {
            Card o = group.get(i);
            for (Field f : o.fields) {
                if (f.value.length() == 0) continue;
                if (Field.WEBSITE.equals(f.type)) {
                    if (!hasSite(keep, f.value)) keep.fields.add(new Field(nextName(keep, "Website"), Field.WEBSITE, f.value));
                } else if (Field.PASSKEY.equals(f.type) && samePasskey(keep, f.value)) {
                    // the same site + username already has a passkey on the kept card
                } else if (Field.PASSKEY.equals(f.type) || Field.OTP.equals(f.type)) {
                    if (!hasValue(keep, f.type, f.value) && (Field.PASSKEY.equals(f.type) || keep.first(Field.OTP) == null)) keep.fields.add(f.copy());
                } else if (Field.LOGIN.equals(f.type) || Field.EMAIL.equals(f.type) || Field.PASSWORD.equals(f.type)) {
                    if (keep.first(f.type) == null && !hasValue(keep, null, f.value)) keep.fields.add(f.copy());
                } else if (!hasValue(keep, null, f.value)) {
                    keep.fields.add(f.copy());
                }
            }
            String n = o.notes == null ? "" : o.notes.trim();
            if (n.length() > 0 && !keep.notes.contains(n)) keep.notes = keep.notes.trim().length() == 0 ? n : keep.notes.trim() + "\n\n— " + o.title + " —\n" + n;
            keep.labelIds.addAll(o.labelIds);
            keep.apps.addAll(o.apps);
            for (Map.Entry<String, String> e : o.appSigs.entrySet()) if (!keep.appSigs.containsKey(e.getKey())) keep.appSigs.put(e.getKey(), e.getValue());
            keep.attachments.addAll(o.attachments);
            keep.favorite |= o.favorite;
            o.deleted = true;
            o.modified = System.currentTimeMillis();
        }
        keep.modified = System.currentTimeMillis();
        return keep;
    }

    /** An existing login with the same username and the same password (any site), or null. */
    public static Card sameLogin(Vault v, Card incoming) {
        String pw = incoming.password(), user = norm(incoming.login());
        if (pw.length() == 0) return null;
        for (Card c : v.activeCards())
            if (c != incoming && !c.template && !c.id.equals(incoming.id) && c.password().equals(pw) && norm(c.login()).equals(user)) return c;
        return null;
    }

    /** An existing login on the same site with the same username but another password, or null. */
    public static Card sameSiteUser(Vault v, Card incoming) {
        String user = norm(incoming.login());
        if (user.length() == 0) return null;
        java.util.Set<String> sites = new java.util.HashSet<String>();
        for (Field f : incoming.fields) if (Field.WEBSITE.equals(f.type) && f.value.length() > 0) sites.add(Card.baseDomain(Card.domainOf(f.value)));
        for (Card c : v.activeCards()) {
            if (c == incoming || c.template || c.id.equals(incoming.id) || !norm(c.login()).equals(user)) continue;
            boolean appMatch = false;
            for (String a : incoming.apps) if (c.apps.contains(a)) appMatch = true;
            if (appMatch) return c;
            for (Field f : c.fields)
                if (Field.WEBSITE.equals(f.type) && f.value.length() > 0 && sites.contains(Card.baseDomain(Card.domainOf(f.value)))) return c;
        }
        return null;
    }

    /** Puts a new card's sites, apps, labels, notes and extra fields into an existing one; the new card is not kept. */
    public static void absorb(Card existing, Card incoming) {
        List<Card> g = new ArrayList<Card>();
        g.add(existing);
        g.add(incoming);
        merge(g);
    }

    private static boolean samePasskey(Card c, String encoded) {
        Passkey n = Passkey.decode(encoded);
        if (n == null) return false;
        for (Passkey p : c.passkeys()) if (p.rpId.equalsIgnoreCase(n.rpId) && p.userName.equalsIgnoreCase(n.userName)) return true;
        return false;
    }

    private static boolean hasSite(Card c, String url) {
        String d = Card.domainOf(url);
        for (Field f : c.fields) if (Field.WEBSITE.equals(f.type) && Card.domainOf(f.value).equalsIgnoreCase(d)) return true;
        return false;
    }

    private static boolean hasValue(Card c, String type, String value) {
        for (Field f : c.fields) if ((type == null || type.equals(f.type)) && f.value.equals(value)) return true;
        return false;
    }

    private static String nextName(Card c, String base) {
        int n = 1;
        for (Field f : c.fields) if (f.name.startsWith(base)) n++;
        return n == 1 ? base : base + " " + n;
    }
}
