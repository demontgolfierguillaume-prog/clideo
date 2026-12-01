package fr.video.mobile;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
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
import java.util.regex.Pattern;


final class MediaTransfer {
    private static final int PARALLEL_SEGMENTS = 5;
    private static final int MAX_MP4_METADATA_BYTES = 2 * 1024 * 1024;
    private static final Pattern BYTE_RANGE = Pattern.compile("([0-9]+)(?:@([0-9]+))?");
    private static final Pattern MAP_ATTRIBUTES = Pattern.compile("(?:^|,)([A-Z-]+)=\"([^\"]*)\"");
    record Source(URI uri, String referrer, String userAgent, String kind) {}
    record Manifest(URI uri, List<String> lines) {}
    record Variant(URI uri, int height, long bandwidth, String audioGroup) {}
    record PlaylistInfo(List<Variant> variants, boolean unsupported) {}
    record Result(String extension, String mime, String quality) {}
    record ByteRange(long start, long end) {
        long length() { return end - start + 1; }
    }
    record Part(URI uri, ByteRange range) {}
    record SegmentPlan(Part initialization, List<Part> segments) {}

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
        if (type.startsWith("application/dash+xml")) return "mpd";
        if (type.startsWith("video/mp4")) return "mp4";
        if (type.startsWith("video/webm")) return "webm";
        if (type.startsWith("text/vtt")) return "vtt";
        if (type.startsWith("application/x-subrip")) return "srt";
        URI uri;
        try {
            uri = URI.create(address);
        } catch (IllegalArgumentException e) {
            return "";
        }
        String path = uri.getPath();
        if (path == null) return "";
        path = path.toLowerCase(Locale.ROOT);
        for (String extension : java.util.Arrays.asList("mp4", "webm", "m3u8", "mpd", "vtt", "srt")) {
            if (path.endsWith("." + extension)) return extension;
        }
        String query = uri.getRawQuery();
        if (query != null && query.length() <= 8192) {
            for (String field : query.split("&")) {
                String[] pair = field.split("=", 2);
                if (pair.length != 2 || !pair[0].matches("(?i)format|type|mime|mimeType|content-type")) continue;
                try {
                    String value = URLDecoder.decode(pair[1], "UTF-8").toLowerCase(Locale.ROOT);
                    switch (value) {
                        case "m3u8", "hls", "application/vnd.apple.mpegurl", "application/x-mpegurl":
                            return "m3u8";
                        case "mp4", "video/mp4":
                            return "mp4";
                        case "webm", "video/webm":
                            return "webm";
                        case "mpd", "dash", "application/dash+xml":
                            return "mpd";
                        default:
                            break;
                    }
                } catch (java.io.UnsupportedEncodingException | IllegalArgumentException ignored) {
                    // An invalid optional hint does not establish the response type.
                }
            }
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
        return openConnection(source, uri, deadline, offset, validator, null);
    }

    private HttpURLConnection openConnection(Source source, URI uri, long deadline,
                                             long offset, String validator, ByteRange range) throws IOException {
        for (int redirects = 0; redirects < 8; redirects++) {
            control.checkCancelled();
            if (!https(uri)) throw new IOException("Adresse HTTPS non valide.");
            HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(deadline == 0 ? 20_000 : probeTimeout(deadline));
            connection.setReadTimeout(deadline == 0 ? 30_000 : probeTimeout(deadline));
            connection.setRequestProperty("User-Agent", source.userAgent());
            if (deadline == 0) connection.setRequestProperty("Accept-Encoding", "identity");
            if (range != null) {
                connection.setRequestProperty("Range", "bytes=" + range.start() + "-" + range.end());
            } else if (offset > 0) {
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
                if (status == (offset > 0 || range != null ? 206 : 200)) {
                    if (range != null && !validRange(connection.getHeaderField("Content-Range"), range)) {
                        throw new IOException("Le serveur n’a pas renvoyé la plage demandée.");
                    }
                    return connection;
                }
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

    static boolean validRange(String header, ByteRange range) {
        if (header == null) return false;
        var parsed = Pattern.compile("bytes ([0-9]+)-([0-9]+)/(\\*|[0-9]+)").matcher(header);
        if (!parsed.matches()) return false;
        try {
            return Long.parseLong(parsed.group(1)) == range.start()
                && Long.parseLong(parsed.group(2)) == range.end()
                && ("*".equals(parsed.group(3)) || Long.parseLong(parsed.group(3)) > range.end());
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    Result save(Source source, Destination destination, Consumer<String> progress) throws IOException {
        return save(source, destination, progress, 0, null);
    }

    void saveCompleteTrack(Source source, OutputStream output, Consumer<String> progress,
                           long declaredLength, boolean webm) throws IOException {
        long connectedAtPause = control.pauses();
        HttpURLConnection connection = connect(source, source.uri());
        try (var input = new BufferedInputStream(connection.getInputStream())) {
            long expected = connection.getContentLengthLong();
            if (connection.getHeaderField("Content-Range") != null || expected <= 0 && declaredLength <= 0
                    || expected > 0 && declaredLength > 0 && expected != declaredLength) {
                throw new IOException("Le lecteur ne fournit pas la piste complète.");
            }
            input.mark(8);
            byte[] magic = readUpTo(input, 8);
            input.reset();
            boolean valid = webm ? magic.length >= 4 && magic[0] == 0x1a && magic[1] == 0x45
                    && magic[2] == (byte) 0xdf && magic[3] == (byte) 0xa3
                : magic.length == 8 && magic[4] == 'f' && magic[5] == 't'
                    && magic[6] == 'y' && magic[7] == 'p';
            if (!valid) throw new IOException("La piste reçue n’est pas une vidéo ou un audio pris en charge.");
            copyDirect(source, connection, input, output, progress, connectedAtPause);
        } finally {
            connection.disconnect();
        }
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
            if (format.isEmpty() && magic.length >= 4) {
                if (magic.length == 8 && magic[4] == 'f' && magic[5] == 't'
                        && magic[6] == 'y' && magic[7] == 'p') format = "mp4";
                else if (magic[0] == 0x1a && magic[1] == 0x45
                        && magic[2] == (byte) 0xdf && magic[3] == (byte) 0xa3) format = "webm";
            }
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
            if (("mp4".equals(format) && !(magic.length == 8 && magic[4] == 'f' && magic[5] == 't'
                    && magic[6] == 'y' && magic[7] == 'p'))
                || ("webm".equals(format) && !(magic.length >= 4 && magic[0] == 0x1a && magic[1] == 0x45
                    && magic[2] == (byte) 0xdf && magic[3] == (byte) 0xa3))) {
                throw new IOException("Le serveur a renvoyé un fragment ou un fichier non reconnu.");
            }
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
                    boolean unsupported = hasExternalVideo(manifest.lines()) || hasSessionKey(manifest.lines());
                    if (!unsupported && variants.isEmpty()) {
                        try { planSegments(manifest); }
                        catch (IOException | IllegalArgumentException e) { unsupported = true; }
                    }
                    return new PlaylistInfo(variants, unsupported);
                }
                output.write(buffer, 0, count);
            }
            throw new IOException("Liste HLS trop grande pour vérifier la qualité.");
        } finally {
            connection.disconnect();
        }
    }

    private static boolean hasExternalVideo(List<String> lines) {
        return lines.stream().anyMatch(line -> line.startsWith("#EXT-X-MEDIA:")
            && line.contains("URI=") && line.contains("TYPE=VIDEO"));
    }

    private static boolean hasSessionKey(List<String> lines) {
        return lines.stream().anyMatch(line -> line.startsWith("#EXT-X-SESSION-KEY:"));
    }

    static SegmentPlan planSegments(Manifest manifest) throws IOException {
        List<Part> segments = new ArrayList<>();
        Part initialization = null;
        String pendingRange = null;
        boolean discontinuous = false;
        for (String line : manifest.lines()) {
            if (line.startsWith("#EXT-X-KEY:") && !line.equals("#EXT-X-KEY:METHOD=NONE")) {
                throw new IOException("Ce flux HLS est chiffré.");
            }
            if (line.startsWith("#EXT-X-BYTERANGE:")) {
                if (pendingRange != null) throw new IOException("Deux plages pour le même segment HLS.");
                pendingRange = line.substring("#EXT-X-BYTERANGE:".length());
            }
            if (line.equals("#EXT-X-GAP") || line.equals("#EXT-X-I-FRAMES-ONLY")) {
                throw new IOException("La liste HLS ne contient pas une vidéo continue.");
            }
            if (line.equals("#EXT-X-DISCONTINUITY")) discontinuous = true;
            if (line.startsWith("#EXT-X-MAP:")) {
                if (initialization != null || !segments.isEmpty()) {
                    throw new IOException("Ce flux MP4 fragmenté utilise une initialisation non prise en charge.");
                }
                String address = null;
                String mapRange = null;
                var attributes = MAP_ATTRIBUTES.matcher(line.substring("#EXT-X-MAP:".length()));
                while (attributes.find()) {
                    if ("URI".equals(attributes.group(1))) address = attributes.group(2);
                    if ("BYTERANGE".equals(attributes.group(1))) mapRange = attributes.group(2);
                }
                if (address == null || address.isEmpty()) throw new IOException("Initialisation MP4 sans adresse.");
                URI uri = manifest.uri().resolve(address);
                if (!https(uri)) throw new IOException("Initialisation MP4 sans adresse HTTPS valide.");
                initialization = new Part(uri, mapRange == null ? null : byteRange(mapRange, uri, null));
            } else if (!line.startsWith("#")) {
                URI segment = manifest.uri().resolve(line);
                if (!https(segment)) throw new IOException("Segment HLS sans adresse HTTPS valide.");
                Part previous = segments.isEmpty() ? null : segments.get(segments.size() - 1);
                segments.add(new Part(segment, pendingRange == null ? null : byteRange(pendingRange, segment, previous)));
                pendingRange = null;
            }
        }
        if (segments.isEmpty() || pendingRange != null
                || !manifest.lines().contains("#EXT-X-ENDLIST")) {
            throw new IOException("Ce flux est en direct ou ne fournit pas de segments.");
        }
        if (initialization != null && discontinuous) {
            throw new IOException("Ce flux MP4 fragmenté comporte une rupture dans la vidéo.");
        }
        return new SegmentPlan(initialization, segments);
    }

    private static ByteRange byteRange(String text, URI uri, Part previous) throws IOException {
        var range = BYTE_RANGE.matcher(text);
        if (!range.matches()) throw new IOException("Plage HLS mal formée.");
        try {
            long length = Long.parseLong(range.group(1));
            if (length <= 0) throw new IOException("Plage HLS vide.");
            long start;
            if (range.group(2) != null) {
                start = Long.parseLong(range.group(2));
            } else {
                if (previous == null || previous.range() == null || !uri.equals(previous.uri())) {
                    throw new IOException("Début de la plage HLS inconnu.");
                }
                start = Math.addExact(previous.range().end(), 1);
            }
            return new ByteRange(start, Math.addExact(start, length - 1));
        } catch (ArithmeticException | NumberFormatException invalid) {
            throw new IOException("Plage HLS invalide.", invalid);
        }
    }

    private static String hlsAttribute(String attributes, String name) {
        var matcher = Pattern.compile("(?:^|,)([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]*))").matcher(attributes);
        while (matcher.find()) {
            if (name.equals(matcher.group(1))) return matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
        }
        return "";
    }

    static URI audioFor(Manifest manifest, String group) throws IOException {
        if (group.isEmpty()) return null;
        URI selected = null;
        int priority = -1;
        for (String line : manifest.lines()) {
            if (!line.startsWith("#EXT-X-MEDIA:")) continue;
            String attrs = line.substring("#EXT-X-MEDIA:".length());
            if (!"AUDIO".equals(hlsAttribute(attrs, "TYPE"))
                || !group.equals(hlsAttribute(attrs, "GROUP-ID"))) continue;
            String address = hlsAttribute(attrs, "URI");
            URI candidate = address.isEmpty() ? null : manifest.uri().resolve(address);
            if (candidate != null && !https(candidate)) continue;
            int current = "YES".equals(hlsAttribute(attrs, "DEFAULT")) ? 2
                : "YES".equals(hlsAttribute(attrs, "AUTOSELECT")) ? 1 : 0;
            if (current > priority) {
                selected = candidate;
                priority = current;
            }
        }
        if (priority < 0) throw new IOException("Aucune piste audio HLS disponible.");
        return selected;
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
                    bandwidth.find() ? Long.parseLong(bandwidth.group(1)) : 0,
                    hlsAttribute(line.substring("#EXT-X-STREAM-INF:".length()), "AUDIO")));
            }
        }
        return variants;
    }

    private Result saveHls(Source source, Manifest manifest, Destination destination,
            Consumer<String> progress, int requestedHeight, File cacheDirectory) throws IOException {
        if (hasSessionKey(manifest.lines())) throw new IOException("Ce flux HLS est chiffré.");
        if (hasExternalVideo(manifest.lines())) {
            throw new IOException("Les variantes vidéo externes de cette liste HLS ne sont pas prises en charge.");
        }
        List<Variant> variants = variants(manifest);
        String quality = "";
        URI audio = null;
        if (!variants.isEmpty()) {
            Variant selected = variants.stream()
                .filter(variant -> https(variant.uri()))
                .filter(variant -> requestedHeight == 0 || variant.height() == requestedHeight)
                .max(Comparator.comparingInt(Variant::height).thenComparingLong(Variant::bandwidth))
                .orElseThrow(() -> new IOException(requestedHeight > 0
                    ? "La résolution " + requestedHeight + "p n’est plus disponible."
                    : "Aucune variante HTTPS disponible."));
            if (selected.height() > 0) quality = selected.height() + "p";
            audio = audioFor(manifest, selected.audioGroup());
            manifest = fetchManifest(source, selected.uri());
            if (hasSessionKey(manifest.lines())) throw new IOException("Ce flux HLS est chiffré.");
        } else if (requestedHeight > 0) {
            throw new IOException("La résolution sélectionnée ne peut plus être vérifiée.");
        }

        SegmentPlan plan = planSegments(manifest);
        boolean fragmentedMp4 = plan.initialization() != null;
        Result result = fragmentedMp4 ? new Result("mp4", "video/mp4", quality)
            : new Result("ts", "video/mp2t", quality);
        if (audio != null) {
            Manifest audioManifest = fetchManifest(source, audio);
            if (hasSessionKey(audioManifest.lines())) throw new IOException("La piste audio HLS est chiffrée.");
            SegmentPlan audioPlan = planSegments(audioManifest);
            if (!fragmentedMp4 || audioPlan.initialization() == null || cacheDirectory == null) {
                throw new IOException("Les pistes HLS séparées doivent être en MP4 fragmenté.");
            }
            saveSeparateTracks(source, plan, audioPlan, destination, result, progress, cacheDirectory);
            return result;
        }
        try (OutputStream output = destination.open(result)) {
            writePlan(source, plan, output, progress, cacheDirectory);
        }
        return result;
    }

    private void saveSeparateTracks(Source source, SegmentPlan video, SegmentPlan audio,
                                    Destination destination, Result result, Consumer<String> progress,
                                    File directory) throws IOException {
        List<File> files = new ArrayList<>();
        try {
            for (String prefix : new String[] { "video-", "audio-", "muxed-" }) {
                files.add(File.createTempFile(prefix, ".mp4", directory));
            }
            try (var output = new FileOutputStream(files.get(0))) {
                writePlan(source, video, output, state -> progress.accept("Vidéo · " + state), directory);
            }
            try (var output = new FileOutputStream(files.get(1))) {
                writePlan(source, audio, output, state -> progress.accept("Audio · " + state), directory);
            }
            progress.accept("Assemblage du MP4…");
            try (var descriptor = android.os.ParcelFileDescriptor.open(files.get(2),
                    android.os.ParcelFileDescriptor.MODE_READ_WRITE)) {
                Mp4TrackJoiner.join(files.get(0), files.get(1), descriptor.getFileDescriptor(), control);
            }
            try (var input = new FileInputStream(files.get(2)); var output = destination.open(result)) {
                copySegment(input, output);
            }
        } finally {
            for (File file : files) file.delete();
        }
    }

    private void writePlan(Source source, SegmentPlan plan, OutputStream output, Consumer<String> progress,
                           File cacheDirectory) throws IOException {
        boolean fragmented = plan.initialization() != null;
        if (fragmented) {
            control.checkpoint();
            downloadPart(source, plan.initialization(), output, PartKind.MP4_INIT);
        }
        List<Part> segments = plan.segments();
        PartKind kind = fragmented ? PartKind.MP4_FRAGMENT : PartKind.MPEG_TS;
        progress.accept("Segments 0 / " + segments.size());
        if (cacheDirectory != null && segments.size() > 1) {
            saveSegmentsInParallel(source, segments, output, progress, cacheDirectory, kind);
            return;
        }
        for (int i = 0; i < segments.size(); i++) {
            control.checkpoint();
            downloadPart(source, segments.get(i), output, kind);
            progress.accept("Segments " + (i + 1) + " / " + segments.size());
        }
    }

    private void saveSegmentsInParallel(Source source, List<Part> segments, OutputStream output,
                                        Consumer<String> progress, File directory, PartKind partKind) throws IOException {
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
                        SegmentPart part = new SegmentPart(File.createTempFile("clideo-segment-", ".part", directory));
                        Part segment = segments.get(i);
                        parts.add(part);
                        pending.add(workers.submit(() -> {
                            try (OutputStream partOutput = part.open()) {
                                downloadPart(source, segment, partOutput, partKind);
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

    private enum PartKind { MPEG_TS, MP4_INIT, MP4_FRAGMENT }

    private void downloadPart(Source source, Part part, OutputStream output, PartKind kind) throws IOException {
        HttpURLConnection connection = openConnection(source, part.uri(), 0, 0, null, part.range());
        try (InputStream input = new BufferedInputStream(connection.getInputStream())) {
            long received;
            if (kind == PartKind.MPEG_TS) {
                int sync = input.read();
                if (sync != 0x47) throw new IOException("Segment MPEG-TS non valide.");
                output.write(sync);
                received = copySegment(input, output) + 1;
            } else {
                received = copyMp4Part(new DataInputStream(input), output, kind);
            }
            long expected = part.range() == null ? connection.getContentLengthLong() : part.range().length();
            if (expected > 0 && received != expected) {
                throw new IOException("Un segment est incomplet.");
            }
        } finally {
            connection.disconnect();
        }
    }

    private long copyMp4Part(DataInputStream input, OutputStream output, PartKind kind) throws IOException {
        boolean initialization = kind == PartKind.MP4_INIT;
        boolean fileType = false;
        boolean metadata = false;
        boolean fragmentNeedsData = false;
        long count = 0;
        byte[] header = new byte[16];
        byte[] buffer = new byte[65_536];

        for (int first; (first = input.read()) >= 0;) {
            control.checkCancelled();
            header[0] = (byte) first;
            input.readFully(header, 1, 7);
            ByteBuffer boxHeader = ByteBuffer.wrap(header);
            long size = Integer.toUnsignedLong(boxHeader.getInt());
            String type = boxType(boxHeader.getInt());
            int headerSize = 8;
            if (size == 1) {
                input.readFully(header, 8, 8);
                size = boxHeader.getLong();
                headerSize = 16;
            }
            // A box that extends to EOF would swallow every fragment appended after it.
            if (size < headerSize) throw invalidMp4Part();
            long payload = size - headerSize;
            checkClearMp4Box(type);
            switch (type) {
                case "ftyp" -> {
                    if (!initialization || fileType || metadata || payload < 8) throw invalidMp4Part();
                    fileType = true;
                }
                case "moov" -> {
                    if (!initialization || !fileType || metadata) throw invalidMp4Part();
                    metadata = true;
                }
                case "moof" -> {
                    if (initialization || fragmentNeedsData) throw invalidMp4Part();
                    metadata = true;
                    fragmentNeedsData = true;
                }
                case "mdat" -> {
                    if (initialization || !metadata || payload == 0) throw invalidMp4Part();
                    fragmentNeedsData = false;
                }
                case "mfra", "mfro" -> throw invalidMp4Part();
                default -> { }
            }
            output.write(header, 0, headerSize);
            if (type.equals("moov") || type.equals("moof")) {
                if (payload < 8 || payload > MAX_MP4_METADATA_BYTES) throw invalidMp4Part();
                byte[] boxes = new byte[(int) payload];
                input.readFully(boxes);
                inspectMp4Boxes(ByteBuffer.wrap(boxes), false, 0);
                control.checkCancelled();
                output.write(boxes);
            } else {
                copyBoxPayload(input, output, buffer, payload);
            }
            count += size;
        }
        if (!metadata || fragmentNeedsData) throw invalidMp4Part();
        return count;
    }

    private void copyBoxPayload(DataInputStream input, OutputStream output, byte[] buffer, long remaining)
            throws IOException {
        while (remaining > 0) {
            control.checkCancelled();
            int count = (int) Math.min(remaining, buffer.length);
            input.readFully(buffer, 0, count);
            control.checkCancelled();
            output.write(buffer, 0, count);
            remaining -= count;
        }
    }

    private static void inspectMp4Boxes(ByteBuffer data, boolean sampleEntries, int depth) throws IOException {
        if (depth > 10) throw invalidMp4Part();
        long samples = -1;
        if (sampleEntries) {
            if (data.remaining() < 8) throw invalidMp4Part();
            data.getInt(); // FullBox version and flags.
            samples = Integer.toUnsignedLong(data.getInt());
        }
        int entries = 0;
        while (data.hasRemaining()) {
            int start = data.position();
            if (data.remaining() < 8) throw invalidMp4Part();
            long size = Integer.toUnsignedLong(data.getInt());
            String type = boxType(data.getInt());
            if (size == 1) {
                if (data.remaining() < 8) throw invalidMp4Part();
                size = data.getLong();
            }
            if (size < data.position() - start || size > data.limit() - start) throw invalidMp4Part();
            int end = start + (int) size;
            checkClearMp4Box(type);
            ByteBuffer body = data.slice();
            body.limit(end - data.position());
            if (sampleEntries) {
                if (type.startsWith("enc") || type.equals("drms") || type.equals("drmi")) {
                    throw new IOException("Ce flux MP4 est chiffré ou protégé.");
                }
                entries++;
            } else {
                switch (type) {
                    case "trak", "mdia", "minf", "stbl", "traf" -> inspectMp4Boxes(body, false, depth + 1);
                    case "stsd" -> inspectMp4Boxes(body, true, depth + 1);
                    case "tfhd" -> {
                        // A fragment with an absolute base offset is invalid after concatenation.
                        if (body.remaining() < 8 || (body.getInt() & 1) != 0) throw invalidMp4Part();
                    }
                    default -> { }
                }
            }
            data.position(end);
        }
        if (sampleEntries && samples != entries) throw invalidMp4Part();
    }

    private static void checkClearMp4Box(String type) throws IOException {
        if (type.equals("pssh") || type.equals("senc") || type.equals("tenc") || type.equals("sinf")
                || type.equals("uuid")) {
            throw new IOException("Ce flux MP4 contient des données de protection non prises en charge.");
        }
    }

    private static String boxType(int type) {
        return new String(new char[]{(char) (type >>> 24), (char) ((type >>> 16) & 255),
            (char) ((type >>> 8) & 255), (char) (type & 255)});
    }

    private static IOException invalidMp4Part() {
        return new IOException("Segment MP4 fragmenté non valide ou non pris en charge.");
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
