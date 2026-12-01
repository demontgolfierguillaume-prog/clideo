package fr.video.mobile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class StreamingCatalog {
    private static final String COMMONS = "https://commons.wikimedia.org";
    static final String USER_AGENT = "Clideo/1.8 (https://github.com/demontgolfierguillaume-prog/clideo)";
    private static final Pattern FULL_MOVIE = Pattern.compile(
        "^File:(.+?)\\s*(?:[-–]\\s*)?(?:full (?:movie|film)|film complet)\\.(?:webm|ogv|mp4)$",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern YEAR = Pattern.compile("\\s*\\(((?:18|19|20)[0-9]{2})\\)$");
    private static final Pattern QUERY_YEAR = Pattern.compile(" ((?:18|19|20)[0-9]{2})$");

    record Candidate(String title, String alias, int year, int minutes, String audio, URI source, URI file, int height) {
        String provider() {
            return "archive.org".equals(source.getHost()) ? "Internet Archive" : "Wikimedia Commons";
        }
    }
    record Verified(Candidate film, long bytes, String kind) {}
    record SearchResult(List<Verified> films, boolean unavailable) {}

    private final List<Candidate> index = new ArrayList<>();

    StreamingCatalog(InputStream input) throws IOException, JSONException {
        JSONArray entries = new JSONArray(readText(input));
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.getJSONObject(i);
            URI source = https(item.optString("source"), "commons.wikimedia.org");
            URI file = https(item.optString("file"), "upload.wikimedia.org");
            if (source == null || file == null) continue;
            index.add(new Candidate(item.getString("title"), item.optString("alias"), item.getInt("year"),
                item.getInt("minutes"), item.optString("audio"), source, file, item.getInt("height")));
        }
    }

    SearchResult search(String query, String language) {
        var yearSuffix = QUERY_YEAR.matcher(normalize(query));
        int year = yearSuffix.find() ? Integer.parseInt(yearSuffix.group(1)) : 0;
        String normalized = yearSuffix.replaceFirst("");
        if (normalized.isEmpty()) return new SearchResult(java.util.Collections.emptyList(), false);
        var archive = CompletableFuture.supplyAsync(() -> {
            try {
                return ArchiveFilmSource.search(normalized);
            } catch (IOException | JSONException failure) {
                return null;
            }
        });
        var candidates = new ArrayList<Candidate>();
        for (Candidate film : index) {
            if ((year == 0 || film.year() == year) && score(film, normalized) < 100) candidates.add(film);
        }
        boolean unavailable = false;
        if (candidates.isEmpty()) {
            try {
                candidates.addAll(commonsFilms(query, normalized));
            } catch (IOException | JSONException failure) {
                unavailable = true;
            }
        }
        List<Candidate> archived = archive.join();
        if (archived != null) {
            for (Candidate film : archived) if (score(film, normalized) < 100) candidates.add(film);
        } else unavailable = true;
        candidates.removeIf(film -> (year != 0 && film.year() != year)
            || (!language.isEmpty() && !film.audio().equals(language) && !film.audio().equals("zxx")));
        candidates.sort(Comparator.comparingInt(film -> score(film, normalized)));
        var links = new java.util.HashSet<URI>();
        candidates.removeIf(film -> !links.add(film.file()));
        var probes = new ArrayList<CompletableFuture<Verified>>();
        for (int i = 0; i < Math.min(candidates.size(), 8); i++) {
            Candidate film = candidates.get(i);
            probes.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return verify(film);
                } catch (IOException failure) {
                    return null;
                }
            }));
        }
        var available = new ArrayList<Verified>();
        for (CompletableFuture<Verified> probe : probes) {
            Verified result = probe.join();
            if (result != null) available.add(result);
            else unavailable = true;
        }
        return new SearchResult(available, unavailable);
    }

    private static List<Candidate> commonsFilms(String text, String normalized) throws IOException, JSONException {
        String path = COMMONS + "/w/api.php?action=query&generator=search&gsrnamespace=6&gsrlimit=16"
            + "&gsrenablerewrites=1&prop=videoinfo&viprop=url%7Csize%7Cderivatives&formatversion=2&format=json"
            + "&gsrsearch=" + URLEncoder.encode(text + " filetype:video", "UTF-8");
        return commonsResults(json(URI.create(path)), normalized);
    }

    static JSONObject json(URI uri) throws IOException, JSONException {
        HttpURLConnection connection = connect(uri);
        try {
            if (connection.getResponseCode() != 200) throw new IOException("Catalogue indisponible");
            try (InputStream input = connection.getInputStream()) {
                return new JSONObject(readText(input));
            }
        } finally {
            connection.disconnect();
        }
    }

    static List<Candidate> commonsResults(JSONObject document, String normalized) throws JSONException {
        if (document.has("error")) throw new JSONException("Erreur de recherche Commons");
        JSONObject query = document.optJSONObject("query");
        JSONArray pages = query == null ? null : query.optJSONArray("pages");
        var films = new ArrayList<Candidate>();
        if (pages == null) return films;
        for (int i = 0; i < pages.length(); i++) {
            JSONObject page = pages.optJSONObject(i);
            if (page == null) continue;
            var matcher = FULL_MOVIE.matcher(page.optString("title"));
            if (!matcher.matches()) continue;
            String name = matcher.group(1).trim();
            var year = YEAR.matcher(name);
            int date = year.find() ? Integer.parseInt(year.group(1)) : 0;
            name = year.replaceFirst("").trim();
            if (match(normalize(name), normalized) >= 100) continue;
            JSONArray videos = page.optJSONArray("videoinfo");
            JSONObject video = videos == null ? null : videos.optJSONObject(0);
            if (video == null || video.optDouble("duration", 0) < 40 * 60) continue;
            URI source = https(video.optString("descriptionurl"), "commons.wikimedia.org");
            JSONArray variants = video.optJSONArray("derivatives");
            if (source == null || variants == null) continue;
            Candidate lightest = null;
            for (int j = 0; j < variants.length(); j++) {
                JSONObject variant = variants.optJSONObject(j);
                if (variant == null) continue;
                URI file = https(variant.optString("src"), "upload.wikimedia.org");
                int height = variant.optInt("height");
                if (file == null || height < 144
                    || !variant.optString("type").matches("video/(webm|mp4)(?:;.*)?")) continue;
                if (lightest == null || height < lightest.height()) {
                    lightest = new Candidate(name, "", date, (int) Math.round(video.optDouble("duration") / 60),
                        "", source, file, height);
                }
            }
            if (lightest != null) films.add(lightest);
        }
        return films;
    }

    static Verified verify(Candidate film) throws IOException {
        HttpURLConnection connection = connect(film.file());
        connection.setRequestProperty("Range", "bytes=0-15");
        try {
            int code = connection.getResponseCode();
            if (code != 200 && code != 206) throw new IOException("Lien vidéo inaccessible");
            String mime = connection.getContentType();
            if (mime == null || !mime.toLowerCase(Locale.ROOT).startsWith("video/")) {
                throw new IOException("Le lien ne renvoie pas une vidéo");
            }
            long size = size(connection, code);
            if (size <= 16) throw new IOException("Taille de la vidéo inconnue");
            byte[] header = new byte[8];
            try (InputStream input = connection.getInputStream()) {
                int offset = 0;
                while (offset < header.length) {
                    int count = input.read(header, offset, header.length - offset);
                    if (count < 0) throw new IOException("Fichier vidéo incomplet");
                    offset += count;
                }
            }
            return new Verified(film, size, kind(header));
        } finally {
            connection.disconnect();
        }
    }

    private static long size(HttpURLConnection connection, int status) throws IOException {
        if (status == 200) return connection.getContentLengthLong();
        String range = connection.getHeaderField("Content-Range");
        if (range == null || !range.matches("bytes 0-[0-9]+/[0-9]+")) throw new IOException("Plage invalide");
        try {
            return Long.parseLong(range.substring(range.lastIndexOf('/') + 1));
        } catch (NumberFormatException failure) {
            throw new IOException("Taille invalide", failure);
        }
    }

    private static String kind(byte[] header) throws IOException {
        if (header[0] == 0x1a && header[1] == 0x45 && header[2] == (byte) 0xdf && header[3] == (byte) 0xa3) {
            return "webm";
        }
        if (header[4] == 'f' && header[5] == 't' && header[6] == 'y' && header[7] == 'p') return "mp4";
        throw new IOException("Format vidéo non reconnu");
    }

    private static HttpURLConnection connect(URI url) throws IOException {
        var connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        connection.setRequestProperty("Accept-Encoding", "identity");
        return connection;
    }

    private static URI https(String text, String host) {
        try {
            URI uri = URI.create(text);
            return "https".equals(uri.getScheme()) && host.equals(uri.getHost())
                && uri.getPort() == -1 && uri.getUserInfo() == null ? uri : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static int score(Candidate film, String normalized) {
        return Math.min(match(normalize(film.title()), normalized), match(normalize(film.alias()), normalized));
    }

    static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFD).toLowerCase(Locale.ROOT)
            .replaceAll("\\p{M}+", "").replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    static int match(String name, String query) {
        if (name.equals(query)) return 0;
        if (name.startsWith(query)) return 1;
        if (name.contains(query)) return 2;
        int limit = Math.min(3, query.length() / 4);
        if (limit == 0 || Math.abs(name.length() - query.length()) > limit) return 100;
        int[][] distance = new int[name.length() + 1][query.length() + 1];
        for (int i = 0; i <= name.length(); i++) distance[i][0] = i;
        for (int j = 0; j <= query.length(); j++) distance[0][j] = j;
        for (int i = 1; i <= name.length(); i++) {
            for (int j = 1; j <= query.length(); j++) {
                int substitution = distance[i - 1][j - 1] + (name.charAt(i - 1) == query.charAt(j - 1) ? 0 : 1);
                int best = Math.min(substitution, 1 + Math.min(distance[i - 1][j], distance[i][j - 1]));
                if (i > 1 && j > 1 && name.charAt(i - 1) == query.charAt(j - 2)
                    && name.charAt(i - 2) == query.charAt(j - 1)) {
                    best = Math.min(best, distance[i - 2][j - 2] + 1);
                }
                distance[i][j] = best;
            }
        }
        int edits = distance[name.length()][query.length()];
        return edits <= limit ? 2 + edits : 100;
    }

    private static String readText(InputStream stream) throws IOException {
        var buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int size;
        while ((size = stream.read(chunk)) != -1) {
            if (buffer.size() + size > 4 * 1024 * 1024) throw new IOException("Catalogue trop volumineux");
            buffer.write(chunk, 0, size);
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }
}
