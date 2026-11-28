package fr.video.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;

public final class MainActivity extends Activity {
    private static final String HOME = "https://anime-sama.to/";
    private final Map<String, MediaTransfer.Source> sources = new LinkedHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final MediaTransfer transfer = new MediaTransfer(uri ->
        CookieManager.getInstance().getCookie(uri.toString()));
    private volatile int page;
    private WebView browser;
    private EditText address;
    private TextView status;
    private Button download;
    private boolean busy;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(dp(12), 0, dp(12), 0);
        root.addView(controls);
        address = new EditText(this);
        address.setSingleLine();
        address.setTextSize(14);
        address.setHint("Adresse HTTPS");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_GO) return false;
            navigate();
            return true;
        });
        controls.addView(address, new LinearLayout.LayoutParams(0, dp(54), 1));
        Button open = new Button(this);
        open.setText("Ouvrir");
        open.setOnClickListener(view -> navigate());
        controls.addView(open);

        browser = new WebView(this);
        browser.getSettings().setJavaScriptEnabled(true);
        browser.getSettings().setDomStorageEnabled(true);
        browser.getSettings().setSupportMultipleWindows(true);
        browser.getSettings().setAllowFileAccess(false);
        browser.getSettings().setAllowContentAccess(false);
        browser.setWebChromeClient(new WebChromeClient());
        CookieManager.getInstance().setAcceptThirdPartyCookies(browser, true);
        browser.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!"https".equalsIgnoreCase(request.getUrl().getScheme())) return true;
                if (!request.isForMainFrame() || view.getUrl() == null) return false;
                String currentHost = Uri.parse(view.getUrl()).getHost();
                String destinationHost = request.getUrl().getHost();
                return currentHost != null && !currentHost.equalsIgnoreCase(destinationHost);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                page++;
                sources.clear();
                address.setText(url);
                if (!busy) status.setText("Lance un épisode, puis touche Vidéos.");
            }

            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view,
                    WebResourceRequest request) {
                if ("GET".equals(request.getMethod())) {
                    String url = request.getUrl().toString();
                    String kind = MediaTransfer.kind(url, null);
                    if (kind.isEmpty() && "video".equals(header(request, "Sec-Fetch-Dest"))) kind = "video";
                    if (!kind.isEmpty()) {
                        String referer = header(request, "Referer");
                        String origin = header(request, "Origin");
                        String mediaReferrer = referer.isEmpty() && origin.startsWith("https://")
                            ? origin + "/" : referer;
                        String detectedKind = kind;
                        int currentPage = page;
                        runOnUiThread(() -> {
                            if (currentPage == page) remember(url, detectedKind, mediaReferrer, null);
                        });
                    }
                }
                return null;
            }
        });
        browser.setDownloadListener((url, userAgent, disposition, mime, size) ->
            remember(url, MediaTransfer.kind(url, mime), "", userAgent));
        root.addView(browser, new LinearLayout.LayoutParams(-1, 0, 1));

        status = new TextView(this);
        status.setPadding(dp(16), dp(8), dp(16), 0);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(status);
        download = new Button(this);
        download.setText("Vidéos détectées");
        download.setOnClickListener(view -> collectFromDocument());
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(-1, -2);
        buttonParams.setMargins(dp(12), 0, dp(12), dp(8));
        root.addView(download, buttonParams);

        browser.requestFocus();
        if (state == null || browser.restoreState(state) == null) {
            String destination = intentAddress(getIntent());
            browser.loadUrl(destination == null ? HOME : destination);
        }
    }

    private static String intentAddress(Intent intent) {
        if (!Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getData() == null) return null;
        String address = intent.getDataString();
        try {
            return MediaTransfer.https(URI.create(address)) ? address : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String header(WebResourceRequest request, String name) {
        return request.getRequestHeaders().entrySet().stream()
            .filter(entry -> entry.getKey().equalsIgnoreCase(name))
            .map(Map.Entry::getValue).findFirst().orElse("");
    }

    private static boolean isMasterPlaylist(MediaTransfer.Source source) {
        String path = source.uri().getPath().toLowerCase(Locale.ROOT);
        return source.kind().equals("m3u8") && path.endsWith("/master.m3u8");
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void navigate() {
        String destination = address.getText().toString().trim();
        if (!destination.contains("://")) destination = "https://" + destination;
        try {
            if (!MediaTransfer.https(URI.create(destination))) throw new IllegalArgumentException();
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(address.getWindowToken(), 0);
            address.clearFocus();
            browser.loadUrl(destination);
        } catch (IllegalArgumentException e) {
            status.setText("Entre une adresse HTTPS valide.");
        }
    }

    private void remember(String address, String kind, String referrer, String userAgent) {
        if (isDestroyed() || kind.isEmpty() || sources.containsKey(address) || sources.size() >= 100) return;
        URI uri;
        try {
            uri = URI.create(address);
        } catch (IllegalArgumentException e) {
            return;
        }
        if (!MediaTransfer.https(uri)) return;
        String pageUrl = browser.getUrl();
        if (referrer.isEmpty() && pageUrl != null) {
            URI top = URI.create(pageUrl);
            if (MediaTransfer.https(top)) {
                referrer = (top.getRawAuthority().equalsIgnoreCase(uri.getRawAuthority())
                    ? top.toString().split("#", 2)[0] : "https://" + top.getRawAuthority() + "/");
            }
        }
        sources.put(address, new MediaTransfer.Source(uri, referrer,
            userAgent == null ? browser.getSettings().getUserAgentString() : userAgent, kind));
        if (!busy && !isSubtitle(kind)) status.setText("Vidéo détectée. Choisis-la pour l’enregistrer.");
    }

    private static boolean isSubtitle(String kind) {
        return "vtt".equals(kind) || "srt".equals(kind);
    }

    private void collectFromDocument() {
        String script = """
            (() => {
              const found = [];
              function scan(win) {
                try {
                  const doc = win.document;
                  for (const video of doc.querySelectorAll('video')) {
                    const url = video.currentSrc || video.src;
                    if (url && url.startsWith('https:'))
                      found.push([url, video.videoWidth, video.videoHeight, doc.URL]);
                    for (const track of video.querySelectorAll('track[src]'))
                      if (track.src.startsWith('https:'))
                        found.push([track.src, 0, 0, doc.URL, new URL(track.src).pathname.toLowerCase().endsWith('.srt') ? '' : 'text/vtt']);
                  }
                  for (let i = 0; i < win.frames.length && found.length < 100; i++)
                    scan(win.frames[i]);
                } catch (_) {}
              }
              scan(window);
              return found;
            })()
            """;
        browser.evaluateJavascript(script, value -> {
            Map<String, String> resolutions = new LinkedHashMap<>();
            try {
                JSONArray found = new JSONArray(value);
                for (int i = 0; i < found.length(); i++) {
                    JSONArray item = found.getJSONArray(i);
                    String url = item.getString(0);
                    String kind = MediaTransfer.kind(url, item.optString(4));
                    int height = item.optInt(2);
                    if (height > 0) resolutions.put(url, height + "p");
                    remember(url, kind.isEmpty() ? "video" : kind, item.optString(3), null);
                }
            } catch (org.json.JSONException ignored) {
                // Cross-origin embedded players can still be found from network requests.
            }
            chooseMedia(resolutions);
        });
    }

    private void chooseMedia(Map<String, String> resolutions) {
        List<MediaTransfer.Source> videos = new ArrayList<>();
        List<MediaTransfer.Source> subtitles = new ArrayList<>();
        for (MediaTransfer.Source source : sources.values()) {
            (isSubtitle(source.kind()) ? subtitles : videos).add(source);
        }
        Collections.reverse(videos);
        videos.sort(java.util.Comparator.comparingInt(source -> isMasterPlaylist(source) ? 0 : 1));
        if (videos.isEmpty()) {
            status.setText("Aucune vidéo détectée. Lance la lecture ou essaie un autre lecteur.");
            return;
        }

        String[] labels = new String[videos.size()];
        for (int i = 0; i < videos.size(); i++) {
            var source = videos.get(i);
            String quality = resolutions.get(source.uri().toString());
            labels[i] = describe(source) + (isMasterPlaylist(source) ? " · qualité maximale" : quality == null ? "" : " · " + quality);
        }
        new AlertDialog.Builder(this).setTitle("Choisir la vidéo")
            .setItems(labels, (dialog, item) -> chooseSubtitles(videos.get(item), subtitles))
            .setNegativeButton("Annuler", null).show();
    }

    private String describe(MediaTransfer.Source source) {
        String path = source.uri().getPath();
        String file = path.substring(path.lastIndexOf('/') + 1);
        if (file.length() > 48) file = file.substring(0, 45) + "…";
        return source.uri().getHost() + " · " + source.kind().toUpperCase(Locale.ROOT)
            + (file.isEmpty() ? "" : " · " + file);
    }

    private void chooseSubtitles(MediaTransfer.Source video, List<MediaTransfer.Source> tracks) {
        if (tracks.isEmpty()) {
            new AlertDialog.Builder(this).setTitle("Télécharger la vidéo")
                .setMessage("Aucune piste séparée détectée. Les sous-titres intégrés à la vidéo sont conservés.")
                .setPositiveButton("Télécharger", (dialog, item) -> save(video, new ArrayList<>()))
                .setNegativeButton("Annuler", null).show();
            return;
        }
        boolean[] selected = new boolean[tracks.size()];
        String[] labels = tracks.stream().map(this::describe).toArray(String[]::new);
        new AlertDialog.Builder(this).setTitle("Choisir les pistes de sous-titres")
            .setMultiChoiceItems(labels, selected, (dialog, index, checked) -> selected[index] = checked)
            .setPositiveButton("Télécharger", (dialog, item) -> {
                List<MediaTransfer.Source> included = new ArrayList<>();
                for (int i = 0; i < tracks.size(); i++) if (selected[i]) included.add(tracks.get(i));
                save(video, included);
            }).setNegativeButton("Annuler", null).show();
    }

    private void save(MediaTransfer.Source video, List<MediaTransfer.Source> tracks) {
        if (busy) return;
        busy = true;
        download.setEnabled(false);
        String pageTitle = browser.getTitle();
        String title = pageTitle == null ? "" : pageTitle.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").trim();
        if (title.isEmpty()) title = "Vidéo";
        if (title.length() > 70) title = title.substring(0, 70);
        String base = title + " " + new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT)
            .format(new java.util.Date());
        status.setText("Téléchargement en cours. Garde cette appli ouverte.");
        worker.execute(() -> {
            List<Uri> files = new ArrayList<>();
            File[] transport = new File[1];
            try {
                MediaTransfer.Result result = transfer.save(video, file -> {
                    if (!file.extension().equals("ts")) return pendingFile(base, file, files);
                    transport[0] = File.createTempFile("stream-", ".ts", getCacheDir());
                    return new FileOutputStream(transport[0]);
                }, this::updateStatus);
                if (transport[0] != null) {
                    updateStatus("Préparation du fichier MP4…");
                    Uri uri = createPendingFile(base, new MediaTransfer.Result("mp4", "video/mp4", ""), files);
                    try (var descriptor = getContentResolver().openFileDescriptor(uri, "rw")) {
                        if (descriptor == null) throw new IOException("Impossible de créer le MP4.");
                        TsToMp4.copy(transport[0], descriptor.getFileDescriptor());
                    }
                }
                for (int i = 0; i < tracks.size(); i++) {
                    String name = tracks.size() == 1 ? base : base + "." + (i + 1);
                    transfer.save(tracks.get(i), file -> pendingFile(name, file, files), progress -> {});
                }
                ContentValues visible = new ContentValues();
                visible.put(MediaStore.Downloads.IS_PENDING, 0);
                for (Uri uri : files) {
                    if (getContentResolver().update(uri, visible, null, null) != 1) {
                        throw new IOException("Publication du fichier impossible.");
                    }
                }
                finishDownload("Enregistré dans Téléchargements"
                    + (result.quality().isEmpty() ? "." : " · " + result.quality() + "."));
            } catch (IOException | RuntimeException e) {
                for (Uri uri : files) {
                    try { getContentResolver().delete(uri, null, null); }
                    catch (RuntimeException ignored) {}
                }
                String message = e.getLocalizedMessage();
                finishDownload("Échec du téléchargement" + (message == null ? "." : " · " + message));
            } finally {
                if (transport[0] != null) transport[0].delete();
            }
        });
    }

    private OutputStream pendingFile(String base, MediaTransfer.Result file, List<Uri> files) throws IOException {
        Uri uri = createPendingFile(base, file, files);
        OutputStream output = getContentResolver().openOutputStream(uri, "w");
        if (output == null) throw new IOException("Impossible d’ouvrir le fichier.");
        return output;
    }

    private Uri createPendingFile(String base, MediaTransfer.Result file, List<Uri> files) throws IOException {
        ContentValues metadata = new ContentValues();
        metadata.put(MediaStore.Downloads.DISPLAY_NAME, base + "." + file.extension());
        metadata.put(MediaStore.Downloads.MIME_TYPE, file.mime());
        metadata.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Video Android");
        metadata.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, metadata);
        if (uri == null) throw new IOException("Impossible de créer le fichier.");
        files.add(uri);
        return uri;
    }

    private void updateStatus(String message) {
        runOnUiThread(() -> {
            if (!isDestroyed()) status.setText(message);
        });
    }

    private void finishDownload(String message) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            busy = false;
            download.setEnabled(true);
            status.setText(message);
        });
    }

    @Override
    public void onBackPressed() {
        if (browser.canGoBack()) browser.goBack();
        else if (busy) status.setText("Le téléchargement est encore en cours.");
        else super.onBackPressed();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        browser.saveState(state);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        ((LinearLayout) browser.getParent()).removeView(browser);
        browser.destroy();
        super.onDestroy();
    }
}
