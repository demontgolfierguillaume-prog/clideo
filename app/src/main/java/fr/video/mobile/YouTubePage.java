package fr.video.mobile;

import android.net.Uri;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class YouTubePage {
    private YouTubePage() {}

    static final String PLAYER_SCRIPT = """
        (() => {
          const player = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
          const page = new URL(location.href);
          const id = page.searchParams.get('v') || page.pathname.split('/').pop() || '';
          if (document.querySelector('video')?.mediaKeys) return [id, true, [], false];
          if (player?.classList.contains('ad-showing') || player?.classList.contains('ad-interrupting'))
            return [id, false, [], true];
          const output = [];
          let response;
          try { response = player?.getPlayerResponse?.(); } catch (_) {}
          for (const data of [response, window.ytInitialPlayerResponse]) {
            if (!data || data.videoDetails?.videoId !== id || data.playabilityStatus?.status !== 'OK'
              || data.videoDetails?.isLive) continue;
            const stream = data.streamingData;
            if (!stream || stream.licenseInfos?.length) continue;
            for (const candidate of [ ...(stream.formats || []), ...(stream.adaptiveFormats || []) ]) {
              if (typeof candidate.url === 'string' && candidate.url.startsWith('https:')
                  && !candidate.drmFamilies?.length && !candidate.licenseInfos?.length
                  && output.length < 100) {
                output.push([candidate.url, candidate.mimeType || '', candidate.height || 0,
                  String(candidate.contentLength || '')]);
              }
            }
          }
          return [id, false, output, false];
        })()
        """;

    static String videoId(String address) {
        if (address == null) return "";
        try {
            Uri uri = Uri.parse(address);
            String host = uri.getHost();
            if (host == null || !"https".equalsIgnoreCase(uri.getScheme())) return "";
            host = host.toLowerCase(Locale.ROOT);
            List<String> path = uri.getPathSegments();
            String id = null;
            if (host.equals("youtu.be") && !path.isEmpty()) {
                id = path.get(0);
            } else if (host.equals("youtube.com") || host.endsWith(".youtube.com")
                    || host.equals("youtube-nocookie.com") || host.endsWith(".youtube-nocookie.com")) {
                if (path.size() == 1 && path.get(0).equals("watch")) id = uri.getQueryParameter("v");
                else if (path.size() >= 2 && (path.get(0).equals("shorts") || path.get(0).equals("embed")))
                    id = path.get(1);
            }
            return id != null && id.matches("[A-Za-z0-9_-]{11}") ? id : "";
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    record Candidate(YouTubeStreams.Track track, MediaTransfer.Source source) {}
    record Option(Candidate video, Candidate audio) {
        String label() {
            var track = video.track();
            String quality = track.height() > 0 ? track.height() + "p" : "Résolution inconnue";
            return quality + (track.webm() ? " · WebM" : " · MP4");
        }
    }

    static List<Option> options(List<Candidate> detected) {
        Map<String, Option> choices = new LinkedHashMap<>();
        for (Candidate video : detected) {
            if (video.track().audio()) continue;
            Candidate audio = null;
            if (!video.track().progressive()) {
                for (Candidate track : detected) {
                    if (YouTubeStreams.pair(video.track(), track.track())) {
                        if (audio == null || track.track().length() > audio.track().length()) audio = track;
                    }
                }
                if (audio == null) continue;
            }
            Option option = new Option(video, audio);
            choices.putIfAbsent(option.label(), option);
        }
        List<Option> result = new ArrayList<>(choices.values());
        result.sort(Comparator.comparingInt((Option option) -> option.video().track().height()).reversed()
            .thenComparing(option -> option.video().track().webm()));
        return result;
    }

    static Candidate candidate(YouTubeStreams.Track track, String referrer, String userAgent) {
        return new Candidate(track, new MediaTransfer.Source(track.uri(), referrer,
            userAgent, track.webm() ? "webm" : "mp4"));
    }

    static YouTubeStreams.Track parseObserved(String address) {
        try {
            return YouTubeStreams.parse(URI.create(address));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static boolean isMediaRequest(Uri uri) {
        String host = uri.getHost();
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        return "https".equalsIgnoreCase(uri.getScheme()) && "/videoplayback".equals(uri.getEncodedPath())
            && (host.equals("googlevideo.com") || host.endsWith(".googlevideo.com"));
    }

    static boolean samePlayback(Candidate anchor, Candidate other) {
        var first = anchor.track();
        var second = other.track();
        if (!first.mediaId().isEmpty() && !second.mediaId().isEmpty()) {
            return first.mediaId().equals(second.mediaId());
        }
        return !first.playbackNonce().isEmpty() && first.playbackNonce().equals(second.playbackNonce());
    }
}
