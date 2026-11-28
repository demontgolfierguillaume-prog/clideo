package fr.video.mobile;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Function;


final class MediaTransfer {
    private static final int PARALLEL_SEGMENTS = 5;
    record Source(URI uri, String referrer, String userAgent, String kind) {}
    record Manifest(URI uri, List<String> lines) {}
    record Variant(URI uri, int height, long bandwidth) {}
    record PlaylistInfo(List<Variant> variants, boolean unsupported) {}
    record Result(String extension, String mime, String quality) {}

    interface Destination {
        OutputStream open(Result result) throws IOException;
    }

    interface Control {
        default void checkCancelled() throws IOException {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Téléchargement annulé.");
        }

        default void checkpoint() throws IOException { checkCancelled(); }
        default long pauses() { return 0; }
    }

    private final Function<URI, String> cookies;
    private final Control control;

    MediaTransfer(Function<URI, String> cookies) {
        this(cookies, new Control() {});
    }

    MediaTransfer(Function<URI, String> cookies, Control control) {
        this.cookies = cookies;
        this.control = control;
    }

    static boolean https(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
            && uri.getUserInfo() == null;
    }

    static String kind(String address, String mime) {
        String type = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        if (type.contains("mpegurl")) return "m3u8";
        if (type.startsWith("video/mp4")) return "mp4";
        if (type.startsWith("video/webm")) return "webm";
        if (type.startsWith("text/vtt")) return "vtt";
        String path;
        try {
            path = URI.create(address).getPath();
        } catch (IllegalArgumentException e) {
            return "";
        }
        if (path == null) return "";
        path = path.toLowerCase(Locale.ROOT);
        for (String extension : java.util.Arrays.asList("mp4", "webm", "m3u8", "vtt", "srt")) {
            if (path.endsWith("." + extension)) return extension;
        }
        return "";
    }

    private static byte[] readUpTo(InputStream input, int limit) throws IOException {
        var output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[Math.min(8192, limit)];
        while (output.size() < limit) {
            int count = input.read(buffer, 0, Math.min(buffer.length, limit - output.size()));
            if (count < 0) break;
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private long copySegment(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[65_536];
        long total = 0;
        for (;;) {
            control.checkCancelled();
            int count = input.read(buffer);
            if (count < 0) break;
            control.checkCancelled();
            output.write(buffer, 0, count);
            total += count;
        }
        return total;
    }

    private HttpURLConnection connect(Source source, URI uri) throws IOException {
        return connect(source, uri, 0);
    }

    private static int probeTimeout(long deadline) throws IOException {
        long milliseconds = (deadline - System.nanoTime()) / 1_000_000;
        if (milliseconds <= 0 || Thread.currentThread().isInterrupted()) {
            throw new IOException("Temps de vérification écoulé.");
        }
        return (int) Math.min(1_200, milliseconds);
    }

    private HttpURLConnection connect(Source source, URI uri, long deadline) throws IOException {
        return connect(source, uri, deadline, 0, null);
    }

    private HttpURLConnection connect(Source source, URI uri, long deadline,
                                      long offset, String validator) throws IOException {
        control.checkpoint();
        return openConnection(source, uri, deadline, offset, validator);
    }

    private HttpURLConnection openConnection(Source source, URI uri, long deadline,
                                             long offset, String validator) throws IOException {
        for (int redirects = 0; redirects < 8; redirects++) {
            control.checkCancelled();
            if (!https(uri)) throw new IOException("Adresse HTTPS non valide.");
            HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(deadline == 0 ? 20_000 : probeTimeout(deadline));
            connection.setReadTimeout(deadline == 0 ? 30_000 : probeTimeout(deadline));
            connection.setRequestProperty("User-Agent", source.userAgent());
            if (deadline == 0) connection.setRequestProperty("Accept-Encoding", "identity");
            if (offset > 0) {
                connection.setRequestProperty("Range", "bytes=" + offset + "-");
                if (validator != null) connection.setRequestProperty("If-Range", validator);
            }
            if (!source.referrer().isEmpty()) {
                connection.setRequestProperty("Referer", source.referrer());
            }
            String cookie = cookies.apply(uri);
            if (cookie != null && !cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
            try {
                int status = connection.getResponseCode();
                if (status == (offset > 0 ? 206 : 200)) return connection;
                if (status >= 300 && status < 400) {
                    String location = connection.getHeaderField("Location");
                    if (location != null) {
                        uri = uri.resolve(location);
                        connection.disconnect();
                        continue;
                    }
                }
                throw new IOException("Le serveur a renvoyé HTTP " + status + ".");
            } catch (IOException | RuntimeException e) {
                connection.disconnect();
                throw e;
            }
        }
        throw new IOException("Trop de redirections.");
    }

    Result save(Source source, Destination destination, Consumer<String> progress) throws IOException {
        return save(source, destination, progress, 0, null);
    }

    Result save(Source source, Destination destination, Consumer<String> progress,
                int requestedHeight, File cacheDirectory) throws IOException {
        long connectedAtPause = control.pauses();
        HttpURLConnection connection = connect(source, source.uri());
        try (var input = new BufferedInputStream(connection.getInputStream())) {
            String contentType = connection.getContentType();
            String format = kind(connection.getURL().toString(), contentType);
            input.mark(16);
            byte[] magic = readUpTo(input, 8);
            input.reset();
            if (new String(magic, StandardCharsets.US_ASCII).startsWith("#EXTM3U")
                    || format.equals("m3u8") || source.kind().equals("m3u8")) {
                Manifest manifest = readManifest(connection, input);
                input.close();
                connection.disconnect();
                return saveHls(source, manifest, destination, progress, requestedHeight, cacheDirectory);
            }
            if (requestedHeight > 0) {
                throw new IOException("La résolution sélectionnée ne peut plus être vérifiée.");
            }
            if (format.isEmpty()) format = source.kind();
            if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
                throw new IOException("Le serveur a renvoyé une page web au lieu de la vidéo.");
            }
            Result result = switch (format) {
                case "mp4" -> new Result("mp4", "video/mp4", "");
                case "webm" -> new Result("webm", "video/webm", "");
                case "vtt" -> new Result("vtt", "text/vtt", "");
                case "srt" -> new Result("srt", "application/x-subrip", "");
                default -> throw new IOException("Format de vidéo non reconnu.");
            };
            try (OutputStream output = destination.open(result)) {
                copyDirect(source, connection, input, output, progress, connectedAtPause);
            }
            return result;
        } finally {
            connection.disconnect();
        }
    }

    private void copyDirect(Source source, HttpURLConnection origin, InputStream first, OutputStream output,
                            Consumer<String> progress, long pauseVersion) throws IOException {
        long expected = origin.getContentLengthLong();
        String validator = origin.getHeaderField("ETag");
        if (validator == null || validator.startsWith("W/")) validator = origin.getHeaderField("Last-Modified");
        InputStream input = first;
        HttpURLConnection resumed = null;
        long written = 0;
        int lastPercent = -1;
        byte[] buffer = new byte[65_536];
        try {
            for (;;) {
                control.checkpoint();
                int received;
                try {
                    received = input.read(buffer);
                    if (received < 0 && expected > 0 && written != expected)
                        throw new IOException("Le fichier reçu est incomplet.");
                } catch (IOException readError) {
                    control.checkpoint();
                    long nextPause = control.pauses();
                    if (nextPause == pauseVersion || written == 0 || expected <= 0 || written >= expected
                            || validator == null) throw readError;
                    pauseVersion = nextPause;
                    input.close();
                    if (resumed != null) resumed.disconnect();
                    origin.disconnect();
                    resumed = connect(source, source.uri(), 0, written, validator);
                    String expectedRange = "bytes " + written + "-" + (expected - 1) + "/" + expected;
                    if (!expectedRange.equals(resumed.getHeaderField("Content-Range")))
                        throw new IOException("Le serveur ne permet pas de reprendre ce fichier.");
                    input = new BufferedInputStream(resumed.getInputStream());
                    continue;
                }
                if (received < 0) break;
                control.checkpoint();
                output.write(buffer, 0, received);
                written += received;
                if (expected > 0) {
                    int percent = (int) Math.min(100, 100.0 * written / expected);
                    if (percent != lastPercent) {
                        lastPercent = percent;
                        progress.accept("Réception · " + percent + " %");
                    }
                }
            }
            if (written == 0 || (expected > 0 && written != expected)) {
                throw new IOException("Le fichier reçu est incomplet.");
            }
        } finally {
            if (resumed != null) {
                try { if (input != first) input.close(); }
                finally { resumed.disconnect(); }
            }
        }
    }

    private Manifest readManifest(HttpURLConnection connection, InputStream input) throws IOException {
        byte[] bytes = readUpTo(input, 2_000_001);
        if (bytes.length > 2_000_000) throw new IOException("Liste HLS trop grande.");
        return decodeManifest(connection, bytes);
    }

    private Manifest decodeManifest(HttpURLConnection connection, byte[] bytes) throws IOException {
        String content = new String(bytes, StandardCharsets.UTF_8).replaceFirst("^\uFEFF", "");
        List<String> lines = java.util.Arrays.stream(content.split("\\r?\\n")).map(String::trim).filter(s -> !s.isEmpty()).collect(java.util.stream.Collectors.toList());
        if (lines.isEmpty() || !lines.get(0).equals("#EXTM3U")) {
            throw new IOException("Liste HLS non valide.");
        }
        return new Manifest(URI.create(connection.getURL().toString()), lines);
    }

    private Manifest fetchManifest(Source source, URI uri) throws IOException {
        HttpURLConnection connection = connect(source, uri);
        try (InputStream input = connection.getInputStream()) {
            return readManifest(connection, input);
        } finally {
            connection.disconnect();
        }
    }

    PlaylistInfo inspectPlaylist(Source source, long deadline) throws IOException {
        HttpURLConnection connection = connect(source, source.uri(), deadline);
        try (InputStream input = connection.getInputStream();
                var output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            while (output.size() < 256_000) {
                probeTimeout(deadline);
                int count = input.read(buffer);
                if (count < 0) {
                    Manifest manifest = decodeManifest(connection, output.toByteArray());
                    List<Variant> variants = variants(manifest);
                    boolean unsupported = hasExternalTracks(manifest.lines()) || (variants.isEmpty()
                        && (!manifest.lines().contains("#EXT-X-ENDLIST")
                            || manifest.lines().stream().anyMatch(MediaTransfer::unsupportedSegment)));
                    return new PlaylistInfo(variants, unsupported);
                }
                output.write(buffer, 0, count);
            }
            throw new IOException("Liste HLS trop grande pour vérifier la qualité.");
        } finally {
            connection.disconnect();
        }
    }

    private static boolean hasExternalTracks(List<String> lines) {
        return lines.stream().anyMatch(line -> line.startsWith("#EXT-X-MEDIA:")
            && line.contains("URI=")
            && (line.contains("TYPE=AUDIO") || line.contains("TYPE=SUBTITLES")));
    }

    private static boolean unsupportedSegment(String line) {
        return line.startsWith("#EXT-X-KEY:") && !line.matches("#EXT-X-KEY:METHOD=NONE(?:,.*)?")
            || line.startsWith("#EXT-X-MAP:") || line.startsWith("#EXT-X-BYTERANGE:");
    }

    private static List<Variant> variants(Manifest manifest) {
        List<Variant> variants = new ArrayList<>();
        List<String> lines = manifest.lines();
        for (int i = 0; i + 1 < lines.size(); i++) {
            String line = lines.get(i);
            if (line.startsWith("#EXT-X-STREAM-INF:") && !lines.get(i + 1).startsWith("#")) {
                var height = java.util.regex.Pattern.compile("RESOLUTION=\\d+x(\\d+)").matcher(line);
                var bandwidth = java.util.regex.Pattern.compile("[,:]BANDWIDTH=(\\d+)").matcher(line);
                variants.add(new Variant(manifest.uri().resolve(lines.get(i + 1)),
                    height.find() ? Integer.parseInt(height.group(1)) : 0,
                    bandwidth.find() ? Long.parseLong(bandwidth.group(1)) : 0));
            }
        }
        return variants;
    }

    private Result saveHls(Source source, Manifest manifest, Destination destination,
            Consumer<String> progress, int requestedHeight, File cacheDirectory) throws IOException {
        if (hasExternalTracks(manifest.lines())) {
            throw new IOException("Ce flux HLS sépare l’audio ou les sous-titres. Choisis un autre lecteur.");
        }
        List<Variant> variants = variants(manifest);
        String quality = "";
        if (!variants.isEmpty()) {
            Variant selected = variants.stream()
                .filter(variant -> https(variant.uri()))
                .filter(variant -> requestedHeight == 0 || variant.height() == requestedHeight)
                .max(Comparator.comparingInt(Variant::height).thenComparingLong(Variant::bandwidth))
                .orElseThrow(() -> new IOException(requestedHeight > 0
                    ? "La résolution " + requestedHeight + "p n’est plus disponible."
                    : "Aucune variante HTTPS disponible."));
            if (selected.height() > 0) quality = selected.height() + "p";
            manifest = fetchManifest(source, selected.uri());
            if (hasExternalTracks(manifest.lines())) {
                throw new IOException("Ce flux HLS sépare l’audio ou les sous-titres.");
            }
        } else if (requestedHeight > 0) {
            throw new IOException("La résolution sélectionnée ne peut plus être vérifiée.");
        }

        List<URI> segments = new ArrayList<>();
        for (String line : manifest.lines()) {
            if (unsupportedSegment(line)) {
                throw new IOException("Ce format HLS ne peut pas être enregistré.");
            }
            if (!line.startsWith("#")) segments.add(manifest.uri().resolve(line));
        }
        if (segments.isEmpty() || !manifest.lines().contains("#EXT-X-ENDLIST")) {
            throw new IOException("Ce flux est en direct ou ne fournit pas de segments.");
        }

        Result result = new Result("ts", "video/mp2t", quality);
        try (OutputStream output = destination.open(result)) {
            progress.accept("Segments 0 / " + segments.size());
            if (cacheDirectory != null && segments.size() > 1) {
                saveSegmentsInParallel(source, segments, output, progress, cacheDirectory);
            } else {
                for (int i = 0; i < segments.size(); i++) {
                    control.checkpoint();
                    downloadSegment(source, segments.get(i), output);
                    progress.accept("Segments " + (i + 1) + " / " + segments.size());
                }
            }
        }
        return result;
    }

    private void saveSegmentsInParallel(Source source, List<URI> segments, OutputStream output,
                                        Consumer<String> progress, File directory) throws IOException {
        var workers = Executors.newFixedThreadPool(PARALLEL_SEGMENTS);
        try {
            // Only the transfer thread can yield its job slot. Let in-flight segments finish before pausing.
            for (int start = 0; start < segments.size(); start += PARALLEL_SEGMENTS) {
                control.checkpoint();
                int end = Math.min(start + PARALLEL_SEGMENTS, segments.size());
                List<SegmentPart> parts = new ArrayList<>();
                List<Future<Void>> pending = new ArrayList<>();
                try {
                    for (int i = start; i < end; i++) {
                        SegmentPart part = new SegmentPart(File.createTempFile("clideo-segment-", ".ts", directory));
                        URI segment = segments.get(i);
                        parts.add(part);
                        pending.add(workers.submit(() -> {
                            try (OutputStream partOutput = part.open()) {
                                downloadSegment(source, segment, partOutput);
                            } finally {
                                part.finished();
                            }
                            return null;
                        }));
                    }
                    for (int i = 0; i < pending.size(); i++) {
                        awaitSegment(pending.get(i));
                        try (InputStream input = new FileInputStream(parts.get(i).file)) {
                            copySegment(input, output);
                        }
                        parts.get(i).discard();
                        progress.accept("Segments " + (start + i + 1) + " / " + segments.size());
                    }
                } finally {
                    for (Future<Void> future : pending) future.cancel(true);
                    for (SegmentPart part : parts) part.discard();
                }
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private static void awaitSegment(Future<Void> segment) throws IOException {
        try {
            segment.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Téléchargement annulé.", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException error) throw error;
            throw new IOException("Impossible de télécharger un segment.", e.getCause());
        }
    }

    private void downloadSegment(Source source, URI uri, OutputStream output) throws IOException {
        HttpURLConnection connection = openConnection(source, uri, 0, 0, null);
        try (InputStream input = new BufferedInputStream(connection.getInputStream())) {
            int sync = input.read();
            if (sync != 0x47) throw new IOException("Segment MPEG-TS non valide.");
            output.write(sync);
            long received = copySegment(input, output) + 1;
            long expected = connection.getContentLengthLong();
            if (expected > 0 && received != expected) {
                throw new IOException("Un segment est incomplet.");
            }
        } finally {
            connection.disconnect();
        }
    }

    private static final class SegmentPart {
        final File file;
        private boolean writing;
        private boolean discarded;

        SegmentPart(File file) {
            this.file = file;
        }

        synchronized OutputStream open() throws IOException {
            if (discarded) throw new IOException("Téléchargement annulé.");
            OutputStream output = new FileOutputStream(file);
            writing = true;
            return output;
        }

        synchronized void finished() {
            writing = false;
            if (discarded) file.delete();
        }

        synchronized void discard() {
            discarded = true;
            if (!writing) file.delete();
        }
    }
}
