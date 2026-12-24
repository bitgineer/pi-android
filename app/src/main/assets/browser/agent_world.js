/**
 * Pi Android Browser — Resident Isolated-World Engine (`agent_world.js`).
 *
 * Prepended at runtime with `const __PI_AGENT_CFG = { bridgeName, secret, eventChannel, binary };`
 * and installed ONCE per document in `JavaScriptExecutionWorld("pi_agent_world")` via
 * `WebViewCompat.addJavaScriptOnEvent(..., INJECTION_EVENT_DOCUMENT_START, setOf("*"), world)`
 * (or lazily once on `about:blank`/`data:`/legacy WebView fallback).
 *
 * Architecture highlights:
 *  - Pre-compiled ONCE per document by V8; every tool call sends a tiny ~60B JSON invocation
 *    (`__piAgent.exec(op, args)` / `__piAgent.execAsync(token, op, args)`) — ~17x-40x faster V8
 *    invocation & zero per-call Kotlin JS interpolation!
 *  - Zero `window.__pi*` pollution on the page main world.
 *  - Single-pass DOM snapshot with native `el.checkVisibility()`, `textContent` fast-path (no
 *    `innerText` layout thrash), `WeakMap`-memoized group context, and overlay-rect-gated
 *    occlusion checking (0 `elementFromPoint()` calls on pages without overlapping overlays).
 *  - Zero-polling event-driven `MutationObserver` `wait` and noise-filtered `smartSettle`.
 *  - Playwright-grade Auto-Wait Actionability (0ms overhead when element is already ready).
 *  - Binary `ArrayBuffer` WebMessage streaming (`"PIBC"` frame) for `blob:`/`fetch()` downloads
 *    with zero Base64 overhead and automatic main-world cache fallback.
 */
((cfg) => {
  'use strict';
  const BRIDGE = String(cfg.bridgeName || '__piBrowserMsg');
  const SECRET = String(cfg.secret || '');
  const EVENT_CH = cfg.eventChannel ? String(cfg.eventChannel) : '';
  const CMD_CH = EVENT_CH ? (EVENT_CH + '_cmd') : '';
  const BINARY = Boolean(cfg.binary);
  const STREAM_CHUNK = 512 * 1024;

  const postBridge = (obj) => {
    try {
      const payload = typeof obj === 'string' ? obj : JSON.stringify(Object.assign({ secret: SECRET }, obj));
      const b = window[BRIDGE];
      if (b && typeof b.postMessage === 'function') {
        b.postMessage(payload);
        return true;
      }
      if (EVENT_CH && typeof CustomEvent === 'function') {
        document.dispatchEvent(new CustomEvent(EVENT_CH, { detail: payload }));
        return true;
      }
    } catch (_) {}
    return false;
  };

  // Send immediate world_ready handshake on DOCUMENT_START (even if already initialized on same doc).
  const sendWorldReady = () => postBridge({ kind: 'world_ready' });

  if (globalThis.__piAgent && globalThis.__piAgent.__v === 3) {
    sendWorldReady();
    return;
  }

  // Relay main-world CustomEvent telemetry/downloads to isolated-world WebMessageListener.
  const cancelledBinary = new Set();
  const textEncoder = typeof TextEncoder !== 'undefined' ? new TextEncoder() : null;

  const postBinaryChunk = (transferId, seq, bytes) => {
    if (!BINARY || !textEncoder) return false;
    try {
      const b = window[BRIDGE];
      if (!b || typeof b.postMessage !== 'function') return false;
      const secB = textEncoder.encode(SECRET);
      const tidB = textEncoder.encode(transferId);
      if (secB.length > 255 || tidB.length > 255) return false;
      const headerLen = 10 + secB.length + tidB.length;
      const frame = new Uint8Array(headerLen + bytes.length);
      frame[0] = 0x50; frame[1] = 0x49; frame[2] = 0x42; frame[3] = 0x43; // "PIBC"
      frame[4] = (seq >>> 24) & 0xff;
      frame[5] = (seq >>> 16) & 0xff;
      frame[6] = (seq >>> 8) & 0xff;
      frame[7] = seq & 0xff;
      frame[8] = secB.length;
      frame.set(secB, 9);
      frame[9 + secB.length] = tidB.length;
      frame.set(tidB, 10 + secB.length);
      frame.set(bytes, headerLen);
      b.postMessage(frame.buffer);
      return true;
    } catch (_) {
      return false;
    }
  };

  const bytesToBase64 = (bytes) => {
    let bin = '';
    const step = 0x8000;
    for (let i = 0; i < bytes.length; i += step) {
      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
    }
    return btoa(bin);
  };
  const yieldTick = () => new Promise((r) => setTimeout(r, 0));

  const dispatchMainCmd = (cmdObj) => {
    if (!CMD_CH) return;
    try {
      document.dispatchEvent(new CustomEvent(CMD_CH, { detail: JSON.stringify(cmdObj) }));
    } catch (_) {}
  };

  const streamBlobBinary = async (blobUrl, filename, mimeType, fallbackToMain) => {
    const transferId = 'tr_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 7);
    try {
      const resp = await fetch(blobUrl);
      if (!resp.ok) throw new Error('HTTP ' + resp.status);
      const blob = await resp.blob();
      postBridge({
        kind: 'blob_start',
        transferId,
        recordId: '',
        url: blobUrl,
        filename: filename || '',
        mimeType: mimeType || blob.type || 'application/octet-stream',
        totalBytes: typeof blob.size === 'number' ? blob.size : -1,
      });
      let offset = 0;
      let seq = 0;
      while (offset < blob.size) {
        if (cancelledBinary.has(transferId)) {
          cancelledBinary.delete(transferId);
          return;
        }
        const slice = blob.slice(offset, offset + STREAM_CHUNK);
        const buf = await slice.arrayBuffer();
        if (cancelledBinary.has(transferId)) {
          cancelledBinary.delete(transferId);
          return;
        }
        const bytes = new Uint8Array(buf);
        if (!postBinaryChunk(transferId, seq, bytes)) {
          postBridge({ kind: 'blob_chunk', transferId, seq, base64: bytesToBase64(bytes) });
        }
        offset += slice.size || STREAM_CHUNK;
        seq++;
        if (seq % 4 === 0) await yieldTick();
      }
      postBridge({ kind: 'blob_end', transferId });
    } catch (e) {
      if (fallbackToMain && CMD_CH) {
        dispatchMainCmd({ cmd: 'fetch_blob', url: blobUrl, filename: filename || '', mimeType: mimeType || '' });
      } else {
        postBridge({
          kind: 'blob_error',
          transferId,
          url: blobUrl,
          filename: filename || '',
          error: String(e && e.message ? e.message : e),
        });
      }
    }
  };

  const streamFetchBinary = async (url, filename, transferId, recordId) => {
    const tid = transferId || ('tr_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 7));
    try {
      const resp = await fetch(url, { credentials: 'include' });
      if (!resp.ok) throw new Error('HTTP ' + resp.status + ' ' + (resp.statusText || ''));
      const ct = resp.headers ? (resp.headers.get('content-type') || 'application/octet-stream') : 'application/octet-stream';
      const clRaw = resp.headers ? resp.headers.get('content-length') : null;
      const totalBytes = clRaw ? parseInt(clRaw, 10) : -1;
      let resolvedName = filename || '';
      if (!resolvedName && resp.headers) {
        const cd = resp.headers.get('content-disposition') || '';
        const m = cd.match(/filename\*?=(?:UTF-8'')?["']?([^"';\r\n]+)["']?/i);
        if (m && m[1]) {
          try { resolvedName = decodeURIComponent(m[1]); } catch (_) { resolvedName = m[1]; }
        }
      }
      postBridge({
        kind: 'blob_start',
        transferId: tid,
        recordId: recordId || '',
        url,
        filename: resolvedName,
        mimeType: ct,
        totalBytes: Number.isFinite(totalBytes) ? totalBytes : -1,
      });
      if (resp.body && typeof resp.body.getReader === 'function') {
        const reader = resp.body.getReader();
        let pending = [];
        let pendingLen = 0;
        let seq = 0;
        const flushPending = () => {
          if (pendingLen <= 0) return;
          const merged = new Uint8Array(pendingLen);
          let off = 0;
          for (const arr of pending) { merged.set(arr, off); off += arr.length; }
          pending = [];
          pendingLen = 0;
          if (!postBinaryChunk(tid, seq, merged)) {
            postBridge({ kind: 'blob_chunk', transferId: tid, seq, base64: bytesToBase64(merged) });
          }
          seq++;
        };
        while (true) {
          if (cancelledBinary.has(tid)) {
            cancelledBinary.delete(tid);
            try { await reader.cancel(); } catch (_) {}
            return;
          }
          const { done, value } = await reader.read();
          if (done) break;
          if (value && value.length > 0) {
            pending.push(value);
            pendingLen += value.length;
            if (pendingLen >= STREAM_CHUNK) {
              flushPending();
              if (seq % 4 === 0) await yieldTick();
            }
          }
        }
        flushPending();
        postBridge({ kind: 'blob_end', transferId: tid });
      } else {
        const blob = await resp.blob();
        let offset = 0;
        let seq = 0;
        while (offset < blob.size) {
          if (cancelledBinary.has(tid)) { cancelledBinary.delete(tid); return; }
          const slice = blob.slice(offset, offset + STREAM_CHUNK);
          const bytes = new Uint8Array(await slice.arrayBuffer());
          if (!postBinaryChunk(tid, seq, bytes)) {
            postBridge({ kind: 'blob_chunk', transferId: tid, seq, base64: bytesToBase64(bytes) });
          }
          offset += slice.size || STREAM_CHUNK;
          seq++;
          if (seq % 4 === 0) await yieldTick();
        }
        postBridge({ kind: 'blob_end', transferId: tid });
      }
    } catch (e) {
      postBridge({
        kind: 'blob_error',
        transferId: tid,
        recordId: recordId || '',
        url,
        filename: filename || '',
        error: String(e && e.message ? e.message : e),
      });
    }
  };

  if (EVENT_CH) {
    document.addEventListener(EVENT_CH, (ev) => {
      try {
        const raw = ev && typeof ev.detail === 'string' ? ev.detail : '';
        if (!raw) return;
        // Intercept blob_intent to stream binary ArrayBuffer straight from isolated world!
        if (raw.includes('"blob_intent"')) {
          const parsed = JSON.parse(raw);
          if (parsed && parsed.secret === SECRET && parsed.kind === 'blob_intent') {
            streamBlobBinary(parsed.url, parsed.filename || '', '', true);
            return;
          }
        }
        postBridge(raw);
      } catch (_) {}
    });
  }

  // ------------------------------------------------ Resident State & Helpers ----
  let refMap = new Map();
  let scrollRefMap = new Map();
  let currentEpoch = 0;
  let nativeHitFlag = false;

  const INTERACTIVE_ROLES = new Set([
    'button', 'link', 'textbox', 'searchbox', 'checkbox', 'radio', 'combobox', 'listbox',
    'tab', 'menuitem', 'menuitemcheckbox', 'menuitemradio', 'switch', 'option', 'slider',
    'spinbutton', 'treeitem',
  ]);
  const INTERACTIVE_TAGS = new Set(['A', 'BUTTON', 'INPUT', 'TEXTAREA', 'SELECT', 'SUMMARY']);
  const NATIVE_CONTROL_TAGS = new Set(['A', 'BUTTON', 'INPUT', 'TEXTAREA', 'SELECT']);
  const SKIP_WALK_TAGS = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'HEAD', 'META', 'LINK', 'BR', 'HR', 'WBR']);
  const CAPTCHA_RE = /(captcha|yidun|dun\.163|necaptcha|tcaptcha|turnstile|recaptcha|hcaptcha|geetest|nc_1_n1z|verifycode|cf-challenge|challenge-running|slider-verify)/i;
  const SCROLL_CANDIDATE_TAGS = new Set(['DIV', 'MAIN', 'SECTION', 'ASIDE', 'UL', 'OL', 'NAV', 'ARTICLE', 'DIALOG', 'TBODY']);
  const POINTER_CANDIDATE_TAGS = new Set(['DIV', 'SPAN', 'LI', 'IMG', 'I', 'LABEL', 'P', 'H2', 'H3', 'H4', 'ARTICLE', 'SECTION']);

  const cleanText = (s, lim) => String(s || '').replace(/\s+/g, ' ').trim().slice(0, lim);

  const fastText = (el, lim) => {
    if (!el) return '';
    // textContent avoids forced layout recalculation (10x-50x faster than innerText during walks).
    const tc = el.textContent;
    return tc ? cleanText(tc, lim) : '';
  };

  const normRoleOf = (el) => {
    const ar = (el.getAttribute && el.getAttribute('role') || '').toLowerCase();
    if (ar) return ar;
    const tag = el.tagName || '';
    if (el.isContentEditable) return 'textbox';
    if (tag === 'A') return 'link';
    if (tag === 'BUTTON' || tag === 'SUMMARY') return 'button';
    if (tag === 'SELECT') return 'combobox';
    if (tag === 'TEXTAREA') return 'textbox';
    if (tag === 'INPUT') {
      const tp = (el.type || 'text').toLowerCase();
      if (tp === 'submit' || tp === 'button') return 'button';
      if (tp === 'checkbox') return 'checkbox';
      if (tp === 'radio') return 'radio';
      return 'textbox';
    }
    return '';
  };

  const labelOf = (el, ownerDoc) => {
    const doc = ownerDoc || document;
    const lb = el.getAttribute && el.getAttribute('aria-labelledby');
    if (lb) {
      const parts = lb.split(/\s+/).map((id) => {
        const refEl = doc.getElementById(id);
        return refEl ? (refEl.textContent || '') : '';
      }).join(' ');
      if (parts.trim()) return cleanText(parts, 110);
    }
    const aria = el.getAttribute && el.getAttribute('aria-label');
    if (aria && aria.trim()) return cleanText(aria, 110);
    if (el.id) {
      try {
        const lbl = doc.querySelector('label[for="' + CSS.escape(el.id) + '"]');
        if (lbl && lbl.textContent) return cleanText(lbl.textContent, 110);
      } catch (_) {}
    }
    const wrapLbl = el.closest && el.closest('label');
    if (wrapLbl && wrapLbl !== el && wrapLbl.textContent) {
      const lblTxt = cleanText(wrapLbl.textContent, 110);
      if (lblTxt) return lblTxt;
    }
    const ph = el.getAttribute && el.getAttribute('placeholder');
    if (ph && ph.trim()) return cleanText(ph, 110);
    const alt = (el.getAttribute && el.getAttribute('alt')) || el.querySelector?.('img[alt]')?.getAttribute('alt');
    if (alt && alt.trim()) return cleanText(alt, 110);
    const svgTitle = el.querySelector?.('svg title')?.textContent;
    if (svgTitle && svgTitle.trim()) return cleanText(svgTitle, 110);
    const title = el.getAttribute && el.getAttribute('title');
    if (title && title.trim()) return cleanText(title, 110);
    const txt = fastText(el, 110);
    if (txt) return txt;
    if (typeof el.value === 'string' && el.value.trim() && (el.type || '').toLowerCase() !== 'password') {
      return cleanText(el.value, 80);
    }
    return '';
  };

  const isVisible = (el, r, cs) => {
    if (!r || r.width < 2 || r.height < 2) return false;
    if (el.getAttribute && el.getAttribute('aria-hidden') === 'true') return false;
    if (typeof el.checkVisibility === 'function') {
      try {
        if (!el.checkVisibility({ checkOpacity: true, checkVisibilityCSS: true })) return false;
        return true;
      } catch (_) {}
    }
    const st = cs || ((el.ownerDocument && el.ownerDocument.defaultView) || window).getComputedStyle(el);
    return st.display !== 'none' && st.visibility !== 'hidden' && parseFloat(st.opacity || '1') > 0.02;
  };

  const deepElementFromPoint = (doc, x, y) => {
    if (!doc || typeof doc.elementFromPoint !== 'function') return null;
    let hit = null;
    try { hit = doc.elementFromPoint(x, y); } catch (_) { return null; }
    let depth = 0;
    while (hit && hit.shadowRoot && typeof hit.shadowRoot.elementFromPoint === 'function' && depth < 6) {
      let inner = null;
      try { inner = hit.shadowRoot.elementFromPoint(x, y); } catch (_) {}
      if (!inner || inner === hit) break;
      hit = inner;
      depth++;
    }
    return hit;
  };

  const relatesTo = (hit, target) => {
    if (!hit) return false;
    if (hit === target) return true;
    if (target.contains && target.contains(hit)) return true;
    if (hit.contains && hit.contains(target)) return true;
    if (target.id && hit.closest && hit.closest('label[for="' + CSS.escape(target.id) + '"]')) return true;
    const lbl = hit.closest ? hit.closest('label') : null;
    if (lbl && lbl.control === target) return true;
    const tRoot = target.getRootNode ? target.getRootNode() : null;
    if (tRoot && tRoot.host && (tRoot.host === hit || (hit.contains && hit.contains(tRoot.host)))) return true;
    return false;
  };

  // TreeWalker-based shadow/iframe traversal — avoids allocating huge querySelectorAll('*') NodeLists.
  const collectShadowRoots = (rootNode, out, maxDepth, depth = 0) => {
    if (!rootNode || depth > maxDepth || out.length > 48) return;
    const doc = rootNode.ownerDocument || (rootNode.nodeType === 9 ? rootNode : document);
    if (!doc.createTreeWalker) return;
    const tw = doc.createTreeWalker(rootNode, 1 /* SHOW_ELEMENT */);
    let node = tw.nextNode();
    let scanned = 0;
    while (node && scanned < 8000 && out.length < 48) {
      scanned++;
      if (node.shadowRoot) {
        out.push(node.shadowRoot);
        collectShadowRoots(node.shadowRoot, out, maxDepth, depth + 1);
      }
      node = tw.nextNode();
    }
  };

  // ------------------------------------------------ Target Resolution ----
  const resolveTarget = (opts) => {
    const ref = opts && opts.ref ? String(opts.ref) : null;
    const expectedEpoch = opts && typeof opts.expectedEpoch === 'number' && opts.expectedEpoch > 0 ? opts.expectedEpoch : null;
    const selector = opts && opts.selector ? String(opts.selector) : null;
    const role = opts && opts.role ? String(opts.role).trim().toLowerCase() : null;
    const name = opts && opts.name ? String(opts.name).trim() : null;

    let el = null;
    let ox = 0;
    let oy = 0;
    let frame = '';
    let rebound = false;
    let reason = ref ? 'ref_not_found' : (selector ? 'selector_not_found' : 'locator_not_found');
    let hint = ref
      ? 'Unknown ref. Call snapshot() first to get active element refs.'
      : (selector
          ? 'No element matched selector across main document, open Shadow DOM, or same-origin iframes.'
          : 'No visible element matched the semantic role/name locator. Call snapshot() to inspect controls.');

    if (ref) {
      if (expectedEpoch !== null && currentEpoch !== expectedEpoch) {
        reason = 'stale_ref';
        hint = 'Ref belonged to snapshot s' + expectedEpoch + ', but current page snapshot is s' + currentEpoch + '. Use fresh refs from the latest diff or call snapshot().';
      } else {
        const isScrollRef = ref.startsWith('sc');
        const map = isScrollRef ? scrollRefMap : refMap;
        const entry = map.get(ref);
        const cand = entry && entry.el ? entry.el : entry;
        if (cand && cand.isConnected) {
          el = cand;
          ox = entry && typeof entry.ox === 'number' ? entry.ox : 0;
          oy = entry && typeof entry.oy === 'number' ? entry.oy : 0;
          frame = (entry && entry.frame) ? entry.frame : '';
        } else if (entry) {
          reason = 'stale_ref';
          hint = 'Element ref detached after DOM re-render. Call snapshot() to refresh refs.';
          if (!isScrollRef && entry.name) {
            const healed = findBySemantic(entry.doc || document, entry.role || '', entry.name, true);
            if (healed) {
              el = healed.el;
              entry.el = el;
              ox = entry.ox || 0;
              oy = entry.oy || 0;
              frame = entry.frame || '';
              rebound = true;
            }
          }
        }
      }
    }

    if (!el && selector) {
      const hit = findBySelector(selector);
      if (hit && hit.el) {
        el = hit.el;
        ox = hit.ox || 0;
        oy = hit.oy || 0;
        frame = hit.frame || '';
      }
    }

    if (!el && (role || name)) {
      const hit = findBySemantic(document, role || '', name || '', false);
      if (hit && hit.el) {
        el = hit.el;
        ox = hit.ox || 0;
        oy = hit.oy || 0;
        frame = hit.frame || '';
      }
    }

    return { el, ox, oy, frame, rebound, reason, hint };
  };

  const findBySelector = (query) => {
    if (query.includes('>>>')) {
      const parts = query.split('>>>').map((p) => p.trim()).filter(Boolean);
      let cur = document;
      let accX = 0;
      let accY = 0;
      let frm = '';
      for (let i = 0; i < parts.length; i++) {
        const found = cur && cur.querySelector ? cur.querySelector(parts[i]) : null;
        if (!found) return null;
        if (i < parts.length - 1) {
          if (found.shadowRoot) {
            cur = found.shadowRoot;
          } else if (found.tagName === 'IFRAME' || found.tagName === 'FRAME') {
            let cd = null;
            try { cd = found.contentDocument; } catch (_) {}
            if (!cd) return null;
            const fr = found.getBoundingClientRect();
            accX += fr.left + (found.clientLeft || 0);
            accY += fr.top + (found.clientTop || 0);
            frm = found.id ? ('#' + found.id) : (found.name || 'iframe');
            cur = cd;
          } else {
            cur = found;
          }
        } else {
          return { el: found, ox: accX, oy: accY, frame: frm };
        }
      }
      return null;
    }

    const searchDoc = (doc, ox, oy, frm, depth) => {
      if (!doc || depth > 3) return null;
      try {
        const direct = doc.querySelector ? doc.querySelector(query) : null;
        if (direct) return { el: direct, ox, oy, frame: frm };
      } catch (_) { return null; }
      const shadows = [];
      collectShadowRoots(doc, shadows, 4);
      for (const sr of shadows) {
        try {
          const hit = sr.querySelector ? sr.querySelector(query) : null;
          if (hit) return { el: hit, ox, oy, frame: frm };
        } catch (_) {}
      }
      const iframes = doc.querySelectorAll ? doc.querySelectorAll('iframe, frame') : [];
      for (let i = 0; i < iframes.length; i++) {
        const f = iframes[i];
        let cd = null;
        try { cd = f.contentDocument; } catch (_) {}
        if (!cd) continue;
        const fr = f.getBoundingClientRect();
        const fl = f.id ? ('#' + f.id) : (f.name || 'iframe');
        const sub = searchDoc(cd, ox + fr.left + (f.clientLeft || 0), oy + fr.top + (f.clientTop || 0), fl, depth + 1);
        if (sub) return sub;
      }
      return null;
    };
    return searchDoc(document, 0, 0, '', 0);
  };

  const findBySemantic = (startDoc, wantRole, wantName, requireUnique) => {
    const sel = 'a[href],button,input:not([type="hidden"]),textarea,select,summary,[role],[tabindex]:not([tabindex="-1"]),[contenteditable="true"],[onclick]';
    const wantLow = wantName.toLowerCase();
    const exact = [];
    const fuzzy = [];

    const scanRoot = (rootNode, ownerDoc, ox, oy, frm, depth) => {
      if (!rootNode || depth > 4 || (!requireUnique && exact.length >= 1) || (requireUnique && exact.length >= 2)) return;
      const nodes = rootNode.querySelectorAll ? rootNode.querySelectorAll(sel) : [];
      for (let i = 0; i < nodes.length; i++) {
        const n = nodes[i];
        const r = n.getBoundingClientRect();
        if (!isVisible(n, r, null)) continue;
        const nr = normRoleOf(n);
        if (wantRole && nr !== wantRole) continue;
        const nm = labelOf(n, ownerDoc);
        if (!wantName) {
          exact.push({ el: n, ox, oy, frame: frm });
          if (!requireUnique || exact.length >= 2) return;
          continue;
        }
        const nmLow = nm.toLowerCase();
        if (nmLow === wantLow) {
          exact.push({ el: n, ox, oy, frame: frm });
          if (!requireUnique || exact.length >= 2) return;
        } else if (wantLow.length >= 2 && fuzzy.length < 2 && nmLow.includes(wantLow)) {
          fuzzy.push({ el: n, ox, oy, frame: frm });
        }
      }
      const shadows = [];
      collectShadowRoots(rootNode, shadows, 3);
      for (const sr of shadows) {
        scanRoot(sr, ownerDoc, ox, oy, frm, depth + 1);
        if ((!requireUnique && exact.length >= 1) || (requireUnique && exact.length >= 2)) return;
      }
      if (rootNode.nodeType === 9) {
        const iframes = rootNode.querySelectorAll ? rootNode.querySelectorAll('iframe, frame') : [];
        for (let j = 0; j < iframes.length; j++) {
          const f = iframes[j];
          let cd = null;
          try { cd = f.contentDocument; } catch (_) {}
          if (!cd) continue;
          const fr = f.getBoundingClientRect();
          const fl = f.id ? ('#' + f.id) : (f.name || 'iframe');
          scanRoot(cd, cd, ox + fr.left + (f.clientLeft || 0), oy + fr.top + (f.clientTop || 0), fl, depth + 1);
        }
      }
    };

    scanRoot(startDoc, startDoc, 0, 0, '', 0);
    if (requireUnique) {
      if (exact.length === 1) return exact[0];
      if (exact.length === 0 && fuzzy.length === 1) return fuzzy[0];
      return null;
    }
    return exact[0] || fuzzy[0] || null;
  };

  // ------------------------------------------------ Fast Single-Pass Snapshot ----
  const findTopModal = (doc, win, vw, vh) => {
    const modalSel = 'dialog[open],[role="dialog"],[role="alertdialog"],[aria-modal="true"]';
    let best = null;
    let bestZ = -1;
    let list = [];
    try { list = Array.from(doc.querySelectorAll(modalSel)); } catch (_) {}
    for (let i = 0; i < list.length; i++) {
      const m = list[i];
      const r = m.getBoundingClientRect();
      const cs = win.getComputedStyle(m);
      if (!isVisible(m, r, cs)) continue;
      if (r.width < 120 || r.height < 60) continue;
      if (!m.querySelector('a[href],button,input,textarea,select,[role="button"],[role="tab"],[role="menuitem"],[tabindex]')) continue;
      const z = parseInt(cs.zIndex, 10);
      const score = Number.isFinite(z) ? z : (1000 + i);
      if (score >= bestZ) { bestZ = score; best = m; }
    }
    if (best) return best;
    try {
      const bodyKids = doc.body ? Array.from(doc.body.children) : [];
      const dw = win.innerWidth || vw;
      const dh = win.innerHeight || vh;
      for (let i = 0; i < bodyKids.length && i < 40; i++) {
        const el = bodyKids[i];
        if (!el || el.id === '__pi_som_overlay') continue;
        const cs = win.getComputedStyle(el);
        if (cs.position !== 'fixed') continue;
        const z = parseInt(cs.zIndex, 10);
        if (!Number.isFinite(z) || z < 100) continue;
        const r = el.getBoundingClientRect();
        if (!isVisible(el, r, cs)) continue;
        if (r.width < 220 || r.height < 120) continue;
        if (r.width > dw * 0.85 && r.height < dh * 0.22 && (r.top <= 12 || r.bottom >= dh - 12)) continue;
        const isBackdrop = r.width >= dw * 0.92 && r.height >= dh * 0.92;
        if (!el.querySelector('a[href],button,input,textarea,select,[role="button"]')) continue;
        if (isBackdrop) {
          const bg = cs.backgroundColor || '';
          if (!(bg.includes('rgba') && !bg.endsWith(', 0)'))) continue;
        }
        if (z >= bestZ) { bestZ = z; best = el; }
      }
    } catch (_) {}
    return best;
  };

  // Collect potential fixed/sticky/dialog overlay rects ONCE so we avoid 400x elementFromPoint() on clean pages!
  const collectOverlayRects = (doc, win, vw, vh) => {
    const rects = [];
    const seenOverlay = new Set();
    const consider = (el) => {
      if (!el || seenOverlay.has(el) || el.id === '__pi_som_overlay') return;
      seenOverlay.add(el);
      const cs = win.getComputedStyle(el);
      if (cs.position !== 'fixed' && cs.position !== 'sticky') return;
      if (cs.pointerEvents === 'none') return;
      const r = el.getBoundingClientRect();
      if (!isVisible(el, r, cs)) return;
      if (r.width < 40 || r.height < 24 || r.bottom <= 0 || r.top >= vh || r.right <= 0 || r.left >= vw) return;
      rects.push({ el, left: r.left, top: r.top, right: r.right, bottom: r.bottom });
    };
    try {
      const topKids = doc.body ? doc.body.children : [];
      for (let i = 0; i < topKids.length && i < 48; i++) consider(topKids[i]);
      const sticky = doc.querySelectorAll('header, nav, dialog[open], [role="dialog"], [aria-modal="true"], [style*="fixed"], [style*="sticky"]');
      for (let i = 0; i < sticky.length && i < 32; i++) consider(sticky[i]);
    } catch (_) {}
    return rects;
  };

  const rectsOverlap = (r, o) => r.left < o.right && r.right > o.left && r.top < o.bottom && r.bottom > o.top;

  const opSnapshot = (opts) => {
    const snapshotEpoch = opts.snapshotEpoch || (currentEpoch + 1);
    const rootSel = opts.selector || null;
    const scopeMode = opts.scope || 'auto';
    const queryFilter = opts.query ? String(opts.query).toLowerCase() : null;
    const roleFilter = opts.role ? String(opts.role).trim().toLowerCase() : null;
    const includeOccluded = Boolean(opts.includeOccluded);
    const vw = window.innerWidth || document.documentElement.clientWidth || 1280;
    const vh = window.innerHeight || document.documentElement.clientHeight || 800;
    const maxEl = opts.maxElements || 150;
    const maxChars = typeof opts.maxChars === 'number' ? opts.maxChars : 4000;
    const vpOnly = scopeMode === 'viewport';
    const drawBadges = Boolean(opts.drawSomBadges);
    const includeElements = Boolean(opts.includeElementsJson);

    const prevOverlay = document.getElementById('__pi_som_overlay');
    if (prevOverlay) prevOverlay.remove();

    let activeModal = null;
    let scopedToModal = false;
    let modalLabel = '';
    let root = null;
    let rootDoc = document;
    let rootWin = window;
    let rootOx = 0;
    let rootOy = 0;
    let rootFrame = '';
    if (rootSel) {
      const hit = findBySelector(rootSel);
      if (hit && hit.el) {
        root = hit.el;
        rootDoc = hit.el.ownerDocument || document;
        rootWin = rootDoc.defaultView || window;
        rootOx = hit.ox || 0;
        rootOy = hit.oy || 0;
        rootFrame = hit.frame || '';
      } else {
        root = document.querySelector(rootSel);
      }
    } else {
      activeModal = findTopModal(document, window, vw, vh);
      if (activeModal) {
        modalLabel = labelOf(activeModal, document)
          || fastText(activeModal.querySelector('h1,h2,h3,[class*="title"],[class*="header"]'), 80);
        if (scopeMode === 'auto') {
          root = activeModal;
          scopedToModal = true;
        }
      }
      if (!root) root = document.body || document.documentElement;
    }

    const overlayRects = collectOverlayRects(document, window, vw, vh);
    const groupCache = new WeakMap();
    const getGroupContext = (el, stopAt, ownerDoc) => {
      let p = el.parentElement;
      let hops = 0;
      while (p && p !== stopAt && p !== ownerDoc.body && hops < 8) {
        if (groupCache.has(p)) {
          const cached = groupCache.get(p);
          if (cached) return cached;
          p = p.parentElement;
          hops++;
          continue;
        }
        const pt = p.tagName || '';
        const pr = (p.getAttribute('role') || '').toLowerCase();
        let label = '';
        if (pt === 'NAV' || pr === 'navigation') {
          const nm = cleanText(p.getAttribute('aria-label') || '', 32);
          label = nm ? ('[nav "' + nm + '"]') : '[nav]';
        } else if (pt === 'FORM' || pr === 'form') {
          const nm = cleanText(p.getAttribute('aria-label') || p.getAttribute('name') || '', 32);
          label = nm ? ('[form "' + nm + '"]') : '[form]';
        } else if (pr === 'tablist') {
          label = '[tablist]';
        } else if (pr === 'menu' || pr === 'menubar') {
          label = '[menu]';
        } else if (pt === 'HEADER' || pr === 'banner') {
          label = '[header]';
        } else if (pt === 'FOOTER' || pr === 'contentinfo') {
          label = '[footer]';
        } else if (pt === 'TR' || pr === 'row') {
          const firstCell = p.querySelector('th,td,[role="cell"],[role="rowheader"]');
          const cellTxt = fastText(firstCell, 28);
          label = cellTxt ? ('[row "' + cellTxt + '"]') : '[row]';
        } else if (pt === 'LI' && p.childElementCount >= 2) {
          const h = p.querySelector('h1,h2,h3,h4,strong,[class*="title"]');
          const hTxt = fastText(h, 32);
          if (hTxt) label = '[item "' + hTxt + '"]';
        }
        groupCache.set(p, label);
        if (label) return label;
        p = p.parentElement;
        hops++;
      }
      return '';
    };

    const seen = new Set();
    const interactiveSet = new Set();
    const candidates = [];
    const headings = [];
    const alerts = [];
    const scrollableContainers = [];
    const nextScrollMap = new Map();
    const frameTexts = [];
    const framesSeen = [];
    const crossOriginFrames = [];
    let hasPasswordField = false;
    let hasCaptcha = false;
    let captchaVendor = '';
    let visitedNodes = 0;
    const MAX_VISITED = 25000;

    const hasInteractiveAncestor = (el, stopAt) => {
      let p = el.parentElement;
      let hops = 0;
      while (p && p !== stopAt && hops < 6) {
        if (interactiveSet.has(p)) return true;
        p = p.parentElement;
        hops++;
      }
      return false;
    };

    const walk = (node, depth, ownerDoc, ownerWin, ox, oy, frameLabel, frameDepth, rootBoundary) => {
      if (!node || depth > 64 || frameDepth > 3 || visitedNodes > MAX_VISITED || candidates.length > maxEl * 5) return;
      let list = null;
      if (node.tagName === 'SLOT' && typeof node.assignedElements === 'function') {
        const assigned = node.assignedElements({ flatten: true });
        list = assigned && assigned.length > 0 ? assigned : node.children;
      } else {
        list = node.children || [];
      }
      for (let i = 0; i < list.length; i++) {
        if (visitedNodes > MAX_VISITED) break;
        const el = list[i];
        if (!el || seen.has(el)) continue;
        seen.add(el);
        visitedNodes++;
        const tag = el.tagName || '';
        if (SKIP_WALK_TAGS.has(tag)) continue;
        if (el.hidden || el.hasAttribute('inert')) continue;
        // Fast-reject display:none subtrees (inline style + CSS-class containers via checkVisibility/getComputedStyle).
        if (el.style && el.style.display === 'none') continue;
        if (el.childElementCount > 4 && typeof el.checkVisibility === 'function') {
          try {
            if (!el.checkVisibility({ checkOpacity: false, checkVisibilityCSS: false })) {
              const cs = ownerWin.getComputedStyle(el);
              if (cs && cs.display === 'none') continue;
            }
          } catch (_) {}
        }

        if (tag === 'SVG' || tag === 'svg') {
          const svgRole = (el.getAttribute('role') || '').toLowerCase();
          const svgInteractive = INTERACTIVE_ROLES.has(svgRole) || el.hasAttribute('onclick') || (el.hasAttribute('tabindex') && el.getAttribute('tabindex') !== '-1');
          if (!svgInteractive) continue;
        }

        // Captcha signature check (cheap string check, no layout).
        const idStr = el.id || '';
        const clsStr = typeof el.className === 'string' ? el.className : '';
        if (!hasCaptcha && (idStr.length > 2 || clsStr.length > 2)) {
          const capMatch = (idStr + ' ' + clsStr).match(CAPTCHA_RE);
          if (capMatch) { hasCaptcha = true; captchaVendor = capMatch[1].toLowerCase(); }
        }

        const role = (el.getAttribute('role') || '').toLowerCase();
        if (alerts.length < 5 && (role === 'alert' || role === 'status' || el.getAttribute('aria-live') === 'assertive')) {
          const ar = el.getBoundingClientRect();
          if (isVisible(el, ar, null)) {
            const at = fastText(el, 120);
            if (at && !alerts.includes(at)) alerts.push(at);
          }
        }

        // Scrollable container discovery — only check plausible container tags with >=2 children!
        if (scrollableContainers.length < 8 && SCROLL_CANDIDATE_TAGS.has(tag) && el !== ownerDoc.body && el !== ownerDoc.documentElement && el.childElementCount >= 2) {
          const ch = el.clientHeight;
          const cw = el.clientWidth;
          const canY = ch >= 80 && el.scrollHeight > ch + 48;
          const canX = cw >= 120 && el.scrollWidth > cw + 48;
          if (canY || canX) {
            const csOv = ownerWin.getComputedStyle(el);
            const okY = canY && (csOv.overflowY === 'auto' || csOv.overflowY === 'scroll' || csOv.overflowY === 'overlay');
            const okX = canX && (csOv.overflowX === 'auto' || csOv.overflowX === 'scroll' || csOv.overflowX === 'overlay');
            if (okY || okX) {
              const scRef = 'sc' + (scrollableContainers.length + 1);
              const scLabel = cleanText(el.getAttribute('aria-label') || idStr, 40) || tag.toLowerCase();
              nextScrollMap.set(scRef, { el, doc: ownerDoc, win: ownerWin, ox, oy, frame: frameLabel, role: 'scrollable', name: scLabel, tag });
              scrollableContainers.push({
                ref: scRef,
                label: scLabel,
                scrollTop: Math.round(el.scrollTop || 0),
                maxScrollY: Math.max(0, Math.round(el.scrollHeight - ch)),
                scrollLeft: Math.round(el.scrollLeft || 0),
                maxScrollX: Math.max(0, Math.round(el.scrollWidth - cw)),
                height: Math.round(ch),
              });
            }
          }
        }

        if (tag === 'IFRAME' || tag === 'FRAME') {
          const src = el.getAttribute('src') || '';
          if (!hasCaptcha) {
            const srcCap = src.match(CAPTCHA_RE);
            if (srcCap) { hasCaptcha = true; captchaVendor = srcCap[1].toLowerCase(); }
          }
          const fr = el.getBoundingClientRect();
          if (isVisible(el, fr, null)) {
            const fLabel = idStr ? ('#' + idStr) : (el.name ? ('iframe[name="' + el.name + '"]') : ('iframe#' + framesSeen.length));
            const fRect = { x: Math.round(ox + fr.left), y: Math.round(oy + fr.top), w: Math.round(fr.width), h: Math.round(fr.height) };
            let childDoc = null;
            let childWin = null;
            try { childDoc = el.contentDocument; childWin = el.contentWindow; } catch (_) {}
            if (childDoc && childDoc.body && childWin) {
              framesSeen.push({ frame: fLabel, sameOrigin: true, url: String(childDoc.location?.href || src).slice(0, 200), rect: fRect });
              if (maxChars > 0) {
                const fTxt = (childDoc.body.innerText || '').replace(/\n{3,}/g, '\n\n').trim();
                if (fTxt.length > 0) frameTexts.push('[' + fLabel + ']\n' + fTxt);
              }
              const childModal = scopeMode === 'auto' ? findTopModal(childDoc, childWin, vw, vh) : null;
              const childRoot = childModal || childDoc.body;
              if (childModal && !activeModal) {
                activeModal = childModal;
                modalLabel = labelOf(childModal, childDoc);
              }
              walk(childRoot, 0, childDoc, childWin, ox + fr.left + (el.clientLeft || 0), oy + fr.top + (el.clientTop || 0), fLabel, frameDepth + 1, childRoot);
            } else {
              const fTitle = cleanText(el.getAttribute('title') || el.getAttribute('aria-label') || fLabel, 48);
              const info = { frame: fLabel, title: fTitle, sameOrigin: false, url: src.slice(0, 200), rect: fRect };
              framesSeen.push(info);
              if (fRect.w >= 32 && fRect.h >= 24) crossOriginFrames.push(info);
            }
          }
          continue;
        }

        if (tag === 'INPUT' && (el.type || '').toLowerCase() === 'password') hasPasswordField = true;

        if ((tag === 'H1' || tag === 'H2' || tag === 'H3') && headings.length < 16) {
          const hr = el.getBoundingClientRect();
          if (isVisible(el, hr, null)) {
            const ht = fastText(el, 90);
            if (ht) headings.push({ level: tag.toLowerCase(), text: ht, frame: frameLabel });
          }
        }

        const isEditable = el.isContentEditable === true && !(el.parentElement && el.parentElement.isContentEditable === true);
        const hasTab = el.hasAttribute('tabindex') && el.getAttribute('tabindex') !== '-1';
        const hasClick = el.hasAttribute('onclick');
        const isNativeInteractive = INTERACTIVE_TAGS.has(tag)
          && !(tag === 'A' && !el.hasAttribute('href') && !hasClick && !role)
          && !(tag === 'INPUT' && (el.type || '').toLowerCase() === 'hidden');
        let interactive = isNativeInteractive || INTERACTIVE_ROLES.has(role) || isEditable || hasClick || hasTab;
        let inferredPointer = false;
        if (!interactive && POINTER_CANDIDATE_TAGS.has(tag) && el.childElementCount <= 3 && !hasInteractiveAncestor(el, rootBoundary)) {
          const shortTxt = fastText(el, 85) || cleanText(el.getAttribute('aria-label') || el.getAttribute('title') || '', 85);
          if (shortTxt.length > 0 && shortTxt.length <= 80) {
            const csPtr = ownerWin.getComputedStyle(el);
            if (csPtr && csPtr.cursor === 'pointer') {
              interactive = true;
              inferredPointer = true;
            }
          }
        }
        if (interactive) {
          const dupNested = !NATIVE_CONTROL_TAGS.has(tag) && !isEditable && (inferredPointer || hasTab || hasClick) && hasInteractiveAncestor(el, rootBoundary);
          if (!dupNested) {
            const r = el.getBoundingClientRect();
            if (isVisible(el, r, null)) {
              const topLeft = ox + r.left;
              const topTop = oy + r.top;
              const inVp = (topTop + r.height) > 0 && topTop < vh && (topLeft + r.width) > 0 && topLeft < vw;
              if (!vpOnly || inVp) {
                interactiveSet.add(el);
                candidates.push({
                  el, doc: ownerDoc, win: ownerWin, ox, oy, frame: frameLabel,
                  tag, role, isEditable, rawRect: r,
                  r: { left: topLeft, top: topTop, width: r.width, height: r.height },
                  inVp, rootBoundary,
                });
              }
            }
          }
        }
        if (tag !== 'SVG' && tag !== 'svg') {
          if (el.shadowRoot) walk(el.shadowRoot, depth + 1, ownerDoc, ownerWin, ox, oy, frameLabel, frameDepth, rootBoundary);
          if (el.childElementCount > 0) walk(el, depth + 1, ownerDoc, ownerWin, ox, oy, frameLabel, frameDepth, rootBoundary);
        }
      }
    };

    if (root) walk(root, 0, rootDoc, rootWin, rootOx, rootOy, rootFrame, 0, root);

    const isOccludedInViewport = (el, doc, rawRect) => {
      // Fast-path: if page has NO overlapping fixed/sticky/modal overlays and no activeModal, skip hit-testing!
      if (!activeModal && overlayRects.length === 0) return false;
      if (!activeModal && doc === document) {
        let mayOverlap = false;
        for (let i = 0; i < overlayRects.length; i++) {
          const ov = overlayRects[i];
          if (ov.el === el || ov.el.contains(el)) continue;
          if (rectsOverlap(rawRect, ov)) { mayOverlap = true; break; }
        }
        if (!mayOverlap) return false;
      }
      try {
        const localW = doc.defaultView ? (doc.defaultView.innerWidth || vw) : vw;
        const localH = doc.defaultView ? (doc.defaultView.innerHeight || vh) : vh;
        const cx = Math.max(1, Math.min(localW - 2, rawRect.left + rawRect.width * 0.5));
        const cy = Math.max(1, Math.min(localH - 2, rawRect.top + rawRect.height * 0.5));
        if (cx < 0 || cy < 0 || cx >= localW || cy >= localH) return false;
        const hit = deepElementFromPoint(doc, cx, cy);
        if (!hit) return false;
        return !relatesTo(hit, el);
      } catch (_) {
        return false;
      }
    };

    const prepared = [];
    let occludedCount = 0;
    for (let i = 0; i < candidates.length; i++) {
      const c = candidates[i];
      const { el, doc, tag, role, isEditable } = c;
      const normRole = role || normRoleOf(el) || 'button';
      if (roleFilter && normRole !== roleFilter) continue;
      const occluded = c.inVp ? isOccludedInViewport(el, doc, c.rawRect) : false;
      if (occluded) {
        occludedCount++;
        if (!includeOccluded) continue;
      }
      const name = labelOf(el, doc);
      const inputType = tag === 'INPUT' ? String(el.type || 'text').toLowerCase() : '';
      let val = '';
      if (tag === 'SELECT') {
        const selOpt = el.options && el.selectedIndex >= 0 ? el.options[el.selectedIndex] : null;
        val = selOpt ? cleanText(selOpt.text || selOpt.value, 60) : '';
      } else if (isEditable) {
        val = fastText(el, 80);
      } else if ((tag === 'INPUT' || tag === 'TEXTAREA') && inputType !== 'password' && inputType !== 'checkbox' && inputType !== 'radio' && inputType !== 'submit' && inputType !== 'button') {
        if (typeof el.value === 'string' && el.value.length > 0) val = cleanText(el.value, 80);
      }
      const placeholder = el.getAttribute('placeholder') ? cleanText(el.getAttribute('placeholder'), 60) : '';
      const href = tag === 'A' && el.href ? String(el.href).slice(0, 180) : '';
      const group = getGroupContext(el, c.rootBoundary, doc);
      if (queryFilter) {
        const hay = (normRole + ' ' + name + ' ' + val + ' ' + placeholder + ' ' + href + ' ' + c.frame + ' ' + group).toLowerCase();
        if (!hay.includes(queryFilter)) continue;
      }
      if (!name && !val && !placeholder && !href && !NATIVE_CONTROL_TAGS.has(tag) && !isEditable) continue;
      prepared.push({ ...c, normRole, name, inputType, val, placeholder, href, occluded, group });
    }

    const totalInteractive = prepared.length;
    const inVpList = [];
    const outVpList = [];
    for (let i = 0; i < prepared.length; i++) {
      if (prepared[i].inVp) inVpList.push(prepared[i]);
      else outVpList.push(prepared[i]);
    }
    const selected = inVpList.concat(outVpList).slice(0, maxEl);

    const nextRefMap = new Map();
    const elements = includeElements ? [] : null;
    const treeLines = [];
    if (scopedToModal) {
      treeLines.push('[modal]' + (modalLabel ? (' "' + modalLabel + '"') : '') + ' (pass scope="all" for full page)');
    } else if (activeModal) {
      treeLines.push('[modal-open]' + (modalLabel ? (' "' + modalLabel + '"') : ''));
    }
    if (!queryFilter && alerts.length > 0) {
      for (const al of alerts) treeLines.push('[alert] "' + al.replace(/"/g, "'") + '"');
    }
    if (!queryFilter && headings.length > 0) {
      for (let h = 0; h < Math.min(headings.length, 6); h++) treeLines.push('# ' + headings[h].text);
    }
    if (!queryFilter && scrollableContainers.length > 0) {
      for (const sc of scrollableContainers.slice(0, 4)) {
        treeLines.push(sc.ref + ' scrollable "' + sc.label.replace(/"/g, "'") + '" (y:' + sc.scrollTop + '/' + sc.maxScrollY + 'px)');
      }
    }
    if (!queryFilter && crossOriginFrames.length > 0) {
      for (const cf of crossOriginFrames.slice(0, 4)) {
        treeLines.push('[cross-origin iframe "' + cf.title.replace(/"/g, "'") + '" rect=' + cf.rect.x + ',' + cf.rect.y + ',' + cf.rect.w + 'x' + cf.rect.h + ']');
      }
    }

    let overlay = null;
    if (drawBadges) {
      overlay = document.createElement('div');
      overlay.id = '__pi_som_overlay';
      overlay.style.cssText = 'position:fixed;inset:0;pointer-events:none;z-index:2147483647;';
      document.documentElement.appendChild(overlay);
    }

    let lastFrameHeader = '';
    let lastGroupHeader = '';
    for (let i = 0; i < selected.length; i++) {
      const p = selected[i];
      const { el, doc, win, ox, oy, frame, tag, normRole, name, inputType, val, placeholder, href, r, inVp, occluded, group } = p;
      const ref = 'e' + (i + 1);
      nextRefMap.set(ref, { el, doc, win, ox, oy, frame, role: normRole, name, tag });

      if (frame !== lastFrameHeader) {
        lastFrameHeader = frame;
        lastGroupHeader = '';
        if (frame) treeLines.push('[frame ' + frame + ']');
      }
      if (group !== lastGroupHeader) {
        lastGroupHeader = group;
        if (group) treeLines.push(group);
      }

      const flags = [];
      if (doc.activeElement === el) flags.push('focused');
      if (inputType === 'password') flags.push('password');
      if (normRole === 'checkbox' || normRole === 'switch' || normRole === 'radio' || inputType === 'checkbox' || inputType === 'radio') {
        const ariaChk = el.getAttribute('aria-checked');
        const chk = (tag === 'INPUT') ? Boolean(el.checked) : (ariaChk === 'true');
        if (ariaChk === 'mixed') flags.push('mixed');
        else flags.push(chk ? 'checked' : 'unchecked');
      }
      if (el.getAttribute('aria-selected') === 'true') flags.push('selected');
      const exp = el.getAttribute('aria-expanded');
      if (exp === 'true') flags.push('expanded');
      else if (exp === 'false') flags.push('collapsed');
      if (el.getAttribute('aria-pressed') === 'true') flags.push('pressed');
      if (Boolean(el.disabled) || el.getAttribute('aria-disabled') === 'true') flags.push('disabled');
      if (Boolean(el.readOnly) || el.getAttribute('aria-readonly') === 'true') flags.push('readonly');
      if (Boolean(el.required) || el.getAttribute('aria-required') === 'true') flags.push('required');
      if (el.getAttribute('aria-invalid') === 'true') flags.push('invalid');
      if (el.getAttribute('aria-haspopup')) flags.push('popup');
      if (occluded) flags.push('occluded');
      if (!inVp) flags.push('offscreen');

      let line = (group ? '  ' : '') + ref + ' ' + normRole;
      if (name) line += ' "' + name.replace(/"/g, "'") + '"';
      if (val && val !== name) line += ' val="' + val.replace(/"/g, "'") + '"';
      if (placeholder && placeholder !== name && !val) line += ' ph="' + placeholder.replace(/"/g, "'") + '"';
      if (tag === 'SELECT' && el.options && el.options.length > 0) {
        const optPreview = Array.from(el.options).slice(0, 6).map((o) => cleanText(o.text || o.value, 24)).join('|');
        if (optPreview) line += ' opts=[' + optPreview + (el.options.length > 6 ? '|...' : '') + ']';
      }
      if (flags.length > 0) line += ' [' + flags.join(',') + ']';
      treeLines.push(line);

      if (elements) {
        const item = {
          ref,
          tag: tag.toLowerCase(),
          role: normRole,
          name,
          inViewport: inVp,
          rect: { x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height) },
        };
        if (frame) item.frame = frame;
        if (group) item.group = group;
        if (href) item.href = href;
        if (val) item.value = val;
        if (flags.length > 0) item.states = flags;
        elements.push(item);
      }

      if (overlay && inVp) {
        const box = document.createElement('div');
        const top = Math.max(0, Math.min(vh - 18, Math.round(r.top)));
        const left = Math.max(0, Math.min(vw - 36, Math.round(r.left)));
        box.textContent = ref;
        box.style.cssText = 'position:fixed;left:' + left + 'px;top:' + top + 'px;background:#111827;color:#ffffff;border:1.5px solid #38bdf8;border-radius:4px;font:700 11px/14px monospace;padding:1px 4px;box-shadow:0 1px 3px rgba(0,0,0,0.45);';
        overlay.appendChild(box);
      }
    }

    refMap = nextRefMap;
    scrollRefMap = nextScrollMap;
    currentEpoch = snapshotEpoch;

    const scrollH = Math.max(document.documentElement.scrollHeight || 0, document.body ? document.body.scrollHeight : 0, vh);
    const scrollY = Math.round(window.scrollY || 0);
    const pixelsAbove = Math.max(0, scrollY);
    const pixelsBelow = Math.max(0, scrollH - scrollY - vh);

    const titleLow = (document.title || '').toLowerCase();
    let challengeType = '';
    if (hasCaptcha) challengeType = captchaVendor || 'captcha';
    else if (/just a moment|attention required|verify you are human|security check|安全验证|人机验证/.test(titleLow)) challengeType = 'waf_challenge';
    else if (hasPasswordField && selected.length <= 15) challengeType = 'login_form';

    let webMcpTools = null;
    try {
      if (navigator.modelContext && typeof navigator.modelContext.listTools === 'function') {
        const list = navigator.modelContext.listTools();
        if (Array.isArray(list) && list.length > 0) {
          webMcpTools = list.slice(0, 16).map((t) => ({ name: String(t.name || ''), description: String(t.description || '').slice(0, 120) }));
        }
      }
    } catch (_) {}

    const out = {
      snapshotId: 's' + snapshotEpoch,
      url: location.href,
      title: document.title || '',
      viewport: {
        width: vw,
        height: vh,
        scrollX: Math.round(window.scrollX || 0),
        scrollY,
        scrollHeight: scrollH,
        pixelsAbove,
        pixelsBelow,
      },
      scope: scopedToModal ? 'modal' : scopeMode,
      modalActive: Boolean(activeModal),
      elementCount: selected.length,
      totalInteractive,
      occludedCount,
      tree: treeLines.join('\n'),
      hints: {
        hasPasswordField,
        hasCaptcha,
        isScrolledToBottom: pixelsBelow <= 24,
      },
    };
    if (challengeType) out.challengeDetected = { type: challengeType, suggestedAction: 'request_user' };
    if (modalLabel) out.modalLabel = modalLabel;
    if (scrollableContainers.length > 0) out.scrollableContainers = scrollableContainers;
    if (framesSeen.length > 0) out.frames = framesSeen.slice(0, 10);
    if (webMcpTools) out.webMcpTools = webMcpTools;
    if (elements) out.elements = elements;
    if (maxChars > 0) {
      const topText = ((root ? root.innerText : (document.body ? document.body.innerText : '')) || '').replace(/\n{3,}/g, '\n\n').trim();
      const combinedText = frameTexts.length > 0 ? (topText + '\n\n' + frameTexts.join('\n\n')).trim() : topText;
      out.text = combinedText.slice(0, maxChars);
      if (combinedText.length > maxChars) out.textTruncated = true;
    }
    return out;
  };

  // ------------------------------------------------ Meta & Native Hit Probe ----
  const opMeta = () => {
    const vw = window.innerWidth || document.documentElement.clientWidth || 1280;
    const vh = window.innerHeight || document.documentElement.clientHeight || 800;
    const vvp = window.visualViewport;
    let modal = false;
    try {
      const cands = document.querySelectorAll('dialog[open],[role="dialog"],[role="alertdialog"],[aria-modal="true"]');
      for (let i = 0; i < cands.length; i++) {
        const el = cands[i];
        const r = el.getBoundingClientRect();
        if (r.width >= 60 && r.height >= 40 && isVisible(el, r, null)) { modal = true; break; }
      }
    } catch (_) {}
    const de = document.documentElement;
    const b = document.body;
    const scrollH = Math.max(de ? de.scrollHeight : 0, b ? b.scrollHeight : 0, vh);
    return {
      url: location.href,
      title: document.title || '',
      modalActive: modal,
      vw,
      vh,
      scrollH,
      scrollY: Math.round(window.scrollY || 0),
      offX: vvp ? (vvp.offsetLeft || 0) : 0,
      offY: vvp ? (vvp.offsetTop || 0) : 0,
      scale: vvp ? (vvp.scale || 1) : 1,
    };
  };

  const armNativeProbe = (kind, winList) => {
    nativeHitFlag = false;
    const onHit = () => { nativeHitFlag = true; };
    const evts = kind === 'key' ? ['keydown'] : ['pointerdown', 'mousedown', 'touchstart', 'click'];
    const targets = winList && winList.length > 0 ? winList : [window];
    for (const w of targets) {
      for (const ev of evts) w.addEventListener(ev, onHit, { capture: true, once: true });
    }
    setTimeout(() => {
      for (const w of targets) {
        for (const ev of evts) {
          try { w.removeEventListener(ev, onHit, true); } catch (_) {}
        }
      }
    }, 500);
  };

  // ------------------------------------------------ Auto-Wait Click ----
  const nextFrame = (win) => new Promise((resolve) => {
    let settled = false;
    const finish = () => {
      if (settled) return;
      settled = true;
      resolve();
    };
    const timer = setTimeout(finish, 34);
    if (win && typeof win.requestAnimationFrame === 'function') {
      try {
        win.requestAnimationFrame(() => { clearTimeout(timer); finish(); });
      } catch (_) {}
    }
  });

  const opClick = async (opts) => {
    const force = Boolean(opts.force);
    const doubleClick = Boolean(opts.doubleClick);
    const allowNative = Boolean(opts.allowNative);
    const autoWaitMs = force ? 0 : Math.min(Math.max(typeof opts.autoWaitMs === 'number' ? opts.autoWaitMs : 1200, 0), 3000);
    const deadline = performance.now() + autoWaitMs;

    let resolved = resolveTarget(opts);
    // Auto-wait for target to appear & become enabled/visible/unobstructed (0ms loop if ready immediately!).
    const inspectActionable = (res) => {
      const el = res.el;
      if (!el || !el.isConnected) return { ok: false, reason: res.reason, hint: res.hint };
      const elDoc = el.ownerDocument || document;
      const elWin = elDoc.defaultView || window;
      const isDisabled = Boolean(el.disabled) || el.getAttribute('aria-disabled') === 'true';
      if (isDisabled && !force) {
        return { ok: false, reason: 'element_disabled', tagName: el.tagName || '', hint: 'Target element is disabled. Fill required fields or enable it first, or pass force=true.' };
      }
      if (typeof el.scrollIntoView === 'function') {
        const preR = el.getBoundingClientRect();
        const localH = elWin.innerHeight || 800;
        const localW = elWin.innerWidth || 1280;
        if (preR.top < 0 || preR.bottom > localH || preR.left < 0 || preR.right > localW) {
          el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
        }
      }
      const rect = el.getBoundingClientRect();
      if (!force && !isVisible(el, rect, null)) {
        return { ok: false, reason: 'element_hidden_or_zero_size', tagName: el.tagName || '', hint: 'Target element is hidden or has zero size. Call snapshot() to inspect visible controls.' };
      }
      const samplePoints = [
        [rect.left + rect.width * 0.5, rect.top + rect.height * 0.5],
        [rect.left + rect.width * 0.25, rect.top + rect.height * 0.5],
        [rect.left + rect.width * 0.75, rect.top + rect.height * 0.5],
        [rect.left + rect.width * 0.5, rect.top + rect.height * 0.25],
        [rect.left + rect.width * 0.5, rect.top + rect.height * 0.75],
      ];
      let hitX = samplePoints[0][0];
      let hitY = samplePoints[0][1];
      let unobstructed = force;
      let topBlocker = null;
      if (!force && typeof elDoc.elementFromPoint === 'function') {
        const lw = elWin.innerWidth || 1280;
        const lh = elWin.innerHeight || 800;
        for (let i = 0; i < samplePoints.length; i++) {
          const px = samplePoints[i][0];
          const py = samplePoints[i][1];
          if (px < 0 || py < 0 || px > lw || py > lh) continue;
          const hit = deepElementFromPoint(elDoc, px, py);
          if (relatesTo(hit, el)) {
            hitX = px; hitY = py; unobstructed = true; break;
          }
          if (!topBlocker && hit) topBlocker = hit;
        }
      } else {
        unobstructed = true;
      }
      if (!unobstructed && topBlocker) {
        const bTag = (topBlocker.tagName || '').toLowerCase();
        const bId = topBlocker.id ? ('#' + topBlocker.id) : '';
        const bCls = typeof topBlocker.className === 'string' && topBlocker.className.trim()
          ? ('.' + topBlocker.className.trim().split(/\s+/).slice(0, 2).join('.'))
          : '';
        const bTxt = fastText(topBlocker, 60) || cleanText(topBlocker.getAttribute?.('aria-label') || '', 60);
        return {
          ok: false,
          reason: 'element_occluded',
          occludedBy: '<' + bTag + bId + bCls + '>' + (bTxt ? (' "' + bTxt + '"') : ''),
          tagName: el.tagName || '',
          hint: 'Target is covered by another element (modal, cookie banner, dropdown, or sticky header). Call snapshot() to interact with the topmost overlay first, or pass force=true.',
        };
      }
      return { ok: true, el, elDoc, elWin, rect, hitX, hitY };
    };

    let check = inspectActionable(resolved);
    // Don't retry stale_ref — return immediately so AI refreshes!
    while (!check.ok && check.reason !== 'stale_ref' && performance.now() < deadline) {
      await new Promise((r) => setTimeout(r, 60));
      resolved = resolveTarget(opts);
      check = inspectActionable(resolved);
    }
    if (!check.ok) {
      return Object.assign({ clicked: false }, check);
    }

    const { el, elDoc, elWin, hitX, hitY } = check;
    let rect = check.rect;
    let moved = false;
    // Brief stability check ONLY if element moved across 1 animation frame (0ms extra if static!).
    if (!force && typeof elWin.requestAnimationFrame === 'function') {
      const r0 = rect;
      await nextFrame(elWin);
      let r1 = el.getBoundingClientRect();
      let stableTries = 0;
      if (Math.abs(r1.left - r0.left) > 1.5 || Math.abs(r1.top - r0.top) > 1.5) moved = true;
      while (stableTries < 8 && (Math.abs(r1.left - r0.left) > 1.5 || Math.abs(r1.top - r0.top) > 1.5)) {
        const prev = r1;
        await nextFrame(elWin);
        r1 = el.getBoundingClientRect();
        stableTries++;
        if (Math.abs(r1.left - prev.left) <= 1 && Math.abs(r1.top - prev.top) <= 1) break;
      }
      rect = r1;
    }

    const finalHitX = moved
      ? (rect.left + rect.width * 0.5)
      : Math.max(rect.left + 1, Math.min(rect.right - 1, hitX));
    const finalHitY = moved
      ? (rect.top + rect.height * 0.5)
      : Math.max(rect.top + 1, Math.min(rect.bottom - 1, hitY));
    const topCx = resolved.ox + finalHitX;
    const topCy = resolved.oy + finalHitY;
    const vw = window.innerWidth || document.documentElement.clientWidth || 1280;
    const vh = window.innerHeight || document.documentElement.clientHeight || 800;
    const vvp = window.visualViewport;
    const rectOut = { left: resolved.ox + rect.left, top: resolved.oy + rect.top, width: rect.width, height: rect.height };
    const textLabel = labelOf(el, elDoc).slice(0, 120);

    if (allowNative) {
      armNativeProbe('tap', elWin === window ? [window] : [elWin, window]);
      return {
        needNativeTouch: true,
        topX: topCx,
        topY: topCy,
        rect: rectOut,
        vw,
        vh,
        vpOffsetX: vvp ? (vvp.offsetLeft || 0) : 0,
        vpOffsetY: vvp ? (vvp.offsetTop || 0) : 0,
        vpScale: vvp ? (vvp.scale || 1) : 1,
        rebound: resolved.rebound,
        tagName: el.tagName || '',
        frame: resolved.frame || '',
        text: textLabel,
      };
    }

    const PtrEvt = elWin.PointerEvent || elWin.MouseEvent || MouseEvent;
    const MouseEvt = elWin.MouseEvent || MouseEvent;
    const fireSingle = (detailCount) => {
      const baseInit = { bubbles: true, cancelable: true, composed: true, view: elWin, clientX: finalHitX, clientY: finalHitY, button: 0, buttons: 1, detail: detailCount };
      el.dispatchEvent(new PtrEvt('pointerover', { ...baseInit, pointerId: 1, pointerType: 'mouse' }));
      el.dispatchEvent(new MouseEvt('mouseover', baseInit));
      el.dispatchEvent(new PtrEvt('pointerenter', { ...baseInit, bubbles: false, pointerId: 1, pointerType: 'mouse' }));
      el.dispatchEvent(new MouseEvt('mouseenter', { ...baseInit, bubbles: false }));
      el.dispatchEvent(new MouseEvt('mousemove', baseInit));
      el.dispatchEvent(new PtrEvt('pointerdown', { ...baseInit, pointerId: 1, pointerType: 'mouse' }));
      el.dispatchEvent(new MouseEvt('mousedown', baseInit));
      if (typeof el.focus === 'function') {
        try { el.focus({ preventScroll: true }); } catch (_) { el.focus(); }
      }
      el.dispatchEvent(new PtrEvt('pointerup', { ...baseInit, buttons: 0, pointerId: 1, pointerType: 'mouse' }));
      el.dispatchEvent(new MouseEvt('mouseup', { ...baseInit, buttons: 0 }));
      if (detailCount === 1 && typeof el.click === 'function') el.click();
      else el.dispatchEvent(new MouseEvt('click', { ...baseInit, buttons: 0 }));
    };
    fireSingle(1);
    if (doubleClick) {
      fireSingle(2);
      el.dispatchEvent(new MouseEvt('dblclick', { bubbles: true, cancelable: true, composed: true, view: elWin, clientX: finalHitX, clientY: finalHitY, button: 0, detail: 2 }));
    }
    return {
      clicked: true,
      doubleClick,
      topX: topCx,
      topY: topCy,
      rect: rectOut,
      vw,
      vh,
      rebound: resolved.rebound,
      tagName: el.tagName || '',
      frame: resolved.frame || '',
      text: textLabel,
    };
  };

  const opProbePoint = (opts) => {
    const x = opts.x || 0;
    const y = opts.y || 0;
    armNativeProbe('tap', [window]);
    const el = document.elementFromPoint ? document.elementFromPoint(x, y) : null;
    const r = el ? el.getBoundingClientRect() : null;
    return {
      isIframe: Boolean(el && (el.tagName === 'IFRAME' || el.tagName === 'FRAME')),
      tagName: el ? (el.tagName || '') : '',
      text: el ? labelOf(el, document).slice(0, 120) : '',
      rect: r ? { left: r.left, top: r.top, width: r.width, height: r.height } : null,
    };
  };

  const opClickAtPoint = (opts) => {
    let doc = document;
    let win = window;
    let lx = opts.x || 0;
    let ly = opts.y || 0;
    let frameLabel = '';
    let el = null;
    let crossOriginIframe = false;
    for (let depth = 0; depth < 6; depth++) {
      el = deepElementFromPoint(doc, lx, ly);
      if (!el) break;
      if (el.tagName === 'IFRAME' || el.tagName === 'FRAME') {
        const r = el.getBoundingClientRect();
        let childDoc = null;
        try { childDoc = el.contentDocument; } catch (_) {}
        if (childDoc && childDoc.elementFromPoint) {
          lx = lx - r.left - (el.clientLeft || 0);
          ly = ly - r.top - (el.clientTop || 0);
          doc = childDoc;
          win = el.contentWindow || win;
          frameLabel = el.id ? ('#' + el.id) : (el.name ? ('iframe[name="' + el.name + '"]') : 'iframe');
          continue;
        } else {
          crossOriginIframe = true;
          break;
        }
      }
      break;
    }
    if (crossOriginIframe) return { needNativeTouch: true, crossOriginIframe: true, tagName: 'IFRAME' };
    if (!el) return { clicked: false, reason: 'no_element_at_point' };
    const PtrEvt = win.PointerEvent || win.MouseEvent || MouseEvent;
    const MouseEvt = win.MouseEvent || MouseEvent;
    const init = { bubbles: true, cancelable: true, composed: true, view: win, clientX: lx, clientY: ly, button: 0, buttons: 1, detail: 1 };
    el.dispatchEvent(new PtrEvt('pointerover', { ...init, pointerId: 1, pointerType: 'mouse' }));
    el.dispatchEvent(new MouseEvt('mouseover', init));
    el.dispatchEvent(new PtrEvt('pointerdown', { ...init, pointerId: 1, pointerType: 'mouse' }));
    el.dispatchEvent(new MouseEvt('mousedown', init));
    if (typeof el.focus === 'function') {
      try { el.focus({ preventScroll: true }); } catch (_) { el.focus(); }
    }
    el.dispatchEvent(new PtrEvt('pointerup', { ...init, buttons: 0, pointerId: 1, pointerType: 'mouse' }));
    el.dispatchEvent(new MouseEvt('mouseup', { ...init, buttons: 0 }));
    if (typeof el.click === 'function') el.click();
    else el.dispatchEvent(new MouseEvt('click', { ...init, buttons: 0 }));
    if (opts.doubleClick) el.dispatchEvent(new MouseEvt('dblclick', { ...init, buttons: 0, detail: 2 }));
    return {
      clicked: true,
      tagName: el.tagName || '',
      frame: frameLabel,
      x: Math.round(opts.x || 0),
      y: Math.round(opts.y || 0),
      text: labelOf(el, doc).slice(0, 120),
    };
  };

  // ------------------------------------------------ Hover / Check / Select / Type / FillForm ----
  const opHover = (opts) => {
    const resolved = resolveTarget(opts);
    const el = resolved.el;
    if (!el) return { hovered: false, reason: resolved.reason, hint: resolved.hint };
    if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
    const elWin = (el.ownerDocument && el.ownerDocument.defaultView) || window;
    const r = el.getBoundingClientRect();
    const cx = r.left + r.width * 0.5;
    const cy = r.top + r.height * 0.5;
    const PtrEvt = elWin.PointerEvent || elWin.MouseEvent || MouseEvent;
    const MouseEvt = elWin.MouseEvent || MouseEvent;
    const init = { bubbles: true, cancelable: true, composed: true, view: elWin, clientX: cx, clientY: cy };
    el.dispatchEvent(new PtrEvt('pointerover', { ...init, pointerId: 1, pointerType: 'mouse' }));
    el.dispatchEvent(new MouseEvt('mouseover', init));
    el.dispatchEvent(new PtrEvt('pointerenter', { ...init, bubbles: false, pointerId: 1, pointerType: 'mouse' }));
    el.dispatchEvent(new MouseEvt('mouseenter', { ...init, bubbles: false }));
    el.dispatchEvent(new MouseEvt('mousemove', init));
    return {
      hovered: true,
      topX: resolved.ox + cx,
      topY: resolved.oy + cy,
      rect: { left: resolved.ox + r.left, top: resolved.oy + r.top, width: r.width, height: r.height },
      vw: window.innerWidth || 1280,
      vh: window.innerHeight || 800,
      rebound: resolved.rebound,
      tagName: el.tagName || '',
      frame: resolved.frame || '',
      text: labelOf(el, el.ownerDocument).slice(0, 120),
    };
  };

  const opCheck = (opts) => {
    const resolved = resolveTarget(opts);
    const el = resolved.el;
    if (!el) return { ok: false, reason: resolved.reason, hint: resolved.hint };
    if (Boolean(el.disabled) || el.getAttribute('aria-disabled') === 'true') {
      return { ok: false, reason: 'element_disabled', tagName: el.tagName || '' };
    }
    const tag = (el.tagName || '').toLowerCase();
    const inputType = (el.type || '').toLowerCase();
    const role = (el.getAttribute('role') || '').toLowerCase();
    const readState = () => {
      if (tag === 'input' && (inputType === 'checkbox' || inputType === 'radio')) return Boolean(el.checked);
      if (role === 'checkbox' || role === 'switch' || role === 'radio' || el.hasAttribute('aria-checked')) {
        return el.getAttribute('aria-checked') === 'true';
      }
      return null;
    };
    const before = readState();
    if (before === null) return { ok: false, reason: 'not_checkable', tagName: el.tagName || '', role };
    const want = Boolean(opts.wantChecked);
    const r = el.getBoundingClientRect();
    if (before === want) {
      return { ok: true, checked: before, changed: false, rebound: resolved.rebound, frame: resolved.frame || '', topX: resolved.ox + r.left + r.width * 0.5, topY: resolved.oy + r.top + r.height * 0.5 };
    }
    if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
    const elWin = (el.ownerDocument && el.ownerDocument.defaultView) || window;
    const Evt = elWin.Event || Event;
    if (typeof el.click === 'function') el.click();
    let after = readState();
    if (after !== want && tag === 'input' && (inputType === 'checkbox' || inputType === 'radio')) {
      const InputCtor = elWin.HTMLInputElement || HTMLInputElement;
      const setter = Object.getOwnPropertyDescriptor(InputCtor.prototype, 'checked')?.set;
      if (setter) setter.call(el, want); else el.checked = want;
      el.dispatchEvent(new Evt('input', { bubbles: true, composed: true }));
      el.dispatchEvent(new Evt('change', { bubbles: true, composed: true }));
      after = readState();
    }
    const r2 = el.getBoundingClientRect();
    return {
      ok: after === want,
      checked: after,
      changed: before !== after,
      topX: resolved.ox + r2.left + r2.width * 0.5,
      topY: resolved.oy + r2.top + r2.height * 0.5,
      rect: { left: resolved.ox + r2.left, top: resolved.oy + r2.top, width: r2.width, height: r2.height },
      vw: window.innerWidth || 1280,
      vh: window.innerHeight || 800,
      rebound: resolved.rebound,
      frame: resolved.frame || '',
    };
  };

  const setNativeControlValue = (elWin, node, val) => {
    const TextAreaCtor = elWin.HTMLTextAreaElement || HTMLTextAreaElement;
    const InputCtor = elWin.HTMLInputElement || HTMLInputElement;
    const SelectCtor = elWin.HTMLSelectElement || HTMLSelectElement;
    const proto = node instanceof TextAreaCtor
      ? TextAreaCtor.prototype
      : (node instanceof InputCtor ? InputCtor.prototype : (node instanceof SelectCtor ? SelectCtor.prototype : null));
    const setter = proto ? Object.getOwnPropertyDescriptor(proto, 'value')?.set : null;
    if (setter) setter.call(node, val);
    else if ('value' in node) node.value = val;
  };

  const validateSpecialInput = (inpType, val) => {
    if (!val) return null;
    if (inpType === 'date' && !/^\d{4}-\d{2}-\d{2}$/.test(val)) return 'Expected YYYY-MM-DD for <input type="date">';
    if (inpType === 'time' && !/^\d{2}:\d{2}(:\d{2})?$/.test(val)) return 'Expected HH:MM for <input type="time">';
    if (inpType === 'datetime-local' && !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(val)) return 'Expected YYYY-MM-DDTHH:MM for datetime-local';
    if (inpType === 'month' && !/^\d{4}-\d{2}$/.test(val)) return 'Expected YYYY-MM for <input type="month">';
    if (inpType === 'color' && !/^#[0-9a-fA-F]{6}$/.test(val)) return 'Expected #RRGGBB for <input type="color">';
    if ((inpType === 'range' || inpType === 'number') && Number.isNaN(Number(val))) return 'Expected numeric value for <input type="' + inpType + '">';
    return null;
  };

  const opType = async (opts) => {
    const autoWaitMs = Math.min(Math.max(typeof opts.autoWaitMs === 'number' ? opts.autoWaitMs : 1000, 0), 3000);
    const deadline = performance.now() + autoWaitMs;
    let resolved = resolveTarget(opts);
    while ((!resolved.el || Boolean(resolved.el.disabled) || resolved.el.getAttribute?.('aria-disabled') === 'true') && resolved.reason !== 'stale_ref' && performance.now() < deadline) {
      await new Promise((r) => setTimeout(r, 60));
      resolved = resolveTarget(opts);
    }
    const el = resolved.el;
    if (!el) return { typed: false, reason: resolved.reason, hint: resolved.hint };
    if (Boolean(el.disabled) || el.getAttribute('aria-disabled') === 'true') {
      return { typed: false, reason: 'element_disabled', tagName: el.tagName || '' };
    }
    if (Boolean(el.readOnly) || el.getAttribute('aria-readonly') === 'true') {
      return { typed: false, reason: 'element_readonly', tagName: el.tagName || '' };
    }
    const textStr = String(opts.text ?? '');
    const wantClear = opts.clear !== false;
    const wantSlowly = Boolean(opts.slowly);
    const submit = Boolean(opts.submit);
    const canAttemptNativeIme = Boolean(opts.canAttemptNativeIme);
    const inpType = (el.type || '').toLowerCase();
    if ((el.tagName || '').toUpperCase() === 'INPUT') {
      const badFmt = validateSpecialInput(inpType, textStr);
      if (badFmt) return { typed: false, reason: 'invalid_input_format', hint: badFmt };
    }

    if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
    const elDoc = el.ownerDocument || document;
    const elWin = elDoc.defaultView || window;
    const MouseEvt = elWin.MouseEvent || MouseEvent;
    const Evt = elWin.Event || Event;
    const InputEvt = elWin.InputEvent || Evt;
    const KbdEvt = elWin.KeyboardEvent || KeyboardEvent;
    const r = el.getBoundingClientRect();
    const cx = r.left + r.width * 0.5;
    const cy = r.top + r.height * 0.5;
    el.dispatchEvent(new MouseEvt('mousedown', { bubbles: true, cancelable: true, view: elWin, clientX: cx, clientY: cy }));
    if (typeof el.focus === 'function') {
      try { el.focus({ preventScroll: true }); } catch (_) { el.focus(); }
    }
    el.dispatchEvent(new MouseEvt('mouseup', { bubbles: true, cancelable: true, view: elWin, clientX: cx, clientY: cy }));
    const isPassword = inpType === 'password';
    let actualVal = '';

    if (el.isContentEditable) {
      const sel = elWin.getSelection ? elWin.getSelection() : null;
      if (sel && elDoc.createRange) {
        const range = elDoc.createRange();
        range.selectNodeContents(el);
        if (!wantClear) range.collapse(false);
        sel.removeAllRanges();
        sel.addRange(range);
      }
      if (wantClear) {
        try { el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'deleteContentBackward' })); } catch (_) {}
        try { elDoc.execCommand('delete', false); } catch (_) {}
      }
      if (wantSlowly && textStr.length > 0 && textStr.length <= 200) {
        for (let i = 0; i < textStr.length; i++) {
          const ch = textStr[i];
          el.dispatchEvent(new KbdEvt('keydown', { key: ch, bubbles: true, cancelable: true, composed: true }));
          try { el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: ch })); } catch (_) {}
          let ok = false;
          try { ok = Boolean(elDoc.execCommand('insertText', false, ch)); } catch (_) {}
          if (!ok) el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'insertText', data: ch }));
          el.dispatchEvent(new KbdEvt('keyup', { key: ch, bubbles: true, cancelable: true, composed: true }));
          await new Promise((res) => setTimeout(res, 12));
        }
      } else if (textStr.length > 0) {
        let inserted = false;
        try { el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: textStr })); } catch (_) {}
        try { inserted = Boolean(elDoc.execCommand('insertText', false, textStr)); } catch (_) {}
        if (!inserted) {
          if (sel && sel.rangeCount > 0) {
            try {
              const rng = sel.getRangeAt(0);
              rng.deleteContents();
              const tn = elDoc.createTextNode(textStr);
              rng.insertNode(tn);
              rng.setStartAfter(tn);
              rng.collapse(true);
              sel.removeAllRanges();
              sel.addRange(rng);
              inserted = true;
            } catch (_) {}
          }
          if (!inserted) el.textContent = wantClear ? textStr : ((el.textContent || '') + textStr);
          el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'insertText', data: textStr }));
        }
      }
      if (textStr.length > 0) await nextFrame(elWin);
      actualVal = el.innerText || el.textContent || '';
      const norm = (s) => String(s || '').replace(/[\u200B\uFEFF]/g, '').replace(/\s+/g, ' ').trim();
      const wantNorm = norm(textStr);
      if (canAttemptNativeIme && wantNorm.length > 0 && !norm(actualVal).includes(wantNorm)) {
        const rr = el.getBoundingClientRect();
        const vvp = window.visualViewport;
        return {
          needNativeIme: true,
          topX: resolved.ox + rr.left + rr.width * 0.5,
          topY: resolved.oy + rr.top + rr.height * 0.5,
          rect: { left: resolved.ox + rr.left, top: resolved.oy + rr.top, width: rr.width, height: rr.height },
          vw: window.innerWidth || document.documentElement.clientWidth || 1280,
          vh: window.innerHeight || document.documentElement.clientHeight || 800,
          vpOffsetX: vvp ? (vvp.offsetLeft || 0) : 0,
          vpOffsetY: vvp ? (vvp.offsetTop || 0) : 0,
          vpScale: vvp ? (vvp.scale || 1) : 1,
          rebound: resolved.rebound,
          frame: resolved.frame || '',
          isPassword,
        };
      }
    } else if (wantSlowly && textStr.length > 0 && textStr.length <= 200) {
      if (wantClear) {
        setNativeControlValue(elWin, el, '');
        el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'deleteContentBackward' }));
      }
      let cur = String(el.value || '');
      for (let i = 0; i < textStr.length; i++) {
        const ch = textStr[i];
        const upper = ch.toUpperCase();
        const kInit = { key: ch, keyCode: upper.charCodeAt(0), which: upper.charCodeAt(0), bubbles: true, cancelable: true, composed: true };
        el.dispatchEvent(new KbdEvt('keydown', kInit));
        try { el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: ch })); } catch (_) {}
        cur += ch;
        setNativeControlValue(elWin, el, cur);
        try { el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'insertText', data: ch })); } catch (_) { el.dispatchEvent(new Evt('input', { bubbles: true })); }
        el.dispatchEvent(new KbdEvt('keyup', kInit));
        await new Promise((res) => setTimeout(res, 12));
      }
      el.dispatchEvent(new Evt('change', { bubbles: true }));
      actualVal = typeof el.value === 'string' ? el.value : '';
    } else {
      const nextVal = wantClear ? textStr : ((el.value || '') + textStr);
      const lastCh = textStr.length > 0 ? textStr[textStr.length - 1] : '';
      if (lastCh) {
        el.dispatchEvent(new KbdEvt('keydown', { key: lastCh, bubbles: true, cancelable: true, composed: true }));
      }
      try {
        el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: textStr }));
      } catch (_) {}
      setNativeControlValue(elWin, el, nextVal);
      try {
        el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'insertText', data: textStr }));
      } catch (_) {
        el.dispatchEvent(new Evt('input', { bubbles: true }));
      }
      if (lastCh) {
        el.dispatchEvent(new KbdEvt('keyup', { key: lastCh, bubbles: true, cancelable: true, composed: true }));
      }
      el.dispatchEvent(new Evt('change', { bubbles: true }));
      actualVal = typeof el.value === 'string' ? el.value : '';
    }

    if (submit) {
      const enterInit = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true, composed: true };
      const notCanceled = el.dispatchEvent(new KbdEvt('keydown', enterInit));
      el.dispatchEvent(new KbdEvt('keypress', enterInit));
      el.dispatchEvent(new KbdEvt('keyup', enterInit));
      if (notCanceled && el.form) {
        if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
        else if (typeof el.form.submit === 'function') el.form.submit();
      }
    }

    const out = {
      typed: true,
      slowly: wantSlowly,
      topX: resolved.ox + cx,
      topY: resolved.oy + cy,
      rect: { left: resolved.ox + r.left, top: resolved.oy + r.top, width: r.width, height: r.height },
      vw: window.innerWidth || 1280,
      vh: window.innerHeight || 800,
      rebound: resolved.rebound,
      frame: resolved.frame || '',
      valueLength: actualVal.length,
    };
    if (isPassword) out.isPassword = true;
    else out.value = actualVal.slice(0, 120);
    return out;
  };

  const opSelect = (opts) => {
    const resolved = resolveTarget(opts);
    const el = resolved.el;
    if (!el) return { selected: false, reason: resolved.reason, hint: resolved.hint };
    if (el.tagName !== 'SELECT') {
      return {
        selected: false,
        reason: 'not_a_select_element',
        tagName: el.tagName || '',
        hint: 'This is a custom dropdown rather than a native <select>. Click it to open options, then click the desired option ref.',
      };
    }
    if (el.disabled) return { selected: false, reason: 'element_disabled' };
    el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
    const wantVal = opts.value !== undefined && opts.value !== null ? String(opts.value) : null;
    const wantLabel = opts.label ? String(opts.label).trim() : null;
    const optList = Array.from(el.options || []);
    let match = null;
    if (wantVal !== null) match = optList.find((o) => o.value === wantVal) || null;
    if (!match && wantLabel !== null) {
      const wl = wantLabel.toLowerCase();
      match = optList.find((o) => (o.text || '').trim() === wantLabel)
        || optList.find((o) => (o.text || '').trim().toLowerCase().includes(wl))
        || null;
    }
    if (!match) {
      return {
        selected: false,
        reason: 'option_not_found',
        options: optList.slice(0, 30).map((o) => ({ value: o.value, label: (o.text || '').trim() })),
      };
    }
    const elWin = (el.ownerDocument && el.ownerDocument.defaultView) || window;
    const Evt = elWin.Event || Event;
    setNativeControlValue(elWin, el, match.value);
    match.selected = true;
    el.dispatchEvent(new Evt('input', { bubbles: true, composed: true }));
    el.dispatchEvent(new Evt('change', { bubbles: true, composed: true }));
    const r = el.getBoundingClientRect();
    return {
      selected: true,
      topX: resolved.ox + r.left + r.width * 0.5,
      topY: resolved.oy + r.top + r.height * 0.5,
      rect: { left: resolved.ox + r.left, top: resolved.oy + r.top, width: r.width, height: r.height },
      vw: window.innerWidth || 1280,
      vh: window.innerHeight || 800,
      rebound: resolved.rebound,
      frame: resolved.frame || '',
      value: match.value,
      label: (match.text || '').trim(),
    };
  };

  // Single-IPC atomic batch form fill (was N roundtrips + N*10KB V8 compiles!).
  const opFillForm = (opts) => {
    const fields = Array.isArray(opts.fields) ? opts.fields : [];
    const results = [];
    let filledCount = 0;
    let failedCount = 0;
    let lastFilledEl = null;
    let lastRect = null;
    let lastOx = 0;
    let lastOy = 0;

    for (let i = 0; i < fields.length; i++) {
      const f = fields[i] || {};
      if (!f.ref && !f.selector && !f.role && !f.name) {
        failedCount++;
        results.push({ index: i, ok: false, reason: 'missing_target' });
        continue;
      }
      const res = resolveTarget(f);
      const el = res.el;
      if (!el) {
        failedCount++;
        results.push({ index: i, ref: f.ref || undefined, selector: f.selector || undefined, ok: false, reason: res.reason, hint: res.hint });
        continue;
      }
      if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center' });
      const win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
      const Evt = win.Event || Event;
      const tag = (el.tagName || '').toLowerCase();
      const inpType = (el.type || '').toLowerCase();
      const role = (el.getAttribute && el.getAttribute('role') || '').toLowerCase();
      const fType = String(f.type || '').trim().toLowerCase();
      const hasChecked = typeof f.checked === 'boolean';
      const isCheck = fType === 'checkbox' || fType === 'radio' || fType === 'switch' || hasChecked
        || (tag === 'input' && (inpType === 'checkbox' || inpType === 'radio'))
        || role === 'checkbox' || role === 'switch' || role === 'radio';
      const isSelect = fType === 'select' || fType === 'combobox' || tag === 'select';
      let itemOk = false;
      let itemReason = '';

      if (isCheck) {
        const want = f.checked !== false;
        const isNative = tag === 'input' && (inpType === 'checkbox' || inpType === 'radio');
        const cur = isNative ? Boolean(el.checked) : (el.getAttribute('aria-checked') === 'true');
        if (cur !== want) {
          if (typeof el.click === 'function') el.click();
          const afterClick = isNative ? Boolean(el.checked) : (el.getAttribute('aria-checked') === 'true');
          if (afterClick !== want && isNative) {
            const setter = Object.getOwnPropertyDescriptor((win.HTMLInputElement || HTMLInputElement).prototype, 'checked')?.set;
            if (setter) setter.call(el, want); else el.checked = want;
            el.dispatchEvent(new Evt('input', { bubbles: true, composed: true }));
            el.dispatchEvent(new Evt('change', { bubbles: true, composed: true }));
          }
        }
        const after = isNative ? Boolean(el.checked) : (el.getAttribute('aria-checked') === 'true');
        itemOk = after === want || !isNative;
        if (!itemOk) itemReason = 'check_failed';
      } else if (isSelect) {
        if (tag !== 'select') {
          itemReason = 'not_a_select';
        } else {
          const wantVal = f.value !== undefined && f.value !== null ? String(f.value) : null;
          const wantLabel = String(f.label || f.text || '').trim().toLowerCase();
          const optList = Array.from(el.options || []);
          let matched = null;
          for (const opt of optList) {
            if (wantVal !== null && opt.value === wantVal) { matched = opt; break; }
            if (wantLabel && (opt.text || '').trim().toLowerCase() === wantLabel) { matched = opt; break; }
          }
          if (!matched && wantLabel) {
            for (const opt of optList) {
              if ((opt.text || '').trim().toLowerCase().includes(wantLabel)) { matched = opt; break; }
            }
          }
          if (!matched) {
            itemReason = 'option_not_found';
          } else {
            setNativeControlValue(win, el, matched.value);
            matched.selected = true;
            el.dispatchEvent(new Evt('input', { bubbles: true, composed: true }));
            el.dispatchEvent(new Evt('change', { bubbles: true, composed: true }));
            itemOk = true;
          }
        }
      } else {
        const textVal = String(f.value ?? f.text ?? '');
        const clear = f.clear !== false;
        const badFmt = tag === 'input' ? validateSpecialInput(inpType, textVal) : null;
        if (badFmt) {
          itemReason = 'invalid_input_format';
        } else if (tag === 'input' || tag === 'textarea') {
          el.focus();
          const nextVal = clear ? textVal : ((el.value || '') + textVal);
          setNativeControlValue(win, el, nextVal);
          el.dispatchEvent(new Evt('input', { bubbles: true, composed: true }));
          el.dispatchEvent(new Evt('change', { bubbles: true, composed: true }));
          itemOk = true;
        } else if (el.isContentEditable) {
          el.focus();
          if (clear) {
            try {
              const sel = win.getSelection && win.getSelection();
              const rng = el.ownerDocument.createRange();
              rng.selectNodeContents(el);
              if (sel) { sel.removeAllRanges(); sel.addRange(rng); }
              if (!el.ownerDocument.execCommand || !el.ownerDocument.execCommand('insertText', false, textVal)) {
                el.textContent = textVal;
              }
            } catch (_) { el.textContent = textVal; }
          } else {
            el.textContent = (el.textContent || '') + textVal;
          }
          el.dispatchEvent(new (win.InputEvent || Evt)('input', { bubbles: true, composed: true, data: textVal, inputType: 'insertText' }));
          itemOk = true;
        } else {
          itemReason = 'not_editable';
        }
      }

      if (itemOk) {
        filledCount++;
        lastFilledEl = el;
        lastRect = el.getBoundingClientRect();
        lastOx = res.ox;
        lastOy = res.oy;
      } else {
        failedCount++;
      }
      const entry = { index: i, ok: itemOk };
      if (f.ref) entry.ref = f.ref;
      if (f.selector) entry.selector = f.selector;
      if (itemReason) entry.reason = itemReason;
      results.push(entry);
    }

    if (opts.submit && lastFilledEl) {
      const win = (lastFilledEl.ownerDocument && lastFilledEl.ownerDocument.defaultView) || window;
      const KbdEvt = win.KeyboardEvent || KeyboardEvent;
      lastFilledEl.focus();
      const enterInit = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true, composed: true };
      const notCanceled = lastFilledEl.dispatchEvent(new KbdEvt('keydown', enterInit));
      lastFilledEl.dispatchEvent(new KbdEvt('keyup', enterInit));
      if (notCanceled && lastFilledEl.form) {
        if (typeof lastFilledEl.form.requestSubmit === 'function') lastFilledEl.form.requestSubmit();
        else if (typeof lastFilledEl.form.submit === 'function') lastFilledEl.form.submit();
      }
    }

    const out = { ok: failedCount === 0, filledCount, failedCount, results };
    if (lastRect) {
      out.topX = lastOx + lastRect.left + lastRect.width * 0.5;
      out.topY = lastOy + lastRect.top + lastRect.height * 0.5;
      out.rect = { left: lastOx + lastRect.left, top: lastOy + lastRect.top, width: lastRect.width, height: lastRect.height };
      out.vw = window.innerWidth || 1280;
      out.vh = window.innerHeight || 800;
    }
    return out;
  };

  // ------------------------------------------------ Press Key / Scroll / Drag ----
  const resolveActiveOrTarget = (opts) => {
    if (opts && (opts.ref || opts.selector || opts.role || opts.name)) {
      const res = resolveTarget(opts);
      if (!res.el) return { el: null, reason: res.reason, hint: res.hint };
      if (typeof res.el.focus === 'function') {
        try { res.el.focus({ preventScroll: true }); } catch (_) { res.el.focus(); }
      }
      return { el: res.el };
    }
    let el = document.activeElement || document.body || document.documentElement;
    for (let d = 0; d < 4 && el && (el.tagName === 'IFRAME' || el.tagName === 'FRAME'); d++) {
      let cd = null;
      try { cd = el.contentDocument; } catch (_) {}
      if (!cd || !cd.activeElement) break;
      el = cd.activeElement;
    }
    return { el };
  };

  const opPrepNativeKey = (opts) => {
    const t = resolveActiveOrTarget(opts);
    if (!t.el) return { ready: false, pressed: false, reason: t.reason, hint: t.hint };
    armNativeProbe('key', [window]);
    return { ready: true, targetTag: t.el.tagName || '' };
  };

  const opPressKey = (opts) => {
    const t = resolveActiveOrTarget(opts);
    if (!t.el) return { pressed: false, reason: t.reason, hint: t.hint };
    const el = t.el;
    const elDoc = (el && el.ownerDocument) || document;
    const elWin = (elDoc && elDoc.defaultView) || window;
    const KbdEvt = elWin.KeyboardEvent || KeyboardEvent;
    const Evt = elWin.Event || Event;
    const init = {
      key: opts.key || '',
      code: opts.code || '',
      keyCode: opts.keyCode || 0,
      which: opts.keyCode || 0,
      ctrlKey: Boolean(opts.ctrlKey),
      altKey: Boolean(opts.altKey),
      shiftKey: Boolean(opts.shiftKey),
      metaKey: Boolean(opts.metaKey),
      bubbles: true,
      cancelable: true,
      composed: true,
    };
    const downNotCanceled = el.dispatchEvent(new KbdEvt('keydown', init));
    el.dispatchEvent(new KbdEvt('keypress', init));
    if (downNotCanceled && el) {
      const lk = String(init.key || '').toLowerCase();
      if ((init.ctrlKey || init.metaKey) && !init.altKey && lk === 'a') {
        if (typeof el.select === 'function') el.select();
        else if (el.isContentEditable && elWin.getSelection && elDoc.createRange) {
          const rng = elDoc.createRange();
          rng.selectNodeContents(el);
          const sel = elWin.getSelection();
          sel.removeAllRanges();
          sel.addRange(rng);
        }
      } else if (init.key === 'Tab' && !init.ctrlKey && !init.metaKey && !init.altKey) {
        const focusables = Array.from(elDoc.querySelectorAll('a[href],button:not([disabled]),input:not([disabled]):not([type="hidden"]),select:not([disabled]),textarea:not([disabled]),[tabindex]:not([tabindex="-1"])'))
          .filter((n) => { const r = n.getBoundingClientRect(); return r.width > 0 && r.height > 0; });
        if (focusables.length > 0) {
          const idx = focusables.indexOf(el);
          const nextIdx = init.shiftKey
            ? (idx <= 0 ? focusables.length - 1 : idx - 1)
            : (idx < 0 || idx >= focusables.length - 1 ? 0 : idx + 1);
          try { focusables[nextIdx].focus(); } catch (_) {}
        }
      } else if (init.key === 'Backspace' && !init.ctrlKey && !init.metaKey && !init.altKey && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') && !el.readOnly && !el.disabled) {
        const v = el.value || '';
        const s = typeof el.selectionStart === 'number' ? el.selectionStart : v.length;
        const e = typeof el.selectionEnd === 'number' ? el.selectionEnd : v.length;
        const nextVal = s !== e ? (v.slice(0, s) + v.slice(e)) : (s > 0 ? (v.slice(0, s - 1) + v.slice(s)) : v);
        setNativeControlValue(elWin, el, nextVal);
        el.dispatchEvent(new Evt('input', { bubbles: true }));
      } else if (init.key === 'Enter' && init.shiftKey && !init.ctrlKey && !init.metaKey) {
        if (el.tagName === 'TEXTAREA' && !el.readOnly && !el.disabled) {
          const v = el.value || '';
          const s = typeof el.selectionStart === 'number' ? el.selectionStart : v.length;
          const e = typeof el.selectionEnd === 'number' ? el.selectionEnd : v.length;
          setNativeControlValue(elWin, el, v.slice(0, s) + '\n' + v.slice(e));
          el.dispatchEvent(new Evt('input', { bubbles: true }));
        } else if (el.isContentEditable) {
          try { elDoc.execCommand('insertLineBreak', false); } catch (_) {}
        }
      } else if (init.key === 'Enter' && !init.shiftKey && !init.ctrlKey && !init.metaKey && el.form) {
        if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
        else if (typeof el.form.submit === 'function') el.form.submit();
      }
    }
    el.dispatchEvent(new KbdEvt('keyup', init));
    return {
      pressed: true,
      nativeKey: false,
      key: init.key,
      code: init.code,
      modifiers: { ctrl: init.ctrlKey, alt: init.altKey, shift: init.shiftKey, meta: init.metaKey },
      targetTag: el ? (el.tagName || '') : '',
    };
  };

  const opScroll = (opts) => {
    const position = String(opts.position || '').toLowerCase();
    const hasDelta = Boolean(opts.hasDelta);
    const dx = opts.deltaX || 0;
    const dy = opts.deltaY || 0;
    const x = opts.x || 0;
    const y = opts.y || 0;
    const hasTarget = Boolean(opts.ref || opts.selector || opts.role || opts.name);

    const isScrollable = (el) => {
      if (!el || el === document.body || el === document.documentElement) return false;
      const canY = el.scrollHeight > el.clientHeight + 4;
      const canX = el.scrollWidth > el.clientWidth + 4;
      if (!canY && !canX) return false;
      const cs = getComputedStyle(el);
      if (cs.display === 'none' || cs.visibility === 'hidden') return false;
      return (canY && /(auto|scroll|overlay)/.test(cs.overflowY)) || (canX && /(auto|scroll|overlay)/.test(cs.overflowX));
    };

    const windowMetrics = () => {
      const docEl = document.scrollingElement || document.documentElement;
      const h = Math.max(docEl.scrollHeight || 0, document.body ? document.body.scrollHeight : 0);
      const sy = Math.round(window.scrollY || 0);
      const vh = window.innerHeight || 800;
      return { container: false, scrollX: Math.round(window.scrollX || 0), scrollY: sy, scrollHeight: h, pixelsAbove: sy, pixelsBelow: Math.max(0, h - sy - vh) };
    };

    if (hasTarget) {
      const res = resolveTarget(opts);
      const el = res.el;
      if (!el) return { found: false, reason: res.reason, hint: res.hint };
      if (!hasDelta && position !== 'top' && position !== 'bottom') {
        el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
        return Object.assign({ found: true }, windowMetrics());
      }
      let box = el;
      while (box && box !== document.body && box !== document.documentElement) {
        if (isScrollable(box)) break;
        box = box.parentElement;
      }
      const target = (box && box !== document.body && box !== document.documentElement) ? box : null;
      if (target) {
        if (position === 'bottom') target.scrollTop = target.scrollHeight;
        else if (position === 'top') target.scrollTop = 0;
        else target.scrollBy({ left: dx, top: dy, behavior: 'instant' });
        return {
          found: true,
          container: true,
          scrollX: Math.round(target.scrollLeft || 0),
          scrollY: Math.round(target.scrollTop || 0),
          scrollHeight: Math.round(target.scrollHeight || 0),
          pixelsAbove: Math.round(target.scrollTop || 0),
          pixelsBelow: Math.max(0, Math.round((target.scrollHeight || 0) - (target.scrollTop || 0) - (target.clientHeight || 0))),
        };
      }
      if (position === 'bottom') window.scrollTo({ left: 0, top: document.documentElement.scrollHeight, behavior: 'instant' });
      else if (position === 'top') window.scrollTo({ left: 0, top: 0, behavior: 'instant' });
      else window.scrollBy({ left: dx, top: dy, behavior: 'instant' });
      return Object.assign({ found: true }, windowMetrics());
    }

    const mode = position === 'bottom' ? 'bottom' : position === 'top' ? 'top' : (hasDelta ? 'delta' : 'to');
    const findInnerScroller = () => {
      const vw = window.innerWidth || 1280;
      const vh = window.innerHeight || 800;
      for (const pt of [[vw * 0.5, vh * 0.5], [vw * 0.5, vh * 0.35], [vw * 0.65, vh * 0.5]]) {
        let n = document.elementFromPoint(pt[0], pt[1]);
        while (n && n !== document.body && n !== document.documentElement) {
          if (isScrollable(n)) return n;
          n = n.parentElement;
        }
      }
      // Check cached sc1..scN refs first!
      for (const entry of scrollRefMap.values()) {
        if (entry && entry.el && entry.el.isConnected && isScrollable(entry.el)) return entry.el;
      }
      return null;
    };

    const docEl = document.scrollingElement || document.documentElement;
    const winCanScroll = (docEl.scrollHeight > (window.innerHeight || 800) + 4) || (docEl.scrollWidth > (window.innerWidth || 1280) + 4);
    const beforeWinX = window.scrollX || 0;
    const beforeWinY = window.scrollY || 0;
    let box = winCanScroll ? null : findInnerScroller();
    if (!box) {
      if (mode === 'bottom') window.scrollTo({ left: 0, top: docEl.scrollHeight, behavior: 'instant' });
      else if (mode === 'top') window.scrollTo({ left: 0, top: 0, behavior: 'instant' });
      else if (mode === 'delta') window.scrollBy({ left: dx, top: dy, behavior: 'instant' });
      else window.scrollTo({ left: x, top: y, behavior: 'instant' });
      if (Math.abs((window.scrollY || 0) - beforeWinY) < 1 && Math.abs((window.scrollX || 0) - beforeWinX) < 1) {
        box = findInnerScroller();
      }
    }
    if (box) {
      if (mode === 'bottom') box.scrollTop = box.scrollHeight;
      else if (mode === 'top') box.scrollTop = 0;
      else if (mode === 'delta') box.scrollBy({ left: dx, top: dy, behavior: 'instant' });
      else box.scrollTo({ left: x, top: y, behavior: 'instant' });
      return {
        container: true,
        scrollX: Math.round(box.scrollLeft || 0),
        scrollY: Math.round(box.scrollTop || 0),
        scrollHeight: Math.round(box.scrollHeight || 0),
        pixelsAbove: Math.round(box.scrollTop || 0),
        pixelsBelow: Math.max(0, Math.round((box.scrollHeight || 0) - (box.scrollTop || 0) - (box.clientHeight || 0))),
      };
    }
    return windowMetrics();
  };

  const opDrag = async (opts) => {
    const hasSrc = Boolean(opts.ref || opts.selector || opts.role || opts.name);
    const hasDst = Boolean(opts.targetRef || opts.targetSelector);
    const srcRes = hasSrc
      ? resolveTarget({ ref: opts.ref, expectedEpoch: opts.expectedEpoch, selector: opts.selector, role: opts.role, name: opts.name })
      : { el: document.elementFromPoint(opts.fromX || 0, opts.fromY || 0), ox: 0, oy: 0, reason: 'no_source', hint: '' };
    const el = srcRes.el;
    if (!el) return { dragged: false, reason: srcRes.reason, hint: srcRes.hint };
    if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
    const sr = el.getBoundingClientRect();
    const sx = (!hasSrc && opts.hasCoords) ? opts.fromX : (sr.left + sr.width * 0.5);
    const sy = (!hasSrc && opts.hasCoords) ? opts.fromY : (sr.top + sr.height * 0.5);

    const dstRes = hasDst
      ? resolveTarget({ ref: opts.targetRef, expectedEpoch: opts.targetExpectedEpoch, selector: opts.targetSelector })
      : { el: document.elementFromPoint(opts.toX || 0, opts.toY || 0), ox: 0, oy: 0 };
    const dstEl = dstRes.el;
    if (dstEl && typeof dstEl.scrollIntoView === 'function') dstEl.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
    const dr = dstEl ? dstEl.getBoundingClientRect() : null;
    const ex = hasDst && dr ? (dr.left + dr.width * 0.5) : (opts.toX || 0);
    const ey = hasDst && dr ? (dr.top + dr.height * 0.5) : (opts.toY || 0);

    if (opts.nativeTouch) {
      return {
        needNativeDrag: true,
        sx: srcRes.ox + sx,
        sy: srcRes.oy + sy,
        ex: dstRes.ox + ex,
        ey: dstRes.oy + ey,
        vw: window.innerWidth || 1280,
        vh: window.innerHeight || 800,
      };
    }

    const win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
    const PtrEvt = win.PointerEvent || win.MouseEvent || MouseEvent;
    const MouseEvt = win.MouseEvent || MouseEvent;
    const dt = typeof DataTransfer !== 'undefined' ? new DataTransfer() : null;
    const mkDrag = (type, cx, cy) => {
      try { return new DragEvent(type, { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, dataTransfer: dt }); } catch (_) {
        const e = new MouseEvt(type, { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy });
        if (dt) try { Object.defineProperty(e, 'dataTransfer', { value: dt }); } catch (_) {}
        return e;
      }
    };
    el.dispatchEvent(new PtrEvt('pointerdown', { bubbles: true, cancelable: true, composed: true, clientX: sx, clientY: sy, button: 0, buttons: 1, pointerId: 1, pointerType: 'mouse' }));
    el.dispatchEvent(new MouseEvt('mousedown', { bubbles: true, cancelable: true, composed: true, clientX: sx, clientY: sy, button: 0, buttons: 1 }));
    el.dispatchEvent(mkDrag('dragstart', sx, sy));
    const steps = Math.max(4, Math.min(40, opts.steps || 12));
    for (let i = 1; i <= steps; i++) {
      await nextFrame(win);
      const t = i / steps;
      const cx = sx + (ex - sx) * t;
      const cy = sy + (ey - sy) * t;
      const over = (el.ownerDocument && el.ownerDocument.elementFromPoint ? el.ownerDocument.elementFromPoint(cx, cy) : null) || dstEl || el;
      over.dispatchEvent(new PtrEvt('pointermove', { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, button: 0, buttons: 1, pointerId: 1, pointerType: 'mouse' }));
      over.dispatchEvent(new MouseEvt('mousemove', { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, button: 0, buttons: 1 }));
      if (i === steps) {
        over.dispatchEvent(mkDrag('dragenter', cx, cy));
        over.dispatchEvent(mkDrag('dragover', cx, cy));
      }
    }
    const dropTarget = dstEl || (el.ownerDocument && el.ownerDocument.elementFromPoint ? el.ownerDocument.elementFromPoint(ex, ey) : null) || el;
    dropTarget.dispatchEvent(mkDrag('drop', ex, ey));
    el.dispatchEvent(mkDrag('dragend', ex, ey));
    dropTarget.dispatchEvent(new PtrEvt('pointerup', { bubbles: true, cancelable: true, composed: true, clientX: ex, clientY: ey, button: 0, buttons: 0, pointerId: 1, pointerType: 'mouse' }));
    dropTarget.dispatchEvent(new MouseEvt('mouseup', { bubbles: true, cancelable: true, composed: true, clientX: ex, clientY: ey, button: 0, buttons: 0 }));
    return {
      dragged: true,
      fromX: Math.round(sx),
      fromY: Math.round(sy),
      toX: Math.round(ex),
      toY: Math.round(ey),
      topX: dstRes.ox + ex,
      topY: dstRes.oy + ey,
      vw: window.innerWidth || 1280,
      vh: window.innerHeight || 800,
    };
  };

  // ------------------------------------------------ Clean Readability Markdown Extractor ----
  const opExtract = (opts) => {
    const mode = String(opts.mode || 'markdown').trim().toLowerCase();
    const maxChars = opts.maxChars || 24000;
    const maxLinks = typeof opts.maxLinks === 'number' ? opts.maxLinks : 200;
    const includeHtml = Boolean(opts.includeHtml);
    const explicitRoot = opts.selector ? (findBySelector(opts.selector)?.el || null) : null;

    const pickMainRoot = () => {
      if (explicitRoot) return explicitRoot;
      const semantic = document.querySelector('article, main, [role="main"], .article-content, .post-content, #content, #main');
      if (semantic && (semantic.textContent || '').trim().length >= 200) return semantic;
      let best = document.body || document.documentElement;
      let bestScore = 0;
      const blocks = document.querySelectorAll('article, main, section, div');
      for (let i = 0; i < blocks.length && i < 300; i++) {
        const b = blocks[i];
        if (b.closest('nav, header, footer, aside')) continue;
        const pCount = b.querySelectorAll('p').length;
        if (pCount < 2) continue;
        const txtLen = (b.textContent || '').trim().length;
        if (txtLen < 250) continue;
        const linkLen = Array.from(b.querySelectorAll('a')).reduce((s, a) => s + (a.textContent || '').length, 0);
        const density = Math.max(0.1, 1 - linkLen / txtLen);
        const score = txtLen * density * Math.min(3, 1 + pCount * 0.1);
        if (score > bestScore) { bestScore = score; best = b; }
      }
      return best;
    };

    const collectLinks = (node, out, limit) => {
      if (!node || out.length >= limit) return;
      const seenHref = new Set();
      const anchors = node.querySelectorAll ? node.querySelectorAll('a[href]') : [];
      for (let i = 0; i < anchors.length && out.length < limit; i++) {
        const a = anchors[i];
        const h = a.href || '';
        if (!h || h.startsWith('javascript:') || seenHref.has(h)) continue;
        const txt = fastText(a, 160) || cleanText(a.getAttribute('aria-label') || '', 160);
        if (!txt) continue;
        seenHref.add(h);
        out.push({ text: txt, href: h });
      }
    };

    const tableToMd = (tbl) => {
      const rows = [];
      const trs = tbl.querySelectorAll('tr');
      for (let i = 0; i < trs.length && i < 120; i++) {
        const cells = Array.from(trs[i].querySelectorAll('th, td')).map((c) =>
          (c.textContent || '').replace(/\s+/g, ' ').replace(/\|/g, '\\|').trim().slice(0, 120)
        );
        if (cells.length > 0 && cells.some((c) => c.length > 0)) rows.push(cells);
      }
      if (rows.length === 0) return '';
      const cols = Math.max(...rows.map((r) => r.length));
      const pad = (r) => {
        const copy = r.slice();
        while (copy.length < cols) copy.push('');
        return '| ' + copy.join(' | ') + ' |';
      };
      const lines = [pad(rows[0]), '| ' + Array(cols).fill('---').join(' | ') + ' |'];
      for (let i = 1; i < rows.length; i++) lines.push(pad(rows[i]));
      return lines.join('\n');
    };

    if (mode === 'tables') {
      const scope = explicitRoot || document.body || document.documentElement;
      const tbls = Array.from(scope.querySelectorAll('table')).slice(0, 20);
      const extracted = tbls.map((t, idx) => ({ index: idx, markdown: tableToMd(t) })).filter((x) => x.markdown.length > 0);
      return {
        mode: 'tables',
        title: document.title || '',
        url: location.href,
        tableCount: extracted.length,
        tables: extracted,
        markdown: extracted.map((x) => x.markdown).join('\n\n').slice(0, maxChars),
      };
    }

    if (mode === 'links') {
      const links = [];
      collectLinks(explicitRoot || document.body || document, links, maxLinks);
      return { mode: 'links', title: document.title || '', url: location.href, count: links.length, links };
    }

    if (mode === 'markdown' || mode === 'article') {
      const mainRoot = pickMainRoot();
      const skipTags = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'SVG', 'CANVAS', 'IFRAME', 'AUDIO', 'VIDEO', 'NAV', 'FOOTER', 'ASIDE', 'BUTTON', 'FORM']);
      const skipNoiseRe = /(^|\s)(ad|ads|advert|cookie-banner|newsletter|sidebar|breadcrumb|share-buttons|social-share|related-posts|comment-form)(\s|$)/i;
      const parts = [];
      let charCount = 0;

      const isHiddenNode = (n) => {
        if (!n || n.nodeType !== 1) return false;
        if (n.hidden || n.getAttribute('aria-hidden') === 'true') return true;
        if (n.style && n.style.display === 'none') return true;
        if (typeof n.checkVisibility === 'function') {
          try { return !n.checkVisibility({ checkOpacity: true, checkVisibilityCSS: true }); } catch (_) {}
        }
        return false;
      };

      const renderInline = (node) => {
        if (!node) return '';
        if (node.nodeType === 3) return (node.nodeValue || '').replace(/\s+/g, ' ');
        if (node.nodeType !== 1 || isHiddenNode(node)) return '';
        const tg = node.tagName;
        if (skipTags.has(tg)) return '';
        if (tg === 'BR') return '\n';
        if (tg === 'CODE') {
          const t = (node.textContent || '').trim();
          return t ? ('`' + t + '`') : '';
        }
        if (tg === 'A') {
          const label = fastText(node, 140);
          const href = node.href || '';
          if (!label) return '';
          if (mode === 'markdown' && href && /^https?:\/\//i.test(href)) return '[' + label.slice(0, 120) + '](' + href + ')';
          return label;
        }
        if (tg === 'IMG') {
          const alt = (node.getAttribute('alt') || '').trim();
          return alt ? ('[img: ' + alt.slice(0, 80) + ']') : '';
        }
        let acc = '';
        for (const c of node.childNodes) acc += renderInline(c);
        if (tg === 'STRONG' || tg === 'B') return acc.trim() ? ('**' + acc.trim() + '**') : '';
        if (tg === 'EM' || tg === 'I') return acc.trim() ? ('*' + acc.trim() + '*') : '';
        return acc;
      };

      const pushLine = (s) => {
        const t = s.trim();
        if (!t || charCount >= maxChars) return;
        parts.push(t);
        charCount += t.length + 2;
      };

      const walkMd = (node, depth) => {
        if (!node || depth > 40 || charCount >= maxChars) return;
        if (node.nodeType === 3) {
          const t = (node.nodeValue || '').replace(/\s+/g, ' ').trim();
          if (t) pushLine(t);
          return;
        }
        if (node.nodeType !== 1 || isHiddenNode(node)) return;
        const tg = node.tagName;
        if (skipTags.has(tg)) return;
        if (!explicitRoot) {
          const rAttr = (node.getAttribute('role') || '').toLowerCase();
          if (rAttr === 'navigation' || rAttr === 'banner' || rAttr === 'contentinfo' || rAttr === 'complementary') return;
          const cls = (node.id || '') + ' ' + (typeof node.className === 'string' ? node.className : '');
          if (cls.length > 2 && skipNoiseRe.test(cls)) return;
        }
        if (/^H[1-6]$/.test(tg)) {
          const lvl = parseInt(tg[1], 10);
          const txt = fastText(node, 200);
          if (txt) pushLine((mode === 'markdown' ? '#'.repeat(lvl) + ' ' : '') + txt);
          return;
        }
        if (tg === 'PRE') {
          const code = (node.textContent || '').trim().slice(0, 4000);
          if (code) pushLine(mode === 'markdown' ? ('```\n' + code + '\n```') : code);
          return;
        }
        if (tg === 'TABLE') {
          const md = tableToMd(node);
          if (md) pushLine(md);
          return;
        }
        if (tg === 'BLOCKQUOTE') {
          const txt = renderInline(node).trim();
          if (txt) pushLine((mode === 'markdown' ? '> ' : '') + txt);
          return;
        }
        if (tg === 'LI') {
          const txt = renderInline(node).replace(/\s+/g, ' ').trim();
          if (txt) pushLine((mode === 'markdown' ? '- ' : '• ') + txt);
          return;
        }
        if (tg === 'P') {
          const txt = renderInline(node).replace(/\s+/g, ' ').trim();
          if (txt) pushLine(txt);
          return;
        }
        for (const child of node.childNodes) walkMd(child, depth + 1);
      };

      walkMd(mainRoot, 0);
      const distilled = parts.join('\n\n').slice(0, maxChars);
      const fallbackText = distilled.length >= 40 ? distilled : ((mainRoot ? mainRoot.innerText : '') || '').replace(/\n{3,}/g, '\n\n').trim().slice(0, maxChars);
      return {
        mode,
        title: document.title || '',
        url: location.href,
        markdown: fallbackText,
        truncated: charCount >= maxChars,
        html: includeHtml ? (mainRoot ? mainRoot.outerHTML.slice(0, 60000) : null) : null,
      };
    }

    const root = explicitRoot || document.body;
    const links = [];
    collectLinks(root || document, links, maxLinks);
    const frameTexts = [];
    if (!opts.selector) {
      const iframes = document.querySelectorAll('iframe, frame');
      for (let i = 0; i < iframes.length; i++) {
        let cd = null;
        try { cd = iframes[i].contentDocument; } catch (_) {}
        if (!cd || !cd.body) continue;
        const t = (cd.body.innerText || '').trim();
        if (t) frameTexts.push(t);
        collectLinks(cd.body, links, maxLinks);
      }
    }
    const baseText = (root ? root.innerText : '') || '';
    const fullText = frameTexts.length > 0 ? (baseText + '\n\n' + frameTexts.join('\n\n')).trim() : baseText;
    return {
      mode: 'raw',
      title: document.title || '',
      url: location.href,
      text: fullText.slice(0, maxChars),
      truncated: fullText.length > maxChars,
      links,
      html: includeHtml ? (root ? root.outerHTML : document.documentElement.outerHTML) : null,
    };
  };

  // ------------------------------------------------ Zero-Polling Event-Driven Wait & Smart Settle ----
  const opWait = (opts) => new Promise((resolve) => {
    const sel = opts.waitForSelector || null;
    const selGone = opts.waitForSelectorGone || null;
    const txt = opts.waitForText || null;
    const txtGone = opts.waitForTextGone || null;
    const u = opts.waitForUrl || null;
    const timeoutMs = Math.max(200, Math.min(opts.timeoutMs || 10000, 30000));

    const checkNow = () => {
      if (u && !location.href.includes(u)) return false;
      if (sel && !findBySelector(sel)?.el) return false;
      if (selGone) {
        const hit = findBySelector(selGone)?.el;
        if (hit && isVisible(hit, hit.getBoundingClientRect(), null)) return false;
      }
      if (txt || txtGone) {
        const pageTxt = (document.body ? document.body.textContent : '') || '';
        const hasTxt = (needle) => {
          if (pageTxt.includes(needle)) return true;
          const iframes = document.querySelectorAll('iframe, frame');
          for (let i = 0; i < iframes.length; i++) {
            try {
              const cd = iframes[i].contentDocument;
              if (cd && cd.body && (cd.body.textContent || '').includes(needle)) return true;
            } catch (_) {}
          }
          return false;
        };
        if (txt && !hasTxt(txt)) return false;
        if (txtGone && hasTxt(txtGone)) return false;
      }
      return true;
    };

    if (checkNow()) {
      resolve({ matched: true, url: location.href, title: document.title || '' });
      return;
    }

    let finished = false;
    let debounceTimer = null;
    let urlInterval = null;
    const finish = (matched) => {
      if (finished) return;
      finished = true;
      try { obs.disconnect(); } catch (_) {}
      if (debounceTimer) clearTimeout(debounceTimer);
      if (urlInterval) clearInterval(urlInterval);
      clearTimeout(hardTimer);
      resolve({ matched, url: location.href, title: document.title || '' });
    };

    const scheduleCheck = () => {
      if (finished || debounceTimer) return;
      debounceTimer = setTimeout(() => {
        debounceTimer = null;
        if (!finished && checkNow()) finish(true);
      }, 24);
    };

    const obs = new MutationObserver(scheduleCheck);
    try {
      obs.observe(document.documentElement || document, { childList: true, subtree: true, attributes: Boolean(sel || selGone), characterData: Boolean(txt || txtGone) });
    } catch (_) {}
    if (u) {
      urlInterval = setInterval(() => { if (!finished && checkNow()) finish(true); }, 100);
    }
    const hardTimer = setTimeout(() => finish(checkNow()), timeoutMs);
  });

  const opSmartSettle = (opts) => new Promise((resolve) => {
    const maxMs = Math.max(40, Math.min(opts.maxSettleMs || 300, 1500));
    const quietMs = Math.max(32, Math.min(opts.quietMs || 75, 400));
    const start = performance.now();
    let lastActivity = start;
    let finished = false;
    const styled = new WeakMap();

    const done = () => {
      if (finished) return;
      finished = true;
      try { obs.disconnect(); } catch (_) {}
      try { window.removeEventListener('scroll', onScroll, true); } catch (_) {}
      resolve({ settled: true, elapsedMs: Math.round(performance.now() - start) });
    };
    const onScroll = () => { lastActivity = performance.now(); };
    try { window.addEventListener('scroll', onScroll, { capture: true, passive: true }); } catch (_) {}
    const obs = new MutationObserver((records) => {
      const now = performance.now();
      for (const r of records) {
        if (r.attributeName && r.oldValue === r.target.getAttributeNS(r.attributeNamespace, r.attributeName)) continue;
        if (r.attributeName === 'style') {
          if (now - (styled.get(r.target) || -1e9) > 200) {
            lastActivity = now;
            styled.set(r.target, now);
          }
        } else {
          lastActivity = now;
        }
      }
    });
    try {
      obs.observe(document.documentElement || document, { subtree: true, childList: true, attributes: true, attributeOldValue: true });
    } catch (_) {}
    let ticks = 0;
    let stepSeq = 0;
    const scheduleStep = () => {
      if (finished) return;
      const mySeq = ++stepSeq;
      let fired = false;
      const run = () => {
        if (fired || finished || mySeq !== stepSeq) return;
        fired = true;
        step();
      };
      const t = setTimeout(run, 34);
      if (typeof requestAnimationFrame === 'function') {
        try {
          requestAnimationFrame(() => { clearTimeout(t); run(); });
        } catch (_) {}
      }
    };
    const step = () => {
      if (finished) return;
      ticks++;
      const now = performance.now();
      if (now - start >= maxMs || (ticks >= 2 && now - lastActivity >= quietMs)) {
        done();
        return;
      }
      scheduleStep();
    };
    scheduleStep();
    setTimeout(done, maxMs + 40);
  });

  // ------------------------------------------------ Storage / State / Helpers ----
  const opStorage = (opts) => {
    const st = opts.storageType === 'session' ? window.sessionStorage : window.localStorage;
    const name = opts.storageType === 'session' ? 'sessionStorage' : 'localStorage';
    if (!st) return { ok: false, error: name + ' unavailable on current origin' };
    const op = opts.op || 'get';
    if (op === 'clear') st.clear();
    else if (op === 'remove' && opts.key != null) st.removeItem(opts.key);
    else if (op === 'set') {
      if (opts.entries && typeof opts.entries === 'object') {
        for (const [k, v] of Object.entries(opts.entries)) st.setItem(k, String(v));
      }
      if (opts.key != null && opts.value != null) st.setItem(opts.key, String(opts.value));
    }
    if (op === 'get' && opts.key != null) {
      return { ok: true, origin: location.origin, storageType: name, key: opts.key, value: st.getItem(opts.key) };
    }
    const dump = {};
    for (let i = 0; i < st.length; i++) {
      const k = st.key(i);
      if (k !== null) dump[k] = st.getItem(k);
    }
    return { ok: true, origin: location.origin, storageType: name, count: Object.keys(dump).length, entries: dump };
  };

  const opStateExport = () => {
    const read = (st) => {
      const out = {};
      if (!st) return out;
      for (let i = 0; i < st.length; i++) {
        const k = st.key(i);
        if (k !== null) out[k] = st.getItem(k);
      }
      return out;
    };
    return {
      url: location.href,
      origin: location.origin,
      localStorage: read(window.localStorage),
      sessionStorage: read(window.sessionStorage),
    };
  };

  const opStateImport = (opts) => {
    let lsCount = 0;
    let ssCount = 0;
    if (opts.localStorage && window.localStorage) {
      for (const [k, v] of Object.entries(opts.localStorage)) { localStorage.setItem(k, String(v)); lsCount++; }
    }
    if (opts.sessionStorage && window.sessionStorage) {
      for (const [k, v] of Object.entries(opts.sessionStorage)) { sessionStorage.setItem(k, String(v)); ssCount++; }
    }
    return { imported: true, localStorageCount: lsCount, sessionStorageCount: ssCount };
  };

  const opSelectContentEditable = (opts) => {
    const res = resolveTarget(opts);
    const el = res.el;
    if (!el || !el.isContentEditable) return { ok: false };
    const elDoc = el.ownerDocument || document;
    const elWin = elDoc.defaultView || window;
    const sel = elWin.getSelection ? elWin.getSelection() : null;
    if (sel && elDoc.createRange) {
      const r = elDoc.createRange();
      r.selectNodeContents(el);
      if (opts.clear === false) r.collapse(false);
      sel.removeAllRanges();
      sel.addRange(r);
    }
    return { ok: true };
  };

  const opReadEditableValue = (opts) => {
    const res = resolveTarget(opts);
    const el = res.el;
    const v = el ? (el.innerText || el.textContent || el.value || '') : '';
    return { valueLength: v.length, value: v.slice(0, 120) };
  };

  const opScrollToY = (opts) => {
    window.scrollTo({ left: 0, top: opts.y || 0, behavior: 'instant' });
    return { scrollY: Math.round(window.scrollY || 0) };
  };

  let uploadRestoreFn = null;
  const opPrepUploadTarget = (opts) => {
    if (uploadRestoreFn) { try { uploadRestoreFn(); } catch (_) {} uploadRestoreFn = null; }
    const res = resolveTarget(opts);
    const el = res.el;
    if (!el) return { triggered: false, reason: res.reason, hint: res.hint };
    const elDoc = el.ownerDocument || document;
    const elWin = elDoc.defaultView || window;
    const isFileInput = (n) => Boolean(n && n.tagName === 'INPUT' && (n.type || '').toLowerCase() === 'file');
    const innerFile = isFileInput(el) ? el : (el.querySelector ? el.querySelector('input[type="file"]') : null);
    const forcePin = Boolean(opts.forcePinInnerInput);
    const target = (forcePin && innerFile) ? innerFile : el;
    if (typeof target.scrollIntoView === 'function') {
      target.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
    }
    const r = target.getBoundingClientRect();
    const cs = elWin.getComputedStyle(target);
    const hidden = !r || r.width < 2 || r.height < 2 || cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity || '1') <= 0.01;
    let hitX = res.ox + (r ? r.left + r.width * 0.5 : 0);
    let hitY = res.oy + (r ? r.top + r.height * 0.5 : 0);
    const pinTarget = (hidden || forcePin) ? (innerFile || target) : null;
    if (pinTarget && isFileInput(pinTarget)) {
      const prevCss = pinTarget.style.cssText;
      const hiddenAncs = [];
      for (let a = pinTarget.parentElement; a && a !== elDoc.documentElement; a = a.parentElement) {
        if (elWin.getComputedStyle(a).display === 'none') {
          hiddenAncs.push([a, a.style.display]);
          a.style.setProperty('display', 'block', 'important');
        }
      }
      pinTarget.style.cssText = prevCss + ';position:fixed!important;left:16px!important;top:16px!important;width:48px!important;height:48px!important;opacity:0.01!important;display:block!important;visibility:visible!important;pointer-events:auto!important;z-index:2147483647!important;';
      uploadRestoreFn = () => {
        try { pinTarget.style.cssText = prevCss; } catch (_) {}
        for (const [a, d] of hiddenAncs) { try { a.style.display = d; } catch (_) {} }
        uploadRestoreFn = null;
      };
      hitX = res.ox + 40;
      hitY = res.oy + 40;
    }
    const vvp = window.visualViewport;
    return {
      triggered: true,
      topX: hitX,
      topY: hitY,
      vw: window.innerWidth || document.documentElement.clientWidth || 1280,
      vh: window.innerHeight || document.documentElement.clientHeight || 800,
      vpOffsetX: vvp ? (vvp.offsetLeft || 0) : 0,
      vpOffsetY: vvp ? (vvp.offsetTop || 0) : 0,
      vpScale: vvp ? (vvp.scale || 1) : 1,
      canRetryInnerFile: Boolean(innerFile) && !forcePin && !(pinTarget && isFileInput(pinTarget)),
      tagName: target.tagName || '',
      rebound: res.rebound,
      frame: res.frame || '',
    };
  };

  const opRestoreUploadTarget = () => {
    if (uploadRestoreFn) { try { uploadRestoreFn(); } catch (_) {} uploadRestoreFn = null; }
    return { ok: true };
  };

  // ------------------------------------------------ Command Dispatcher ----
  const syncHandlers = {
    meta: opMeta,
    snapshot: opSnapshot,
    clearSom: () => { document.getElementById('__pi_som_overlay')?.remove(); return { ok: true }; },
    checkNativeHit: () => ({ hit: nativeHitFlag }),
    probePoint: opProbePoint,
    clickAtPoint: opClickAtPoint,
    hover: opHover,
    check: opCheck,
    select: opSelect,
    fillForm: opFillForm,
    prepNativeKey: opPrepNativeKey,
    pressKey: opPressKey,
    scroll: opScroll,
    extract: opExtract,
    storage: opStorage,
    stateExport: opStateExport,
    stateImport: opStateImport,
    selectContentEditable: opSelectContentEditable,
    readEditableValue: opReadEditableValue,
    scrollToY: opScrollToY,
    prepUploadTarget: opPrepUploadTarget,
    restoreUploadTarget: opRestoreUploadTarget,
    triggerUpload: (opts) => {
      const res = resolveTarget(opts);
      const el = res.el;
      if (!el) return { ok: false, reason: res.reason, hint: res.hint };
      if (typeof el.click === 'function') el.click();
      return { ok: true, tagName: el.tagName || '' };
    },
    fetchBlob: (opts) => {
      streamBlobBinary(opts.url || '', opts.filename || '', opts.mimeType || '', true);
      return { ok: true };
    },
    streamFetch: (opts) => {
      streamFetchBinary(opts.url || '', opts.filename || '', opts.transferId || '', opts.recordId || '');
      return { ok: true };
    },
    cancelBlob: (opts) => {
      if (opts.transferId) {
        cancelledBinary.add(String(opts.transferId));
        dispatchMainCmd({ cmd: 'cancel_blob', transferId: String(opts.transferId) });
      }
      return { ok: true };
    },
  };

  const asyncHandlers = {
    click: opClick,
    type: opType,
    drag: opDrag,
    wait: opWait,
    smartSettle: opSmartSettle,
  };

  const asyncSlots = Object.create(null);
  const agent = {
    __v: 3,
    exec(op, args) {
      try {
        const fn = syncHandlers[op];
        if (!fn) return JSON.stringify({ error: 'Unknown sync op: ' + op });
        return JSON.stringify(fn(args || {}));
      } catch (e) {
        return JSON.stringify({ error: String(e && e.message ? e.message : e) });
      }
    },
    execAsync(token, op, args) {
      const fn = asyncHandlers[op] || syncHandlers[op];
      if (!fn) {
        postBridge({ token, payload: JSON.stringify({ error: 'Unknown async op: ' + op }) });
        return '__pi_async_pending__';
      }
      Promise.resolve().then(() => fn(args || {})).then(
        (res) => postBridge({ token, payload: JSON.stringify(res === undefined ? null : res) }),
        (err) => postBridge({ token, payload: JSON.stringify({ error: String(err && err.message ? err.message : err) }) }),
      );
      return '__pi_async_pending__';
    },
    execAsyncSlot(token, op, args) {
      const fn = asyncHandlers[op] || syncHandlers[op];
      if (!fn) {
        asyncSlots[token] = JSON.stringify({ error: 'Unknown async op: ' + op });
        return '__pi_slot_started__';
      }
      asyncSlots[token] = null;
      Promise.resolve().then(() => fn(args || {})).then(
        (res) => { asyncSlots[token] = JSON.stringify(res === undefined ? null : res); },
        (err) => { asyncSlots[token] = JSON.stringify({ error: String(err && err.message ? err.message : err) }); },
      );
      return '__pi_slot_started__';
    },
    pollAsyncSlot(token) {
      if (!(token in asyncSlots)) return '__pi_slot_missing__';
      const val = asyncSlots[token];
      if (val === null) return '__pi_slot_pending__';
      delete asyncSlots[token];
      return val;
    },
  };

  try {
    Object.defineProperty(globalThis, '__piAgent', { value: agent, configurable: true, enumerable: false, writable: false });
  } catch (_) {
    globalThis.__piAgent = agent;
  }

  sendWorldReady();
})(__PI_AGENT_CFG);
