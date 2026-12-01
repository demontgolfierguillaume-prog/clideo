package fr.video.mobile;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class ArchiveFilmSource {
    private static final String ARCHIVE = "https://archive.org";

    private ArchiveFilmSource() {}

    static List<StreamingCatalog.Candidate> search(String title) throws IOException, JSONException {
        String expression = "mediatype:movies AND (collection:feature_films OR collection:Classic_TV)"
            + " AND title:(\"" + title + "\")";
        String path = "/advancedsearch.php?q=" + URLEncoder.encode(expression, "UTF-8")
            + "&fl%5B%5D=identifier&rows=6&sort%5B%5D=downloads+desc&output=json";
        JSONArray hits = StreamingCatalog.json(URI.create(ARCHIVE + path)).getJSONObject("response").getJSONArray("docs");
        var tasks = new ArrayList<CompletableFuture<List<StreamingCatalog.Candidate>>>();
        for (int i = 0; i < Math.min(hits.length(), 4); i++) {
            String id = hits.getJSONObject(i).optString("identifier");
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")) continue;
            tasks.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return files(StreamingCatalog.json(URI.create(ARCHIVE + "/metadata/" + id)), id);
                } catch (IOException | JSONException failure) {
                    return java.util.Collections.emptyList();
                }
            }));
        }
        var films = new ArrayList<StreamingCatalog.Candidate>();
        for (var task : tasks) films.addAll(task.join());
        return films;
    }

    private static List<StreamingCatalog.Candidate> files(JSONObject response, String id) {
        var results = new ArrayList<StreamingCatalog.Candidate>();
        JSONObject item = response.optJSONObject("metadata");
        JSONArray variants = response.optJSONArray("files");
        String server = response.optString("d1").toLowerCase(Locale.ROOT);
        String directory = response.optString("dir");
        if (item == null || variants == null || response.optBoolean("is_dark", false)
            || flagged(item, "access-restricted-item") || !"movies".equals(item.optString("mediatype"))
            || !server.matches("(?:ia|dn)[0-9]+\\.us\\.archive\\.org")
            || !directory.matches("/[0-9]+/items/" + java.util.regex.Pattern.quote(id))) return results;
        String title = item.optString("title").trim();
        if (title.isEmpty() || containsPreview(title)) return results;
        boolean episode = contains(item.opt("collection"), "classic_tv");
        int year = year(item.optString("year", item.optString("date")));
        String language = language(item.optString("language"));
        double duration = seconds(item.optString("runtime"));
        for (int i = 0; i < variants.length(); i++) {
            JSONObject row = variants.optJSONObject(i);
            if (row == null || flagged(row, "private")) continue;
            String filename = row.optString("name");
            String extension = filename.toLowerCase(Locale.ROOT);
            double length = seconds(row.optString("length"));
            int height = row.optInt("height");
            if (filename.isEmpty() || filename.contains("/") || filename.contains("\\")
                || containsPreview(filename) || !(extension.endsWith(".mp4") || extension.endsWith(".webm"))
                || length < (episode ? 12 : 40) * 60 || (duration > 0 && length < duration * 0.9)
                || height < 144 || row.optLong("size") < 5_000_000) continue;
            try {
                URI url = new URI("https", server, directory + "/" + filename, null);
                results.add(new StreamingCatalog.Candidate(title, "", year, (int) Math.round(length / 60),
                    language, URI.create(ARCHIVE + "/details/" + id), url, height));
            } catch (URISyntaxException invalid) {
                // Skip malformed file names.
            }
        }
        results.sort(java.util.Comparator.comparingInt(StreamingCatalog.Candidate::height));
        return new ArrayList<>(results.subList(0, Math.min(2, results.size())));
    }

    private static boolean flagged(JSONObject object, String field) {
        String value = object.optString(field);
        return "true".equalsIgnoreCase(value) || "1".equals(value);
    }

    private static boolean containsPreview(String name) {
        String words = " " + StreamingCatalog.normalize(name) + " ";
        return words.contains(" trailer ") || words.contains(" teaser ") || words.contains(" sample ")
            || words.contains(" clip ") || words.contains(" bande annonce ");
    }

    private static boolean contains(Object value, String text) {
        if (value instanceof JSONArray list) {
            for (int i = 0; i < list.length(); i++) if (text.equalsIgnoreCase(list.optString(i))) return true;
            return false;
        }
        return value instanceof String word && text.equalsIgnoreCase(word);
    }

    private static int year(String date) {
        return date.matches("(?:18|19|20)[0-9]{2}(?:-.*)?") ? Integer.parseInt(date.substring(0, 4)) : 0;
    }

    private static String language(String value) {
        String code = value.toLowerCase(Locale.ROOT).trim();
        for (String iso : Locale.getISOLanguages()) {
            if (iso.equals(code)) return iso;
            try {
                if (new Locale(iso).getISO3Language().equals(code)) return iso;
            } catch (java.util.MissingResourceException ignored) {
                // Some two-letter codes do not have a three-letter equivalent.
            }
        }
        return "";
    }

    private static double seconds(String time) {
        if (time.isEmpty()) return 0;
        double result = 0;
        try {
            for (String part : time.split(":")) result = result * 60 + Double.parseDouble(part);
            return Double.isFinite(result) ? result : 0;
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }
}
