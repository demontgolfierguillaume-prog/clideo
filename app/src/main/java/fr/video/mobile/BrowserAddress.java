package fr.video.mobile;

import java.net.IDN;
import java.net.URI;
import java.net.URLEncoder;
import java.io.UnsupportedEncodingException;

final class BrowserAddress {
    private static final String SEARCH = "https://www.google.com/search?q=";

    private BrowserAddress() {}

    static boolean isWebScheme(String scheme) {
        return "https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme);
    }

    static String destination(String input) {
        String value = input.trim();
        if (value.isEmpty()) return null;
        boolean explicitWeb = value.regionMatches(true, 0, "https://", 0, 8)
            || value.regionMatches(true, 0, "http://", 0, 7);
        if (explicitWeb) return normalize(value, false);
        if (value.matches("(?is)^(?:javascript|data|file|content|intent):.*")
                || value.matches("(?is)^[a-z][a-z0-9+.-]*://.*")) {
            throw new IllegalArgumentException("Adresse web non prise en charge.");
        }
        if (value.codePoints().noneMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) {
            try {
                return normalize(value.startsWith("//") ? "https:" + value : "https://" + value, true);
            } catch (IllegalArgumentException ignored) {
                // Ordinary words are sent to the search engine.
            }
        }
        try {
            return SEARCH + URLEncoder.encode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    static String explicitAddress(String input) {
        try {
            return normalize(input, false);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String sharedAddress(CharSequence text) {
        int limit = Math.min(text.length(), 8192);
        var urls = java.util.regex.Pattern.compile("(?i)https?://[^\\s<>\"]{1,4096}")
            .matcher(text.subSequence(0, limit));
        while (urls.find()) {
            String address = explicitAddress(urls.group());
            if (address != null) return address;
        }
        return null;
    }

    private static String normalize(String value, boolean inferHost) {
        URI uri = URI.create(value);
        String authority = uri.getRawAuthority();
        if (!isWebScheme(uri.getScheme()) || authority == null || authority.indexOf('@') >= 0) {
            throw new IllegalArgumentException("Adresse web non valide.");
        }
        if (uri.getHost() == null && !authority.startsWith("[")) {
            int colon = authority.lastIndexOf(':');
            String host = colon < 0 ? authority : authority.substring(0, colon);
            String port = colon < 0 ? "" : authority.substring(colon);
            String ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES);
            int suffixStart = value.indexOf("://") + 3 + authority.length();
            uri = URI.create(value.substring(0, value.indexOf("://") + 3)
                + ascii + port + value.substring(suffixStart));
        }
        String host = uri.getHost();
        if (host == null || uri.getPort() > 65535 || inferHost
                && !(host.contains(".") || host.startsWith("[") || host.equalsIgnoreCase("localhost"))) {
            throw new IllegalArgumentException("Adresse web non valide.");
        }
        return uri.toASCIIString();
    }
}
