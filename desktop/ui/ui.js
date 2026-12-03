'use strict';

const api = window.clideo;
const $ = id => document.getElementById(id);
const video = $('video');
const tabs = [...document.querySelectorAll('[data-tab]')];
const viewport = $('viewport');
let currentTab = 'browser';
let previousTab = 'browser';
let browserState = {};
let media = [];
let jobs = [];
let videos = [];
let folder = '';
let folders = [];
let hls;
let lastPosition = 0;
let searchVersion = 0;
let refreshVersion = 0;
let toastTimer;
let resolveModal;
const selection = new Set();
const activeJobs = new Set(['queued', 'downloading', 'paused']);
const languages = new Intl.DisplayNames(['fr'], { type: 'language' });

function node(tag, text, className) {
  const element = document.createElement(tag);
  if (text) element.textContent = text;
  if (className) element.className = className;
  return element;
}

function button(text, callback, className) {
  const element = node('button', text, className);
  element.type = 'button';
  element.addEventListener('click', () => handle(callback));
  return element;
}

function notice(message) {
  const toast = $('toast');
  toast.textContent = message;
  toast.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { toast.hidden = true; }, 4800);
}

function handle(action) {
  Promise.resolve().then(action).catch(error => notice(error.message.replace(/^Error invoking remote method '[^']+': Error: /, '')));
}

function bytes(value) {
  if (!Number.isFinite(value) || value <= 0) return '';
  const index = Math.min(3, Math.floor(Math.log(value) / Math.log(1024)));
  return `${(value / 1024 ** index).toLocaleString('fr', { maximumFractionDigits: 1 })} ${['o', 'Kio', 'Mio', 'Gio'][index]}`;
}

function metadata(values) { return values.filter(Boolean).join(' · '); }

function row(title, detail, actions, progress) {
  const info = node('div');
  info.append(node('h2', title), node('p', detail, 'meta'));
  if (progress) info.append(progress);
  const controls = node('div', null, 'actions');
  controls.append(...actions);
  const element = node('article', null, 'row');
  element.append(info, controls);
  return element;
}

function bar(value, max) {
  const progress = node('progress');
  if (max > 0) { progress.max = max; progress.value = value || 0; }
  return progress;
}

function updateViewport() {
  const visible = currentTab === 'browser' && Boolean(browserState.url && browserState.url !== 'about:blank') && !$('modal').open;
  const bounds = viewport.getBoundingClientRect();
  const box = visible ? { x: Math.round(bounds.x + 1), y: Math.round(bounds.y + 1),
    width: Math.max(0, Math.floor(bounds.width - 2)), height: Math.max(0, Math.floor(bounds.height - 2)) } : null;
  handle(() => api.viewport(box));
}

function showTab(next) {
  if (currentTab === 'player' && next !== 'player') stopPlayer();
  currentTab = next;
  document.querySelectorAll('.page').forEach(section => { section.hidden = section.id !== next; });
  tabs.forEach(tab => {
    if (tab.dataset.tab === next) tab.setAttribute('aria-current', 'page');
    else tab.removeAttribute('aria-current');
  });
  updateViewport();
  if (next === 'library') handle(refreshLibrary);
  if (next === 'search') $('query').focus();
}

function modal(title, content, confirm = 'Valider') {
  const dialog = $('modal');
  if (dialog.open) return Promise.resolve(false);
  $('modal-title').textContent = title;
  $('modal-body').replaceChildren(...content);
  $('modal-confirm').textContent = confirm;
  dialog.showModal();
  updateViewport();
  return new Promise(resolve => { resolveModal = resolve; });
}

function closeModal(confirmed = false) {
  const dialog = $('modal');
  if (!dialog.open) return;
  const resolve = resolveModal;
  resolveModal = null;
  dialog.close();
  updateViewport();
  resolve?.(confirmed);
}

function updateBrowser(value) {
  browserState = value;
  if (document.activeElement !== $('address') && value.url !== 'about:blank') $('address').value = value.url || '';
  $('back').disabled = !value.canGoBack;
  $('forward').disabled = !value.canGoForward;
  $('reload').disabled = !value.url || value.url === 'about:blank';
  $('ads').checked = value.adBlocking !== false;
  $('site-ads').hidden = !value.adBlocking || !/^https?:/.test(value.url ?? '');
  $('site-ads').textContent = value.siteAllowed ? 'Bloquer sur ce site' : 'Autoriser ce site';
  $('browser-empty').textContent = value.loading ? 'Chargement…' : 'Saisis une adresse ou des mots-clés.';
  $('episodes').hidden = !/^https:\/\/(?:www\.)?anime-sama\.to\/catalogue\//i.test(value.url ?? '');
  updateMedia(media);
  updateViewport();
}

function updateMedia(items) {
  media = items;
  const playable = items.filter(item => item.kind !== 'subtitle');
  $('detection-status').textContent = metadata([
    playable.length ? `${playable.length} flux` : 'Aucun flux pour le moment.',
    browserState.blocked ? `${browserState.blocked} bloquées` : '',
  ]);
  $('media').replaceChildren(...playable.map(item => {
    const format = item.kind === 'hls' ? 'HLS' : item.kind === 'dash' ? 'DASH' : 'Vidéo';
    const host = new URL(item.url).hostname;
    const element = button(metadata([format, item.height && `${item.height}p`, host]), () => showMedia(item), 'media-entry');
    element.title = item.title || host;
    return element;
  }));
}

async function queue(url) {
  await api.download(url);
  notice('Vidéo ajoutée aux transferts.');
}

async function showMedia(item) {
  const qualities = await api.choices(item.url);
  const select = node('select');
  select.add(new Option('Qualité automatique', item.url));
  for (const quality of qualities) select.add(new Option(`${quality.height}p`, quality.url));
  const title = item.title || 'Flux vidéo';
  const text = node('p', metadata([item.height && `${item.height}p`, new URL(item.url).hostname]), 'muted');
  const options = [text];
  if (qualities.length) options.push(select);
  if (item.kind !== 'dash') options.push(button('Visionner la vidéo', () => {
    closeModal();
    return openPlayer('online', select.value);
  }));
  if (await modal(title, options, 'Télécharger la vidéo')) await queue(select.value);
}

async function startSeason() {
  const season = await api.season('list');
  if (!season?.episodes.length) return notice('Aucune liste d’épisodes reconnue sur cette page.');
  const max = node('select');
  for (const height of [0, 1080, 720, 480, 360]) max.add(new Option(height ? `${height}p maximum` : 'Toutes les résolutions', height));
  const inputs = [];
  const entries = season.episodes.map(episode => {
    const label = node('label');
    const check = node('input');
    check.type = 'checkbox';
    check.value = episode.index;
    check.checked = episode.index === season.selectedIndex;
    inputs.push(check);
    label.append(check, document.createTextNode(episode.title));
    return label;
  });
  const all = button('Tout sélectionner', () => inputs.forEach(input => { input.checked = true; }));
  if (await modal(season.title || 'Épisodes', [max, all, ...entries], 'Lancer la détection')) {
    await api.season('start', { indices: inputs.filter(input => input.checked).map(input => Number(input.value)), maximum: Number(max.value) });
  }
}

function updateBatch(state) {
  $('batch-status').hidden = false;
  $('cancel-batch').hidden = !state.current;
  $('episodes').disabled = Boolean(state.current);
  $('batch-status').textContent = state.current ? `Détection ${state.index}/${state.total} · ${state.current}`
    : metadata([state.cancelled ? 'Détection arrêtée' : 'Détection terminée', `${state.queued} ajoutés`,
      state.failed.length ? `Introuvables : ${state.failed.join(', ')}` : '']);
}

async function searchTitles() {
  const version = ++searchVersion;
  const query = $('query').value.trim();
  if (!query) return;
  $('search-status').textContent = 'Recherche des fichiers et vérification de leur accès…';
  $('netflix').hidden = false;
  $('results').replaceChildren();
  try {
    const { films, unavailable } = await api.search(query, $('language').value);
    if (version !== searchVersion) return;
    $('search-status').textContent = metadata([
      films.length ? `${films.length} fichier${films.length === 1 ? '' : 's'} vérifié${films.length === 1 ? '' : 's'}` : 'Aucun fichier téléchargeable vérifié pour ce titre.',
      unavailable ? 'Certaines sources n’ont pas répondu.' : '',
    ]);
    $('results').replaceChildren(...films.map(item => {
      let audio = 'Audio inconnu';
      if (item.audio === 'zxx') audio = 'Sans dialogue';
      else if (/^[a-z]{2,3}$/i.test(item.audio ?? '')) audio = languages.of(item.audio);
      return row(item.title, metadata([item.year, item.minutes && `${item.minutes} min`, audio, item.height && `${item.height}p`,
        bytes(item.bytes), item.provider]), [button('Visionner', () => openPlayer('online', item.file)),
        button('Télécharger', () => queue(item.file), 'primary')]);
    }));
  } catch (error) {
    if (version === searchVersion) $('search-status').textContent = 'La recherche a échoué.';
    throw error;
  }
}

function updateJobs(value) {
  const wasComplete = jobs.filter(job => job.status === 'complete').length;
  jobs = value;
  const count = jobs.filter(job => activeJobs.has(job.status)).length;
  $('job-count').textContent = count || '';
  if (!jobs.length) $('transfers').replaceChildren(node('p', 'Aucun transfert.', 'empty'));
  else $('transfers').replaceChildren(...jobs.map(job => {
    const labels = { queued: 'En attente', downloading: 'Téléchargement', paused: 'En pause',
      complete: 'Terminé', failed: 'Échec', cancelled: 'Annulé' };
    const controls = [];
    if (['queued', 'downloading'].includes(job.status)) controls.push(button('Pause', () => api.jobs('pause', job.id)));
    if (job.status === 'paused') controls.push(button('Reprendre', () => api.jobs('resume', job.id)));
    if (activeJobs.has(job.status)) controls.push(button('Annuler', () => api.jobs('cancel', job.id)));
    if (job.status === 'complete') controls.push(button('Bibliothèque', () => showTab('library')));
    const size = job.total ? `${bytes(job.received) || '0 o'} / ${bytes(job.total)}` : bytes(job.received);
    return row(job.title, metadata([labels[job.status], size, job.error]), controls,
      job.status === 'downloading' || job.total > 0 ? bar(job.received, job.total) : null);
  }));
  if (currentTab === 'library' && jobs.filter(job => job.status === 'complete').length !== wasComplete) handle(refreshLibrary);
}

function selectionButtons() {
  $('bulk-move').disabled = !selection.size;
  $('bulk-remove').disabled = !selection.size;
  $('select-all').textContent = videos.length && selection.size === videos.length ? 'Tout désélectionner' : 'Tout sélectionner';
  $('select-all').disabled = !videos.length;
}

function renderLibrary() {
  $('files').replaceChildren(...videos.map(item => {
    const details = metadata([bytes(item.size), item.subtitles.length && `${item.subtitles.length} sous-titre(s)`,
      item.history?.watched ? 'Vu' : item.history?.position ? 'En cours' : '']);
    const check = node('input');
    check.type = 'checkbox';
    check.checked = selection.has(item.id);
    check.setAttribute('aria-label', `Sélectionner ${item.title}`);
    check.addEventListener('change', () => {
      if (check.checked) selection.add(item.id);
      else selection.delete(item.id);
      selectionButtons();
    });
    return row(item.title, details, [check, button('Lire', () => openPlayer('local', item.id)),
      button('⋯', () => fileMenu(item))], item.history?.duration > 0 ? bar(item.history.position, item.history.duration) : null);
  }));
  selectionButtons();
}

async function refreshLibrary() {
  const version = ++refreshVersion;
  const current = folder;
  const result = await api.library('list', current);
  if (version !== refreshVersion) return;
  folders = result.folders;
  videos = result.videos;
  for (const id of selection) if (!videos.some(item => item.id === id)) selection.delete(id);
  $('folder').replaceChildren(new Option('Bibliothèque', ''), ...folders.map(item => new Option(item.title, item.id)));
  $('folder').value = current;
  $('library-status').textContent = videos.length ? '' : 'Aucune vidéo dans ce dossier.';
  renderLibrary();
}

async function fileMenu(item) {
  const options = [
    button('Déplacer', () => { closeModal(); return moveFiles([item.id]); }),
    button('Supprimer', () => { closeModal(); return removeFiles([item.id]); }),
    button(item.history?.watched ? 'Réinitialiser la progression' : 'Marquer comme vu', async () => {
      closeModal();
      await api.library(item.history?.watched ? 'reset' : 'watched', item.id);
      await refreshLibrary();
    }),
  ];
  if (item.history?.position && !item.history.watched) options.push(button('Réinitialiser la progression', async () => {
    closeModal();
    await api.library('reset', item.id);
    await refreshLibrary();
  }));
  await modal(item.title, options, 'Fermer');
}

async function addFolder() {
  const input = node('input');
  input.placeholder = 'Nom du dossier';
  input.maxLength = 100;
  input.required = true;
  if (await modal('Nouveau dossier', [input], 'Créer')) {
    await api.library('mkdir', input.value.trim());
    await refreshLibrary();
  }
}

async function moveFiles(ids) {
  const select = node('select');
  const destinations = [new Option('Bibliothèque', ''), ...folders.map(item => new Option(item.title, item.id))];
  select.replaceChildren(...destinations.filter(item => item.value !== folder));
  if (!select.options.length) return notice('Crée d’abord un dossier de destination.');
  if (!(await modal('Déplacer les vidéos', [select], 'Déplacer'))) return;
  try { for (const id of ids) await api.library('move', id, select.value); }
  finally { await refreshLibrary(); }
}

async function removeFiles(ids) {
  const text = node('p', `${ids.length} vidéo(s) et leurs sous-titres seront supprimés de ce PC.`);
  if (!(await modal('Supprimer les vidéos ?', [text], 'Supprimer'))) return;
  try { for (const id of ids) await api.library('remove', id); }
  finally { await refreshLibrary(); }
}

function progress(ended = false) {
  if (currentTab === 'player' && Number.isFinite(video.duration)) {
    const snapshot = { position: video.currentTime, duration: video.duration, ended };
    handle(() => api.playback('progress', snapshot));
    lastPosition = Date.now();
  }
}

function stopPlayer() {
  progress();
  hls?.destroy();
  hls = null;
  video.pause();
  video.removeAttribute('src');
  video.replaceChildren();
  video.load();
  handle(() => api.playback('close'));
}

async function openPlayer(action, id) {
  const item = await api.playback(action, id);
  previousTab = currentTab;
  showTab('player');
  $('player-title').textContent = item.title || 'Lecteur';
  $('playback-status').textContent = 'Chargement…';
  $('speed').value = '1';
  video.playbackRate = 1;
  lastPosition = Date.now();
  for (const caption of item.tracks) {
    const track = node('track');
    track.kind = 'subtitles';
    track.label = caption.title || 'Sous-titres';
    track.src = caption.url;
    video.append(track);
  }
  video.addEventListener('loadedmetadata', () => {
    if (item.history?.position && !item.history.watched && item.history.position < video.duration) video.currentTime = item.history.position;
    $('playback-status').textContent = '';
    void video.play().catch(() => {});
  }, { once: true });
  if (item.kind === 'hls' && window.Hls?.isSupported()) {
    hls = new window.Hls({ enableWorker: false, maxBufferLength: 30, maxMaxBufferLength: 60, maxBufferSize: 48 * 1024 * 1024 });
    hls.on(window.Hls.Events.MANIFEST_PARSED, () => {
      const level = hls.levels.findIndex(quality => quality.height === item.height);
      if (level >= 0) hls.currentLevel = level;
    });
    hls.on(window.Hls.Events.ERROR, (_event, data) => {
      if (data.fatal) $('playback-status').textContent = 'Impossible de lire ce flux HLS.';
    });
    hls.loadSource(item.url);
    hls.attachMedia(video);
  } else video.src = item.url;
}

function onClick(id, callback) { $(id).addEventListener('click', () => handle(callback)); }
function submit(id, callback) {
  $(id).addEventListener('submit', event => { event.preventDefault(); handle(callback); });
}

tabs.forEach(tab => tab.addEventListener('click', () => showTab(tab.dataset.tab)));
$('modal-form').addEventListener('submit', event => {
  event.preventDefault();
  closeModal(event.submitter?.value === 'confirm');
});
$('modal').addEventListener('cancel', event => {
  event.preventDefault();
  closeModal();
});
new ResizeObserver(updateViewport).observe(viewport);
window.addEventListener('resize', updateViewport);
submit('address-form', async () => {
  $('address').blur();
  await api.browse('go', $('address').value);
});
submit('search-form', searchTitles);
for (const action of ['back', 'forward', 'reload', 'scan']) onClick(action, () => api.browse(action));
$('ads').addEventListener('change', () => handle(() => api.browse('ads', $('ads').checked)));
onClick('site-ads', () => api.browse('siteAds', Boolean(browserState.siteAllowed)));
onClick('episodes', startSeason);
onClick('cancel-batch', () => api.season('cancel'));
onClick('netflix', () => {
  showTab('browser');
  return api.browse('go', `https://www.netflix.com/search?q=${encodeURIComponent($('query').value.trim())}`);
});
onClick('open-folder', () => api.library('openFolder'));
onClick('new-folder', addFolder);
onClick('select-all', () => {
  if (selection.size === videos.length) selection.clear();
  else for (const item of videos) selection.add(item.id);
  renderLibrary();
});
onClick('bulk-move', () => moveFiles([...selection]));
onClick('bulk-remove', () => removeFiles([...selection]));
$('folder').addEventListener('change', () => {
  folder = $('folder').value;
  selection.clear();
  handle(refreshLibrary);
});
onClick('close-player', () => showTab(previousTab));
onClick('rewind', () => { video.currentTime = Math.max(0, video.currentTime - 5); });
onClick('advance', () => { video.currentTime = Math.min(video.duration || 0, video.currentTime + 5); });
onClick('fullscreen', () => video.requestFullscreen());
$('speed').addEventListener('change', () => { video.playbackRate = Number($('speed').value); });
video.addEventListener('timeupdate', () => { if (Date.now() - lastPosition > 5000) progress(); });
video.addEventListener('pause', () => progress());
video.addEventListener('ended', () => progress(true));
video.addEventListener('waiting', () => { $('playback-status').textContent = 'Mise en mémoire tampon…'; });
video.addEventListener('playing', () => { $('playback-status').textContent = ''; });
video.addEventListener('error', () => { if (currentTab === 'player') $('playback-status').textContent = 'Impossible de lire cette vidéo.'; });
video.addEventListener('dblclick', event => {
  if (!Number.isFinite(video.duration)) return;
  const direction = event.offsetX < video.clientWidth / 2 ? -1 : 1;
  video.currentTime = Math.min(video.duration, Math.max(0, video.currentTime + direction * 5));
});
api.on('browser', updateBrowser);
api.on('media', updateMedia);
api.on('jobs', updateJobs);
api.on('batch', updateBatch);
handle(async () => {
  const initial = await api.browse('state');
  updateBrowser(initial.state);
  updateMedia(initial.media);
  updateJobs(await api.jobs('list'));
});
