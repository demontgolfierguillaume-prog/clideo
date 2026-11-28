package fr.video.mobile;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static fr.video.mobile.ClideoStyle.*;

final class TransferPanel {
    private static final Pattern PERCENT = Pattern.compile("(\\d{1,3})\\s*%$");
    private static final Pattern SEGMENTS = Pattern.compile("^Segments (\\d{1,10}) / (\\d{1,10})$");

    private final Context context;
    private final FrameLayout root;
    private final LinearLayout list;
    private final ScrollView scroll;
    private final LinearLayout empty;
    private final Map<String, Card> cards = new HashMap<>();

    TransferPanel(Context context, Runnable openBrowser) {
        this.context = context;
        root = new FrameLayout(context);
        root.setBackgroundColor(BACKGROUND);
        scroll = new ScrollView(context);
        scroll.setClipToPadding(false);
        scroll.setPadding(dp(16), dp(10), dp(16), dp(16));
        list = column();
        scroll.addView(list, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        empty = column();
        empty.setPadding(dp(24), dp(16), dp(24), dp(16));
        empty.setGravity(Gravity.CENTER);
        TextView heading = label(context, "Aucun transfert", 20, TEXT, true);
        heading.setAccessibilityHeading(true);
        empty.addView(heading);
        TextView help = label(context, "Les vidéos que tu télécharges s’affichent ici.", 14, MUTED, false);
        help.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams helpParams = new LinearLayout.LayoutParams(-2, -2);
        helpParams.topMargin = dp(6);
        helpParams.bottomMargin = dp(16);
        empty.addView(help, helpParams);
        Button browse = button(context, "Ouvrir le navigateur");
        browse.setPadding(dp(16), 0, dp(16), 0);
        paintButton(browse, PANEL, ACCENT);
        browse.setOnClickListener(view -> openBrowser.run());
        empty.addView(browse, new LinearLayout.LayoutParams(-2, dp(48)));
        root.addView(empty, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
    }

    View view() {
        return root;
    }

    void update(List<DownloadService.Row> rows) {
        empty.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
        scroll.setVisibility(rows.isEmpty() ? View.GONE : View.VISIBLE);
        Set<String> current = new HashSet<>();
        for (DownloadService.Row row : rows) current.add(row.id());
        Iterator<Map.Entry<String, Card>> old = cards.entrySet().iterator();
        while (old.hasNext()) {
            Map.Entry<String, Card> entry = old.next();
            if (!current.contains(entry.getKey())) {
                list.removeView(entry.getValue().view);
                old.remove();
            }
        }
        for (int i = 0; i < rows.size(); i++) {
            DownloadService.Row row = rows.get(i);
            Card card = cards.get(row.id());
            if (card == null) {
                card = new Card(row.id(), row.title());
                cards.put(row.id(), card);
            }
            if (list.indexOfChild(card.view) != i) {
                if (card.view.getParent() == list) list.removeView(card.view);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
                params.bottomMargin = dp(10);
                list.addView(card.view, i, params);
            }
            card.update(row);
        }
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private int dp(int value) {
        return ClideoStyle.dp(context, value);
    }

    private final class Card {
        private final LinearLayout view = column();
        private final TextView state;
        private final ProgressBar bar;
        private final TextView detail;
        private final LinearLayout actions;
        private final Button pauseOrResume;
        private final Button cancel;
        private DownloadService.State currentState;

        Card(String id, String title) {
            view.setBackground(surface(context, PANEL, 16));
            view.setPadding(dp(14), dp(12), dp(14), dp(9));
            TextView name = label(context, title, 17, TEXT, true);
            name.setAccessibilityHeading(true);
            view.addView(name);
            state = label(context, "", 14, ACCENT, true);
            state.setPadding(0, dp(4), 0, 0);
            view.addView(state);
            detail = label(context, "", 13, MUTED, false);
            view.addView(detail);
            bar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(100);
            bar.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
            bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
            bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams meter = new LinearLayout.LayoutParams(-1, dp(5));
            meter.topMargin = dp(10);
            view.addView(bar, meter);

            actions = new LinearLayout(context);
            actions.setGravity(Gravity.END);
            LinearLayout.LayoutParams actionRow = new LinearLayout.LayoutParams(-1, -2);
            actionRow.topMargin = dp(4);
            view.addView(actions, actionRow);
            pauseOrResume = button(context, "");
            pauseOrResume.setPadding(dp(10), 0, dp(10), 0);
            LinearLayout.LayoutParams firstButton = new LinearLayout.LayoutParams(-2, dp(48));
            firstButton.setMarginEnd(dp(6));
            actions.addView(pauseOrResume, firstButton);
            pauseOrResume.setOnClickListener(view -> {
                if (currentState == DownloadService.State.PAUSED) DownloadService.resume(id);
                else DownloadService.pause(id);
            });
            cancel = button(context, "Annuler");
            cancel.setPadding(dp(10), 0, dp(10), 0);
            paintButton(cancel, PANEL, TEXT);
            cancel.setContentDescription("Annuler " + title);
            cancel.setOnClickListener(view -> new AlertDialog.Builder(context)
                .setTitle("Annuler le téléchargement ?")
                .setMessage(title)
                .setNegativeButton("Garder", null)
                .setPositiveButton("Annuler le téléchargement", (dialog, which) -> DownloadService.cancel(id))
                .show());
            actions.addView(cancel, new LinearLayout.LayoutParams(-2, dp(48)));
        }

        void update(DownloadService.Row row) {
            DownloadService.State transferState = row.state();
            boolean resumed = transferState == DownloadService.State.RUNNING;
            boolean paused = transferState == DownloadService.State.PAUSED;
            if (currentState != transferState) {
                currentState = transferState;
                String status = switch (transferState) {
                    case WAITING -> "En attente";
                    case RUNNING -> "En cours";
                    case PAUSED -> "En pause";
                    case CANCELLING -> "Annulation en cours…";
                    case DONE -> "Terminé";
                    case FAILED -> "Échec";
                    case CANCELLED -> "Annulé";
                };
                state.setText(status);
                state.setTextColor(resumed || transferState == DownloadService.State.DONE ? ACCENT : MUTED);
                boolean canAct = resumed || paused || transferState == DownloadService.State.WAITING;
                actions.setVisibility(canAct ? View.VISIBLE : View.GONE);
                String action = paused ? "Reprendre" : "Mettre en pause";
                pauseOrResume.setText(action);
                pauseOrResume.setContentDescription(action + " " + row.title());
                paintButton(pauseOrResume, paused ? ACCENT : BACKGROUND, paused ? ACCENT_TEXT : TEXT);
            }

            String message = row.detail();
            boolean hasDetail = message != null && !message.isEmpty()
                && !message.contentEquals(state.getText());
            detail.setVisibility(hasDetail ? View.VISIBLE : View.GONE);
            if (hasDetail && !message.contentEquals(detail.getText())) detail.setText(message);
            int percent = progressOf(message);
            bar.setVisibility(resumed || paused && percent >= 0 ? View.VISIBLE : View.GONE);
            if (resumed || paused && percent >= 0) {
                bar.setIndeterminate(percent < 0);
                if (percent >= 0) bar.setProgress(percent);
            }
        }
    }

    private static int progressOf(String detail) {
        if (detail == null) return -1;
        Matcher percentage = PERCENT.matcher(detail);
        if (percentage.find()) return Math.min(100, Integer.parseInt(percentage.group(1)));
        Matcher segments = SEGMENTS.matcher(detail);
        if (!segments.matches()) return -1;
        long current = Long.parseLong(segments.group(1));
        long total = Long.parseLong(segments.group(2));
        return total > 0 ? (int) Math.min(100, current * 100 / total) : -1;
    }
}
