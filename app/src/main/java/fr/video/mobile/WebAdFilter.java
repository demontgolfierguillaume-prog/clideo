package fr.video.mobile;

import android.content.Context;
import android.net.Uri;
import android.util.AtomicFile;
import android.webkit.WebResourceResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

final class WebAdFilter {
    private static final String LIST =
        "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/wildcard/light-onlydomains.txt";
    private static final long REFRESH_MS = 24 * 60 * 60 * 1000L;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final Pattern HOST = Pattern.compile("[a-z0-9-]+(?:\\.[a-z0-9-]+)+");
    private static final Set<String> BUILTIN = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "adnxs.com", "adservice.google.com", "adsrvr.org", "ads-twitter.com", "advertising.com",
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "moatads.com",
        "outbrain.com", "popads.net", "popcash.net", "propellerads.com", "taboola.com",
        "trafficjunky.net", "exoclick.com", "adsterra.com", "hilltopads.net", "monetag.com")));

    private final AtomicFile onDisk;
    private volatile Set<String> domains = BUILTIN;

    WebAdFilter(Context context) {
        onDisk = new AtomicFile(new File(context.getFilesDir(), "web-ad-domains.txt"));
    }

    void loadAndRefresh() {
        try (InputStream cache = onDisk.openRead()) {
            install(parse(cache));
        } catch (IOException ignored) {
            // The built-in filters work before the first list update.
        }
        if (System.currentTimeMillis() - onDisk.getBaseFile().lastModified() < REFRESH_MS
                || Thread.currentThread().isInterrupted()) return;
        try {
            refresh();
        } catch (IOException ignored) {
            // Preserve the last usable filters while offline.
        }
    }

    private void refresh() throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(LIST).toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(7000);
        connection.setInstanceFollowRedirects(false);
        try {
            if (connection.getResponseCode() != 200) return;
            try (InputStream input = connection.getInputStream()) {
                var bytes = new java.io.ByteArrayOutputStream();
                var chunk = new byte[8192];
                for (int count; (count = input.read(chunk)) != -1;) {
                    if (bytes.size() + count > MAX_BYTES || Thread.currentThread().isInterrupted()) return;
                    bytes.write(chunk, 0, count);
                }
                byte[] raw = bytes.toByteArray();
                Set<String> next = parse(new ByteArrayInputStream(raw));
                if (!install(next)) return;
                var output = onDisk.startWrite();
                try {
                    output.write(raw);
                    onDisk.finishWrite(output);
                } catch (IOException failure) {
                    onDisk.failWrite(output);
                    throw failure;
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private boolean install(Set<String> entries) {
        if (entries.size() < 1000 || entries.size() > 300_000) return false;
        entries.addAll(BUILTIN);
        domains = Collections.unmodifiableSet(entries);
        return true;
    }

    static Set<String> parse(InputStream input) throws IOException {
        var result = new HashSet<String>();
        try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                String host = line.trim();
                if (host.startsWith("0.0.0.0 ") || host.startsWith("127.0.0.1 ")) {
                    host = host.substring(host.indexOf(' ') + 1).trim().split("[ #\\t]", 2)[0];
                }
                host = normalize(host);
                if (host.length() <= 253 && HOST.matcher(host).matches()
                        && !host.endsWith(".localhost")) result.add(host);
            }
        }
        return result;
    }

    boolean blocks(Uri url) {
        return BrowserAddress.isWebScheme(url.getScheme()) && matches(domains, url.getHost());
    }

    static boolean matches(Set<String> domains, String host) {
        String check = normalize(host);
        for (int dot; check.indexOf('.') >= 0; check = check.substring(dot + 1)) {
            if (domains.contains(check)) return true;
            dot = check.indexOf('.');
        }
        return false;
    }

    static String normalize(String host) {
        if (host == null || host.length() > 254) return "";
        String result = host.toLowerCase(Locale.ROOT);
        return result.endsWith(".") ? result.substring(0, result.length() - 1) : result;
    }

    static WebResourceResponse emptyResponse() {
        return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked",
            Collections.singletonMap("Cache-Control", "no-store"), new ByteArrayInputStream(new byte[0]));
    }
}
