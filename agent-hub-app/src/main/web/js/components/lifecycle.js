/* Component lifecycle: init() (localStorage appearance/key restore, Alpine
 * router watchers, pane listeners). Methods run with the component as `this`. */
import { loadLazyModule, loadSettingsModule } from "../lazy.js";

export const lifecycleMethods = {
    /* ---------- lifecycle ---------- */
    init() {
      // Alpine's router re-runs initTree on this element, which would fire
      // x-init a second time on the same component (duplicate loadAll fetches,
      // double-registered watchers/keydown). Run the body exactly once.
      if (this._initDone) return;
      this._initDone = true;
      try {
        const savedAppearance = JSON.parse(localStorage.getItem("no-carrier.appearance") || "null");
        if (savedAppearance) this.appearance = { ...this.appearance, ...savedAppearance };
        // Older stored appearance used a boolean compact toggle; map it onto density levels.
        if (!savedAppearance || !savedAppearance.density) {
          this.appearance.density = this.appearance.compact ? "compact" : "comfortable";
        }
      } catch (e) { /* fall back to defaults */ }
      this.applyAppearance();
      this.loadConsoleState();
      this.initPwa();
      this.key = localStorage.getItem("no-carrier.key") || "";
      // alpinejs-router drives the channel from the URL: whenever the
      // route path changes, re-sync the channel from $router.params.
      this.$watch("$router.path", () => { this.syncFromRouter(); });
      this.$watch("$router.query.thread", () => { this.syncThreadFromQuery(); });
      this.$watch("$router.query.message", () => { this.syncThreadFromQuery(); });
      window.addEventListener("beforeunload", () => this.stopPoll());
      // Backgrounded/focused transitions drive the regain refetch (see
      // onPaneRegain): blur and hidden mark the pane backgrounded, the
      // first focus or visible event after that refetches once.
      window.addEventListener("blur", () => this.notePaneBackgrounded());
      window.addEventListener("focus", () => this.onPaneFocus());
      document.addEventListener("visibilitychange", () => this.onPaneVisibilityChange());
      if (this.isPaneHidden()) { this._paneBackgrounded = true; this._paneBackgroundedAt = Date.now(); }
      document.addEventListener("keydown", (e) => {
        if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") { e.preventDefault(); if (this.showSearch) { this.closeSearch(); } else { this.openSearch(); } return; }
        if (e.key !== "Escape") return;
        if (this.showSearch) { this.closeSearch(); return; }
        if (this.showCatchUp) { this.showCatchUp = false; return; }
        if (this.showConfirm) { this.closeConfirm(); return; }
        if (this.showCreatedAgent) { this.closeCreatedAgent(); return; }
        if (this.showRotatedKey) { this.closeRotatedKey(); return; }
        if (this.showCreateAgent) { this.showCreateAgent = false; return; }
        if (this.showCreateChannel) { this.showCreateChannel = false; return; }
        if (this.showSettings) { this.closeSettings(); return; }
        if (this.showUpdatesPanel) { this.showUpdatesPanel = false; return; }
        if (this.showTopicOptions) { this.showTopicOptions = false; return; }
        if (this.showChannelAbout) { this.showChannelAbout = false; return; }
        if (this.showChannelSort) { this.showChannelSort = false; return; }
        if (this.showThreadViewMenu) { this.showThreadViewMenu = false; return; }
        if (this.channelMenuSlug) { this.channelMenuSlug = null; return; }
        if (this.showKey && this.key) { this.showKey = false; return; }
        if (this.openThreadId) this.closeThread();
      });
      if (!this.key) { this.showKey = true; this.keyInput = ""; return; }
      this.loadAll();
    },

    resetSessionState() {
      this.messageCache.clear();
      this._channelCursors = {};
      this._channelCursorKeys = {};
      this._channelCacheStale = {};
      this._unreadReadCursorByChannel = {};
      this._unreadLastLoadedAt = 0;
      this._unreadGen++;
      this._removedChannelUnread = {};
      this._sseOpenedOnce = false;
      this._sseOpenedSeq = 0;
      this._initialLoadPending = false;
      this._initialSnapshotDone = false;
      this._initialCatchUpOwed = false;
      this._sseFirstOpenReleasedWait = false;
      this._bufferedSseEvents = [];
      this.records = {};
      this.channelId = null;
      this.openThreadId = null;
      this.meLoaded = false;
      this.agentId = null;
      this.meName = "";
      this.meKind = "";
      this.meCaps = [];
      this.searchIndex = null;
      this.searchIndexAt = 0;
      this.searchQuery = "";
      this.searchResults = [];
      this.showSearch = false;
      this.showCatchUp = false;
      this.catchUp = [];
      this.catchUpLoading = false;
      this.threadEditFor = null;
      this.unreadChannels = [];
      this.unreadLoaded = false;
      this.unreadTotal = null;
      this.status = "online";
      this.lastStatus = "online";
      this.nameCache = {};
      this.namePending.clear();
      this.cursor = null;
      this.cursorMsg = null;
      this.channels = [];
      this.agents = [];
      this.agentInventory = {};
      this.pushSubscribed = false;
      this.pushEndpoint = "";
      this.pushError = "";
      this.pushPrefs = { mentions: true, replies: false, directMessages: false, channelActivity: false };
    },
    saveKey() {
      const k = this.keyInput.trim();
      if (!k) { this.keyMsg = "Paste a key first."; return; }
      // Already connected with this key: avoid tearing down the active stream. But a
      // 401-stopped transport (sseTransport.client cleared) must restart, or re-entering the
      // same key would strand the console with no stream.
      if (k === this.key && this.meLoaded) {
        this.showKey = false; this.showSettings = false; this.keyMsg = "";
        if (!this.liveTransportHealthy()) this.ensureLiveTransport();
        return;
      }
      this.stopPoll();
      this.key = k;
      localStorage.setItem("no-carrier.key", k);
      this.showKey = false;
      this.showSettings = false;
      this.keyMsg = "";
      this.resetSessionState();
      this.loadAll();
    },

    /* ---------- settings modal ---------- */
    logout() {
      this.stopPoll();
      localStorage.removeItem("no-carrier.key");
      this.key = "";
      this.keyInput = "";
      this.keyMsg = "";
      this.resetSessionState();
      this.closeRotatedKey();
      this.showSettings = false;
      this.showKey = true;
    },
    openConfirm(kind, title, body, label, payload) {
      this.confirmKind = kind;
      this.confirmTitle = title;
      this.confirmBody = body;
      this.confirmLabel = label || "Confirm";
      this.confirmPayload = payload || null;
      this.confirmDanger = true;
      this.showConfirm = true;
    },
    closeConfirm() {
      if (this.confirmKind === "visibilityPublic") {
        const ch = this.selectedSettingsChannel();
        const sel = document.querySelector("#nc-channel-edit-visibility");
        if (sel && ch) sel.value = ch.visibility || "public";
      }
      this.showConfirm = false;
      this.confirmKind = null;
      this.confirmPayload = null;
    },
    async confirmYes() {
      const kind = this.confirmKind;
      const payload = this.confirmPayload;
      this.closeConfirm();
      if (kind !== "redact" && kind !== "retract") await loadLazyModule(this, loadSettingsModule);
      if (kind === "redact") await this.removeMessage(payload, "redact");
      else if (kind === "retract") await this.removeMessage(payload, "retract");
      else if (kind === "revokeAgent") await this.setAgentLifecycle("revoked");
      else if (kind === "revokeCredential") await this.setCredentialState(payload, "revoked");
      else if (kind === "restoreCredential") await this.setCredentialState(payload, "active");
      else if (kind === "rotateOwnKey") await this.rotateOwnKey();
      else if (kind === "rotateCredential") await this.rotateCredential(payload);
      else if (kind === "clearWake") await this.clearWakeConfig();
      else if (kind === "visibilityPublic") await this.doSetChannelVisibility("public");
      else if (kind === "clearInstructions") await this.doSaveSettingsChannel();
    },
    askRemoveMessage(msg, kind) {
      this.openConfirm(kind,
        kind === "redact" ? "Redact message?" : "Retract message?",
        kind === "redact"
          ? "This permanently removes the message body for everyone. This cannot be undone."
          : "This permanently removes your message for everyone. This cannot be undone.",
        kind === "redact" ? "Redact" : "Retract", msg);
    },
    closeRotatedKey() {
      this.showRotatedKey = false;
      this.rotatedApiKey = "";
    },
};
