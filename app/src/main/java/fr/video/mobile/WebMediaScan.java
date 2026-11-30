package fr.video.mobile;

final class WebMediaScan {
    private WebMediaScan() {}

    static final String SCRIPT = """
        (() => {
          const found = new Map();
          const players = new Map();
          const visited = new Set();
          let protectedVideo = false;
          let dash = false;
          const episodeFrame = document.getElementById('playerDF');

          function add(url, height, referrer, mime, element) {
            if (!url || found.size >= 100 || !url.startsWith('https:')) return;
            if (/\\.mpd(?:[?#]|$)/i.test(url) || /dash\\+xml/i.test(mime)) { dash = true; return; }
            const before = found.get(url);
            if (!before || height > before[1] || (height === before[1] && mime && !before[3]))
              found.set(url, [url, height, referrer, mime, element]);
          }

          function scan(win, depth) {
            if (depth > 4 || visited.size >= 24 || visited.has(win)) return;
            visited.add(win);
            try {
              const doc = win.document;
              for (const video of doc.querySelectorAll('video')) {
                if (video.mediaKeys) { protectedVideo = true; continue; }
                const selected = video.currentSrc || video.src;
                add(selected, video.videoHeight, doc.URL, '', true);
                add(video.src, video.src === selected ? video.videoHeight : 0, doc.URL, '', true);
                for (const source of video.querySelectorAll('source[src]')) {
                  add(source.src, source.src === selected ? video.videoHeight : 0, doc.URL, source.type, true);
                }
                for (const track of video.querySelectorAll('track[src]')) {
                  const mime = /\\.srt(?:[?#]|$)/i.test(track.src) ? 'application/x-subrip' : 'text/vtt';
                  add(track.src, 0, doc.URL, mime, true);
                }
              }
              for (const item of win.performance.getEntriesByType('resource').slice(-160)) {
                const mime = item.contentType || '';
                const media = /^(video\\/(mp4|webm)|text\\/vtt)/i.test(mime)
                  || /mpegurl|dash\\+xml/i.test(mime)
                  || /\\.(m3u8|mp4|webm|vtt|srt|mpd)(?:[?#]|$)/i.test(item.name)
                  || /[?&](format|type|mime|mimetype|content-type)=/i.test(item.name);
                if (media && ['video', 'xmlhttprequest', 'fetch', 'other'].includes(item.initiatorType))
                  add(item.name, 0, doc.URL, mime, false);
              }
              for (const frame of doc.querySelectorAll('iframe[src], frame[src]')) {
                if (players.size >= 16) break;
                const bounds = frame.getBoundingClientRect();
                const likelyPlayer = /video|player|embed|watch|stream/i.test(frame.src + ' ' + frame.title)
                  || frame.hasAttribute('allowfullscreen')
                  || /autoplay|picture-in-picture/.test(frame.getAttribute('allow') || '');
                if (frame.src.startsWith('https:') && (likelyPlayer || bounds.width >= 160 && bounds.height >= 90))
                  players.set(frame.src, [frame.src, doc.URL, likelyPlayer ? 1 : 0]);
                if (frame.contentWindow) scan(frame.contentWindow, depth + 1);
              }
            } catch (_) {}
          }

          scan(window, 0);
          const label = document.getElementById('ctEpisodeActuel');
          const option = document.querySelector('#selectEpisodes option:checked');
          const timing = episodeFrame && performance.getEntriesByName(episodeFrame.src).pop();
          return [Array.from(found.values()), label?.textContent.trim() || option?.text.trim() || '',
            episodeFrame?.src || '', timing ? Math.floor(performance.timeOrigin + timing.startTime) : 0,
            Array.from(players.values()).sort((a,b) => b[2] - a[2]), protectedVideo, dash];
        })()
        """;
}
