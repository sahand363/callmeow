// CallMeow web app (0.9.0): caches the app shell only, so the app opens fast and installs as
// a PWA. Never touches the API, the WebSocket or anyone's files: those always go to the server.
// No Web Push (it would go through Google or Mozilla).
'use strict';
const CACHE = 'callmeow-shell-0.9.0';
const SHELL = ['./', 'index.html', 'app.js', 'style.css', 'manifest.webmanifest', 'icon.png', 'icon-192.png',
  'icon-maskable.png', 'sounds/meow.ogg', 'sounds/doorbell.ogg'];

self.addEventListener('install', (e) => {
  e.waitUntil(caches.open(CACHE).then((c) => c.addAll(SHELL)).then(() => self.skipWaiting()));
});

self.addEventListener('activate', (e) => {
  e.waitUntil(caches.keys()
    .then((keys) => Promise.all(keys.filter((k) => k.startsWith('callmeow-') && k !== CACHE).map((k) => caches.delete(k))))
    .then(() => self.clients.claim()));
});

self.addEventListener('fetch', (e) => {
  const req = e.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  const scope = new URL(self.registration.scope);
  // only the app's own files under /app/; /api/, /ws and /api/files/ are never cached
  if (url.origin !== scope.origin || !url.pathname.startsWith(scope.pathname) || url.search) return;
  const stat = /\/(stickers|sounds)\/|\.png$/.test(url.pathname);
  if (stat) {
    // stickers, sounds, icons: cache first
    e.respondWith(caches.match(req).then((hit) => hit || fetch(req).then((res) => {
      if (res.ok) { const copy = res.clone(); caches.open(CACHE).then((c) => c.put(req, copy)); }
      return res;
    })));
    return;
  }
  // the shell: network first so a new version shows up at once, cache when offline
  e.respondWith(fetch(req).then((res) => {
    if (res.ok) { const copy = res.clone(); caches.open(CACHE).then((c) => c.put(req, copy)); }
    return res;
  }).catch(() => caches.match(req).then((hit) => hit || caches.match('index.html'))));
});

// a click on a CallMeow notification brings the app to the front
self.addEventListener('notificationclick', (e) => {
  e.notification.close();
  e.waitUntil(self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then((list) => {
    for (const c of list) if ('focus' in c) return c.focus();
    return self.clients.openWindow ? self.clients.openWindow(self.registration.scope) : undefined;
  }));
});
