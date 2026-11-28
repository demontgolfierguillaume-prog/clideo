package fr.video.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.webkit.CookieManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DownloadService extends Service {
    static final String OPEN_DOWNLOADS = "fr.video.mobile.OPEN_DOWNLOADS";
    private static final String CHANNEL = "video_transfers";
    private static final int NOTIFICATION_ID = 1;
    private static final int PARALLEL_LIMIT = 2;

    // Service callbacks, listeners and queue state are all confined to the main thread.
    private static final Set<Runnable> listeners = new LinkedHashSet<>();
    private static List<String> progress = new ArrayList<>();
    private static String lastResult = "";
    private static long libraryRevision;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService workers = Executors.newFixedThreadPool(PARALLEL_LIMIT);
    private final ArrayDeque<Job> waiting = new ArrayDeque<>();
    private final Set<Job> running = new LinkedHashSet<>();
    private int latestStart;
    private PowerManager.WakeLock wakeLock;

    private static final class Job {
        final String title;
        final MediaTransfer.Source video;
        final List<MediaTransfer.Source> subtitles;
        String stage = "Connexion…";

        Job(String title, MediaTransfer.Source video, List<MediaTransfer.Source> subtitles) {
            this.title = title;
            this.video = video;
            this.subtitles = subtitles;
        }
    }

    static void enqueue(Context context, String title, MediaTransfer.Source video,
                        List<MediaTransfer.Source> subtitles) {
        Intent command = new Intent(context, DownloadService.class);
        command.putExtra("title", title);
        command.putExtra("video", pack(video));
        ArrayList<Bundle> tracks = new ArrayList<>();
        for (MediaTransfer.Source subtitle : subtitles) tracks.add(pack(subtitle));
        command.putParcelableArrayListExtra("tracks", tracks);
        context.startForegroundService(command);
    }

    private static Bundle pack(MediaTransfer.Source source) {
        Bundle bundle = new Bundle();
        bundle.putString("url", source.uri().toString());
        bundle.putString("referrer", source.referrer());
        bundle.putString("userAgent", source.userAgent());
        bundle.putString("kind", source.kind());
        return bundle;
    }

    private static MediaTransfer.Source unpack(Bundle bundle) {
        return new MediaTransfer.Source(URI.create(bundle.getString("url")),
            bundle.getString("referrer"), bundle.getString("userAgent"), bundle.getString("kind"));
    }

    static void observe(Runnable listener) {
        listeners.add(listener);
        listener.run();
    }

    static void forget(Runnable listener) {
        listeners.remove(listener);
    }

    static List<String> progress() { return progress; }
    static String lastResult() { return lastResult; }
    static long libraryRevision() { return libraryRevision; }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Téléchargements en cours",
            NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
        wakeLock = getSystemService(PowerManager.class)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Clideo:VideoTransfers");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        latestStart = startId;
        startForeground(NOTIFICATION_ID, notification());
        if (intent != null) {
            ArrayList<Bundle> tracks = intent.getParcelableArrayListExtra("tracks");
            List<MediaTransfer.Source> subtitles = new ArrayList<>();
            for (Bundle track : tracks) subtitles.add(unpack(track));
            waiting.add(new Job(intent.getStringExtra("title"), unpack(intent.getBundleExtra("video")), subtitles));
        }
        startWaiting();
        return START_NOT_STICKY;
    }

    private void startWaiting() {
        while (running.size() < PARALLEL_LIMIT && !waiting.isEmpty()) {
            Job job = waiting.remove();
            running.add(job);
            workers.execute(() -> transfer(job));
        }
        publish();
        if (running.isEmpty()) {
            if (wakeLock.isHeld()) wakeLock.release();
            stopSelfResult(latestStart);
        } else if (!wakeLock.isHeld()) {
            wakeLock.acquire();
        }
    }

    private Notification notification() {
        Intent open = new Intent(this, MainActivity.class).setAction(OPEN_DOWNLOADS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String summary = running.size() + " en cours";
        if (!waiting.isEmpty()) summary += " · " + waiting.size() + " en attente";
        if (running.size() == 1 && waiting.isEmpty()) {
            Job job = running.iterator().next();
            summary = job.title + " · " + job.stage;
        }
        return new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Téléchargements Clideo")
            .setContentText(summary)
            .setContentIntent(tap)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build();
    }

    private void publish() {
        List<String> lines = new ArrayList<>();
        for (Job job : running) lines.add(job.title + " · " + job.stage);
        for (Job job : waiting) lines.add(job.title + " · En attente");
        progress = lines;
        for (Runnable listener : new ArrayList<>(listeners)) listener.run();
        if (!lines.isEmpty()) getSystemService(NotificationManager.class)
            .notify(NOTIFICATION_ID, notification());
    }

    private void stage(Job job, String message) {
        main.post(() -> {
            if (!running.contains(job)) return;
            job.stage = message;
            publish();
        });
    }

    private void transfer(Job job) {
        MediaTransfer transfer = new MediaTransfer(uri -> CookieManager.getInstance().getCookie(uri.toString()));
        String base = job.title + " " + new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT)
            .format(new Date()) + "-" + UUID.randomUUID().toString().substring(0, 8);
        List<Uri> files = new ArrayList<>();
        File[] transport = new File[1];
        long[] lastUpdate = {0};
        String resultMessage;
        boolean saved = false;
        try {
            MediaTransfer.Result result = transfer.save(job.video, file -> {
                if (!file.extension().equals("ts")) {
                    stage(job, "Réception de la vidéo…");
                    return pendingFile(base, file, files);
                }
                transport[0] = File.createTempFile("stream-", ".ts", getCacheDir());
                return new FileOutputStream(transport[0]);
            }, message -> {
                long now = SystemClock.elapsedRealtime();
                if (now - lastUpdate[0] >= 750) {
                    lastUpdate[0] = now;
                    stage(job, message);
                }
            });
            if (transport[0] != null) {
                stage(job, "Préparation du MP4…");
                Uri uri = createPendingFile(base, new MediaTransfer.Result("mp4", "video/mp4", ""), files);
                try (var descriptor = getContentResolver().openFileDescriptor(uri, "rw")) {
                    if (descriptor == null) throw new IOException("Impossible de créer le MP4.");
                    TsToMp4.copy(transport[0], descriptor.getFileDescriptor());
                }
            }
            if (!job.subtitles.isEmpty()) stage(job, "Enregistrement des sous-titres…");
            for (int i = 0; i < job.subtitles.size(); i++) {
                String name = job.subtitles.size() == 1 ? base : base + "." + (i + 1);
                transfer.save(job.subtitles.get(i), file -> pendingFile(name, file, files), ignored -> {});
            }
            if (Thread.currentThread().isInterrupted()) throw new IOException("Téléchargement interrompu.");
            ContentValues visible = new ContentValues();
            visible.put(MediaStore.Downloads.IS_PENDING, 0);
            // Publish subtitles before the video becomes visible in the library.
            for (int i = files.size() - 1; i >= 0; i--) {
                if (getContentResolver().update(files.get(i), visible, null, null) != 1) {
                    throw new IOException("Publication du fichier impossible.");
                }
            }
            saved = true;
            resultMessage = "Enregistré · " + job.title
                + (result.quality().isEmpty() ? "" : " · " + result.quality());
        } catch (IOException | RuntimeException e) {
            for (Uri uri : files) {
                try { getContentResolver().delete(uri, null, null); }
                catch (RuntimeException ignored) {}
            }
            resultMessage = "Échec · " + job.title
                + (e.getLocalizedMessage() == null ? "" : " · " + e.getLocalizedMessage());
        } finally {
            if (transport[0] != null) transport[0].delete();
        }
        final String message = resultMessage;
        final boolean libraryChanged = saved;
        main.post(() -> {
            if (!running.remove(job)) return;
            lastResult = message;
            if (libraryChanged) libraryRevision++;
            startWaiting();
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
        metadata.put(MediaStore.Downloads.RELATIVE_PATH, DownloadLibrary.RELATIVE_PATH);
        metadata.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, metadata);
        if (uri == null) throw new IOException("Impossible de créer le fichier.");
        files.add(uri);
        return uri;
    }

    @Override
    public void onTimeout(int startId, int foregroundServiceType) {
        lastResult = "Android a interrompu les téléchargements après le délai autorisé.";
        stopSelf();
    }

    @Override
    public void onDestroy() {
        waiting.clear();
        running.clear();
        workers.shutdownNow();
        if (wakeLock.isHeld()) wakeLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        publish();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
