package fr.video.mobile;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.Uri;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;
import java.net.URI;
import java.util.Collections;

@SuppressLint("UnsafeOptInUsageError")
final class OnlinePlayback {
    interface Events {
        void ready();
        void buffering();
        void ended();
        void error();
        void playingChanged();
    }

    final PlayerView view;
    private final Context context;
    private final Events events;
    private ExoPlayer player;

    OnlinePlayback(Context context, Events events) {
        this.context = context;
        this.events = events;
        view = new PlayerView(context);
        view.setUseController(false);
        view.setFocusable(false);
    }

    void load(Uri uri, String kind, String userAgent, String referrer, int position) {
        release();
        var http = new DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(8000).setReadTimeoutMs(15000)
            .setAllowCrossProtocolRedirects(false);
        if (safeHeader(userAgent)) http.setUserAgent(userAgent);
        String origin = referrerOrigin(referrer);
        if (!origin.isEmpty()) http.setDefaultRequestProperties(Collections.singletonMap("Referer", origin));
        var buffers = new DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 60_000, 3_500, 8_000)
            .setTargetBufferBytes(48 * 1024 * 1024).build();
        ExoPlayer current = new ExoPlayer.Builder(context)
            .setMediaSourceFactory(new DefaultMediaSourceFactory(http))
            .setLoadControl(buffers).build();
        player = current;
        view.setPlayer(current);
        current.setAudioAttributes(AudioAttributes.DEFAULT, true);
        current.setHandleAudioBecomingNoisy(true);
        current.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (player != current) return;
                switch (state) {
                    case Player.STATE_READY -> events.ready();
                    case Player.STATE_BUFFERING -> events.buffering();
                    case Player.STATE_ENDED -> events.ended();
                    default -> { }
                }
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                if (player == current) events.error();
            }

            @Override
            public void onIsPlayingChanged(boolean playing) {
                if (player == current) events.playingChanged();
            }
        });
        var item = new MediaItem.Builder().setUri(uri);
        if ("m3u8".equals(kind)) item.setMimeType(MimeTypes.APPLICATION_M3U8);
        if (position > 0) current.setMediaItem(item.build(), position);
        else current.setMediaItem(item.build());
        current.prepare();
    }

    private static boolean safeHeader(String value) {
        return value != null && !value.isEmpty() && value.length() < 2048
            && value.chars().allMatch(c -> c >= 32 && c < 127);
    }

    static String referrerOrigin(String value) {
        try {
            URI uri = URI.create(value == null ? "" : value);
            return MediaTransfer.https(uri) ? "https://" + uri.getRawAuthority() + "/" : "";
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    int duration() { return player == null ? 0 : millis(player.getDuration()); }
    int position() { return player == null ? 0 : millis(player.getCurrentPosition()); }
    int buffered() { return player == null ? 0 : millis(player.getBufferedPosition()); }
    boolean canSeek() { return player != null && player.isCurrentMediaItemSeekable(); }
    boolean isPlaying() { return player != null && player.isPlaying(); }
    void seekTo(int position) { if (player != null) player.seekTo(position); }
    void speed(float rate) { if (player != null) player.setPlaybackSpeed(rate); }
    void play() { if (player != null) player.play(); }
    void pause() { if (player != null) player.pause(); }

    void release() {
        if (player == null) return;
        var old = player;
        player = null;
        view.setPlayer(null);
        old.release();
    }

    private static int millis(long value) {
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, value));
    }
}
