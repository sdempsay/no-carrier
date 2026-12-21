/* Lazy module loading for secondary console surfaces (settings modal today;
 * the office room joins it in its own stack). Esbuild code splitting
 * (--splitting in pom.xml) emits each dynamic import as its own content-hashed
 * chunk, so first paint downloads only the board itself: a chunk is fetched on
 * first use — or earlier, optimistically, when the control that would open it
 * is hovered/focused (preloadLazy) — and its methods are merged onto the
 * component (`this`) exactly once.
 *
 * Entry-point methods that are called before their chunk exists are
 * replaced in console.js with lazyMethod stubs; everything whose template
 * lives inside an x-if-gated modal only runs after the real method has
 * opened it, by which time the merge has happened. */
const cache = new Map();

export function loadLazyModule(self, loader) {
  if (!cache.has(loader)) {
    cache.set(loader, loader().then((mod) => {
      const methods = mod.settingsMethods || mod.officeMethods || mod.methods || mod.default || mod;
      Object.assign(self, methods);
    }).catch((err) => {
      cache.delete(loader);
      throw err;
    }));
  }
  return cache.get(loader);
}

export function preloadLazy(self, loader) {
  loadLazyModule(self, loader).catch(() => { /* a warm-up failure is retried on use */ });
}

export function lazyMethod(name, loader) {
  return function (...args) {
    const self = this;
    return loadLazyModule(self, loader).then(
      () => self[name](...args),
      () => {
        if (typeof self.showError === "function") {
          self.showError("Couldn't load this view — reload the page and try again.");
        }
      },
    );
  };
}

export function lazyMethods(names, loader) {
  const stubs = {};
  for (const name of names) stubs[name] = lazyMethod(name, loader);
  return stubs;
}

export const loadSettingsModule = () => import("./components/settings.js");
