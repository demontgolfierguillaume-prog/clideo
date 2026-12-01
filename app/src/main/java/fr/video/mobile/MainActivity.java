package fr.video.mobile;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.View;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;

import static fr.video.mobile.ClideoStyle.*;

public final class MainActivity extends Activity {
    private static final String HOME = "https://anime-sama.to/";
    private enum Tab { BROWSER, LIBRARY, TRANSFERS }
    private final Map<String, MediaTransfer.Source> sources = new LinkedHashMap<>();
    private final Runnable transferObserver = this::showTransferProgress;
    private volatile int page;
    private boolean dashObserved;
    private int observedMessages;
    private final Map<String, Long> sourceTimes = new HashMap<>();
    private final Map<URI, YouTubePage.Candidate> youtubeTracks = new LinkedHashMap<>();
    private volatile String youtubeVideoId = "";
    private final java.util.concurrent.ExecutorService qualityWorker = Executors.newSingleThreadExecutor();
    private SeasonBatch season;
    private Button seasonButton;
    private boolean choosingSeason;
    private WebView browser;
    private FrameLayout pages;
    private TextView seasonStatus;
    private String pendingSeasonReport = "";
    private List<String> missingSeasonEpisodes = java.util.Collections.emptyList();
    private boolean activityResumed;
    private float swipeX;
    private float swipeY;
    private boolean swipeCandidate;
    private boolean swipeIntercepted;
    private Tab swipeTarget;
    private int swipeDirection;
    private VelocityTracker swipeVelocity;
    private ValueAnimator swipeAnimator;
    private EditText address;
    private TextView status;
    private TextView libraryStatus;
    private Button download;
    private Button watchOnline;
    private boolean mutedForPlayback;
    private WebAdFilter adFilter;
    private Button adToggle;
    private volatile boolean adsBlocked = true;
    private final java.util.concurrent.ExecutorService adWorker = Executors.newSingleThreadExecutor();
    private Button browserTab;
    private Button libraryTab;
    private Button transfersTab;
    private LinearLayout browserPage;
    private LinearLayout libraryPage;
    private ProgressBar progress;
    private DownloadLibrary library;
    private Tab selectedTab = Tab.BROWSER;
    private TransferPanel transferPanel;
    private long shownLibraryRevision;
    private Button transfersButton;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        adFilter = new WebAdFilter(this);
        adWorker.execute(adFilter::loadAndRefresh);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BACKGROUND);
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

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(6), dp(16), dp(8));
        root.addView(header);
        ImageView mark = new ImageView(this);
        mark.setImageResource(getApplicationInfo().icon);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(mark, new LinearLayout.LayoutParams(dp(42), dp(42)));

        TextView title = label(this, "Clideo", 25, TEXT, true);
        title.setAccessibilityHeading(true);
        title.setPadding(dp(6), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        adToggle = button(this, "Bloqueur de pubs");
        paintButton(adToggle, PANEL, ACCENT);
        adToggle.setOnClickListener(view -> chooseAdProtection());
        header.addView(adToggle, new LinearLayout.LayoutParams(-2, dp(40)));

        seasonStatus = label(this, "", 13, ACCENT, false);
        seasonStatus.setPadding(dp(16), dp(5), dp(16), dp(7));
        seasonStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        seasonStatus.setVisibility(View.GONE);
        seasonStatus.setOnClickListener(view -> {
            selectTab(Tab.BROWSER);
            showSeasonReport();
        });
        root.addView(seasonStatus, new LinearLayout.LayoutParams(-1, -2));

        pages = new FrameLayout(this);
        root.addView(pages, new LinearLayout.LayoutParams(-1, 0, 1));
        browserPage = new LinearLayout(this);
        browserPage.setOrientation(LinearLayout.VERTICAL);
        browserPage.setBackgroundColor(BACKGROUND);
        pages.addView(browserPage, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(dp(12), 0, dp(12), dp(10));
        browserPage.addView(controls);
        Button back = button(this, "‹");
        back.setContentDescription("Page précédente");
        back.setTextSize(25);
        paintButton(back, PANEL, TEXT);
        back.setOnClickListener(view -> {
            if (browser.canGoBack()) browser.goBack();
        });
        controls.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));

        address = new EditText(this);
        address.setSingleLine();
        address.setTextSize(14);
        address.setHint("Rechercher ou saisir une adresse");
        address.setContentDescription("Recherche ou adresse du site");
        address.setTextColor(TEXT);
        address.setHintTextColor(MUTED);
        var addressBackground = surface(this, PANEL, 13);
        addressBackground.setStroke(dp(1), BORDER);
        address.setBackground(addressBackground);
        address.setPadding(dp(12), 0, dp(12), 0);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setSelectAllOnFocus(true);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setOnEditorActionListener((view, action, event) -> {
            if (event != null && (event.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER
                    || event.getKeyCode() == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                if (event.getAction() == android.view.KeyEvent.ACTION_UP) navigate();
                return true;
            }
            if (action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_SEARCH) {
                navigate();
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams addressParams = new LinearLayout.LayoutParams(0, dp(48), 1);
        addressParams.setMargins(dp(7), 0, dp(7), 0);
        controls.addView(address, addressParams);
        Button open = button(this, "Ouvrir");
        paintButton(open, PANEL, TEXT);
        open.setOnClickListener(view -> navigate());
        controls.addView(open, new LinearLayout.LayoutParams(dp(70), dp(48)));

        Button streaming = button(this, "Trouver un film ou une série");
        paintButton(streaming, PANEL, ACCENT);
        streaming.setOnClickListener(view ->
            startActivity(new Intent(this, StreamingSearchActivity.class)));
        LinearLayout.LayoutParams streamingParams = new LinearLayout.LayoutParams(-1, dp(44));
        streamingParams.setMargins(dp(12), 0, dp(12), dp(10));
        browserPage.addView(streaming, streamingParams);

        browser = new WebView(this);
        browser.getSettings().setJavaScriptEnabled(true);
        browser.getSettings().setDomStorageEnabled(true);
        browser.getSettings().setSupportMultipleWindows(false);
        browser.getSettings().setBuiltInZoomControls(true);
        browser.getSettings().setDisplayZoomControls(false);
        browser.getSettings().setAllowFileAccess(false);
        browser.getSettings().setAllowContentAccess(false);
        browser.setWebChromeClient(new WebChromeClient());
        installMediaObserver();
        CookieManager.getInstance().setAcceptThirdPartyCookies(browser, true);
        browser.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !BrowserAddress.isWebScheme(request.getUrl().getScheme())
                    || (adsBlocked && adFilter.blocks(request.getUrl()));
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                page++;
                adPageChanged(url);
                dashObserved = false;
                observedMessages = 0;
                sources.clear();
                sourceTimes.clear();
                youtubeVideoId = YouTubePage.videoId(url);
                youtubeTracks.clear();
                if (season != null) season.cancel();
                if (seasonButton != null) seasonButton.setVisibility(View.GONE);
                if (!address.hasFocus()) address.setText(url);
                status.setText("Lance une vidéo pour la détecter.");
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                String videoId = YouTubePage.videoId(url);
                if (!videoId.equals(youtubeVideoId)) {
                    youtubeVideoId = videoId;
                    youtubeTracks.clear();
                }
                if (url != null && !address.hasFocus()
                        && BrowserAddress.isWebScheme(Uri.parse(url).getScheme())) address.setText(url);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        android.webkit.WebResourceError error) {
                if (request.isForMainFrame()) {
                    status.setText("Page inaccessible. Vérifie l’adresse ou ta connexion.");
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (view == browser && seasonButton != null)
                    seasonButton.setVisibility(SeasonBatch.supports(url)
                        && Uri.parse(url).getPathSegments().size() >= 4 ? View.VISIBLE : View.GONE);
            }

            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view,
                    WebResourceRequest request) {
                if (adsBlocked && !request.isForMainFrame() && adFilter.blocks(request.getUrl())) {
                    return WebAdFilter.emptyResponse();
                }
                if ("GET".equals(request.getMethod())) {
                    String url = request.getUrl().toString();
                    if (YouTubePage.isMediaRequest(request.getUrl())) {
                        String videoId = youtubeVideoId;
                        int generation = page;
                        YouTubeStreams.Track track = YouTubePage.parseObserved(url);
                        if (track != null && !videoId.isEmpty()) {
                            String referrer = header(request, "Referer");
                            String agent = header(request, "User-Agent");
                            runOnUiThread(() -> {
                                if (!isDestroyed() && generation == page && videoId.equals(youtubeVideoId))
                                    rememberYouTube(track, referrer, agent);
                            });
                        }
                        return null;
                    }
                    String kind = MediaTransfer.kind(url, null);
                    if (kind.isEmpty()) kind = MediaTransfer.kind(url, header(request, "Accept"));
                    if (kind.isEmpty() && "video".equalsIgnoreCase(header(request, "Sec-Fetch-Dest"))) kind = "video";
                    if (!kind.isEmpty()) {
                        String referer = header(request, "Referer");
                        String origin = header(request, "Origin");
                        String mediaReferrer = referer.isEmpty() && origin.startsWith("https://")
                            ? origin + "/" : referer;
                        String detectedKind = kind;
                        int currentPage = page;
                        long captured = System.currentTimeMillis();
                        runOnUiThread(() -> {
                            if (currentPage == page) remember(url, detectedKind, mediaReferrer, null, captured);
                        });
                    }
                }
                return null;
            }
        });
        browser.setDownloadListener((url, userAgent, disposition, mime, size) -> {
            String kind = MediaTransfer.kind(url, mime);
            if (kind.isEmpty()) {
                String filename = android.webkit.URLUtil.guessFileName(url, disposition, mime);
                kind = MediaTransfer.kind(filename.replace(" ", "%20"), null);
            }
            remember(url, kind, "", userAgent, System.currentTimeMillis());
        });
        browserPage.addView(browser, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(dp(12), dp(9), dp(12), dp(9));
        browserPage.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        status = label(this, "Lance une vidéo pour la détecter.", 13, MUTED, false);
        status.setPadding(dp(4), 0, dp(4), dp(7));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        actions.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        actions.addView(progress, new LinearLayout.LayoutParams(-1, dp(5)));
        transfersButton = button(this, "Transferts en cours");
        paintButton(transfersButton, PANEL, ACCENT);
        transfersButton.setVisibility(View.GONE);
        transfersButton.setOnClickListener(view -> showTransfers());
        actions.addView(transfersButton, new LinearLayout.LayoutParams(-1, dp(40)));
        LinearLayout mediaActions = new LinearLayout(this);
        actions.addView(mediaActions, new LinearLayout.LayoutParams(-1, dp(49)));
        watchOnline = button(this, "Visionner la vidéo");
        paintButton(watchOnline, PANEL, ACCENT);
        watchOnline.setOnClickListener(view -> collectFromDocument(true));
        mediaActions.addView(watchOnline, new LinearLayout.LayoutParams(0, -1, 1));
        download = button(this, "Télécharger la vidéo");
        paintButton(download, ACCENT, ACCENT_TEXT);
        download.setOnClickListener(view -> collectFromDocument(false));
        LinearLayout.LayoutParams mediaButton = new LinearLayout.LayoutParams(0, -1, 1);
        mediaButton.setMarginStart(dp(8));
        mediaActions.addView(download, mediaButton);
        season = new SeasonBatch(browser, () -> page);
        seasonButton = button(this, "Télécharger des épisodes");
        paintButton(seasonButton, PANEL, ACCENT);
        seasonButton.setVisibility(View.GONE);
        seasonButton.setOnClickListener(view -> chooseSeason());
        actions.addView(seasonButton, new LinearLayout.LayoutParams(-1, dp(42)));

        libraryPage = new LinearLayout(this);
        libraryPage.setOrientation(LinearLayout.VERTICAL);
        libraryPage.setBackgroundColor(BACKGROUND);
        libraryPage.setClickable(true);
        libraryStatus = label(this, "", 13, ACCENT, false);
        libraryStatus.setPadding(dp(16), dp(7), dp(16), dp(7));
        libraryStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        libraryStatus.setVisibility(View.GONE);
        libraryStatus.setOnClickListener(view -> showTransfers());
        libraryPage.addView(libraryStatus);
        library = new DownloadLibrary(this, entry ->
            PlaybackActivity.open(this, entry.uri(), entry.title(), entry.subtitles()));
        libraryPage.addView(library.view(), new LinearLayout.LayoutParams(-1, 0, 1));
        pages.addView(libraryPage, new FrameLayout.LayoutParams(-1, -1));
        transferPanel = new TransferPanel(this, () -> selectTab(Tab.BROWSER));
        transferPanel.view().setClickable(true);
        pages.addView(transferPanel.view(), new FrameLayout.LayoutParams(-1, -1));

        View divider = new View(this);
        divider.setBackgroundColor(BORDER);
        root.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout navigation = new LinearLayout(this);
        navigation.setPadding(dp(12), dp(8), dp(12), dp(8));
        root.addView(navigation);
        browserTab = makeTab(navigation, "Naviguer", Tab.BROWSER, true);
        libraryTab = makeTab(navigation, "Téléchargements", Tab.LIBRARY, true);
        transfersTab = makeTab(navigation, "Transferts", Tab.TRANSFERS, false);

        Tab initial = state == null ? Tab.BROWSER
            : Tab.valueOf(state.getString("tab", Tab.BROWSER.name()));
        if (state == null && DownloadService.OPEN_DOWNLOADS.equals(getIntent().getAction())) {
            initial = Tab.TRANSFERS;
        }
        selectTab(initial);
        if (selectedTab == Tab.BROWSER) browser.requestFocus();
        if (state == null || browser.restoreState(state) == null) {
            String destination = intentAddress(getIntent());
            browser.loadUrl(destination == null ? HOME : destination);
        }
    }

    private Button makeTab(LinearLayout navigation, String title, Tab tab, boolean margin) {
        Button item = button(this, title);
        item.setPadding(dp(4), 0, dp(4), 0);
        item.setMaxLines(1);
        item.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1,
            android.util.TypedValue.COMPLEX_UNIT_SP);
        item.setOnClickListener(view -> selectTab(tab));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(48), 1);
        if (margin) params.setMarginEnd(dp(6));
        navigation.addView(item, params);
        return item;
    }

    private void selectTab(Tab tab) {
        clearSwipePreview();
        selectedTab = tab;
        updatePageVisibility();
        paintTab(browserTab, Tab.BROWSER);
        paintTab(libraryTab, Tab.LIBRARY);
        paintTab(transfersTab, Tab.TRANSFERS);
        if (tab != Tab.BROWSER) hideBrowserKeyboard();
        if (tab == Tab.LIBRARY) library.refresh();
        else if (tab == Tab.TRANSFERS) transferPanel.update(DownloadService.rows());
    }

    private void updatePageVisibility() {
        adToggle.setVisibility(selectedTab == Tab.BROWSER ? View.VISIBLE : View.GONE);
        libraryPage.setVisibility(selectedTab == Tab.LIBRARY ? View.VISIBLE : View.GONE);
        transferPanel.view().setVisibility(selectedTab == Tab.TRANSFERS ? View.VISIBLE : View.GONE);
        updateBrowserForTab();
    }

    private void updateBrowserForTab() {
        boolean browsing = selectedTab == Tab.BROWSER;
        // A live batch uses the page's own player. Keep it laid out beneath the selected tab.
        boolean live = browsing || season.isRunning();
        browserPage.setVisibility(live || swipeTarget == Tab.BROWSER ? View.VISIBLE : View.GONE);
        browserPage.setImportantForAccessibility(browsing ? View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            : View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        browserPage.setDescendantFocusability(browsing ? ViewGroup.FOCUS_AFTER_DESCENDANTS
            : ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        boolean showSeasonStatus = !browsing && (season.isRunning() || !pendingSeasonReport.isEmpty());
        seasonStatus.setVisibility(showSeasonStatus ? View.VISIBLE : View.GONE);
        if (live && activityResumed) browser.onResume();
        else browser.onPause();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (swipeAnimator != null) {
            if (action == MotionEvent.ACTION_DOWN) swipeIntercepted = true;
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            swipeX = event.getRawX();
            swipeY = event.getRawY();
            swipeIntercepted = false;
            var bounds = new android.graphics.Rect();
            swipeCandidate = pages != null && pages.getGlobalVisibleRect(bounds)
                && bounds.contains((int) swipeX, (int) swipeY)
                && swipeX > bounds.left + dp(18) && swipeX < bounds.right - dp(18);
            if (swipeCandidate && selectedTab == Tab.BROWSER
                    && address.getGlobalVisibleRect(bounds) && bounds.contains((int) swipeX, (int) swipeY)) {
                swipeCandidate = false;
            }
            clearSwipeVelocity();
            if (swipeCandidate) swipeVelocity = VelocityTracker.obtain();
        }
        if (swipeVelocity != null) swipeVelocity.addMovement(event);
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            swipeCandidate = false;
            if (swipeTarget != null) settleSwipe(false);
            else clearSwipeVelocity();
        } else if (action == MotionEvent.ACTION_MOVE && swipeCandidate && !swipeIntercepted) {
            float horizontal = event.getRawX() - swipeX;
            float vertical = Math.abs(event.getRawY() - swipeY);
            float distance = Math.abs(horizontal);
            int slop = ViewConfiguration.get(this).getScaledTouchSlop();
            if ((vertical > slop && vertical > distance) || event.getEventTime() - event.getDownTime() > 650) {
                swipeCandidate = false;
                clearSwipeVelocity();
            } else if (distance >= Math.max(dp(12), slop) && distance > vertical * 1.5f) {
                int direction = horizontal < 0 ? 1 : -1;
                int target = selectedTab.ordinal() + direction;
                swipeCandidate = false;
                if (pages.getWidth() > 0 && target >= 0 && target < Tab.values().length
                        && (selectedTab != Tab.BROWSER || !browser.canScrollHorizontally(direction))) {
                    swipeIntercepted = true;
                    MotionEvent cancel = MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    try { super.dispatchTouchEvent(cancel); }
                    finally { cancel.recycle(); }
                    swipeTarget = Tab.values()[target];
                    swipeDirection = direction;
                    positionSwipe(0);
                    View incoming = pageFor(swipeTarget);
                    incoming.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                    incoming.setVisibility(View.VISIBLE);
                    if (swipeTarget == Tab.TRANSFERS) transferPanel.update(DownloadService.rows());
                } else {
                    clearSwipeVelocity();
                }
            }
        }
        if (!swipeIntercepted) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) clearSwipeVelocity();
            return super.dispatchTouchEvent(event);
        }
        if (swipeTarget != null) {
            if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                float width = pages.getWidth();
                float distance = Math.max(0, Math.min(width, (swipeX - event.getRawX()) * swipeDirection));
                positionSwipe(-swipeDirection * distance);
                if (action == MotionEvent.ACTION_UP) {
                    float velocity = 0;
                    if (swipeVelocity != null) {
                        swipeVelocity.computeCurrentVelocity(1_000);
                        velocity = -swipeDirection * swipeVelocity.getXVelocity();
                    }
                    boolean passedThreshold = distance >= width / 3f
                        || (distance >= dp(18) && velocity >= dp(500));
                    settleSwipe(width > 0 && passedThreshold);
                }
            } else if (action == MotionEvent.ACTION_CANCEL) {
                settleSwipe(false);
            }
        }
        return true;
    }

    private View pageFor(Tab tab) {
        return switch (tab) {
            case BROWSER -> browserPage;
            case LIBRARY -> libraryPage;
            case TRANSFERS -> transferPanel.view();
        };
    }

    private void positionSwipe(float offset) {
        pageFor(selectedTab).setTranslationX(offset);
        pageFor(swipeTarget).setTranslationX(offset + swipeDirection * pages.getWidth());
    }

    private void settleSwipe(boolean complete) {
        clearSwipeVelocity();
        Tab destination = complete ? swipeTarget : selectedTab;
        float offset = pageFor(selectedTab).getTranslationX();
        int width = pages.getWidth();
        float stop = complete ? -swipeDirection * width : 0;
        ValueAnimator animation = ValueAnimator.ofFloat(offset, stop);
        swipeAnimator = animation;
        float remaining = width == 0 ? 0 : Math.min(1, Math.abs(stop - offset) / width);
        animation.setDuration((long) (100 + 130 * remaining));
        animation.setInterpolator(new DecelerateInterpolator());
        animation.addUpdateListener(value -> positionSwipe((float) value.getAnimatedValue()));
        animation.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator ended) {
                swipeAnimator = null;
                if (complete) {
                    selectTab(destination);
                } else {
                    clearSwipePreview();
                    updatePageVisibility();
                }
            }
        });
        animation.start();
    }

    private void clearSwipePreview() {
        if (swipeAnimator != null) {
            swipeAnimator.removeAllListeners();
            swipeAnimator.cancel();
            swipeAnimator = null;
        }
        if (swipeTarget != null) {
            pageFor(selectedTab).setTranslationX(0);
            View preview = pageFor(swipeTarget);
            preview.setTranslationX(0);
            preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
            swipeTarget = null;
        }
        swipeCandidate = false;
        clearSwipeVelocity();
    }

    private void clearSwipeVelocity() {
        if (swipeVelocity == null) return;
        swipeVelocity.recycle();
        swipeVelocity = null;
    }

    private void paintTab(Button button, Tab tab) {
        boolean selected = selectedTab == tab;
        button.setSelected(selected);
        paintButton(button, selected ? PANEL : BACKGROUND, selected ? ACCENT : MUTED);
    }

    private void hideBrowserKeyboard() {
        var token = address.getWindowToken();
        if (token != null) {
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(token, 0);
        }
        address.clearFocus();
    }

    private static String intentAddress(Intent intent) {
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            return BrowserAddress.explicitAddress(intent.getDataString());
        }
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return null;
        CharSequence shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        return shared == null ? null : BrowserAddress.sharedAddress(shared);
    }

    private static String header(WebResourceRequest request, String name) {
        return request.getRequestHeaders().entrySet().stream()
            .filter(entry -> entry.getKey().equalsIgnoreCase(name))
            .map(Map.Entry::getValue).findFirst().orElse("");
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void navigate() {
        try {
            String destination = BrowserAddress.destination(address.getText().toString());
            if (destination == null) return;
            hideBrowserKeyboard();
            browser.requestFocus();
            browser.loadUrl(destination);
        } catch (IllegalArgumentException e) {
            status.setText("Saisis une recherche ou une adresse web valide.");
        }
    }

    private void adPageChanged(String address) {
        String host = address == null ? "" : WebAdFilter.normalize(Uri.parse(address).getHost());
        adsBlocked = host.isEmpty() || !getPreferences(MODE_PRIVATE).getBoolean("allowAds:" + host, false);
        browser.getSettings().setSupportMultipleWindows(adsBlocked);
        paintButton(adToggle, PANEL, adsBlocked ? ACCENT : MUTED);
    }

    private void chooseAdProtection() {
        if (season.isRunning()) return;
        String current = browser.getUrl();
        String host = current == null ? "" : WebAdFilter.normalize(Uri.parse(current).getHost());
        if (host.isEmpty()) return;
        boolean enabled = adsBlocked;
        new AlertDialog.Builder(this).setTitle("Bloqueur de pubs")
            .setMessage((enabled ? "Actif" : "Désactivé") + " sur " + host
                + ". Une modification recharge la page.")
            .setNegativeButton("Annuler", null)
            .setPositiveButton(enabled ? "Désactiver ici" : "Réactiver ici", (dialog, choice) -> {
                if (!current.equals(browser.getUrl())) return;
                getPreferences(MODE_PRIVATE).edit().putBoolean("allowAds:" + host, enabled).apply();
                adPageChanged(current);
                browser.reload();
            }).show();
    }

    private void installMediaObserver() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
                || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return;
        try (var script = getAssets().open("media-observer.js")) {
            var bytes = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            for (int count; (count = script.read(chunk)) != -1;) bytes.write(chunk, 0, count);
            Set<String> origins = java.util.Collections.singleton("*");
            WebViewCompat.addWebMessageListener(browser, "clideoMediaObserver", origins,
                (view, message, origin, isMainFrame, reply) -> {
                    if (isDestroyed() || observedMessages >= 240
                        || !"https".equals(origin.getScheme()) || origin.getHost() == null) return;
                    observedMessages++;
                    try {
                        String data = message.getData();
                        if (data == null || data.length() > 8400) return;
                        JSONArray notice = new JSONArray(data);
                        String url = notice.getString(0);
                        String mime = notice.getString(1);
                        String kind = MediaTransfer.kind(url, mime);
                        String referrer = origin + "/";
                        if (isMainFrame && browser.getUrl() != null
                                && origin.equals(Uri.parse(browser.getUrl()).buildUpon()
                                    .path(null).query(null).fragment(null).build())) {
                            referrer = browser.getUrl();
                        }
                        remember(url, kind, referrer, null, System.currentTimeMillis());
                    } catch (org.json.JSONException | IllegalArgumentException | IllegalStateException ignored) {
                        // Page messages are untrusted hints and never initiate a download.
                    }
                });
            WebViewCompat.addDocumentStartJavaScript(browser,
                new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8), origins);
        } catch (java.io.IOException | RuntimeException ignored) {
            // Existing request and document detection works without the observer.
        }
    }

    private void remember(String address, String kind, String referrer, String userAgent, long captured) {
        if (isDestroyed() || kind.isEmpty()) return;
        URI uri;
        try {
            uri = URI.create(address);
        } catch (IllegalArgumentException e) {
            return;
        }
        if (!MediaTransfer.https(uri)) return;
        if ("mpd".equals(kind)) {
            dashObserved = true;
            return;
        }
        String pageUrl = browser.getUrl();
        if (referrer.isEmpty() && pageUrl != null) {
            URI top = URI.create(pageUrl);
            if (MediaTransfer.https(top)) {
                referrer = (top.getRawAuthority().equalsIgnoreCase(uri.getRawAuthority())
                    ? top.toString().split("#", 2)[0] : "https://" + top.getRawAuthority() + "/");
            }
        }
        if (sourceTimes.getOrDefault(address, 0L) > captured) return;
        if (!sources.containsKey(address) && sources.size() >= 150) {
            String oldest = sources.keySet().iterator().next();
            sources.remove(oldest);
            sourceTimes.remove(oldest);
        }
        sourceTimes.put(address, captured);
        sources.put(address, new MediaTransfer.Source(uri, referrer,
            userAgent == null ? browser.getSettings().getUserAgentString() : userAgent, kind));
        if (!isSubtitle(kind) && (season == null || !season.isRunning())) status.setText("Vidéo détectée. Choisis-la pour l’enregistrer.");
    }

    private static boolean isSubtitle(String kind) {
        return "vtt".equals(kind) || "srt".equals(kind);
    }

    private void setMediaActionsEnabled(boolean enabled) {
        download.setEnabled(enabled);
        watchOnline.setEnabled(enabled);
    }

    private void collectFromDocument(boolean online) {
        if (season.isRunning() || !download.isEnabled()) return;
        String youtubeId = YouTubePage.videoId(browser.getUrl());
        if (!youtubeId.isEmpty()) {
            if (online) status.setText("Visionne cette vidéo dans le lecteur YouTube de la page.");
            else collectYouTube(youtubeId);
            return;
        }
        int currentPage = page;
        setMediaActionsEnabled(false);
        browser.evaluateJavascript(WebMediaScan.SCRIPT, value -> {
            if (currentPage != page || isDestroyed()) {
                if (!isDestroyed()) setMediaActionsEnabled(!season.isRunning());
                return;
            }
            Map<String, String> resolutions = new LinkedHashMap<>();
            String episode = "";
            String player = "";
            long loadStart = 0;
            List<PlayerPage> players = new ArrayList<>();
            boolean protectedVideo = false;
            boolean dash = dashObserved;
            try {
                JSONArray response = new JSONArray(value);
                episode = SeasonBatch.supports(browser.getUrl()) ? response.optString(1) : "";
                player = SeasonBatch.supports(browser.getUrl()) ? response.optString(2) : "";
                loadStart = response.optLong(3);
                protectedVideo = response.optBoolean(5);
                dash = dash || response.optBoolean(6);
                JSONArray frames = response.optJSONArray(4);
                if (!player.isEmpty()) players.add(new PlayerPage(player, browser.getUrl()));
                if (frames != null && players.isEmpty()) {
                    for (int i = 0; i < frames.length() && players.size() < 4; i++) {
                        JSONArray item = frames.getJSONArray(i);
                        players.add(new PlayerPage(item.getString(0), item.getString(1)));
                    }
                }
                JSONArray found = response.getJSONArray(0);
                for (int i = 0; i < found.length(); i++) {
                    JSONArray item = found.getJSONArray(i);
                    String url = item.getString(0);
                    String kind = MediaTransfer.kind(url, item.optString(3));
                    int height = item.optInt(1);
                    if (height > 0) resolutions.put(url, height + "p");
                    if (kind.isEmpty() && item.optBoolean(4)) kind = "video";
                    if (!kind.isEmpty() && (!sources.containsKey(url)
                            || "video".equals(sources.get(url).kind()) && !"video".equals(kind))) {
                        remember(url, kind, item.optString(2), null, System.currentTimeMillis());
                    }
                }
            } catch (org.json.JSONException ignored) {
                // Embedded players from another origin are detected through their requests.
            }
            if (online && protectedVideo) {
                setMediaActionsEnabled(true);
                status.setText("Ce lecteur utilise une protection DRM.");
                return;
            }
            List<MediaTransfer.Source> candidates = new ArrayList<>();
            for (MediaTransfer.Source source : sources.values()) {
                long observed = sourceTimes.getOrDefault(source.uri().toString(), 0L);
                if (player.isEmpty() || resolutions.containsKey(source.uri().toString())
                        || observed >= loadStart && matchesPlayer(source, player)) candidates.add(source);
            }
            String pageUrl = browser.getUrl();
            if (player.isEmpty() && pageUrl != null && !protectedVideo) {
                players.add(new PlayerPage(pageUrl, pageUrl));
            }
            String guidance = protectedVideo ? "Ce lecteur utilise une protection DRM."
                : dash ? "Flux DASH détecté. Son téléchargement n’est pas encore pris en charge."
                : "Aucune vidéo compatible détectée. Lance la lecture quelques secondes, puis réessaie.";
            chooseMedia(mediaTitle(browser.getTitle(), episode), candidates, resolutions, currentPage,
                players, guidance, online);
        });
    }

    private void rememberYouTube(YouTubeStreams.Track track, String referrer, String agent) {
        youtubeTracks.remove(track.uri());
        if (youtubeTracks.size() >= 80) {
            youtubeTracks.remove(youtubeTracks.keySet().iterator().next());
        }
        youtubeTracks.put(track.uri(), YouTubePage.candidate(track,
            referrer.isEmpty() ? "https://www.youtube.com/" : referrer,
            agent.isEmpty() ? browser.getSettings().getUserAgentString() : agent));
    }

    private void collectYouTube(String videoId) {
        int generation = page;
        String address = browser.getUrl();
        setMediaActionsEnabled(false);
        status.setText("Recherche des pistes YouTube…");
        browser.evaluateJavascript(YouTubePage.PLAYER_SCRIPT, response -> {
            if (isDestroyed()) return;
            setMediaActionsEnabled(!season.isRunning());
            if (generation != page || !videoId.equals(YouTubePage.videoId(browser.getUrl()))
                    || !hasWindowFocus()) return;
            List<YouTubePage.Candidate> candidates = new ArrayList<>();
            try {
                JSONArray data = new JSONArray(response);
                if (data.optBoolean(1)) {
                    status.setText("Cette vidéo YouTube est protégée.");
                    return;
                }
                if (data.optBoolean(3)) {
                    status.setText("Attends la fin de la publicité et réessaie.");
                    return;
                }
                if (videoId.equals(data.optString(0))) {
                    JSONArray tracks = data.getJSONArray(2);
                    String agent = browser.getSettings().getUserAgentString();
                    String referrer = Uri.parse(address).getScheme() + "://" + Uri.parse(address).getAuthority() + "/";
                    for (int i = 0; i < tracks.length(); i++) {
                        JSONArray item = tracks.getJSONArray(i);
                        try {
                            var track = YouTubeStreams.parse(URI.create(item.getString(0)),
                                item.optString(1), item.optInt(2), item.optLong(3), videoId);
                            if (track != null) candidates.add(YouTubePage.candidate(track, referrer, agent));
                        } catch (IllegalArgumentException ignored) { }
                    }
                }
            } catch (org.json.JSONException ignored) {
                // The player may only expose the media through the browser's requests.
            }
            if (videoId.equals(youtubeVideoId)) {
                var observed = new ArrayList<>(youtubeTracks.values());
                java.util.Collections.reverse(observed);
                if (candidates.isEmpty()) {
                    var latestVideo = observed.stream().filter(item -> !item.track().audio()).findFirst().orElse(null);
                    if (latestVideo != null) {
                        for (var item : observed) {
                            if (item == latestVideo || YouTubePage.samePlayback(latestVideo, item)) {
                                candidates.add(item);
                            }
                        }
                    }
                } else {
                    var exposed = new ArrayList<>(candidates);
                    for (var item : observed) {
                        if (exposed.stream().anyMatch(format -> YouTubePage.samePlayback(format, item)))
                            candidates.add(item);
                    }
                }
            }
            List<YouTubePage.Option> choices = YouTubePage.options(candidates);
            if (choices.isEmpty()) {
                status.setText("Aucune piste YouTube complète détectée. Lance la vidéo, puis réessaie.");
                return;
            }
            String title = mediaTitle(browser.getTitle(), "");
            String[] labels = choices.stream().map(YouTubePage.Option::label).toArray(String[]::new);
            new AlertDialog.Builder(this).setTitle(title)
                .setItems(labels, (dialog, index) -> enqueueYouTube(title, choices.get(index)))
                .setNegativeButton("Annuler", null).show();
            status.setText("Choisis la résolution de la vidéo YouTube.");
        });
    }

    private void enqueueYouTube(String title, YouTubePage.Option option) {
        var video = option.video();
        var audio = option.audio();
        try {
            DownloadService.enqueueYouTube(this, title, video.source(),
                audio == null ? null : audio.source(), video.track().length(),
                audio == null ? 0 : audio.track().length(), video.track().webm(), option.label());
            status.setText("Téléchargement YouTube ajouté.");
        } catch (RuntimeException e) {
            status.setText("Impossible de démarrer le téléchargement.");
            return;
        }
        askNotificationPermission();
    }

    private record PlayerPage(String url, String referrer) {}

    private void chooseMedia(String title, List<MediaTransfer.Source> candidates,
                             Map<String, String> resolutions, int currentPage,
                             List<PlayerPage> players, String guidance, boolean online) {
        List<MediaTransfer.Source> videos = new ArrayList<>();
        List<MediaTransfer.Source> subtitles = new ArrayList<>();
        for (MediaTransfer.Source source : candidates)
            (isSubtitle(source.kind()) ? subtitles : videos).add(source);
        status.setText("Recherche des vidéos et des résolutions…");
        String userAgent = browser.getSettings().getUserAgentString();
        qualityWorker.execute(() -> {
            if (videos.isEmpty()) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(6);
                for (PlayerPage embed : players) {
                    if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) break;
                    for (MediaTransfer.Source source : discoverPlayer(embed.url(), embed.referrer(), userAgent)) {
                        (isSubtitle(source.kind()) ? subtitles : videos).add(source);
                    }
                    if (!videos.isEmpty()) break;
                }
            }
            var choices = rank(videos, resolutions);
            if (online) {
                var unique = new LinkedHashMap<URI, VideoChoices.Option>();
                for (var option : choices) unique.putIfAbsent(option.source().uri(), option);
                choices = new ArrayList<>(unique.values());
            }
            var options = choices;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                setMediaActionsEnabled(!season.isRunning());
                if (currentPage != page || season.isRunning() || isFinishing() || !hasWindowFocus()) return;
                if (options.isEmpty()) {
                    status.setText(guidance);
                    return;
                }
                status.setText(online ? "Choisis le flux à visionner." : "Choisis la résolution à télécharger.");
                Map<String, Integer> countsByQuality = new HashMap<>();
                for (var choice : options) countsByQuality.merge(choice.quality(), 1, Integer::sum);
                String[] labels = new String[options.size()];
                for (int i = 0; i < options.size(); i++) {
                    var choice = options.get(i);
                    labels[i] = online && choice.master() ? "Qualité automatique · HLS" : choice.quality();
                    if (online || countsByQuality.get(choice.quality()) > 1) {
                        labels[i] += " · " + choice.source().uri().getHost() + " · Source " + (i + 1);
                    }
                }
                new AlertDialog.Builder(this).setTitle(title)
                    .setItems(labels, (dialog, item) -> {
                        var choice = options.get(item);
                        if (online) launchWebPlayback(title, choice.source());
                        else chooseSubtitles(title, choice, subtitlesFor(choice.source(), subtitles));
                    }).setNegativeButton("Annuler", null).show();
            });
        });
    }

    private void launchWebPlayback(String title, MediaTransfer.Source source) {
        browser.evaluateJavascript("""
            (() => {
              const pause = (win, depth) => {
                if (depth > 4) return;
                try {
                  win.document.querySelectorAll('video,audio').forEach(media => media.pause());
                  for (let i = 0; i < Math.min(win.frames.length, 20); i++) pause(win.frames[i], depth+1);
                } catch (_) {}
              };
              pause(window, 0);
            })()
            """, null);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
            WebViewCompat.setAudioMuted(browser, true);
            mutedForPlayback = true;
        }
        PlaybackActivity.openStream(this, source, title);
    }

    private static List<MediaTransfer.Source> subtitlesFor(MediaTransfer.Source video,
                                                          List<MediaTransfer.Source> subtitles) {
        List<MediaTransfer.Source> matching = new ArrayList<>();
        for (MediaTransfer.Source subtitle : subtitles) {
            if (!video.referrer().isEmpty() && video.referrer().equals(subtitle.referrer())
                    || video.uri().getHost().equalsIgnoreCase(subtitle.uri().getHost())) matching.add(subtitle);
        }
        return matching;
    }

    private static boolean matchesPlayer(MediaTransfer.Source source, String player) {
        try {
            URI frame = URI.create(player);
            URI referrer = URI.create(source.referrer());
            if (!MediaTransfer.https(frame) || !MediaTransfer.https(referrer)
                    || !frame.getRawAuthority().equalsIgnoreCase(referrer.getRawAuthority())) return false;
            String path = referrer.getPath();
            return path.isEmpty() || path.equals("/") || path.equals(frame.getPath());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static List<MediaTransfer.Source> discoverPlayer(String player, String pageUrl, String userAgent) {
        return PlayerMedia.discover(player, pageUrl, userAgent,
            uri -> CookieManager.getInstance().getCookie(uri.toString()));
    }

    private static List<VideoChoices.Option> rank(List<MediaTransfer.Source> videos,
                                                   Map<String, String> resolutions) {
        return VideoChoices.rank(videos, resolutions,
            uri -> CookieManager.getInstance().getCookie(uri.toString()));
    }

    private void chooseSeason() {
        if (season.isRunning()) {
            season.cancel();
            return;
        }
        if (choosingSeason) return;
        choosingSeason = true;
        int currentPage = page;
        season.inspect(catalog -> {
            choosingSeason = false;
            if (isDestroyed() || currentPage != page || !hasWindowFocus()) return;
            if (catalog == null || catalog.episodes().size() < 2) {
                status.setText("Ouvre une page de saison contenant plusieurs épisodes.");
                return;
            }
            List<SeasonBatch.Episode> entries = catalog.episodes();
            String[] labels = entries.stream().map(SeasonBatch.Episode::title).toArray(String[]::new);
            boolean[] checked = new boolean[entries.size()];
            java.util.Arrays.fill(checked, true);
            AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Télécharger la saison")
                .setMultiChoiceItems(labels, checked, (popup, index, value) -> checked[index] = value)
                .setPositiveButton("Lancer les téléchargements", null)
                .setNegativeButton("Annuler", null).show();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                List<SeasonBatch.Episode> selected = new ArrayList<>();
                for (int i = 0; i < entries.size(); i++) if (checked[i]) selected.add(entries.get(i));
                if (selected.isEmpty()) {
                    android.widget.Toast.makeText(this, "Choisis au moins un épisode.",
                        android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                dialog.dismiss();
                chooseSeasonResolution(catalog, selected);
            });
        });
    }

    private void chooseSeasonResolution(SeasonBatch.Catalog catalog, List<SeasonBatch.Episode> selected) {
        int[] heights = {0, 2160, 1080, 720, 480};
        String[] options = {"Meilleure disponible", "2160p maximum", "1080p maximum",
            "720p maximum", "480p maximum"};
        int[] choice = {0};
        new AlertDialog.Builder(this).setTitle("Résolution des épisodes")
            .setSingleChoiceItems(options, 0, (dialog, index) -> choice[0] = index)
            .setPositiveButton("Lancer", (dialog, which) ->
                startSeason(catalog, selected, heights[choice[0]]))
            .setNegativeButton("Annuler", null).show();
    }

    private void startSeason(SeasonBatch.Catalog catalog, List<SeasonBatch.Episode> chosen, int maxHeight) {
        String series = browser.getTitle() == null ? catalog.title() : browser.getTitle();
        String userAgent = browser.getSettings().getUserAgentString();
        pendingSeasonReport = "";
        missingSeasonEpisodes = java.util.Collections.emptyList();
        setMediaActionsEnabled(false);
        seasonButton.setText("Arrêter la détection de la saison");

        season.start(catalog, chosen, new SeasonBatch.Listener() {
            private final Set<String> previous = new HashSet<>();
            private SeasonBatch.Episode scanning;
            private List<VideoChoices.Option> ranked;
            private final List<MediaTransfer.Source> discoveredTracks = new ArrayList<>();
            private String rankedPlayer;
            private List<MediaTransfer.Source> lastObserved;
            private long selectedAt;
            private boolean probing;

            @Override
            public void onSelecting(SeasonBatch.Episode entry, int ordinal, int total) {
                selectedAt = 0;
                if (ordinal > 1 || entry.index() != catalog.selectedIndex()) {
                    selectedAt = System.currentTimeMillis();
                    previous.addAll(sources.keySet());
                    sources.clear();
                    sourceTimes.clear();
                }
                scanning = entry;
                probing = false;
                ranked = null;
                rankedPlayer = "";
                lastObserved = null;
                discoveredTracks.clear();
                String message = "Détection · " + ordinal + " / " + total + " · " + entry.title();
                status.setText(message);
                seasonStatus.setText(message);
            }

            @Override
            public boolean onPoll(SeasonBatch.Episode entry, String playerUrl, long elapsedMs,
                                  boolean lastAttempt) {
                List<MediaTransfer.Source> videos = new ArrayList<>();
                List<MediaTransfer.Source> tracks = new ArrayList<>();
                for (MediaTransfer.Source source : sources.values()) {
                    String url = source.uri().toString();
                    if (previous.contains(url) || sourceTimes.getOrDefault(url, 0L) < selectedAt
                            || !matchesPlayer(source, playerUrl)) continue;
                    (isSubtitle(source.kind()) ? tracks : videos).add(source);
                }
                if (!playerUrl.equals(rankedPlayer)) {
                    rankedPlayer = playerUrl;
                    ranked = null;
                    probing = false;
                    lastObserved = null;
                    discoveredTracks.clear();
                }
                if (!probing && (ranked == null || ranked.isEmpty())
                        && !videos.equals(lastObserved)) {
                    probing = true;
                    boolean firstProbe = lastObserved == null;
                    lastObserved = videos;
                    Set<String> alreadySeen = new HashSet<>(previous);
                    qualityWorker.execute(() -> {
                        List<MediaTransfer.Source> rawVideo = new ArrayList<>();
                        List<MediaTransfer.Source> embeddedTracks = new ArrayList<>();
                        if (firstProbe) {
                            for (MediaTransfer.Source source : discoverPlayer(playerUrl, catalog.document(), userAgent)) {
                                if (alreadySeen.contains(source.uri().toString())) continue;
                                (isSubtitle(source.kind()) ? embeddedTracks : rawVideo).add(source);
                            }
                        }
                        var choices = rank(rawVideo.isEmpty() ? videos : rawVideo, java.util.Collections.emptyMap());
                        if (choices.isEmpty() && !rawVideo.isEmpty()) choices = rank(videos, java.util.Collections.emptyMap());
                        var selectedChoices = choices;
                        runOnUiThread(() -> {
                            if (scanning != entry || !season.isRunning() || !playerUrl.equals(rankedPlayer)) return;
                            discoveredTracks.clear();
                            discoveredTracks.addAll(embeddedTracks);
                            ranked = selectedChoices;
                            probing = false;
                        });
                    });
                }
                if (ranked == null || ranked.isEmpty()) return false;
                var option = ranked.stream()
                    .filter(candidate -> maxHeight == 0 || candidate.height() > 0 && candidate.height() <= maxHeight)
                    .findFirst().orElse(null);
                if (option == null) {
                    ranked = java.util.Collections.emptyList();
                    return false;
                }
                var video = option.source();
                tracks.addAll(discoveredTracks);
                try {
                    DownloadService.enqueue(MainActivity.this, mediaTitle(series, entry.title()), video,
                        subtitlesFor(video, tracks), option.selectedHeight());
                } catch (RuntimeException e) {
                    return false;
                }
                previous.add(video.uri().toString());
                return true;
            }

            @Override
            public void onFinished(int queued, List<SeasonBatch.Episode> failed, boolean cancelled) {
                scanning = null;
                setMediaActionsEnabled(true);
                seasonButton.setText("Télécharger des épisodes");
                String summary = queued + (queued == 1 ? " épisode ajouté" : " épisodes ajoutés");
                if (cancelled) summary += " · Détection arrêtée";
                if (!failed.isEmpty()) summary += " · " + failed.size() + " non ajoutés";
                status.setText(summary);
                if (!cancelled) {
                    pendingSeasonReport = summary;
                    missingSeasonEpisodes = new ArrayList<>();
                    for (SeasonBatch.Episode entry : failed) missingSeasonEpisodes.add(entry.title());
                    seasonStatus.setText(summary);
                }
                updateBrowserForTab();
                if (!cancelled && activityResumed && hasWindowFocus() && selectedTab == Tab.BROWSER) {
                    showSeasonReport();
                    if (failed.isEmpty() && queued > 0) askNotificationPermission();
                }
            }
        });
    }

    private void showSeasonReport() {
        String report = pendingSeasonReport;
        if (report.isEmpty()) return;
        pendingSeasonReport = "";
        if (!missingSeasonEpisodes.isEmpty()) {
            new AlertDialog.Builder(this).setTitle(report)
                .setMessage("Essaie un autre lecteur ou une autre résolution pour ces épisodes :\n"
                    + String.join("\n", missingSeasonEpisodes))
                .setPositiveButton("Fermer", null).show();
        }
        missingSeasonEpisodes = java.util.Collections.emptyList();
    }

    private String describe(MediaTransfer.Source source) {
        String path = source.uri().getPath();
        String file = path.substring(path.lastIndexOf('/') + 1);
        if (file.length() > 48) file = file.substring(0, 45) + "…";
        return source.uri().getHost() + " · " + source.kind().toUpperCase(Locale.ROOT)
            + (file.isEmpty() ? "" : " · " + file);
    }

    private void chooseSubtitles(String title, VideoChoices.Option choice, List<MediaTransfer.Source> tracks) {
        if (tracks.isEmpty()) {
            new AlertDialog.Builder(this).setTitle(title)
                .setMessage(choice.quality())
                .setPositiveButton("Télécharger", (dialog, item) ->
                    save(title, choice, java.util.Collections.emptyList()))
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
                save(title, choice, included);
            }).setNegativeButton("Annuler", null).show();
    }

    private static String mediaTitle(String pageTitle, String episode) {
        String title = pageTitle == null ? "" : DownloadLibrary.displayTitle(pageTitle)
            .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").trim();
        if (title.isEmpty()) title = "Vidéo";
        if (title.length() > 70) title = title.substring(0, 70);
        episode = episode.replaceFirst("(?i)^Episode", "Épisode")
            .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").trim();
        if (episode.length() > 45) episode = episode.substring(0, 45);
        if (!episode.isEmpty() && !title.toLowerCase(Locale.ROOT).endsWith(episode.toLowerCase(Locale.ROOT))) {
            title += " - " + episode;
        }
        return title;
    }

    private void save(String title, VideoChoices.Option choice, List<MediaTransfer.Source> tracks) {
        try {
            DownloadService.enqueue(this, title, choice.source(), tracks, choice.selectedHeight());
            status.setText("Téléchargement ajouté.");
        } catch (RuntimeException e) {
            status.setText("Impossible de démarrer le téléchargement.");
            return;
        }
        askNotificationPermission();
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("askedForTransfers", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("askedForTransfers", true).apply();
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    private void showTransferProgress() {
        List<String> jobs = DownloadService.progress();
        String result = DownloadService.lastResult();
        boolean active = !jobs.isEmpty();
        progress.setVisibility(active ? View.VISIBLE : View.GONE);
        transfersButton.setVisibility(active ? View.VISIBLE : View.GONE);
        String count = jobs.size() == 1 ? "1 transfert" : jobs.size() + " transferts";
        transfersButton.setText(count);
        libraryStatus.setText(active ? count + " · Voir la progression" : result);
        libraryStatus.setClickable(active);
        libraryStatus.setVisibility(active || !result.isEmpty() ? View.VISIBLE : View.GONE);
        if (selectedTab == Tab.TRANSFERS) transferPanel.update(DownloadService.rows());
        long revision = DownloadService.libraryRevision();
        if (selectedTab == Tab.LIBRARY && revision != shownLibraryRevision) library.refresh();
        shownLibraryRevision = revision;
    }

    private void showTransfers() {
        selectTab(Tab.TRANSFERS);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (DownloadService.OPEN_DOWNLOADS.equals(intent.getAction())) {
            selectTab(Tab.TRANSFERS);
            return;
        }
        String destination = intentAddress(intent);
        if (destination != null) {
            selectTab(Tab.BROWSER);
            hideBrowserKeyboard();
            browser.requestFocus();
            browser.loadUrl(destination);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        DownloadService.observe(transferObserver);
    }

    @Override
    protected void onStop() {
        DownloadService.forget(transferObserver);
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mutedForPlayback) {
            WebViewCompat.setAudioMuted(browser, false);
            mutedForPlayback = false;
        }
        activityResumed = true;
        updateBrowserForTab();
        season.resume();
        if (selectedTab == Tab.LIBRARY) library.refresh();
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        season.pause();
        browser.onPause();
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (selectedTab == Tab.LIBRARY && library.clearSelection()) return;
        if (selectedTab != Tab.BROWSER) selectTab(Tab.BROWSER);
        else if (season.isRunning()) season.cancel();
        else if (browser.canGoBack()) browser.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        browser.saveState(state);
        state.putString("tab", selectedTab.name());
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        adWorker.shutdownNow();
        season.cancel();
        qualityWorker.shutdownNow();
        library.close();
        ((LinearLayout) browser.getParent()).removeView(browser);
        browser.destroy();
        super.onDestroy();
    }
}
