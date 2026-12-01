(() => {
    'use strict';
    const bridge = window.clideoMediaObserver;
    if (!bridge || typeof bridge.postMessage !== 'function') return;
    const post = bridge.postMessage.bind(bridge);
    const reported = new Set();
    const maxManifest = 1024 * 1024;
    const declared = /^(video\/(mp4|webm)|application\/dash\+xml|(?:application|audio)\/(?:vnd\.apple\.|x-)?mpegurl|text\/vtt)(?:[;\s]|$)/i;
    const generic = /^(text\/plain|application\/(octet-stream|xml)|text\/xml)(?:[;\s]|$)/i;

    function report(url, mime) {
        if (typeof url !== 'string' || !url.startsWith('https://') || url.length > 4096 ||
                reported.size >= 96 || /\.(m4s|cmfv|cmfa|ts|aac)(?:[?#]|$)/i.test(url)) return;
        const key = mime + ' ' + url;
        if (reported.has(key)) return;
        reported.add(key);
        post(JSON.stringify([url, mime]));
    }

    function manifest(url, sample) {
        const text = sample.trimStart();
        if (text.startsWith('#EXTM3U')) report(url, 'application/vnd.apple.mpegurl');
        else if (/^(?:<\?xml[^>]*>\s*)?<MPD(?:\s|>)/i.test(text)) report(url, 'application/dash+xml');
    }

    if (typeof PerformanceObserver === 'function') {
        try {
            new PerformanceObserver(list => {
                for (const entry of list.getEntries()) {
                    if (declared.test(entry.contentType || '')) report(entry.name, entry.contentType);
                }
            }).observe({type: 'resource', buffered: true});
        } catch (_) {}
    }

    const originalFetch = window.fetch;
    if (typeof originalFetch === 'function') {
        window.fetch = function (...args) {
            const result = originalFetch.apply(this, args);
            result.then(response => {
                try {
                    const mime = response.headers.get('content-type') || '';
                    if (response.ok && declared.test(mime)) report(response.url, mime);
                    const size = Number(response.headers.get('content-length'));
                    if (response.status === 200 && generic.test(mime) && size > 0 && size <= maxManifest) {
                        response.clone().text().then(text => manifest(response.url, text.slice(0, 512)), () => {});
                    }
                } catch (_) {}
            }, () => {});
            return result;
        };
    }

    const xhr = window.XMLHttpRequest?.prototype;
    if (xhr && typeof xhr.send === 'function') {
        const originalSend = xhr.send;
        xhr.send = function (...args) {
            this.addEventListener('loadend', () => {
                try {
                    if (this.status < 200 || this.status >= 300) return;
                    const mime = this.getResponseHeader('content-type') || '';
                    if (declared.test(mime)) report(this.responseURL, mime);
                    if (this.status === 200 && generic.test(mime)) {
                        if (!this.responseType || this.responseType === 'text') {
                            manifest(this.responseURL, this.responseText.slice(0, 512));
                        } else if (this.responseType === 'arraybuffer' && this.response) {
                            const bytes = new Uint8Array(this.response, 0, Math.min(512, this.response.byteLength));
                            manifest(this.responseURL, new TextDecoder().decode(bytes));
                        }
                    }
                } catch (_) {}
            }, {once: true});
            return originalSend.apply(this, args);
        };
    }
})();
