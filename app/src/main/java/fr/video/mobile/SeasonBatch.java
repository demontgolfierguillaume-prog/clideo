package fr.video.mobile;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

final class SeasonBatch {
    private static final long EPISODE_TIMEOUT_MS = 16_000;
    private static final long POLL_INTERVAL_MS = 650;
    private static final long MIN_OBSERVATION_MS = 2_000;
    private static final String INSPECT = """
        (() => {
          const episodes = document.getElementById('selectEpisodes');
          const player = document.getElementById('playerDF');
          const reader = document.getElementById('selectLecteurs');
          if (!episodes || episodes.options.length < 2 || !player) return null;
          const title = document.getElementById('titreOeuvre');
          return [location.href, episodes.selectedIndex, reader ? reader.selectedIndex : -1,
            (title ? title.textContent : document.title).trim(),
            Array.from(episodes.options).map((option, index) =>
              [index, option.text.trim(), option.disabled])];
        })()
        """;
    private static final String PLAYER = """
        (() => {
          const episodes = document.getElementById('selectEpisodes');
          const player = document.getElementById('playerDF');
          return [location.href, episodes ? episodes.selectedIndex : -1, player ? player.src : ''];
        })()
        """;

    record Episode(int index, String title) {}
    record Catalog(String document, int generation, int selectedIndex, int readerIndex,
                   String title, List<Episode> episodes) {}

    interface Listener {
        void onSelecting(Episode episode, int ordinal, int total);

        // Return true only after successfully queuing a stream associated with this player.
        boolean onPoll(Episode episode, String playerUrl, long elapsedMs, boolean lastAttempt);

        void onFinished(int queued, List<Episode> failed, boolean cancelled);
    }

    private final WebView browser;
    private final IntSupplier pageGeneration;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Run current;

    private static final class Run {
        final Catalog catalog;
        final Listener listener;
        final List<Episode> episodes;
        final List<Episode> failed = new ArrayList<>();
        int next;
        int queued;
        long pausedAt;
        long pausedDuration;
        Runnable deferred;

        long activeTime() {
            long now = pausedAt == 0 ? SystemClock.elapsedRealtime() : pausedAt;
            return now - pausedDuration;
        }

        Run(Catalog catalog, List<Episode> episodes, Listener listener) {
            this.catalog = catalog;
            this.episodes = snapshot(episodes);
            this.listener = listener;
        }
    }

    SeasonBatch(WebView browser, IntSupplier pageGeneration) {
        this.browser = browser;
        this.pageGeneration = pageGeneration;
    }

    static boolean supports(String address) {
        if (address == null) return false;
        try {
            URI uri = URI.create(address);
            String host = uri.getHost();
            return MediaTransfer.https(uri) && (uri.getPort() == -1 || uri.getPort() == 443)
                && ("anime-sama.to".equalsIgnoreCase(host) || "www.anime-sama.to".equalsIgnoreCase(host))
                && uri.getPath().startsWith("/catalogue/");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    void inspect(Consumer<Catalog> completed) {
        int generation = pageGeneration.getAsInt();
        if (!supports(browser.getUrl())) {
            completed.accept(null);
            return;
        }
        browser.evaluateJavascript(INSPECT, response -> {
            Catalog catalog = null;
            if (generation == pageGeneration.getAsInt()) {
                try {
                    JSONArray data = new JSONArray(response);
                    String document = data.getString(0);
                    JSONArray options = data.getJSONArray(4);
                    List<Episode> episodes = new ArrayList<>();
                    for (int i = 0; i < options.length(); i++) {
                        JSONArray option = options.getJSONArray(i);
                        if (option.getBoolean(2)) continue;
                        int index = option.getInt(0);
                        String title = option.getString(1).replaceAll("\\s+", " ").trim()
                            .replaceFirst("(?i)^Episode\\b", "Épisode");
                        if (title.isEmpty()) title = "Épisode " + (index + 1);
                        episodes.add(new Episode(index, title));
                    }
                    if (episodes.size() > 1 && supports(document)) {
                        catalog = new Catalog(document, generation, data.getInt(1), data.getInt(2),
                            data.getString(3), snapshot(episodes));
                    }
                } catch (JSONException ignored) {
                    // The list has not loaded or this page does not show a season.
                }
            }
            completed.accept(catalog);
        });
    }

    boolean isRunning() { return current != null; }

    void start(Catalog catalog, List<Episode> chosen, Listener listener) {
        if (isRunning() || chosen.isEmpty() || !sameDocument(catalog)) {
            listener.onFinished(0, Collections.emptyList(), true);
            return;
        }
        current = new Run(catalog, chosen, listener);
        next(current);
    }

    void cancel() {
        if (current != null) finish(current, true);
    }

    void pause() {
        if (current != null && current.pausedAt == 0) current.pausedAt = SystemClock.elapsedRealtime();
    }

    void resume() {
        Run run = current;
        if (run == null || run.pausedAt == 0) return;
        run.pausedDuration += SystemClock.elapsedRealtime() - run.pausedAt;
        run.pausedAt = 0;
        Runnable pending = run.deferred;
        run.deferred = null;
        if (pending != null) pending.run();
    }

    private void whenRunning(Run run, Runnable step) {
        if (!active(run)) return;
        if (run.pausedAt == 0) step.run();
        else run.deferred = () -> whenRunning(run, step);
    }

    private boolean sameDocument(Catalog catalog) {
        String location = browser.getUrl();
        return catalog.generation() == pageGeneration.getAsInt() && location != null
            && location.split("#", 2)[0].equals(catalog.document().split("#", 2)[0]);
    }

    private boolean active(Run run) {
        if (current != run) return false;
        if (sameDocument(run.catalog)) return true;
        finish(run, true);
        return false;
    }

    private void next(Run run) {
        if (!active(run)) return;
        if (run.pausedAt != 0) {
            run.deferred = () -> next(run);
            return;
        }
        if (run.next == run.episodes.size()) {
            finish(run, false);
            return;
        }

        Episode episode = run.episodes.get(run.next++);
        run.listener.onSelecting(episode, run.next, run.episodes.size());
        long started = run.activeTime();
        String select = String.format(Locale.ROOT, """
            (() => {
              if (location.href.split('#')[0] !== %s.split('#')[0]) return null;
              const menu = document.getElementById('selectEpisodes');
              const frame = document.getElementById('playerDF');
              const index = %d;
              if (!menu || !frame || !menu.options[index] || menu.options[index].disabled)
                return null;
              const previous = frame.src;
              const changed = menu.selectedIndex !== index;
              if (changed) {
                menu.selectedIndex = index;
                menu.dispatchEvent(new Event('change', {bubbles: true}));
              }
              return [previous, changed];
            })()
            """, JSONObject.quote(run.catalog.document()), episode.index());

        browser.evaluateJavascript(select, response -> whenRunning(run, () -> {
            try {
                JSONArray change = new JSONArray(response);
                boolean changed = change.getBoolean(1);
                poll(run, episode, changed ? change.getString(0) : "", started);
            } catch (JSONException e) {
                run.failed.add(episode);
                next(run);
            }
        }));
    }

    private void poll(Run run, Episode episode, String previousPlayer, long started) {
        if (!active(run)) return;
        if (run.pausedAt != 0) {
            run.deferred = () -> poll(run, episode, previousPlayer, started);
            return;
        }
        browser.evaluateJavascript(PLAYER, response -> whenRunning(run, () -> {
            long elapsed = run.activeTime() - started;
            boolean timedOut = elapsed >= EPISODE_TIMEOUT_MS;
            try {
                JSONArray state = new JSONArray(response);
                String playerUrl = state.getString(2);
                if (state.getInt(1) == episode.index() && isHttps(playerUrl)
                        && !playerUrl.equals(previousPlayer) && elapsed >= MIN_OBSERVATION_MS
                        && run.listener.onPoll(episode, playerUrl, elapsed, timedOut)) {
                    run.queued++;
                    next(run);
                    return;
                }
            } catch (JSONException ignored) {
                // The page can replace its iframe asynchronously after the selection changes.
            }
            if (timedOut) {
                run.failed.add(episode);
                next(run);
            } else {
                handler.postDelayed(() -> poll(run, episode, previousPlayer, started), POLL_INTERVAL_MS);
            }
        }));
    }

    private static <T> List<T> snapshot(List<T> entries) {
        return Collections.unmodifiableList(new ArrayList<>(entries));
    }

    private static boolean isHttps(String address) {
        try {
            return MediaTransfer.https(URI.create(address));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void finish(Run run, boolean cancelled) {
        current = null;
        handler.removeCallbacksAndMessages(null);
        if (run.next > 0 && sameDocument(run.catalog)) {
            String restore = String.format(Locale.ROOT, """
                (() => {
                  if (location.href.split('#')[0] !== %s.split('#')[0]) return;
                  const menu = document.getElementById('selectEpisodes');
                  const reader = document.getElementById('selectLecteurs');
                  if (!menu || !menu.options[%d]) return;
                  const index = %d, readerIndex = %d;
                  const readerChanged = reader && reader.options[readerIndex] && reader.selectedIndex !== readerIndex;
                  if (menu.selectedIndex === index && !readerChanged) return;
                  if (readerChanged) reader.selectedIndex = readerIndex;
                  menu.selectedIndex = index;
                  menu.dispatchEvent(new Event('change', {bubbles: true}));
                })()
                """, JSONObject.quote(run.catalog.document()), run.catalog.selectedIndex(),
                    run.catalog.selectedIndex(), run.catalog.readerIndex());
            browser.evaluateJavascript(restore, null);
        }
        run.listener.onFinished(run.queued, snapshot(run.failed), cancelled);
    }
}
