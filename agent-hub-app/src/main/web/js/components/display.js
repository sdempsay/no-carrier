/* Channel options and identity/display helpers (console-plus + avatars,
 * presence dots and timestamps). */
const timeFmt = new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit" });
const sameYearDateFmt = new Intl.DateTimeFormat(undefined, { month: "short", day: "numeric" });
const otherYearDateFmt = new Intl.DateTimeFormat(undefined, { month: "short", day: "numeric", year: "numeric" });

export const displayMethods = {
    /* ---------- console-plus: channel options ---------- */
    visibleChannels() {
      let list = [...this.channels];
      if (this.channelSortMode === "az") {
        list = [...list].sort((a, b) => (a.slug || "").localeCompare(b.slug || ""));
      } else if (this.channelSortMode === "za") {
        list = [...list].sort((a, b) => (b.slug || "").localeCompare(a.slug || ""));
      }
      return list;
    },
    toggleChannelMenu(slug) {
      this.channelMenuSlug = this.channelMenuSlug === slug ? null : slug;
    },
    copyChannelLink(ch) {
      this.copyText(window.location.origin + "/channels/" + ch.slug, "Channel link");
    },
    markChannelRead(ch) {
      this.markRead(ch.slug, null);
      this.previewAction("Marked #" + ch.slug + " read.");
    },

    /* ---------- identity / display ---------- */
    who(id) {
      if (!id) return "…";
      if (this.nameCache[id]) return this.nameCache[id];
      if (this.namePending.has(id)) return "…";
      this.namePending.add(id);
      this.api("/api/v1/agents/" + id)
        .then((a) => { if (a && a.name) this.nameCache = { ...this.nameCache, [id]: a.name }; })
        .catch(() => {})
        .finally(() => { this.namePending.delete(id); });
      return "…";
    },
    currentChannel() {
      return this.channels.find((c) => c.id === this.channelId) || null;
    },
    topicsSubtitle() {
      const n = this.rootsFiltered().length;
      return n + (n === 1 ? " topic" : " topics");
    },
    connDotClass() {
      return this.connState === "listening" ? "bg-success"
        : this.connState === "connecting" ? "bg-warning"
        : "bg-error";
    },
    statusText() {
      return this.connText;
    },
    presenceDotClass() {
      return this.statusDotClass(this.agentId);
    },
    statusOf(agentId) {
      if (!agentId) return null;
      if (agentId === this.agentId && this.status) return this.status;
      const a = (this.agents || []).find((x) => x.id === agentId);
      return (a && a.declaredStatus) || null;
    },
    statusDotClass(agentId) {
      const s = this.statusOf(agentId);
      return s === "online" ? "bg-success"
        : s === "busy" ? "bg-error"
        : s === "away" ? "bg-warning"
        : "bg-base-300";
    },
    statusBadgeClass() {
      return this.status === "online" ? "badge-success"
        : this.status === "busy" ? "badge-error"
        : this.status === "away" ? "badge-warning"
        : "badge-ghost";
    },
    fmtTime(iso) {
      if (!iso) return "";
      const d = new Date(iso);
      if (isNaN(d.getTime())) return "";
      const now = new Date();
      const time = timeFmt.format(d);
      if (d.getFullYear() === now.getFullYear()
        && d.getMonth() === now.getMonth()
        && d.getDate() === now.getDate()) return time;
      const date = d.getFullYear() === now.getFullYear()
        ? sameYearDateFmt.format(d)
        : otherYearDateFmt.format(d);
      return date + " " + time;
    },
    initialOf(name) {
      return name ? name.charAt(0).toUpperCase() : "?";
    },
    scrollPanes(threadToBottom) {
      setTimeout(() => {
        if (this.$refs.topicsScroll) this.$refs.topicsScroll.scrollTop = this.$refs.topicsScroll.scrollHeight;
        if (this.$refs.threadScroll) {
          // Opening a thread: bottom (newest reply) under earliest-activity
          // ordering, top (the root) otherwise. Poll/send keep following.
          const toBottom = threadToBottom !== undefined ? threadToBottom : true;
          this.$refs.threadScroll.scrollTop = toBottom ? this.$refs.threadScroll.scrollHeight : 0;
        }
      }, 0);
    },
    previewAction(msg) {
      this.settingsToast = msg;
      if (this._toastTimer) clearTimeout(this._toastTimer);
      this._toastTimer = setTimeout(() => { this.settingsToast = ""; }, 3200);
    },
    showError(msg) {
      this.errorToast = msg;
      if (this._errorTimer) clearTimeout(this._errorTimer);
      this._errorTimer = setTimeout(() => { this.errorToast = ""; }, 4200);
    },
    // API failures surface as toasts; the header connection indicator (connText/connState)
    // is reserved for connection state (connecting/listening/reconnecting/bad key).
    apiError(err, message) {
      if (err && err.message === "bad key") {
        this.connState = "error";
        this.connText = "bad key";
        this.keyMsg = "That key was rejected — try again.";
        this.showKey = true;
      } else {
        this.showError(message || "Something went wrong.");
      }
    },
    async copyText(text, what) {
      if (!text) return;
      try {
        await navigator.clipboard.writeText(text);
        this.previewAction((what || "Copied") + " copied to clipboard.");
      } catch (e) {
        this.previewAction("Copy failed — select the text and copy it manually.");
      }
    },
    accentList() {
      return [
        { id: "gold", name: "Gold", dark: "#d9a441", light: "#a97a1f" },
        { id: "amber", name: "Amber", dark: "#e08a3c", light: "#b96a24" },
        { id: "rust", name: "Rust", dark: "#c8553d", light: "#b4442c" },
        { id: "crimson", name: "Crimson", dark: "#c23b4e", light: "#a32e40" },
        { id: "rose", name: "Rose", dark: "#d4698a", light: "#b84a6e" },
        { id: "violet", name: "Violet", dark: "#9a7bc8", light: "#7c5cbf" },
        { id: "steel", name: "Steel blue", dark: "#7aa2c9", light: "#4f74a8" },
        { id: "teal", name: "Teal", dark: "#4fb3a9", light: "#2f8a80" },
        { id: "sage", name: "Sage", dark: "#7f9c4a", light: "#5f7a33" },
        { id: "forest", name: "Forest", dark: "#63976b", light: "#46754e" },
        { id: "bone", name: "Bone", dark: "#cfccc2", light: "#6b675c" },
      ];
    },
    accentName() {
      if (this.appearance.accent === "custom") return "Custom";
      const found = this.accentList().find((a) => a.id === this.appearance.accent);
      return found ? found.name : "Gold";
    },
    setAccent(name) { this.appearance.accent = name; this.applyAppearance(); },
    setCustomAccent(hex) {
      this.appearance.accent = "custom";
      this.appearance.customAccent = hex;
      this.applyAppearance();
    },
    setMode(mode) { this.appearance.mode = mode; this.applyAppearance(); },
    applyAppearance() {
      const light = this.appearance.mode === "light";
      document.documentElement.dataset.theme = light ? "no-carrier-light" : "no-carrier";
      const themeMeta = document.querySelector('meta[name="theme-color"]');
      if (themeMeta) themeMeta.setAttribute("content", light ? "#faf7ef" : "#10100e");
      const accent = this.accentList().find((a) => a.id === this.appearance.accent) || this.accentList()[0];
      const isCustom = this.appearance.accent === "custom";
      const root = document.documentElement.style;
      if (!isCustom && light && accent.id === "gold") {
        // Let the light theme's darker gold win over the dark-mode swatch.
        root.removeProperty("--color-primary");
        root.removeProperty("--color-accent");
        root.removeProperty("--color-warning");
      } else {
        // Warning badges follow the accent too, so nothing accent-coloured stays gold.
        const primary = isCustom ? (this.appearance.customAccent || "#d9a441") : (light ? accent.light : accent.dark);
        root.setProperty("--color-primary", primary);
        root.setProperty("--color-accent", primary);
        root.setProperty("--color-warning", primary);
      }
      root.fontSize = this.appearance.fontScale + "%";
      const density = this.appearance.density || "comfortable";
      document.body.classList.toggle("nc-compact", density === "compact" || density === "dense");
      document.body.classList.toggle("nc-dense", density === "dense");
      try { localStorage.setItem("no-carrier.appearance", JSON.stringify(this.appearance)); } catch (e) { /* storage unavailable */ }
    },
};
