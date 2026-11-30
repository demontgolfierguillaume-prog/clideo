package fr.video.mobile;

import android.os.SystemClock;
import android.text.Html;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class PlayerMedia {
    private static final int MAX_HTML_BYTES = 768 * 1024;
    private static final int MAX_SOURCES = 12;
    private static final Pattern HTML_MEDIA =
        Pattern.compile("<(video|source|track)(?=[\\s/>])([^>]{0,4096})>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTML_ATTRIBUTE = Pattern.compile(
        "([\\w:-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>]+))");
    private static final Pattern SCRIPT_MEDIA = Pattern.compile(
        "(?<![\\w$-])(sources|tracks)\\s*[\"']?\\s*[:=]\\s*\\[([^\\]]{1,16384})\\]",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern SCRIPT_OBJECT = Pattern.compile("\\{([^{}]{1,4096})\\}");
    private static final Pattern SCRIPT_PROPERTY = Pattern.compile(
        "(?:^|,)\\s*[\"']?([a-z_$][\\w$]*)[\"']?\\s*:\\s*([\"'])", Pattern.CASE_INSENSITIVE);

    private record Literal(String value, int end) {}

    private PlayerMedia() {}

    static List<MediaTransfer.Source> discover(String playerUrl, String pageUrl, String userAgent,
                                               Function<URI, String> cookies) {
        Map<URI, MediaTransfer.Source> found = new LinkedHashMap<>();
        try {
            URI page = URI.create(pageUrl);
            URI embed = URI.create(playerUrl);
            long deadline = SystemClock.elapsedRealtime() + 8_000;
            for (int redirects = 0; redirects < 4 && MediaTransfer.https(embed); redirects++) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0 || Thread.currentThread().isInterrupted()) break;
                int timeout = (int) Math.min(3_000, remaining);
                HttpURLConnection connection = (HttpURLConnection) embed.toURL().openConnection();
                try {
                    connection.setInstanceFollowRedirects(false);
                    connection.setConnectTimeout(timeout);
                    connection.setReadTimeout(timeout);
                    connection.setRequestProperty("Accept",
                        "text/html,application/xhtml+xml,video/*,application/vnd.apple.mpegurl");
                    connection.setRequestProperty("User-Agent", userAgent);
                    if (MediaTransfer.https(page)) connection.setRequestProperty("Referer", referrer(page, embed));
                    String cookie = cookies.apply(embed);
                    if (cookie != null && !cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
                    int status = connection.getResponseCode();
                    if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                        String location = connection.getHeaderField("Location");
                        if (location == null) break;
                        embed = embed.resolve(location);
                        continue;
                    }
                    String type = connection.getContentType();
                    if (status != 200 || type == null) break;
                    type = type.toLowerCase(Locale.ROOT);
                    if (!type.startsWith("text/html") && !type.startsWith("application/xhtml+xml")) {
                        String kind = kindFromMime(embed, type, false);
                        if (kind != null) {
                            String from = MediaTransfer.https(page) ? referrer(page, embed) : "";
                            found.putIfAbsent(embed, new MediaTransfer.Source(embed, from, userAgent, kind));
                        }
                        break;
                    }
                    try (InputStream input = connection.getInputStream()) {
                        collect(read(input, deadline), embed, userAgent, found);
                    }
                    break;
                } finally {
                    connection.disconnect();
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // A player can expose its streams only on playback.
        }
        return new ArrayList<>(found.values());
    }

    private static String read(InputStream input, long deadline) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (output.size() < MAX_HTML_BYTES && SystemClock.elapsedRealtime() < deadline) {
            if (Thread.currentThread().isInterrupted()) break;
            int count = input.read(buffer, 0, Math.min(buffer.length, MAX_HTML_BYTES - output.size()));
            if (count < 0) break;
            output.write(buffer, 0, count);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String referrer(URI page, URI embed) {
        return page.getRawAuthority().equalsIgnoreCase(embed.getRawAuthority())
            ? page.toString().split("#", 2)[0] : "https://" + page.getRawAuthority() + "/";
    }

    private static void collect(String html, URI embed, String userAgent,
                               Map<URI, MediaTransfer.Source> found) {
        Matcher tags = HTML_MEDIA.matcher(html);
        while (found.size() < MAX_SOURCES && tags.find()) {
            Matcher attributes = HTML_ATTRIBUTE.matcher(tags.group(2));
            String address = "";
            String type = "";
            while (attributes.find()) {
                switch (attributes.group(1).toLowerCase(Locale.ROOT)) {
                    case "src" -> address = attributeValue(attributes);
                    case "type" -> type = attributeValue(attributes);
                    default -> { }
                }
            }
            add(address, type, embed, userAgent, "track".equalsIgnoreCase(tags.group(1)), found);
        }

        Matcher options = SCRIPT_MEDIA.matcher(html);
        while (found.size() < MAX_SOURCES && options.find()) {
            String array = options.group(2);
            boolean subtitles = "tracks".equalsIgnoreCase(options.group(1));
            Matcher objects = SCRIPT_OBJECT.matcher(array);
            boolean hasObject = false;
            while (found.size() < MAX_SOURCES && objects.find()) {
                hasObject = true;
                String body = objects.group(1);
                Matcher properties = SCRIPT_PROPERTY.matcher(body);
                String address = "";
                String type = "";
                int position = 0;
                while (properties.find(position)) {
                    String key = properties.group(1).toLowerCase(Locale.ROOT);
                    Literal literal = readLiteral(body, properties.end() - 1);
                    if (literal == null) break;
                    if (key.equals("type")) type = literal.value();
                    if (key.equals("file") || key.equals("src")) address = literal.value();
                    position = literal.end();
                }
                add(address, type, embed, userAgent, subtitles, found);
            }
            if (!hasObject) collectStringEntries(array, embed, userAgent, subtitles, found);
        }
    }

    private static String attributeValue(Matcher attribute) {
        for (int group = 2; group <= 4; group++) {
            String value = attribute.group(group);
            if (value != null) return Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString();
        }
        return "";
    }

    private static int skipWhitespace(String text, int position) {
        while (position < text.length() && Character.isWhitespace(text.charAt(position))) position++;
        return position;
    }

    private static Literal readLiteral(String text, int start) {
        char quote = text.charAt(start);
        if (quote != '\'' && quote != '"') return null;
        for (int position = start + 1; position < text.length(); position++) {
            char current = text.charAt(position);
            if (current == '\\') position++;
            else if (current == quote) {
                String value = decodeScriptString(text.substring(start + 1, position));
                return new Literal(value, position + 1);
            }
        }
        return null;
    }

    private static void collectStringEntries(String array, URI embed, String userAgent, boolean subtitles,
                                             Map<URI, MediaTransfer.Source> found) {
        List<String> parsed = new ArrayList<>();
        int position = skipWhitespace(array, 0);
        while (position < array.length()) {
            if (parsed.size() == MAX_SOURCES) return;
            Literal literal = readLiteral(array, position);
            if (literal == null) return;
            parsed.add(literal.value());
            position = skipWhitespace(array, literal.end());
            if (position == array.length()) break;
            if (array.charAt(position) != ',') return;
            position = skipWhitespace(array, position + 1);
        }
        for (String value : parsed) {
            if (found.size() == MAX_SOURCES) break;
            add(value, "", embed, userAgent, subtitles, found);
        }
    }

    private static String normalizedMime(String type) {
        String format = type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return switch (format) {
            case "hls", "m3u8" -> "application/vnd.apple.mpegurl";
            case "mp4" -> "video/mp4";
            case "webm" -> "video/webm";
            case "vtt", "webvtt" -> "text/vtt";
            case "srt", "application/x-subrip", "application/srt", "text/srt" -> "text/srt";
            default -> format;
        };
    }

    private static String kindFromMime(URI uri, String type, boolean subtitles) {
        String mime = normalizedMime(type);
        if (mime.startsWith("audio/") || mime.startsWith("image/")
                || mime.equals("text/html") || mime.equals("application/dash+xml")) return null;
        String kind = "text/srt".equals(mime) ? "srt" : MediaTransfer.kind(uri.toString(), mime);
        if (subtitles) return "srt".equals(kind) || "vtt".equals(kind) ? kind : null;
        return "m3u8".equals(kind) || "mp4".equals(kind) || "webm".equals(kind) ? kind : null;
    }

    private static void add(String address, String type, URI embed, String userAgent, boolean subtitles,
                            Map<URI, MediaTransfer.Source> found) {
        try {
            address = address.trim();
            if (address.isEmpty() || address.startsWith("#") || address.length() > 4096) return;
            URI uri = embed.resolve(address);
            if (!MediaTransfer.https(uri)) return;
            String kind = kindFromMime(uri, type, subtitles);
            if (kind == null) return;
            found.putIfAbsent(uri, new MediaTransfer.Source(uri, embed.toString().split("#", 2)[0],
                userAgent, kind));
        } catch (IllegalArgumentException ignored) {
            // Ignore malformed media references.
        }
    }

    private static String decodeScriptString(String value) {
        StringBuilder decoded = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character != '\\' || i + 1 == value.length()) {
                decoded.append(character);
                continue;
            }
            char escape = value.charAt(++i);
            if (escape == '/' || escape == '\\' || escape == '"' || escape == '\'') {
                decoded.append(escape);
            } else if (escape == 'u' || escape == 'x') {
                int digits = escape == 'u' ? 4 : 2;
                if (i + digits >= value.length()) return "";
                try {
                    decoded.append((char) Integer.parseInt(value.substring(i + 1, i + 1 + digits), 16));
                } catch (NumberFormatException e) {
                    return "";
                }
                i += digits;
            } else {
                return "";
            }
        }
        return decoded.toString();
    }
}
