/* Global search: a client-side index built from the per-channel messages
 * endpoint (there is no search endpoint yet). */
import { compareStr } from "./channels.js";

export const searchMethods = {
    /* ---------- global search: topics + replies in every accessible channel ----------
       No search endpoint exists yet, so the index is built client-side from the
       existing GET /api/v1/channels/:id/messages endpoint (100 at a time,
       paged backwards with the before cursor, capped per channel). */
    async openSearch() {
      this.showSearch = true;
      this.showUpdatesPanel = false;
      this.$nextTick(() => { if (this.$refs.searchInput) this.$refs.searchInput.focus(); });
      await this.ensureSearchIndex();
      this.runSearch();
    },
    closeSearch() {
      this.showSearch = false;
    },
    searchIndexCount() {
      return this.searchIndex ? this.searchIndex.length : 0;
    },
    async ensureSearchIndex(force) {
      const channelCount = (this.channels || []).length;
      const fresh = this.searchIndex && this._searchChannelCount === channelCount && (Date.now() - this.searchIndexAt < 60000);
      if (this.searchIndex && fresh && !force) return;
      if (this._searchIndexPromise) return this._searchIndexPromise;
      this.searchLoading = true;
      this._searchIndexPromise = (async () => {
        const all = [];
        await Promise.all((this.channels || []).map(async (ch) => {
          try {
            let before = null;
            for (let page = 0; page < 20; page++) {
              let path = "/api/v1/channels/" + ch.id + "/messages?limit=100";
              if (before) path += "&before=" + encodeURIComponent(before);
              const batch = await this.api(path);
              if (!Array.isArray(batch) || batch.length === 0) break;
              batch.forEach((m) => all.push({ ...m, _slug: ch.slug }));
              if (batch.length < 100) break;
              const earliest = [...batch].sort((a, b) => compareStr(a.createdAt || "", b.createdAt || "") || compareStr(a.id || "", b.id || ""))[0];
              before = earliest && earliest.cursor;
              if (!before) break;
            }
          } catch (err) { /* a channel this account cannot read is simply not indexed */ }
        }));
        all.sort((a, b) => compareStr(b.createdAt || "", a.createdAt || ""));
        this.searchIndex = all;
        this.searchIndexAt = Date.now();
        this._searchChannelCount = channelCount;
        this._searchRoots = {};
        all.forEach((m) => { if (!m.parentMessageId && !m.threadId) this._searchRoots[m.id] = m; });
      })().finally(() => { this.searchLoading = false; this._searchIndexPromise = null; });
      return this._searchIndexPromise;
    },
    onSearchQuery() {
      if (this._searchTimer) clearTimeout(this._searchTimer);
      this._searchTimer = setTimeout(() => this.runSearch(), 120);
    },
    runSearch() {
      const q = (this.searchQuery || "").trim().toLowerCase();
      this.searchActiveIndex = 0;
      if (!q || !this.searchIndex) { this.searchResults = []; return; }
      const tokens = q.split(/\s+/).filter(Boolean);
      const phrase = (m) => ((m.body || "").toLowerCase().includes(q) ? 0 : 1);
      const matches = (m) => {
        if (m.deleted) return false;
        const hay = ((m.body || "") + " " + (this.who(m.authorAgentId) || "")).toLowerCase();
        return tokens.every((t) => hay.includes(t));
      };
      this.searchResults = this.searchIndex
        .filter(matches)
        .sort((a, b) => phrase(a) - phrase(b) || compareStr(b.createdAt || "", a.createdAt || ""))
        .slice(0, 50)
        .map((m) => {
          const rootId = m.threadId || m.parentMessageId || m.id;
          const root = this._searchRoots && this._searchRoots[rootId];
          return { slug: m._slug, rootId: rootId, rootBody: root && root.id !== m.id ? (root.body || "") : "", message: m };
        });
    },
    searchKeydown(e) {
      if (e.key === "ArrowDown") {
        e.preventDefault();
        if (this.searchResults.length) {
          this.searchActiveIndex = Math.min(this.searchActiveIndex + 1, this.searchResults.length - 1);
          this.scrollSearchActive();
        }
      } else if (e.key === "ArrowUp") {
        e.preventDefault();
        if (this.searchResults.length) {
          this.searchActiveIndex = Math.max(this.searchActiveIndex - 1, 0);
          this.scrollSearchActive();
        }
      } else if (e.key === "Enter") {
        e.preventDefault();
        const r = this.searchResults[this.searchActiveIndex];
        if (r) this.openSearchResult(r);
      } else if (e.key === "Escape") {
        e.preventDefault();
        e.stopPropagation();
        this.closeSearch();
      }
    },
    scrollSearchActive() {
      this.$nextTick(() => {
        const box = this.$refs.searchResults;
        const els = box ? box.querySelectorAll(":scope > button") : [];
        const el = els[this.searchActiveIndex];
        if (el && el.scrollIntoView) el.scrollIntoView({ block: "nearest" });
      });
    },
    openSearchResult(r) {
      if (!r) return;
      this.closeSearch();
      this.searchQuery = "";
      this.searchResults = [];
      this.searchHighlightId = r.message.id;
      const ch = this.currentChannel();
      if (ch && r.slug === ch.slug) {
        this.$router.replace(this.threadUrl(r.rootId));
      } else {
        this.$router.replace("/channels/" + r.slug + "?thread=" + encodeURIComponent(r.rootId));
      }
      this.highlightMessage(r.message.id);
    },
};
