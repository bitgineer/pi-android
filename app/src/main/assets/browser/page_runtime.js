/**
 * Pi Android Browser — Main-World Document-Start Runtime (`page_runtime.js`).
 *
 * Prepended at runtime with `const __PI_CFG = {...};` and executed once per document via
 * `WebViewCompat.addDocumentStartJavaScript`.
 *
 * Design invariants:
 *  - When `eventChannel` is set (Android WebView `JavaScriptExecutionWorld` active), this script
 *    leaves ZERO `window.__pi*` globals on page `window`! All telemetry/download events cross into
 *    the isolated world via a per-session random `CustomEvent` channel, and native commands arrive
 *    via `eventChannel + '_cmd'`.
 *  - Every patched browser API (`permissions.query`, `fetch`, `XMLHttpRequest.prototype.open/send`,
 *    `URL.createObjectURL/revokeObjectURL`, `HTMLAnchorElement.prototype.click`) is wrapped with
 *    `Function.prototype.toString` native-string masking so anti-bot probes see `[native code]`.
 *  - Zero `eval()` / `new Function()` (100% strict CSP compliant).
 */
((cfg) => {
  'use strict';
  // Guard key is independent from eventChannel so page scripts inspecting document keys cannot discover EVENT_CH.
  const guardKey = cfg.guardKey
    ? String(cfg.guardKey)
    : (cfg.eventChannel ? ('__g_' + Math.random().toString(36).slice(2) + Date.now().toString(36)) : '__piRuntimeInstalled');
  const guardHost = cfg.eventChannel ? document : window;
  if (guardHost[guardKey]) return;
  try {
    Object.defineProperty(guardHost, guardKey, { value: true, configurable: true, enumerable: false });
  } catch (_) {
    guardHost[guardKey] = true;
  }

  const SECRET = String(cfg.secret || '');
  const BRIDGE = String(cfg.bridgeName || '__piBrowserMsg');
  const EVENT_CH = cfg.eventChannel ? String(cfg.eventChannel) : '';
  const CMD_CH = EVENT_CH ? (EVENT_CH + '_cmd') : '';
  const BINARY = Boolean(cfg.binary) && !EVENT_CH;
  const STEALTH = Boolean(cfg.stealth);
  const DESKTOP = cfg.desktop !== false;

  // Snapshot native primitives at document_start before page scripts can monkey-patch them.
  const OrigCustomEvent = typeof CustomEvent === 'function' ? CustomEvent : null;
  const origDocDispatch = typeof Document !== 'undefined' && Document.prototype && typeof Document.prototype.dispatchEvent === 'function'
    ? Document.prototype.dispatchEvent
    : (document && typeof document.dispatchEvent === 'function' ? document.dispatchEvent : null);
  const origJsonStringify = JSON.stringify;

  // Mask patched functions so Function.prototype.toString.call(fn) returns native stub.
  const nativeToStringMap = new WeakMap();
  try {
    const origFnToString = Function.prototype.toString;
    const maskedToString = function toString() {
      if (nativeToStringMap.has(this)) return nativeToStringMap.get(this);
      return origFnToString.call(this);
    };
    nativeToStringMap.set(maskedToString, 'function toString() { [native code] }');
    Object.defineProperty(Function.prototype, 'toString', {
      value: maskedToString,
      configurable: true,
      writable: true,
    });
  } catch (_) {}

  const maskNative = (fn, name) => {
    if (typeof fn === 'function') {
      nativeToStringMap.set(fn, 'function ' + (name || '') + '() { [native code] }');
    }
    return fn;
  };

  const post = (obj) => {
    try {
      const payload = origJsonStringify(Object.assign({ secret: SECRET }, obj));
      if (EVENT_CH && OrigCustomEvent && origDocDispatch) {
        origDocDispatch.call(document, new OrigCustomEvent(EVENT_CH, { detail: payload }));
      } else if (EVENT_CH) {
        document.dispatchEvent(new CustomEvent(EVENT_CH, { detail: payload }));
      } else {
        const b = window[BRIDGE];
        if (b && typeof b.postMessage === 'function') b.postMessage(payload);
      }
    } catch (_) {}
  };

  const postBinaryChunk = (transferId, seq, bytes) => {
    if (!BINARY) return false;
    try {
      const b = window[BRIDGE];
      if (!b || typeof b.postMessage !== 'function' || typeof TextEncoder === 'undefined') return false;
      const enc = new TextEncoder();
      const secB = enc.encode(SECRET);
      const tidB = enc.encode(transferId);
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

  /*__PI_STEALTH_START__*/
  // ------------------------------------------------ Hardened Stealth Patches ----
  if (STEALTH) {
    const platformStr = DESKTOP ? 'Linux x86_64' : 'Linux armv8l';
    const maxTouch = DESKTOP ? 0 : 5;
    const navProto = (typeof Navigator !== 'undefined' && Navigator.prototype)
      ? Navigator.prototype
      : Object.getPrototypeOf(navigator);
    const defineNavGetter = (prop, getter) => {
      const desc = { get: maskNative(getter, 'get ' + prop), configurable: true, enumerable: true };
      try {
        if (navProto) {
          Object.defineProperty(navProto, prop, desc);
          return;
        }
      } catch (_) {}
      try {
        Object.defineProperty(navigator, prop, desc);
      } catch (_) {}
    };
    defineNavGetter('webdriver', () => undefined);
    try {
      if (!window.chrome) {
        Object.defineProperty(window, 'chrome', {
          value: {
            runtime: {},
            app: { isInstalled: false },
            loadTimes: maskNative(() => ({}), 'loadTimes'),
            csi: maskNative(() => ({}), 'csi'),
          },
          configurable: true,
          writable: true,
        });
      }
    } catch (_) {}
    try {
      if (!navigator.languages || navigator.languages.length === 0) {
        defineNavGetter('languages', () => ['zh-CN', 'zh', 'en-US', 'en']);
      }
    } catch (_) {}
    defineNavGetter('platform', () => platformStr);
    defineNavGetter('maxTouchPoints', () => maxTouch);
    try {
      if (!navigator.hardwareConcurrency || navigator.hardwareConcurrency < 2) {
        defineNavGetter('hardwareConcurrency', () => 8);
      }
    } catch (_) {}
    try {
      if (!('deviceMemory' in navigator) || !navigator.deviceMemory) {
        defineNavGetter('deviceMemory', () => 8);
      }
    } catch (_) {}
    try {
      if (DESKTOP && (!navigator.plugins || navigator.plugins.length === 0)) {
        const pluginProto = typeof PluginArray !== 'undefined' ? PluginArray.prototype : Array.prototype;
        const fakePlugins = Object.create(pluginProto);
        const defs = [
          { name: 'PDF Viewer', filename: 'internal-pdf-viewer', description: 'Portable Document Format' },
          { name: 'Chrome PDF Viewer', filename: 'internal-pdf-viewer', description: 'Portable Document Format' },
          { name: 'Chromium PDF Viewer', filename: 'internal-pdf-viewer', description: 'Portable Document Format' },
        ];
        defs.forEach((d, idx) => {
          Object.defineProperty(fakePlugins, idx, { value: d, enumerable: true });
        });
        Object.defineProperty(fakePlugins, 'length', { value: defs.length });
        Object.defineProperty(fakePlugins, 'item', { value: maskNative((i) => defs[i] || null, 'item') });
        Object.defineProperty(fakePlugins, 'namedItem', { value: maskNative((n) => defs.find((d) => d.name === n) || null, 'namedItem') });
        if (typeof Symbol !== 'undefined' && Symbol.iterator) {
          Object.defineProperty(fakePlugins, Symbol.iterator, {
            value: maskNative(function values() {
              let idx = 0;
              return {
                next: () => (idx < defs.length ? { value: defs[idx++], done: false } : { value: undefined, done: true }),
              };
            }, 'values'),
          });
        }
        defineNavGetter('plugins', () => fakePlugins);
      }
    } catch (_) {}
    try {
      if (!window.outerWidth && window.innerWidth) {
        Object.defineProperty(window, 'outerWidth', { get: maskNative(() => window.innerWidth, 'get outerWidth'), configurable: true });
      }
      if (!window.outerHeight && window.innerHeight) {
        Object.defineProperty(window, 'outerHeight', { get: maskNative(() => window.innerHeight, 'get outerHeight'), configurable: true });
      }
    } catch (_) {}
    try {
      if (navigator.permissions && typeof navigator.permissions.query === 'function') {
        const origPerm = navigator.permissions.query.bind(navigator.permissions);
        navigator.permissions.query = maskNative(function query(params) {
          if (params && params.name === 'notifications') {
            const st = (typeof Notification !== 'undefined' && Notification.permission) ? Notification.permission : 'default';
            return Promise.resolve({ state: st === 'default' ? 'prompt' : st });
          }
          return origPerm(params);
        }, 'query');
      }
    } catch (_) {}
  }
  /*__PI_STEALTH_END__*/

  // ------------------------------------ Lean 2-Stage Fetch / XHR Telemetry ----
  const MAX_CAPTURE_BODY = 65536;
  const MAX_CLONE_CONTENT_LEN = 262144;
  const MAX_REQ_BODY = 4096;
  const STREAM_CHUNK = 512 * 1024;
  const origFetchBound = typeof window.fetch === 'function' ? window.fetch.bind(window) : null;

  const isTextLike = (ct) => {
    const c = String(ct || '').toLowerCase();
    return c.includes('json') || c.includes('text/') || c.includes('xml') || c.includes('javascript') || c.includes('x-www-form-urlencoded') || c.includes('graphql');
  };
  const redactHeaders = (pairs) => {
    const out = {};
    let n = 0;
    for (const [k, v] of pairs) {
      if (n >= 24) break;
      const lk = String(k || '').toLowerCase();
      if (!lk) continue;
      out[k] = (lk === 'set-cookie' || lk === 'authorization' || lk === 'cookie' || lk === 'proxy-authorization' || lk === 'x-api-key')
        ? '<redacted>'
        : String(v || '').slice(0, 240);
      n++;
    }
    return out;
  };
  const parseRawHeaders = (raw) => {
    const pairs = [];
    if (!raw) return pairs;
    const lines = String(raw).split(/\r?\n/);
    for (const line of lines) {
      const idx = line.indexOf(':');
      if (idx > 0) pairs.push([line.slice(0, idx).trim(), line.slice(idx + 1).trim()]);
    }
    return pairs;
  };
  const previewReqBody = (body) => {
    try {
      if (body == null) return '';
      if (typeof body === 'string') return body.slice(0, MAX_REQ_BODY);
      if (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams) return body.toString().slice(0, MAX_REQ_BODY);
      if (typeof FormData !== 'undefined' && body instanceof FormData) {
        const parts = [];
        for (const [k, v] of body.entries()) {
          parts.push(k + '=' + (typeof v === 'string' ? v.slice(0, 120) : ('<file:' + (v && v.name ? v.name : 'blob') + '>')));
          if (parts.length >= 24) break;
        }
        return parts.join('&').slice(0, MAX_REQ_BODY);
      }
      if (typeof Blob !== 'undefined' && body instanceof Blob) return '<Blob ' + body.size + ' bytes>';
      if (body instanceof ArrayBuffer || ArrayBuffer.isView(body)) return '<Binary ' + body.byteLength + ' bytes>';
      return String(body).slice(0, MAX_REQ_BODY);
    } catch (_) { return ''; }
  };

  try {
    const origFetch = window.fetch;
    if (typeof origFetch === 'function') {
      window.fetch = maskNative(function fetch(input, init) {
        const start = Date.now();
        const reqUrl = typeof input === 'string' ? input : (input && input.url ? input.url : String(input || ''));
        const method = String((init && init.method) || (input && input.method) || 'GET').toUpperCase();
        const reqBody = previewReqBody(init && init.body);
        return origFetch.apply(this, arguments).then((resp) => {
          try {
            const ct = resp.headers ? (resp.headers.get('content-type') || '') : '';
            const clRaw = resp.headers ? resp.headers.get('content-length') : null;
            const cl = clRaw ? parseInt(clRaw, 10) : 0;
            const hdrs = resp.headers ? redactHeaders(resp.headers.entries()) : {};
            const emit = (fullBody, trunc) => post({
              kind: 'net_resp',
              transport: 'fetch',
              url: resp.url || reqUrl,
              method,
              status: resp.status,
              statusText: resp.statusText || '',
              contentType: ct.slice(0, 120),
              durationMs: Math.max(0, Date.now() - start),
              responseHeaders: hdrs,
              requestBody: reqBody,
              body: fullBody || '',
              bodyTruncated: Boolean(trunc),
              bodyPreview: (fullBody || '').slice(0, 4096),
            });
            if (isTextLike(ct) && resp.clone && (!Number.isFinite(cl) || cl <= MAX_CLONE_CONTENT_LEN)) {
              resp.clone().text().then((t) => {
                const s = String(t || '');
                emit(s.slice(0, MAX_CAPTURE_BODY), s.length > MAX_CAPTURE_BODY);
              }).catch(() => emit('', false));
            } else {
              emit('', cl > MAX_CLONE_CONTENT_LEN);
            }
          } catch (_) {}
          return resp;
        }, (err) => {
          try {
            post({
              kind: 'net_resp',
              transport: 'fetch',
              url: reqUrl,
              method,
              status: 0,
              requestBody: reqBody,
              error: String(err && err.message ? err.message : err).slice(0, 200),
              durationMs: Math.max(0, Date.now() - start),
            });
          } catch (_) {}
          throw err;
        });
      }, 'fetch');
    }
  } catch (_) {}

  try {
    const origOpen = XMLHttpRequest.prototype.open;
    const origSend = XMLHttpRequest.prototype.send;
    const xhrMeta = new WeakMap();
    XMLHttpRequest.prototype.open = maskNative(function open(method, url) {
      xhrMeta.set(this, { method: String(method || 'GET').toUpperCase(), url: String(url || '') });
      return origOpen.apply(this, arguments);
    }, 'open');
    XMLHttpRequest.prototype.send = maskNative(function send(body) {
      const start = Date.now();
      const reqBody = previewReqBody(body);
      const meta = xhrMeta.get(this) || { method: 'GET', url: '' };
      this.addEventListener('loadend', () => {
        try {
          const ct = this.getResponseHeader ? (this.getResponseHeader('content-type') || '') : '';
          const hdrs = this.getAllResponseHeaders ? redactHeaders(parseRawHeaders(this.getAllResponseHeaders())) : {};
          let fullBody = '';
          let trunc = false;
          if (isTextLike(ct) && (this.responseType === '' || this.responseType === 'text')) {
            const rawText = String(this.responseText || '');
            trunc = rawText.length > MAX_CAPTURE_BODY;
            fullBody = rawText.slice(0, MAX_CAPTURE_BODY);
          }
          post({
            kind: 'net_resp',
            transport: 'xhr',
            url: this.responseURL || meta.url || '',
            method: meta.method || 'GET',
            status: this.status || 0,
            statusText: this.statusText || '',
            contentType: ct.slice(0, 120),
            durationMs: Math.max(0, Date.now() - start),
            responseHeaders: hdrs,
            requestBody: reqBody,
            body: fullBody,
            bodyTruncated: trunc,
            bodyPreview: fullBody.slice(0, 4096),
          });
        } catch (_) {}
      }, { once: true });
      return origSend.apply(this, arguments);
    }, 'send');
  } catch (_) {}

  // ---------------------------- Blob Retention + Streaming Download Hooks ----
  const blobCache = new Map();
  const cancelledTransfers = new Set();
  try {
    const origCreate = URL.createObjectURL;
    const origRevoke = URL.revokeObjectURL;
    if (typeof origCreate === 'function') {
      URL.createObjectURL = maskNative(function createObjectURL(obj) {
        const u = origCreate.apply(this, arguments);
        try {
          if (u && obj && typeof Blob !== 'undefined' && obj instanceof Blob) {
            if (blobCache.size >= 32) {
              const oldest = blobCache.keys().next().value;
              if (oldest) blobCache.delete(oldest);
            }
            blobCache.set(u, obj);
          }
        } catch (_) {}
        return u;
      }, 'createObjectURL');
    }
    if (typeof origRevoke === 'function') {
      URL.revokeObjectURL = maskNative(function revokeObjectURL(u) {
        try {
          if (blobCache.has(u)) {
            setTimeout(() => {
              blobCache.delete(u);
              try { origRevoke.call(URL, u); } catch (_) {}
            }, 15000);
            return;
          }
        } catch (_) {}
        return origRevoke.apply(this, arguments);
      }, 'revokeObjectURL');
    }
  } catch (_) {}

  const bytesToBase64 = (bytes) => {
    let bin = '';
    const step = 0x8000;
    for (let i = 0; i < bytes.length; i += step) {
      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
    }
    return btoa(bin);
  };
  const yieldTick = () => new Promise((r) => setTimeout(r, 0));

  const streamBlobChunks = async (blob, meta) => {
    const transferId = meta.transferId || ('tr_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 7));
    post({
      kind: 'blob_start',
      transferId,
      recordId: meta.recordId || '',
      url: meta.url || 'blob:',
      filename: meta.filename || '',
      mimeType: meta.mimeType || blob.type || 'application/octet-stream',
      totalBytes: typeof blob.size === 'number' ? blob.size : -1,
    });
    let offset = 0;
    let seq = 0;
    while (offset < blob.size) {
      if (cancelledTransfers.has(transferId)) {
        cancelledTransfers.delete(transferId);
        return;
      }
      const slice = blob.slice(offset, offset + STREAM_CHUNK);
      const buf = await slice.arrayBuffer();
      if (cancelledTransfers.has(transferId)) {
        cancelledTransfers.delete(transferId);
        return;
      }
      const bytes = new Uint8Array(buf);
      if (!postBinaryChunk(transferId, seq, bytes)) {
        post({ kind: 'blob_chunk', transferId, seq, base64: bytesToBase64(bytes) });
      }
      offset += slice.size || STREAM_CHUNK;
      seq++;
      if (seq % 4 === 0) await yieldTick();
    }
    post({ kind: 'blob_end', transferId });
  };

  const cancelBlobTransfer = (transferId) => {
    if (transferId) cancelledTransfers.add(String(transferId));
  };

  const fetchBlobDownload = async (blobUrl, filename, mimeType) => {
    const transferId = 'tr_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 7);
    try {
      let blob = blobCache.get(blobUrl) || null;
      if (!blob) {
        const fn = origFetchBound || window.fetch;
        const resp = await fn(blobUrl);
        if (!resp.ok) throw new Error('HTTP ' + resp.status);
        blob = await resp.blob();
      }
      await streamBlobChunks(blob, { transferId, url: blobUrl, filename: filename || '', mimeType: mimeType || blob.type || '' });
    } catch (e) {
      post({ kind: 'blob_error', transferId, url: blobUrl, filename: filename || '', error: String(e && e.message ? e.message : e) });
    }
  };

  const streamFetchDownload = async (url, filename, transferId, recordId) => {
    const tid = transferId || ('tr_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 7));
    try {
      const fn = origFetchBound || window.fetch;
      const resp = await fn(url, { credentials: 'include' });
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
      if (resp.body && typeof resp.body.getReader === 'function') {
        post({
          kind: 'blob_start',
          transferId: tid,
          recordId: recordId || '',
          url,
          filename: resolvedName,
          mimeType: ct,
          totalBytes: Number.isFinite(totalBytes) ? totalBytes : -1,
        });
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
            post({ kind: 'blob_chunk', transferId: tid, seq, base64: bytesToBase64(merged) });
          }
          seq++;
        };
        while (true) {
          if (cancelledTransfers.has(tid)) {
            cancelledTransfers.delete(tid);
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
        post({ kind: 'blob_end', transferId: tid });
      } else {
        const blob = await resp.blob();
        await streamBlobChunks(blob, { transferId: tid, recordId: recordId || '', url, filename: resolvedName, mimeType: ct });
      }
    } catch (e) {
      post({ kind: 'blob_error', transferId: tid, recordId: recordId || '', url, filename: filename || '', error: String(e && e.message ? e.message : e) });
    }
  };

  // Expose zero globals in isolated-world mode; wire CustomEvent command listener instead.
  if (CMD_CH) {
    document.addEventListener(CMD_CH, (ev) => {
      try {
        const raw = ev && typeof ev.detail === 'string' ? ev.detail : '';
        if (!raw) return;
        const cmd = JSON.parse(raw);
        if (cmd.cmd === 'fetch_blob') fetchBlobDownload(cmd.url, cmd.filename, cmd.mimeType);
        else if (cmd.cmd === 'stream_fetch') streamFetchDownload(cmd.url, cmd.filename, cmd.transferId, cmd.recordId);
        else if (cmd.cmd === 'cancel_blob') cancelBlobTransfer(cmd.transferId);
      } catch (_) {}
    });
  } else {
    const defHidden = (name, val) => {
      try {
        Object.defineProperty(window, name, { value: val, configurable: true, writable: true, enumerable: false });
      } catch (_) {
        window[name] = val;
      }
    };
    defHidden('__piCancelBlobTransfer', cancelBlobTransfer);
    defHidden('__piFetchBlobDownload', fetchBlobDownload);
    defHidden('__piStreamFetchDownload', streamFetchDownload);
  }

  // Dual <a download> interception: both programmatic a.click() and user/DOM clicks.
  let lastAnchorKey = '';
  let lastAnchorTs = 0;
  const interceptAnchorDownload = (a, ev) => {
    if (!a || a.tagName !== 'A') return false;
    const rawHref = (a.getAttribute('href') || '').trim();
    if (!rawHref) return false;
    const hasDownload = a.hasAttribute('download');
    const dlName = (a.getAttribute('download') || '').trim();
    const isBlob = rawHref.startsWith('blob:');
    const isData = rawHref.startsWith('data:');
    const resolvedHref = a.href || rawHref;
    const isHttp = /^https?:\/\//i.test(resolvedHref);
    if (!isBlob && !(hasDownload && (isData || (isHttp && dlName.length > 0)))) return false;
    const key = resolvedHref + '|' + dlName;
    const now = Date.now();
    if (key === lastAnchorKey && now - lastAnchorTs < 400) {
      if (ev) ev.preventDefault();
      return true;
    }
    lastAnchorKey = key;
    lastAnchorTs = now;
    if (ev) ev.preventDefault();
    if (isBlob) {
      if (EVENT_CH) {
        // Ask isolated world to stream binary ArrayBuffer directly first; falls back to main-world blobCache if revoked.
        post({ kind: 'blob_intent', url: rawHref, filename: dlName });
      } else {
        fetchBlobDownload(rawHref, dlName, '');
      }
    } else if (isData) {
      post({ kind: 'data_download', url: rawHref, filename: dlName });
    } else if (isHttp) {
      post({ kind: 'http_download_intent', url: resolvedHref, filename: dlName });
    }
    return true;
  };

  try {
    const origAnchorClick = HTMLAnchorElement.prototype.click;
    if (typeof origAnchorClick === 'function') {
      HTMLAnchorElement.prototype.click = maskNative(function click() {
        try {
          if (interceptAnchorDownload(this, null)) return;
        } catch (_) {}
        return origAnchorClick.apply(this, arguments);
      }, 'click');
    }
  } catch (_) {}

  document.addEventListener('click', (ev) => {
    try {
      const a = ev.target && ev.target.closest ? ev.target.closest('a[download], a[href^="blob:"]') : null;
      if (a) interceptAnchorDownload(a, ev);
    } catch (_) {}
  }, true);
})(__PI_CFG);
