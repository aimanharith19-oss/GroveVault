import org.grove.vault.core.*;
import java.util.*;
public class DedupeTest2 {
    static Card card(String t, String u, String p, String site, long mod) { Card c = new Card(); c.title = t; c.modified = mod;
        c.fields.add(new Field("Login", Field.LOGIN, "")); c.fields.add(new Field("Email", Field.EMAIL, u));
        c.fields.add(new Field("Password", Field.PASSWORD, p)); c.fields.add(new Field("Website", Field.WEBSITE, site)); return c; }
    public static void main(String[] a) {
        Vault v = new Vault();
        Card old = card("Shopee", "me@x.com", "old", "https://shopee.com.my", 1000);
        Card neu = card("shopee.com.my", "me@x.com", "new", "https://shopee.com.my/login", 5000);
        Card n1 = new Card(); n1.title = "Wifi"; n1.notes = "pw 123";
        Card n2 = new Card(); n2.title = "wifi "; n2.notes = "pw 123";
        Card other = card("Bank", "me@x.com", "bank", "https://bank.com", 1);
        v.cards.addAll(Arrays.asList(old, neu, n1, n2, other));
        List<List<Card>> gs = Dedupe.groups(v);
        if (gs.size() != 2) throw new AssertionError("groups " + gs.size());
        for (List<Card> g : gs) Dedupe.merge(g);
        Card kept = old.deleted ? neu : old;
        if (!kept.password().equals("new")) throw new AssertionError("newest password wins: " + kept.password());
        boolean hist = false; for (Field f : kept.fields) if (Field.PASSWORD.equals(f.type)) for (Field.HistoryEntry h : f.history) if (h.value.equals("old")) hist = true;
        if (!hist) throw new AssertionError("old password in history");
        if (!(n1.deleted ^ n2.deleted) || other.deleted) throw new AssertionError("notes/bank");
        if (!Dedupe.groups(v).isEmpty()) throw new AssertionError("leftover");
        System.out.println("dedupe v2 checks passed");
    }
}
