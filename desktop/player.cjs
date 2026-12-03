const { randomUUID } = require('node:crypto');
const { createReadStream } = require('node:fs');
const { stat } = require('node:fs/promises');
const { extname } = require('node:path');
const { Readable } = require('node:stream');

const mime = {
  '.mp4': 'video/mp4', '.m4v': 'video/mp4', '.webm': 'video/webm',
  '.mkv': 'video/x-matroska', '.mov': 'video/quicktime', '.ogv': 'video/ogg', '.vtt': 'text/vtt',
};
const scheme = 'clideo-media';
const origin = { 'Access-Control-Allow-Origin': '*' };

function webUrl(value, base) {
  const url = new URL(value, base);
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password ||
      (base?.startsWith('https:') && url.protocol !== 'https:')) throw new Error('URL vidéo non prise en charge.');
  return url.href;
}

function captions(text) {
  const clean = text.replace(/^\uFEFF/, '').replace(/\r\n?/g, '\n');
  if (clean.startsWith('WEBVTT')) return clean;
  return `WEBVTT\n\n${clean.replace(/(\d{2}:\d{2}:\d{2}),(\d{3})/g, '$1.$2')}`;
}

async function localResponse(file, request, subtitle) {
  const info = await stat(file);
  if (!info.isFile() || !info.size) return new Response(null, { status: 404 });
  if (subtitle) {
    if (info.size > 2 * 1024 * 1024) return new Response(null, { status: 413 });
    const text = await new Response(Readable.toWeb(createReadStream(file))).text();
    return new Response(captions(text), { headers: { ...origin, 'Content-Type': 'text/vtt' } });
  }
  const range = request.headers.get('range');
  const parts = range?.match(/^bytes=(\d*)-(\d*)$/);
  const start = parts ? (parts[1] ? Number(parts[1]) : Math.max(0, info.size - Number(parts[2]))) : 0;
  const end = parts?.[1] && parts[2] ? Math.min(Number(parts[2]), info.size - 1) : info.size - 1;
  if ((range && !parts) || start > end || !Number.isSafeInteger(start) || !Number.isSafeInteger(end)) {
    return new Response(null, { status: 416, headers: { ...origin, 'Content-Range': `bytes */${info.size}` } });
  }
  const headers = { ...origin, 'Accept-Ranges': 'bytes', 'Content-Length': String(end - start + 1),
    'Content-Type': mime[extname(file).toLowerCase()] ?? 'application/octet-stream' };
  if (range) headers['Content-Range'] = `bytes ${start}-${end}/${info.size}`;
  const body = request.method === 'HEAD' ? null : Readable.toWeb(createReadStream(file, { start, end, signal: request.signal }));
  return new Response(body, { status: range ? 206 : 200, headers });
}

async function limitedText(response, maximum) {
  let bytes = 0;
  let text = '';
  const decoder = new TextDecoder();
  for await (const chunk of response.body) {
    bytes += chunk.length;
    if (bytes > maximum) throw new Error('Fichier de métadonnées trop volumineux.');
    text += decoder.decode(chunk, { stream: true });
  }
  return text + decoder.decode();
}

function createPlayer(protocol, fetchMedia) {
  let active;

  protocol.handle(scheme, async request => {
    let response;
    try {
      const { hostname, pathname } = new URL(request.url);
      const entry = active;
      if (entry?.token !== hostname || !['GET', 'HEAD'].includes(request.method)) return new Response(null, { status: 404 });
      const item = entry.items.get(pathname);
      if (!item) return new Response(null, { status: 404 });
      if (item.file) return await localResponse(item.file, request, item.subtitle);

      const headers = new Headers(entry.headers);
      const range = request.headers.get('range');
      if (range) headers.set('Range', range);
      let url = item.url;
      for (let redirects = 0; redirects < 5; redirects++) {
        response = await fetchMedia(url, { method: request.method, headers, signal: request.signal, redirect: 'manual' });
        if (![301, 302, 303, 307, 308].includes(response.status)) break;
        const location = response.headers.get('location');
        await response.body?.cancel();
        if (!location) return new Response(null, { status: 502 });
        url = webUrl(location, url);
      }
      if (!response.ok) {
        await response.body?.cancel();
        return new Response(null, { status: response.status >= 400 ? response.status : 502, headers: origin });
      }
      if (item.subtitle && request.method !== 'HEAD') {
        const body = await limitedText(response, 2 * 1024 * 1024);
        return new Response(captions(body), { headers: { ...origin, 'Content-Type': 'text/vtt' } });
      }
      if (request.method !== 'HEAD' && (item.manifest || /mpegurl/i.test(response.headers.get('content-type') ?? ''))) {
        const text = await limitedText(response, 2 * 1024 * 1024);
        if (!text.trimStart().startsWith('#EXTM3U')) return new Response(null, { status: 415 });
        const map = (address, manifest = false) => {
          const target = webUrl(address, url);
          return entry.add({ url: target, manifest: manifest || /\.m3u8(?:[?#]|$)/i.test(target) });
        };
        let variant = false;
        const rewritten = text.split(/\r?\n/).map(line => {
          if (!line.trim()) return line;
          if (!line.startsWith('#')) {
            const result = map(line.trim(), variant);
            variant = false;
            return result;
          }
          if (line.startsWith('#EXT-X-STREAM-INF:')) variant = true;
          return line.replace(/\bURI="([^"]+)"/g, (_, uri) => `URI="${map(uri, /^#EXT-X-(?:MEDIA|I-FRAME-STREAM-INF|RENDITION-REPORT):/.test(line))}"`);
        }).join('\n');
        return new Response(rewritten, { headers: { ...origin, 'Content-Type': 'application/vnd.apple.mpegurl' } });
      }
      const outgoing = new Headers(origin);
      for (const name of ['accept-ranges', 'content-length', 'content-range', 'content-type']) {
        const value = response.headers.get(name);
        if (value) outgoing.set(name, value);
      }
      if (response.headers.get('content-encoding')) outgoing.delete('content-length');
      return new Response(response.body, { status: response.status, headers: outgoing });
    } catch {
      if (response?.body && !response.body.locked) await response.body.cancel().catch(() => {});
      return new Response(null, { status: 502, headers: origin });
    }
  });

  return {
    open(video, subtitles = []) {
      const token = randomUUID();
      const items = new Map();
      const known = new Map();
      function add(item) {
        const key = JSON.stringify(item);
        if (known.has(key)) return known.get(key);
        if (items.size >= 30000) throw new Error('Trop de segments vidéo.');
        const path = `/media/${items.size}${item.manifest ? '.m3u8' : ''}`;
        items.set(path, item);
        const location = `${scheme}://${token}${path}`;
        known.set(key, location);
        return location;
      }
      const headers = Object.fromEntries(Object.entries(video.headers ?? {}).filter(([key]) =>
        ['user-agent', 'referer', 'origin'].includes(key.toLowerCase())));
      const url = add(video.file ? { file: video.file } : { url: webUrl(video.url), manifest: video.kind === 'hls' });
      const tracks = subtitles.map(subtitle => ({ title: subtitle.title, url: add(subtitle.file
        ? { file: subtitle.file, subtitle: true } : { url: webUrl(subtitle.url), subtitle: true }) }));
      active = { token, items, headers, add };
      return { title: video.title, kind: video.kind, url, tracks };
    },
    close() { active = null; },
  };
}

module.exports = { createPlayer, scheme };
