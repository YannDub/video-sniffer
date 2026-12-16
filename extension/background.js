// Service worker : repère les playlists HLS et les fichiers vidéo directs (MP4, WebM…) chargés par chaque onglet
// (y compris dans les iframes des lecteurs)
// et mémorise les en-têtes envoyés (Referer, Origin, Cookie…) pour que le backend puisse rejouer les requêtes.

const M3U8_URL = /\.m3u8(?:$|[?#])/i;
const M3U8_TYPES = ['mpegurl']; // application/vnd.apple.mpegurl, application/x-mpegurl, audio/mpegurl…
// Fichiers vidéo servis tels quels (lecture progressive avec des requêtes Range, ex. 206 Partial Content)
const DIRECT_URL = /\.(mp4|m4v|mov|webm|mkv)(?:$|[?#])/i;
// En dessous, c'est sans doute un segment HLS/DASH (.mp4, .m4s, .ts) et pas un film complet
const DIRECT_MIN_SIZE = 20 * 1024 * 1024;
const KEPT_HEADERS = ['referer', 'origin', 'user-agent', 'cookie', 'authorization'];
const REQUEST_TYPES = ['xmlhttprequest', 'media', 'other'];
const MAX_STREAMS_PER_TAB = 40;

/** requestId -> en-têtes utiles, le temps que la réponse arrive */
const pendingHeaders = new Map();
/** tabId -> [{ url, headers, initiator, contentType, time }] */
const streams = new Map();

// Le service worker peut être arrêté à tout moment : on persiste dans storage.session.
const ready = chrome.storage.session.get(null).then((all) => {
  for (const [key, value] of Object.entries(all)) {
    if (key.startsWith('tab_')) streams.set(Number(key.slice(4)), value);
  }
});

function pickHeaders(requestHeaders = []) {
  const out = {};
  for (const h of requestHeaders) {
    const name = h.name.toLowerCase();
    if (KEPT_HEADERS.includes(name) && h.value) out[name] = h.value;
  }
  return out;
}

async function persist(tabId) {
  const list = streams.get(tabId);
  if (list && list.length) {
    await chrome.storage.session.set({ [`tab_${tabId}`]: list });
  } else {
    await chrome.storage.session.remove(`tab_${tabId}`);
  }
  const count = list ? list.length : 0;
  chrome.action.setBadgeText({ tabId, text: count ? String(count) : '' }).catch(() => {});
  chrome.action.setBadgeBackgroundColor({ tabId, color: '#e5484d' }).catch(() => {});
}

async function addStream(tabId, entry) {
  await ready;
  const list = streams.get(tabId) || [];
  const existing = list.find((s) => s.url === entry.url);
  if (existing) {
    existing.headers = { ...existing.headers, ...entry.headers };
    existing.time = entry.time;
  } else {
    list.push(entry);
    if (list.length > MAX_STREAMS_PER_TAB) list.shift();
  }
  streams.set(tabId, list);
  await persist(tabId);
}

async function clearTab(tabId) {
  await ready;
  streams.delete(tabId);
  await persist(tabId);
}

chrome.webRequest.onSendHeaders.addListener(
  (d) => {
    if (d.tabId < 0) return;
    pendingHeaders.set(d.requestId, pickHeaders(d.requestHeaders));
  },
  { urls: ['<all_urls>'], types: REQUEST_TYPES },
  ['requestHeaders', 'extraHeaders']
);

function header(responseHeaders, name) {
  return (responseHeaders || []).find((h) => h.name.toLowerCase() === name)?.value || '';
}

/** Taille totale du fichier : "bytes 0-1023/3844139805" ou Content-Length d'une réponse 200. */
function totalSize(d) {
  const range = header(d.responseHeaders, 'content-range').match(/\/(\d+)\s*$/);
  if (range) return Number(range[1]);
  return d.statusCode === 200 ? Number(header(d.responseHeaders, 'content-length')) || 0 : 0;
}

chrome.webRequest.onHeadersReceived.addListener(
  (d) => {
    if (d.tabId < 0 || d.statusCode >= 400) return;
    const contentType = header(d.responseHeaders, 'content-type').toLowerCase();
    const isPlaylist = M3U8_URL.test(d.url) || M3U8_TYPES.some((t) => contentType.includes(t));

    let kind = isPlaylist ? 'hls' : null;
    let size = 0;
    if (!kind && (d.statusCode === 200 || d.statusCode === 206)) {
      const isVideoType = contentType.startsWith('video/') && !contentType.includes('mp2t') && !contentType.includes('segment');
      if (DIRECT_URL.test(d.url) || isVideoType) {
        size = totalSize(d);
        if (size >= DIRECT_MIN_SIZE) kind = 'direct';
      }
    }
    if (!kind) return;

    addStream(d.tabId, {
      url: d.url,
      kind,
      size: size || null,
      headers: pendingHeaders.get(d.requestId) || {},
      initiator: d.initiator || null,
      contentType,
      time: Date.now(),
    });
  },
  { urls: ['<all_urls>'], types: REQUEST_TYPES },
  ['responseHeaders']
);

const forget = (d) => pendingHeaders.delete(d.requestId);
chrome.webRequest.onCompleted.addListener(forget, { urls: ['<all_urls>'], types: REQUEST_TYPES });
chrome.webRequest.onErrorOccurred.addListener(forget, { urls: ['<all_urls>'], types: REQUEST_TYPES });

// Nouvelle page dans l'onglet => on repart de zéro
chrome.webRequest.onBeforeRequest.addListener(
  (d) => {
    if (d.tabId >= 0) clearTab(d.tabId);
  },
  { urls: ['<all_urls>'], types: ['main_frame'] }
);

chrome.tabs.onRemoved.addListener((tabId) => clearTab(tabId));

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  (async () => {
    await ready;
    if (msg?.type === 'getStreams') {
      sendResponse(streams.get(msg.tabId) || []);
    } else if (msg?.type === 'clearStreams') {
      await clearTab(msg.tabId);
      sendResponse(true);
    } else {
      sendResponse(null);
    }
  })();
  return true; // réponse asynchrone
});
