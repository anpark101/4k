// Minimal service worker: makes 4K installable as an app.
// It deliberately does NOT cache anything (video streams must always go to the server).
self.addEventListener('install', () => self.skipWaiting())
self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()))
self.addEventListener('fetch', () => {})
