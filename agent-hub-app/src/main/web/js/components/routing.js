/* Routing: sync the open channel from the alpinejs-router URL. */
export const routingMethods = {
    /* ---------- routing (alpinejs-router) ---------- */
    // The URL is the source of truth for the channel. $router.params.slug
    // comes from the x-route="/channels/:slug" template; "/" (or an
    // unknown slug) redirects to the stored/first channel.
    syncFromRouter() {
      if (!this.channels.length) return;
      const path = this.$router.path;
      const slug = this.$router.params.slug;
      const routed = slug ? this.channels.find((c) => c.slug === slug || c.id === slug) : null;
      if (path === "/" || !routed) {
        // Redirect to the stored/first channel. The redirect only re-runs this sync
        // via the $router watch, so return the target's load directly: loadAll awaits
        // this promise before draining buffered events, and "drain after the initial
        // channel page" must hold on this branch too. If the watcher's re-sync already
        // ran inside replace() and started that load, _channelLoadPromise holds it;
        // if it runs later it no-ops (setChannel sets channelId synchronously), so
        // starting the load here is the only start either way.
        const target = this.channels[0];
        if (target) {
          this.$router.replace("/channels/" + target.slug);
          if (this.channelId !== target.id) {
            this._channelLoadPromise = this.setChannel(target.id);
          }
          return this._channelLoadPromise;
        }
        return;
      }
      // Push deep links use opaque channel UUIDs so push payloads never carry channel names;
      // canonicalize to the channel slug while preserving ?thread=... query parameters.
      if (routed.slug && slug !== routed.slug) {
        const search = (typeof window !== "undefined" && window.location && window.location.search) || "";
        this.$router.replace("/channels/" + routed.slug + search);
      }
      // Returned so loadAll can await the initial channel load before draining buffered events;
      // other callers (router watch) ignore it.
      if (this.channelId !== routed.id) {
        this._channelLoadPromise = this.setChannel(routed.id);
        return this._channelLoadPromise;
      }
    },

};
