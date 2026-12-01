package fr.video.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.format.Formatter;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONException;

import static fr.video.mobile.ClideoStyle.*;

public final class StreamingSearchActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private StreamingCatalog catalog;
    private EditText query;
    private EditText language;
    private TextView status;
    private LinearLayout results;
    private ScrollView scroll;
    private Future<?> pending;
    private int revision;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = column();
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll);
        LinearLayout content = column();
        content.setPadding(size(16), size(10), size(16), size(20));
        content.setFocusableInTouchMode(true);
        scroll.addView(content);

        Button back = actionButton("Retour", PANEL, TEXT);
        back.setOnClickListener(view -> finish());
        append(content, back, 0);
        TextView heading = label(this, "Titres à télécharger", 27, TEXT, true);
        heading.setAccessibilityHeading(true);
        append(content, heading, 16);
        query = field("Titre du film ou de la série", 160);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        query.setOnEditorActionListener((view, action, key) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            search();
            return true;
        });
        append(content, query, 10);
        language = field("Langue audio (facultative, ex. fr)", 2);
        language.setText(getPreferences(MODE_PRIVATE).getString("downloadLanguage", ""));
        append(content, language, 8);
        Button submit = actionButton("Rechercher", ACCENT, ACCENT_TEXT);
        submit.setOnClickListener(view -> search());
        append(content, submit, 10);

        status = label(this, "Les résultats apparaissent après vérification du fichier. Essaie « Nosferatu » ou « La Nuit des morts-vivants ».",
            14, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        append(content, status, 12);
        results = column();
        append(content, results, 2);
        content.requestFocus();
    }

    private void search() {
        String title = query.getText().toString().trim();
        if (StreamingCatalog.normalize(title).isEmpty()) {
            query.setError("Saisis un titre.");
            return;
        }
        String audio = language.getText().toString().trim().toLowerCase(Locale.ROOT);
        if (!audio.isEmpty() && !Arrays.asList(Locale.getISOLanguages()).contains(audio)) {
            language.setError("Code langue à deux lettres, par exemple fr ou en.");
            return;
        }
        getPreferences(MODE_PRIVATE).edit().putString("downloadLanguage", audio).apply();
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
            .hideSoftInputFromWindow(query.getWindowToken(), 0);
        if (pending != null) pending.cancel(true);
        int request = ++revision;
        results.removeAllViews();
        status.setText("Vérification des fichiers vidéo…");
        pending = worker.submit(() -> {
            try {
                var response = catalog().search(title, audio);
                deliver(request, () -> render(response, audio));
            } catch (IOException | JSONException failure) {
                deliver(request, () -> status.setText("L’index intégré est illisible."));
            }
        });
    }

    private void render(StreamingCatalog.SearchResult response, String audio) {
        String message;
        if (response.films().isEmpty()) {
            message = audio.isEmpty()
                ? "Aucun fichier gratuit vérifié pour ce titre."
                : "Aucun fichier gratuit vérifié avec cette langue audio.";
        } else {
            message = response.films().size() == 1 ? "1 fichier vérifié" : response.films().size() + " fichiers vérifiés";
        }
        if (response.unavailable()) message += "\nCertaines sources n’ont pas pu être vérifiées. Réessaie dans un instant.";
        status.setText(message);
        for (StreamingCatalog.Verified video : response.films()) {
            var film = video.film();
            LinearLayout card = column();
            card.setBackground(surface(this, PANEL, 13));
            card.setPadding(size(12), size(10), size(12), size(10));
            card.addView(label(this, film.title() + (film.year() > 0 ? " (" + film.year() + ")" : ""), 17, TEXT, true));
            append(card, label(this, film.provider() + " · " + film.minutes() + " min · "
                + film.height() + "p · " + Formatter.formatFileSize(this, video.bytes()), 14, MUTED, false), 4);
            append(card, label(this, "Audio : " + audioLabel(film.audio()), 14, MUTED, false), 4);
            Button save = actionButton("Télécharger gratuitement", ACCENT, ACCENT_TEXT);
            save.setOnClickListener(view -> confirmDownload(video));
            append(card, save, 8);
            Button play = actionButton("Visionner la vidéo", PANEL, ACCENT);
            play.setOnClickListener(view -> PlaybackActivity.openStream(this,
                new MediaTransfer.Source(film.file(), film.source().toString(), StreamingCatalog.USER_AGENT, video.kind()),
                film.title()));
            append(card, play, 6);
            Button source = actionButton("Ouvrir la page dans Clideo", BACKGROUND, TEXT);
            source.setOnClickListener(view -> openSource(film));
            append(card, source, 6);
            append(results, card, 8);
        }
        scroll.post(() -> scroll.smoothScrollTo(0, Math.max(0, status.getTop() - size(8))));
    }

    private static String audioLabel(String language) {
        if (language.isEmpty()) return "Non renseigné";
        if ("zxx".equals(language)) return "Sans dialogue";
        return new Locale(language).getDisplayLanguage(Locale.FRENCH);
    }

    private void confirmDownload(StreamingCatalog.Verified video) {
        var film = video.film();
        new AlertDialog.Builder(this).setTitle("Télécharger " + film.title() + " ?")
            .setMessage(Formatter.formatFileSize(this, video.bytes()) + " seront ajoutés aux téléchargements de Clideo.")
            .setNegativeButton("Annuler", null)
            .setPositiveButton("Télécharger", (dialog, choice) -> {
                try {
                    DownloadService.enqueue(this, film.title(),
                        new MediaTransfer.Source(film.file(), film.source().toString(), StreamingCatalog.USER_AGENT, video.kind()),
                        Collections.emptyList(), 0);
                    startActivity(new Intent(this, MainActivity.class).setAction(DownloadService.OPEN_DOWNLOADS)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                } catch (RuntimeException failure) {
                    status.setText("Impossible de démarrer le téléchargement.");
                }
            }).show();
    }

    private void openSource(StreamingCatalog.Candidate film) {
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(film.source().toString()), this, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private StreamingCatalog catalog() throws IOException, JSONException {
        if (catalog == null) {
            try (var index = getAssets().open("streaming-catalog.json")) {
                catalog = new StreamingCatalog(index);
            }
        }
        return catalog;
    }

    private void deliver(int request, Runnable render) {
        runOnUiThread(() -> {
            if (!isDestroyed() && !isFinishing() && revision == request) render.run();
        });
    }

    private int size(int value) { return dp(this, value); }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private void append(LinearLayout parent, View child, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = size(gap);
        parent.addView(child, params);
    }

    private Button actionButton(String text, int background, int foreground) {
        Button button = button(this, text);
        button.setMinimumHeight(size(44));
        paintButton(button, background, foreground);
        return button;
    }

    private EditText field(String hint, int maxLength) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setTextColor(TEXT);
        field.setHintTextColor(MUTED);
        field.setHint(hint);
        field.setFilters(new InputFilter[] { new InputFilter.LengthFilter(maxLength) });
        field.setBackground(surface(this, PANEL, 13));
        field.setPadding(size(12), size(11), size(12), size(11));
        return field;
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
