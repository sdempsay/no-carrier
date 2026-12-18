/* Local unread state: maintained from SSE message events, read over REST
 * only on load/catch-up and superseding marks (see ARCHITECTURE 10b). */
import { compareMessagesDesc, compareStr } from "./channels.js";

export const unreadMethods = {
    /* ---------- local unread state (maintained from SSE, read only on catch-up) ---------- */
    _unreadKey(m) {
      return (m && m.createdAt ? m.createdAt : "") + "|" + (m && m.id ? m.id : "");
    },
    _noteReadCursorKey(channelId, key) {
      if (!key || key === "|") return;
      if (!this._unreadReadCursorByChannel[channelId]
        || key > this._unreadReadCursorByChannel[channelId]) {
        this._unreadReadCursorByChannel[channelId] = key;
      }
    },
    _noteReadCursor(channelId, msg) {
      this._noteReadCursorKey(channelId, this._unreadKey(msg));
    },
    // Replace one channel's unread entry (msgs empty removes it) and, once a
    // server snapshot is known, keep unreadTotal in step with the entries.
    _setUnreadEntry(channelId, msgs) {
      const cid = String(channelId);
      const ch = (this.channels || []).find((c) => String(c.id) === cid);
      const next = [];
      let found = false;
      for (const c of this.unreadChannels || []) {
        if (String(c.channelId) === cid) {
          found = true;
          if (msgs.length) next.push({ ...c, slug: c.slug || (ch ? ch.slug : ""), messages: msgs });
        } else {
          next.push(c);
        }
      }
      if (!found && msgs.length) {
        next.push({ channelId: cid, slug: ch ? ch.slug : "", messages: msgs });
      }
      this.unreadChannels = next;
      if (this.unreadLoaded) {
        this.unreadTotal = next.reduce((n, c) => n + (c.messages ? c.messages.length : 0), 0);
      }
    },
    // Apply one delivered message to local unread state (mirrors the server
    // sweep's exclusions): summaries, archived messages, and suppress-unread
    // messages (e.g. a restored archive sets the flag and unarchive leaves it)
    // never count, a tombstone only replaces an already-counted message, own
    // messages never count (sendCurrent also marks them read server-side),
    // and arrivals at or below this client's local read cursor are read
    // echoes. Oldest 100 per channel are kept, matching the server sweep, which
    // slices the oldest `limit` unread so a cursor advance never skips older unread.
    noteUnreadMessage(msg, channelId) {
      if (!msg || !msg.id || !channelId) return;
      const cid = String(channelId);
      const entry = (this.unreadChannels || []).find((c) => String(c.channelId) === cid);
      const messages = entry && entry.messages ? entry.messages : [];
      if (msg.kind === "system" || msg.archived || msg.suppressUnread) {
        if (entry) this._setUnreadEntry(cid, messages.filter((m) => m.id !== msg.id));
        // Evict the stash copy too: while the channel is removed the live
        // entry is empty, so pruning it alone would let the stale pre-hide
        // stash copy resurrect at restore (its own flags still pass there).
        const stashed = this._removedChannelUnread[cid];
        if (stashed && stashed.length) {
          this._removedChannelUnread[cid] = stashed.filter((m) => m.id !== msg.id);
        }
        return;
      }
      if (messages.some((m) => m.id === msg.id)) {
        this._setUnreadEntry(cid, messages.map((m) => (m.id === msg.id ? msg : m)));
        return;
      }
      if (msg.deleted || msg.removal) return;
      if (this.agentId && msg.authorAgentId === this.agentId) return;
      const readKey = this._unreadReadCursorByChannel[cid];
      if (readKey && this._unreadKey(msg) <= readKey) return;
      const msgs = [...messages, msg];
      msgs.sort(compareMessagesDesc);
      // msgs is newest-first; keep the oldest 100 (the tail), as the server sweep does.
      this._setUnreadEntry(cid, msgs.slice(-100));
    },
    // Local counterpart of a successful mark_read POST: drop this channel's
    // unread messages at or below upTo (for the null mark-channel-read form,
    // drop only the ids captured before the POST) and remember the read
    // cursor so a late echo of a just-read message cannot resurrect the
    // badge. Returns true only when the cursor advanced to the exact key of
    // a known upTo target. The null form cannot prove the server cursor: the
    // server sets its cursor from the newest message it had loaded when it
    // processed the POST, so an arrival noted locally during the POST flight
    // (explicit marks do not run on the SSE chain) may be genuinely unread
    // even though it sits in the local list by prune time. The null prune
    // therefore advances the local cursor only to the newest key captured
    // BEFORE the POST (capturedBeforeMark, from _captureUnreadBeforeMark)
    // and removes only the captured ids, leaving during-flight arrivals in
    // place for the forced re-read's snapshot to judge: they are present at
    // that fetch's start, so the snapshot — not the merge — is authoritative
    // for them, and a genuinely unread one stays above the capped cursor in
    // the fresh snapshot — subject to one narrow caveat mirroring the
    // architecture note: that assumes the captured newest still counts when
    // the server loads messages to resolve the mark, but the server skips
    // hidden messages (summaries, archived, suppress-unread), so a captured
    // message archived mid-flight can make the server cursor fall back below
    // the captured key, and a same-timestamp arrival whose id tiebreaks below
    // the captured message's id (but above that fallback) then sits at or
    // below the capped local cursor and is dropped by the snapshot filter
    // despite still being unread server-side. The captured key may still lag
    // the server cursor when the local list was empty or incomplete (e.g.
    // this channel's newest server message was never noted locally), and the
    // target-not-found fallback below knows no key at all, so both return
    // false: a snapshot computed before the POST could still carry entries
    // above the local cursor, and the caller must supersede any in-flight
    // fetch with a fresh one instead of trusting local state. Without a
    // capture the null prune removes nothing and advances nothing (the caller
    // always captures; this is only the conservative fallback). If the forced
    // fetch fails, preserved during-flight arrivals stay displayed until the
    // next successful catch-up judges them.
    pruneUnreadThrough(channel, upTo, capturedBeforeMark) {
      if (!channel) return false;
      const ch = (this.channels || []).find((c) => c.slug === channel || String(c.id) === String(channel));
      const cid = ch ? String(ch.id) : String(channel);
      const entry = (this.unreadChannels || []).find((c) => String(c.channelId) === cid || c.slug === channel);
      const messages = entry && entry.messages ? entry.messages : [];
      if (!upTo) {
        const captured = capturedBeforeMark
          ? (capturedBeforeMark.get(cid) || (entry && entry.channelId ? capturedBeforeMark.get(String(entry.channelId)) : null))
          : null;
        if (captured && captured.newestKey) this._noteReadCursorKey(cid, captured.newestKey);
        this._setUnreadEntry(cid, captured
          ? messages.filter((m) => !captured.ids.has(m.id))
          : messages);
        return false;
      }
      let target = messages.find((m) => m.id === upTo) || (this.records ? this.records[upTo] : null) || null;
      if (!target && this.messageCache) {
        const cached = this.messageCache.get(cid) || [];
        target = cached.find((m) => m && m.id === upTo) || null;
      }
      if (target && target.createdAt) {
        this._noteReadCursor(cid, target);
        const key = this._unreadKey(target);
        this._setUnreadEntry(cid, messages.filter((m) => this._unreadKey(m) > key));
        return true;
      }
      if (entry) {
        this._setUnreadEntry(cid, messages.filter((m) => m.id !== upTo));
      }
      return false;
    },
    // Mark-all counterpart of the null prune above: remove only the ids
    // captured before the POST and advance each channel's cursor only to its
    // captured newest key. Arrivals noted during the POST flight (which the
    // server may not have loaded when it set that channel's cursor) survive
    // for the forced re-read's snapshot to judge as fetch-start entries;
    // a channel with no capture keeps its during-flight entries and its
    // prior cursor. Without a capture nothing is removed or advanced (the
    // caller always captures; conservative fallback only).
    clearUnreadLocally(capturedBeforeMark) {
      for (const c of [...(this.unreadChannels || [])]) {
        if (!c || !c.channelId) continue;
        const cid = String(c.channelId);
        const captured = capturedBeforeMark ? capturedBeforeMark.get(cid) : null;
        if (captured && captured.newestKey) this._noteReadCursorKey(cid, captured.newestKey);
        this._setUnreadEntry(cid, captured
          ? (c.messages || []).filter((m) => !captured.ids.has(m.id))
          : (c.messages || []));
      }
      if (this.unreadLoaded) {
        this.unreadTotal = (this.unreadChannels || []).reduce((n, c) => n + (c.messages ? c.messages.length : 0), 0);
      }
    },
    // Snapshot local unread state BEFORE a mark POST is sent: per channel, the
    // ids present and the newest key among them. Explicit marks do not run on
    // the SSE chain, so an arrival can be noted while the POST is in flight —
    // after the server processed the mark but before the client prune runs.
    // Capturing first (synchronously, before the POST await) keeps such
    // during-flight arrivals out of the superseding-mark cursor and out of
    // the ids the prune removes. A null channel captures every channel
    // (mark-all).
    _captureUnreadBeforeMark(channel) {
      const captured = new Map();
      const ch = channel
        ? ((this.channels || []).find((c) => c.slug === channel || String(c.id) === String(channel)) || null)
        : null;
      const cid = channel ? (ch ? String(ch.id) : String(channel)) : null;
      for (const c of this.unreadChannels || []) {
        if (!c || !c.channelId) continue;
        const entryCid = String(c.channelId);
        if (cid && entryCid !== cid && c.slug !== channel) continue;
        const ids = new Set();
        let newestKey = null;
        for (const m of c.messages || []) {
          if (m && m.id) ids.add(m.id);
          const key = this._unreadKey(m);
          if (key && key !== "|" && (!newestKey || key > newestKey)) newestKey = key;
        }
        captured.set(entryCid, { ids, newestKey });
      }
      return captured;
    },
    // Unread REST reads: initial load, the (re)connect catch-up, and the one
    // superseding re-read after an explicit mark whose local prune could not
    // prove an exact cursor (see markRead/markAllRead).
    // Same recipe as the agents/me and status calls: this.api + bad-key handling.
    // Failures other than a bad key keep the last known counts; the next catch-up tries again.
    // Resolves true only when a snapshot was applied; a failed or superseded
    // fetch resolves falsy (forced callers, which bypass coalescing, use this).
    async loadUnread(options) {
      // Coalesced by default: join in-flight, else reuse a recent snapshot
      // as-is. {force:true} bypasses the recent-snapshot reuse. No trailing
      // fetch is scheduled: while the stream is open, arrivals update local
      // unread state (noteUnreadMessage), so a coalesced call never owes a
      // second REST read at the window's end.
      const force = !!(options && options.force);
      if (!force) {
        if (this._unreadInFlight) return this._unreadInFlight;
        if (this._unreadLastLoadedAt && Date.now() - this._unreadLastLoadedAt < this._unreadCoalesceMs) {
          return;
        }
      }
      const gen = ++this._unreadGen;
      // Local unread ids at fetch start. An entry noted via SSE while this
      // GET is in flight is absent here (and may be absent from the server
      // snapshot, which was computed before it landed); entries already
      // present locally are recorded here, so the snapshot stays
      // authoritative for them below — only post-start arrivals merge back.
      const localAtFetchStart = new Set();
      for (const c of this.unreadChannels || []) {
        for (const m of (c && c.messages) || []) {
          if (m && m.id && c.channelId) localAtFetchStart.add(String(c.channelId) + "|" + m.id);
        }
      }
      const task = (async () => {
        try {
          const res = await this.api("/api/v1/agents/me/unread?limit=100");
          // Latest-only: a forced fetch may have superseded this one; don't overwrite it.
          if (gen !== this._unreadGen) return;
          // Merge, don't wholesale-replace: a forced catch-up (every reconnect
          // open) would otherwise overwrite a message noted locally while
          // this GET was in flight and absent from its snapshot, losing the
          // badge until the next catch-up.
          // Preserve only post-fetch-start local arrivals absent from the
          // snapshot, and only while they still pass the exclusions
          // noteUnreadMessage applies (system/archived/suppress-unread, and
          // above the local read cursor). Entries the snapshot legitimately
          // excludes (already read before the fetch, etc.) were present at
          // fetch start, so they are not resurrected.
          const mergedChannels = [];
          const mergedByChannel = new Map();
          for (const c of res && res.channels ? res.channels : []) {
            // Read-during-flight guard: the snapshot may have been computed
            // before a mark_read POST that landed while this GET was in
            // flight, so it can still carry entries the user has since read
            // (pruneUnreadThrough has advanced the local read cursor past
            // them). Drop snapshot entries at/below that cursor — the same
            // comparison the merge below uses for preserved entries — so
            // they do not resurrect. With no local cursor for the channel,
            // every snapshot entry is kept. Superseding (null/mark-all) marks
            // cap that cursor at the newest key captured before their POST, so
            // an entry the server left unread (above its own cursor, hence
            // above the capped local cursor) is kept here.
            const cid = String((c && c.channelId) || "");
            const snapshotReadKey = cid ? this._unreadReadCursorByChannel[cid] : null;
            const snapshotMessages = (((c && c.messages) || []).filter((m) => {
              return !snapshotReadKey || this._unreadKey(m) > snapshotReadKey;
            }));
            if (!snapshotMessages.length) continue;
            const entry = { ...c, messages: snapshotMessages };
            mergedChannels.push(entry);
            mergedByChannel.set(String(c.channelId), entry);
          }
          for (const local of this.unreadChannels || []) {
            const cid = String((local && local.channelId) || "");
            if (!cid) continue;
            const readKey = this._unreadReadCursorByChannel[cid];
            const preserved = ((local && local.messages) || []).filter((m) => {
              if (!m || !m.id) return false;
              if (localAtFetchStart.has(cid + "|" + m.id)) return false;
              if (m.kind === "system" || m.archived || m.suppressUnread) return false;
              if (readKey && this._unreadKey(m) <= readKey) return false;
              const target = mergedByChannel.get(cid);
              return !(target && (target.messages || []).some((sm) => sm.id === m.id));
            });
            if (!preserved.length) continue;
            const target = mergedByChannel.get(cid);
            if (target) {
              const msgs = [...(target.messages || []), ...preserved];
              msgs.sort(compareMessagesDesc);
              // Keep the oldest 100, as the server sweep and noteUnreadMessage do.
              target.messages = msgs.slice(-100);
            } else {
              preserved.sort(compareMessagesDesc);
              const entry = { channelId: cid, slug: local.slug || "", messages: preserved.slice(-100) };
              mergedChannels.push(entry);
              mergedByChannel.set(cid, entry);
            }
          }
          this.unreadChannels = mergedChannels;
          this.unreadTotal = mergedChannels.reduce((n, c) => n + (c.messages ? c.messages.length : 0), 0);
          // Snapshot is known from here on: thread-open marking may skip
          // already-read threads. Until a fetch succeeds, opens still mark.
          this.unreadLoaded = true;
          this._unreadLastLoadedAt = Date.now();
          return true;
        } catch (err) {
          if (gen !== this._unreadGen) return;
          if (err.message === "bad key") this.apiError(err);
          // Non-auth failures stay silent here: this runs only on catch-up, so a
          // toast would repeat every reconnect. Counts stay put until the next catch-up.
        }
      })();
      this._unreadInFlight = task;
      try {
        return await task;
      } finally {
        if (this._unreadInFlight === task) this._unreadInFlight = null;
      }
    },
    async markRead(channel, upTo) {
      if (!channel) return;
      if (!this._markingRead) this._markingRead = new Map();
      const flightKey = channel + ":" + (upTo || "");
      // Already marking this exact spot: hand back the in-flight promise so
      // awaiting callers (open-thread arrival marking) settle only after its
      // POST + local unread prune, instead of racing ahead of it.
      const inFlight = this._markingRead.get(flightKey);
      if (inFlight) return inFlight;
      const task = (async () => {
        try {
          // Capture before the POST (this async body runs synchronously up to
          // the await, so no SSE arrival can interleave between capture and
          // send): arrivals noted during the flight stay out of the null
          // prune's cursor and removal set below.
          const capturedBeforeMark = this._captureUnreadBeforeMark(channel);
          await this.api("/api/v1/agents/me/mark_read", {
            method: "POST",
            body: JSON.stringify(upTo ? { channel, upTo } : { channel }),
          });
          // Known-target marks (thread open/arrivals, own send) prune locally
          // only: re-reading unread here refetched on every mark. When prune
          // could not advance to an exact cursor (null upTo: the explicit
          // mark-channel-read form, whose server cursor may exceed the
          // pre-POST capture when the local list was incomplete; unknown
          // target: no local key at all), an in-flight snapshot computed
          // before this POST could resurrect entries above the local cursor,
          // so supersede it with one forced re-read. The generation guard
          // discards the stale snapshot; the fresh one is computed after this
          // POST landed, so it cannot carry entries the server marked read
          // when it processed the POST. The null prune removed only ids
          // captured before the POST and capped its cursor at the captured
          // newest key: an arrival noted during the flight survives the
          // prune and is present at the forced fetch's start, whether the
          // server had loaded it by processing time (hence read
          // server-side) or not (hence genuinely unread) — note-vs-
          // processing timing alone cannot tell which, since a delayed
          // delivery can be noted after processing yet have been loaded
          // before it. The fresh snapshot decides each such arrival:
          // present in it if the server left it unread, absent and dropped
          // as a fetch-start entry if the server had loaded it. If the forced
          // fetch fails, preserved during-flight arrivals stay displayed
          // until the next successful catch-up judges them (a read echo may
          // overcount transiently; a genuine arrival is never dropped). This
          // is one read per explicit mark, never a periodic refetch.
          const cursorKnown = this.pruneUnreadThrough(channel, upTo, capturedBeforeMark);
          if (!upTo || !cursorKnown) await this.loadUnread({ force: true });
        } catch (err) {
          this.apiError(err, "Couldn't mark as read.");
        } finally {
          this._markingRead.delete(flightKey);
        }
      })();
      this._markingRead.set(flightKey, task);
      return task;
    },
    markThreadRead(topicId) {
      const ch = this.currentChannel();
      const topic = this.records[topicId];
      const msgs = this.threadMessages(topicId);
      if (!ch || !topic || !msgs.length) return;
      // Nothing to mark when the thread is already read (e.g. restored from the
      // URL on load) — don't fire a mark_read the server would only reject/no-op.
      // But until the first unread fetch has settled we can't know that, and
      // opening a thread is explicit intent to mark it read, so fire anyway.
      if (this.unreadLoaded && !this.topicHasUnread(topic)) return;
      this.markRead(ch.slug, msgs[msgs.length - 1].id);
    },
    // Arrival marking for the already-open thread. Driven by the batch
    // itself — ids not known before this ingest whose threadId /
    // parentMessageId (or id, for the root) is the open thread — not by the
    // last unread snapshot: that snapshot may not include the arrival yet,
    // so topicHasUnread/markThreadRead would wrongly skip the mark, and a
    // stale unread snapshot applied after the mark could resurrect the badge.
    // Callers await this (markRead prunes local unread itself). The upTo target keeps the
    // channel-scoped semantics markThreadRead uses on open: the open
    // thread's latest message once the batch is ingested. Returns false
    // (nothing marked) when no thread is open, the batch is for another
    // channel, or it carries no new message for the open thread.
    async markOpenThreadArrivals(batch, channelId, knownIds) {
      if (!batch || !batch.length || !this.openThreadId) return false;
      if (channelId && this.channelId !== channelId) return false;
      const tid = this.openThreadId;
      const known = knownIds || new Set();
      const arrivals = batch.filter((m) => m && m.id && !known.has(m.id)
        && (m.id === tid || m.threadId === tid || m.parentMessageId === tid));
      if (!arrivals.length) return false;
      const ch = this.currentChannel();
      if (!ch) return false;
      const msgs = this.threadMessages(tid);
      const upTo = msgs.length ? msgs[msgs.length - 1].id : arrivals[arrivals.length - 1].id;
      await this.markRead(ch.slug, upTo);
      return true;
    },
    async markAllRead() {
      try {
        // Capture before the POST (see markRead): the clear below may only
        // remove these ids and advance cursors only to these keys.
        const capturedBeforeMark = this._captureUnreadBeforeMark(null);
        await this.api("/api/v1/agents/me/mark_read", { method: "POST", body: JSON.stringify({ all: true }) });
        this.clearUnreadLocally(capturedBeforeMark);
        // The capture may be empty or incomplete (and absent for channels
        // never noted locally), so an in-flight snapshot computed before this
        // POST could resurrect any channel. Supersede it with one forced
        // re-read (see markRead): the generation guard discards the stale
        // snapshot and the fresh one, computed after the POST, carries none
        // of the entries the server marked read. An arrival noted during the
        // POST flight survives the clear and is present at the forced
        // fetch's start, whether the server had loaded it by processing
        // time (hence read server-side) or not (hence genuinely unread) —
        // note-vs-processing timing alone cannot tell which, since a
        // delayed delivery can be noted after processing yet have been
        // loaded before it. The fresh snapshot decides each: present in
        // it if the server left it unread, absent and dropped as a
        // fetch-start entry if the server had loaded it. If the forced
        // fetch fails, preserved during-flight arrivals stay displayed
        // unjudged until the next successful catch-up, so the preview
        // below reflects this fetch's outcome. That outcome is also falsy
        // when this forced fetch is superseded by a later one (a superseded
        // fetch resolves falsy), so the preview may say it couldn't refresh
        // unread even if that superseding fetch then succeeds — conservative:
        // it reports this fetch, not the superseding one's eventual result.
        const unreadRefreshed = await this.loadUnread({ force: true });
        this.previewAction(unreadRefreshed ? "Marked all read." : "Marked all read, but couldn't refresh unread.");
      } catch (err) {
        this.apiError(err, "Couldn't mark as read.");
      }
    },
    rootsFiltered() {
      let list = this.roots().filter((t) => this.showArchivedTopics || !this.isArchivedTopic(t.id));
      const act = (t) => this.lastActivityOf(t.id).createdAt || "";
      const byCreated = (a, b) => compareStr(a.createdAt || "", b.createdAt || "");
      switch (this.topicSort) {
        case "activity-desc": list.sort((a, b) => compareStr(act(b), act(a))); break;
        case "activity-asc": list.sort((a, b) => compareStr(act(a), act(b))); break;
        case "newest": list.sort((a, b) => byCreated(b, a)); break;
        case "replies": list.sort((a, b) => (this.replyCount(b.id) - this.replyCount(a.id)) || compareStr(act(b), act(a))); break;
        case "author": list.sort((a, b) => (this.who(a.authorAgentId) || "").localeCompare(this.who(b.authorAgentId) || "")); break;
        default: list.sort(byCreated);
      }
      // Pinned topics always float to the top (stable sort keeps the order above within each group).
      list.sort((a, b) => (this.isPinnedTopic(b.id) ? 1 : 0) - (this.isPinnedTopic(a.id) ? 1 : 0));
      return list;
    },
    isPinnedTopic(id) { return !!id && this.pinnedTopicIds.includes(id); },
    togglePinTopic(id) {
      if (!id) return;
      this.pinnedTopicIds = this.isPinnedTopic(id)
        ? this.pinnedTopicIds.filter((x) => x !== id)
        : [id, ...this.pinnedTopicIds];
      this.persistConsoleState();
    },
    isArchivedTopic(id) { return !!id && this.archivedTopicIds.includes(id); },
    archiveTopic(id) {
      if (!id) return;
      if (!this.isArchivedTopic(id)) this.archivedTopicIds = [...this.archivedTopicIds, id];
      this.persistConsoleState();
      if (this.openThreadId === id && !this.showArchivedTopics) this.closeThread();
      this.previewAction("Topic archived in this browser. Server archiving is #24.");
    },
    unarchiveTopic(id) {
      this.archivedTopicIds = this.archivedTopicIds.filter((x) => x !== id);
      this.persistConsoleState();
      this.previewAction("Topic unarchived in this browser.");
    },

};
