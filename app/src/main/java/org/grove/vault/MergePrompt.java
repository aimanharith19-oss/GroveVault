package org.grove.vault;

import android.app.Activity;
import android.content.DialogInterface;

import org.grove.vault.core.Card;
import org.grove.vault.core.Dedupe;
import org.grove.vault.core.Field;

/**
 * Before a new login is saved: if the vault already has the same username + password (e.g. one Google account on
 * many sites), or the same username on the same site, offer to merge into that card instead of adding a duplicate.
 */
public final class MergePrompt {
    private MergePrompt() {}

    /** Calls asNew to save the card as a new one, or merged(existing) after merging into an existing card. */
    public static void check(final Activity a, final Card incoming, final Runnable asNew, final Ui.Cb<Card> merged) {
        if (!Prefs.p(a).getBoolean("merge_ask", true) || Session.vault() == null) { asNew.run(); return; }
        final Card same = Dedupe.sameLogin(Session.vault(), incoming);
        final Card site = same == null ? Dedupe.sameSiteUser(Session.vault(), incoming) : null;
        if (same == null && site == null) { asNew.run(); return; }
        final Card target = same != null ? same : site;
        String msg = same != null
                ? "“" + target.title + "” already has this username and password. Merge so one card covers both sites?"
                : "“" + target.title + "” is already saved for this site with the same username. Update its password instead of adding another card?";
        Ui.dialog(a, same != null ? "Already saved" : "Login already exists")
                .setMessage(msg)
                .setPositiveButton(same != null ? "Merge" : "Update", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (same == null) {
                            Field f = target.first(Field.PASSWORD);
                            if (f == null) target.fields.add(f = new Field("Password", Field.PASSWORD, ""));
                            f.update(incoming.password()); // old password goes to history
                            for (Field pf : incoming.fields) if (Field.PASSWORD.equals(pf.type)) pf.value = incoming.password();
                        }
                        Dedupe.absorb(target, incoming);
                        if (Session.saveOrToast(a)) merged.on(target);
                    }
                })
                .setNegativeButton("Save as new", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { asNew.run(); }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    public void onCancel(DialogInterface d) { }
                })
                .show();
    }
}
