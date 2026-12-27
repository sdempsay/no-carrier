/* no-carrier console entry point: assembles the single Alpine component
 * from the state, API client, SSE transport and per-section component
 * modules, and registers it as Alpine.data("noCarrierApp") for the
 * x-data="noCarrierApp" root element in console.html.
 *
 * Loading: this entry controls Alpine loading (console.html carries preload
 * hints, not router/Alpine script tags). It registers the alpine:init listener
 * first, then inserts the router and Alpine scripts together with async=false
 * so they download in parallel and execute in strict insertion order. When the
 * vendored Alpine auto-starts (queueMicrotask -> Alpine.start()), its
 * alpine:init dispatch runs registerConsole (and the router plugin, which
 * registers itself on the same event) before Alpine walks the DOM and evaluates
 * x-data="noCarrierApp". Registration therefore provably precedes start,
 * independent of module/deferred-script/network ordering.
 *
 * console.css is no longer imported here: the Tailwind build compiles
 * ../tailwind.css (which @imports ../console.css) into the served hashed
 * stylesheet, so esbuild emits only the JS bundle. */
import { createConsoleState } from "./state.js";
import { lifecycleMethods } from "./components/lifecycle.js";
import { apiMethods } from "./api.js";
import { routingMethods } from "./components/routing.js";
import { channelsMethods } from "./components/channels.js";
import { sseMethods } from "./sse.js";
import { threadsMethods } from "./components/threads.js";
import { localStateMethods } from "./components/localState.js";
import { searchMethods } from "./components/search.js";
import { directoryMethods } from "./components/directory.js";
import { unreadMethods } from "./components/unread.js";
import { composerMethods } from "./components/composer.js";
import { markdownMethods } from "./components/markdown.js";
import { displayMethods } from "./components/display.js";
import { pwaMethods } from "./components/pwa.js";
import { lazyMethods, preloadLazy, loadSettingsModule } from "./lazy.js";

// Secondary surfaces are code-split chunks, fetched on first use (or earlier
// when their trigger is hovered/focused): only the entry-point methods that
// are callable before the chunk loads get stubs here; everything else runs
// inside x-if-gated modals that mount only after the real method opened them.
const settingsStubs = lazyMethods(["openSettings", "closeSettings"], loadSettingsModule);

function noCarrierApp() {
  return {
    ...createConsoleState(),
    ...lifecycleMethods,
    ...apiMethods,
    ...routingMethods,
    ...channelsMethods,
    ...sseMethods,
    ...threadsMethods,
    ...settingsStubs,
    preloadSettings() { preloadLazy(this, loadSettingsModule); },
    ...localStateMethods,
    ...searchMethods,
    ...directoryMethods,
    ...unreadMethods,
    ...composerMethods,
    ...markdownMethods,
    ...displayMethods,
    ...pwaMethods,
  };
}

let bootFailed = false;

function registerConsole() {
  if (bootFailed || !window.Alpine) return;
  window.Alpine.data("noCarrierApp", noCarrierApp);
}

function abortBoot() {
  bootFailed = true;
  document.removeEventListener("alpine:init", registerConsole);
  const app = document.getElementById("app");
  if (app) app.setAttribute("x-ignore", "");
}

function loadScript(src) {
  return new Promise((resolve, reject) => {
    const script = document.createElement("script");
    script.src = src;
    script.async = false;
    script.onload = () => resolve();
    script.onerror = () => {
      abortBoot();
      reject(new Error("Failed to load " + src));
    };
    document.head.appendChild(script);
  });
}

function showBootFailure() {
  const msg = document.createElement("div");
  msg.setAttribute("role", "alert");
  msg.className = "p-6 text-sm text-error";
  msg.textContent = "Couldn't start the console (failed to load UI scripts). Reload the page to try again.";
  document.body.prepend(msg);
}

// Registered before either script below is inserted (and console.html loads
// neither), so the listener is in place whenever Alpine.start() dispatches
// alpine:init. Both scripts are appended together with async=false so the
// browser downloads them in parallel while executing router before Alpine.
document.addEventListener("alpine:init", registerConsole, { once: true });
Promise.all([
  loadScript("/assets/alpinejs-router-1.3.5.min.js"),
  loadScript("/assets/alpinejs-3.15.0.min.js"),
]).catch((err) => {
  abortBoot();
  console.error("Failed to load Alpine.js; the console cannot start.", err);
  showBootFailure();
});
