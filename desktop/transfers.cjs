const { spawn } = require('node:child_process');
const { randomUUID } = require('node:crypto');
const { createWriteStream } = require('node:fs');
const fs = require('node:fs/promises');
const path = require('node:path');
const { Readable } = require('node:stream');
const { pipeline } = require('node:stream/promises');

const VIDEO = /\.(?:mp4|m4v|webm|mov|mkv|ts|ogv)$/i;
const SUBTITLE = /\.(?:vtt|srt)$/i;
const RESERVED = /^(?:con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(?:\.|$)/i;
const FORMATS = new Map([
  ['video/mp4', 'mp4'], ['video/webm', 'webm'], ['video/quicktime', 'mov'],
  ['video/x-matroska', 'mkv'], ['video/mp2t', 'ts'], ['video/ogg', 'ogv'],
  ['text/vtt', 'vtt'], ['application/x-subrip', 'srt'],
  ['application/vnd.apple.mpegurl', 'm3u8'], ['application/x-mpegurl', 'm3u8'],
  ['audio/mpegurl', 'm3u8'], ['audio/x-mpegurl', 'm3u8'], ['application/dash+xml', 'mpd']
]);

function name(value) {
  const cleaned = String(value || '').replace(/[<>:"/\\|?*\u0000-\u001f]/g, ' ')
    .replace(/\s+/gu, ' ').trim().slice(0, 130).replace(/^[. ]+|[. ]+$/g, '');
  return cleaned && !RESERVED.test(cleaned) ? cleaned : 'Vidéo';
}

function parts(id) {
  if (typeof id !== 'string' || id.length > 800) throw new Error('Chemin invalide.');
  const segments = id.split('/');
  if (segments.some(segment => !segment || segment.startsWith('.') || /[. ]$/.test(segment) ||
    RESERVED.test(segment) || /[<>:"\\|?*\u0000-\u001f]/.test(segment))) {
    throw new Error('Chemin invalide.');
  }
  return segments;
}

function httpUrl(value, base) {
  if (typeof value !== 'string' || value.length > 8192) throw new Error('Adresse vidéo invalide.');
  const url = new URL(value, base);
  if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password) {
    throw new Error('Adresse vidéo non prise en charge.');
  }
  if (base?.startsWith('https:') && url.protocol !== 'https:') throw new Error('Redirection vidéo non sécurisée.');
  url.hash = '';
  return url.href;
}

function createMediaFetch(net, session) {
  function fetchOnce(url, { method = 'GET', headers, signal } = {}) {
    signal?.throwIfAborted();
    return new Promise((resolve, reject) => {
      const request = net.request({ url, session, method, redirect: 'manual', credentials: 'include',
        bypassCustomProtocolHandlers: true });
      const abort = () => {
        request.abort();
        reject(signal.reason);
      };
      const clear = () => signal?.removeEventListener('abort', abort);
      signal?.addEventListener('abort', abort, { once: true });
      request.on('error', error => {
        clear();
        reject(error);
      });
      request.once('redirect', (status, _method, next) => {
        clear();
        resolve(new Response(null, { status, headers: { location: next } }));
        request.abort();
      });
      request.once('response', message => {
        try {
          const responseHeaders = new Headers();
          for (const [key, values] of Object.entries(message.headers)) {
            for (const value of [].concat(values)) responseHeaders.append(key, value);
          }
          const body = method === 'HEAD' || [204, 205, 304].includes(message.statusCode) ? null : Readable.toWeb(message);
          if (!body) message.resume();
          message.once('close', clear);
          const response = new Response(body, { status: message.statusCode, headers: responseHeaders });
          Object.defineProperty(response, 'url', { value: url });
          resolve(response);
        } catch (error) {
          clear();
          request.abort();
          reject(error);
        }
      });
      for (const [key, value] of new Headers(headers)) request.setHeader(key, value);
      request.end();
    });
  }

  return async (input, options = {}) => {
    let url = httpUrl(input);
    for (let count = 0; count <= 8; count++) {
      const response = await fetchOnce(url, options);
      if (options.redirect === 'manual' || ![301, 302, 303, 307, 308].includes(response.status)) return response;
      if (options.redirect === 'error') throw new Error('Redirection non autorisée.');
      url = httpUrl(response.headers.get('location'), url);
    }
    throw new Error('Trop de redirections sur la vidéo.');
  };
}

function mediaHeaders(value) {
  const headers = {};
  for (const [key, content] of Object.entries(value || {})) {
    const lower = key.toLowerCase();
    if (!['referer', 'origin', 'user-agent'].includes(lower) || typeof content !== 'string' ||
      !content || content.length > 8192 || /[\u0000-\u001f\u007f]/.test(content)) continue;
    headers[lower] = content;
  }
  return headers;
}

function formatFrom(url, hint = '') {
  const normalized = String(hint || '').toLowerCase().split(';')[0].trim();
  if (FORMATS.has(normalized)) return FORMATS.get(normalized);
  if (normalized === 'hls') return 'm3u8';
  if (normalized === 'dash') return 'mpd';
  const ext = path.posix.extname(new URL(url).pathname).slice(1).toLowerCase();
  const known = /^(?:mp4|m4v|webm|mov|mkv|ts|ogv|vtt|srt|m3u8|mpd)$/;
  return known.test(normalized) ? normalized : known.test(ext) ? ext : '';
}

async function manifest(response, signal) {
  const chunks = [];
  let bytes = 0;
  for await (const chunk of response.body) {
    signal.throwIfAborted();
    bytes += chunk.length;
    if (bytes > 4 * 1024 * 1024) throw new Error('Manifeste trop volumineux.');
    chunks.push(chunk);
  }
  return Buffer.concat(chunks).toString('utf8');
}

function checkHls(source) {
  if (!/^\s*#EXTM3U\b/.test(source)) throw new Error('Liste HLS invalide.');
  if (/^#EXT-X-(?:SESSION-)?KEY:(?!METHOD=NONE\s*$)/m.test(source)) {
    throw new Error('Le téléchargement des flux chiffrés est indisponible.');
  }
}

function hlsVariants(source, url) {
  return Array.from(source.matchAll(/^#EXT-X-STREAM-INF:([^\r\n]+)\r?\n([^#\r\n][^\r\n]*)/gm),
    ([, attributes, address], index) => ({
      id: index,
      url: httpUrl(address.trim(), url),
      height: Number(attributes.match(/(?:^|,)RESOLUTION=\d+x(\d+)/)?.[1]) || 0,
      bandwidth: Number(attributes.match(/(?:^|,)BANDWIDTH=(\d+)/)?.[1]) || 0
    }));
}

function pickVariant(variants, height) {
  const ranked = [...variants].sort((a, b) => b.height - a.height || b.bandwidth - a.bandwidth);
  return ranked.find(choice => choice.height > 0 && choice.height <= height) ||
    (height ? ranked.findLast(choice => choice.height > 0) : ranked[0]) || ranked[0];
}

function extensionFromData(chunk) {
  const buffer = Buffer.from(chunk);
  const type = buffer.toString('ascii', 4, 8);
  if (['ftyp', 'moov', 'mdat', 'wide', 'free'].includes(type)) return 'mp4';
  if (buffer.subarray(0, 4).equals(Buffer.from([0x1a, 0x45, 0xdf, 0xa3]))) return 'webm';
  if (buffer.subarray(0, 4).toString('ascii') === 'OggS') return 'ogv';
  if (buffer[0] === 0x47 && buffer[188] === 0x47) return 'ts';
  return '';
}

function runFfmpeg(binary, args, signal, onProgress) {
  signal.throwIfAborted();
  return new Promise((resolve, reject) => {
    const child = spawn(binary, args, { windowsHide: true, stdio: ['ignore', 'pipe', 'ignore'], signal });
    let tail = '';
    let spawnError;
    child.stdout.setEncoding('utf8');
    child.stdout.on('data', chunk => {
      const lines = (tail + chunk).split('\n');
      tail = lines.pop();
      for (const line of lines) onProgress(line.trim());
    });
    child.once('error', error => { spawnError = error; });
    child.once('close', code => {
      if (code === 0) resolve();
      else if (signal.aborted) reject(signal.reason);
      else if (spawnError) reject(new Error('Impossible de lancer FFmpeg.'));
      else reject(new Error('Le flux vidéo n’a pas pu être assemblé.'));
    });
  });
}

function createTransfers({ directory, fetch: fetchMedia = globalThis.fetch, ffmpegPath, onUpdate = () => {} }) {
  const tasks = new Map();
  let active = 0;
  let pendingRoot;

  function root() {
    pendingRoot ??= fs.mkdir(directory, { recursive: true }).then(() => fs.realpath(directory)).catch(error => {
      pendingRoot = undefined;
      throw error;
    });
    return pendingRoot;
  }

  async function local(id, type) {
    const segments = parts(id);
    let current = await root();
    for (const [index, segment] of segments.entries()) {
      current = path.join(current, segment);
      const stats = await fs.lstat(current);
      const isFile = index === segments.length - 1 && type === 'file';
      if (isFile ? !stats.isFile() : !stats.isDirectory()) throw new Error('Élément introuvable.');
    }
    return current;
  }

  async function resolve(id) {
    if (typeof id !== 'string' || !(VIDEO.test(id) || SUBTITLE.test(id))) {
      throw new Error('Fichier vidéo ou sous-titres introuvable.');
    }
    return local(id, 'file');
  }

  async function list(folder = '') {
    const base = folder ? await local(folder, 'folder') : await root();
    const entries = await fs.readdir(base, { withFileTypes: true });
    const joinId = child => folder ? `${folder}/${child}` : child;
    const order = (a, b) => a.title.localeCompare(b.title, 'fr', { numeric: true });
    const videoEntries = entries.filter(entry => entry.isFile() && VIDEO.test(entry.name));
    const stems = videoEntries.map(entry => path.parse(entry.name).name.toLowerCase())
      .sort((a, b) => b.length - a.length);
    const subtitles = new Map();
    for (const entry of entries) {
      if (!entry.isFile() || !SUBTITLE.test(entry.name)) continue;
      const basename = path.parse(entry.name).name;
      const subtitleStem = basename.toLowerCase();
      const stem = stems.find(title => subtitleStem === title || subtitleStem.startsWith(`${title}.`));
      if (!stem) continue;
      if (!subtitles.has(stem)) subtitles.set(stem, []);
      subtitles.get(stem).push({ id: joinId(entry.name), title: basename });
    }
    const videos = await Promise.all(videoEntries
      .map(async entry => {
        const title = path.parse(entry.name).name;
        const stats = await fs.stat(path.join(base, entry.name)).catch(error => {
          if (error.code !== 'ENOENT') throw error;
        });
        if (!stats) return null;
        return { id: joinId(entry.name), title, size: stats.size, modifiedAt: stats.mtimeMs,
          subtitles: (subtitles.get(title.toLowerCase()) || []).sort(order) };
      }));
    return { videos: videos.filter(Boolean).sort(order), folders: entries.filter(entry => entry.isDirectory() &&
      !entry.name.startsWith('.')).map(entry => ({ id: joinId(entry.name), title: entry.name })).sort(order) };
  }

  async function mkdir(folder) {
    const segments = parts(folder);
    const leaf = segments.pop();
    const base = segments.length ? await local(segments.join('/'), 'folder') : await root();
    await fs.mkdir(path.join(base, leaf));
    return folder;
  }

  async function grouped(id) {
    if (typeof id !== 'string' || !VIDEO.test(id)) throw new Error('Vidéo introuvable.');
    const separator = id.lastIndexOf('/');
    const { videos } = await list(separator < 0 ? '' : id.slice(0, separator));
    const video = videos.find(file => file.id === id);
    if (!video) throw new Error('Vidéo introuvable.');
    return Promise.all([video, ...video.subtitles].map(file => resolve(file.id)));
  }

  async function remove(id) {
    const [video, ...subtitles] = await grouped(id);
    await fs.unlink(video);
    for (const subtitle of subtitles) await fs.rm(subtitle, { force: true });
    return true;
  }

  async function move(id, folder = '') {
    const files = await grouped(id);
    const base = folder ? await local(folder, 'folder') : await root();
    if (path.dirname(files[0]) === base) return id;
    const destinations = [];
    try {
      for (const source of files) {
        const target = path.join(base, path.basename(source));
        await fs.link(source, target);
        destinations.push(target);
      }
    } catch (error) {
      await Promise.allSettled(destinations.map(target => fs.unlink(target)));
      if (error.code === 'EEXIST') throw new Error('Ce dossier contient déjà un fichier du même nom.');
      throw error;
    }
    for (const source of files) await fs.unlink(source);
    return folder ? `${folder}/${path.basename(files[0])}` : path.basename(files[0]);
  }

  function snapshot(job) {
    const { id, title, status, received, total, progress, duration, error, file } = job;
    return { id, title, status, received, total, progress, duration, error, file };
  }

  function jobs() { return Array.from(tasks.values(), snapshot).reverse(); }

  function emit(job, force = false) {
    const now = Date.now();
    if (force || now - job.lastUpdate >= 250) {
      job.lastUpdate = now;
      onUpdate(jobs());
    }
  }

  function update(job, status) {
    job.status = status;
    emit(job, true);
  }

  async function request(url, headers, signal) {
    for (let count = 0; count <= 8; count++) {
      const response = await fetchMedia(url, { signal, headers, credentials: 'include', redirect: 'manual',
        bypassCustomProtocolHandlers: true });
      if ([301, 302, 303, 307, 308].includes(response.status)) {
        await response.body?.cancel();
        url = httpUrl(response.headers.get('location'), url);
        continue;
      }
      if (!response.ok || !response.body) {
        await response.body?.cancel();
        throw new Error(`Le serveur a refusé le téléchargement (${response.status}).`);
      }
      return { body: response.body, headers: response.headers, status: response.status, url };
    }
    throw new Error('Trop de redirections sur la vidéo.');
  }

  async function saveDirect(job, response, offset, signal) {
    const metadata = response.headers.get('content-range');
    const range = metadata?.match(/^bytes (\d+)-(\d+)\/(\d+|\*)$/i);
    if (response.status === 206 && (!range || Number(range[1]) !== offset)) {
      await response.body.cancel();
      throw new Error('La reprise du téléchargement a reçu une plage invalide.');
    }
    const type = response.headers.get('content-type')?.split(';')[0].toLowerCase();
    if (type?.startsWith('text/') || ['application/json', 'application/xml'].includes(type)) {
      await response.body.cancel();
      throw new Error('La réponse ne contient pas de vidéo.');
    }
    if (response.status !== 206) offset = 0;
    const compressed = ![null, 'identity'].includes(response.headers.get('content-encoding'));
    const length = compressed ? 0 : Number(response.headers.get('content-length')) || 0;
    const expected = Number(range?.[3]) || (length ? offset + length : 0);
    const etag = response.headers.get('etag');
    job.validator = compressed ? '' : (etag && !etag.startsWith('W/') ? etag : response.headers.get('last-modified')) || '';
    job.total = expected || job.total;
    job.received = offset;
    const suppliedFormat = formatFrom(response.url || job.url, type);
    if (VIDEO.test(`.${suppliedFormat}`)) job.format = suppliedFormat;
    let initial = Buffer.alloc(0);
    async function* count(chunks) {
      for await (const chunk of chunks) {
        if (!offset && initial.length < 256) {
          initial = Buffer.concat([initial, Buffer.from(chunk).subarray(0, 256 - initial.length)]);
          if (/^\s*<(?:!doctype|html|head|body|script)\b/i.test(initial.toString())) {
            throw new Error('La réponse ne contient pas de vidéo.');
          }
          job.format ||= extensionFromData(initial);
        }
        job.received += chunk.length;
        emit(job);
        yield chunk;
      }
    }
    await pipeline(response.body, count, createWriteStream(job.temp, { flags: offset ? 'a' : 'w' }), { signal });
    if (!job.received || (expected && job.received !== expected)) {
      throw new Error('Le fichier vidéo est incomplet.');
    }
    if (!VIDEO.test(`.${job.format}`)) throw new Error('Format vidéo non reconnu.');
  }

  async function saveAdaptive(job, response, signal) {
    if (!ffmpegPath) {
      await response.body.cancel();
      throw new Error('FFmpeg est requis pour assembler ce flux.');
    }
    const source = await manifest(response, signal);
    const url = response.url || job.url;
    const maps = [];
    if (job.format === 'm3u8') {
      checkHls(source);
      const choices = hlsVariants(source, url);
      const selected = pickVariant(choices, job.height);
      let playlist = source;
      if (selected) {
        playlist = await manifest(await request(selected.url, job.headers, signal), signal);
        checkHls(playlist);
        maps.push('-map', `0:p:${selected.id}:v:0`, '-map', `0:p:${selected.id}:a:0?`);
      }
      if (!/^#EXT-X-ENDLIST\b/m.test(playlist)) throw new Error('Le téléchargement des directs est indisponible.');
      job.duration = Array.from(playlist.matchAll(/^#EXTINF:([\d.]+)/gm), item => Number(item[1]))
        .reduce((sum, duration) => sum + duration, 0) || job.duration;
    } else if (!/<(?:[\w-]+:)?MPD\b/.test(source) || /\btype\s*=\s*["']dynamic["']|<(?:[\w-]+:)?ContentProtection\b/i.test(source)) {
      throw new Error('Le manifeste DASH est invalide, en direct ou protégé.');
    }
    const headers = Object.entries(job.headers).map(([key, value]) => `${key}: ${value}\r\n`).join('');
    const secure = url.startsWith('https:');
    await runFfmpeg(ffmpegPath, [
      '-nostdin', '-hide_banner', '-loglevel', 'error', '-progress', 'pipe:1', '-y',
      '-protocol_whitelist', secure ? 'https,tls,tcp' : 'http,tcp',
      ...(secure ? ['-tls_verify', '1'] : []), '-rw_timeout', '30000000',
      ...(headers ? ['-headers', headers] : []), '-f', job.format === 'm3u8' ? 'hls' : 'dash', '-i', url,
      ...(maps.length ? maps : ['-map', '0:v:0', '-map', '0:a:0?']),
      '-sn', '-dn', '-c:v', 'copy', '-c:a', 'aac', '-movflags', '+faststart', '-f', 'mp4', job.temp
    ], signal, line => {
      if (line.startsWith('total_size=')) job.received = Number(line.slice(11)) || job.received;
      if (line.startsWith('out_time_us=') && job.duration) {
        job.progress = Math.min(0.99, Number(line.slice(12)) / (job.duration * 1000000) || 0);
      }
      emit(job);
    });
    job.received = (await fs.stat(job.temp)).size;
    if (!job.received) throw new Error('Le flux vidéo est vide.');
    job.total = job.received;
    job.format = 'mp4';
  }

  async function saveSubtitles(job, signal) {
    for (const subtitle of job.subtitles) {
      signal.throwIfAborted();
      const temp = `${job.temp}.${job.staged.length}`;
      try {
        const response = await request(subtitle.url, job.headers, signal);
        const text = await manifest(response, signal);
        if (!/^\s*WEBVTT\b/u.test(text) && !/^\s*(?:\d+\r?\n)?\d{1,2}:\d{2}:\d{2}[,.]\d{3}\s+-->/u.test(text)) continue;
        await fs.writeFile(temp, text, { flag: 'wx', signal });
        job.staged.push({ temp, label: subtitle.label, format: /^\s*WEBVTT\b/u.test(text) ? 'vtt' : 'srt' });
      } catch {
        await fs.rm(temp, { force: true });
        signal.throwIfAborted();
      }
    }
  }

  async function saveVideo(job, signal) {
    const existing = job.validator && !job.adaptive ? await fs.stat(job.temp).catch(error => {
      if (error.code !== 'ENOENT') throw error;
    }) : null;
    const offset = existing?.size || 0;
    const headers = { ...job.headers, ...(offset ? { range: `bytes=${offset}-`, 'if-range': job.validator } : {}) };
    const response = await request(job.url, headers, signal);
    job.format = formatFrom(response.url, response.headers.get('content-type')) || job.format;
    job.adaptive = ['m3u8', 'mpd'].includes(job.format);
    if (job.adaptive) {
      job.received = 0;
      job.total = 0;
      job.progress = 0;
      await saveAdaptive(job, response, signal);
    } else {
      await saveDirect(job, response, offset, signal);
    }
    job.videoReady = true;
  }

  async function publish(job, staged) {
    const base = await root();
    for (let suffix = 1; ; suffix++) {
      const stem = suffix === 1 ? job.title : `${job.title} (${suffix})`;
      const filename = `${stem}.${job.format}`;
      const target = path.join(base, filename);
      try {
        await fs.link(job.temp, target);
      } catch (error) {
        if (error.code === 'EEXIST') continue;
        throw error;
      }
      for (const [index, subtitle] of staged.entries()) {
        const label = subtitle.label ? `.${subtitle.label}` : index ? `.${index + 1}` : '';
        try {
          await fs.link(subtitle.temp, path.join(base, `${stem}${label}.${subtitle.format}`));
        } catch (error) {
          if (error.code === 'EEXIST') {
            await fs.link(subtitle.temp, path.join(base, `${stem}${label}.${randomUUID()}.${subtitle.format}`)).catch(() => {});
          }
        }
      }
      return filename;
    }
  }

  async function clean(job) {
    if (!job.temp) return;
    await Promise.allSettled([job.temp, ...job.staged.map(item => item.temp)].map(file => fs.rm(file, { force: true })));
    job.staged = [];
  }

  async function transfer(job) {
    const signal = job.controller.signal;
    try {
      job.temp ??= path.join(await root(), `.clideo-${job.id}.part`);
      if (!job.videoReady) await saveVideo(job, signal);
      await saveSubtitles(job, signal);
      signal.throwIfAborted();
      job.committing = true;
      job.file = await publish(job, job.staged);
      job.progress = 1;
      update(job, 'complete');
    } catch (error) {
      if (!signal.aborted) {
        job.error = error.message;
        update(job, 'failed');
      }
    } finally {
      if (['complete', 'failed', 'cancelled'].includes(job.status)) await clean(job);
      else if (job.adaptive && !job.videoReady && job.temp) await fs.rm(job.temp, { force: true }).catch(() => {});
      if (job.staged.length) {
        await Promise.allSettled(job.staged.map(item => fs.rm(item.temp, { force: true })));
        job.staged = [];
      }
      job.committing = false;
      job.controller = null;
      active--;
      dispatch();
    }
  }

  function dispatch() {
    for (const job of tasks.values()) {
      if (active >= 2) break;
      if (job.status !== 'queued' || job.controller) continue;
      job.controller = new AbortController();
      active++;
      update(job, 'downloading');
      void transfer(job);
    }
  }

  function start(input) {
    const url = httpUrl(input?.url);
    const format = formatFrom(url, input.mime) || formatFrom(url, input.kind);
    const basename = new URL(url).pathname.split('/').pop();
    let title = input.title;
    if (!title) {
      try { title = decodeURIComponent(basename).replace(VIDEO, ''); }
      catch { title = basename; }
    }
    const job = {
      id: randomUUID(), url, title: name(title), format, headers: mediaHeaders(input.headers),
      height: Number(input.maximum || input.height) || 0, duration: Math.max(0, Number(input.duration) || 0),
      total: Math.max(0, Number(input.bytes || input.size) || 0), received: 0, progress: 0,
      subtitles: (Array.isArray(input.subtitles) ? input.subtitles.slice(0, 16) : []).flatMap(item => {
        try { return [{ url: httpUrl(typeof item === 'string' ? item : item.url), label: item.label ? name(item.label) : '' }]; }
        catch { return []; }
      }),
      status: 'queued', error: '', file: '', controller: null, staged: [], lastUpdate: 0
    };
    tasks.set(job.id, job);
    emit(job, true);
    dispatch();
    return snapshot(job);
  }

  function pause(id) {
    const job = tasks.get(id);
    if (!job || job.committing || !['queued', 'downloading'].includes(job.status)) return false;
    update(job, 'paused');
    job.controller?.abort();
    return true;
  }

  function resume(id) {
    const job = tasks.get(id);
    if (!job || job.status !== 'paused') return false;
    update(job, 'queued');
    dispatch();
    return true;
  }

  function cancel(id) {
    const job = tasks.get(id);
    if (!job || job.committing || !['queued', 'downloading', 'paused'].includes(job.status)) return false;
    update(job, 'cancelled');
    if (job.controller) job.controller.abort();
    else void clean(job);
    return true;
  }

  return { start, jobs, pause, resume, cancel, list, mkdir, remove, move, resolve };
}

module.exports = { createTransfers, createMediaFetch };
