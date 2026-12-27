/* Threads and composer: opening a thread, posting, thread tracking
 * (headline/state/waiting-on, catch-up view; issue #80), markdown-ish
 * rendering helpers used by the thread pane. */
export const threadsMethods = {
    /* ---------- threads / composer ---------- */
    selectTopic(id) {
      // Clicking the open thread again deselects it.
      if (this.openThreadId === id) { this.closeThread(); return; }
      // Lock every topic row to the line count it has right now (wide list),
      // so opening the thread panel cannot grow a row to an extra line.
      this.lockTopicLines();
      this.openThreadId = id;
      this.showThreadViewMenu = false;
      this.showThreadStateMenu = false;
      this.editingThreadHeadline = false;
      this.editingThreadWaitingOn = false;
      this.syncThreadEdit();
      this.markThreadRead(id);
      this.mobileView = "thread";
      this.scrollPanes(this.topicSort === "activity-asc");
      this.$router.replace(this.threadUrl(id));
    },
    closeThread() {
      this.openThreadId = null;
      this.showThreadViewMenu = false;
      this.showThreadStateMenu = false;
      this.editingThreadHeadline = false;
      this.editingThreadWaitingOn = false;
      this.mobileView = "topics";
      this.$router.replace(this.threadUrl(null));
      this.$nextTick(() => this.unlockTopicLines());
    },
    // Measure each topic body's visible line count and clamp it there, so a
    // narrower list (thread panel open) ellipsizes instead of wrapping.
    lockTopicLines() {
      const root = this.$refs.topicsScroll;
      if (!root) return;
      root.querySelectorAll(".topic-body").forEach(el => {
        const lh = parseFloat(getComputedStyle(el).lineHeight) || 20;
        const lines = Math.max(1, Math.round(el.clientHeight / lh));
        el.style.webkitLineClamp = lines;
        el.style.lineClamp = lines;
      });
    },
    unlockTopicLines() {
      const root = this.$refs.topicsScroll;
      if (!root) return;
      root.querySelectorAll(".topic-body").forEach(el => {
        el.style.webkitLineClamp = "";
        el.style.lineClamp = "";
      });
    },
    // The thread rides in the query string (?thread=<id>) so a reload or
    // shared link restores it; the channel stays the route (/channels/:slug).
    threadUrl(id) {
      const ch = this.currentChannel();
      if (!ch) return this.$router.path;
      return id ? "/channels/" + ch.slug + "?thread=" + encodeURIComponent(id) : "/channels/" + ch.slug;
    },
    async removeMessage(msg, kind) {
      try {
        const updated = await this.api("/api/v1/messages/" + msg.id + "/" + kind, {
          method: "POST",
          body: JSON.stringify({}),
        });
        if (updated && updated.id) {
          const next = { ...this.records };
          next[updated.id] = { ...(next[updated.id] || {}), ...updated };
          this.records = next;
        }
        this.previewAction(kind === "redact" ? "Message redacted." : "Message retracted.");
      } catch (e) { this.apiError(e, kind === "redact" ? "Couldn't redact message." : "Couldn't retract message."); }
    },
    // Deep link to one message inside the open thread (?thread=<root>&message=<id>);
    // opening it flashes the matched reply, same as a search jump.
    messageUrl(messageId) {
      const ch = this.currentChannel();
      if (!ch || !this.openThreadId || !messageId) return window.location.origin + this.threadUrl(this.openThreadId);
      return window.location.origin + "/channels/" + ch.slug + "?thread=" + encodeURIComponent(this.openThreadId) + "&message=" + encodeURIComponent(messageId);
    },
    syncThreadFromQuery() {
      if (this.messagesLoading || !this.channelId) return;
      let tid = this.$router.query.thread;
      const mid = this.$router.query.message;
      // A bare ?message=<id> link: resolve the thread it belongs to.
      if (!tid && mid && this.records[mid]) {
        const m = this.records[mid];
        tid = m.threadId || m.parentMessageId || m.id;
      }
      if (!tid) { this._deepLinkKey = null; if (this.openThreadId) { this.openThreadId = null; this.mobileView = "topics"; } return; }
      const topic = this.records[tid];
      if (topic && !topic.parentMessageId && !topic.threadId) {
        // A Catch-up root from another channel retained in records must open in its own
        // channel (same routing as openCatchUpThread), not in the channel in the URL.
        if (topic.channelId && String(topic.channelId) !== String(this.channelId)) {
          this.$router.replace("/channels/" + this.channelSlugOf(topic.channelId) + "?thread=" + encodeURIComponent(tid) + (mid ? "&message=" + encodeURIComponent(mid) : ""));
          return;
        }
        // Landing on an archived thread (refresh/deep link) implies archived
        // topics should be shown, or the open row would vanish from the list.
        if (this.isArchivedTopic(tid)) this.showArchivedTopics = true;
        if (this.openThreadId !== tid) { this.openThreadId = tid; this.markThreadRead(tid); this.mobileView = "thread"; this.scrollPanes(this.topicSort === "activity-asc"); }
        this.syncThreadEdit();
        const target = mid && this.records[mid];
        if (target && (mid === tid || target.threadId === tid || target.parentMessageId === tid)) {
          const key = tid + ":" + mid;
          if (this._deepLinkKey !== key) { this._deepLinkKey = key; this.highlightMessage(mid); }
        }
      } else {
        // Stale thread id (e.g. after a channel switch): close it and drop it from the URL.
        if (this.openThreadId) { this.openThreadId = null; this.mobileView = "topics"; }
        const ch = this.currentChannel();
        if (ch) this.$router.replace("/channels/" + ch.slug);
      }
    },
    highlightMessage(id) {
      let attempts = 0;
      const timer = setInterval(() => {
        attempts++;
        const el = document.querySelector('[data-message-id="' + id + '"]');
        if (el) {
          clearInterval(timer);
          el.scrollIntoView({ block: "center" });
          el.classList.remove("search-highlight");
          void el.offsetWidth;
          el.classList.add("search-highlight");
          setTimeout(() => el.classList.remove("search-highlight"), 2800);
        } else if (attempts > 40) {
          clearInterval(timer);
        }
      }, 150);
    },
    // Brief pulse on the "Listening" indicator each time a re-fetch lands.
    pulseActivity() {
      this.activityPulse = true;
      if (this._activityTimer) clearTimeout(this._activityTimer);
      this._activityTimer = setTimeout(() => { this.activityPulse = false; }, 1500);
    },
    async sendCurrent() {
      const body = this.composerText.trim();
      if (!body || !this.channelId || !this.key || this.sending) return;
      const targetChannel = this.channelId;
      const parent = this.openThreadId || null;
      let sent = false;
      this.sending = true;
      try {
        const headline = this.composerHeadline.trim();
        const payload = parent
          ? { body, parentMessageId: parent }
          : (headline ? { body, headline } : { body });
        const created = await this.api("/api/v1/channels/" + targetChannel + "/messages", {
          method: "POST",
          body: JSON.stringify(payload),
        });
        if (created && created.id && this.channelId === targetChannel) {
          this.ingest([created]);
          this.advanceCursor([created]);
          this.syncCache(targetChannel);
          // The server's unread sweep doesn't exclude your own messages, so
          // advance the cursor past the one you just sent or your own topic
          // immediately shows as unread.
          const sentChannel = this.channels.find((c) => c.id === targetChannel);
          if (sentChannel) this.markRead(sentChannel.slug, created.id);
        }
        // Only clear the input once the message is in the UI.
        this.composerText = "";
        if (!parent) this.composerHeadline = "";
        this.scrollPanes();
        sent = true;
      } catch (err) {
        // Input keeps its text on failure — nothing to restore.
        this.apiError(err, "Send failed — your text is still in the composer.");
      } finally {
        this.sending = false;
        if (sent) {
          this.$nextTick(() => {
            this.renderComposer();
            if (this.$refs.composerInput) this.$refs.composerInput.focus();
          });
        }
      }
    },
    /* ---------- thread tracking (issue #80): headline, state, waiting-on ---------- */
    threadStateOf(m) {
      const s = m && m.threadState ? String(m.threadState) : "open";
      return ["open", "waiting", "decided", "done"].includes(s) ? s : "open";
    },
    threadWaitingOnOf(m) {
      return (m && m.waitingOn && String(m.waitingOn).trim()) || "";
    },
    // Author-written headline when present, else the root's first body line truncated.
    threadHeadlineOf(m) {
      if (!m) return "";
      if (m.headline && String(m.headline).trim()) return String(m.headline).trim();
      const line = String(m.body || "").split("\n")[0].trim();
      return line.length > 100 ? line.slice(0, 100) + "…" : line;
    },
    stateBadgeClass(s) {
      switch (s) {
        case "waiting": return "badge-warning";
        case "decided": return "badge-info";
        case "done": return "badge-success";
        default: return "badge-ghost";
      }
    },
    stateDotClass(s) {
      switch (s) {
        case "waiting": return "state-dot-waiting";
        case "decided": return "state-dot-decided";
        case "done": return "state-dot-done";
        default: return "state-dot-open";
      }
    },
    // Combine "waiting" + waitingOn into one readable label ("waiting on dexter");
    // other states keep their separate waiting-on pill if set.
    threadStateLabel(m) {
      const s = this.threadStateOf(m);
      const w = this.threadWaitingOnOf(m);
      return (s === "waiting" && w) ? ("waiting on " + w) : s;
    },
    showSeparateWaitingOn(m) {
      return !!this.threadWaitingOnOf(m) && this.threadStateOf(m) !== "waiting";
    },
    // Single-label summary for topic rows: keeps waitingOn visible alongside
    // decided/done, and folds open/waiting + waitingOn into "waiting on <name>".
    threadStatusLabel(m) {
      const s = this.threadStateOf(m);
      const w = this.threadWaitingOnOf(m);
      if (!w) return s === "open" ? "" : s;
      if (s === "open" || s === "waiting") return "waiting on " + w;
      return s + " · waiting on " + w;
    },
    channelSlugOf(channelId) {
      const ch = (this.channels || []).find((c) => c.id === channelId);
      return ch ? ch.slug : String(channelId || "").slice(0, 8);
    },
    openCatchUp() {
      this.showCatchUp = true;
      this.loadCatchUp();
    },
    async loadCatchUp() {
      this.catchUpLoading = true;
      try {
        let path = "/api/v1/threads?limit=100";
        if (this.catchUpFilter && this.catchUpFilter !== "all") {
          path += "&state=" + encodeURIComponent(this.catchUpFilter);
        }
        if (this.catchUpWaitingOn.trim()) {
          path += "&waitingOn=" + encodeURIComponent(this.catchUpWaitingOn.trim());
        }
        const threads = await this.api(path);
        this.catchUp = Array.isArray(threads) ? threads : [];
        // Roots only, so reply counts resolve without a channel read.
        this.ingest(this.catchUp);
      } catch (e) {
        this.apiError(e, "Couldn't load catch-up.");
      } finally {
        this.catchUpLoading = false;
      }
    },
    openCatchUpThread(t) {
      if (!t) return;
      this.showCatchUp = false;
      this.$router.replace("/channels/" + this.channelSlugOf(t.channelId) + "?thread=" + encodeURIComponent(t.id));
    },
    // Seed the status editor whenever the open thread changes or its record arrives.
    syncThreadEdit() {
      const m = this.openThreadId ? this.records[this.openThreadId] : null;
      if (!m) {
        this.threadEditFor = null;
        this.editingThreadHeadline = false;
        this.editingThreadWaitingOn = false;
        this.showThreadStateMenu = false;
        return;
      }
      if (this.threadEditFor === m.id) return;
      this.threadEditFor = m.id;
      this.threadEditWaitingOn = this.threadWaitingOnOf(m);
      this.threadEditHeadline = (m.headline && String(m.headline)) || "";
      this.editingThreadHeadline = false;
      this.editingThreadWaitingOn = false;
      this.showThreadStateMenu = false;
    },
    // Returns "saved", "noop" (no open thread, already saving, or empty body), or "error".
    async patchThreadState(body, successMsg) {
      if (!this.openThreadId || this.threadEditSaving) return "noop";
      if (!body || !Object.keys(body).length) return "noop";
      this.threadEditSaving = true;
      try {
        const updated = await this.api("/api/v1/messages/" + this.openThreadId + "/thread-state", {
          method: "PUT",
          body: JSON.stringify(body),
        });
        if (updated && updated.id) {
          const next = { ...this.records };
          // Gson omits null fields when headline/waitingOn are cleared, so explicitly
          // reset them from the response instead of letting old keys survive the spread.
          const merged = { ...(next[updated.id] || {}), ...updated };
          merged.waitingOn = updated.waitingOn ?? null;
          merged.headline = updated.headline ?? null;
          merged.threadState = updated.threadState ?? "open";
          next[updated.id] = merged;
          this.records = next;
          this.threadEditFor = null;
          this.syncThreadEdit();
        }
        if (successMsg) this.previewAction(successMsg);
        return "saved";
      } catch (e) {
        this.apiError(e, "Couldn't save thread status.");
        return "error";
      } finally {
        this.threadEditSaving = false;
      }
    },
    async setThreadState(state) {
      this.showThreadStateMenu = false;
      const current = this.openThreadId ? this.records[this.openThreadId] : null;
      if (!current || state === this.threadStateOf(current)) return;
      await this.patchThreadState({ threadState: state }, "Marked " + state + ".");
    },
    startEditHeadline() {
      const m = this.openThreadId ? this.records[this.openThreadId] : null;
      if (!m || m.deleted || this.threadEditSaving) return;
      this.threadEditHeadline = (m.headline && String(m.headline)) || "";
      this.editingThreadHeadline = true;
      this.$nextTick(() => {
        const el = this.$refs.threadHeadlineInput;
        if (el) { el.focus(); el.select(); }
      });
    },
    cancelEditHeadline() {
      const m = this.openThreadId ? this.records[this.openThreadId] : null;
      this.threadEditHeadline = (m && m.headline && String(m.headline)) || "";
      this.editingThreadHeadline = false;
    },
    async commitHeadline() {
      if (!this.editingThreadHeadline || this.threadEditSaving) return;
      const threadId = this.openThreadId;
      const current = threadId ? this.records[threadId] : null;
      const draft = this.threadEditHeadline || "";
      this.editingThreadHeadline = false;
      if (!current) return;
      const next = draft.trim();
      const prev = (current.headline && String(current.headline)) || "";
      if (next === prev) return;
      const status = await this.patchThreadState({ headline: next }, next ? "Headline updated." : "Headline cleared.");
      const latest = this.openThreadId === threadId ? this.records[threadId] : null;
      if (status === "error" && latest && !latest.deleted) {
        this.threadEditHeadline = draft;
        this.editingThreadHeadline = true;
        this.$nextTick(() => {
          const el = this.$refs.threadHeadlineInput;
          if (el) { el.focus(); el.select(); }
        });
      }
    },
    startEditWaitingOn() {
      const m = this.openThreadId ? this.records[this.openThreadId] : null;
      if (!m || m.deleted || this.threadEditSaving) return;
      this.threadEditWaitingOn = this.threadWaitingOnOf(m);
      this.waitingOnActiveIndex = -1;
      this.editingThreadWaitingOn = true;
      this.$nextTick(() => {
        const el = this.$refs.threadWaitingOnInput;
        if (el) { el.focus(); el.select(); }
      });
    },
    waitingOnSuggestions() {
      const q = (this.threadEditWaitingOn || "").trim().toLowerCase();
      const at = (a) => (a.name || "").toLowerCase().startsWith(q) ? 0 : 1;
      return (this.agents || [])
        .filter((a) => a && a.name && (!q || a.name.toLowerCase().includes(q)))
        .sort((x, y) => at(x) - at(y) || x.name.localeCompare(y.name))
        .slice(0, 8);
    },
    waitingOnKeydown(e) {
      const list = this.waitingOnSuggestions();
      if (e.key === "ArrowDown" && list.length) {
        e.preventDefault();
        this.waitingOnActiveIndex = this.waitingOnActiveIndex < 0 ? 0 : (this.waitingOnActiveIndex + 1) % list.length;
        return;
      }
      if (e.key === "ArrowUp" && list.length) {
        e.preventDefault();
        this.waitingOnActiveIndex = this.waitingOnActiveIndex <= 0 ? (list.length - 1) : (this.waitingOnActiveIndex - 1);
        return;
      }
      if (e.key === "Enter") {
        e.preventDefault();
        if (this.threadEditSaving) return;
        if (this.waitingOnActiveIndex >= 0 && this.waitingOnActiveIndex < list.length) {
          this.threadEditWaitingOn = list[this.waitingOnActiveIndex].name;
        }
        this.commitWaitingOn();
        return;
      }
      if (e.key === "Escape") {
        e.preventDefault();
        e.stopPropagation();
        this.cancelEditWaitingOn();
      }
    },
    async selectWaitingOn(name) {
      if (!this.editingThreadWaitingOn || this.threadEditSaving) return;
      this.threadEditWaitingOn = name;
      await this.commitWaitingOn();
    },
    cancelEditWaitingOn() {
      const m = this.openThreadId ? this.records[this.openThreadId] : null;
      this.threadEditWaitingOn = this.threadWaitingOnOf(m);
      this.waitingOnActiveIndex = -1;
      this.editingThreadWaitingOn = false;
    },
    async commitWaitingOn() {
      if (!this.editingThreadWaitingOn || this.threadEditSaving) return;
      const threadId = this.openThreadId;
      const current = threadId ? this.records[threadId] : null;
      const draft = this.threadEditWaitingOn || "";
      this.editingThreadWaitingOn = false;
      if (!current) return;
      const next = draft.trim();
      const prev = this.threadWaitingOnOf(current);
      if (next === prev) return;
      const status = await this.patchThreadState({ waitingOn: next }, next ? ("Waiting on " + next + ".") : "Cleared waiting on.");
      const latest = this.openThreadId === threadId ? this.records[threadId] : null;
      if (status === "error" && latest && !latest.deleted) {
        this.threadEditWaitingOn = draft;
        this.waitingOnActiveIndex = -1;
        this.editingThreadWaitingOn = true;
        this.$nextTick(() => {
          const el = this.$refs.threadWaitingOnInput;
          if (el) { el.focus(); el.select(); }
        });
      }
    },
    async clearWaitingOn() {
      this.editingThreadWaitingOn = false;
      const current = this.openThreadId ? this.records[this.openThreadId] : null;
      if (!current || !this.threadWaitingOnOf(current)) return;
      this.threadEditWaitingOn = "";
      await this.patchThreadState({ waitingOn: "" }, "Cleared waiting on.");
    },
    async changeStatus() {
      if (!this.agentId) return;
      const prev = this.lastStatus;
      const next = this.status;
      try {
        const updated = await this.api("/api/v1/agents/" + this.agentId + "/status", {
          method: "PUT",
          body: JSON.stringify({ declaredStatus: next }),
        });
        this.status = (updated && updated.declaredStatus) || next;
        this.lastStatus = this.status;
      } catch (err) {
        this.status = prev;
        this.apiError(err, "Status update failed.");
      }
    },

};
