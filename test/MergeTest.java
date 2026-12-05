import org.grove.vault.core.*;
public class MergeTest {
    static Card card(String t, String u, String p, String site) { Card c = new Card(); c.title = t; c.fields.add(new Field("Login", Field.LOGIN, u)); c.fields.add(new Field("Password", Field.PASSWORD, p)); c.fields.add(new Field("Website", Field.WEBSITE, site)); return c; }
    public static void main(String[] a) {
        Vault v = new Vault();
        Card g = card("Google", "me@gmail.com", "pw1", "https://google.com"); v.cards.add(g);
        Card yt = card("YouTube", "ME@gmail.com", "pw1", "https://youtube.com");
        if (Dedupe.sameLogin(v, yt) != g) throw new AssertionError("same login");
        Dedupe.absorb(g, yt);
        int s = 0; for (Field f : g.fields) if (Field.WEBSITE.equals(f.type)) s++;
        if (s != 2 || v.cards.size() != 1) throw new AssertionError("absorb");
        Card g2 = card("Google 2", "me@gmail.com", "newpw", "https://accounts.google.com");
        if (Dedupe.sameLogin(v, g2) != null || Dedupe.sameSiteUser(v, g2) != g) throw new AssertionError("same site");
        if (Dedupe.sameSiteUser(v, card("X", "other", "z", "https://google.com")) != null) throw new AssertionError("other user");
        System.out.println("merge-on-save checks passed");
    }
}
