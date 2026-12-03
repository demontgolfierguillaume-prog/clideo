const { app, BrowserWindow, ipcMain, Menu, nativeImage, net, protocol, shell, Tray } = require('electron');
const { readFileSync, renameSync, writeFileSync } = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const { createBrowser } = require('./browser.cjs');
const { createPlayer, scheme } = require('./player.cjs');
const { createTitleSearch } = require('./search.cjs');
const { createMediaFetch, createTransfers } = require('./transfers.cjs');

protocol.registerSchemesAsPrivileged([{ scheme, privileges: {
  standard: true, secure: true, supportFetchAPI: true, corsEnabled: true, stream: true,
} }]);

const uiPath = path.join(__dirname, 'ui', 'index.html');
const uiUrl = pathToFileURL(uiPath).href;
const icon = path.join(__dirname, 'ui', 'clideo.png');
const assets = app.isPackaged ? path.join(process.resourcesPath, 'shared')
  : path.join(__dirname, '../app/src/main/assets');
const catalog = JSON.parse(readFileSync(path.join(assets, 'streaming-catalog.json'), 'utf8'));
const search = createTitleSearch(catalog);
const activeJobs = new Set(['queued', 'downloading', 'paused']);
let quitting = false;
app.on('before-quit', () => { quitting = true; });

function safeText(value, max) {
  return typeof value === 'string' ? value.trim().slice(0, max) : '';
}

function readState(file) {
  try { return JSON.parse(readFileSync(file, 'utf8')); } catch { return {}; }
}

function createWindow() {
  const stateFile = path.join(app.getPath('userData'), 'library-state.json');
  const state = readState(stateFile);
  const history = new Map(Object.entries(state.history ?? {}));
  const win = new BrowserWindow({ width: 1340, height: 900, minWidth: 850, minHeight: 610,
    backgroundColor: '#11181b', autoHideMenuBar: true, title: 'Clideo', icon, webPreferences: {
      preload: path.join(__dirname, 'preload.cjs'), sandbox: true, contextIsolation: true, nodeIntegration: false,
    } });
  win.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
  win.webContents.on('will-navigate', event => event.preventDefault());
  const send = (name, value) => {
    if (!win.isDestroyed()) win.webContents.send(`clideo:${name}`, value);
  };
  const browser = createBrowser(win, { onState: value => send('browser', value), onMedia: value => send('media', value) });
  const fetchMedia = createMediaFetch(net, browser.session);
  const player = createPlayer(protocol, fetchMedia);
  const directory = path.join(app.getPath('downloads'), 'Clideo');
  const ffmpegPath = require('ffmpeg-static')?.replace(/([\\/])app\.asar([\\/])/, '$1app.asar.unpacked$2');
  const transfers = createTransfers({ directory, fetch: fetchMedia, ffmpegPath, onUpdate: jobs => send('jobs', jobs) });
  let currentSearch = [];
  let searchNumber = 0;
  let season;
  let seasonRun;
  let playingId;
  let browserShown = false;
  let tray;
  const variants = new Map();

  function show() { win.show(); win.focus(); }

  win.on('close', event => {
    if (quitting || !transfers.jobs().some(job => activeJobs.has(job.status))) return;
    event.preventDefault();
    if (!tray) {
      tray = new Tray(nativeImage.createFromPath(icon).resize({ width: 32, height: 32 }));
      tray.setToolTip('Clideo');
      tray.setContextMenu(Menu.buildFromTemplate([
        { label: 'Ouvrir Clideo', click: show },
        { label: 'Quitter et arrêter les transferts', click: () => app.quit() },
      ]));
      tray.on('click', show);
    }
    win.hide();
  });

  function save() {
    writeFileSync(`${stateFile}.tmp`, JSON.stringify({ history: Object.fromEntries(history), adBlocking: state.adBlocking }));
    renameSync(`${stateFile}.tmp`, stateFile);
  }

  if (state.adBlocking === false) browser.setAdBlocking(false);

  function candidate(url) {
    const detected = browser.getMedia();
    const found = detected.find(item => item.url === url) ?? variants.get(url);
    if (found && found.kind !== 'subtitle') return { ...found, subtitles: detected.filter(item => item.kind === 'subtitle') };
    const film = currentSearch.find(item => item.file === url);
    if (film) return { url: film.file, title: film.title, kind: 'video', height: film.height, bytes: film.bytes };
    throw new Error('Ce flux n’est plus disponible. Relance la détection.');
  }

  async function choices(url) {
    const selected = candidate(url);
    if (selected.kind !== 'hls') return [];
    try {
      let location = url;
      let response;
      const options = { headers: selected.headers, signal: AbortSignal.timeout(6000), redirect: 'manual' };
      for (let redirects = 0; redirects < 5; redirects++) {
        response = await fetchMedia(location, options);
        if (![301, 302, 303, 307, 308].includes(response.status)) break;
        await response.body?.cancel();
        const next = new URL(response.headers.get('location'), location);
        if (!['http:', 'https:'].includes(next.protocol) || next.username || next.password ||
            (location.startsWith('https:') && next.protocol !== 'https:')) return [];
        location = next.href;
      }
      const type = response.headers.get('content-type') ?? '';
      if (!response.ok || /text\/html/i.test(type) || !response.body) {
        await response.body?.cancel();
        return [];
      }
      const reader = response.body.getReader();
      const decoder = new TextDecoder();
      let text = '';
      try {
        while (text.length <= 512 * 1024) {
          const { value, done } = await reader.read();
          if (done) break;
          text += decoder.decode(value, { stream: true });
        }
      } finally { await reader.cancel().catch(() => {}); }
      if (!text.trimStart().startsWith('#EXTM3U') || text.length > 512 * 1024) return [];
      const list = [];
      const lines = text.split(/\r?\n/);
      for (let index = 0; index < lines.length - 1; index++) {
        if (!lines[index].startsWith('#EXT-X-STREAM-INF:')) continue;
        const height = Number(lines[index].match(/\bRESOLUTION=\d+x(\d+)/i)?.[1]);
        const uri = lines[index + 1].trim();
        if (!height || !uri || uri.startsWith('#')) continue;
        const quality = new URL(uri, response.url || location);
        if (!['http:', 'https:'].includes(quality.protocol) || quality.username || quality.password ||
            (location.startsWith('https:') && quality.protocol !== 'https:')) continue;
        const alternateAudio = /\bAUDIO="/i.test(lines[index]);
        const choice = { ...selected, url: quality.href, height, masterUrl: url, alternateAudio };
        if (variants.size >= 128) variants.delete(variants.keys().next().value);
        variants.set(quality.href, choice);
        list.push({ url: quality.href, height, alternateAudio });
      }
      return list.sort((a, b) => b.height - a.height);
    } catch { return []; }
  }

  async function runSeason(indices, maximum) {
    if (seasonRun || !season || !Array.isArray(indices)) return;
    const episodes = season.episodes.filter(episode => indices.includes(episode.index));
    if (!episodes.length) return;
    const controller = new AbortController();
    const snapshot = season;
    seasonRun = controller;
    const failed = [];
    let queued = 0;
    try {
      for (const [index, episode] of episodes.entries()) {
        if (controller.signal.aborted) break;
        send('batch', { current: episode.title, index: index + 1, total: episodes.length });
        try {
          const media = await browser.detectEpisode(episode.index, { signal: controller.signal });
          const items = media.filter(item => item.kind === 'hls' || item.kind === 'video' || item.kind === 'dash');
          const preferred = items.filter(item => !item.height || !maximum || item.height <= maximum);
          const item = (preferred.length ? preferred : items).sort((a, b) => (b.height ?? 0) - (a.height ?? 0))[0];
          if (!item) throw new Error('Flux introuvable');
          if (controller.signal.aborted) break;
          transfers.start({ ...item, title: `${snapshot.title} - ${episode.title}`, maximum,
            subtitles: media.filter(candidate => candidate.kind === 'subtitle') });
          queued++;
        } catch { if (!controller.signal.aborted) failed.push(episode.title); }
      }
    } finally {
      try { await browser.restoreSeason(snapshot); } catch { /* The browser may have left the season. */ }
      seasonRun = null;
      send('batch', { queued, failed, cancelled: controller.signal.aborted });
    }
  }

  const handlers = {
    browse(action, text) {
      if (action === 'go') {
        variants.clear();
        return browser.navigate(safeText(text, 4096));
      }
      if (['back', 'forward', 'reload', 'scan'].includes(action)) return browser[action]();
      if (action === 'state') return { state: browser.getState(), media: browser.getMedia() };
      if (action === 'ads') {
        state.adBlocking = Boolean(text);
        browser.setAdBlocking(state.adBlocking);
        save();
      }
      if (action === 'siteAds') return browser.setSiteBlocked(Boolean(text));
    },
    viewport(bounds) {
      if (!bounds || !['x', 'y', 'width', 'height'].every(key => Number.isSafeInteger(bounds[key]) && bounds[key] >= 0)) {
        if (browserShown) { browserShown = false; browser.setVisible(false); }
        return;
      }
      const [width, height] = win.getContentSize();
      browser.setBounds({ x: Math.min(bounds.x, width), y: Math.min(bounds.y, height),
        width: Math.max(0, Math.min(bounds.width, width - bounds.x)),
        height: Math.max(0, Math.min(bounds.height, height - bounds.y)) });
      if (!browserShown) { browserShown = true; browser.setVisible(true); }
    },
    async search(query, language) {
      const request = ++searchNumber;
      const result = await search(safeText(query, 200), safeText(language, 32));
      if (request === searchNumber) currentSearch = result.films;
      return result;
    },
    choices,
    download(url) {
      const item = candidate(url);
      if (item.alternateAudio) {
        item.url = item.masterUrl;
        item.maximum = item.height;
      }
      return transfers.start(item);
    },
    season(action, data) {
      if (action === 'list') return browser.seasonEpisodes().then(value => season = value);
      if (action === 'cancel') seasonRun?.abort();
      if (action === 'start' && data) void runSeason(data.indices, data.maximum);
    },
    jobs(action, id) {
      if (action === 'list') return transfers.jobs();
      if (['pause', 'resume', 'cancel'].includes(action)) return transfers[action](safeText(id, 500));
    },
    async library(action, id, folder) {
      if (action === 'list') {
        const contents = await transfers.list(id || undefined);
        const root = id ? await transfers.list() : contents;
        const folders = [...new Map([...root.folders, ...contents.folders].map(item => [item.id, item])).values()];
        if (id && !folders.some(item => item.id === id)) folders.push({ id, title: id });
        return { folders, videos: contents.videos.map(video => ({ ...video, history: history.get(video.id) })) };
      }
      if (action === 'mkdir') return transfers.mkdir(safeText(id, 120));
      if (action === 'remove') {
        await transfers.remove(safeText(id, 500));
        history.delete(id);
        save();
      }
      if (action === 'move') {
        const moved = await transfers.move(safeText(id, 500), safeText(folder, 120));
        if (typeof moved === 'string' && history.has(id)) {
          history.set(moved, history.get(id));
          history.delete(id);
          save();
        }
      }
      if (action === 'watched' || action === 'reset') {
        await transfers.resolve(safeText(id, 500));
        if (action === 'watched') history.set(id, { watched: true });
        else history.delete(id);
        save();
      }
      if (action === 'openFolder') {
        await transfers.list();
        const error = await shell.openPath(directory);
        if (error) throw new Error(error);
      }
    },
    async playback(action, value) {
      if (action === 'close') { playingId = null; player.close(); }
      if (action === 'online') {
        const video = candidate(value);
        if (video.kind === 'dash') throw new Error('Ce flux DASH peut être téléchargé pour une lecture locale.');
        playingId = null;
        if (video.alternateAudio) video.url = video.masterUrl;
        return { ...player.open(video, video.subtitles), height: video.height };
      }
      if (action === 'local') {
        const id = safeText(value, 500);
        const folder = id.includes('/') ? id.slice(0, id.lastIndexOf('/')) : undefined;
        const { videos } = await transfers.list(folder);
        const item = videos.find(video => video.id === id);
        if (!item) throw new Error('Vidéo introuvable.');
        const file = await transfers.resolve(id);
        const tracks = await Promise.all(item.subtitles.map(async subtitle => ({
          title: subtitle.title, file: await transfers.resolve(subtitle.id),
        })));
        playingId = id;
        return { ...player.open({ file, title: item.title, kind: 'video' }, tracks), history: history.get(id) };
      }
      if (action === 'progress' && playingId) {
        const { position, duration, ended } = value;
        if (!Number.isFinite(position) || !Number.isFinite(duration) || position < 0 || duration <= 0) return;
        history.set(playingId, { position, duration, watched: ended === true || position / duration >= 0.96 });
        save();
      }
    },
  };

  for (const [name, handler] of Object.entries(handlers)) {
    ipcMain.handle(`clideo:${name}`, (event, ...args) => {
      if (event.sender !== win.webContents || event.senderFrame?.url !== uiUrl || event.senderFrame.parent) {
        throw new Error('Commande refusée.');
      }
      return handler(...args);
    });
  }
  win.on('closed', () => {
    tray?.destroy();
    seasonRun?.abort();
    player.close();
    protocol.unhandle(scheme);
    browser.destroy();
    for (const name of Object.keys(handlers)) ipcMain.removeHandler(`clideo:${name}`);
  });
  browser.setVisible(false);
  void win.loadFile(uiPath);
}

if (!app.requestSingleInstanceLock()) app.quit();
else {
  app.on('second-instance', () => {
    const win = BrowserWindow.getAllWindows()[0];
    if (win?.isMinimized()) win.restore();
    win?.show();
    win?.focus();
  });
  app.whenReady().then(createWindow);
  app.on('window-all-closed', () => app.quit());
}
