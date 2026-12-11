package org.grove.vault;

import android.content.Intent;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.TextView;

import org.grove.vault.core.Audit;
import org.grove.vault.core.Card;
import org.grove.vault.core.Field;
import org.grove.vault.core.Label;
import org.grove.vault.core.Templates;
import org.grove.vault.core.Totp;
import org.grove.vault.core.Vault;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Card list with search, filters (labels, favourites, audit, trash, templates) and the main menu. */
public class MainActivity extends BaseActivity {
    private String filter = "home";
    private String query = "";
    private boolean searching;
    private final List<Card> shown = new ArrayList<Card>();
    private Map<String, List<Card>> reused;
    private Adapter adapter;
    private TextView empty;
    private EditText search;

    @Override
    protected void onCreate(android.os.Bundle b) {
        super.onCreate(b);
        if (b != null) filter = b.getString("filter", "home");
    }

    @Override
    protected void onSaveInstanceState(android.os.Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("filter", filter);
    }

    @Override
    protected void render() {
        if (adapter == null) build();
        refresh();
        maybeWarnExpiring();
    }

    // ================================================================ home screen (Material / Bitwarden style)
    // Top bar · search · overview (Favourites, Types, Folders) or a list · FAB · bottom navigation.
    // Swipe a card right to copy the password, left to copy the username (code on Codes); ⋮ or long-press for more.

    private static final String HOME = "home";
    private ListView list;
    private LinearLayout recentBox, recentRow, securityBox;
    private LinearLayout scrubber;
    private TextView titleView, backBtn;
    private LinearLayout navBar;
    private final List<Object> rows = new ArrayList<Object>(); // String "§x" = subheader, "x" = letter, Nav, Card
    private final android.os.Handler ticker = new android.os.Handler();
    private final Runnable tick = new Runnable() {
        public void run() {
            if (filter.equals("codes") && adapter != null) {
                adapter.notifyDataSetChanged();
                ticker.postDelayed(this, 1000);
            }
        }
    };

    /** An overview row (type, folder, trash…) that opens a filtered list. */
    private static class Nav {
        final int icon;
        final String title, key;
        final int count;
        Nav(int icon, String title, int count, String key) { this.icon = icon; this.title = title; this.count = count; this.key = key; }
    }

    static String kind(Card c) {
        if (c.first(Field.OTP) != null && c.password().length() == 0 && c.login().length() == 0) return "codes";
        if ("card".equals(c.icon) || "bank".equals(c.icon) || "id".equals(c.icon) || "car".equals(c.icon) || "shield".equals(c.icon)) return "cards";
        if (c.login().length() > 0 || c.password().length() > 0 || !c.passkeys().isEmpty()) return "logins";
        return "notes";
    }

    static boolean inKind(Card c, String k) {
        if (k.equals("passkeys")) return !c.passkeys().isEmpty();
        if (k.equals("codes")) return c.first(Field.OTP) != null;
        return kind(c).equals(k);
    }

    private String filterTitle(Vault v) {
        if (filter.startsWith("label:")) { Label l = v.findLabel(filter.substring(6)); return l == null ? "Folder" : l.name; }
        switch (filter) {
            case "all": return "All items";
            case "fav": return "Favourites";
            case "logins": return "Logins";
            case "cards": return "Cards";
            case "notes": return "Notes";
            case "passkeys": return "Passkeys";
            case "codes": return "Codes";
            case "nolabel": return "No folder";
            case "weak": return "Weak passwords";
            case "reused": return "Reused passwords";
            case "expiring": return "Expiring";
            case "trash": return "Trash";
            case "templates": return "Templates";
            default: return "Vault";
        }
    }

    private TextView icon(int res, final View.OnClickListener l) {
        TextView t = Ui.iconButton(this, "", l);
        android.graphics.drawable.Drawable ic = getDrawable(res).mutate();
        ic.setTint(Ui.TEXT);
        android.graphics.drawable.LayerDrawable ld = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{Ui.pressable(this, null, Ui.dp(this, 24)), ic});
        ld.setLayerGravity(1, Gravity.CENTER);
        ld.setLayerSize(1, Ui.dp(this, 24), Ui.dp(this, 24));
        t.setBackground(ld);
        return t;
    }

    private void go(String f) {
        filter = f;
        if (search.getText().length() > 0) search.setText("");
        refresh();
        list.setSelection(0);
    }

    private void build() {
        LinearLayout root = Ui.screen(this);
        // top app bar
        LinearLayout bar = Ui.horizontal(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(Ui.dp(this, 64));
        bar.setPadding(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
        backBtn = Ui.iconButton(this, "←", new View.OnClickListener() {
            public void onClick(View v) { go(HOME); }
        });
        backBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 22);
        bar.addView(backBtn, Ui.lp(Ui.dp(this, 48), Ui.dp(this, 48)));
        titleView = Ui.text(this, "Vault", 22, Ui.TEXT, false);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(titleView, Ui.lpw(1));
        bar.addView(icon(R.drawable.ic_lock, new View.OnClickListener() {
            public void onClick(View v) { Session.lock(); }
        }), Ui.lp(Ui.dp(this, 48), Ui.dp(this, 48)));
        bar.addView(icon(R.drawable.ic_more, new View.OnClickListener() {
            public void onClick(View v) { showMenu(v); }
        }), Ui.lp(Ui.dp(this, 48), Ui.dp(this, 48)));
        root.addView(bar);

        // search: a rounded pill like Google's
        search = Ui.edit(this, "Search vault", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        android.graphics.drawable.Drawable ic = getDrawable(R.drawable.ic_search).mutate();
        ic.setTint(Ui.SUB);
        ic.setBounds(0, 0, Ui.dp(this, 22), Ui.dp(this, 22));
        search.setCompoundDrawablesRelative(ic, null, null, null);
        search.setCompoundDrawablePadding(Ui.dp(this, 12));
        search.setSingleLine(true);
        search.setBackground(Ui.round(Ui.SURFACE2, Ui.dp(this, 28)));
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        root.addView(search, Ui.margins(this, Ui.MATCH, Ui.WRAP, 16, 0, 16, 8));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                query = s.toString().trim();
                searching = query.length() > 0;
                refresh();
            }
        });

        frame = new FrameLayout(this);
        root.addView(frame, Ui.lp(Ui.MATCH, 0));
        ((LinearLayout.LayoutParams) frame.getLayoutParams()).weight = 1;

        list = new ListView(this);
        list.setDivider(null);
        list.setSelector(new android.graphics.drawable.ColorDrawable(0));
        list.setClipToPadding(false);
        list.setPadding(0, 0, 0, Ui.dp(this, 96)); // room above the + button
        list.setVerticalScrollBarEnabled(false);
        list.setScrollingCacheEnabled(false);

        securityBox = Ui.vertical(this);
        list.addHeaderView(securityBox, null, false);
        recentBox = Ui.vertical(this);
        recentBox.addView(subheader("Recent"));
        recentRow = Ui.horizontal(this);
        recentRow.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 4));
        recentBox.addView(Ui.hscroll(this, recentRow));
        list.addHeaderView(recentBox, null, false);

        adapter = new Adapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View view, int pos, long id) {
                Object o = p.getItemAtPosition(pos);
                if (o instanceof Nav) go(((Nav) o).key);
                else if (o instanceof Card) {
                    if (filter.equals("codes")) copyCode((Card) o);
                    else open((Card) o);
                }
            }
        });
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> p, View view, int pos, long id) {
                Object o = p.getItemAtPosition(pos);
                if (o instanceof Card) quickActions((Card) o);
                return o instanceof Card;
            }
        });
        list.setOnTouchListener(new RowSwiper());
        cardsView = list;
        frame.addView(list, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));

        scrubber = Ui.vertical(this);
        scrubber.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(Ui.dp(this, 22), Ui.MATCH, Gravity.END);
        sl.setMargins(0, Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 88));
        frame.addView(scrubber, sl);
        scrubber.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, android.view.MotionEvent e) {
                int n = scrubber.getChildCount();
                if (n == 0) return false;
                int i = (int) (e.getY() / Math.max(1, scrubber.getHeight()) * n);
                i = Math.max(0, Math.min(n - 1, i));
                String letter = ((TextView) scrubber.getChildAt(i)).getText().toString();
                int at = rows.indexOf(letter);
                if (at >= 0) list.setSelectionFromTop(at + list.getHeaderViewsCount(), 0);
                for (int k = 0; k < n; k++) ((TextView) scrubber.getChildAt(k)).setTextColor(k == i && e.getActionMasked() != android.view.MotionEvent.ACTION_UP ? Ui.ACCENT : Ui.SUB);
                return true;
            }
        });

        empty = Ui.text(this, "", 15, Ui.SUB, false);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(Ui.dp(this, 40), 0, Ui.dp(this, 40), Ui.dp(this, 80));
        frame.addView(empty, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));

        // + (Material floating action button)
        TextView fab = Ui.text(this, "", 1, 0, false);
        android.graphics.drawable.Drawable plus = getDrawable(R.drawable.ic_add).mutate();
        plus.setTint(Ui.ON_ACCENT);
        android.graphics.drawable.LayerDrawable fl = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{
                Ui.pressable(this, Ui.round(Ui.ACCENT, Ui.dp(this, 16)), Ui.dp(this, 16)), plus});
        fl.setLayerGravity(1, Gravity.CENTER);
        fl.setLayerSize(1, Ui.dp(this, 26), Ui.dp(this, 26));
        fab.setBackground(fl);
        fab.setElevation(Ui.dp(this, 6));
        fab.setContentDescription("Add");
        fab.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { addCard(); }
        });
        FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(Ui.dp(this, 56), Ui.dp(this, 56), Gravity.BOTTOM | Gravity.END);
        fp.setMargins(0, 0, Ui.dp(this, 20), Ui.dp(this, 20));
        frame.addView(fab, fp);

        // bottom navigation
        View b = getWindow().getDecorView().findViewWithTag("grove_appbar");
        if (b instanceof LinearLayout) {
            navBar = (LinearLayout) b;
            navBar.setVisibility(View.VISIBLE);
            navBar.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 10));
            // the phone's own navigation bar takes the same colour, so the bottom looks like one piece
            getWindow().setNavigationBarColor(Ui.blend(Ui.SURFACE, Ui.ACCENT, Ui.dark ? 0.06f : 0.04f));
        }
    }

    private void buildNav() {
        if (navBar == null) return;
        navBar.removeAllViews();
        String[] names = {"Vault", "Codes", "Generator", "Settings"};
        int[] icons = {R.drawable.ic_shield, R.drawable.ic_timer, R.drawable.ic_refresh, R.drawable.ic_settings};
        int sel = filter.equals("codes") ? 1 : 0;
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            LinearLayout item = Ui.vertical(this);
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView pill = Ui.text(this, "", 1, 0, false);
            android.graphics.drawable.Drawable d = getDrawable(icons[i]).mutate();
            d.setTint(i == sel ? Ui.TEXT : Ui.SUB);
            android.graphics.drawable.LayerDrawable ld = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{
                    Ui.round(i == sel ? Ui.blend(Ui.SURFACE2, Ui.ACCENT, 0.30f) : 0, Ui.dp(this, 16)), d});
            ld.setLayerGravity(1, Gravity.CENTER);
            ld.setLayerSize(1, Ui.dp(this, 24), Ui.dp(this, 24));
            pill.setBackground(ld);
            item.addView(pill, Ui.lp(Ui.dp(this, 64), Ui.dp(this, 32)));
            TextView l = Ui.text(this, names[i], 12, i == sel ? Ui.TEXT : Ui.SUB, i == sel);
            l.setPadding(0, Ui.dp(this, 4), 0, 0);
            l.setGravity(Gravity.CENTER);
            l.setSingleLine(true);
            item.addView(l, Ui.lp(Ui.MATCH, Ui.WRAP)); // centred under its icon
            item.setBackground(Ui.pressable(this, null, Ui.dp(this, 16)));
            item.setClickable(true);
            item.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (idx == 0) go(HOME);
                    else if (idx == 1) go("codes");
                    else if (idx == 2) GeneratorDialog.show(MainActivity.this, null);
                    else startActivity(new Intent(MainActivity.this, SettingsActivity.class));
                }
            });
            navBar.addView(item, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        }
    }

    private TextView subheader(String s) {
        TextView t = Ui.text(this, s, 14, Ui.dark ? Ui.blend(Ui.ACCENT, 0xFFFFFFFF, 0.45f) : Ui.ACCENT, true);
        t.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 6));
        return t;
    }

    private View header;
    private FrameLayout frame;
    private android.widget.AbsListView cardsView;

    private void refresh() {
        Vault v = Session.vault();
        if (v == null) return;
        if (filter.startsWith("label:") && v.findLabel(filter.substring(6)) == null) filter = HOME;
        if (filter.equals("fav") || filter.length() == 0) { /* keep */ }
        boolean home = filter.equals(HOME) && !searching;
        titleView.setText(searching ? "Search" : home ? "Vault" : filterTitle(v));
        titleView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, home ? 28 : 22);
        titleView.setTypeface(home ? Ui.SEMI : android.graphics.Typeface.DEFAULT);
        titleView.setPadding(home ? Ui.dp(this, 16) : Ui.dp(this, 4), 0, 0, 0);
        backBtn.setVisibility(home || searching ? View.GONE : View.VISIBLE);
        buildNav();

        List<Card> active = v.activeCards();
        reused = Audit.reused(active);
        long now = System.currentTimeMillis();
        int days = Prefs.expiryDays(this);
        int weak = 0, re = 0, exp = 0, favs = 0, noLabel = 0;
        int[] kinds = new int[5]; // logins, cards, notes, passkeys, codes
        String[] kindKeys = {"logins", "cards", "notes", "passkeys", "codes"};
        Map<String, Integer> perLabel = new java.util.HashMap<String, Integer>();
        int items = 0;
        for (Card c : active) {
            if (c.template) continue;
            items++;
            if (Audit.hasWeakPassword(c)) weak++;
            if (Audit.isReused(c, reused)) re++;
            if (Audit.isExpiring(c, days, now)) exp++;
            if (c.favorite) favs++;
            for (int k = 0; k < kindKeys.length; k++) if (inKind(c, kindKeys[k])) kinds[k]++;
            if (c.labelIds.isEmpty()) noLabel++;
            for (String id : c.labelIds) perLabel.put(id, (perLabel.containsKey(id) ? perLabel.get(id) : 0) + 1);
        }

        // security card and recent row only on the overview
        securityBox.removeAllViews();
        final int dupes = home ? countDuplicates(v) : 0;
        if (home && Prefs.showWarnings(this) && weak + re + exp + dupes > 0) {
            final int fw = weak, fr = re, fe = exp;
            String txt = dupes > 0 ? dupes + " duplicate" + (dupes == 1 ? "" : "s") : "";
            if (weak > 0) txt += (txt.length() > 0 ? " · " : "") + weak + " weak";
            if (re > 0) txt += (txt.length() > 0 ? " · " : "") + re + " reused";
            if (exp > 0) txt += (txt.length() > 0 ? " · " : "") + exp + " expiring";
            LinearLayout card = Ui.row(this, "Security check", txt, new View.OnClickListener() {
                public void onClick(View x) {
                    final List<String> keys = new ArrayList<String>();
                    List<String> names = new ArrayList<String>();
                    if (dupes > 0) { keys.add("dupes"); names.add("Combine duplicates (" + dupes + ")"); }
                    if (fw > 0) { keys.add("weak"); names.add("Weak passwords (" + fw + ")"); }
                    if (fr > 0) { keys.add("reused"); names.add("Reused passwords (" + fr + ")"); }
                    if (fe > 0) { keys.add("expiring"); names.add("Expiring (" + fe + ")"); }
                    Ui.choose(MainActivity.this, "Security check", names.toArray(new String[0]), new Ui.Cb<Integer>() {
                        public void on(Integer i) {
                            if (keys.get(i).equals("dupes")) combineDuplicates();
                            else go(keys.get(i));
                        }
                    });
                }
            });
            card.setBackground(Ui.pressable(this, Ui.round(Ui.blend(Ui.SURFACE, Ui.WARN, Ui.dark ? 0.16f : 0.10f), Ui.dp(this, Ui.R_CARD)), Ui.dp(this, Ui.R_CARD)));
            LinearLayout.LayoutParams cl = Ui.lp(Ui.MATCH, Ui.WRAP);
            cl.setMargins(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 16), Ui.dp(this, 4));
            securityBox.addView(card, cl);
        }
        recentRow.removeAllViews();
        if (home) {
            for (String id : Usage.top(this, 10)) {
                final Card c = Session.card(id);
                if (c == null || c.deleted || c.template) continue;
                LinearLayout chip = Ui.vertical(this);
                chip.setGravity(Gravity.CENTER_HORIZONTAL);
                chip.setPadding(Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8));
                chip.addView(Ui.cardIcon(this, c, 48));
                TextView t = Ui.text(this, c.title, 12, Ui.TEXT, false);
                t.setSingleLine(true);
                t.setEllipsize(android.text.TextUtils.TruncateAt.END);
                t.setGravity(Gravity.CENTER);
                t.setPadding(0, Ui.dp(this, 6), 0, 0);
                chip.addView(t, Ui.lp(Ui.dp(this, 68), Ui.WRAP));
                chip.setBackground(Ui.pressable(this, null, Ui.dp(this, Ui.R_CARD)));
                chip.setClickable(true);
                chip.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View x) { open(c); }
                });
                chip.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View x) { quickActions(c); return true; }
                });
                recentRow.addView(chip);
            }
        }
        boolean showRecent = recentRow.getChildCount() > 1;
        recentBox.setVisibility(showRecent ? View.VISIBLE : View.GONE);
        recentBox.setLayoutParams(new AbsListView.LayoutParams(Ui.MATCH, showRecent ? Ui.WRAP : 1));

        rows.clear();
        scrubber.removeAllViews();
        shown.clear();
        if (home) {
            // overview: favourites, types, folders (like Bitwarden)
            if (favs > 0) {
                rows.add("§Favourites");
                List<Card> fav = new ArrayList<Card>();
                for (Card c : active) if (c.favorite && !c.template) fav.add(c);
                sortCards(fav);
                rows.addAll(fav);
            }
            rows.add("§Types");
            rows.add(new Nav(R.drawable.ic_list, "All items", items, "all"));
            int[] kicons = {R.drawable.ic_globe, R.drawable.ic_card, R.drawable.ic_note, R.drawable.ic_key, R.drawable.ic_timer};
            String[] kn = {"Logins", "Cards", "Notes", "Passkeys", "Codes"};
            for (int k = 0; k < kindKeys.length; k++) if (kinds[k] > 0 || k < 3) rows.add(new Nav(kicons[k], kn[k], kinds[k], kindKeys[k]));
            if (!v.labels.isEmpty()) {
                rows.add("§Folders");
                v.sortLabels();
                for (Label l : v.labels) rows.add(new Nav(R.drawable.ic_folder, l.name, perLabel.containsKey(l.id) ? perLabel.get(l.id) : 0, "label:" + l.id));
                rows.add(new Nav(R.drawable.ic_folder, "No folder", noLabel, "nolabel"));
            }
            int trash = v.trash().size();
            if (trash > 0) { rows.add("§More"); rows.add(new Nav(R.drawable.ic_delete, "Trash", trash, "trash")); }
        } else {
            List<Card> source = filter.equals("trash") ? v.trash() : filter.equals("templates") ? v.templates() : active;
            for (Card c : source) {
                if (!c.matches(query)) continue;
                if (!filter.equals("templates") && c.template) continue;
                if (!searching) {
                    if (filter.equals("fav") && !c.favorite) continue;
                    if (filter.startsWith("label:") && !c.labelIds.contains(filter.substring(6))) continue;
                    if (filter.equals("nolabel") && !c.labelIds.isEmpty()) continue;
                    if (filter.equals("weak") && !Audit.hasWeakPassword(c)) continue;
                    if (filter.equals("reused") && !Audit.isReused(c, reused)) continue;
                    if (filter.equals("expiring") && !Audit.isExpiring(c, days, now)) continue;
                    if ((filter.equals("logins") || filter.equals("cards") || filter.equals("notes") || filter.equals("passkeys") || filter.equals("codes")) && !inKind(c, filter)) continue;
                }
                shown.add(c);
            }
            sortCards(shown);
            boolean az = Prefs.sort(this) == 0 && shown.size() > 8;
            String last = null;
            for (Card c : shown) {
                if (az) {
                    String l = letterOf(c.title);
                    if (!l.equals(last)) {
                        rows.add(l);
                        last = l;
                        TextView s = Ui.text(this, l, 11, Ui.SUB, true);
                        s.setGravity(Gravity.CENTER);
                        scrubber.addView(s, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1));
                    }
                }
                rows.add(c);
            }
            scrubber.setVisibility(az && shown.size() > 20 && scrubber.getChildCount() > 3 ? View.VISIBLE : View.GONE);
        }
        if (home) scrubber.setVisibility(View.GONE);
        adapter.notifyDataSetChanged();
        ticker.removeCallbacks(tick);
        if (filter.equals("codes")) ticker.postDelayed(tick, 1000);

        if (rows.isEmpty() && securityBox.getChildCount() == 0 && !showRecent) {
            if (query.length() > 0) empty.setText("Nothing matches “" + query + "”.");
            else if (filter.equals("trash")) empty.setText("Trash is empty.");
            else if (items == 0) empty.setText("Your vault is empty.\n\nTap + to add a password, card or note, or import from another app in ⋮ → Backup & import.");
            else empty.setText("Nothing here.");
            empty.setVisibility(View.VISIBLE);
        } else empty.setVisibility(View.GONE);
    }

    private void sortCards(List<Card> l) {
        final int sort = Prefs.sort(this);
        Collections.sort(l, new Comparator<Card>() {
            public int compare(Card a, Card b) {
                if (sort == 1) return Long.compare(b.modified, a.modified);
                if (sort == 2) return Long.compare(b.created, a.created);
                return a.title.compareToIgnoreCase(b.title);
            }
        });
    }

    private int countDuplicates(Vault v) {
        int n = 0;
        for (List<Card> g : org.grove.vault.core.Dedupe.groups(v)) n += g.size() - 1;
        return n;
    }

    static String letterOf(String title) {
        String t = title == null ? "" : title.trim();
        if (t.length() == 0) return "#";
        char ch = Character.toUpperCase(t.charAt(0));
        return Character.isLetter(ch) && ch < 128 ? String.valueOf(ch) : "#";
    }

    // ---------------------------------------------------------------- quick copy

    private void copyPassword(Card c) {
        if (c.password().length() == 0) { Ui.toast(this, "No password on this card"); return; }
        App.copy(this, "Password", c.password());
        Usage.record(this, c.id);
        Ui.toast(this, "Password copied");
    }

    private void copyUser(Card c) {
        if (c.login().length() == 0) { Ui.toast(this, "No username on this card"); return; }
        App.copy(this, "Login", c.login());
        Usage.record(this, c.id);
        Ui.toast(this, "Username copied");
    }

    private void copyCode(Card c) {
        Field f = c.first(Field.OTP);
        Totp t = f == null ? null : Totp.parse(f.value);
        if (t == null) { Ui.toast(this, "No 2FA code on this card"); return; }
        App.copy(this, "One-time code", t.code(System.currentTimeMillis()));
        Usage.record(this, c.id);
        Ui.toast(this, "Code copied");
    }

    /** Swipe a row: right → copy password, left → copy username (2FA code on the Codes tab). */
    private class RowSwiper implements View.OnTouchListener {
        float x0, y0;
        boolean decided, dragging;
        View front, back;
        TextView backLabel;
        Card card;

        public boolean onTouch(View v, android.view.MotionEvent e) {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN: {
                    x0 = e.getX();
                    y0 = e.getY();
                    decided = dragging = false;
                    front = back = null;
                    card = null;
                    int pos = list.pointToPosition((int) x0, (int) y0);
                    if (pos == AdapterView.INVALID_POSITION) return false;
                    Object o = list.getItemAtPosition(pos);
                    View row = list.getChildAt(pos - list.getFirstVisiblePosition());
                    if (!(o instanceof Card) || row == null || filter.equals("trash") || ((Card) o).template) return false;
                    card = (Card) o;
                    front = row.findViewWithTag("front");
                    back = row.findViewWithTag("back");
                    backLabel = back == null ? null : (TextView) back.findViewWithTag("backLabel");
                    return false;
                }
                case android.view.MotionEvent.ACTION_MOVE: {
                    if (front == null) return false;
                    float dx = e.getX() - x0, dy = e.getY() - y0;
                    int slop = android.view.ViewConfiguration.get(MainActivity.this).getScaledTouchSlop();
                    if (!decided && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        decided = true;
                        dragging = Math.abs(dx) > Math.abs(dy) * 1.3f;
                        if (dragging) {
                            android.view.MotionEvent c = android.view.MotionEvent.obtain(e);
                            c.setAction(android.view.MotionEvent.ACTION_CANCEL); // stop the list scrolling / pressing
                            list.onTouchEvent(c);
                            c.recycle();
                        }
                    }
                    if (!dragging) return false;
                    float w = front.getWidth(), lim = w * 0.45f;
                    float t = Math.max(-lim, Math.min(lim, dx));
                    front.setTranslationX(t);
                    boolean right = t > 0, armed = Math.abs(t) > w * 0.22f;
                    back.setBackgroundColor(armed ? (right ? Ui.ACCENT : 0xFF2B79D0) : (Ui.dark ? 0xFF3A3A3A : 0xFFE0E0E0));
                    backLabel.setText(right ? "Copy password" : filter.equals("codes") ? "Copy code" : "Copy username");
                    backLabel.setTextColor(armed ? 0xFFFFFFFF : Ui.SUB);
                    ((FrameLayout.LayoutParams) backLabel.getLayoutParams()).gravity = Gravity.CENTER_VERTICAL | (right ? Gravity.START : Gravity.END);
                    backLabel.requestLayout();
                    back.setVisibility(View.VISIBLE);
                    return true;
                }
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL: {
                    if (!dragging || front == null) return false;
                    dragging = false;
                    float t = front.getTranslationX();
                    if (e.getActionMasked() == android.view.MotionEvent.ACTION_UP && Math.abs(t) > front.getWidth() * 0.22f) {
                        if (t > 0) copyPassword(card);
                        else if (filter.equals("codes")) copyCode(card);
                        else copyUser(card);
                    }
                    final View b = back;
                    front.animate().translationX(0).setDuration(220).setInterpolator(new android.view.animation.DecelerateInterpolator(2f))
                            .withEndAction(new Runnable() {
                                public void run() { if (b != null) b.setVisibility(View.INVISIBLE); }
                            }).start();
                    return true;
                }
            }
            return false;
        }
    }

    /** Small countdown ring for 2FA codes. */
    private static class Ring extends View {
        float frac;
        final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        Ring(android.content.Context c) { super(c); }

        @Override
        protected void onDraw(android.graphics.Canvas cv) {
            float s = Math.min(getWidth(), getHeight()), sw = s * 0.14f;
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeWidth(sw);
            p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            android.graphics.RectF r = new android.graphics.RectF(sw, sw, s - sw, s - sw);
            p.setColor(Ui.DIVIDER | 0x20000000);
            cv.drawArc(r, 0, 360, false, p);
            p.setColor(frac < 0.2f ? Ui.DANGER : Ui.ACCENT);
            cv.drawArc(r, -90, 360 * frac, false, p);
        }
    }

    private void open(Card c) {
        if (!c.template) Usage.record(this, c.id);
        if (c.template) {
            startActivity(new Intent(this, EditActivity.class).putExtra("id", c.id));
        } else {
            startActivity(new Intent(this, CardActivity.class).putExtra("id", c.id));
        }
    }

    private void addCard() {
        final Vault v = Session.vault();
        if (filter.equals("templates")) {
            startActivity(new Intent(this, EditActivity.class).putExtra("new_template", true));
            return;
        }
        final List<Card> t = v.templates();
        Collections.sort(t, new Comparator<Card>() {
            public int compare(Card a, Card b) { return a.title.compareToIgnoreCase(b.title); }
        });
        String[] names = new String[t.size()];
        for (int i = 0; i < t.size(); i++) names[i] = Ui.glyph(t.get(i).icon) + "   " + t.get(i).title;
        Ui.choose(this, "Choose a template", names, new Ui.Cb<Integer>() {
            public void on(Integer i) {
                Intent in = new Intent(MainActivity.this, EditActivity.class).putExtra("template", t.get(i).id);
                if (filter.startsWith("label:")) in.putExtra("label", filter.substring(6));
                startActivity(in);
            }
        });
    }

    private void quickActions(final Card c) {
        final List<String> items = new ArrayList<String>();
        final List<Runnable> acts = new ArrayList<Runnable>();
        if (filter.equals("trash")) {
            items.add("Restore");
            acts.add(new Runnable() { public void run() { c.deleted = false; Session.saveOrToast(MainActivity.this); refresh(); } });
            items.add("Delete forever");
            acts.add(new Runnable() { public void run() {
                Ui.confirm(MainActivity.this, "Delete forever?", "“" + c.title + "” will be permanently deleted.", "Delete", new Runnable() {
                    public void run() { Session.vault().cards.remove(c); Session.saveOrToast(MainActivity.this); refresh(); }
                });
            } });
        } else if (c.template) {
            items.add("Edit template");
            acts.add(new Runnable() { public void run() { open(c); } });
            items.add("Delete template");
            acts.add(new Runnable() { public void run() { Session.vault().cards.remove(c); Session.saveOrToast(MainActivity.this); refresh(); } });
        } else {
            final String login = c.login(), pass = c.password(), web = c.website();
            final Field otp = c.first(Field.OTP);
            if (login.length() > 0) { items.add("Copy login"); acts.add(new Runnable() { public void run() { App.copy(MainActivity.this, "Login", login); } }); }
            if (pass.length() > 0) { items.add("Copy password"); acts.add(new Runnable() { public void run() { App.copy(MainActivity.this, "Password", pass); } }); }
            if (otp != null) {
                items.add("Copy one-time code");
                acts.add(new Runnable() { public void run() {
                    Totp t = Totp.parse(otp.value);
                    if (t != null) App.copy(MainActivity.this, "One-time code", t.code(System.currentTimeMillis()));
                } });
            }
            if (web.length() > 0) { items.add("Open website"); acts.add(new Runnable() { public void run() { CardActivity.openUrl(MainActivity.this, web); } }); }
            items.add(c.favorite ? "Remove from favourites" : "Add to favourites");
            acts.add(new Runnable() { public void run() { c.favorite = !c.favorite; Session.saveOrToast(MainActivity.this); refresh(); } });
            items.add("Duplicate");
            acts.add(new Runnable() { public void run() {
                Card d = c.copy();
                d.id = Vault.newId();
                d.title = c.title + " (copy)";
                d.created = d.modified = System.currentTimeMillis();
                Session.vault().cards.add(d);
                Session.saveOrToast(MainActivity.this);
                refresh();
            } });
            items.add("Move to trash");
            acts.add(new Runnable() { public void run() { c.deleted = true; Session.saveOrToast(MainActivity.this); refresh(); Ui.toast(MainActivity.this, "Moved to trash"); } });
        }
        Ui.choose(this, c.title, items.toArray(new String[0]), new Ui.Cb<Integer>() {
            public void on(Integer i) { acts.get(i).run(); }
        });
    }

    /** Finds logins with the same username and password and combines each set into one card (others → Trash). */
    private void combineDuplicates() {
        final List<List<Card>> groups = org.grove.vault.core.Dedupe.groups(Session.vault());
        if (groups.isEmpty()) {
            Ui.message(this, "No duplicates", "No logins share the same username and password.");
            return;
        }
        String[] names = new String[groups.size()];
        final boolean[] on = new boolean[groups.size()];
        for (int i = 0; i < groups.size(); i++) {
            StringBuilder b = new StringBuilder();
            for (Card c : groups.get(i)) b.append(b.length() == 0 ? "" : " + ").append(c.title.length() == 0 ? "(untitled)" : c.title);
            String user = groups.get(i).get(0).login();
            names[i] = b + (user.length() > 0 ? "  ·  " + user : "");
            on[i] = true;
        }
        Ui.multi(this, "Combine into one card each", names, on, new Runnable() {
            public void run() {
                int n = 0;
                for (int i = 0; i < groups.size(); i++) {
                    if (!on[i]) continue;
                    org.grove.vault.core.Dedupe.merge(groups.get(i));
                    n += groups.get(i).size() - 1;
                }
                if (n == 0) return;
                if (Session.saveOrToast(MainActivity.this)) {
                    refresh();
                    Ui.toast(MainActivity.this, "Combined " + n + " login" + (n == 1 ? "" : "s") + ". The old cards are in Trash");
                }
            }
        });
    }

    private void showMenu(View anchor) {
        final java.util.List<Integer> ids = new java.util.ArrayList<Integer>();
        final java.util.List<String> names = new java.util.ArrayList<String>();
        ids.add(12); names.add("Passkey QR code (computer)");
        ids.add(1); names.add("Password generator");
        if (!Session.vault().labels.isEmpty()) { ids.add(11); names.add("Show a label…"); }
        ids.add(2); names.add("Labels");
        ids.add(3); names.add(filter.equals("templates") ? "Back to cards" : "Templates");
        if (filter.equals("templates")) { ids.add(9); names.add("Restore default templates"); }
        ids.add(4); names.add("Trash");
        ids.add(5); names.add("Sort…");
        ids.add(10); names.add("Combine duplicate logins");
        ids.add(6); names.add("Backup & import");
        ids.add(7); names.add("Settings");
        ids.add(8); names.add("Lock now");
        Ui.menu(this, names.toArray(new String[0]), new Ui.Cb<Integer>() {
            public void on(Integer pick) {
                switch (ids.get(pick)) {
                    case 1: GeneratorDialog.show(MainActivity.this, null); break;
                    case 2: startActivity(new Intent(MainActivity.this, LabelsActivity.class)); break;
                    case 3: filter = filter.equals("templates") ? "all" : "templates"; refresh(); break;
                    case 4: filter = "trash"; refresh(); break;
                    case 5:
                        Ui.single(MainActivity.this, "Sort by", new String[]{"Title (A–Z)", "Recently modified", "Recently created"}, Prefs.sort(MainActivity.this), new Ui.Cb<Integer>() {
                            public void on(Integer i) { Prefs.put(MainActivity.this, "sort", i); refresh(); }
                        });
                        break;
                    case 6: startActivity(new Intent(MainActivity.this, BackupActivity.class)); break;
                    case 7: startActivity(new Intent(MainActivity.this, SettingsActivity.class)); break;
                    case 8: Session.lock(); startActivity(new Intent(MainActivity.this, LockActivity.class)); finish(); break;
                    case 10: combineDuplicates(); break;
                    case 12: startActivity(new Intent(MainActivity.this, HybridActivity.class)); break;
                    case 11: {
                        final Vault vv = Session.vault();
                        vv.sortLabels();
                        String[] ln = new String[vv.labels.size()];
                        for (int i = 0; i < ln.length; i++) ln[i] = vv.labels.get(i).name;
                        Ui.choose(MainActivity.this, "Show label", ln, new Ui.Cb<Integer>() {
                            public void on(Integer i) { filter = "label:" + vv.labels.get(i).id; refresh(); list.setSelection(0); }
                        });
                        break;
                    }
                    case 9:
                        Ui.confirm(MainActivity.this, "Restore default templates?", "Missing built-in templates will be added back. Your own templates are kept.", "Restore", new Runnable() {
                            public void run() {
                                Vault v = Session.vault();
                                for (Card t : Templates.defaults()) {
                                    boolean have = false;
                                    for (Card e : v.templates()) if (e.title.equalsIgnoreCase(t.title)) have = true;
                                    if (!have) v.cards.add(t);
                                }
                                Session.saveOrToast(MainActivity.this);
                                refresh();
                            }
                        });
                        break;
                }
            }
        });
    }

    private void maybeWarnExpiring() {
        long last = Prefs.p(this).getLong("exp_warned", 0);
        long now = System.currentTimeMillis();
        if (now - last < 86400000L || Session.vault() == null) return;
        int n = 0;
        for (Card c : Session.vault().activeCards()) if (Audit.isExpiring(c, Prefs.expiryDays(this), now)) n++;
        Prefs.put(this, "exp_warned", now);
        if (n == 0) return;
        Ui.confirm(this, "Cards expiring", n + (n == 1 ? " card is" : " cards are") + " expired or expiring within " + Prefs.expiryDays(this) + " days. Show them?", "Show", new Runnable() {
            public void run() { filter = "expiring"; refresh(); }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        ticker.removeCallbacks(tick);
    }

    @Override
    public void onBackPressed() {
        if (searching) {
            search.setText("");
            Ui.hideKeyboard(search);
        } else if (!filter.equals(HOME)) {
            go(HOME);
        } else super.onBackPressed();
    }

    /** List rows are recycled (no new views while scrolling), which keeps scrolling smooth. */
    private class Adapter extends BaseAdapter {
        public int getCount() { return rows.size(); }
        public Object getItem(int i) { return rows.get(i); }
        public long getItemId(int i) { return i; }
        public int getViewTypeCount() { return 4; }
        public int getItemViewType(int i) {
            Object o = rows.get(i);
            if (o instanceof String) return ((String) o).startsWith("§") ? 0 : 1;
            return o instanceof Nav ? 2 : 3;
        }
        public boolean isEnabled(int i) { return !(rows.get(i) instanceof String); }
        public boolean areAllItemsEnabled() { return false; }

        public View getView(int pos, View convert, ViewGroup parent) {
            Object o = rows.get(pos);
            final MainActivity a = MainActivity.this;
            if (o instanceof String) {
                String s = (String) o;
                TextView t = convert instanceof TextView ? (TextView) convert : null;
                if (t == null) {
                    t = s.startsWith("§") ? subheader("") : Ui.text(a, "", 13, Ui.SUB, true);
                    if (!s.startsWith("§")) t.setPadding(Ui.dp(a, 20), Ui.dp(a, 10), Ui.dp(a, 20), Ui.dp(a, 2));
                }
                t.setText(s.startsWith("§") ? s.substring(1) : s);
                return t;
            }
            if (o instanceof Nav) {
                Nav n = (Nav) o;
                LinearLayout r = convert instanceof LinearLayout ? (LinearLayout) convert : null;
                if (r == null) {
                    r = Ui.horizontal(a);
                    r.setGravity(Gravity.CENTER_VERTICAL);
                    r.setMinimumHeight(Ui.dp(a, 56));
                    r.setPadding(Ui.dp(a, 20), 0, Ui.dp(a, 20), 0);
                    r.addView(new View(a), Ui.lp(Ui.dp(a, 24), Ui.dp(a, 24)));
                    TextView t = Ui.text(a, "", 16, Ui.TEXT, false);
                    t.setPadding(Ui.dp(a, 20), 0, 0, 0);
                    r.addView(t, Ui.lpw(1));
                    r.addView(Ui.text(a, "", 14, Ui.SUB, false));
                    r.setBackground(Ui.pressable(a, null, 0));
                }
                android.graphics.drawable.Drawable d = getDrawable(n.icon).mutate();
                d.setTint(Ui.SUB);
                r.getChildAt(0).setBackground(d);
                ((TextView) r.getChildAt(1)).setText(n.title);
                ((TextView) r.getChildAt(2)).setText(String.valueOf(n.count));
                return r;
            }
            Card c = (Card) o;
            boolean codes = filter.equals("codes");
            Holder h = convert != null && convert.getTag() instanceof Holder ? (Holder) convert.getTag() : new Holder(a);
            h.bind(c, codes);
            return h.cell;
        }
    }

    /** One card row: swipe background + front (icon, title, username, badges or live code, ⋮). */
    private class Holder {
        final FrameLayout cell, iconBox;
        final View back;
        final TextView backLabel, title, sub, badges, code;
        final Ring ring;
        final TextView more;
        Card card;

        Holder(final MainActivity a) {
            cell = new FrameLayout(a);
            cell.setTag(this);
            FrameLayout bk = new FrameLayout(a);
            bk.setTag("back");
            bk.setVisibility(View.INVISIBLE);
            backLabel = Ui.text(a, "", 14, 0xFFFFFFFF, true);
            backLabel.setTag("backLabel");
            backLabel.setPadding(Ui.dp(a, 20), 0, Ui.dp(a, 20), 0);
            bk.addView(backLabel, new FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.CENTER_VERTICAL | Gravity.START));
            back = bk;
            cell.addView(bk, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));

            LinearLayout r = Ui.horizontal(a);
            r.setTag("front");
            r.setBackground(Ui.pressable(a, new android.graphics.drawable.ColorDrawable(Ui.BG), 0));
            r.setPadding(Ui.dp(a, 16), Ui.dp(a, 8), Ui.dp(a, 4), Ui.dp(a, 8));
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setMinimumHeight(Ui.dp(a, 64));
            iconBox = new FrameLayout(a);
            r.addView(iconBox, Ui.lp(Ui.dp(a, 40), Ui.dp(a, 40)));
            LinearLayout tx = Ui.vertical(a);
            tx.setPadding(Ui.dp(a, 16), 0, Ui.dp(a, 8), 0);
            title = Ui.text(a, "", 16, Ui.TEXT, false);
            title.setSingleLine(true);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tx.addView(title);
            sub = Ui.text(a, "", 14, Ui.SUB, false);
            sub.setSingleLine(true);
            sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tx.addView(sub);
            r.addView(tx, Ui.lpw(1));
            badges = Ui.text(a, "", 14, Ui.WARN, false);
            r.addView(badges);
            code = Ui.text(a, "", 22, Ui.ACCENT, true);
            code.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
            r.addView(code);
            ring = new Ring(a);
            LinearLayout.LayoutParams rl = Ui.lp(Ui.dp(a, 22), Ui.dp(a, 22));
            rl.setMargins(Ui.dp(a, 10), 0, Ui.dp(a, 6), 0);
            r.addView(ring, rl);
            more = Ui.iconButton(a, "", new View.OnClickListener() {
                public void onClick(View v) { if (card != null) quickActions(card); }
            });
            android.graphics.drawable.Drawable d = getDrawable(R.drawable.ic_more).mutate();
            d.setTint(Ui.SUB);
            android.graphics.drawable.LayerDrawable ld = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{Ui.pressable(a, null, Ui.dp(a, 24)), d});
            ld.setLayerGravity(1, Gravity.CENTER);
            ld.setLayerSize(1, Ui.dp(a, 22), Ui.dp(a, 22));
            more.setBackground(ld);
            more.setContentDescription("More");
            more.setFocusable(false);
            r.addView(more, Ui.lp(Ui.dp(a, 44), Ui.dp(a, 44)));
            cell.addView(r, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        }

        void bind(Card c, boolean codes) {
            MainActivity a = MainActivity.this;
            if (card != c) {
                iconBox.removeAllViews();
                iconBox.addView(Ui.cardIcon(a, c, 40));
            }
            card = c;
            title.setText(c.title.length() == 0 ? "(untitled)" : c.title);
            String s = c.template ? c.fields.size() + " fields" : c.subtitle();
            sub.setText(s);
            sub.setVisibility(s.length() > 0 ? View.VISIBLE : View.GONE);
            String b = "";
            if (!codes) {
                if (!c.template && Prefs.showWarnings(a)) {
                    if (Audit.isExpired(c, System.currentTimeMillis())) b += "⏰";
                    if (Audit.hasWeakPassword(c) || Audit.isReused(c, reused)) b += "⚠";
                }
                if (c.favorite) b += " ★";
            }
            badges.setText(b);
            badges.setVisibility(b.length() > 0 ? View.VISIBLE : View.GONE);
            Totp tp = null;
            if (codes) {
                Field f = c.first(Field.OTP);
                tp = f == null ? null : Totp.parse(f.value);
            }
            if (tp != null) {
                long now = System.currentTimeMillis();
                String cd = tp.code(now);
                if (cd.length() == 6) cd = cd.substring(0, 3) + " " + cd.substring(3);
                code.setText(cd);
                ring.frac = tp.secondsLeft(now) / (float) tp.period;
                ring.invalidate();
            }
            code.setVisibility(tp != null ? View.VISIBLE : View.GONE);
            ring.setVisibility(tp != null ? View.VISIBLE : View.GONE);
            more.setVisibility(codes ? View.GONE : View.VISIBLE);
        }
    }
}
