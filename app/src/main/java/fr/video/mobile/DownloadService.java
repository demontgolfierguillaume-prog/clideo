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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

public final class DownloadService extends Service {
    static final String OPEN_DOWNLOADS = "fr.video.mobile.OPEN_DOWNLOADS";
    private static final String CHANNEL = "video_transfers";
    private static final int NOTIFICATION_ID = 1;
    private static final int PARALLEL_LIMIT = 2;

    // Service callbacks, listeners and queue state are all confined to the main thread.
    private static final Set<Runnable> listeners = new LinkedHashSet<>();
    enum State { WAITING, RUNNING, PAUSED, CANCELLING, DONE, FAILED, CANCELLED }
    record Row(String id, String title, String detail, State state) {}

    private static DownloadService service;
    private static final List<Row> history = new ArrayList<>();
    private static List<Row> rows = new ArrayList<>();
    private static List<String> progress = new ArrayList<>();
    private static String lastResult = "";
    private static long libraryRevision;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final Semaphore slots = new Semaphore(PARALLEL_LIMIT, true);
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private int latestStart;
    private PowerManager.WakeLock wakeLock;

    private record YouTubeJob(MediaTransfer.Source audio, long videoLength, long audioLength,
                              boolean webm, String quality) {}

    private static final class Job implements MediaTransfer.Control {
        final String id = UUID.randomUUID().toString();
        final String title;
        final MediaTransfer.Source video;
        final List<MediaTransfer.Source> subtitles;
        final int requestedHeight;
        final YouTubeJob youtube;
        final Semaphore slots;
        State state = State.WAITING;
        String stage = "Connexion…";
        boolean started;
        boolean holdsSlot; // Worker thread only.
        volatile long pauses;
        private boolean permitted;
        private boolean aborted;
        private boolean committing;
        private Thread thread;

        Job(String title, MediaTransfer.Source video, List<MediaTransfer.Source> subtitles,
                Semaphore slots, int requestedHeight, YouTubeJob youtube) {
            this.requestedHeight = requestedHeight;
            this.youtube = youtube;
            this.title = title;
            this.video = video;
            this.subtitles = subtitles;
            this.slots = slots;
        }

        synchronized boolean suspend() {
            if (committing) return false;
            permitted = false;
            pauses++;
            return true;
        }

        synchronized void allow() {
            permitted = true;
            notifyAll();
        }

        synchronized boolean abort() {
            if (committing) return false;
            aborted = true;
            if (thread != null) thread.interrupt();
            notifyAll();
            return true;
        }

        synchronized void setThread(Thread worker) { thread = worker; }

        @Override
        public synchronized void checkCancelled() throws IOException {
            if (aborted || Thread.currentThread().isInterrupted()) throw cancelled();
        }

        @Override
        public long pauses() { return pauses; }

        @Override
        public void checkpoint() throws IOException {
            try {
                for (;;) {
                    synchronized (this) {
                        checkCancelled();
                        while (!permitted) {
                            releaseSlot();
                            wait();
                            checkCancelled();
                        }
                        if (holdsSlot) return;
                    }
                    slots.acquire();
                    holdsSlot = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw cancelled();
            }
        }

        void beginCommit() throws IOException {
            for (;;) {
                checkpoint();
                synchronized (this) {
                    checkCancelled();
                    if (permitted) {
                        committing = true;
                        return;
                    }
                }
            }
        }

        void releaseSlot() {
            if (!holdsSlot) return;
            holdsSlot = false;
            slots.release();
        }

        private static IOException cancelled() {
            return new IOException("Téléchargement annulé.");
        }
    }

    static List<Row> rows() { return rows; }

    static void pause(String id) {
        if (service != null) service.change(id, State.PAUSED);
    }

    static void resume(String id) {
        if (service != null) service.change(id, State.WAITING);
    }

    static void cancel(String id) {
        if (service != null) service.change(id, State.CANCELLING);
    }

    private void change(String id, State next) {
        Job job = jobs.get(id);
        if (job == null) return;
        if (next == State.PAUSED && (job.state == State.RUNNING || job.state == State.WAITING)) {
            if (!job.suspend()) return;
            job.state = State.PAUSED;
        } else if (next == State.WAITING && job.state == State.PAUSED) {
            job.state = State.WAITING;
        } else if (next == State.CANCELLING && job.state != State.CANCELLING) {
            if (!job.abort()) return;
            job.state = State.CANCELLING;
            if (!job.started) finish(job, State.CANCELLED, "");
        }
        startWaiting();
    }

    static void enqueue(Context context, String title, MediaTransfer.Source video,
                        List<MediaTransfer.Source> subtitles, int requestedHeight) {
        enqueue(context, title, video, subtitles, requestedHeight, null);
    }

    static void enqueueYouTube(Context context, String title, MediaTransfer.Source video,
                               MediaTransfer.Source audio, long videoLength, long audioLength,
                               boolean webm, String quality) {
        enqueue(context, title, video, java.util.Collections.emptyList(), 0,
            new YouTubeJob(audio, videoLength, audioLength, webm, quality));
    }

    private static void enqueue(Context context, String title, MediaTransfer.Source video,
                                List<MediaTransfer.Source> subtitles, int requestedHeight, YouTubeJob youtube) {
        Intent command = new Intent(context, DownloadService.class);
        command.putExtra("title", title);
        command.putExtra("video", pack(video));
        command.putExtra("requestedHeight", requestedHeight);
        ArrayList<Bundle> tracks = new ArrayList<>();
        for (MediaTransfer.Source subtitle : subtitles) tracks.add(pack(subtitle));
        command.putParcelableArrayListExtra("tracks", tracks);
        if (youtube != null) {
            command.putExtra("youtube", true);
            command.putExtra("videoLength", youtube.videoLength());
            command.putExtra("audioLength", youtube.audioLength());
            command.putExtra("webm", youtube.webm());
            command.putExtra("quality", youtube.quality());
            if (youtube.audio() != null) command.putExtra("audio", pack(youtube.audio()));
        }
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
        service = this;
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
            Bundle audio = intent.getBundleExtra("audio");
            YouTubeJob youtube = intent.getBooleanExtra("youtube", false)
                ? new YouTubeJob(audio == null ? null : unpack(audio), intent.getLongExtra("videoLength", 0),
                    intent.getLongExtra("audioLength", 0), intent.getBooleanExtra("webm", false),
                    intent.getStringExtra("quality")) : null;
            Job job = new Job(intent.getStringExtra("title"), unpack(intent.getBundleExtra("video")), subtitles, slots,
                intent.getIntExtra("requestedHeight", 0), youtube);
            jobs.put(job.id, job);
        }
        startWaiting();
        return START_NOT_STICKY;
    }

    private int count(State state) {
        int count = 0;
        for (Job job : jobs.values()) if (job.state == state) count++;
        return count;
    }

    private void startWaiting() {
        int active = count(State.RUNNING);
        for (Job job : jobs.values()) {
            if (active >= PARALLEL_LIMIT) break;
            if (job.state != State.WAITING) continue;
            active++;
            job.state = State.RUNNING;
            job.allow();
            if (!job.started) {
                job.started = true;
                workers.execute(() -> transfer(job));
            }
        }
        if (active > 0 && !wakeLock.isHeld()) wakeLock.acquire();
        if (active == 0 && wakeLock.isHeld()) wakeLock.release();
        publish();
        if (jobs.isEmpty()) stopSelfResult(latestStart);
    }

    private Notification notification() {
        Intent open = new Intent(this, MainActivity.class).setAction(OPEN_DOWNLOADS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        int active = count(State.RUNNING);
        int waiting = count(State.WAITING);
        int paused = count(State.PAUSED);
        String summary = active + " en cours";
        if (waiting > 0) summary += " · " + waiting + " en attente";
        if (paused > 0) summary += " · " + paused + " en pause";
        if (count(State.CANCELLING) > 0) summary += " · Annulation…";
        return new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Téléchargements Clideo")
            .setContentText(summary)
            .setContentIntent(tap)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(0, 0, active > 0)
            .build();
    }

    private void publish() {
        List<Row> snapshot = new ArrayList<>();
        List<String> active = new ArrayList<>();
        for (Job job : jobs.values()) {
            snapshot.add(new Row(job.id, job.title, job.stage, job.state));
            if (job.state == State.RUNNING || job.state == State.WAITING) active.add(job.title);
        }
        snapshot.addAll(history);
        rows = java.util.Collections.unmodifiableList(snapshot);
        progress = active;
        for (Runnable listener : new ArrayList<>(listeners)) listener.run();
        if (!jobs.isEmpty()) getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification());
    }

    private void stage(Job job, String message) {
        main.post(() -> {
            if (jobs.get(job.id) != job || job.state == State.CANCELLING) return;
            job.stage = message;
            publish();
        });
    }

    private void finish(Job job, State state, String detail) {
        jobs.remove(job.id);
        history.add(0, new Row(job.id, job.title, detail, state));
        if (history.size() > 20) history.remove(history.size() - 1);
        if (state == State.DONE) libraryRevision++;
        lastResult = switch (state) {
            case DONE -> "Enregistré · " + job.title;
            case CANCELLED -> "Annulé · " + job.title;
            default -> "Échec · " + job.title;
        };
    }

    private void transfer(Job job) {
        job.setThread(Thread.currentThread());
        MediaTransfer transfer = new MediaTransfer(
            uri -> CookieManager.getInstance().getCookie(uri.toString()), job);
        String base = job.title + " " + new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT)
            .format(new Date()) + "-" + UUID.randomUUID().toString().substring(0, 8);
        List<Uri> files = new ArrayList<>();
        File[] transport = new File[1];
        long[] lastUpdate = {0};
        String detail;
        boolean saved = false;
        try {
            MediaTransfer.Result result = job.youtube != null ? saveYouTube(job, base, files, transfer)
                : transfer.save(job.video, file -> {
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
            }, job.requestedHeight, getCacheDir());
            if (transport[0] != null) {
                stage(job, "Préparation du MP4…");
                Uri uri = createPendingFile(base, new MediaTransfer.Result("mp4", "video/mp4", ""), files);
                try (var descriptor = getContentResolver().openFileDescriptor(uri, "rw")) {
                    if (descriptor == null) throw new IOException("Impossible de créer le MP4.");
                    TsToMp4.copy(transport[0], descriptor.getFileDescriptor(), job);
                }
            }
            if (!job.subtitles.isEmpty()) stage(job, "Enregistrement des sous-titres…");
            for (int i = 0; i < job.subtitles.size(); i++) {
                String name = job.subtitles.size() == 1 ? base : base + "." + (i + 1);
                transfer.save(job.subtitles.get(i), file -> pendingFile(name, file, files), ignored -> {});
            }
            job.beginCommit();
            ContentValues visible = new ContentValues();
            visible.put(MediaStore.Downloads.IS_PENDING, 0);
            // Publish subtitles before the video becomes visible in the library.
            for (int i = files.size() - 1; i >= 0; i--) {
                if (getContentResolver().update(files.get(i), visible, null, null) != 1) {
                    throw new IOException("Publication du fichier impossible.");
                }
            }
            saved = true;
            detail = result.quality();
        } catch (IOException | RuntimeException e) {
            for (Uri uri : files) {
                try { getContentResolver().delete(uri, null, null); }
                catch (RuntimeException ignored) {}
            }
            detail = e.getLocalizedMessage() == null ? "" : e.getLocalizedMessage();
        } finally {
            if (transport[0] != null) transport[0].delete();
            job.setThread(null);
            job.releaseSlot();
        }
        final String message = detail;
        final boolean libraryChanged = saved;
        main.post(() -> {
            if (jobs.get(job.id) != job) return;
            State state = job.state == State.CANCELLING ? State.CANCELLED
                : libraryChanged ? State.DONE : State.FAILED;
            finish(job, state, state == State.CANCELLED ? "" : message);
            startWaiting();
        });
    }

    private MediaTransfer.Result saveYouTube(Job job, String base, List<Uri> files,
                                              MediaTransfer transfer) throws IOException {
        YouTubeJob spec = job.youtube;
        String extension = spec.webm() ? "webm" : "mp4";
        MediaTransfer.Result result = new MediaTransfer.Result(extension, "video/" + extension, spec.quality());
        File video = File.createTempFile("clideo-video-", "." + extension, getCacheDir());
        File audio = null;
        try {
            receiveYouTubeTrack(job, transfer, job.video, video, spec.videoLength(), "Vidéo");
            if (spec.audio() != null) {
                audio = File.createTempFile("clideo-audio-", "." + extension, getCacheDir());
                receiveYouTubeTrack(job, transfer, spec.audio(), audio, spec.audioLength(), "Audio");
                stage(job, "Assemblage de la vidéo et du son…");
                Uri uri = createPendingFile(base, result, files);
                try (var descriptor = getContentResolver().openFileDescriptor(uri, "rw")) {
                    if (descriptor == null) throw new IOException("Impossible de créer le fichier vidéo.");
                    Mp4TrackJoiner.join(video, audio, descriptor.getFileDescriptor(), job, spec.webm());
                }
            } else {
                Mp4TrackJoiner.validate(video, spec.webm());
                stage(job, "Enregistrement de la vidéo…");
                try (var input = new java.io.FileInputStream(video);
                     var output = pendingFile(base, result, files)) {
                    byte[] buffer = new byte[65_536];
                    for (int count; (count = input.read(buffer)) >= 0;) {
                        job.checkpoint();
                        output.write(buffer, 0, count);
                    }
                }
            }
            return result;
        } finally {
            video.delete();
            if (audio != null) audio.delete();
        }
    }

    private void receiveYouTubeTrack(Job job, MediaTransfer transfer, MediaTransfer.Source source,
                                     File destination, long length, String label) throws IOException {
        stage(job, "Réception · " + label);
        long[] lastUpdate = {0};
        try (var output = new FileOutputStream(destination)) {
            transfer.saveCompleteTrack(source, output, message -> {
                long now = SystemClock.elapsedRealtime();
                if (now - lastUpdate[0] >= 750) {
                    lastUpdate[0] = now;
                    stage(job, label + " · " + message);
                }
            }, length, job.youtube.webm());
        }
        if (length > 0 && destination.length() != length) {
            throw new IOException("La piste " + label.toLowerCase(Locale.ROOT) + " est incomplète.");
        }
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
        if (service == this) service = null;
        for (Job job : new ArrayList<>(jobs.values())) {
            job.abort();
            finish(job, State.CANCELLED, "");
        }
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
