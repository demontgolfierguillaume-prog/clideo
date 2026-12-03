const { app, session, WebContentsView } = require('electron');
const fs = require('node:fs/promises');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');

const BLOCKLIST = 'https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/wildcard/light-onlydomains.txt';
const BUILTIN_DOMAINS = new Set([
  'adnxs.com', 'adservice.google.com', 'adsrvr.org', 'ads-twitter.com', 'advertising.com',
  'doubleclick.net', 'googlesyndication.com', 'googleadservices.com', 'moatads.com',
  'outbrain.com', 'popads.net', 'popcash.net', 'propellerads.com', 'taboola.com',
  'trafficjunky.net', 'exoclick.com', 'adsterra.com', 'hilltopads.net', 'monetag.com'
]);
const WEB_REQUESTS = { urls: ['http://*/*', 'https://*/*'] };
const mediaTypes = new Map([
  ['m3u8', ['hls', 'application/vnd.apple.mpegurl']],
  ['mpd', ['dash', 'application/dash+xml']],
  ['mp4', ['video', 'video/mp4']], ['m4v', ['video', 'video/mp4']],
  ['webm', ['video', 'video/webm']], ['ogv', ['video', 'video/ogg']],
  ['mov', ['video', 'video/quicktime']], ['mkv', ['video', 'video/x-matroska']],
  ['vtt', ['subtitle', 'text/vtt']], ['srt', ['subtitle', 'application/x-subrip']]
]);

function webUrl(value) {
  if (typeof value !== 'string' || value.length > 8192) return null;
  try {
    const url = new URL(value);
    if (['http:', 'https:'].includes(url.protocol) && !url.username && !url.password) return url;
  } catch {
    // The address bar can also contain a search query.
  }
  return null;
}

function browserAddress(address) {
  const input = typeof address === 'string' ? address.trim() : '';
  if (!input || input.length > 8192) throw new Error('Saisis une adresse ou des mots-clés.');
  if (/^https?:/i.test(input)) {
    const url = webUrl(input);
    if (!url) throw new Error('Adresse web non valide.');
    return url.href;
  }
  if (/^[\w+.-]+:\/\//.test(input) || /^(javascript|file|data|mailto|intent|blob|chrome):/i.test(input)) {
    throw new Error('Adresse web non prise en charge.');
  }
  if (!/\s/.test(input)) {
    const url = webUrl(`https://${input.replace(/^\/\//, '')}`);
    if (url && (url.hostname.includes('.') || url.hostname === 'localhost' || url.hostname.startsWith('['))) {
      return url.href;
    }
  }
  return `https://www.google.com/search?q=${encodeURIComponent(input)}`;
}

function mediaInfo(url, mime = '') {
  mime = mime.split(';', 1)[0].trim().toLowerCase();
  const extension = url.pathname.match(/\.([a-z0-9]+)$/i)?.[1]?.toLowerCase();
  if (['ts', 'm4s', 'cmfv', 'cmfa', 'aac'].includes(extension)) return null;
  if (/mpegurl/.test(mime)) return { kind: 'hls', mime };
  if (mime === 'application/dash+xml') return { kind: 'dash', mime };
  if (mime === 'text/vtt' || mime === 'application/x-subrip') return { kind: 'subtitle', mime };
  if (mime.startsWith('video/') && !['video/mp2t', 'video/unknown'].includes(mime)) return { kind: 'video', mime };
  if (mime === 'text/html' || mime === 'application/json' || mime.startsWith('audio/')) return null;
  const fromExtension = mediaTypes.get(extension);
  if (fromExtension) return { kind: fromExtension[0], mime: fromExtension[1] };
  for (const key of ['format', 'type', 'mime', 'mimetype', 'content-type']) {
    const value = url.searchParams.get(key)?.toLowerCase();
    const fromQuery = mediaTypes.get(value);
    if (fromQuery) return { kind: fromQuery[0], mime: fromQuery[1] };
    if (value && /^(video\/[\w.+-]+|application\/(?:dash\+xml|vnd\.apple\.mpegurl))$/.test(value)) {
      return { kind: value.includes('dash') ? 'dash' : value.includes('mpegurl') ? 'hls' : 'video', mime: value };
    }
  }
  if (mime === 'video/unknown') return { kind: 'video', mime: '' };
  return null;
}

function normalHost(host) {
  return host.toLowerCase().replace(/\.$/, '');
}

function blockedHost(host, domains) {
  for (let domain = normalHost(host); domain.includes('.'); domain = domain.slice(domain.indexOf('.') + 1)) {
    if (domains.has(domain)) return true;
  }
  return false;
}

function parseDomains(text) {
  const domains = new Set(BUILTIN_DOMAINS);
  for (const line of text.split('\n')) {
    const host = normalHost(line.trim().replace(/^(?:0\.0\.0\.0|127\.0\.0\.1)\s+/, '').split(/\s/, 1)[0]);
    if (host.length <= 253 && /^[a-z0-9-]+(?:\.[a-z0-9-]+)+$/.test(host) && !host.endsWith('.localhost')) {
      domains.add(host);
    }
  }
  return domains.size >= 1000 && domains.size <= 300000 ? domains : null;
}

async function loadBlocklist(install, signal) {
  const cache = path.join(app.getPath('userData'), 'web-ad-domains.txt');
  const maxBytes = 8 * 1024 * 1024;
  try {
    const stat = await fs.stat(cache);
    if (stat.size <= maxBytes) {
      const domains = parseDomains(await fs.readFile(cache, 'utf8'));
      if (domains) {
        install(domains);
        if (Date.now() - stat.mtimeMs < 24 * 60 * 60 * 1000) return;
      }
    }
  } catch {
    // A missing cache is normal on first launch.
  }
  try {
    const response = await fetch(BLOCKLIST, { redirect: 'error', signal: AbortSignal.any([signal, AbortSignal.timeout(10000)]) });
    if (!response.ok || !response.body) return;
    const chunks = [];
    let bytes = 0;
    for await (const chunk of response.body) {
      bytes += chunk.length;
      if (bytes > maxBytes) return;
      chunks.push(chunk);
    }
    const raw = Buffer.concat(chunks);
    const domains = parseDomains(raw.toString('utf8'));
    if (!domains) return;
    install(domains);
    const temporary = `${cache}.${process.pid}.tmp`;
    try {
      await fs.writeFile(temporary, raw);
      await fs.rename(temporary, cache);
    } finally {
      await fs.rm(temporary, { force: true });
    }
  } catch {
    // The existing filters remain active when the list cannot be updated.
  }
}

function header(headers, name) {
  const value = Object.entries(headers || {}).find(([key]) => key.toLowerCase() === name)?.[1];
  return Array.isArray(value) ? value[0] || '' : value || '';
}

function mediaHeaders(headers) {
  const result = {};
  for (const name of ['user-agent', 'referer', 'origin']) {
    const value = header(headers, name);
    if (typeof value === 'string' && value.length < 8192 && !/[\r\n]/.test(value)) {
      if (name === 'user-agent' ? value : webUrl(value)) result[name] = value;
    }
  }
  return result;
}

const SCAN_PAGE = `(() => {
  const entries = [];
  const protectedUrls = [];
  let protectedVideo = false;
  for (const video of Array.from(document.querySelectorAll('video')).slice(0, 32)) {
    if (video.mediaKeys) {
      protectedVideo = true;
      if (video.currentSrc) protectedUrls.push(video.currentSrc);
      continue;
    }
    const selected = video.currentSrc || video.src;
    if (selected) entries.push([selected, 'video/unknown', video.videoHeight]);
    for (const source of Array.from(video.querySelectorAll('source[src],track[src]')).slice(0, 16)) {
      const trackMime = source.tagName === 'TRACK' ? 'text/vtt' : '';
      entries.push([source.src, source.type || trackMime, source.src === selected ? video.videoHeight : 0]);
    }
  }
  for (const item of performance.getEntriesByType('resource').slice(-160)) {
    if (['video', 'xmlhttprequest', 'fetch', 'other'].includes(item.initiatorType)) {
      entries.push([item.name, item.contentType || '', 0]);
    }
  }
  return { entries, protectedVideo, protectedUrls };
})()`;

const SEASON_ELEMENTS = `const menu = document.querySelector('#selectEpisodes, select[data-episodes]');
  const player = document.querySelector('#playerDF, iframe[data-episode-player]');
  const reader = document.getElementById('selectLecteurs');`;

const INSPECT_SEASON = `(() => {
  ${SEASON_ELEMENTS}
  if (!menu || !player || menu.options.length < 2) return null;
  const title = document.getElementById('titreOeuvre');
  return {
    document: location.href, selectedIndex: menu.selectedIndex, readerIndex: reader?.selectedIndex ?? -1,
    title: (title?.textContent || document.title || '').trim().slice(0, 200),
    episodes: Array.from(menu.options).slice(0, 300).flatMap((option, index) => option.disabled ? [] : [{
      index, title: option.text.trim().replace(/^Episode\\b/i, 'Épisode').slice(0, 100) || 'Épisode ' + (index + 1)
    }])
  };
})()`;

const READ_EPISODE = `(() => {
  ${SEASON_ELEMENTS}
  return menu && player ? [menu.selectedIndex, player.src] : null;
})()`;

function createBrowser(window, { onState = () => {}, onMedia = () => {} } = {}) {
  const browserSession = session.fromPartition('persist:clideo-browser');
  const view = new WebContentsView({ webPreferences: {
    session: browserSession, nodeIntegration: false, contextIsolation: true, sandbox: true,
    webSecurity: true, webviewTag: false, devTools: false
  } });
  const contents = view.webContents;
  const request = browserSession.webRequest;
  const dispose = new AbortController();
  const pending = new Map();
  const found = new Map();
  const protectedFrames = new Set();
  const protectedUrls = new Set();
  const allowedSites = new Set();
  const allowedFile = path.join(app.getPath('userData'), 'web-ad-allowlist.json');
  let domains = BUILTIN_DOMAINS;
  let adBlocking = true;
  let blocked = 0;
  let generation = 0;
  let visible = false;
  let error = '';
  let notification;
  let scanning = false;
  let selectingEpisode = false;
  let pageHost = '';
  let allowlistSave = Promise.resolve();
  const allowlistReady = fs.readFile(allowedFile, 'utf8').then(text => {
    const stored = JSON.parse(text);
    if (Array.isArray(stored)) {
      for (const host of stored.slice(0, 1000)) {
        if (typeof host === 'string' && host.length <= 253) allowedSites.add(normalHost(host));
      }
    }
    notify();
  }).catch(() => {});

  function siteAllowed() { return Boolean(pageHost && allowedSites.has(pageHost)); }

  async function setSiteBlocked(value) {
    const host = pageHost;
    if (!host) throw new Error('Ouvre d’abord un site web.');
    await allowlistReady;
    if (value) allowedSites.delete(host);
    else {
      if (allowedSites.size >= 1000) allowedSites.delete(allowedSites.values().next().value);
      allowedSites.add(host);
    }
    notify();
    const snapshot = JSON.stringify([...allowedSites]);
    allowlistSave = allowlistSave.catch(() => {}).then(async () => {
      const temporary = `${allowedFile}.tmp`;
      try {
        await fs.writeFile(temporary, snapshot, 'utf8');
        await fs.rename(temporary, allowedFile);
      } finally {
        await fs.rm(temporary, { force: true });
      }
    });
    await allowlistSave;
    if (!contents.isDestroyed() && pageHost === host) contents.reload();
  }

  function getState() {
    if (contents.isDestroyed()) return {};
    return {
      url: webUrl(contents.getURL())?.href || '', title: contents.getTitle(), loading: contents.isLoadingMainFrame(),
      canGoBack: contents.navigationHistory.canGoBack(), canGoForward: contents.navigationHistory.canGoForward(),
      blocked, adBlocking, siteAllowed: siteAllowed(), protected: protectedFrames.size > 0, error
    };
  }

  function getMedia() {
    return [...found.values()]
      .filter(({ url, frame }) => !protectedUrls.has(url) && !protectedFrames.has(frame))
      .sort((a, b) => Number(a.kind === 'subtitle') - Number(b.kind === 'subtitle') || b.height - a.height)
      .map(({ frame, ...candidate }) => candidate);
  }

  function notify() {
    if (notification || dispose.signal.aborted) return;
    notification = setTimeout(() => {
      notification = null;
      onState(getState());
      onMedia(getMedia());
    }, 80);
  }

  function addMedia(rawUrl, mime, height, frame, headers = {}) {
    const url = webUrl(rawUrl);
    if (!url || (adBlocking && !siteAllowed() && blockedHost(url.hostname, domains))) return;
    url.hash = '';
    const info = mediaInfo(url, mime);
    if (!info) return;
    const before = found.get(url.href);
    const size = Number.isInteger(height) && height > 0 && height <= 8640 ? height : 0;
    const inferred = Number(url.pathname.match(/(?:^|[^\d])(\d{3,4})p\b/i)?.[1] || 0);
    const data = {
      url: url.href, ...info, mime: info.mime || before?.mime || '',
      height: Math.max(size, inferred, before?.height || 0), frame: frame || before?.frame || '',
      headers: { ...before?.headers, ...headers }, title: contents.getTitle().slice(0, 250)
    };
    if (before && JSON.stringify(before) === JSON.stringify(data)) return;
    if (!before && found.size >= 120) found.delete(found.keys().next().value);
    found.set(url.href, data);
    notify();
  }

  async function scan() {
    if (scanning || contents.isDestroyed()) return getMedia();
    scanning = true;
    const page = generation;
    try {
      const frames = contents.mainFrame.framesInSubtree.filter(frame => webUrl(frame.url)).slice(0, 24);
      const results = await Promise.allSettled(frames.map(async frame => ({
        url: frame.url, result: await frame.executeJavaScript(SCAN_PAGE)
      })));
      if (page !== generation || contents.isDestroyed()) return getMedia();
      for (const inspected of results) {
        if (inspected.status !== 'fulfilled') continue;
        const { url, result } = inspected.value;
        if (!result || !Array.isArray(result.entries)) continue;
        if (result.protectedVideo) {
          protectedFrames.add(url);
          for (const protectedUrl of result.protectedUrls || []) {
            if (protectedUrls.size < 120) protectedUrls.add(protectedUrl);
          }
          notify();
          continue;
        }
        for (const entry of result.entries.slice(0, 225)) {
          if (!Array.isArray(entry) || typeof entry[1] !== 'string') continue;
          const resource = webUrl(entry[0]);
          const sameOrigin = resource?.origin === webUrl(url)?.origin;
          const referer = sameOrigin ? url : `${webUrl(url).origin}/`;
          const fallback = found.has(resource?.href) ? {} : { referer, 'user-agent': contents.getUserAgent() };
          addMedia(entry[0], entry[1], entry[2], url, fallback);
        }
      }
      return getMedia();
    } finally {
      scanning = false;
    }
  }

  function reset() {
    found.clear();
    pending.clear();
    protectedFrames.clear();
    protectedUrls.clear();
    generation++;
    notify();
  }

  function navigate(address) {
    const url = browserAddress(address);
    error = '';
    return contents.loadURL(url).catch(failure => {
      if (failure.code !== 'ERR_ABORTED') throw failure;
    });
  }

  function frameAllowed(event, oldUrl) {
    const url = event.url || oldUrl;
    if (webUrl(url) || (!event.isMainFrame && ['about:blank', 'about:srcdoc'].includes(url))) return;
    event.preventDefault();
  }

  function onDownload(event, item, source) {
    if (source !== contents) return;
    event.preventDefault();
    addMedia(item.getURL(), item.getMimeType(), 0, contents.getURL());
  }

  view.setVisible(false);
  window.contentView.addChildView(view);
  contents.setWindowOpenHandler(details => {
    if (adBlocking && !siteAllowed()) {
      blocked++;
      notify();
    } else if (webUrl(details.url)) {
      queueMicrotask(() => {
        if (!contents.isDestroyed()) void navigate(details.url).catch(() => {});
      });
    }
    return { action: 'deny' };
  });
  contents.on('will-frame-navigate', frameAllowed);
  contents.on('will-redirect', frameAllowed);
  contents.on('will-attach-webview', event => event.preventDefault());
  contents.on('did-start-navigation', details => {
    if (!details.isMainFrame || details.isSameDocument) return;
    pageHost = normalHost(webUrl(details.url)?.hostname || '');
    blocked = 0;
    error = '';
    reset();
  });
  contents.on('did-navigate', (_event, url) => { pageHost = normalHost(webUrl(url)?.hostname || ''); });
  contents.on('did-fail-load', (_event, code, description, _url, isMainFrame) => {
    if (!isMainFrame || code === -3) return;
    error = `Impossible d’ouvrir cette page (${description}).`;
    notify();
  });
  for (const event of ['did-navigate', 'did-navigate-in-page', 'did-start-loading', 'did-stop-loading', 'page-title-updated']) {
    contents.on(event, notify);
  }
  contents.on('did-stop-loading', () => void scan().catch(() => {}));

  browserSession.setPermissionCheckHandler(() => false);
  browserSession.setPermissionRequestHandler((_contents, _permission, callback) => callback(false));
  browserSession.on('will-download', onDownload);
  request.onBeforeRequest(WEB_REQUESTS, (details, callback) => {
    const url = webUrl(details.url);
    const cancel = Boolean(adBlocking && !siteAllowed() && url && blockedHost(url.hostname, domains));
    if (cancel && details.webContentsId === contents.id) {
      blocked++;
      notify();
    }
    callback({ cancel });
  });
  request.onBeforeSendHeaders(WEB_REQUESTS, (details, callback) => {
    if (details.webContentsId === contents.id) {
      if (pending.size >= 400) pending.delete(pending.keys().next().value);
      const headers = mediaHeaders(details.requestHeaders);
      if (!headers.referer && webUrl(details.referrer)) headers.referer = details.referrer;
      pending.set(details.id, { headers, generation, frame: details.frame?.url || '' });
    }
    callback({});
  });
  request.onHeadersReceived(WEB_REQUESTS, (details, callback) => {
    callback({});
    if (details.webContentsId === contents.id) {
      const context = pending.get(details.id);
      pending.delete(details.id);
      if (!context || context.generation !== generation || details.statusCode < 200 || details.statusCode >= 300) return;
      addMedia(details.url, header(details.responseHeaders, 'content-type'), 0,
        context.frame || details.frame?.url || '', context.headers);
    }
  });
  request.onErrorOccurred(WEB_REQUESTS, details => pending.delete(details.id));

  const observation = setInterval(() => {
    if (visible && !selectingEpisode) void scan().catch(() => {});
  }, 2500);
  void loadBlocklist(next => { if (!dispose.signal.aborted) domains = next; }, dispose.signal);

  function destroy() {
    if (dispose.signal.aborted) return;
    dispose.abort();
    clearInterval(observation);
    clearTimeout(notification);
    request.onBeforeRequest(null);
    request.onBeforeSendHeaders(null);
    request.onHeadersReceived(null);
    request.onErrorOccurred(null);
    browserSession.off('will-download', onDownload);
    if (!window.isDestroyed()) window.contentView.removeChildView(view);
    if (!contents.isDestroyed()) contents.close();
  }

  window.once('closed', destroy);

  async function seasonEpisodes() {
    if (!webUrl(contents.getURL())) return null;
    const catalog = await contents.mainFrame.executeJavaScript(INSPECT_SEASON);
    return catalog?.episodes?.length >= 2 ? catalog : null;
  }

  async function selectEpisode(index, document, readerIndex = -1) {
    return contents.mainFrame.executeJavaScript(`(() => {
      ${SEASON_ELEMENTS}
      if (location.href.split('#')[0] !== ${JSON.stringify(document.split('#')[0])} || !menu || !player ||
          !menu.options[${index}] || menu.options[${index}].disabled) return null;
      const previous = player.src;
      const readerChanged = reader && reader.options[${readerIndex}] && reader.selectedIndex !== ${readerIndex};
      const changed = menu.selectedIndex !== ${index} || Boolean(readerChanged);
      if (readerChanged) reader.selectedIndex = ${readerIndex};
      if (changed) {
        menu.selectedIndex = ${index};
        menu.dispatchEvent(new Event('change', { bubbles: true }));
      }
      return { previous, changed };
    })()`);
  }

  async function detectEpisode(index, { signal } = {}) {
    if (selectingEpisode) throw new Error('Un épisode est déjà en cours de détection.');
    selectingEpisode = true;
    try {
      const catalog = await seasonEpisodes();
      if (!Number.isInteger(index) || !catalog?.episodes.some(episode => episode.index === index)) return [];
      const change = await selectEpisode(index, catalog.document);
      if (!change) return [];
      if (change.changed) reset();
      const page = generation;
      const started = Date.now();
      const abort = signal ? AbortSignal.any([signal, dispose.signal]) : dispose.signal;
      let candidates = [];
      do {
        await delay(700, null, { signal: abort });
        if (page !== generation) return [];
        const selection = await contents.mainFrame.executeJavaScript(READ_EPISODE);
        if (selection?.[0] !== index || !webUrl(selection[1]) || (change.changed && selection[1] === change.previous)) continue;
        await scan();
        const frames = contents.mainFrame.framesInSubtree.filter(frame => frame.url === selection[1]);
        const playerUrls = new Set(frames.flatMap(frame => frame.framesInSubtree.map(child => child.url)));
        const relevant = new Set([...found.values()].filter(item => playerUrls.has(item.frame)
          || item.headers.referer === selection[1]).map(item => item.url));
        candidates = getMedia().filter(item => relevant.has(item.url));
        if (candidates.some(item => item.kind !== 'subtitle') && Date.now() - started >= 1800) return candidates;
      } while (Date.now() - started < 16000);
      return candidates;
    } finally {
      selectingEpisode = false;
    }
  }

  async function restoreSeason(catalog) {
    if (!catalog || !webUrl(catalog.document) || !Number.isInteger(catalog.selectedIndex)) return;
    const readerIndex = Number.isInteger(catalog.readerIndex) ? catalog.readerIndex : -1;
    const changed = await selectEpisode(catalog.selectedIndex, catalog.document, readerIndex);
    if (changed?.changed) reset();
  }

  return {
    session: browserSession, navigate, scan, getState, getMedia, destroy, seasonEpisodes, detectEpisode, restoreSeason,
    setSiteBlocked,
    getRequestHeaders: url => found.get(url)?.headers || {},
    back: () => { if (contents.navigationHistory.canGoBack()) contents.navigationHistory.goBack(); },
    forward: () => { if (contents.navigationHistory.canGoForward()) contents.navigationHistory.goForward(); },
    reload: () => contents.reload(),
    setBounds: bounds => view.setBounds(bounds),
    setVisible(value) { visible = Boolean(value); view.setVisible(visible); },
    setAdBlocking(value) { adBlocking = Boolean(value); notify(); }
  };
}

module.exports = { createBrowser };
