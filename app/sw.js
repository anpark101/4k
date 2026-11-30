// Minimal offline app-shell cache so StreamFix can be "installed" and reopened.
const CACHE = 'streamfix-shell-v1';
const SHELL = [
  './', './index.html', './css/style.css',
  './js/app.js', './js/player.js', './js/sources.js', './js/store.js',
  './lib/hls.min.js', './manifest.webmanifest', './assets/icon.svg'
];
self.addEventListener('install', e => { e.waitUntil(caches.open(CACHE).then(c => c.addAll(SHELL))); self.skipWaiting(); });
self.addEventListener('activate', e => { e.waitUntil(caches.keys().then(ks => Promise.all(ks.filter(k=>k!==CACHE).map(k=>caches.delete(k))))); self.clients.claim(); });
self.addEventListener('fetch', e => {
  const req = e.request;
  if (req.method !== 'GET') return;
  // Never cache cross-origin video/proxy — always go to network.
  if (/^https?:\/\//.test(req.url) && !req.url.startsWith(self.location.origin)) return;
  e.respondWith(
    caches.match(req).then(hit => hit || fetch(req).then(res => {
      const copy = res.clone(); caches.open(CACHE).then(c => c.put(req, copy)); return res;
    }).catch(() => caches.match('./index.html')))
  );
});
