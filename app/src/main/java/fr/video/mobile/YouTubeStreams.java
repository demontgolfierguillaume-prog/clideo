package fr.video.mobile;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class YouTubeStreams {
    record Track(URI uri, boolean audio, boolean progressive, boolean webm, int height, long length,
                 String association, String videoId, String mediaId, String playbackNonce) {}

    private record Format(boolean audio, boolean progressive, boolean webm, int height) {}

    private static final int MAX_QUERY_LENGTH = 16_384;
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.-]{6,256}");
    private static final Pattern RANGE = Pattern.compile("[0-9]{1,19}-[0-9]{1,19}");
    private static final Pattern CODECS = Pattern.compile(
        "(?:^|;)\\s*codecs\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^;]*))", Pattern.CASE_INSENSITIVE);
    private static final Format AAC = new Format(true, false, false, 0);
    private static final Format WEB_AUDIO = new Format(true, false, true, 0);

    private YouTubeStreams() {}

    static boolean matches(URI uri) {
        if (uri == null || !MediaTransfer.https(uri) || uri.getRawFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)
                || !"/videoplayback".equals(uri.getRawPath())) return false;
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.equals("googlevideo.com") || host.endsWith(".googlevideo.com");
    }

    static Track parse(URI uri) {
        return parse(uri, null, 0, 0, null);
    }

    // Extra values are only supplied by the same observed player response that exposed the URI.
    static Track parse(URI uri, String mimeType, int height, long length, String videoId) {
        if (!matches(uri)) return null;
        String query = uri.getRawQuery();
        if (query == null || query.isEmpty() || query.length() > MAX_QUERY_LENGTH) return null;
        Map<String, String> parameters = new LinkedHashMap<>();
        List<String> fullQuery = new ArrayList<>();
        try {
            for (String field : query.split("&", -1)) {
                int equals = field.indexOf('=');
                String key = decode(equals == -1 ? field : field.substring(0, equals));
                String value = equals == -1 ? "" : decode(field.substring(equals + 1));
                if (parameters.putIfAbsent(key, value) != null) return null;
                if (!key.equals("range")) fullQuery.add(field);
            }
        } catch (IllegalArgumentException malformedEncoding) {
            return null;
        }

        if (parameters.containsKey("s") || parameters.containsKey("drm")
                || parameters.containsKey("drm_family") || parameters.containsKey("license")
                || parameters.containsKey("license_url") || "1".equals(parameters.get("sabr"))
                || "1".equals(parameters.get("ump")) || "1".equals(parameters.get("otf"))) return null;

        Format fallback = knownItag(parameters.get("itag"));
        String queryMime = parameters.get("mime");
        Format observed = classifyMime(mimeType, fallback);
        if (observed == null) observed = classifyMime(queryMime, fallback);
        if (observed == null) observed = fallback;
        if (observed == null || !consistentMime(queryMime, observed)
                || !consistentMime(mimeType, observed)) return null;

        String range = parameters.get("range");
        if (range != null) {
            if (!RANGE.matcher(range).matches() || !unsignedRange(parameters)) return null;
            // Keep all remaining query fields byte-for-byte and in their original order.
            String original = uri.toString();
            uri = URI.create(original.substring(0, original.indexOf('?') + 1)
                + String.join("&", fullQuery));
        }

        long declaredLength = parsePositiveLong(parameters.get("clen"));
        if (declaredLength > 0 && length > 0 && declaredLength != length) return null;
        if (declaredLength <= 0) declaredLength = Math.max(0, length);
        int actualHeight = observed.audio() ? 0 : height > 0 ? height : observed.height();
        String trustedId = videoId != null && VIDEO_ID.matcher(videoId).matches() ? videoId : "";
        String mediaId = token(parameters.get("id"));
        String nonce = token(parameters.get("cpn"));
        String association = !trustedId.isEmpty() ? "video:" + trustedId
            : !mediaId.isEmpty() ? "media:" + mediaId : !nonce.isEmpty() ? "player:" + nonce : "";
        return new Track(uri, observed.audio(), observed.progressive(), observed.webm(), actualHeight,
            declaredLength, association, trustedId, mediaId, nonce);
    }

    static boolean pair(Track video, Track audio) {
        if (video == null || audio == null || video.audio() || video.progressive()
                || !audio.audio() || video.webm() != audio.webm()) return false;
        if (!video.videoId().isEmpty() && !audio.videoId().isEmpty()) {
            return video.videoId().equals(audio.videoId());
        }
        if (!video.mediaId().isEmpty() && !audio.mediaId().isEmpty()) {
            return video.mediaId().equals(audio.mediaId());
        }
        return !video.playbackNonce().isEmpty() && video.playbackNonce().equals(audio.playbackNonce());
    }

    private static boolean unsignedRange(Map<String, String> parameters) {
        String signed = parameters.get("sparams");
        String local = parameters.get("lsparams");
        if ((parameters.containsKey("sig") || parameters.containsKey("signature"))
                && (signed == null || signed.trim().isEmpty())) return false;
        if (parameters.containsKey("lsig") && (local == null || local.trim().isEmpty())) return false;
        return excludesRange(signed) && excludesRange(local);
    }

    private static boolean excludesRange(String names) {
        if (names == null) return true;
        for (String name : names.split(",", -1)) {
            if (!name.matches("[A-Za-z0-9_-]+") || name.equalsIgnoreCase("range")) return false;
        }
        return true;
    }

    private static boolean sameFormat(Format left, Format right) {
        return left.audio() == right.audio() && left.webm() == right.webm()
            && left.progressive() == right.progressive();
    }

    private static String baseMime(String mime) {
        return mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    }

    private static boolean consistentMime(String mime, Format known) {
        if (mime == null || mime.trim().isEmpty()) return true;
        String base = baseMime(mime);
        boolean matchesBase = switch (base) {
            case "audio/mp4", "audio/m4a", "audio/x-m4a" -> known.audio() && !known.webm();
            case "audio/webm" -> known.audio() && known.webm();
            case "video/mp4" -> !known.audio() && !known.webm();
            case "video/webm" -> !known.audio() && known.webm();
            default -> false;
        };
        return matchesBase && (!CODECS.matcher(mime).find() || classifyMime(mime, known) != null);
    }

    private static Format classifyMime(String mime, Format fallback) {
        if (mime == null || mime.trim().isEmpty()) return null;
        String base = baseMime(mime);
        boolean audio = base.startsWith("audio/");
        boolean webm = base.endsWith("/webm");
        if (!base.equals("video/mp4") && !base.equals("video/webm") && !base.equals("audio/webm")
                && !base.equals("audio/mp4") && !base.equals("audio/m4a") && !base.equals("audio/x-m4a")) {
            return null;
        }
        if (fallback != null && (audio != fallback.audio() || webm != fallback.webm())) return null;
        Matcher match = CODECS.matcher(mime);
        if (!match.find()) return fallback;
        String codecs = match.group(1) != null ? match.group(1)
            : match.group(2) != null ? match.group(2) : match.group(3);
        boolean audioCodec = false;
        boolean videoCodec = false;
        for (String entry : codecs.toLowerCase(Locale.ROOT).split(",", -1)) {
            String codec = entry.trim();
            if (isAudioCodec(codec, webm)) audioCodec = true;
            else if (isVideoCodec(codec, webm)) videoCodec = true;
            else return null;
        }
        if (audio ? !audioCodec || videoCodec : !videoCodec) return null;
        Format explicit = new Format(audio, !audio && audioCodec, webm, fallback == null ? 0 : fallback.height());
        return fallback == null || sameFormat(explicit, fallback) ? explicit : null;
    }

    private static boolean isAudioCodec(String codec, boolean webm) {
        return webm ? codec.equals("opus") || codec.equals("vorbis")
            : codec.equals("aac") || codec.matches("mp4a\\.40\\.(?:2|5|29)");
    }

    private static boolean isVideoCodec(String codec, boolean webm) {
        return webm ? codec.equals("vp8") || codec.equals("vp9") || codec.equals("vp8.0")
                || codec.equals("vp9.0") || codec.startsWith("vp08.") || codec.startsWith("vp09.")
            : codec.equals("h.264") || codec.startsWith("avc1.") || codec.startsWith("avc3.");
    }

    private static Format knownItag(String itag) {
        if (itag == null) return null;
        return switch (itag) {
            case "18" -> new Format(false, true, false, 360);
            case "22" -> new Format(false, true, false, 720);
            case "139", "140", "141" -> AAC;
            case "171", "172", "249", "250", "251" -> WEB_AUDIO;
            case "160" -> mp4(144);
            case "133" -> mp4(240);
            case "134" -> mp4(360);
            case "135" -> mp4(480);
            case "136", "298" -> mp4(720);
            case "137", "299" -> mp4(1080);
            case "264" -> mp4(1440);
            case "266" -> mp4(2160);
            case "278" -> webm(144);
            case "242" -> webm(240);
            case "243" -> webm(360);
            case "244" -> webm(480);
            case "247", "302" -> webm(720);
            case "248", "303" -> webm(1080);
            case "271", "308" -> webm(1440);
            case "313", "315" -> webm(2160);
            default -> null;
        };
    }

    private static Format mp4(int height) {
        return new Format(false, false, false, height);
    }

    private static Format webm(int height) {
        return new Format(false, false, true, height);
    }

    private static long parsePositiveLong(String raw) {
        if (raw == null || !raw.matches("[0-9]{1,19}")) return 0;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String token(String raw) {
        return raw != null && ID.matcher(raw).matches() ? raw : "";
    }

    private static String decode(String raw) {
        try {
            return URLDecoder.decode(raw, "UTF-8");
        } catch (UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
