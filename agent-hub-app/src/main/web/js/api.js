/* API client + initial load: the fetch helper every other module calls via
 * this.api(...), plus loadAll's subscribe-before-snapshot sequencing.
 * Methods run with the component as `this`. */
import { sseTransport } from "./sse.js";

export const apiMethods = {
    /* ---------- api ---------- */
    async api(path, options) {
      const opts = options || {};
      const res = await fetch(path, {
        ...opts,
        headers: {
          "Authorization": "Bearer " + this.key,
          "Content-Type": "application/json",
          ...(opts.headers || {}),
        },
        signal: opts.signal,
      });
      if (res.status === 401) throw new Error("bad key");
      if (!res.ok) throw new Error("http " + res.status);
      const ct = res.headers.get("content-type") || "";
      if (ct.includes("application/json")) return res.json();
      return res.text();
    },

    meIsAdmin() { return (this.meName || "").toLowerCase() === "admin"; },
    meHasArchiveGrant() { return (this.meCaps || []).includes("archive"); },
    async loadAll() {
      this.connState = "connecting"; this.connText = "connecting";
      this.channelsLoading = true;
      // Subscribe before the snapshot: the server subscribes before it sends headers, so once
      // the first open lands every later change is delivered to this client. Events arriving
      // while the snapshot (and the initial channel load it triggers) is in flight are buffered
      // and drained right after loadAll settles (see queueSseEvent), so the snapshot's wholesale
      // assignments cannot overwrite a live-applied event and no event can fall between the
      // snapshot and the subscription. The bounded wait keeps a board whose stream never opens
      // from stalling the load: if it expires, the first open (whenever it lands) runs the one
      // catch-up a reconnect would (see startSse).
      this._initialLoadPending = true;
      this._initialSnapshotDone = false;
      this._initialCatchUpOwed = false;
      this._sseFirstOpenReleasedWait = false;
      this._bufferedSseEvents = [];
      this.ensureLiveTransport();
      await this._awaitFirstSseOpenOrTimeout();
      try {
        const [me, dir, chans] = await Promise.all([
          this.api("/api/v1/agents/me"),
          this.api("/api/v1/agents"),
          this.api("/api/v1/channels"),
          this.loadUnread(),
        ]);
        this.agentId = me.id; this.meName = me.name || ""; this.meKind = me.kind || "";
        this.meCaps = this.agentCaps(me);
        this.status = me.declaredStatus || "online";
        this.lastStatus = this.status;
        this.meLoaded = true;
        this.sendHeartbeat();
        // Awaited (best-effort inside): the inventory assigns wholesale, so
        // firing it unawaited here would let its response land after the
        // buffered drain below and erase a live credential/name patch the
        // drain applies through the serialized queue.
        if (this.meIsAdmin()) await this.loadAgentInventory();
        this.agents = Array.isArray(dir) ? dir : (dir.agents || []);
        this.agents.forEach((a) => { this.nameCache[a.id] = a.name; });
        this.channels = Array.isArray(chans) ? chans : (chans.channels || []);
        this.channelsLoading = false;
        // Await the initial channel load syncFromRouter kicks off (setChannel returns it), so
        // buffered events drain only after the snapshot and that first page have landed.
        await this.syncFromRouter();
        this._initialLoadPending = false;
        this._initialSnapshotDone = true;
        this._drainBufferedSseEvents();
        // A first open that landed mid-load without releasing the bounded wait
        // subscribed after the snapshot GETs were issued, so publishes in that gap
        // are in neither snapshot nor buffer: run its latched catch-up now, queued
        // behind the drained buffered events on the serialized chain. The link is
        // re-resolved at fire time (_currentSseLink): a mid-load restart
        // (stopPoll/startSse) bumps gen/seq, stranding any link captured at latch
        // time — its queued task would drop silently at the link check while
        // the mid-load restart's own reconnect open was suppressed in favour
        // of this latched run.
        // A restarted link that has not opened by fire time resolves null
        // here and the fire is skipped: the next/current link's reconnect open
        // after the fire runs the one catch-up instead (see _currentSseLink).
        if (this._initialCatchUpOwed) {
          this._initialCatchUpOwed = false;
          const catchUpLink = this._currentSseLink();
          if (catchUpLink) this.runSseCatchUp(catchUpLink);
        }
      } catch (err) {
        this._initialLoadPending = false;
        this._bufferedSseEvents = [];
        this.channelsLoading = false;
        this.connText = err.message === "bad key" ? "bad key" : "error";
        this.connState = "error";
        this.keyMsg = err.message === "bad key" ? "That key was rejected — try again." : "Could not reach the board (" + err.message + ").";
        this.showKey = true;
        // Any first open that already landed during this load owes a catch-up
        // here, latched or not: the buffered events were just dropped with the
        // failed load and no snapshot ever landed to cover them, so a
        // wait-releasing open (which latched nothing, expecting snapshot plus
        // buffer to cover its gap) is in the same position as an uncovered one.
        // Firing whenever the stream has opened covers both, on the link
        // re-resolved at fire time (see _currentSseLink) so a mid-load restart
        // since the open cannot strand it; with no open yet there is nothing to
        // fire, and a later first open runs the catch-up from the open handler
        // instead (see startSse) — as does a restarted link that has not opened
        // by fire time: the next/current link's reconnect open runs it (see
        // _currentSseLink).
        // The queued task runs regardless of the key
        // form shown above, so dismissing it cannot strand stale state until
        // the next reconnect/regain.
        if (this._initialCatchUpOwed || this._sseOpenedOnce) {
          this._initialCatchUpOwed = false;
          const catchUpLink = this._currentSseLink();
          if (catchUpLink) this.runSseCatchUp(catchUpLink);
        }
      }
    },
    // Resolves when the stream first opens (startSse resolves _sseFirstOpenPromise) or after
    // the bounded wait; immediately when there is no stream to wait for (no key, sse.js failed
    // to load, or the stream already opened this session).
    async _awaitFirstSseOpenOrTimeout() {
      if (!sseTransport.client || this._sseOpenedOnce || typeof SSE === "undefined") {
        // Already opened before this load: that subscription predates the snapshot, so
        // the wait counts as released by an open. No stream to wait for: nothing
        // released it (and no open will claim coverage either).
        this._sseFirstOpenReleasedWait = !!this._sseOpenedOnce;
        return;
      }
      this._sseFirstOpenReleasedWait = false;
      this._sseFirstOpenPromise = new Promise((resolve) => { this._sseFirstOpenResolve = resolve; });
      let timer = null;
      let timedOut = false;
      await Promise.race([
        this._sseFirstOpenPromise,
        new Promise((resolve) => { timer = setTimeout(() => { timedOut = true; resolve(); }, this._sseFirstOpenWaitMs); }),
      ]);
      if (timer !== null) clearTimeout(timer);
      if (timedOut) {
        // The wait expired before any open released it: loadAll issues the snapshot
        // GETs now, and a later open subscribes after them. Clear the pending
        // resolver so that late open sees the wait as not released by it — the open
        // handler sets _sseFirstOpenReleasedWait synchronously only when it releases
        // a still-pending wait, and a 401 error release leaves it false.
        this._sseFirstOpenReleasedWait = false;
        this._sseFirstOpenResolve = null;
        this._sseFirstOpenPromise = null;
      } else {
        this._sseFirstOpenPromise = null;
      }
    },
    // Replay events buffered during the initial load through the serialized queue, in arrival
    // order. Link checks still apply at execution: events from a superseded stream are dropped.
    _drainBufferedSseEvents() {
      const buffered = this._bufferedSseEvents || [];
      this._bufferedSseEvents = [];
      for (const entry of buffered) this.queueSseEvent(entry.link, entry.fn);
    },

};
