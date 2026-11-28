package fr.video.mobile;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

final class VideoChoices {
    record Option(MediaTransfer.Source source, String quality, int height, boolean master) {
        int selectedHeight() { return master ? height : 0; }
    }

    private VideoChoices() {}

    static List<Option> rank(List<MediaTransfer.Source> videos, Map<String, String> resolutions,
                             Function<URI, String> cookies) {
        List<MediaTransfer.Source> ordered = new ArrayList<>(videos);
        ordered.sort(Comparator.comparing((MediaTransfer.Source source) -> !likelyMaster(source)));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        MediaTransfer transfer = new MediaTransfer(cookies);
        Map<URI, MediaTransfer.PlaylistInfo> playlists = new HashMap<>();
        Set<URI> variantsOfSupportedPlaylist = new HashSet<>();
        Map<URI, Integer> declaredHeights = new HashMap<>();
        for (MediaTransfer.Source source : ordered) {
            if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted()) break;
            if (!source.kind().equals("m3u8") || variantsOfSupportedPlaylist.contains(source.uri())) continue;
            long sourceDeadline = Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(850));
            try {
                MediaTransfer.PlaylistInfo info = transfer.inspectPlaylist(source, sourceDeadline);
                playlists.put(source.uri(), info);
                for (MediaTransfer.Variant variant : info.variants()) {
                    if (!MediaTransfer.https(variant.uri())) continue;
                    if (!info.unsupported()) variantsOfSupportedPlaylist.add(variant.uri());
                    if (variant.height() > 0) {
                        declaredHeights.merge(variant.uri(), variant.height(), Math::max);
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // An unreachable playlist may still be usable when the user starts the download.
            }
        }

        List<Option> result = new ArrayList<>();
        for (MediaTransfer.Source source : ordered) {
            URI uri = source.uri();
            MediaTransfer.PlaylistInfo info = playlists.get(uri);
            if (variantsOfSupportedPlaylist.contains(uri) || info != null && info.unsupported()) continue;
            if (info != null && !info.variants().isEmpty()) {
                addMasterOptions(result, source, info.variants());
                continue;
            }
            int height = Math.max(knownHeight(resolutions.get(uri.toString())), declaredHeights.getOrDefault(uri, 0));
            result.add(new Option(source, height > 0 ? height + "p" : "Résolution inconnue", height, false));
        }
        result.sort(Comparator.comparingInt(Option::height).reversed()
            .thenComparing(option -> !option.master()));
        return result;
    }

    private static void addMasterOptions(List<Option> result, MediaTransfer.Source source,
                                         List<MediaTransfer.Variant> variants) {
        Set<Integer> heights = new TreeSet<>(Comparator.reverseOrder());
        boolean hasUsableVariant = false;
        for (MediaTransfer.Variant variant : variants) {
            if (!MediaTransfer.https(variant.uri())) continue;
            hasUsableVariant = true;
            if (variant.height() > 0) heights.add(variant.height());
        }
        for (int height : heights) result.add(new Option(source, height + "p", height, true));
        if (hasUsableVariant && heights.isEmpty()) {
            result.add(new Option(source, "Qualité automatique", 0, true));
        }
    }

    private static boolean likelyMaster(MediaTransfer.Source source) {
        return source.kind().equals("m3u8")
            && source.uri().getPath().toLowerCase(Locale.ROOT).endsWith("/master.m3u8");
    }

    private static int knownHeight(String resolution) {
        if (resolution == null || !resolution.matches("[0-9]{1,5}p")) return 0;
        return Integer.parseInt(resolution.substring(0, resolution.length() - 1));
    }
}
