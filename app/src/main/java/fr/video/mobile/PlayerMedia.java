package fr.video.mobile;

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
        Pattern.compile("<(video|source|track)\\b([^>]{0,4096})>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTML_SRC =
        Pattern.compile("(?:^|\\s)src\\s*=\\s*([\"'])(.*?)\\1", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern SCRIPT_MEDIA =
        Pattern.compile("\\b(sources|tracks)\\s*[\"']?\\s*:\\s*\\[([^\\]]{1,16384})\\]",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern SCRIPT_FILE =
        Pattern.compile("\\bfile\\s*[\"']?\\s*:\\s*(?:\"((?:\\\\.|[^\"\\\\])*)\"|'((?:\\\\.|[^'\\\\])*)')",
            Pattern.CASE_INSENSITIVE);

    private PlayerMedia() {}

    static List<MediaTransfer.Source> discover(String playerUrl, String pageUrl, String userAgent,
                                               Function<URI, String> cookies) {
        Map<URI, MediaTransfer.Source> found = new LinkedHashMap<>();
        try {
            URI page = URI.create(pageUrl);
            URI embed = URI.create(playerUrl);
            for (int redirects = 0; redirects < 4 && MediaTransfer.https(embed); redirects++) {
                if (Thread.currentThread().isInterrupted()) break;
                HttpURLConnection connection = (HttpURLConnection) embed.toURL().openConnection();
                try {
                    connection.setInstanceFollowRedirects(false);
                    connection.setConnectTimeout(3_000);
                    connection.setReadTimeout(3_000);
                    connection.setRequestProperty("Accept", "text/html,application/xhtml+xml");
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
                    if (!type.startsWith("text/html") && !type.startsWith("application/xhtml+xml")) break;
                    try (InputStream input = connection.getInputStream()) {
                        collect(read(input), embed, userAgent, found);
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

    private static String read(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        long deadline = android.os.SystemClock.elapsedRealtime() + 4_000;
        byte[] buffer = new byte[8192];
        while (output.size() < MAX_HTML_BYTES && android.os.SystemClock.elapsedRealtime() < deadline) {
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
            Matcher src = HTML_SRC.matcher(tags.group(2));
            if (src.find()) {
                add(Html.fromHtml(src.group(2), Html.FROM_HTML_MODE_LEGACY).toString(),
                    embed, userAgent, "track".equalsIgnoreCase(tags.group(1)), found);
            }
        }

        Matcher options = SCRIPT_MEDIA.matcher(html);
        while (found.size() < MAX_SOURCES && options.find()) {
            Matcher files = SCRIPT_FILE.matcher(options.group(2));
            boolean subtitles = "tracks".equalsIgnoreCase(options.group(1));
            while (found.size() < MAX_SOURCES && files.find()) {
                String literal = files.group(1) == null ? files.group(2) : files.group(1);
                add(decodeScriptString(literal), embed, userAgent, subtitles, found);
            }
        }
    }

    private static void add(String address, URI embed, String userAgent, boolean subtitles,
                            Map<URI, MediaTransfer.Source> found) {
        try {
            URI uri = embed.resolve(address.trim());
            if (!MediaTransfer.https(uri)) return;
            String kind = MediaTransfer.kind(uri.toString(), null);
            if (subtitles && !("srt".equals(kind) || "vtt".equals(kind))) return;
            if (!subtitles && !("m3u8".equals(kind) || "mp4".equals(kind) || "webm".equals(kind))) return;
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
