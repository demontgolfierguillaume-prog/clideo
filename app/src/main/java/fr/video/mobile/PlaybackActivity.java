package fr.video.mobile;

import static fr.video.mobile.ClideoStyle.ACCENT;
import static fr.video.mobile.ClideoStyle.ACCENT_TEXT;
import static fr.video.mobile.ClideoStyle.BACKGROUND;
import static fr.video.mobile.ClideoStyle.MUTED;
import static fr.video.mobile.ClideoStyle.PANEL;
import static fr.video.mobile.ClideoStyle.TEXT;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public final class PlaybackActivity extends Activity {
    private static final int MAX_SUBTITLE_BYTES = 2 * 1024 * 1024;
    private static final int SKIP_MILLIS = 5000;
    private static final int HISTORY_INTERVAL_MILLIS = 5000;
    private static final int MIN_REPLAY_MILLIS = 2000;
    private static final int SEEK_TOLERANCE_MILLIS = 1000;
    private static final float[] SPEEDS = {0.75f, 1f, 1.25f, 1.5f, 2f};
    private static final String[] SPEED_LABELS = {"0,75×", "1×", "1,25×", "1,5×", "2×"};
    private static final Pattern SRT_TIME = Pattern.compile(
        "(?m)^(\\d{2,}:\\d{2}:\\d{2}),(\\d{3})(\\s+-->\\s+\\d{2,}:\\d{2}:\\d{2}),(\\d{3})");

    private final Handler clock = new Handler(Looper.getMainLooper());
    private final ExecutorService subtitleWorker = Executors.newSingleThreadExecutor();
    private final Runnable hideControls = () -> setControlsVisible(false);
    private final Runnable hideSkip = () -> fadeSkipFeedback();
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateTimeline();
            saveHistoryPeriodically();
            clock.postDelayed(this, 300);
        }
    };

    private Uri uri;
    private ArrayList<Uri> subtitleFiles;
    private VideoView video;
    private OnlinePlayback streaming;
    private MediaPlayer player;
    private View controlsOverlay;
    private Button play;
    private Button rewind;
    private Button forward;
    private Button fullscreenButton;
    private Button speedButton;
    private Button fallback;
    private TextView message;
    private TextView elapsed;
    private TextView duration;
    private TextView skipFeedback;
    private SeekBar timeline;
    private int position;
    private int generation;
    private int speedIndex = 1;
    private int appliedSpeedIndex = 1;
    private int pendingSeek = -1;
    private long pendingSeekTime;
    private long lastHistoryCheck;
    private int savedHistoryPosition;
    private int skipDelta;
    private long skipTime;
    private boolean fullscreen;
    private boolean controlsVisible = true;
    private boolean prepared;
    private boolean resumed;
    private boolean seeking;
    private boolean historySeekPending;
    private boolean completedPlayback;
    private boolean waitingForReplay;
    private boolean playWhenReady = true;
    private boolean online;
    private boolean externalSubtitleAdded;
    private byte[] subtitleData;

    static void open(Activity activity, Uri uri, String title, List<Uri> subtitles) {
        Intent intent = new Intent(activity, PlaybackActivity.class);
        intent.setData(uri);
        intent.putExtra(Intent.EXTRA_TITLE, title);
        intent.putParcelableArrayListExtra("subtitles", new ArrayList<>(subtitles));
        activity.startActivity(intent);
    }

    static void openStream(Activity activity, MediaTransfer.Source source, String title) {
        Intent intent = new Intent(activity, PlaybackActivity.class);
        intent.setData(Uri.parse(source.uri().toString())).putExtra(Intent.EXTRA_TITLE, title)
            .putExtra("stream", true).putExtra("streamKind", source.kind())
            .putExtra("streamReferrer", source.referrer()).putExtra("streamAgent", source.userAgent());
        activity.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        uri = getIntent().getData();
        online = getIntent().getBooleanExtra("stream", false);
        if (uri == null || (online ? !"https".equals(uri.getScheme())
                || BrowserAddress.explicitAddress(uri.toString()) == null : !"content".equals(uri.getScheme()))) {
            finish();
            return;
        }
        subtitleFiles = readSubtitleUris();
        if (state != null) {
            position = state.getInt("position");
            playWhenReady = state.getBoolean("playing", true);
            fullscreen = state.getBoolean("fullscreen");
            speedIndex = state.getInt("speed", 1);
            savedHistoryPosition = state.getInt("historyPosition");
            completedPlayback = state.getBoolean("completedPlayback");
            waitingForReplay = state.getBoolean("waitingForReplay");
        } else if (!online) {
            WatchHistory.State history = WatchHistory.read(this, uri);
            position = history.positionMs();
            savedHistoryPosition = position;
            waitingForReplay = history.watched() && position == 0;
        }
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        createViews();
        applyFullscreen();
    }

    @SuppressWarnings("deprecation")
    private ArrayList<Uri> readSubtitleUris() {
        Intent intent = getIntent();
        ArrayList<Uri> files = Build.VERSION.SDK_INT >= 33
            ? intent.getParcelableArrayListExtra("subtitles", Uri.class)
            : intent.getParcelableArrayListExtra("subtitles");
        return files == null ? new ArrayList<>() : files;
    }

    private void createViews() {
        FrameLayout screen = new FrameLayout(this);
        screen.setBackgroundColor(Color.BLACK);
        setContentView(screen);

        if (online) {
            streaming = new OnlinePlayback(this, new OnlinePlayback.Events() {
                public void ready() { onStreamReady(); }
                public void buffering() {
                    message.setText("Mise en mémoire tampon…");
                    message.setVisibility(View.VISIBLE);
                    setControlsVisible(true);
                }
                public void ended() { onPlaybackComplete(); }
                public void error() { showPlaybackError(); }
                public void playingChanged() {
                    if (prepared) {
                        updateTimeline();
                        scheduleHideControls();
                    }
                }
            });
            screen.addView(streaming.view, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        } else {
            video = new VideoView(this);
            screen.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        }
        View touchArea = new View(this);
        touchArea.setContentDescription("Afficher ou masquer les commandes de lecture");
        touchArea.setOnClickListener(view -> setControlsVisible(!controlsVisible || !prepared));
        GestureDetector gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent event) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent event) {
                touchArea.performClick();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent event) {
                skip(event.getX() < touchArea.getWidth() / 2f ? -SKIP_MILLIS : SKIP_MILLIS);
                return true;
            }
        });
        touchArea.setOnTouchListener((view, event) -> gestures.onTouchEvent(event));
        screen.addView(touchArea, new FrameLayout.LayoutParams(-1, -1));

        FrameLayout overlay = new FrameLayout(this);
        controlsOverlay = overlay;
        screen.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlay.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(6), dp(12), dp(12));
        header.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] {0xD9000000, Color.TRANSPARENT}));
        overlay.addView(header, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        Button back = button("Retour", PANEL, TEXT);
        back.setOnClickListener(view -> finish());
        header.addView(back);
        String name = getIntent().getStringExtra(Intent.EXTRA_TITLE);
        TextView title = ClideoStyle.label(this, name == null || name.isEmpty() ? "Vidéo" : name, 19, TEXT, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setAccessibilityHeading(true);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, -2, 1);
        titleParams.setMarginStart(dp(14));
        header.addView(title, titleParams);
        fullscreenButton = button(fullscreen ? "Réduire" : "Plein écran", PANEL, TEXT);
        fullscreenButton.setOnClickListener(view -> toggleFullscreen());
        header.addView(fullscreenButton);
        if (video != null) {
        video.setOnPreparedListener(player -> {
            this.player = player;
            player.setOnSeekCompleteListener(seekingPlayer -> {
                if (seekingPlayer == this.player && nearRequestedSeek()) historySeekPending = false;
            });
            appliedSpeedIndex = 1;
            prepared = true;
            timeline.setMax(Math.max(1, video.getDuration()));
            boolean seekable = video.getDuration() > 0 && (video.canSeekBackward() || video.canSeekForward());
            timeline.setEnabled(seekable);
            rewind.setEnabled(seekable);
            forward.setEnabled(seekable);
            play.setEnabled(true);
            speedButton.setEnabled(true);
            message.setVisibility(View.GONE);
            if (position > 0) seekTo(position);
            if (playWhenReady && resumed) startVideo();
            attachSubtitles();
            updateTimeline();
            scheduleHideControls();
        });
        video.setOnCompletionListener(player -> onPlaybackComplete());
        video.setOnErrorListener((player, what, extra) -> {
            showPlaybackError();
            return true;
        });
        video.setOnInfoListener((player, what, extra) -> {
            if (externalSubtitleAdded && what == MediaPlayer.MEDIA_INFO_METADATA_UPDATE) {
                selectWebVtt(player);
            }
            return false;
        });
        }

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(16), dp(8), dp(16), dp(12));
        controls.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] {Color.TRANSPARENT, 0xE8000000}));
        overlay.addView(controls, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        message = label("Ouverture de la vidéo…", 14, MUTED);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        controls.addView(message);

        timeline = new SeekBar(this);
        timeline.setContentDescription("Position de lecture");
        timeline.setProgressTintList(ColorStateList.valueOf(ACCENT));
        if (online) timeline.setSecondaryProgressTintList(ColorStateList.valueOf(MUTED));
        timeline.setThumbTintList(ColorStateList.valueOf(ACCENT));
        timeline.setEnabled(false);
        controls.addView(timeline, new LinearLayout.LayoutParams(-1, dp(44)));
        timeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                seeking = true;
                clock.removeCallbacks(hideControls);
            }

            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser) {
                    elapsed.setText(formatTime(progress));
                    if (prepared && !seeking) seekTo(progress);
                }
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                if (prepared) seekTo(bar.getProgress());
                seeking = false;
                scheduleHideControls();
            }
        });

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        controls.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        elapsed = label("0:00", 13, MUTED);
        elapsed.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        actions.addView(elapsed, new LinearLayout.LayoutParams(0, -2, 1));
        speedButton = button(SPEED_LABELS[speedIndex], PANEL, TEXT);
        speedButton.setContentDescription("Vitesse de lecture");
        speedButton.setEnabled(false);
        speedButton.setOnClickListener(view -> chooseSpeed());
        actions.addView(speedButton);
        duration = label("0:00", 13, MUTED);
        duration.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        actions.addView(duration, new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout playbackActions = new LinearLayout(this);
        playbackActions.setGravity(Gravity.CENTER);
        overlay.addView(playbackActions, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        rewind = button("−5 s", PANEL, TEXT);
        rewind.setContentDescription("Reculer de 5 secondes");
        rewind.setEnabled(false);
        rewind.setOnClickListener(view -> skip(-SKIP_MILLIS));
        playbackActions.addView(rewind);
        play = button("Lire", ACCENT, ACCENT_TEXT);
        play.setEnabled(false);
        play.setOnClickListener(view -> {
            if (!prepared) return;
            playWhenReady = online ? !playWhenReady : !video.isPlaying();
            if (playWhenReady) {
                if (completedPlayback || (mediaDuration() > 0 && mediaPosition() >= mediaDuration())) {
                    seekTo(0);
                }
                startVideo();
            } else {
                pauseVideo();
                saveHistory();
            }
            updateTimeline();
            scheduleHideControls();
        });
        LinearLayout.LayoutParams playParams = new LinearLayout.LayoutParams(dp(96), -2);
        playParams.setMargins(dp(8), 0, dp(8), 0);
        playbackActions.addView(play, playParams);
        forward = button("+5 s", PANEL, TEXT);
        forward.setContentDescription("Avancer de 5 secondes");
        forward.setEnabled(false);
        forward.setOnClickListener(view -> skip(SKIP_MILLIS));
        playbackActions.addView(forward);
        fallback = button(online ? "Réessayer" : "Ouvrir dans un autre lecteur", BACKGROUND, TEXT);
        fallback.setVisibility(View.GONE);
        fallback.setOnClickListener(view -> {
            if (online) {
                playWhenReady = true;
                loadVideo();
            } else openExternal();
        });
        LinearLayout.LayoutParams fallbackParams = new LinearLayout.LayoutParams(-1, -2);
        fallbackParams.topMargin = dp(8);
        controls.addView(fallback, fallbackParams);

        skipFeedback = label("", 16, TEXT);
        skipFeedback.setBackground(ClideoStyle.surface(this, 0xD9192332, 20));
        skipFeedback.setPadding(dp(16), dp(8), dp(16), dp(8));
        skipFeedback.setVisibility(View.GONE);
        FrameLayout.LayoutParams feedbackParams = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL);
        feedbackParams.setMargins(dp(24), 0, dp(24), 0);
        screen.addView(skipFeedback, feedbackParams);
    }

    private void onStreamReady() {
        boolean first = !prepared;
        prepared = true;
        timeline.setMax(Math.max(1, mediaDuration()));
        boolean seekable = mediaDuration() > 0 && streaming.canSeek();
        timeline.setEnabled(seekable);
        rewind.setEnabled(seekable);
        forward.setEnabled(seekable);
        play.setEnabled(true);
        speedButton.setEnabled(true);
        message.setVisibility(View.GONE);
        if (first && playWhenReady && resumed) startVideo();
        updateTimeline();
        scheduleHideControls();
    }

    private void onPlaybackComplete() {
        playWhenReady = false;
        pendingSeek = -1;
        historySeekPending = false;
        completedPlayback = true;
        waitingForReplay = true;
        savedHistoryPosition = 0;
        if (!online) WatchHistory.complete(this, uri, mediaDuration());
        updateTimeline();
        setControlsVisible(true);
    }

    private int mediaPosition() { return online ? streaming.position() : video.getCurrentPosition(); }
    private int mediaDuration() { return online ? streaming.duration() : video.getDuration(); }
    private boolean isPlaying() { return online ? streaming.isPlaying() : video.isPlaying(); }

    private void pauseVideo() {
        if (online) streaming.pause();
        else video.pause();
    }

    private void toggleFullscreen() {
        fullscreen = !fullscreen;
        applyFullscreen();
        fullscreenButton.setText(fullscreen ? "Réduire" : "Plein écran");
        setRequestedOrientation(fullscreen ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        scheduleHideControls();
    }

    @SuppressWarnings("deprecation")
    private void applyFullscreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController bars = getWindow().getInsetsController();
            if (bars == null) return;
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (fullscreen) {
                bars.hide(WindowInsets.Type.systemBars());
            } else {
                bars.show(WindowInsets.Type.systemBars());
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(fullscreen
                ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                : 0);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyFullscreen();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (fullscreen) {
            toggleFullscreen();
            setControlsVisible(true);
        } else {
            super.onBackPressed();
        }
    }

    private void setControlsVisible(boolean visible) {
        clock.removeCallbacks(hideControls);
        if (controlsVisible != visible) {
            controlsVisible = visible;
            controlsOverlay.animate().cancel();
            if (visible) {
                controlsOverlay.setVisibility(View.VISIBLE);
            }
            controlsOverlay.animate().alpha(visible ? 1f : 0f).setDuration(150).withEndAction(() -> {
                if (!controlsVisible) controlsOverlay.setVisibility(View.GONE);
            }).start();
        }
        if (visible) scheduleHideControls();
    }

    private void scheduleHideControls() {
        clock.removeCallbacks(hideControls);
        AccessibilityManager accessibility = getSystemService(AccessibilityManager.class);
        if (controlsVisible && resumed && prepared && isPlaying() && !seeking
                && (accessibility == null || !accessibility.isTouchExplorationEnabled())) {
            clock.postDelayed(hideControls, 3200);
        }
    }

    private void seekTo(int target) {
        pendingSeek = Math.max(0, Math.min(target, mediaDuration()));
        pendingSeekTime = SystemClock.uptimeMillis();
        historySeekPending = true;
        if (pendingSeek < mediaDuration()) completedPlayback = false;
        if (online) streaming.seekTo(pendingSeek);
        else video.seekTo(pendingSeek);
        updateTimeline();
    }

    private int playbackPosition() {
        if (pendingSeek >= 0 && SystemClock.uptimeMillis() - pendingSeekTime < 500) return pendingSeek;
        return mediaPosition();
    }

    private boolean nearRequestedSeek() {
        return pendingSeek >= 0
            && Math.abs((long) mediaPosition() - pendingSeek) <= SEEK_TOLERANCE_MILLIS;
    }

    private int historyPosition() {
        // A slow seek may outlive the timeline preview. Keep its target if the player still reports
        // the old position when the user closes or rotates the screen.
        if (historySeekPending) {
            long elapsedSinceSeek = SystemClock.uptimeMillis() - pendingSeekTime;
            if (elapsedSinceSeek >= 2500 || elapsedSinceSeek >= 500 && nearRequestedSeek()) {
                historySeekPending = false;
            }
        }
        return historySeekPending ? pendingSeek : mediaPosition();
    }

    private void saveHistoryPeriodically() {
        if (online) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastHistoryCheck < HISTORY_INTERVAL_MILLIS) return;
        lastHistoryCheck = now;
        if (prepared && !seeking && isPlaying()) saveHistory();
    }

    private void saveHistory() {
        if (online || !prepared || completedPlayback) return;
        int length = mediaDuration();
        int current = historyPosition();
        if (length <= 0 || current >= length || current == savedHistoryPosition
                || (waitingForReplay && current < MIN_REPLAY_MILLIS)) return;
        WatchHistory.save(this, uri, current, length);
        savedHistoryPosition = current;
        waitingForReplay = false;
    }

    private void skip(int delta) {
        if (!prepared || !timeline.isEnabled()) return;
        int start = playbackPosition();
        seekTo(start + delta);
        long now = SystemClock.uptimeMillis();
        if (now - skipTime > 850 || Integer.signum(skipDelta) != Integer.signum(delta)) skipDelta = 0;
        skipDelta += delta;
        skipTime = now;
        skipFeedback.setText((skipDelta < 0 ? "−" : "+") + (Math.abs(skipDelta) / 1000) + " s");
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) skipFeedback.getLayoutParams();
        params.gravity = (delta < 0 ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL;
        skipFeedback.setLayoutParams(params);
        skipFeedback.animate().cancel();
        skipFeedback.setAlpha(1f);
        skipFeedback.setVisibility(View.VISIBLE);
        clock.removeCallbacks(hideSkip);
        clock.postDelayed(hideSkip, 700);
        scheduleHideControls();
    }

    private void fadeSkipFeedback() {
        skipFeedback.animate().alpha(0f).setDuration(160)
            .withEndAction(() -> skipFeedback.setVisibility(View.GONE)).start();
    }

    private void chooseSpeed() {
        clock.removeCallbacks(hideControls);
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("Vitesse de lecture")
            .setSingleChoiceItems(SPEED_LABELS, speedIndex, (picker, index) -> {
                speedIndex = index;
                if (prepared && appliedSpeedIndex != speedIndex && (online || isPlaying())) applySpeed();
                speedButton.setText(SPEED_LABELS[speedIndex]);
                picker.dismiss();
            })
            .setNegativeButton("Annuler", null)
            .create();
        dialog.setOnDismissListener(picker -> scheduleHideControls());
        dialog.show();
    }

    private void startVideo() {
        if (online) streaming.play();
        else video.start();
        if (appliedSpeedIndex != speedIndex) applySpeed();
    }

    private void applySpeed() {
        if (online) {
            streaming.speed(SPEEDS[speedIndex]);
            appliedSpeedIndex = speedIndex;
            return;
        }
        if (player == null) return;
        try {
            PlaybackParams params = player.getPlaybackParams();
            player.setPlaybackParams(params.setSpeed(SPEEDS[speedIndex]));
            appliedSpeedIndex = speedIndex;
        } catch (IllegalArgumentException | IllegalStateException unsupported) {
            speedIndex = appliedSpeedIndex;
            speedButton.setText(SPEED_LABELS[speedIndex]);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (video != null || streaming != null) loadVideo();
    }

    private void loadVideo() {
        prepared = false;
        pendingSeek = -1;
        historySeekPending = false;
        externalSubtitleAdded = false;
        subtitleData = null;
        message.setText(online ? "Mise en mémoire tampon…" : "Ouverture de la vidéo…");
        message.setVisibility(View.VISIBLE);
        fallback.setVisibility(View.GONE);
        play.setEnabled(false);
        timeline.setEnabled(false);
        rewind.setEnabled(false);
        forward.setEnabled(false);
        speedButton.setEnabled(false);
        setControlsVisible(true);
        int openGeneration = ++generation;
        try {
            if (online) {
                appliedSpeedIndex = 1;
                Intent intent = getIntent();
                streaming.load(uri, intent.getStringExtra("streamKind"), intent.getStringExtra("streamAgent"),
                    intent.getStringExtra("streamReferrer"), position);
                if (playWhenReady && resumed) startVideo();
            } else video.setVideoURI(uri);
        } catch (SecurityException | IllegalArgumentException error) {
            showPlaybackError();
            return;
        }
        if (!subtitleFiles.isEmpty()) {
            subtitleWorker.execute(() -> openSubtitles(openGeneration));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        lastHistoryCheck = SystemClock.uptimeMillis();
        if (prepared && playWhenReady) startVideo();
        if (video != null || streaming != null) clock.post(tick);
        scheduleHideControls();
    }

    @Override
    protected void onPause() {
        resumed = false;
        clock.removeCallbacks(tick);
        clock.removeCallbacks(hideControls);
        if (prepared) {
            position = historyPosition();
            saveHistory();
        }
        if (prepared || online && streaming != null) pauseVideo();
        super.onPause();
    }

    @Override
    protected void onStop() {
        generation++;
        prepared = false;
        player = null;
        subtitleData = null;
        if (video != null) video.stopPlayback();
        if (streaming != null) streaming.release();
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putInt("position", prepared ? historyPosition() : position);
        state.putBoolean("playing", playWhenReady);
        state.putBoolean("fullscreen", fullscreen);
        state.putInt("speed", speedIndex);
        state.putInt("historyPosition", savedHistoryPosition);
        state.putBoolean("completedPlayback", completedPlayback);
        state.putBoolean("waitingForReplay", waitingForReplay);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        clock.removeCallbacksAndMessages(null);
        subtitleWorker.shutdownNow();
        super.onDestroy();
    }

    private void updateTimeline() {
        if (!prepared) return;
        int current = playbackPosition();
        if (!seeking) {
            timeline.setProgress(current);
            elapsed.setText(formatTime(current));
        }
        if (online) timeline.setSecondaryProgress(streaming.buffered());
        duration.setText(formatTime(mediaDuration()));
        play.setText((online ? playWhenReady && !completedPlayback : isPlaying()) ? "Pause" : "Lire");
    }

    private void showPlaybackError() {
        if (online && prepared) position = historyPosition();
        prepared = false;
        player = null;
        playWhenReady = false;
        play.setEnabled(false);
        timeline.setEnabled(false);
        rewind.setEnabled(false);
        forward.setEnabled(false);
        speedButton.setEnabled(false);
        message.setText(online ? "Ce flux ne peut pas être lu. Réessaie ou choisis une autre source."
            : "Cette vidéo ne peut pas être lue dans Clideo.");
        message.setVisibility(View.VISIBLE);
        fallback.setVisibility(View.VISIBLE);
        setControlsVisible(true);
    }

    private void openExternal() {
        try {
            Intent open = new Intent(Intent.ACTION_VIEW);
            String type = getContentResolver().getType(uri);
            open.setDataAndType(uri, type != null && type.startsWith("video/") ? type : "video/*");
            open.setClipData(ClipData.newRawUri("Vidéo", uri));
            open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(open, "Ouvrir la vidéo"));
        } catch (ActivityNotFoundException | SecurityException error) {
            message.setText("Aucun autre lecteur ne peut ouvrir cette vidéo.");
        }
    }

    private void openSubtitles(int openGeneration) {
        for (Uri file : subtitleFiles) {
            if (Thread.currentThread().isInterrupted()) return;
            byte[] data = readSubtitles(file);
            if (data == null) continue;
            runOnUiThread(() -> {
                if (generation != openGeneration || isDestroyed()) return;
                subtitleData = data;
                attachSubtitles();
            });
            return;
        }
    }

    private void attachSubtitles() {
        if (!prepared || subtitleData == null) return;
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_TEXT_VTT);
        format.setString(MediaFormat.KEY_LANGUAGE, "und");
        format.setInteger(MediaFormat.KEY_IS_DEFAULT, 1);
        format.setInteger(MediaFormat.KEY_IS_FORCED_SUBTITLE, 1);
        externalSubtitleAdded = true;
        video.addSubtitleSource(new ByteArrayInputStream(subtitleData), format);
        subtitleData = null;
    }

    private byte[] readSubtitles(Uri file) {
        if (!"content".equals(file.getScheme())) return null;
        try (InputStream input = getContentResolver().openInputStream(file)) {
            if (input == null) return null;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int size; (size = input.read(buffer)) != -1;) {
                if (bytes.size() + size > MAX_SUBTITLE_BYTES) return null;
                bytes.write(buffer, 0, size);
            }
            String text = new String(bytes.toByteArray(), StandardCharsets.UTF_8).replaceFirst("^\uFEFF", "");
            if (text.startsWith("WEBVTT")) return text.getBytes(StandardCharsets.UTF_8);
            String normalized = text.replace("\r\n", "\n");
            String converted = SRT_TIME.matcher(normalized).replaceAll("$1.$2$3.$4");
            return converted.equals(normalized) ? null
                : ("WEBVTT\n\n" + converted).getBytes(StandardCharsets.UTF_8);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private void selectWebVtt(MediaPlayer player) {
        MediaPlayer.TrackInfo[] tracks = player.getTrackInfo();
        for (int index = tracks.length - 1; index >= 0; index--) {
            MediaFormat info = tracks[index].getFormat();
            if (info != null && MediaFormat.MIMETYPE_TEXT_VTT.equals(info.getString(MediaFormat.KEY_MIME))) {
                player.selectTrack(index);
                return;
            }
        }
    }

    private Button button(String value, int fill, int color) {
        Button view = ClideoStyle.button(this, value);
        ClideoStyle.paintButton(view, fill, color);
        view.setMinHeight(dp(48));
        view.setPadding(dp(14), 0, dp(14), 0);
        return view;
    }

    private TextView label(String value, int size, int color) {
        return ClideoStyle.label(this, value, size, color, false);
    }

    private static String formatTime(int value) {
        int total = Math.max(0, value) / 1000;
        int hours = total / 3600;
        int minutes = total / 60;
        return hours > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes % 60, total % 60)
            : String.format(Locale.ROOT, "%d:%02d", minutes, total % 60);
    }

    private int dp(int value) {
        return ClideoStyle.dp(this, value);
    }
}
