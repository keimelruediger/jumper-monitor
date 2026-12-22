// Jumper Monitor – Service Worker: App startet auch ohne Netz (z. B. auf dem Stellplatz)
const CACHE = 'jumper-monitor-v19';
const FILES = ['./', 'index.html', 'manifest.json', 'icons/icon-192.png', 'icons/icon-512.png', 'icons/maskable-512.png', 'icons/apple-touch-icon.png','fonts/geist-latin-400-normal.woff2','fonts/geist-latin-500-normal.woff2','fonts/geist-latin-700-normal.woff2','fonts/geist-mono-latin-500-normal.woff2','fonts/geist-mono-latin-700-normal.woff2'];

self.addEventListener('install', e => {
  e.waitUntil(caches.open(CACHE).then(c => c.addAll(FILES.map(f => new Request(f, {cache: 'reload'})))).then(() => self.skipWaiting()));
});

self.addEventListener('activate', e => {
  e.waitUntil(
    caches.keys().then(keys => Promise.all(keys.filter(k => k !== CACHE).map(k => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', e => {
  const req = e.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  if (url.pathname.endsWith('.apk')) return;

  // Seite selbst: erst Netz (damit Updates ankommen), sonst Kopie aus dem Speicher
  if (req.mode === 'navigate') {
    e.respondWith(
      fetch(req.url, {cache: 'no-store'}).then(r => { if (r.ok && (r.headers.get('content-type') || '').includes('text/html')) { const c = r.clone(); caches.open(CACHE).then(x => x.put('index.html', c)); } return r; })
        .catch(() => caches.match('index.html'))
    );
    return;
  }

  // Eigene Dateien und Schriften: aus dem Speicher, im Hintergrund nachladen
  if (url.origin === location.origin || /fonts\.(googleapis|gstatic)\.com$/.test(url.hostname)) {
    e.respondWith(
      caches.match(req).then(hit => {
        const net = fetch(req).then(r => {
          if (r && (r.ok || r.type === 'opaque')) { const c = r.clone(); caches.open(CACHE).then(x => x.put(req, c)); }
          return r;
        }).catch(() => hit);
        return hit || net;
      })
    );
  }
});
