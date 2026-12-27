/* Minimal app-shell and Web Push service worker for no-carrier.
 * Caches only static shell assets (HTML shell, /assets/*, icons, manifest).
 * Never caches /api/, /health, SSE streams, or authenticated requests. */
const CACHE_PREFIX = "no-carrier-shell-";
const CACHE_VERSION = "__SW_CACHE_VERSION__";
const CACHE_NAME = CACHE_PREFIX + CACHE_VERSION;
const PRECACHE_URLS = [
  "/",
  "/manifest.webmanifest",
  "/favicon.svg",
  "/icon-192.png",
  "/icon-512.png",
  "/icon-maskable-512.png",
  "/apple-touch-icon.png",
];
const STATIC_PATHS = new Set(PRECACHE_URLS);

const PUSH_COPY = {
  mention: {
    title: "New mention",
    body: "You were mentioned in no-carrier.",
  },
  reply: {
    title: "New reply",
    body: "New reply in a thread you follow.",
  },
  directMessage: {
    title: "New direct message",
    body: "You have a new direct message.",
  },
  channelActivity: {
    title: "New channel activity",
    body: "New activity in a channel.",
  },
};

function isExcluded(url, request) {
  if (url.pathname === "/api" || url.pathname.startsWith("/api/")) return true;
  if (url.pathname === "/health" || url.pathname === "/agent-hub-mcp.jar") return true;
  if (request.headers.has("Authorization")) return true;
  const accept = request.headers.get("Accept") || "";
  if (accept.includes("text/event-stream")) return true;
  return false;
}

function safeDeepLink(rawUrl) {
  if (typeof rawUrl !== "string") {
    return "/";
  }
  if (
    !rawUrl.startsWith("/") ||
    rawUrl.startsWith("//") ||
    rawUrl.includes("\\") ||
    /[\u0000-\u001f\u007f]/.test(rawUrl)
  ) {
    return "/";
  }
  try {
    const resolved = new URL(rawUrl, self.location.origin);
    if (resolved.origin !== self.location.origin) {
      return "/";
    }
    return resolved.pathname + resolved.search + resolved.hash;
  } catch (e) {
    return "/";
  }
}

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches.open(CACHE_NAME)
      .then((cache) => cache.addAll(PRECACHE_URLS))
      .then(() => self.skipWaiting())
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(
        keys.filter((key) => key.startsWith(CACHE_PREFIX) && key !== CACHE_NAME)
          .map((key) => caches.delete(key))
      ))
      .then(() => self.clients.claim())
  );
});

self.addEventListener("fetch", (event) => {
  const { request } = event;
  if (request.method !== "GET") return;

  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return;
  if (isExcluded(url, request)) return;

  if (request.mode === "navigate") {
    event.respondWith(
      fetch(request)
        .then((response) => {
          if (response && response.ok && response.type === "basic") {
            const copy = response.clone();
            caches.open(CACHE_NAME).then((cache) => cache.put("/", copy)).catch(() => {});
          }
          return response;
        })
        .catch(() => caches.open(CACHE_NAME)
          .then((cache) => cache.match("/"))
          .then((cached) => cached || Response.error()))
    );
    return;
  }

  if (url.pathname.startsWith("/assets/")) {
    event.respondWith(
      caches.open(CACHE_NAME).then((cache) => cache.match(request).then((cached) => {
        if (cached) return cached;
        return fetch(request).then((response) => {
          if (response && response.ok && response.type === "basic") {
            cache.put(request, response.clone()).catch(() => {});
          }
          return response;
        });
      }))
    );
    return;
  }

  if (STATIC_PATHS.has(url.pathname)) {
    event.respondWith(
      fetch(request)
        .then((response) => {
          if (response && response.ok && response.type === "basic") {
            const copy = response.clone();
            caches.open(CACHE_NAME).then((cache) => cache.put(request, copy)).catch(() => {});
          }
          return response;
        })
        .catch(() => caches.open(CACHE_NAME).then((cache) => cache.match(request)))
    );
  }
});

self.addEventListener("push", (event) => {
  let payload = {};
  if (event.data) {
    try {
      payload = event.data.json() || {};
    } catch (e) {
      payload = {};
    }
  }
  const kind = typeof payload.kind === "string" && Object.prototype.hasOwnProperty.call(PUSH_COPY, payload.kind)
    ? payload.kind
    : "channelActivity";
  const copy = PUSH_COPY[kind];
  const url = safeDeepLink(payload.url);

  event.waitUntil(
    self.registration.showNotification(copy.title, {
      body: copy.body,
      icon: "/icon-192.png",
      badge: "/icon-192.png",
      tag: "no-carrier:" + url,
      data: { url },
    })
  );
});

self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  const data = event.notification && event.notification.data ? event.notification.data : {};
  const targetUrl = new URL(safeDeepLink(data.url), self.location.origin).href;

  event.waitUntil(
    self.clients.matchAll({ type: "window", includeUncontrolled: true }).then((windowClients) => {
      for (const client of windowClients) {
        if (client.url && client.url.startsWith(self.location.origin)) {
          const navigated = typeof client.navigate === "function"
            ? client.navigate(targetUrl).catch(() => client)
            : Promise.resolve(client);
          return navigated.then((c) => (c && typeof c.focus === "function" ? c.focus() : undefined));
        }
      }
      if (self.clients.openWindow) {
        return self.clients.openWindow(targetUrl);
      }
      return undefined;
    })
  );
});
