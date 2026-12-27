/* PWA install prompt, standalone detection, iOS guidance, service worker registration,
 * and Web Push notification subscription & preferences management. */
const PWA_DISMISSED_KEY = "no-carrier.pwaInstallDismissed";
const PWA_INSTALLED_KEY = "no-carrier.pwaInstalled";
const DEFAULT_PUSH_PREFS = Object.freeze({
  mentions: true,
  replies: false,
  directMessages: false,
  channelActivity: false,
});

let deferredInstallPrompt = null;
let appInstalledSeen = false;
let activeComponent = null;
let standaloneQueryBound = false;

function readStoredFlag(key) {
  try {
    return localStorage.getItem(key) === "1";
  } catch (e) {
    return false;
  }
}

function writeStoredFlag(key, value) {
  try {
    if (value) {
      localStorage.setItem(key, "1");
    } else {
      localStorage.removeItem(key);
    }
  } catch (e) { /* storage unavailable */ }
}

function defaultPushPrefs() {
  return { ...DEFAULT_PUSH_PREFS };
}

function detectStandalone() {
  try {
    return Boolean(
      (window.matchMedia && window.matchMedia("(display-mode: standalone)").matches)
      || window.navigator.standalone === true
    );
  } catch (e) {
    return false;
  }
}

function detectIos() {
  try {
    const ua = window.navigator.userAgent || "";
    return /iPad|iPhone|iPod/.test(ua)
      || (window.navigator.platform === "MacIntel" && window.navigator.maxTouchPoints > 1);
  } catch (e) {
    return false;
  }
}

function detectIosSafari() {
  try {
    if (!detectIos()) return false;
    const ua = window.navigator.userAgent || "";
    return /Safari/.test(ua) && !/CriOS|FxiOS|EdgiOS|OPiOS/.test(ua);
  } catch (e) {
    return false;
  }
}

function isSwEligibleOrigin() {
  try {
    const { protocol, hostname } = window.location;
    return protocol === "https:"
      || hostname === "localhost"
      || hostname === "127.0.0.1"
      || hostname === "[::1]";
  } catch (e) {
    return false;
  }
}

function registerServiceWorker() {
  try {
    if (!("serviceWorker" in navigator) || !isSwEligibleOrigin()) return null;
    return navigator.serviceWorker.register("/sw.js", { scope: "/" }).catch(() => null);
  } catch (e) {
    /* service worker registration is progressive enhancement only */
    return null;
  }
}

function urlBase64ToUint8Array(base64String) {
  const padding = "=".repeat((4 - (base64String.length % 4)) % 4);
  const base64 = (base64String + padding).replace(/-/g, "+").replace(/_/g, "/");
  const rawData = window.atob(base64);
  const output = new Uint8Array(rawData.length);
  for (let i = 0; i < rawData.length; i++) {
    output[i] = rawData.charCodeAt(i);
  }
  return output;
}

function bufferToBase64Url(buffer) {
  if (!buffer) return "";
  const bytes = new Uint8Array(buffer);
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return window.btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function extractSubscriptionKeys(subscription) {
  const json = typeof subscription.toJSON === "function" ? subscription.toJSON() : null;
  const keys = (json && json.keys) || {};
  const p256dh = keys.p256dh || (typeof subscription.getKey === "function"
    ? bufferToBase64Url(subscription.getKey("p256dh"))
    : "");
  const auth = keys.auth || (typeof subscription.getKey === "function"
    ? bufferToBase64Url(subscription.getKey("auth"))
    : "");
  return { p256dh, auth };
}

// Capture beforeinstallprompt and appinstalled at module load so early browser
// events are never missed before Alpine runs init().
if (typeof window !== "undefined") {
  window.addEventListener("beforeinstallprompt", (event) => {
    event.preventDefault();
    deferredInstallPrompt = event;
    // Chromium only fires beforeinstallprompt when the app is not currently installed,
    // so clear any persisted installed flag in a non-standalone tab (e.g. after uninstall).
    if (!detectStandalone()) {
      appInstalledSeen = false;
      writeStoredFlag(PWA_INSTALLED_KEY, false);
    }
    if (activeComponent && !activeComponent.pwaStandalone) {
      activeComponent.pwaInstalled = false;
      activeComponent.pwaPromptDismissed = false;
      activeComponent.pwaCanPrompt = true;
    }
  });
  window.addEventListener("appinstalled", () => {
    deferredInstallPrompt = null;
    appInstalledSeen = true;
    writeStoredFlag(PWA_INSTALLED_KEY, true);
    if (activeComponent) {
      activeComponent.pwaCanPrompt = false;
      activeComponent.pwaPromptDismissed = false;
      activeComponent.pwaInstalled = true;
    }
  });
}

export const pwaMethods = {
    /* ---------- pwa install & service worker ---------- */
    initPwa() {
      activeComponent = this;
      this.pwaStandalone = detectStandalone();
      if (this.pwaStandalone) {
        appInstalledSeen = true;
        writeStoredFlag(PWA_INSTALLED_KEY, true);
      } else if (deferredInstallPrompt) {
        appInstalledSeen = false;
        writeStoredFlag(PWA_INSTALLED_KEY, false);
      }
      this.pwaInstalled = this.pwaStandalone || appInstalledSeen || readStoredFlag(PWA_INSTALLED_KEY);
      this.pwaIosSafari = !this.pwaStandalone && !this.pwaInstalled && detectIosSafari();
      this.pwaCanPrompt = Boolean(deferredInstallPrompt) && !this.pwaStandalone && !this.pwaInstalled;
      this.pwaPromptDismissed = false;
      this.pwaDismissed = readStoredFlag(PWA_DISMISSED_KEY);
      this.detectPushCapabilities();
      if (!standaloneQueryBound && window.matchMedia) {
        standaloneQueryBound = true;
        try {
          const mq = window.matchMedia("(display-mode: standalone)");
          const onChange = (e) => {
            if (!activeComponent) return;
            activeComponent.pwaStandalone = Boolean(e.matches || window.navigator.standalone === true);
            if (activeComponent.pwaStandalone) {
              appInstalledSeen = true;
              writeStoredFlag(PWA_INSTALLED_KEY, true);
              activeComponent.pwaInstalled = true;
              activeComponent.pwaCanPrompt = false;
              activeComponent.pwaPromptDismissed = false;
              activeComponent.pwaIosSafari = false;
            }
            activeComponent.detectPushCapabilities();
          };
          if (mq.addEventListener) mq.addEventListener("change", onChange);
        } catch (e) { /* ignore unsupported matchMedia listeners */ }
      }
      registerServiceWorker();
    },
    pwaAvailable() {
      return !this.pwaStandalone && !this.pwaInstalled
        && (this.pwaCanPrompt || this.pwaPromptDismissed || this.pwaIosSafari);
    },
    showSidebarInstall() {
      return this.pwaAvailable() && !this.pwaDismissed;
    },
    dismissInstallPrompt() {
      this.pwaDismissed = true;
      writeStoredFlag(PWA_DISMISSED_KEY, true);
    },
    async triggerInstallPrompt() {
      if (!deferredInstallPrompt) return;
      const promptEvent = deferredInstallPrompt;
      deferredInstallPrompt = null;
      this.pwaCanPrompt = false;
      try {
        await promptEvent.prompt();
        const choice = await promptEvent.userChoice;
        if (choice && choice.outcome === "accepted") {
          appInstalledSeen = true;
          writeStoredFlag(PWA_INSTALLED_KEY, true);
          this.pwaInstalled = true;
          this.pwaPromptDismissed = false;
        } else if (!this.pwaInstalled) {
          this.pwaPromptDismissed = true;
        }
      } catch (e) {
        /* prompt failed or cancelled */
        if (!this.pwaInstalled) {
          this.pwaPromptDismissed = true;
        }
      }
    },

    /* ---------- web push notifications ---------- */
    detectPushCapabilities() {
      const standalone = detectStandalone();
      const iosNotInstalled = !standalone && detectIos();
      this.pushIosNeedsInstall = iosNotInstalled;
      const supported = !iosNotInstalled
        && isSwEligibleOrigin()
        && ("serviceWorker" in navigator)
        && ("PushManager" in window)
        && ("Notification" in window);
      this.pushSupported = supported;
      try {
        this.pushPermission = ("Notification" in window && Notification.permission)
          ? Notification.permission
          : "default";
      } catch (e) {
        this.pushPermission = "default";
      }
    },
    async refreshPushState() {
      this.detectPushCapabilities();
      this.pushError = "";
      if (!this.pushSupported || !this.meLoaded) {
        this.pushSubscribed = false;
        this.pushEndpoint = "";
        return;
      }
      try {
        const reg = await navigator.serviceWorker.getRegistration("/");
        if (!reg || !reg.pushManager) {
          this.pushSubscribed = false;
          this.pushEndpoint = "";
          this.pushPrefs = defaultPushPrefs();
          return;
        }
        const sub = await reg.pushManager.getSubscription();
        if (!sub || !sub.endpoint) {
          this.pushSubscribed = false;
          this.pushEndpoint = "";
          this.pushPrefs = defaultPushPrefs();
          return;
        }
        const res = await this.api("/api/v1/push/preferences?endpoint=" + encodeURIComponent(sub.endpoint));
        if (res && res.subscribed && res.preferences) {
          this.pushSubscribed = true;
          this.pushEndpoint = sub.endpoint;
          this.pushPrefs = {
            mentions: Boolean(res.preferences.mentions),
            replies: Boolean(res.preferences.replies),
            directMessages: Boolean(res.preferences.directMessages),
            channelActivity: Boolean(res.preferences.channelActivity),
          };
        } else {
          this.pushSubscribed = false;
          this.pushEndpoint = "";
          this.pushPrefs = defaultPushPrefs();
        }
      } catch (e) {
        this.pushSubscribed = false;
        this.pushEndpoint = "";
      }
    },
    async enablePushNotifications() {
      this.detectPushCapabilities();
      if (!this.pushSupported || !this.meLoaded || this.pushBusy) return;
      this.pushBusy = true;
      this.pushError = "";
      try {
        const permission = await Notification.requestPermission();
        this.pushPermission = permission;
        if (permission !== "granted") {
          return;
        }
        await registerServiceWorker();
        const reg = await navigator.serviceWorker.ready;
        const keyRes = await this.api("/api/v1/push/vapid-public-key");
        if (!keyRes || !keyRes.publicKey) {
          throw new Error("missing vapid public key");
        }
        let sub = await reg.pushManager.getSubscription();
        if (sub && sub.options && sub.options.applicationServerKey) {
          const existingKey = bufferToBase64Url(sub.options.applicationServerKey);
          if (existingKey && existingKey !== keyRes.publicKey) {
            await sub.unsubscribe().catch(() => {});
            sub = null;
          }
        }
        if (!sub) {
          sub = await reg.pushManager.subscribe({
            userVisibleOnly: true,
            applicationServerKey: urlBase64ToUint8Array(keyRes.publicKey),
          });
        }
        const { p256dh, auth } = extractSubscriptionKeys(sub);
        const saved = await this.api("/api/v1/push/subscriptions", {
          method: "POST",
          body: JSON.stringify({
            endpoint: sub.endpoint,
            keys: { p256dh, auth },
          }),
        });
        this.pushSubscribed = true;
        this.pushEndpoint = sub.endpoint;
        if (saved && saved.preferences) {
          this.pushPrefs = {
            mentions: Boolean(saved.preferences.mentions),
            replies: Boolean(saved.preferences.replies),
            directMessages: Boolean(saved.preferences.directMessages),
            channelActivity: Boolean(saved.preferences.channelActivity),
          };
        } else {
          this.pushPrefs = defaultPushPrefs();
        }
        this.previewAction("Notifications enabled.");
      } catch (e) {
        this.pushError = "Could not enable notifications. Check browser permissions and try again.";
      } finally {
        this.pushBusy = false;
      }
    },
    async disablePushNotifications() {
      if (this.pushBusy) return;
      this.pushBusy = true;
      this.pushError = "";
      try {
        let sub = null;
        if ("serviceWorker" in navigator) {
          const reg = await navigator.serviceWorker.getRegistration("/");
          if (reg && reg.pushManager) {
            sub = await reg.pushManager.getSubscription();
          }
        }
        const endpoint = (sub && sub.endpoint) || this.pushEndpoint;
        if (endpoint && this.meLoaded) {
          try {
            await this.api("/api/v1/push/subscriptions", {
              method: "DELETE",
              body: JSON.stringify({ endpoint }),
            });
          } catch (e) {
            if (!e || e.message !== "http 404") throw e;
          }
        }
        if (sub) {
          await sub.unsubscribe();
        }
        this.pushSubscribed = false;
        this.pushEndpoint = "";
        this.pushPrefs = defaultPushPrefs();
        this.previewAction("Notifications disabled.");
      } catch (e) {
        this.pushError = "Could not disable notifications. Try again.";
      } finally {
        this.pushBusy = false;
      }
    },
    async togglePushPref(prefKey, checked) {
      if (!this.pushSubscribed || !this.meLoaded || this.pushBusy) return;
      const previous = { ...this.pushPrefs };
      const nextValue = Boolean(checked);
      this.pushPrefs = { ...this.pushPrefs, [prefKey]: nextValue };
      this.pushBusy = true;
      this.pushError = "";
      try {
        const body = { [prefKey]: nextValue };
        if (this.pushEndpoint) body.endpoint = this.pushEndpoint;
        const res = await this.api("/api/v1/push/preferences", {
          method: "PUT",
          body: JSON.stringify(body),
        });
        if (res && res.preferences) {
          this.pushPrefs = {
            mentions: Boolean(res.preferences.mentions),
            replies: Boolean(res.preferences.replies),
            directMessages: Boolean(res.preferences.directMessages),
            channelActivity: Boolean(res.preferences.channelActivity),
          };
        }
      } catch (e) {
        this.pushPrefs = previous;
        this.showError("Could not update notification preferences.");
      } finally {
        this.pushBusy = false;
      }
    },
};
