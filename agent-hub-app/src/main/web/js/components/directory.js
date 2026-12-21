/* Directory reads: heartbeat, agent list, channel list and the admin agent
 * inventory (plus the local inventory patch applied from agent SSE events). */
export const directoryMethods = {
    // Refresh directory on (re)connect catch-up and explicit settings actions
    // (live agent events upsert between fetches); heartbeat on connect and on
    // the SSE session interval — lastSeenAt only moves via heartbeat.
    async sendHeartbeat() {
      if (!this.agentId) return;
      try {
        const updated = await this.api("/api/v1/agents/" + this.agentId + "/heartbeat", { method: "POST", body: JSON.stringify({}) });
        if (updated && updated.lastSeenAt) {
          const self = (this.agents || []).find((a) => a.id === this.agentId);
          if (self) self.lastSeenAt = updated.lastSeenAt;
        }
      } catch (err) {
        if (err.message === "bad key") this.apiError(err);
      }
    },
    async loadAgents() {
      try {
        const dir = await this.api("/api/v1/agents");
        this.agents = Array.isArray(dir) ? dir : (dir.agents || []);
        this.agents.forEach((a) => { if (a && a.id && a.name) this.nameCache[a.id] = a.name; });
        // Awaited (best-effort inside): the inventory assigns wholesale, so
        // firing it unawaited here would let its response land after the
        // buffered drain below and erase a live credential/name patch the
        // drain applies through the serialized queue.
        if (this.meIsAdmin()) await this.loadAgentInventory();
      } catch (err) {
        if (err.message === "bad key") this.apiError(err);
      }
    },
    // Channel-list counterpart of loadAgents: read only on (re)connect catch-up (the queued
    // _runCatchUpFetches task); live channel events upsert between fetches (see onSseChannel).
    async loadChannels() {
      try {
        const chans = await this.api("/api/v1/channels");
        this.channels = Array.isArray(chans) ? chans : (chans.channels || []);
      } catch (err) {
        if (err.message === "bad key") this.apiError(err);
      }
    },
    agentCaps(a) {
      // Wire capabilities are a JSON array (ApiAgentDto.capabilities is List<String>);
      // a comma-separated string is tolerated for older payloads.
      if (!a || !a.capabilities) return [];
      if (Array.isArray(a.capabilities)) {
        return a.capabilities.map((s) => String(s).trim()).filter(Boolean);
      }
      return String(a.capabilities).split(",").map((s) => s.trim()).filter(Boolean);
    },
    async loadAgentInventory() {
      try {
        const res = await this.api("/api/v1/admin/agents");
        const rows = (res && res.agents) || [];
        const map = {};
        rows.forEach((r) => { if (r && r.id) map[r.id] = r; });
        this.agentInventory = map;
      } catch (err) { /* admin inventory is best-effort; directory still renders */ }
    },
    // Local inventory patch from an agent event's DTO (see onSseAgent): name,
    // lifecycle status, roles and lastSeen follow the event. Credential states ride the same
    // frame for administrator subscribers only (id/state, never a hash or key) and replace the
    // entry's credentials when present; a frame without them leaves the last loaded states.
    patchAgentInventory(agent, credentials) {
      if (!agent || !agent.id) return;
      const inv = this.agentInventory || {};
      const cur = inv[agent.id] || null;
      const next = cur ? { ...cur } : { id: agent.id, credentials: [], roles: [] };
      if (agent.name) next.name = agent.name;
      if (agent.lifecycleState) next.status = agent.lifecycleState;
      if (agent.lastSeenAt) next.lastSeen = agent.lastSeenAt;
      if (Array.isArray(credentials)) next.credentials = credentials;
      // Wire capabilities are a JSON array (see agentCaps); the server inventory
      // lists them after the admin role, grants only. Admin follows the agent's
      // current (or last known) name only — a stale admin role in cur.roles is
      // not retained across a rename.
      const admin = ((agent.name || (cur && cur.name) || "").toLowerCase() === "admin");
      next.roles = [...new Set([...(admin ? ["admin"] : []), ...this.agentCaps(agent)])];
      this.agentInventory = { ...inv, [agent.id]: next };
    },
};
