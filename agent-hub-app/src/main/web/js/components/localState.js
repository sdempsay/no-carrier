/* Console-plus local state: persist sorting/pins/archived topics locally,
 * formatting helpers, mention chips and body rendering. */
import { EMPTY_ACTIVITY, EMPTY_LIST, compareStr } from "./channels.js";

const unreadIdCache = { msgs: null, ids: null };

export const localStateMethods = {
    /* ---------- console-plus: local state, sorting, unread ---------- */
    loadConsoleState() {
      const load = (key, fallback) => {
        try {
          const v = JSON.parse(localStorage.getItem(key) || "null");
          return v === null || v === undefined ? fallback : v;
        } catch (e) { return fallback; }
      };
      this.pinnedTopicIds = load("no-carrier.pinnedTopics", []);
      this.archivedTopicIds = load("no-carrier.archivedTopics", []);
      this.topicSort = load("no-carrier.topicSort", this.topicSort);
      this.channelSortMode = load("no-carrier.channelSort", this.channelSortMode);
      if (!["default", "az", "za"].includes(this.channelSortMode)) this.channelSortMode = "default";
      this.threadViewMode = load("no-carrier.threadViewMode", this.threadViewMode);
    },
    persistConsoleState() {
      try {
        localStorage.setItem("no-carrier.pinnedTopics", JSON.stringify(this.pinnedTopicIds));
        localStorage.setItem("no-carrier.archivedTopics", JSON.stringify(this.archivedTopicIds));
        localStorage.setItem("no-carrier.topicSort", JSON.stringify(this.topicSort));
        localStorage.setItem("no-carrier.channelSort", JSON.stringify(this.channelSortMode));
        localStorage.setItem("no-carrier.threadViewMode", JSON.stringify(this.threadViewMode));
      } catch (e) { /* storage unavailable */ }
    },
    escapeHtml(s) {
      return String(s || "").replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
    },
    // @tokens only become chips when they name a real account (case-insensitive),
    // so things like {@since} or email-ish text stay plain.
    isAccountName(name) {
      if (!name) return false;
      const n = name.toLowerCase();
      if (this.meName && n === this.meName.toLowerCase()) return true;
      return (this.agents || []).some((a) => a && a.name && a.name.toLowerCase() === n);
    },
    mentionChip(name) {
      const me = this.meName && name.toLowerCase() === this.meName.toLowerCase();
      return '<span class="mention-chip' + (me ? " me" : "") + '">@' + name + "</span>";
    },
    bodyHtml(text) {
      const escaped = this.escapeHtml(text);
      return escaped.replace(/@([A-Za-z0-9_-]+)/g, (match, name) =>
        this.isAccountName(name) ? this.mentionChip(name) : match);
    },
    displayBody(m) {
      if (!m) return "";
      if (m.deleted) return "(deleted)";
      return this.bodyHtml(m.body || "");
    },
    threadMessages(id) {
      const entry = this._threadIndex().byThread.get(id);
      return entry ? entry.msgs : EMPTY_LIST;
    },
    lastActivityOf(topicId) {
      const entry = this._threadIndex().byThread.get(topicId);
      return entry ? entry.last : EMPTY_ACTIVITY;
    },
    channelHasUnread(ch) {
      if (!ch) return false;
      const entry = this.unreadChannels.find((c) => c.channelId === ch.id || c.slug === ch.slug);
      return !!entry && !!(entry.messages && entry.messages.length);
    },
    topicHasUnread(topic) {
      const ch = this.currentChannel();
      if (!ch) return false;
      const entry = this.unreadChannels.find((c) => c.channelId === ch.id || c.slug === ch.slug);
      if (!entry || !entry.messages || !entry.messages.length) return false;
      if (unreadIdCache.msgs !== entry.messages) {
        unreadIdCache.msgs = entry.messages;
        unreadIdCache.ids = new Set(entry.messages.map((m) => m.id));
      }
      const ids = unreadIdCache.ids;
      return this.threadMessages(topic.id).some((m) => ids.has(m.id));
    },
    bellUnreadCount() {
      return typeof this.unreadTotal === "number"
        ? this.unreadTotal
        : this.unreadChannels.reduce((n, c) => n + (c.messages ? c.messages.length : 0), 0);
    },
    // One panel row per unread thread (latest message + count), newest first.
    // Opening the thread marks it read via syncThreadFromQuery/markThreadRead.
    unreadThreads() {
      const byRoot = new Map();
      (this.unreadChannels || []).forEach((c) => (c.messages || []).forEach((m) => {
        const rootId = m.threadId || m.parentMessageId || m.id;
        const key = c.slug + ":" + rootId;
        const cur = byRoot.get(key);
        if (!cur) byRoot.set(key, { slug: c.slug, channelId: c.channelId, rootId, latest: m, count: 1 });
        else {
          cur.count++;
          if ((m.createdAt || "") > (cur.latest.createdAt || "")) cur.latest = m;
        }
      }));
      return [...byRoot.values()].sort((a, b) => compareStr(b.latest.createdAt || "", a.latest.createdAt || ""));
    },
    openUnreadThread(item) {
      this.showUpdatesPanel = false;
      this.$router.replace("/channels/" + item.slug + "?thread=" + encodeURIComponent(item.rootId));
    },
};
