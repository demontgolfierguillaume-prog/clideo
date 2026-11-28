package fr.video.mobile;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Function;

final class MediaTransfer {
    record Source(URI uri, String referrer, String userAgent, String kind) {}
    record Manifest(URI uri, List<String> lines) {}
    record Variant(URI uri, int height, long bandwidth) {}
    record Result(String extension, String mime, String quality) {}

    interface Destination {
        OutputStream open(Result result) throws IOException;
    }

    private final Function<URI, String> cookies;

    MediaTransfer(Function<URI, String> cookies) {
        this.cookies = cookies;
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

    private static long copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[65_536];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Téléchargement annulé.");
            output.write(buffer, 0, count);
            total += count;
        }
        return total;
    }

    private HttpURLConnection connect(Source source, URI uri) throws IOException {
        for (int redirects = 0; redirects < 8; redirects++) {
            if (!https(uri)) throw new IOException("Adresse HTTPS non valide.");
            HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(20_000);
            connection.setReadTimeout(30_000);
            connection.setRequestProperty("User-Agent", source.userAgent());
            if (!source.referrer().isEmpty()) {
                connection.setRequestProperty("Referer", source.referrer());
            }
            String cookie = cookies.apply(uri);
            if (cookie != null && !cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
            try {
                int status = connection.getResponseCode();
                if (status == 200) return connection;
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
        HttpURLConnection connection = connect(source, source.uri());
        try (var input = new BufferedInputStream(connection.getInputStream())) {
            String contentType = connection.getContentType();
            String format = kind(connection.getURL().toString(), contentType);
            input.mark(16);
            byte[] magic = readUpTo(input, 8);
            input.reset();
            if (new String(magic, StandardCharsets.US_ASCII).startsWith("#EXTM3U")
                    || format.equals("m3u8") || source.kind().equals("m3u8")) {
                return saveHls(source, readManifest(connection, input), destination, progress);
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
                long written = copy(input, output);
                long expected = connection.getContentLengthLong();
                if (written == 0 || (expected > 0 && written != expected)) {
                    throw new IOException("Le fichier reçu est incomplet.");
                }
            }
            return result;
        } finally {
            connection.disconnect();
        }
    }

    private Manifest readManifest(HttpURLConnection connection, InputStream input) throws IOException {
        byte[] bytes = readUpTo(input, 2_000_001);
        if (bytes.length > 2_000_000) throw new IOException("Liste HLS trop grande.");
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

    private Result saveHls(Source source, Manifest manifest, Destination destination,
            Consumer<String> progress) throws IOException {
        List<Variant> variants = new ArrayList<>();
        List<String> lines = manifest.lines();
        boolean externalTracks = lines.stream().anyMatch(line -> line.startsWith("#EXT-X-MEDIA:")
            && line.contains("URI=")
            && (line.contains("TYPE=AUDIO") || line.contains("TYPE=SUBTITLES")));
        if (externalTracks) {
            throw new IOException("Ce flux HLS sépare l’audio ou les sous-titres. Choisis un autre lecteur.");
        }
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
        String quality = "";
        if (!variants.isEmpty()) {
            Variant best = variants.stream().max(Comparator.comparingInt(Variant::height)
                .thenComparingLong(Variant::bandwidth)).orElseThrow(IllegalStateException::new);
            if (best.height() > 0) quality = best.height() + "p";
            manifest = fetchManifest(source, best.uri());
        }

        List<URI> segments = new ArrayList<>();
        for (String line : manifest.lines()) {
            if (line.startsWith("#EXT-X-KEY:") && !line.matches("#EXT-X-KEY:METHOD=NONE(?:,.*)?")
                    || line.startsWith("#EXT-X-MAP:") || line.startsWith("#EXT-X-BYTERANGE:")) {
                throw new IOException("Ce format HLS ne peut pas être enregistré.");
            }
            if (!line.startsWith("#")) segments.add(manifest.uri().resolve(line));
        }
        if (segments.isEmpty() || !manifest.lines().contains("#EXT-X-ENDLIST")) {
            throw new IOException("Ce flux est en direct ou ne fournit pas de segments.");
        }

        Result result = new Result("ts", "video/mp2t", quality);
        try (OutputStream output = destination.open(result)) {
            for (int i = 0; i < segments.size(); i++) {
                progress.accept("Segments " + (i + 1) + " / " + segments.size());
                HttpURLConnection connection = connect(source, segments.get(i));
                try (InputStream input = new BufferedInputStream(connection.getInputStream())) {
                    int sync = input.read();
                    if (sync != 0x47) throw new IOException("Segment MPEG-TS non valide.");
                    output.write(sync);
                    long received = copy(input, output) + 1;
                    long expected = connection.getContentLengthLong();
                    if (expected > 0 && received != expected) {
                        throw new IOException("Un segment est incomplet.");
                    }
                } finally {
                    connection.disconnect();
                }
            }
        }
        return result;
    }
}
