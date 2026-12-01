package fr.video.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

final class WatchHistory {
    private static final String PREFERENCES = "watch_history";
    private static final State NEW_VIDEO = new State(0, 0, false);

    record State(int positionMs, int durationMs, boolean watched) {}

    private WatchHistory() {}

    static State read(Context context, Uri uri) {
        if (uri == null) return NEW_VIDEO;
        String encoded = preferences(context).getString(uri.toString(), "");
        String[] parts = encoded.split(":", -1);
        if (parts.length != 3) return NEW_VIDEO;
        try {
            int position = Integer.parseInt(parts[0]);
            int duration = Integer.parseInt(parts[1]);
            if (duration < 0 || position < 0 || position > duration) return NEW_VIDEO;
            return new State(position, duration, "1".equals(parts[2]));
        } catch (NumberFormatException ignored) {
            return NEW_VIDEO;
        }
    }

    static synchronized void save(Context context, Uri uri, int positionMs, int durationMs) {
        if (uri == null || durationMs <= 0) return;
        State previous = read(context, uri);
        int position = Math.max(0, Math.min(positionMs, durationMs - 1));
        write(context, uri, previous, new State(position, durationMs, previous.watched()));
    }

    static synchronized void complete(Context context, Uri uri, int durationMs) {
        if (uri == null) return;
        State previous = read(context, uri);
        int duration = durationMs > 0 ? durationMs : previous.durationMs();
        write(context, uri, previous, new State(0, duration, true));
    }

    static synchronized void reset(Context context, Uri uri) {
        if (uri != null) preferences(context).edit().remove(uri.toString()).apply();
    }

    private static void write(Context context, Uri uri, State previous, State next) {
        if (previous.equals(next)) return;
        preferences(context).edit().putString(uri.toString(),
            next.positionMs() + ":" + next.durationMs() + ":" + (next.watched() ? "1" : "0")).apply();
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }
}
