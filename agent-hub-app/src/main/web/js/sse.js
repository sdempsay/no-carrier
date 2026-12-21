/* SSE transport: the single global sse.js stream (see ARCHITECTURE 10b) and
 * the focus/visibility regain path that recovers it. The sse.js client itself
 * lives in sseTransport below, never on the reactive component: Alpine proxies
 * plain objects read back off the component, so transport guards compare only
 * the _sseLinkSeq/streamGen primitives and the client is never proxied or
 * identity-compared. There is one console component instance per page, as
 * before. Methods run with the component as `this`. */
import { compareMessagesDesc } from "./components/channels.js";

export const sseTransport = { client: null };

export const sseMethods = {
    /* ---------- live transport: one global SSE stream (sse.js), no fallback ---------- */
    // stopPoll closes the stream and bumps streamGen to invalidate in-flight work.
    // (Name kept: every caller already routes (re)starts through startPoll.)
    stopPoll() {
      this.streamGen++;
      this.stopSse();
    },
    stopSse() {
      this._sseLinkSeq = 0;
      if (this._sseHeartbeatTimer) { clearInterval(this._sseHeartbeatTimer); this._sseHeartbeatTimer = null; }
      if (sseTransport.client) {
        const client = sseTransport.client;
        sseTransport.client = null;
        try { client.close(); } catch (e) { /* already closed */ }
      }
    },
    // Hard (re)start: stops any existing client, then starts a fresh one with the
    // current key's Authorization header.
    startPoll() {
      this.stopPoll();
      this.startLive();
    },
    startLive() {
      // The global stream is session-scoped, not channel-scoped: it needs only the key.
      if (!this.key || sseTransport.client) return;
      if (typeof SSE === "undefined") {
        this.connState = "error"; this.connText = "error";
        this.showError("Live updates unavailable (sse.js failed to load).");
        return;
      }
      try {
        this.startSse();
      } catch (e) {
        this.connState = "error"; this.connText = "error";
      }
    },
    // Ensures the single SSE connection exists. Channel switches call this (via
    // loadMessages) and must not tear down a healthy global stream or refetch
    // anything; between sse.js retries the client object still exists, so this
    // is a no-op and the library's own schedule governs.
    ensureLiveTransport() {
      if (!this.key) return;
      if (sseTransport.client) return; // alive, connecting, or reconnect scheduled by sse.js
      this.startPoll();
    },
    // Healthy = an sse.js client exists (connected, connecting, or between its
    // automatic retries). Focus regain recovers only a genuinely dead transport.
    liveTransportHealthy() {
      return !!sseTransport.client;
    },
    ensureHeartbeatTimer(seq) {
      if (this._sseHeartbeatTimer) return;
      this._sseHeartbeatTimer = setInterval(() => { if (seq === this._sseLinkSeq) this.sendHeartbeat(); }, this._sseHeartbeatMs);
    },
    markChannelCachesStaleExceptOpen() {
      for (const cid of this.messageCache.keys()) {
        if (cid !== this.channelId) this._channelCacheStale[cid] = true;
      }
    },
    // (Re)connect resync for the global form (no server replay): other channels' caches are
    // known-stale until their next switch refreshes them; the open channel catches up via
    // REST after its cursor, once, with the usual arrival marking. Runs inside the queued
    // catch-up task (_runCatchUpFetches) on reconnect opens and on a first open that did
    // not release loadAll's bounded wait (see startSse), never on a first open that released
    // it: that subscription predates the snapshot, so the gap is already covered by the
    // snapshot plus the events buffered during load, and re-running this would only
    // duplicate the initial fetches (the after-cursor fetch dedupes by id/cursor, so it was
    // harmless, but agents/unread/channels re-reads were pure duplication). The queue task's
    // loadUnread is this catch-up's one unread read; the batch is applied to local unread
    // state here instead of re-reading.
    async onLiveReconnected() {
      this.markChannelCachesStaleExceptOpen();
      const id = this.channelId;
      if (!id) return;
      try {
        const batch = await this.fetchChannelMessages(id, this.cursor);
        if (!batch || !batch.length) { delete this._channelCacheStale[id]; return; }
        for (const m of batch) this.noteUnreadMessage(m, id);
        if (this.channelId !== id) { this.mergeChannelCache(id, batch); this.noteChannelCursor(id, batch); return; }
        const knownIds = new Set(Object.keys(this.records));
        this.ingest(batch);
        this.advanceCursor(batch);
        this.syncCache(id);
        delete this._channelCacheStale[id];
        this.scrollPanes();
        await this.markOpenThreadArrivals(batch, id, knownIds);
      } catch (err) {
        if (err && err.message === "bad key") this.apiError(err);
        this._channelCacheStale[id] = true;
      }
    },
    startSse() {
      const gen = this.streamGen;
      const seq = ++this._sseSeq;
      this._sseLinkSeq = seq;
      const link = { gen, seq };
      this.connState = "connecting"; this.connText = "connecting";
      // One global stream for the whole session: no channel, no cursor in the URL
      // (the global form has no server replay; onLiveReconnected REST-catches-up
      // instead). sse.js rides XHR, so the key goes in the Authorization header
      // like every other API call — never in the URL. autoReconnect retries
      // forever on the library's schedule; the server's `retry: 3000` governs
      // the delay once the first bytes arrive (initial value here is 3000 too).
      const client = new SSE("/api/v1/events", {
        headers: { Authorization: "Bearer " + this.key, Accept: "text/event-stream" },
        autoReconnect: true,
        reconnectDelay: 3000,
        maxRetries: null,
        useLastEventId: true,
      });
      sseTransport.client = client;
      this.ensureHeartbeatTimer(seq);
      client.addEventListener("open", (ev) => {
        if (!this.isCurrentSseLink(link)) return;
        // sse.js fires open on header receipt, before status validation: a non-2xx
        // attempt (e.g. 401) must not flicker to listening or run refresh/catch-up;
        // the error handler that follows stops the client.
        if (ev && typeof ev.responseCode === "number" && (ev.responseCode < 200 || ev.responseCode >= 300)) return;
        this.connState = "listening"; this.connText = "listening";
        // Release loadAll's bounded wait for the first open, if it is still waiting,
        // and record that this open released it: the subscription now predates the
        // snapshot GETs loadAll issues next, so snapshot + buffered events cover this
        // open. (The timeout path clears the resolver and leaves the flag false, so a
        // late open after an expired wait does not claim that coverage; a 401 error
        // release also leaves it false.)
        if (this._sseFirstOpenResolve) {
          const resolveFirstOpen = this._sseFirstOpenResolve;
          this._sseFirstOpenResolve = null;
          this._sseFirstOpenReleasedWait = true;
          resolveFirstOpen();
        }
        const firstOpen = !this._sseOpenedOnce;
        this._sseOpenedOnce = true;
        this._sseOpenedSeq = seq;
        // Decision keys on _sseFirstOpenReleasedWait, not on load state alone:
        // - Reconnect opens always owe the catch-up: events published while
        //   disconnected were never delivered.
        // - A first open that released the wait needs none: its subscription predates
        //   the snapshot GETs and events buffered during the load drain after them,
        //   so snapshot + buffer cover the gap (the previous every-open catch-up
        //   re-fetched agents/unread/messages gratuitously).
        // - Any other first open owes the same one catch-up as a reconnect: the wait
        //   timed out, so the snapshot GETs were issued (and processed server-side)
        //   before this subscription landed, and publishes in between are in neither
        //   snapshot nor buffer. That holds mid-load too — keying only on
        //   _initialLoadPending/_initialSnapshotDone missed exactly that case — and
        //   after a failed load, where no snapshot ever landed. Mid-load it cannot
        //   run yet (the snapshot's wholesale assignments are still landing), so
        //   latch it for loadAll to run right after snapshot/drain; after the load,
        //   run it now (queued — see runSseCatchUp).
        if (!firstOpen) {
          // Mid-load reconnect while an uncovered first open already latched
          // its catch-up (_initialCatchUpOwed): that latched catch-up runs
          // after snapshot/drain with fetches issued then, covering this
          // reconnect gap too — queueing a second task here would run the
          // same fetch set twice. The latched run re-resolves the current
          // link at fire time (see _currentSseLink), so a mid-load restart
          // flapping through here (each mid-load restart's own reconnect
          // open suppressed the same way) coalesces into that one run
          // instead of stranding it on the superseded latched link. (On the
          // failed-load path the buffered tasks drop and the opened-stream
          // catch-up still fires from loadAll.) A restarted link that has
          // not opened by that fire resolves null there and is skipped, so
          // the next/current link's post-fire reconnect open runs the one
          // catch-up instead of a second (see _currentSseLink).
          if (!(this._initialLoadPending && this._initialCatchUpOwed)) {
            this.runSseCatchUp(link);
          }
        } else if (!this._sseFirstOpenReleasedWait) {
          if (this._initialLoadPending) {
            this._initialCatchUpOwed = true;
          } else {
            this.runSseCatchUp(link);
          }
        }
      });
      client.addEventListener("error", (ev) => {
        if (!this.isCurrentSseLink(link)) return;
        // A 401 means the key itself is dead (revoked/rotated server-side): retrying
        // with it forever would hammer the board, so stop and surface the bad key,
        // exactly as the REST paths do. Anything else is a drop: sse.js reconnects
        // on its own schedule — a stream that opened at least once shows
        // "reconnecting…", a first connect that has never opened stays "connecting".
        if (ev && ev.responseCode === 401) {
          // Release loadAll's first-open wait: the snapshot fetches will fail the same way.
          if (this._sseFirstOpenResolve) {
            const resolveFirstOpen = this._sseFirstOpenResolve;
            this._sseFirstOpenResolve = null;
            resolveFirstOpen();
          }
          this.onSseUnauthorized();
          return;
        }
        if (this._sseOpenedOnce) { this.connState = "connecting"; this.connText = "reconnecting…"; }
      });
      client.addEventListener("message", (ev) => this.queueSseEvent(link, () => this.onSseMessage(ev.data)));
      client.addEventListener("agent", (ev) => this.queueSseEvent(link, () => this.onSseAgent(ev.data)));
      client.addEventListener("channel", (ev) => this.queueSseEvent(link, () => this.onSseChannel(ev.data)));
      client.addEventListener("unread", (ev) => this.queueSseEvent(link, () => this.onSseUnread(ev.data)));
    },
    // The one REST catch-up a reconnect open (or an uncovered first open) owes: directory,
    // channel list, unread, heartbeat, plus the open channel's after-cursor messages
    // (onLiveReconnected). Every fetch runs as ONE task on the serialized chain, never
    // beside it: loadAgents/loadChannels assign wholesale, so a fetch fired alongside
    // the chain could land after a live rename/create applied through the chain and
    // erase it with a snapshot processed earlier. Queued, events arriving before the
    // task apply first (the fetches then start after them) and events arriving during
    // the fetches queue behind the task and apply after its wholesale assignments — no
    // live-applied state can be clobbered either way. During the initial load
    // queueSseEvent buffers the task instead, so a reconnect landing mid-load
    // sequences its catch-up after the snapshot and the drained buffer rather than
    // racing the snapshot's own wholesale assignments (the acute form of the race).
    // Forced unread: a catch-up must fetch exactly once, never coalesce away against a
    // snapshot younger than the coalesce window.
    runSseCatchUp(link) {
      this.queueSseEvent(link, () => this._runCatchUpFetches());
    },
    async _runCatchUpFetches() {
      await Promise.all([
        this.loadAgents(),
        this.loadChannels(),
        this.loadUnread({ force: true }),
      ]);
      this.sendHeartbeat();
      await this.onLiveReconnected();
    },
    onSseUnauthorized() {
      this.stopPoll();
      this.connState = "error"; this.connText = "bad key";
      this.keyMsg = "That key was rejected — try again.";
      this.showKey = true;
    },
    // True only for the newest client of the current generation (seq/gen, not identity).
    isCurrentSseLink(link) {
      return !!link && link.gen === this.streamGen && this._sseLinkSeq === link.seq;
    },
    // The link a catch-up fired now must run on, re-resolved at fire time
    // rather than captured when the catch-up was latched: a mid-load restart
    // (stopPoll/startSse) bumps gen/seq, stranding any captured link — its
    // queued task would drop silently at the link check in queueSseEvent
    // while the mid-load restart's own reconnect open was suppressed in
    // favour of the latched run (see startSse). Null when no stream is
    // current (stopped: the link seq is reset to 0) and when the current
    // link is a restarted stream that has not opened yet
    // (_sseOpenedSeq !== _sseLinkSeq): firing on it would queue the latched
    // catch-up on a subscription that does not exist yet, and the
    // next/current link's reconnect open after the fire would then queue a
    // second serialized catch-up. Skipping here loses nothing in either
    // case: the next/current link's reconnect open fires its own catch-up,
    // with fetches issued after its subscription lands — the one run,
    // deferred instead of fired here.
    _currentSseLink() {
      if (!this._sseLinkSeq || this._sseOpenedSeq !== this._sseLinkSeq) return null;
      return { gen: this.streamGen, seq: this._sseLinkSeq };
    },
    // Serialized in arrival order so awaited marking settles before the next ingest; stale links drop.
    queueSseEvent(link, fn) {
      // An event arriving while backgrounded proves the stream kept delivering
      // (see the stale condition in onPaneRegain).
      if (this._paneBackgrounded) this._paneSseEventWhileBackgrounded = true;
      // During the initial load the REST snapshot is still landing and assigns agents/channels
      // wholesale; applying now could be overwritten by that snapshot (or overwrite it with
      // data the snapshot fetch, processed later server-side, would have superseded). Buffer
      // and drain after loadAll settles — see loadAll.
      if (this._initialLoadPending) {
        this._bufferedSseEvents.push({ link, fn });
        return Promise.resolve();
      }
      const task = async () => {
        if (!this.isCurrentSseLink(link)) return;
        await fn();
      };
      this._sseChain = Promise.resolve(this._sseChain).catch(() => {}).then(task).catch(() => {});
      return this._sseChain;
    },
    async onSseMessage(data) {
      let parsed;
      try { parsed = JSON.parse(data); } catch (e) { return; }
      const msg = parsed && (parsed.message || parsed);
      if (!msg || !msg.id) return;
      // Route by the message's own channel (ApiMessageDto carries channelId; the global form
      // relies on it). No channelId at all can only be a scoped-form legacy frame for the
      // channel that was open when it was sent.
      const channelId = msg.channelId ? String(msg.channelId) : (this.channelId ? String(this.channelId) : null);
      if (!channelId) return;
      if (!msg.channelId) msg.channelId = channelId;
      this.noteChannelCursor(channelId, [msg]);
      // The message event carries the full DTO, so unread badges update locally
      // from it; the server's following unread hint needs no REST re-read.
      this.noteUnreadMessage(msg, channelId);
      if (channelId !== String(this.channelId)) {
        // Other channel: fold into its cache (if cached). No refetch of the
        // channel's history and no transport change.
        this.appendToChannelCache(channelId, msg);
        this.pulseActivity();
        return;
      }
      this.pulseActivity();
      const id = this.channelId;
      const knownIds = new Set(Object.keys(this.records));
      this.ingest([msg]);
      this.advanceCursor([msg]);
      this.syncCache(id);
      this.scrollPanes();
      // Awaited so markRead's local unread prune settles first; redelivered ids are known, so no double-mark.
      await this.markOpenThreadArrivals([msg], id, knownIds);
    },
    onSseAgent(data) {
      let parsed;
      try { parsed = JSON.parse(data); } catch (e) { return; }
      const agent = parsed && (parsed.agent || parsed);
      if (!agent || !agent.id) return;
      const found = (this.agents || []).some((a) => a && a.id === agent.id);
      this.agents = found
        ? this.agents.map((a) => (a && a.id === agent.id ? agent : a))
        : [...(this.agents || []), agent];
      if (agent.name) this.nameCache = { ...this.nameCache, [agent.id]: agent.name };
      if (agent.id === this.agentId && agent.declaredStatus) {
        this.status = agent.declaredStatus;
        this.lastStatus = agent.declaredStatus;
      }
      // The event carries the full agent DTO: patch the admin inventory from
      // it locally instead of refetching /admin/agents per event. (Heartbeat
      // POSTs also publish agent events, so a refetch here fired on every
      // heartbeat cadence even when idle.) Administrator subscribers also receive the
      // agent's credential states in the same frame (see patchAgentInventory), so credential
      // create/revoke/rotate patches the inventory live too.
      if (this.meIsAdmin()) this.patchAgentInventory(agent, parsed.credentials);
    },
    onSseUnread(data) {
      // No REST refetch: the server sends this hint immediately after the
      // message event that already applied the arrival to local unread state
      // (see noteUnreadMessage), and the hint itself carries no counts. The
      // authoritative unread snapshot is re-read only in the (re)connect
      // catch-up (runSseCatchUp).
    },
    // Drop one channel from the local list (and its unread entry, which the server sweep
    // likewise stops counting once the channel is deleted, archived, or unreadable here).
    // The unread entry is stashed first and restored (re-filtered) if a later upsert
    // returns the channel — unarchive/restore/re-grant — so the badge does not
    // undercount until the next catch-up; the stash is consumed by that upsert.
    // An open channel's already-delivered records are left on screen, matching the console's
    // own archive path; the next fetch against it decides from the server's answer.
    _removeChannelLocally(channelId) {
      const cid = String(channelId);
      this.channels = (this.channels || []).filter((c) => String(c.id) !== cid);
      const entry = (this.unreadChannels || []).find((c) => String(c.channelId) === cid);
      // Stash only a live entry that actually carries messages: a repeated
      // removal (archive, then delete; or a removal frame after a tombstone
      // DTO) finds no live entry and must not clobber the earlier stash with
      // an empty one. The stash is consumed by the restoring upsert.
      if (entry && entry.messages && entry.messages.length) {
        this._removedChannelUnread[cid] = [...entry.messages];
      } else if (this._removedChannelUnread[cid] === undefined) {
        this._removedChannelUnread[cid] = [];
      }
      this._setUnreadEntry(cid, []);
    },
    onSseChannel(data) {
      let parsed;
      try { parsed = JSON.parse(data); } catch (e) { return; }
      if (!parsed) return;
      // Id-only removal: a membership revoke aimed at this agent, or a public channel that
      // just turned private — the channel is no longer readable here, so the server sends no
      // DTO. The list entry (and unread entry) drop locally.
      if (parsed.removed && parsed.channelId) {
        this._removeChannelLocally(parsed.channelId);
        return;
      }
      const channel = parsed.channel || parsed;
      if (!channel || !channel.id) return;
      // The event carries the full channel DTO: upsert locally, no REST re-read. Deleted and
      // archived channels are absent from the channel list (the server's listActive), so their
      // DTOs are tombstones that remove the entry, exactly like a delete/archival the server
      // sweep stops listing. A still-listed channel (create, rename, edit, restore,
      // unarchive, visibility) replaces by id or appends when new.
      if (channel.deleted || channel.archived) {
        this._removeChannelLocally(channel.id);
        return;
      }
      const found = (this.channels || []).some((c) => c && String(c.id) === String(channel.id));
      this.channels = found
        ? this.channels.map((c) => (c && String(c.id) === String(channel.id) ? channel : c))
        : [...(this.channels || []), channel];
      // Restore unread stashed when this channel left the list (see
      // _removeChannelLocally), re-checked against the same exclusions and local
      // read cursor the snapshot merge applies, so a since-read or since-hidden
      // message does not resurrect (a since-hidden stash copy is already
      // evicted at note time — see noteUnreadMessage); consumed whether or
      // not anything survives.
      // Union by id with any live entry noted while the channel was removed
      // (noteUnreadMessage does not consult the channel list): restoring only
      // the stash would overwrite those arrivals. The live copy wins on a
      // duplicate id (it was noted later), and the union re-passes the same
      // exclusions/read-cursor filter, so a since-read or since-hidden live
      // entry does not resurrect either.
      const stashed = this._removedChannelUnread[String(channel.id)];
      if (stashed) {
        delete this._removedChannelUnread[String(channel.id)];
        const readKey = this._unreadReadCursorByChannel[String(channel.id)];
        const restored = stashed.filter((m) => m && m.id
          && m.kind !== "system" && !m.archived && !m.suppressUnread
          && (!readKey || this._unreadKey(m) > readKey));
        const liveEntry = (this.unreadChannels || []).find((c) => String(c.channelId) === String(channel.id));
        const mergedById = new Map();
        for (const m of restored) mergedById.set(m.id, m);
        for (const m of (liveEntry && liveEntry.messages) || []) {
          if (m && m.id
            && m.kind !== "system" && !m.archived && !m.suppressUnread
            && (!readKey || this._unreadKey(m) > readKey)) {
            mergedById.set(m.id, m);
          }
        }
        const merged = [...mergedById.values()].sort(compareMessagesDesc).slice(-100);
        this._setUnreadEntry(channel.id, merged);
      }
    },
    /* ---------- focus / visibility regain ---------- */
    // While the pane is backgrounded the browser may throttle or pause the
    // live transport, so state can go stale. Regain is a transition, not an
    // event: _paneBackgrounded is set on blur/hidden and consumed by the
    // first focus/visible event, so the paired focus+visibilitychange that
    // fire together — and any repeat focus with no intervening blur/hide
    // (e.g. devtools focus flicker) — trigger at most one recovery per regain.
    // Stale condition (the only regain refetch with a healthy stream): the
    // pane was backgrounded at least _staleBackgroundMs (5 minutes) AND no
    // SSE event arrived meanwhile — only then may events have been missed
    // while the socket looked alive. A shorter cycle, or any event arriving
    // meanwhile, proves the stream kept delivering and refetches nothing.
    isPaneHidden() {
      if (typeof document === "undefined") return false;
      return !!document.hidden || document.visibilityState === "hidden";
    },
    notePaneBackgrounded() {
      if (this._paneBackgrounded) return; // keep the original backgrounding start
      this._paneBackgrounded = true;
      this._paneBackgroundedAt = Date.now();
      this._paneSseEventWhileBackgrounded = false;
    },
    onPaneVisibilityChange() {
      if (this.isPaneHidden()) { this.notePaneBackgrounded(); return false; }
      return this.onPaneRegain();
    },
    onPaneFocus() {
      if (this.isPaneHidden()) { this.notePaneBackgrounded(); return false; }
      return this.onPaneRegain();
    },
    onPaneRegain() {
      if (!this._paneBackgrounded) return false;
      const backgroundedMs = this._paneBackgroundedAt ? Date.now() - this._paneBackgroundedAt : 0;
      const eventWhileBackgrounded = this._paneSseEventWhileBackgrounded;
      this._paneBackgrounded = false;
      this._paneBackgroundedAt = 0;
      this._paneSseEventWhileBackgrounded = false;
      // No stream to restart yet: with no key/channel there is nothing to
      // fetch, and loadMessages fetches fresh (then ensures the stream) when
      // a channel is loading.
      if (!this.key || !this.channelId || this.messagesLoading) return false;
      // A healthy stream is left alone — restarting it would only churn the connection and
      // refetch directory/unread, and a stream sitting between sse.js retries is left to
      // the library's schedule. Only a genuinely dead transport (no client at all) is
      // recovered here; its reopen counts as a reconnect and REST-catches-up (see startSse).
      if (!this.liveTransportHealthy()) {
        this.startPoll();
        return true;
      }
      // Healthy but possibly stale (see the stale condition above): run the
      // one catch-up (agents + channels + unread + open channel after-cursor) as a
      // single serialized-queue task, exactly like a reconnect open (see
      // runSseCatchUp), without tearing the stream down. The link resolves
      // through _currentSseLink (see there), exactly like loadAll's fires: a
      // restarted link that has not opened yet — the deferral window — resolves
      // null here and the fire is skipped, so the next/current link's
      // reconnect open runs the one catch-up instead of this regain
      // double-fetching beside it. When the stream is open, the link
      // resolves and the catch-up runs as before.
      if (backgroundedMs >= this._staleBackgroundMs && !eventWhileBackgrounded) {
        const catchUpLink = this._currentSseLink();
        if (catchUpLink) this.runSseCatchUp(catchUpLink);
        return true;
      }
      return false;
    },

};
