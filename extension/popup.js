'use strict';

const DEFAULT_BACKEND = 'http://127.0.0.1:8765';
const MAX_ANALYZED = 12;

const $ = (id) => document.getElementById(id);

const state = {
  backend: DEFAULT_BACKEND,
  tab: null,
  /** entrées affichées : { stream: {url, headers}, analysis } */
  entries: [],
  current: null,
  lastBytes: new Map(), // id -> { bytes, time } pour calculer la vitesse
  speeds: new Map(),
};

// ------------------------------------------------------------------ utilitaires

function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);
}

const langNames = (() => {
  try { return new Intl.DisplayNames(['fr'], { type: 'language' }); } catch { return null; }
})();

function langName(code) {
  if (!code) return '';
  try { return langNames?.of(code) || code; } catch { return code; }
}

function fmtDuration(sec) {
  if (sec == null) return '—';
  const s = Math.round(sec);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = s % 60;
  return h ? `${h} h ${String(m).padStart(2, '0')} min` : `${m} min ${String(r).padStart(2, '0')} s`;
}

function fmtBytes(b) {
  if (!b) return '0 o';
  const units = ['o', 'Ko', 'Mo', 'Go'];
  let i = 0;
  while (b >= 1024 && i < units.length - 1) { b /= 1024; i++; }
  return `${b.toFixed(i >= 2 ? 1 : 0)} ${units[i]}`;
}

function fmtBitrate(bps) {
  if (!bps) return '';
  return bps >= 1e6 ? `${(bps / 1e6).toFixed(1)} Mb/s` : `${Math.round(bps / 1e3)} kb/s`;
}

function host(url) {
  try { return new URL(url).hostname; } catch { return ''; }
}

function variantLabel(v) {
  if (!v.height && !v.bandwidth) return 'Qualité unique';
  const parts = [];
  parts.push(v.height ? `${v.height}p` : 'Résolution inconnue');
  if (v.width && v.height) parts[0] += ` (${v.width}×${v.height})`;
  if (v.frameRate && v.frameRate > 30.5) parts.push(`${Math.round(v.frameRate)} fps`);
  const br = fmtBitrate(v.averageBandwidth || v.bandwidth);
  if (br) parts.push(br);
  const codecs = codecLabel(v.codecs);
  if (codecs) parts.push(codecs);
  return parts.join(' · ');
}

const CODEC_NAMES = {
  avc1: 'H.264', avc3: 'H.264', hvc1: 'H.265', hev1: 'H.265', av01: 'AV1', vp09: 'VP9', vp9: 'VP9',
  mp4a: 'AAC', 'ac-3': 'AC-3', 'ec-3': 'E-AC-3', opus: 'Opus', flac: 'FLAC',
  // noms donnés par ffmpeg (fichiers directs)
  hevc: 'H.265', h264: 'H.264', av1: 'AV1', aac: 'AAC', ac3: 'AC-3', eac3: 'E-AC-3', mp3: 'MP3', dts: 'DTS', truehd: 'TrueHD',
};

function codecLabel(codecs) {
  if (!codecs) return '';
  const names = codecs.split(',').map((c) => c.trim().split('.')[0].toLowerCase()).map((c) => CODEC_NAMES[c] || c);
  return [...new Set(names)].join(' + ');
}

function trackLabel(t) {
  const name = t.name || langName(t.language) || 'Piste';
  const extra = [];
  if (t.language && t.name && !t.name.toLowerCase().includes(t.language.toLowerCase())) extra.push(langName(t.language));
  if (t.channels) extra.push(`${t.channels.split('/')[0]} canaux`);
  if (!t.url) extra.push('intégrée');
  return extra.length ? `${name} (${extra.join(', ')})` : name;
}

function cleanTitle(title) {
  return (title || 'video')
    .replace(/\s*[-|–]\s*(neocine|streaming|regarder|voir).*$/i, '')
    .replace(/[\\/:*?"<>|]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim() || 'video';
}

function showError(msg) {
  const el = $('error');
  el.textContent = msg || '';
  el.classList.toggle('hidden', !msg);
}

// ------------------------------------------------------------------ backend

async function api(path, options = {}) {
  const res = await fetch(state.backend + path, {
    ...options,
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
  });
  if (!res.ok) {
    let message = `HTTP ${res.status}`;
    try { message = (await res.json()).error || message; } catch { /* corps vide */ }
    throw new Error(message);
  }
  return res.status === 204 ? null : res.json();
}

async function checkHealth() {
  const line = $('backend-status');
  const text = line.querySelector('.text');
  line.className = 'status-line';
  try {
    const h = await api('/api/health');
    if (h.ffmpeg) {
      line.classList.add('ok');
      text.textContent = `Backend connecté · ${h.ffmpeg.replace(/ Copyright.*/, '')}`;
    } else {
      line.classList.add('warn');
      text.textContent = 'Backend connecté, mais ffmpeg est introuvable';
    }
    text.title = `Sortie : ${h.outputDir}`;
    return true;
  } catch {
    line.classList.add('ko');
    text.textContent = `Backend injoignable (${state.backend}) — lancez-le avec mvn spring-boot:run`;
    return false;
  }
}

// ------------------------------------------------------------------ analyse des flux

async function loadStreams() {
  showError('');
  $('video').classList.add('hidden');
  const streams = await chrome.runtime.sendMessage({ type: 'getStreams', tabId: state.tab.id }) || [];
  const select = $('stream-select');
  select.innerHTML = '';

  if (!streams.length) {
    $('streams-empty').classList.remove('hidden');
    select.classList.add('hidden');
    return;
  }
  $('streams-empty').classList.add('hidden');
  $('analyze-loading').classList.remove('hidden');

  // Les plus récents d'abord
  const candidates = [...streams].sort((a, b) => b.time - a.time).slice(0, MAX_ANALYZED);
  const results = await Promise.all(candidates.map(async (stream) => {
    try {
      return { stream, analysis: await api('/api/analyze', { method: 'POST', body: JSON.stringify({ url: stream.url, headers: stream.headers }) }) };
    } catch (e) {
      return { stream, error: e.message };
    }
  }));
  $('analyze-loading').classList.add('hidden');

  // On masque les sous-playlists déjà référencées par une playlist master
  const children = new Set();
  for (const r of results) {
    if (r.analysis?.type === 'MASTER') {
      r.analysis.variants.forEach((v) => children.add(v.url));
      r.analysis.audioTracks.forEach((t) => t.url && children.add(t.url));
      r.analysis.subtitles.forEach((t) => t.url && children.add(t.url));
    }
  }
  const ok = results.filter((r) => r.analysis && !children.has(r.stream.url));
  const rank = (r) => (r.analysis.type === 'MEDIA' ? 1 : 0);
  ok.sort((a, b) => rank(a) - rank(b));

  if (!ok.length) {
    select.classList.add('hidden');
    const firstError = results.find((r) => r.error)?.error;
    showError(firstError ? `Analyse impossible : ${firstError}` : 'Aucun flux exploitable.');
    return;
  }

  state.entries = ok;
  ok.forEach((entry, i) => select.add(new Option(entryLabel(entry), String(i))));
  select.classList.toggle('hidden', ok.length < 2);
  selectEntry(ok[0]);
}

function entryLabel(entry) {
  const a = entry.analysis;
  const best = a.variants[0];
  let desc;
  if (a.type === 'MASTER') {
    desc = `${a.variants.length} qualité(s)${best?.height ? ` · max ${best.height}p` : ''}${a.audioTracks.length > 1 ? ` · ${a.audioTracks.length} pistes audio` : ''}`;
  } else if (a.type === 'DIRECT') {
    desc = `fichier vidéo${best?.height ? ` ${best.height}p` : ''}${a.sizeBytes ? ` · ${fmtBytes(a.sizeBytes)}` : ''}`;
  } else {
    desc = 'qualité unique';
  }
  return `${host(entry.stream.url)} — ${desc} · ${fmtDuration(a.durationSeconds)}`;
}

async function analyzeManual() {
  const url = $('manual-url').value.trim();
  if (!url) return;
  showError('');
  $('analyze-loading').classList.remove('hidden');
  try {
    const headers = state.tab?.url?.startsWith('http') ? { referer: state.tab.url } : {};
    const analysis = await api('/api/analyze', { method: 'POST', body: JSON.stringify({ url, headers }) });
    const entry = { stream: { url, headers }, analysis };
    state.entries.unshift(entry);
    const select = $('stream-select');
    select.innerHTML = '';
    state.entries.forEach((e, i) => select.add(new Option(entryLabel(e), String(i))));
    select.classList.toggle('hidden', state.entries.length < 2);
    select.value = '0';
    $('streams-empty').classList.add('hidden');
    selectEntry(entry);
  } catch (e) {
    showError(`Analyse impossible : ${e.message}`);
  } finally {
    $('analyze-loading').classList.add('hidden');
  }
}

function selectEntry(entry) {
  state.current = entry;
  const a = entry.analysis;
  $('video').classList.remove('hidden');

  // Alertes
  const alerts = [];
  if (a.drm) alerts.push(['ko', `Flux protégé par DRM (${esc(a.encryption)}) : téléchargement impossible.`]);
  if (a.live) alerts.push(['warn', 'Flux en direct : seuls les contenus à la demande (VOD) sont supportés.']);
  if (a.type === 'DIRECT' && !a.rangeSupported) {
    alerts.push(['warn', 'Le serveur refuse les requêtes partielles : téléchargement en un seul flux (plus lent).']);
  }
  $('alerts').innerHTML = alerts.map(([cls, msg]) => `<div class="alert ${cls}">${msg}</div>`).join('');

  // Infos
  const best = a.variants[0] || {};
  const direct = a.type === 'DIRECT';
  const audioNames = [...new Set(a.audioTracks.map((t) => (t.language ? langName(t.language) : t.name) || t.channels || '?'))];
  const rows = [
    ['Source', host(a.url)],
    ['Durée', fmtDuration(a.durationSeconds)],
    ['Qualité max', best.height ? `${best.width}×${best.height}` : '—'],
    direct ? ['Taille', a.sizeBytes ? fmtBytes(a.sizeBytes) : '—'] : ['Segments', a.segmentCount ?? '—'],
    ['Format', direct ? `Fichier direct${codecLabel(best.codecs) ? ` · ${codecLabel(best.codecs)}` : ''}` : a.fmp4 ? 'fMP4 (CMAF)' : 'MPEG-TS'],
    ['Chiffrement', a.encryption || '—'],
    ['Audio', audioNames.length ? audioNames.join(', ') : 'intégré à la vidéo'],
  ];
  if (a.subtitles.length) rows.push(['Sous-titres', [...new Set(a.subtitles.map((t) => langName(t.language) || t.name))].join(', ')]);
  $('info').innerHTML = rows.map(([k, v]) => `<dt>${esc(k)}</dt><dd title="${esc(v)}">${esc(v)}</dd>`).join('');

  // Qualités
  const quality = $('quality');
  quality.innerHTML = '';
  a.variants.forEach((v, i) => quality.add(new Option(variantLabel(v), String(i))));
  quality.disabled = a.variants.length < 2;

  renderTracks();
  $('filename').value = cleanTitle(state.tab?.title);
  $('download').disabled = a.drm || a.live;
}

function renderTracks() {
  const a = state.current.analysis;
  const variant = a.variants[Number($('quality').value) || 0];

  // Pistes audio du groupe de la qualité choisie
  const audio = $('audio');
  audio.innerHTML = '';
  if (a.type === 'DIRECT') {
    // Fichier direct : le remux garde toutes les pistes audio du fichier
    const n = a.audioTracks.length;
    audio.add(new Option(n > 1 ? `Toutes les pistes conservées (${n})` : 'Piste intégrée à la vidéo', ''));
    audio.disabled = true;
    $('subtitles').innerHTML = '';
    $('subtitles-label').classList.add('hidden');
    return;
  }
  let tracks = a.audioTracks.filter((t) => !variant.audioGroup || t.groupId === variant.audioGroup);
  const seen = new Set();
  tracks = tracks.filter((t) => { const k = t.url || `muxed:${t.name}`; if (seen.has(k)) return false; seen.add(k); return true; });

  if (!tracks.length) {
    audio.add(new Option('Piste intégrée à la vidéo', ''));
  } else {
    tracks.forEach((t) => audio.add(new Option(trackLabel(t), t.url || '')));
    // Préférence : français, sinon la piste par défaut
    const preferred = tracks.find((t) => /^fr/i.test(t.language || '') || /fran|vf/i.test(t.name || ''))
      || tracks.find((t) => t.defaultTrack);
    if (preferred) audio.value = preferred.url || '';
  }
  audio.disabled = audio.options.length < 2;

  // Sous-titres
  const subs = $('subtitles');
  subs.innerHTML = '';
  subs.add(new Option('Aucun', ''));
  a.subtitles
    .filter((t) => !variant.subtitlesGroup || t.groupId === variant.subtitlesGroup)
    .forEach((t) => {
      const opt = new Option(trackLabel(t), t.url);
      opt.dataset.lang = t.language || '';
      subs.add(opt);
    });
  $('subtitles-label').classList.toggle('hidden', subs.options.length < 2);
}

async function startDownload() {
  const { stream, analysis } = state.current;
  const variant = analysis.variants[Number($('quality').value) || 0];
  const subOpt = $('subtitles').selectedOptions[0];
  const body = {
    title: $('filename').value.trim() || 'video',
    pageUrl: state.tab?.url,
    videoUrl: variant.url,
    audioUrl: $('audio').value || null,
    subtitleUrl: $('subtitles').value || null,
    subtitleLanguage: subOpt?.dataset.lang || null,
    headers: stream.headers || {},
    container: $('container').value,
    type: analysis.type === 'DIRECT' ? 'DIRECT' : 'HLS',
  };
  const btn = $('download');
  btn.disabled = true;
  showError('');
  try {
    await api('/api/downloads', { method: 'POST', body: JSON.stringify(body) });
    btn.textContent = 'Ajouté ✓';
    setTimeout(() => { btn.textContent = 'Télécharger'; btn.disabled = false; }, 1500);
    refreshDownloads();
  } catch (e) {
    showError(`Impossible de lancer le téléchargement : ${e.message}`);
    btn.disabled = false;
  }
}

// ------------------------------------------------------------------ suivi des téléchargements

const STATUS_LABELS = {
  QUEUED: 'En attente', PREPARING: 'Préparation', DOWNLOADING: 'Téléchargement', MERGING: 'Assemblage',
  COMPLETED: 'Terminé', FAILED: 'Échec', CANCELLED: 'Annulé',
};

async function refreshDownloads() {
  let list;
  try {
    list = await api('/api/downloads');
  } catch {
    return;
  }
  const container = $('downloads');
  if (!list.length) {
    container.innerHTML = '<div class="muted small">Aucun téléchargement.</div>';
    return;
  }

  const now = Date.now();
  container.innerHTML = list.map((d) => {
    const prev = state.lastBytes.get(d.id);
    if (prev && d.status === 'DOWNLOADING' && now > prev.time) {
      const instant = ((d.bytesDownloaded - prev.bytes) * 1000) / (now - prev.time);
      const old = state.speeds.get(d.id) || instant;
      state.speeds.set(d.id, old * 0.6 + instant * 0.4);
    }
    state.lastBytes.set(d.id, { bytes: d.bytesDownloaded, time: now });

    const finished = ['COMPLETED', 'FAILED', 'CANCELLED'].includes(d.status);
    const pct = Math.round(d.progress * 100);
    const speed = d.status === 'DOWNLOADING' ? state.speeds.get(d.id) : null;
    const details = d.status === 'COMPLETED'
      ? esc(d.outputFile)
      : d.totalSegments
        ? `${d.doneSegments}/${d.totalSegments} ${d.type === 'DIRECT' ? 'morceaux' : 'segments'} · ${fmtBytes(d.bytesDownloaded)}${speed ? ` · ${fmtBytes(speed)}/s` : ''}`
        : esc(d.message || '');
    const actions = [
      !finished ? `<button class="btn small ghost" data-action="cancel" data-id="${d.id}">Annuler</button>` : '',
      d.status === 'COMPLETED' ? `<button class="btn small" data-action="reveal" data-id="${d.id}">Afficher</button>` : '',
      finished ? `<button class="btn small ghost" data-action="remove" data-id="${d.id}" title="Retirer de la liste">✕</button>` : '',
    ].join('');

    return `<div class="dl ${d.status}">
      <div class="dl-head">
        <span class="dl-title" title="${esc(d.title)}">${esc(d.title)}</span>
        <span class="dl-state ${d.status}">${STATUS_LABELS[d.status] || d.status}${!finished ? ` · ${pct} %` : ''}</span>
      </div>
      <div class="bar"><div style="width:${pct}%"></div></div>
      <div class="dl-foot"><span class="dl-details" title="${details}">${details}</span><span class="actions">${actions}</span></div>
      ${d.error ? `<div class="dl-error">${esc(d.error)}</div>` : ''}
    </div>`;
  }).join('');
}

$('downloads').addEventListener('click', async (e) => {
  const btn = e.target.closest('button[data-action]');
  if (!btn) return;
  const { action, id } = btn.dataset;
  try {
    if (action === 'cancel' || action === 'remove') await api(`/api/downloads/${id}`, { method: 'DELETE' });
    if (action === 'reveal') await api(`/api/downloads/${id}/reveal`, { method: 'POST' });
  } catch (err) {
    showError(err.message);
  }
  refreshDownloads();
});

// ------------------------------------------------------------------ initialisation

async function init() {
  const stored = await chrome.storage.local.get('backend');
  state.backend = (stored.backend || DEFAULT_BACKEND).replace(/\/+$/, '');
  $('backend-url').value = state.backend;

  [state.tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  $('page-title').textContent = state.tab?.title || 'Onglet';
  $('page-title').title = state.tab?.title || '';
  $('page-host').textContent = host(state.tab?.url || '');

  const online = await checkHealth();
  if (online) {
    await loadStreams();
    refreshDownloads();
    setInterval(refreshDownloads, 1000);
  } else {
    const streams = await chrome.runtime.sendMessage({ type: 'getStreams', tabId: state.tab.id }) || [];
    $('streams-empty').classList.toggle('hidden', streams.length > 0);
    if (streams.length) showError(`${streams.length} flux détecté(s), mais le backend est nécessaire pour les analyser.`);
  }
}

$('stream-select').addEventListener('change', (e) => selectEntry(state.entries[Number(e.target.value)]));
$('quality').addEventListener('change', renderTracks);
$('download').addEventListener('click', startDownload);
$('refresh').addEventListener('click', async () => { if (await checkHealth()) loadStreams(); });
$('manual-analyze').addEventListener('click', analyzeManual);
$('manual-url').addEventListener('keydown', (e) => { if (e.key === 'Enter') analyzeManual(); });
$('settings-toggle').addEventListener('click', () => $('settings').classList.toggle('hidden'));
$('settings-save').addEventListener('click', async () => {
  state.backend = ($('backend-url').value.trim() || DEFAULT_BACKEND).replace(/\/+$/, '');
  await chrome.storage.local.set({ backend: state.backend });
  if (await checkHealth()) { loadStreams(); refreshDownloads(); }
});
$('open-folder').addEventListener('click', () => api('/api/open-output-dir', { method: 'POST' }).catch((e) => showError(e.message)));

init().catch((e) => showError(e.message));
