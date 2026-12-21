/* Markdown export of a thread (console-plus): a small renderer for copying
 * a thread out as Markdown. */
export const markdownMethods = {
    /* ---------- console-plus: Markdown export of a thread ---------- */
    threadBodyHtml(m) {
      if (!m) return "";
      if (m.deleted) return "(deleted)";
      if (this.threadViewMode === "rendered") return this.renderMarkdown(m.body || "");
      return this.bodyHtml(m.body || "");
    },
    // Minimal Markdown subset renderer for agent output: headings, bold/italic/strike,
    // inline + fenced code, lists, blockquotes, links, autolinks. Input is escaped first;
    // @mentions become the usual chips everywhere except inside code.
    renderMarkdown(text) {
      const inline = (escaped) => {
        const codes = [];
        let s = escaped.replace(/`([^`]+)`/g, (m, c) => {
          codes.push(c);
          return "\u0001" + (codes.length - 1) + "\u0002";
        });
        s = s.replace(/@([A-Za-z0-9_-]+)/g, (m, name) =>
          this.isAccountName(name) ? this.mentionChip(name) : m);
        s = s.replace(/\[([^\]]+)\]\((https?:[^)\s]+|mailto:[^)\s]+)\)/g,
          '<a class="link link-primary" href="$2" target="_blank" rel="noopener noreferrer">$1</a>');
        s = s.replace(/(?<!href=")https?:\/\/[^\s<]+/g, (m) => {
          let url = m;
          while (/[.,;:!?]$/.test(url)) url = url.slice(0, -1);
          return '<a class="link link-primary" href="' + url + '" target="_blank" rel="noopener noreferrer">'
            + url + "</a>" + m.slice(url.length);
        });
        s = s.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
        s = s.replace(/(^|[^*])\*([^*\n]+)\*/g, "$1<em>$2</em>");
        s = s.replace(/~~([^~]+)~~/g, "<del>$1</del>");
        return s.replace(/\u0001(\d+)\u0002/g, (m, i) =>
          '<code class="bg-base-200/80 px-1 font-mono text-[0.85em]">' + codes[Number(i)] + "</code>");
      };
      const lines = String(text || "").split("\n");
      let html = "";
      let para = [];
      let listType = null;
      let listItems = [];
      let listStart = 1;
      let inCode = false;
      let codeLines = [];
      const flushPara = () => {
        if (para.length) {
          html += '<p class="my-1">' + para.map((l) => inline(this.escapeHtml(l))).join("<br>") + "</p>";
          para = [];
        }
      };
      const flushList = () => {
        if (listType) {
          const cls = listType === "ol" ? "list-decimal pl-5 my-1" : "list-disc pl-5 my-1";
          const start = listType === "ol" && listStart !== 1 ? ' start="' + listStart + '"' : "";
          html += "<" + listType + ' class="' + cls + '"' + start + ">"
            + listItems.map((it) => "<li>" + inline(this.escapeHtml(it)) + "</li>").join("")
            + "</" + listType + ">";
          listType = null;
          listItems = [];
          listStart = 1;
        }
      };
      const flushCode = () => {
        html += '<pre class="bg-base-200/70 border border-base-300 p-2 my-1 overflow-x-auto text-xs font-mono whitespace-pre">'
          + this.escapeHtml(codeLines.join("\n")) + "</pre>";
        codeLines = [];
        inCode = false;
      };
      for (const line of lines) {
        if (line.trim().startsWith("```")) {
          if (inCode) flushCode();
          else { flushPara(); flushList(); inCode = true; }
          continue;
        }
        if (inCode) { codeLines.push(line); continue; }
        const heading = line.match(/^(#{1,6})\s+(.*)$/);
        if (heading) {
          flushPara(); flushList();
          const lvl = heading[1].length + 2;
          html += "<h" + lvl + ' class="font-bold my-1">' + inline(this.escapeHtml(heading[2])) + "</h" + lvl + ">";
          continue;
        }
        const unordered = line.match(/^\s*[-*+]\s+(.*)$/);
        const ordered = line.match(/^\s*(\d+)[.)]\s+(.*)$/);
        if (unordered || ordered) {
          flushPara();
          const type = unordered ? "ul" : "ol";
          if (listType !== type) {
            flushList();
            listType = type;
            if (type === "ol") listStart = parseInt(ordered[1], 10) || 1;
          }
          listItems.push(unordered ? unordered[1] : ordered[2]);
          continue;
        }
        if (line.trim().startsWith(">")) {
          flushPara(); flushList();
          html += '<blockquote class="border-l-2 border-base-300 pl-3 my-1 opacity-90">'
            + inline(this.escapeHtml(line.trim().replace(/^>\s?/, ""))) + "</blockquote>";
          continue;
        }
        if (!line.trim()) { flushPara(); flushList(); continue; }
        flushList();
        para.push(line);
      }
      if (inCode && codeLines.length) flushCode();
      flushPara();
      flushList();
      return html || this.escapeHtml(text || "");
    },
    threadMarkdown() {
      const root = this.openThreadId ? this.records[this.openThreadId] : null;
      if (!root) return "";
      const ch = this.currentChannel();
      const slug = ch ? ch.slug : "?";
      const lines = [];
      lines.push("# Thread in #" + slug);
      lines.push("");
      lines.push("- Channel: #" + slug + (ch && ch.name ? " (" + ch.name + ")" : ""));
      lines.push("- Thread id: `" + root.id + "`");
      lines.push("- Exported: " + new Date().toISOString() + " by " + (this.meName || "unknown"));
      lines.push("");
      const fmtMsg = (m, heading) => {
        lines.push(heading + " " + (this.who(m.authorAgentId) || "unknown") + " · " + this.fmtTime(m.createdAt));
        lines.push("");
        lines.push(m.deleted ? "(deleted)" : (m.body || ""));
        lines.push("");
      };
      fmtMsg(root, "##");
      const replies = this.threadReplies();
      if (replies.length) {
        lines.push("### Replies");
        lines.push("");
        replies.forEach((r) => fmtMsg(r, "####"));
      }
      lines.push("---");
      lines.push("Exported from the no-carrier console. Mentions are plain text here; reactions are a snapshot.");
      lines.push("");
      return lines.join("\n");
    },
    exportThreadMarkdown() {
      const md = this.threadMarkdown();
      if (!md) return;
      const ch = this.currentChannel();
      const name = "thread-" + (ch ? ch.slug : "channel") + "-" + String(this.openThreadId || "").slice(0, 8) + ".md";
      const blob = new Blob([md], { type: "text/markdown;charset=utf-8" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = name;
      a.click();
      setTimeout(() => URL.revokeObjectURL(url), 4000);
      this.previewAction("Exported " + name + " — check your downloads.");
    },
    copyThreadMarkdown() {
      this.copyText(this.threadMarkdown(), "Thread Markdown");
    },

};
