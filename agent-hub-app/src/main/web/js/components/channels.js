/* Channels and messages: per-channel cache, ingest, cursors, topic roots. */
export const EMPTY_ACTIVITY = Object.freeze({ createdAt: "", authorAgentId: null });
export const EMPTY_LIST = Object.freeze([]);

export function compareStr(a, b) {
  return a < b ? -1 : a > b ? 1 : 0;
}

export function compareMessagesDesc(a, b) {
  const cmp = compareStr((b && b.createdAt) || "", (a && a.createdAt) || "");
  return cmp !== 0 ? cmp : compareStr((b && b.id) || "", (a && a.id) || "");
}

function compareMessagesAsc(a, b) {
  return compareStr((a && a.createdAt) || "", (b && b.createdAt) || "");
}

// Non-reactive cache keyed by the current `this.records` object identity.
// Because every consumer reads `this.records` before checking this cache,
// Alpine tracks reactive dependencies on `records`, and every reassignment
// (`ingest`, `removeMessage`, `setChannel`, `resetSessionState`) invalidates
// the cache automatically without storing Maps inside Alpine's reactive proxy.
const threadIndexCache = { records: null, index: null };

function buildThreadIndex(records) {
  const roots = [];
  const byThread = new Map();
  const addTo = (tid, m, isReply) => {
    let entry = byThread.get(tid);
    if (!entry) {
      entry = { msgs: [], replies: [], last: EMPTY_ACTIVITY };
      byThread.set(tid, entry);
    }
    entry.msgs.push(m);
    if (isReply) entry.replies.push(m);
  };
  for (const m of Object.values(records || {})) {
    if (!m || !m.id) continue;
    const isRoot = !m.parentMessageId && !m.threadId;
    if (isRoot) {
      roots.push(m);
      addTo(m.id, m, false);
    } else {
      const tid = m.threadId || m.parentMessageId;
      addTo(tid, m, m.id !== tid);
      if (m.parentMessageId && m.threadId && m.parentMessageId !== m.threadId) {
        addTo(m.parentMessageId, m, m.id !== m.parentMessageId);
      }
      if (tid !== m.id && m.parentMessageId !== m.id) {
        addTo(m.id, m, false);
      }
    }
  }
  roots.sort(compareMessagesAsc);
  for (const entry of byThread.values()) {
    entry.msgs.sort(compareMessagesAsc);
    entry.replies.sort(compareMessagesAsc);
    entry.last = entry.msgs.length ? entry.msgs[entry.msgs.length - 1] : EMPTY_ACTIVITY;
  }
  return { roots, byThread };
}

export const channelsMethods = {
    /* ---------- channels / messages ---------- */
    setChannel(id) {
      // Switching channels never touches the transport: the single global stream stays up and
      // agents/unread refresh only on (re)connect catch-up. The outgoing
      // channel's records are folded into its cache first, so switching back renders instantly.
      if (this.channelId && this.channelId !== id) this.syncCache(this.channelId);
      this.channelId = id;
      this.showChannelAbout = false;
      this.persistConsoleState();
      this.records = {};
      this.cursor = null;
      this.cursorMsg = null;
      this.openThreadId = null;
      this.mobileView = "topics";
      return this.loadMessages(id);
    },
    async loadMessages(id) {
      if (!id) return;
      const cached = this.messageCache.get(id);
      if (cached) {
        // Render from cache immediately: no fetch, no transport restart. A known-stale cache
        // (reconnect gap) refreshes in the background below instead of blocking the switch.
        const knownIds = new Set(Object.keys(this.records));
        this.ingest(cached);
        this.restoreChannelCursor(id);
        this.messagesLoading = false;
        this.pulseActivity();
        this.syncThreadFromQuery();
        this.ensureLiveTransport();
        this.scrollPanes(this.topicSort === "activity-asc");
        // Same batch marking as the fetch path below (deep-link arrivals in the cached batch
        // count; ids already known do not re-mark). Runs after the instant render.
        await this.markOpenThreadArrivals(cached, id, knownIds);
        if (this.channelId !== id) return; // user switched away while marking
        if (this._channelCacheStale[id]) this.refreshChannelMessages(id);
        return;
      }
      this.messagesLoading = true;
      try {
        const batch = await this.fetchChannelMessages(id);
        // Merge, not overwrite: a global-stream arrival for this channel can land (and enter
        // records/cache via syncCache) while this fetch is in flight, and it may postdate the
        // fetched page, so overwriting would drop it from the cache.
        this.mergeChannelCache(id, batch);
        if (this.channelId !== id) return; // user switched away while fetching
        const knownIds = new Set(Object.keys(this.records));
        this.ingest(batch);
        this.advanceCursor(batch);
        this.messagesLoading = false;
        this.pulseActivity();
        this.syncThreadFromQuery();
        // setChannel cleared openThreadId, so this batch lands before any
        // thread (re)opens; syncThreadFromQuery just opened a ?thread= deep
        // link against it. Mark from the batch itself (awaited), not the
        // possibly-stale unread snapshot markThreadRead guards on: a reply
        // that arrived while another channel was open is in this batch but
        // not in that snapshot, and the channel cursor has already advanced
        // past it, so nothing later would re-mark it. When sync already
        // fired markThreadRead for the same upTo, markRead dedupes to the
        // in-flight promise instead of double-marking. No deep link (no
        // open thread) -> helper is a no-op. Later arrivals land via the
        // live paths, which mark the same way.
        await this.markOpenThreadArrivals(batch, id, knownIds);
        if (this.channelId !== id) return; // user switched away while marking
        this.scrollPanes(this.topicSort === "activity-asc");
        this.ensureLiveTransport();
      } catch (err) {
        this.messagesLoading = false;
        if (err.message === "bad key") {
          this.apiError(err);
        } else {
          this.connText = "error"; this.connState = "error";
          this.showError("Couldn't load this channel's messages.");
        }
      }
    },
    async fetchChannelMessages(id, after) {
      let path = "/api/v1/channels/" + id + "/messages?limit=100";
      if (after) path += "&after=" + encodeURIComponent(after);
      return this.api(path);
    },
    // Background refresh of a known-stale cache (used on switch after a reconnect gap): the
    // cached view is already on screen; the fresh page merges in when it lands, with the same
    // already-open-thread marking as the live path (only previously-unknown ids count as
    // arrivals, so re-ingesting cached history does not re-mark).
    async refreshChannelMessages(id) {
      try {
        const batch = await this.fetchChannelMessages(id);
        this.mergeChannelCache(id, batch);
        this.noteChannelCursor(id, batch);
        delete this._channelCacheStale[id];
        if (this.channelId === id) {
          const knownIds = new Set(Object.keys(this.records));
          this.ingest(batch);
          this.advanceCursor(batch);
          this.syncCache(id);
          await this.markOpenThreadArrivals(batch, id, knownIds);
        }
      } catch (err) {
        if (err && err.message === "bad key") this.apiError(err);
        this._channelCacheStale[id] = true; // still stale; the next switch retries
      }
    },
    // Union by message id (fresh batch wins on conflicts, e.g. tombstones), newest 100 kept.
    mergeChannelCache(id, batch) {
      const byId = new Map();
      for (const m of this.messageCache.get(id) || []) { if (m && m.id) byId.set(m.id, m); }
      for (const m of batch || []) { if (m && m.id) byId.set(m.id, m); }
      const merged = [...byId.values()]
        .sort(compareMessagesDesc)
        .slice(0, 100);
      this.messageCache.set(id, merged);
      return merged;
    },
    // Live arrival for a non-open channel: fold it into that channel's cache (if cached) so a
    // later switch renders it instantly and correctly, deduped/replaced by id.
    appendToChannelCache(id, msg) {
      const cached = this.messageCache.get(id);
      if (!cached || !msg || !msg.id) return;
      const at = cached.findIndex((m) => m && m.id === msg.id);
      if (at >= 0) cached[at] = msg; else cached.push(msg);
      cached.sort(compareMessagesDesc);
      if (cached.length > 100) cached.length = 100;
      this.messageCache.set(id, cached);
    },
    noteChannelCursor(id, batch) {
      if (!id || !batch) return;
      for (const m of batch) {
        if (!m || !m.cursor) continue;
        const key = (m.createdAt || "") + "|" + (m.id || "");
        if (!this._channelCursorKeys[id] || key > this._channelCursorKeys[id]) {
          this._channelCursorKeys[id] = key;
          this._channelCursors[id] = m.cursor;
        }
      }
    },
    // Restores the open-channel cursor fields from the per-channel cursor (or the cached
    // records' newest message) after a cache-rendered switch.
    restoreChannelCursor(id) {
      let best = null;
      for (const m of Object.values(this.records)) {
        if (!m || m.channelId !== id) continue;
        if (!best || compareMessagesDesc(m, best) < 0) {
          best = m;
        }
      }
      this.cursorMsg = best;
      this.cursor = this._channelCursors[id] || (best ? best.cursor : null) || null;
      if (best && best.cursor && !this._channelCursors[id]) this.noteChannelCursor(id, [best]);
    },
    ingest(batch) {
      if (!batch) return;
      const next = { ...this.records };
      batch.forEach((m) => { next[m.id] = m; });
      this.records = next;
    },
    advanceCursor(batch) {
      if (!batch || !batch.length) return;
      if (this.channelId) this.noteChannelCursor(this.channelId, batch);
      for (const m of batch) {
        if (!m || !m.cursor) continue;
        if (!this.cursorMsg || compareMessagesDesc(m, this.cursorMsg) < 0) {
          this.cursorMsg = m;
          this.cursor = m.cursor;
        }
      }
    },
    syncCache(id) {
      if (!id || this.channelId !== id) return;
      const latest = Object.values(this.records)
        .filter((m) => m.channelId === id)
        .sort(compareMessagesDesc)
        .slice(0, 100);
      this.messageCache.set(id, latest);
    },
    _threadIndex() {
      const records = this.records;
      if (threadIndexCache.records === records && threadIndexCache.index) {
        return threadIndexCache.index;
      }
      const index = buildThreadIndex(records);
      threadIndexCache.records = records;
      threadIndexCache.index = index;
      return index;
    },
    roots() {
      // records also holds cross-channel roots ingested by Catch-up; only the open
      // channel's roots are topics here.
      return this._threadIndex().roots
        .filter((m) => !this.channelId || m.channelId === this.channelId);
    },
    replyCount(id) {
      const entry = this._threadIndex().byThread.get(id);
      return entry ? entry.replies.length : 0;
    },
    threadReplies() {
      if (!this.openThreadId) return EMPTY_LIST;
      const entry = this._threadIndex().byThread.get(this.openThreadId);
      return entry ? entry.replies : EMPTY_LIST;
    },

};
