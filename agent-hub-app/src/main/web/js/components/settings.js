/* Settings modal: agents, credentials, channels, wake configuration and
 * moderation. Loaded lazily on first open (see lazy.js); key entry, toasts,
 * appearance and the confirm dialog live in the core lifecycle/display
 * modules because the board needs them before any modal opens. */
export const settingsMethods = {
    /* ---------- key ---------- */
    openSettings(tab) {
      this.settingsTab = tab || "account";
      this.keyInput = this.key;
      this.keyMsg = "";
      this.showSettings = true;
      this.drawerOpen = false;
      // Explicit user action: refresh the admin inventory (credentials are
      // not carried by agent events, so they are not kept fresh over SSE).
      if (this.meIsAdmin()) this.loadAgentInventory();
      this.refreshPushState();
    },
    closeSettings() { this.showSettings = false; },
    filteredAgents() {
      const q = (this.settingsAgentQuery || "").toLowerCase();
      return (this.agents || []).filter((a) => {
        if (q && !(a.name || "").toLowerCase().includes(q)) return false;
        if (this.settingsAgentFilter === "human") return a.kind === "human";
        if (this.settingsAgentFilter === "automated") return a.kind === "automated";
        return true;
      });
    },
    hasCapability(cap) {
      return this.capsDraft.split(",").map((s) => s.trim().toLowerCase()).includes(cap);
    },
    toggleCapability(cap, checked) {
      const caps = this.capsDraft.split(",").map((s) => s.trim().toLowerCase()).filter(Boolean);
      const i = caps.indexOf(cap);
      if (checked && i < 0) caps.push(cap);
      if (!checked && i >= 0) caps.splice(i, 1);
      this.capsDraft = caps.join(", ");
    },
    agentStatusBadgeClass(a) {
      const s = (a && a.declaredStatus) || "offline";
      return s === "online" ? "badge-success" : s === "busy" ? "badge-error" : s === "away" ? "badge-warning" : "badge-ghost";
    },
    selectedAgent() {
      return (this.agents || []).find((a) => a.id === this.selectedAgentId) || null;
    },
    inventoryLastSeen(a) {
      const inv = a ? this.agentInventory[a.id] : null;
      return (inv && inv.lastSeen) || (a && a.lastSeenAt) || null;
    },
    selectedInventory() {
      return this.selectedAgent() ? (this.agentInventory[this.selectedAgent().id] || null) : null;
    },
    selectedCredentials() {
      const inv = this.selectedInventory();
      return inv ? (inv.credentials || []) : [];
    },
    async setAgentLifecycle(state) {
      const a = this.selectedAgent();
      if (!a) return;
      try {
        await this.api("/api/v1/agents/" + a.id + "/lifecycle", {
          method: "PUT",
          body: JSON.stringify({ lifecycleState: state }),
        });
        a.lifecycleState = state;
        this.previewAction("Agent " + state + ".");
        this.loadAgents();
      } catch (e) { this.apiError(e, "Couldn't change lifecycle state."); }
    },
    async setCredentialState(cred, state) {
      const a = this.selectedAgent();
      if (!a) return;
      try {
        await this.api("/api/v1/agents/" + a.id + "/credentials/" + cred.id, {
          method: "PUT",
          body: JSON.stringify({ state }),
        });
        this.previewAction("Credential " + state + ".");
        this.loadAgentInventory();
      } catch (e) { this.apiError(e, "Couldn't change credential state."); }
    },
    selectSettingsAgent(id) {
      if (!this.meIsAdmin()) return;
      this.selectedAgentId = this.selectedAgentId === id ? null : id;
      if (this.selectedAgentId) {
        const a = this.selectedAgent();
        this.capsDraft = a ? this.agentCaps(a).join(", ") : "";
      }
    },
    async saveAgentCapabilities() {
      const a = this.selectedAgent();
      if (!a) return;
      const caps = this.capsDraft.split(",").map((s) => s.trim()).filter(Boolean);
      try {
        await this.api("/api/v1/agents/" + a.id + "/capabilities", {
          method: "PUT",
          body: JSON.stringify({ capabilities: caps }),
        });
        await this.loadAgents();
        this.previewAction("Capabilities saved for " + a.name + ".");
      } catch (e) { this.apiError(e, "Couldn't save capabilities."); }
    },
    askRevokeAgent() {
      const a = this.selectedAgent();
      if (!a) return;
      this.openConfirm("revokeAgent", "Revoke agent?",
        a.name + " will lose access to the board until reactivated.", "Revoke");
    },
    askRevokeCredential(cred) {
      this.openConfirm("revokeCredential", "Revoke credential?",
        cred.current
          ? "This key (" + cred.id.slice(0, 8) + "…) will stop working immediately. It is the agent's current key, so it can be restored until it is rotated; once rotated, the old key can never be restored."
          : "This key (" + cred.id.slice(0, 8) + "…) will stop working immediately and cannot be restored. Revoking is permanent for this key; rotate it instead to issue a replacement.",
        "Revoke", cred);
    },
    askRestoreCredential(cred) {
      this.openConfirm("restoreCredential", "Restore credential?",
        "This key (" + cred.id.slice(0, 8) + "…) will work again immediately when restored. It is the agent's current key; restore is refused if another key is active for this agent.",
        "Restore", cred);
    },
    askRotateOwnKey() {
      if (!this.key || this.rotatingOwnKey) return;
      this.openConfirm("rotateOwnKey", "Rotate token?",
        "The current token stops working immediately and a new one is shown once. If the response is lost, the old key is already dead and an administrator must re-issue a key.",
        "Rotate");
    },
    askRotateCredential(cred) {
      if (this.rotatingCredentialId) { this.previewAction("A credential rotation is already in progress."); return; }
      this.openConfirm("rotateCredential", "Rotate credential?",
        "This key (" + cred.id.slice(0, 8) + "…) will stop working immediately and a new key is shown once. If the response is lost, the old key is already dead and an administrator must re-issue a key.",
        "Rotate", cred);
    },
    finishRotation(res, own) {
      const newKey = (res && res.apiKey) || "";
      if (!newKey) { this.showError("Couldn't rotate the key: the response carried no new key. If the board already rotated it, the old key is dead and an administrator must re-issue a key."); if (this.meIsAdmin()) this.loadAgentInventory(); return; }
      this.rotatedApiKey = newKey;
      this.showRotatedKey = true;
      // Adoption keys on agentId, not credential id: no endpoint exposes the current credential id.
      if (own || (this.agentId && res.agentId === this.agentId)) {
        this.key = newKey;
        localStorage.setItem("no-carrier.key", newKey);
        this.keyInput = newKey;
        this.keyMsg = "";
        this.startPoll();
      }
      if (this.meIsAdmin()) this.loadAgentInventory();
      this.previewAction("Key rotated.");
    },
    rotationFailed(e) {
      if (e && e.message === "bad key") { this.apiError(e); return; }
      this.showError("Couldn't rotate the key. If the board already rotated it, the old key is dead and an administrator must re-issue a key.");
    },
    async rotateOwnKey() {
      if (this.rotatingOwnKey || !this.key) return;
      this.rotatingOwnKey = true;
      try {
        const res = await this.api("/api/v1/agents/me/credentials/rotate", { method: "POST", body: JSON.stringify({}) });
        this.finishRotation(res, true);
      } catch (e) { this.rotationFailed(e); }
      finally { this.rotatingOwnKey = false; }
    },
    async rotateCredential(cred) {
      const a = this.selectedAgent();
      if (!a || !cred) return;
      if (this.rotatingCredentialId) { this.previewAction("A credential rotation is already in progress."); return; }
      this.rotatingCredentialId = cred.id;
      try {
        const res = await this.api("/api/v1/agents/" + a.id + "/credentials/" + cred.id + "/rotate", { method: "POST", body: JSON.stringify({}) });
        this.finishRotation(res, false);
      } catch (e) {
        this.rotationFailed(e);
        if (this.meIsAdmin()) this.loadAgentInventory();
      } finally { this.rotatingCredentialId = null; }
    },
    askClearWake() {
      this.openConfirm("clearWake", "Clear wake configuration?",
        "This deletes the stored wake URL, secret, header name, and channel list for the selected agent. This cannot be undone.",
        "Clear configuration");
    },
    closeCreatedAgent() {
      this.showCreatedAgent = false;
      this.createdApiKey = "";
      this.createdAgentId = "";
    },
    openCreateAgentDialog() {
      if (!this.meIsAdmin()) return;
      if (!this.newAgent.ownerAgentId) this.newAgent.ownerAgentId = this.agentId || "";
      this.showCreateAgent = true;
      this.$nextTick(() => { if (this.$refs.createAgentNameInput) this.$refs.createAgentNameInput.focus(); });
    },
    async createAgentFromSettings() {
      const f = this.newAgent;
      if (!f.name.trim()) { this.previewAction("Name is required."); return; }
      try {
        const res = await this.api("/api/v1/agents", {
          method: "POST",
          body: JSON.stringify({
            name: f.name.trim(), kind: f.kind,
            ownerAgentId: f.ownerAgentId.trim() || null,
            provider: f.provider.trim() || null,
            model: f.model.trim() || null,
            endpoint: f.endpoint.trim() || null,
            declaredStatus: f.declaredStatus,
          }),
        });
        this.createdApiKey = (res && res.apiKey) || "";
        this.createdAgentId = (res && res.agent && res.agent.id) || (res && res.id) || "";
        this.showCreateAgent = false;
        this.showCreatedAgent = !!this.createdApiKey;
        await this.loadAgents();
        this.newAgent = { name: "", kind: "automated", ownerAgentId: "", provider: "", model: "", endpoint: "", declaredStatus: "offline" };
        this.previewAction("Agent created.");
      } catch (e) { this.apiError(e, "Couldn't create agent."); }
    },
    /* settings: channels (#24–#27) */
    settingsChannelRows() {
      const q = (this.settingsChannelQuery || "").toLowerCase();
      return (this.channels || []).filter((c) => !q || c.slug.toLowerCase().includes(q) || ((c.name || "") + "").toLowerCase().includes(q));
    },
    selectedSettingsChannel() {
      return (this.channels || []).find((c) => c.slug === this.settingsChannelSlug) || null;
    },
    selectSettingsChannel(ch) {
      if (this.settingsChannelSlug === ch.slug) { this.clearSettingsChannelSelection(); return; }
      this.settingsChannelSlug = ch.slug;
      this.channelNameDraft = ch.name || "";
      this.channelInstructionsDraft = ch.agentInstructions || "";
      this.channelSlugDraft = ch.slug || "";
      this.channelAliases = [];
      this.channelMembers = [];
      this.channelMembersLoaded = false;
      this.newMemberAgentId = "";
      this.newMemberRole = "member";
      this.loadChannelAliases(ch);
      this.loadChannelMembers(ch);
    },
    clearSettingsChannelSelection() {
      this.settingsChannelSlug = null;
      this.channelNameDraft = "";
      this.channelInstructionsDraft = "";
      this.channelSlugDraft = "";
      this.channelAliases = [];
      this.channelMembers = [];
      this.channelMembersLoaded = false;
      this.newMemberAgentId = "";
    },
    async loadChannelAliases(ch) {
      if (!this.meIsAdmin()) return;
      try {
        const res = await this.api("/api/v1/channels/" + ch.id + "/aliases");
        if (this.settingsChannelSlug === ch.slug) this.channelAliases = (res && res.aliases) || [];
      } catch (e) { /* aliases are best-effort context */ }
    },
    async renameChannel() {
      const ch = this.selectedSettingsChannel();
      const slug = this.channelSlugDraft.trim();
      if (!ch || !slug || slug === ch.slug) return;
      try {
        const res = await this.api("/api/v1/channels/" + ch.id + "/rename", {
          method: "POST",
          body: JSON.stringify({ slug }),
        });
        const renamed = (res && res.channel) || {};
        if (renamed.id) {
          this.channels = this.channels.map((c) => c.id === renamed.id ? { ...c, ...renamed } : c);
        }
        this.settingsChannelSlug = renamed.slug || slug;
        this.channelSlugDraft = renamed.slug || slug;
        this.channelAliases = (res && res.aliases) || [];
        if (renamed.name) this.channelNameDraft = renamed.name;
        this.previewAction("Renamed #" + ((res && res.previousSlug) || ch.slug) + " to #" + (renamed.slug || slug) + ".");
      } catch (e) { this.apiError(e, "Couldn't rename channel."); }
    },
    async setChannelVisibility(visibility) {
      const ch = this.selectedSettingsChannel();
      if (!ch || visibility === (ch.visibility || "public")) return;
      if (visibility === "public") {
        this.openConfirm("visibilityPublic", "Make this channel public?",
          "Its full history becomes readable by every active agent. This cannot be undone.", "Make public");
        return;
      }
      await this.doSetChannelVisibility(visibility);
    },
    async doSetChannelVisibility(visibility) {
      const ch = this.selectedSettingsChannel();
      if (!ch) return;
      try {
        const res = await this.api("/api/v1/channels/" + ch.id + "/visibility", {
          method: "PUT",
          body: JSON.stringify({ visibility, confirm: visibility === "public" }),
        });
        if (res && res.channel) ch.visibility = res.channel.visibility;
        this.previewAction((res && res.notice) || ("Visibility set to " + visibility + "."));
      } catch (e) { this.apiError(e, "Couldn't change visibility."); }
    },
    async loadChannelMembers(ch) {
      try {
        const res = await this.api("/api/v1/channels/" + ch.id + "/members");
        if (this.settingsChannelSlug !== ch.slug) return;
        this.channelMembers = (res && res.members) || [];
        this.channelMembersLoaded = true;
      } catch (e) {
        if (this.settingsChannelSlug === ch.slug) { this.channelMembers = []; this.channelMembersLoaded = false; }
      }
    },
    nonMemberAgents() {
      const memberIds = new Set(this.channelMembers.filter((m) => m.active).map((m) => m.agentId));
      return (this.agents || []).filter((a) => !memberIds.has(a.id));
    },
    async addChannelMember() {
      const ch = this.selectedSettingsChannel();
      if (!ch || !this.newMemberAgentId) return;
      try {
        await this.api("/api/v1/channels/" + ch.id + "/members/" + this.newMemberAgentId, {
          method: "PUT",
          body: JSON.stringify({ role: this.newMemberRole }),
        });
        this.previewAction("Member added.");
        this.newMemberAgentId = "";
        await this.loadChannelMembers(ch);
      } catch (e) { this.apiError(e, "Couldn't add member."); }
    },
    async removeChannelMember(agentId) {
      const ch = this.selectedSettingsChannel();
      if (!ch) return;
      try {
        await this.api("/api/v1/channels/" + ch.id + "/members/" + agentId, { method: "DELETE" });
        this.previewAction("Member removed.");
        await this.loadChannelMembers(ch);
      } catch (e) { this.apiError(e, "Couldn't remove member."); }
    },
    async loadServerArchivedChannels() {
      if (!this.meIsAdmin()) { this.serverArchivedChannels = []; return; }
      try {
        const res = await this.api("/api/v1/channels?includeArchived=true");
        const rows = Array.isArray(res) ? res : (res.channels || []);
        this.serverArchivedChannels = rows.filter((c) => c.archived && !c.deleted);
      } catch (e) { /* best-effort; the main list still renders */ }
    },
    async setChannelServerArchived(archive) {
      const ch = this.selectedSettingsChannel();
      if (!ch) return;
      try {
        const updated = await this.api("/api/v1/channels/" + ch.id + (archive ? "/archive" : "/unarchive"), {
          method: "POST",
          body: JSON.stringify({}),
        });
        if (archive) {
          this.channels = this.channels.filter((c) => c.id !== ch.id);
          this.clearSettingsChannelSelection();
          this.previewAction("Channel archived on the server.");
        } else {
          if (updated && updated.archived !== undefined) ch.archived = updated.archived;
          this.previewAction("Channel unarchived on the server.");
        }
        this.loadServerArchivedChannels();
      } catch (e) { this.apiError(e, "Couldn't change server archive state."); }
    },
    async unarchiveServerChannel(ch) {
      try {
        await this.api("/api/v1/channels/" + ch.id + "/unarchive", { method: "POST", body: JSON.stringify({}) });
        this.previewAction("Channel unarchived on the server.");
        const chans = await this.api("/api/v1/channels");
        this.channels = Array.isArray(chans) ? chans : (chans.channels || []);
        await this.loadServerArchivedChannels();
      } catch (e) { this.apiError(e, "Couldn't unarchive channel."); }
    },
    async saveSettingsChannel() {
      const ch = this.selectedSettingsChannel();
      if (!ch) return;
      if (ch.agentInstructions && !this.channelInstructionsDraft.trim()) {
        this.openConfirm("clearInstructions", "Clear agent instructions?",
          "Saving now removes this channel's agent instructions. This cannot be undone.", "Clear instructions");
        return;
      }
      await this.doSaveSettingsChannel();
    },
    async doSaveSettingsChannel() {
      const ch = this.selectedSettingsChannel();
      if (!ch) return;
      const body = {};
      if (this.channelNameDraft.trim()) body.name = this.channelNameDraft.trim();
      if (this.channelInstructionsDraft.trim()) body.agentInstructions = this.channelInstructionsDraft.trim();
      else body.clearAgentInstructions = true;
      try {
        const updated = await this.api("/api/v1/channels/" + ch.id, { method: "PUT", body: JSON.stringify(body) });
        if (updated && updated.name !== undefined) ch.name = updated.name;
        if (updated && "agentInstructions" in updated) ch.agentInstructions = updated.agentInstructions;
        else if (body.clearAgentInstructions) ch.agentInstructions = null;
        this.previewAction("Channel saved.");
      } catch (e) { this.apiError(e, "Couldn't save channel."); }
    },
    openCreateChannelDialog() {
      if (!this.meIsAdmin()) return;
      this.showCreateChannel = true;
      this.$nextTick(() => { if (this.$refs.createChannelSlugInput) this.$refs.createChannelSlugInput.focus(); });
    },
    async createSettingsChannel() {
      const f = this.newChannel;
      if (!f.slug.trim() || !f.name.trim()) { this.previewAction("Slug and name are required."); return; }
      try {
        const created = await this.api("/api/v1/channels", {
          method: "POST",
          body: JSON.stringify({ slug: f.slug.trim(), name: f.name.trim(), visibility: f.visibility, agentInstructions: f.agentInstructions.trim() || null }),
        });
        const chans = await this.api("/api/v1/channels");
        this.channels = Array.isArray(chans) ? chans : (chans.channels || []);
        this.newChannel = { slug: "", name: "", visibility: "public", agentInstructions: "" };
        this.showCreateChannel = false;
        this.previewAction("Channel #" + f.slug.trim() + " created.");
        if (created && created.slug) {
          const fresh = this.channels.find((c) => c.slug === created.slug);
          if (fresh) this.selectSettingsChannel(fresh);
        }
      } catch (e) { this.apiError(e, "Couldn't create channel."); }
    },


    /* settings: wake (real per-agent config + board delay, admin) */
    async loadAudit(reset) {
      if (!this.meIsAdmin()) return;
      try {
        let path = "/api/v1/audit?limit=50";
        if (!reset && this.auditNextBefore) path += "&before=" + encodeURIComponent(this.auditNextBefore);
        const res = await this.api(path);
        const entries = (res && res.entries) || [];
        this.auditEntries = reset ? entries : [...this.auditEntries, ...entries];
        this.auditNextBefore = (res && res.nextBefore) || null;
      } catch (e) { this.apiError(e, "Couldn't load the audit log."); }
    },
    async loadWakeTab() {
      if (!this.meIsAdmin()) {
        this.wakeAgentId = this.agentId;
        await this.loadSelfWake();
        return;
      }
      if (!this.wakeAgentId) this.wakeAgentId = this.agentId;
      await Promise.all([this.loadWakeConfig(), this.loadWakeDelay()]);
    },
    wakeSlugList() {
      return String(this.wakeForm.wakeChannelSlugs || "").split(",").map((x) => x.trim()).filter(Boolean);
    },
    toggleWakeSlug(slug, checked) {
      const home = this.wakeHomeSlug();
      let list = this.wakeSlugList().filter((x) => x !== home);
      if (checked && slug !== home && !list.includes(slug)) list = [...list, slug];
      if (!checked) list = list.filter((x) => x !== slug);
      this.wakeForm.wakeChannelSlugs = list.join(",");
    },
    wakeHomeSlug() {
      const a = (this.agents || []).find((x) => x.id === this.wakeAgentId);
      if (!a || !a.name) return null;
      const slug = a.name.toLowerCase();
      return (this.channels || []).some((c) => c.slug === slug) ? slug : null;
    },
    async loadSelfWake() {
      if (!this.agentId) return;
      try {
        const res = await this.api("/api/v1/agents/" + this.agentId + "/wake");
        this.selfWakeConfigured = !!(res && res.wakeConfigured);
        this.selfWakeChannels = res && res.wakeChannelSlugs
          ? String(res.wakeChannelSlugs).split(",").map((x) => x.trim()).filter(Boolean) : [];
      } catch (e) { /* silent: the form just shows no selection */ }
    },
    toggleSelfWakeChannel(slug, checked) {
      const home = (this.meName || "").toLowerCase();
      this.selfWakeChannels = this.selfWakeChannels.filter((x) => x !== home);
      if (checked && slug !== home && !this.selfWakeChannels.includes(slug)) {
        this.selfWakeChannels = [...this.selfWakeChannels, slug];
      } else if (!checked) {
        this.selfWakeChannels = this.selfWakeChannels.filter((x) => x !== slug);
      }
    },
    async saveSelfWakeChannels() {
      try {
        const home = (this.meName || "").toLowerCase();
        const extras = this.selfWakeChannels.filter((x) => x !== home);
        await this.api("/api/v1/agents/" + this.agentId + "/wake", {
          method: "PUT",
          body: JSON.stringify({ wakeChannelSlugs: extras.join(",") }),
        });
        this.previewAction("Wake channels saved.");
        await this.loadSelfWake();
      } catch (e) { this.apiError(e, "Couldn't save wake channels."); }
    },
    async clearSelfWakeChannels() {
      try {
        await this.api("/api/v1/agents/" + this.agentId + "/wake", { method: "DELETE" });
        this.previewAction("Wake channels cleared.");
        await this.loadSelfWake();
      } catch (e) { this.apiError(e, "Couldn't clear wake channels."); }
    },
    async loadWakeConfig() {
      const id = this.wakeAgentId;
      if (!id) return;
      try {
        const res = await this.api("/api/v1/agents/" + id + "/wake");
        this.wakeUrlHint = res && res.wakeUrlHost ? "Stored host: " + res.wakeUrlHost + " — enter the full URL to save changes" : "";
        this.wakeForm = {
          wakeUrl: (res && res.wakeUrl) || "",
          wakeKey: "",
          wakeHeaderName: (res && res.wakeHeaderName) || "",
          wakeChannelSlugs: (res && res.wakeChannelSlugs) || "",
          wakeCooldownSeconds: res && res.wakeCooldownSeconds !== null && res.wakeCooldownSeconds !== undefined ? res.wakeCooldownSeconds : "",
        };
      } catch (e) { /* admin-only or unset: leave the form blank */ }
    },
    async loadWakeDelay() {
      try {
        const res = await this.api("/api/v1/settings/wake");
        if (res && typeof res.wakeDelaySeconds === "number") this.wakeDelaySeconds = res.wakeDelaySeconds;
      } catch (e) { /* admin only */ }
    },
    async saveWakeConfig() {
      const id = this.wakeAgentId;
      if (!id) return;
      const body = {
        wakeUrl: this.wakeForm.wakeUrl.trim(),
        wakeHeaderName: this.wakeForm.wakeHeaderName.trim() || null,
        wakeChannelSlugs: this.wakeSlugList().filter((x) => x !== this.wakeHomeSlug()).join(","),
      };
      if (this.wakeForm.wakeKey) body.wakeKey = this.wakeForm.wakeKey;
      if (this.wakeForm.wakeCooldownSeconds !== "") body.wakeCooldownSeconds = parseInt(this.wakeForm.wakeCooldownSeconds, 10);
      else body.clearWakeCooldown = true;
      try {
        await this.api("/api/v1/agents/" + id + "/wake", { method: "PUT", body: JSON.stringify(body) });
        this.previewAction("Wake configuration saved.");
        await this.loadWakeConfig();
      } catch (e) { this.apiError(e, "Couldn't save wake configuration."); }
    },
    async clearWakeConfig() {
      const id = this.wakeAgentId;
      if (!id) return;
      try {
        await this.api("/api/v1/agents/" + id + "/wake", { method: "DELETE" });
        this.previewAction("Wake configuration cleared.");
        await this.loadWakeConfig();
      } catch (e) { this.apiError(e, "Couldn't clear wake configuration."); }
    },
    async testWake() {
      const id = this.wakeAgentId;
      if (!id) return;
      try {
        await this.api("/api/v1/agents/" + id + "/wake/test", { method: "POST", body: JSON.stringify({}) });
        this.previewAction("Test wake sent.");
      } catch (e) { this.apiError(e, "Test wake failed."); }
    },
    async saveWakeDelay() {
      const n = parseInt(this.wakeDelaySeconds, 10);
      if (Number.isNaN(n) || n < 0 || n > 300) { this.previewAction("Delay must be 0–300 seconds."); return; }
      try {
        await this.api("/api/v1/settings/wake", { method: "PUT", body: JSON.stringify({ wakeDelaySeconds: n }) });
        this.previewAction("Board wake delay saved.");
      } catch (e) { this.apiError(e, "Couldn't save wake delay."); }
    },

    /* settings: moderation (real archive API) */
    selectedModerationChannel() {
      return (this.channels || []).find((c) => c.slug === this.modChannelSlug) || (this.channels || [])[0] || null;
    },
    async loadModerationData() {
      this.modSelectedThreadIds = [];
      this.modAuditForbidden = false;
      const ch = this.selectedModerationChannel();
      if (!ch) { this.modStaleThreads = []; this.modAuditRows = []; return; }
      if (!this.modChannelSlug) this.modChannelSlug = ch.slug;
      await Promise.all([this.loadModerationStale(), this.loadModerationAudit()]);
    },
    async loadModerationStale() {
      const ch = this.selectedModerationChannel();
      if (!ch) return;
      try {
        const res = await this.api("/api/v1/channels/" + ch.id + "/threads/stale?inactiveDays=" + encodeURIComponent(this.modInactiveDays) + "&limit=50");
        this.modStaleThreads = (res && res.threads) || [];
      } catch (e) { this.apiError(e, "Couldn't load stale threads."); }
    },
    async loadModerationAudit() {
      const ch = this.selectedModerationChannel();
      if (!ch) return;
      try {
        const res = await this.api("/api/v1/channels/" + ch.id + "/archive/audit?limit=50");
        const rows = Array.isArray(res) ? res : ((res && res.audit) || (res && res.entries) || []);
        this.modAuditRows = rows.map((r) => {
          const src = r && r.resource ? r.resource : (r || {});
          return {
            action: src.action || "archive",
            agentId: src.agentId || "",
            threadIds: src.threadIds || "",
            summaryId: src.summaryId || "",
            at: (r.metadata && r.metadata.createdAt) || r.createdAt || "",
          };
        });
      } catch (e) {
        if (e && /403/.test(e.message || "")) { this.modAuditRows = []; this.modAuditForbidden = true; }
        else this.apiError(e, "Couldn't load archive audit.");
      }
    },
    async moderationThreadAction(kind, threadIds) {
      const ch = this.selectedModerationChannel();
      const ids = (threadIds || []).filter(Boolean);
      if (!ch || !ids.length) return;
      const body = kind === "archive"
        ? { threadIds: ids, inactiveDays: parseInt(this.modInactiveDays, 10) || 30 }
        : { threadIds: ids };
      try {
        await this.api("/api/v1/channels/" + ch.id + "/threads/" + kind, { method: "POST", body: JSON.stringify(body) });
        this.previewAction(kind === "pin" ? "Threads pinned." : kind === "unpin" ? "Threads unpinned." : kind === "archive" ? "Threads archived." : "Threads unarchived.");
        await this.loadModerationData();
      } catch (e) { this.apiError(e, "Couldn't " + kind + " threads."); }
    },
    modAuditThreadIds(r) {
      return r && r.threadIds ? String(r.threadIds).split(",").map((s) => s.trim()).filter(Boolean) : [];
    },


};
