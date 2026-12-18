/* Composer (console-plus): Enter sends, mention suggestions and chips. */
export const composerMethods = {
    /* ---------- console-plus: composer (Enter sends, Shift+Enter newline) ---------- */
    composerKeydown(e) {
      if (e.isComposing) return;
      if (this.showMentionSuggestions && this.mentionSuggestions.length) {
        if (e.key === "ArrowDown") {
          e.preventDefault();
          this.mentionActiveIndex = (this.mentionActiveIndex + 1) % this.mentionSuggestions.length;
          return;
        }
        if (e.key === "ArrowUp") {
          e.preventDefault();
          this.mentionActiveIndex = (this.mentionActiveIndex + this.mentionSuggestions.length - 1) % this.mentionSuggestions.length;
          return;
        }
        if (e.key === "Enter" || e.key === "Tab") {
          e.preventDefault();
          this.insertMention(this.mentionSuggestions[this.mentionActiveIndex]);
          return;
        }
        if (e.key === "Escape") {
          e.preventDefault();
          e.stopPropagation();
          this.showMentionSuggestions = false;
          return;
        }
      }
      if (e.key === "Backspace" && this.removeAdjacentMention("before")) {
        e.preventDefault();
        return;
      }
      if (e.key === "Delete" && this.removeAdjacentMention("after")) {
        e.preventDefault();
        return;
      }
      if (e.key === "Enter" && !e.shiftKey) {
        e.preventDefault();
        this.sendCurrent();
      }
    },
    // Backspace/Delete next to a chip removes the whole mention token (the
    // synthesized separator space would otherwise be instantly restored by
    // extraction, making the chip impossible to backspace away).
    removeAdjacentMention(direction) {
      const text = this.composerText || "";
      const pos = this.composerCaretOffset();
      if (direction === "before") {
        const m = text.slice(0, pos).match(/@([A-Za-z0-9_-]+) ?$/);
        if (!m || !this.isAccountName(m[1])) return false;
        const start = pos - m[0].length;
        this.composerText = text.slice(0, start) + text.slice(pos);
        this.renderComposer(start);
      } else {
        const m = text.slice(pos).match(/^@([A-Za-z0-9_-]+) ?/);
        if (!m || !this.isAccountName(m[1])) return false;
        this.composerText = text.slice(0, pos) + text.slice(pos + m[0].length);
        this.renderComposer(pos);
      }
      this.updateMentionSuggestions();
      return true;
    },
    // The composer is contenteditable: account mentions render as inline chips
    // (contenteditable=false spans with an x to remove) directly in the text.
    // composerText stays the canonical plain-text form ("@name" tokens, \n breaks).
    extractComposerText(root) {
      const textOf = (node) => {
        if (node.nodeType === 3) return (node.nodeValue || "").replace(/\u200B/g, "");
        if (node.nodeType !== 1) return "";
        if (node.classList && node.classList.contains("composer-mention-chip")) {
          let out = "@" + (node.dataset.name || "");
          // A chip is always followed by a separator space in the plain text, but
          // only synthesize one when the following content doesn't already start
          // with whitespace (a trailing space after the last chip collapses in
          // the DOM, and re-adding it unconditionally would accumulate spaces).
          let next = node.nextSibling;
          let nextText = null;
          while (next) {
            if (next.nodeType === 3) { nextText = next.nodeValue || ""; break; }
            if (next.nodeType === 1 && next.tagName === "BR") { nextText = "\n"; break; }
            if (next.nodeType === 1) { nextText = textOf(next); break; }
            next = next.nextSibling;
          }
          if (nextText === null || !/^\s/.test(nextText)) out += " ";
          return out;
        }
        if (node.tagName === "BR") return "\n";
        let s = "";
        let prevWasChip = false;
        node.childNodes.forEach((c) => {
          const isBlock = c.nodeType === 1 && (c.tagName === "DIV" || c.tagName === "P");
          if (isBlock && s && !s.endsWith("\n")) s += "\n";
          let piece = textOf(c);
          // The separator after a chip renders as nbsp in the DOM (a plain trailing
          // space would collapse); normalize it back to a regular space here.
          if (prevWasChip && c.nodeType === 3) piece = piece.replace(/^\u00A0/, " ");
          s += piece;
          prevWasChip = c.nodeType === 1 && c.classList && c.classList.contains("composer-mention-chip");
        });
        return s;
      };
      const text = textOf(root);
      // A lone trailing break in an otherwise-empty editor is the browser's
      // placeholder artifact, not user input; real trailing line breaks
      // (Shift+Enter at the end of the text) are preserved.
      return text === "\n" ? "" : text;
    },
    composerCaretOffset() {
      const el = this.$refs.composerInput;
      const sel = window.getSelection();
      if (!el || !sel.rangeCount || !el.contains(sel.anchorNode)) return (this.composerText || "").length;
      const range = sel.getRangeAt(0);
      const pre = range.cloneRange();
      pre.selectNodeContents(el);
      pre.setEnd(range.startContainer, range.startOffset);
      const tmp = document.createElement("div");
      tmp.appendChild(pre.cloneContents());
      return this.extractComposerText(tmp).length;
    },
    restoreComposerCaret(offset) {
      const el = this.$refs.composerInput;
      if (!el) return;
      el.focus();
      const sel = window.getSelection();
      const range = document.createRange();
      let pos = 0;
      let placed = false;
      const visit = (node) => {
        if (placed) return;
        if (node.nodeType === 3) {
          const len = node.nodeValue.length;
          if (offset <= pos + len) { range.setStart(node, offset - pos); placed = true; }
          else pos += len;
          return;
        }
        if (node.nodeType !== 1) return;
        if (node.classList && node.classList.contains("composer-mention-chip")) {
          const nameLen = ("@" + node.dataset.name).length;
          // Mirror extraction: a separator space counts after the chip only when
          // the following content doesn't already start with whitespace.
          let sep = 1;
          let sib = node.nextSibling;
          while (sib) {
            if (sib.nodeType === 3) { if (/^\s/.test(sib.nodeValue || "")) sep = 0; break; }
            if (sib.nodeType === 1) { if (sib.tagName === "BR" || /^\s/.test(this.extractComposerText(sib))) sep = 0; break; }
            sib = sib.nextSibling;
          }
          const len = nameLen + sep;
          if (offset < pos + nameLen) { range.setStart(node.firstChild, offset - pos); placed = true; }
          else if (offset <= pos + len) {
            // Caret at/after the separator belongs after the chip span, not inside it
            // (typing inside a contenteditable=false chip would go nowhere).
            const parent = node.parentNode;
            range.setStart(parent, [...parent.childNodes].indexOf(node) + 1);
            placed = true;
          }
          else pos += len;
          return;
        }
        if (node.tagName === "BR") {
          if (offset <= pos + 1) {
            const idx = [...node.parentNode.childNodes].indexOf(node);
            range.setStart(node.parentNode, idx + (offset > pos ? 1 : 0));
            placed = true;
          } else pos += 1;
          return;
        }
        for (const child of node.childNodes) { visit(child); if (placed) return; }
      };
      visit(el);
      if (!placed) { range.selectNodeContents(el); range.collapse(false); }
      sel.removeAllRanges();
      sel.addRange(range);
    },
    renderComposer(caretOverride) {
      const el = this.$refs.composerInput;
      if (!el) return;
      const text = this.composerText || "";
      const caret = typeof caretOverride === "number" ? caretOverride : this.composerCaretOffset();
      let html = "";
      let last = 0;
      let m;
      const re = /@([A-Za-z0-9_-]+)/g;
      let afterChip = false;
      const pushText = (t) => {
        if (!t) return;
        let chunk = t;
        // Render the separator after a chip as nbsp so a visible gap (and the
        // caret after it) exists even when the chip ends the composer text.
        if (afterChip && chunk.startsWith(" ")) chunk = "\u00A0" + chunk.slice(1);
        html += this.escapeHtml(chunk).replace(/\n/g, "<br>");
        afterChip = false;
      };
      while ((m = re.exec(text)) !== null) {
        if (!this.isAccountName(m[1])) continue;
        pushText(text.slice(last, m.index));
        html += '<span class="composer-mention-chip mention-chip' + (m[1].toLowerCase() === (this.meName || "").toLowerCase() ? " me" : "")
          + '" contenteditable="false" data-name="' + m[1] + '">@' + m[1]
          + '<button type="button" class="composer-mention-x" data-mention-remove="' + m[1] + '" aria-label="Remove mention">×</button></span>';
        afterChip = true;
        last = m.index + m[0].length;
      }
      pushText(text.slice(last));
      // A trailing <br> gets pruned when assigned via innerHTML on a
      // contenteditable; a zero-width sentinel after it keeps the break
      // alive (extraction strips it, so it never reaches the sent text).
      if (html.endsWith("<br>")) html += "\u200B";
      el.innerHTML = html;
      this.restoreComposerCaret(Math.min(Math.max(caret, 0), text.length));
    },
    composerInput(ev) {
      const el = ev.target;
      const prev = this.composerText || "";
      const next = this.extractComposerText(el);
      this.composerText = next;
      if (!el.textContent.trim()) el.innerHTML = "";
      // A Shift+Enter at the end only appends line breaks; the browser's own
      // DOM is already correct there, and rebuilding via innerHTML would
      // prune/duplicate the trailing break. Keep the DOM, just canonicalize.
      const onlyTrailingBreaks = next.startsWith(prev) && /^\n+$/.test(next.slice(prev.length));
      if (!ev.isComposing && !onlyTrailingBreaks) this.renderComposer();
      this.updateMentionSuggestions();
    },
    composerChipMouseDown(ev) {
      const btn = ev.target.closest && ev.target.closest("[data-mention-remove]");
      if (btn) ev.preventDefault();
    },
    composerChipClick(ev) {
      const btn = ev.target.closest && ev.target.closest("[data-mention-remove]");
      if (btn) this.removeComposerMention(btn.getAttribute("data-mention-remove"));
    },
    updateMentionSuggestions() {
      const text = this.composerText || "";
      const pos = this.composerCaretOffset();
      const match = text.slice(0, pos).match(/@([A-Za-z0-9_-]*)$/);
      if (!match) {
        this.showMentionSuggestions = false;
        this.mentionSuggestions = [];
        this.mentionActiveIndex = 0;
        this.mentionStart = -1;
        return;
      }
      const query = match[1].toLowerCase();
      this.mentionStart = pos - match[0].length;
      const at = (a) => (a.name || "").toLowerCase().startsWith(query) ? 0 : 1;
      this.mentionSuggestions = (this.agents || [])
        .filter((a) => a && a.name && a.id !== this.agentId && a.name.toLowerCase().includes(query))
        .sort((x, y) => at(x) - at(y) || x.name.localeCompare(y.name))
        .slice(0, 8);
      this.mentionActiveIndex = 0;
      this.showMentionSuggestions = this.mentionSuggestions.length > 0;
    },
    insertMention(agent) {
      if (!agent) return;
      const text = this.composerText || "";
      const pos = this.composerCaretOffset();
      const start = this.mentionStart >= 0 ? this.mentionStart : pos;
      const insert = "@" + agent.name + " ";
      this.composerText = text.slice(0, start) + insert + text.slice(pos);
      this.showMentionSuggestions = false;
      this.mentionStart = -1;
      this.$nextTick(() => this.renderComposer(start + insert.length));
    },
    removeComposerMention(name) {
      const escaped = name.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
      const re = new RegExp("@" + escaped + "(?![A-Za-z0-9_-])", "g");
      this.composerText = (this.composerText || "").replace(re, "").replace(/ {2,}/g, " ").trimEnd();
      this.renderComposer();
      this.updateMentionSuggestions();
    },

};
