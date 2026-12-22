package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import app.pi.PiActivityTracker
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import android.widget.FrameLayout
import android.widget.ImageView
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/** DOM resolution, SoM snapshots, full-page/PixelCopy capture, cookies & CSP-safe JS eval for [HeadlessBrowserEngine]. */

/**
 * Dispatches a real native Android touch tap (`ACTION_DOWN` -> `ACTION_UP`) directly to
 * [BrowserSession.webView] mapped from CSS viewport coordinates `(vpX, vpY)`. Works across
 * cross-origin `<iframe>`s, WebGL canvases, and `isTrusted`-checked controls.
 */
internal fun HeadlessBrowserEngine.dispatchNativeWebViewTap(
    session: BrowserSession,
    vpX: Double,
    vpY: Double,
    viewportWidth: Double,
    viewportHeight: Double,
    vpOffsetX: Double = 0.0,
    vpOffsetY: Double = 0.0,
    vpScale: Double = 1.0,
) {
    if (session.destroyed || session.renderProcessGone) return
    val latch = CountDownLatch(1)
    mainHandler.post {
        try {
            if (session.destroyed || session.renderProcessGone) {
                latch.countDown()
                return@post
            }
            val wv = session.webView
            val viewW = (if (session.isHeaded) wv.width.takeIf { it > 0 } else null) ?: session.width
            val viewH = (if (session.isHeaded) wv.height.takeIf { it > 0 } else null) ?: session.height
            val scale = vpScale.takeIf { it.isFinite() && it > 0.05 } ?: 1.0
            val adjX = (vpX - vpOffsetX) * scale
            val adjY = (vpY - vpOffsetY) * scale
            val px = (adjX * viewW.toDouble() / viewportWidth.coerceAtLeast(1.0)).toFloat().coerceIn(0f, (viewW - 1).coerceAtLeast(0).toFloat())
            val py = (adjY * viewH.toDouble() / viewportHeight.coerceAtLeast(1.0)).toFloat().coerceIn(0f, (viewH - 1).coerceAtLeast(0).toFloat())
            val downTime = SystemClock.uptimeMillis()
            val props = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    x = px
                    y = py
                    pressure = 1.0f
                    size = 1.0f
                },
            )
            if (!wv.hasFocus()) runCatching { wv.requestFocus() }
            val down = MotionEvent.obtain(
                downTime, downTime, MotionEvent.ACTION_DOWN, 1, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            try {
                wv.dispatchTouchEvent(down)
            } finally {
                down.recycle()
            }
            mainHandler.postDelayed({
                try {
                    if (!session.destroyed && !session.renderProcessGone) {
                        val up = MotionEvent.obtain(
                            downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1, props, coords,
                            0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
                        )
                        try {
                            wv.dispatchTouchEvent(up)
                        } finally {
                            up.recycle()
                        }
                    }
                } finally {
                    latch.countDown()
                }
            }, 25L)
            return@post
        } catch (_: Throwable) {
            latch.countDown()
        }
    }
    latch.await(2_000L, TimeUnit.MILLISECONDS)
}

/**
 * Commits text directly through Chromium WebView's Android `InputConnection.commitText`,
 * giving `contenteditable` editors (Lexical/Slate/ProseMirror/Draft.js/Quill) genuine
 * platform IME input when synthetic JS `execCommand`/`InputEvent` is ignored or reverted.
 */
internal fun HeadlessBrowserEngine.dispatchNativeWebViewImeText(
    session: BrowserSession,
    text: String,
): Boolean {
    if (session.destroyed || session.renderProcessGone || text.isEmpty()) return false
    val latch = CountDownLatch(1)
    val ok = AtomicBoolean(false)
    mainHandler.post {
        try {
            if (!session.destroyed && !session.renderProcessGone) {
                val wv = session.webView
                if (!wv.hasFocus()) runCatching { wv.requestFocus() }
                val ic = wv.onCreateInputConnection(EditorInfo())
                if (ic != null) ok.set(ic.commitText(text, 1))
            }
        } catch (_: Throwable) {
        } finally {
            latch.countDown()
        }
    }
    latch.await(1_500L, TimeUnit.MILLISECONDS)
    return ok.get()
}

internal fun HeadlessBrowserEngine.buildTargetResolveJs(
    ref: String?,
    selector: String?,
    varPrefix: String = "",
): String {
    val elVar = if (varPrefix.isEmpty()) "el" else "${varPrefix}El"
    val oxVar = if (varPrefix.isEmpty()) "__ox" else "__${varPrefix}_ox"
    val oyVar = if (varPrefix.isEmpty()) "__oy" else "__${varPrefix}_oy"
    val frameVar = if (varPrefix.isEmpty()) "__frame" else "__${varPrefix}_frame"
    val reboundVar = if (varPrefix.isEmpty()) "__rebound" else "__${varPrefix}_rebound"
    val reasonVar = if (varPrefix.isEmpty()) "__resolveReason" else "__${varPrefix}_resolveReason"
    val hintVar = if (varPrefix.isEmpty()) "__resolveHint" else "__${varPrefix}_resolveHint"
    val ns = if (varPrefix.isEmpty()) "" else "${varPrefix}_"

    val defaultReason = JSONObject.quote(if (ref != null) "ref_not_found" else "selector_not_found")
    val defaultHint = JSONObject.quote(
        if (ref != null) "Unknown ref. Call snapshot() first to get active element refs."
        else "No element matched selector across main document, open Shadow DOM, or same-origin iframes.",
    )
    val refJs = if (ref != null) {
        val qRef = JSONObject.quote(ref)
        """
            const __${ns}refMap = window.__piBrowserRefs;
            if (__${ns}refMap && typeof __${ns}refMap.get === 'function') {
              const __${ns}entry = __${ns}refMap.get($qRef);
              const __${ns}cand = __${ns}entry && __${ns}entry.el ? __${ns}entry.el : __${ns}entry;
              if (__${ns}cand && __${ns}cand.isConnected) {
                $elVar = __${ns}cand;
                $oxVar = (__${ns}entry && typeof __${ns}entry.ox === 'number') ? __${ns}entry.ox : 0;
                $oyVar = (__${ns}entry && typeof __${ns}entry.oy === 'number') ? __${ns}entry.oy : 0;
                $frameVar = (__${ns}entry && __${ns}entry.frame) ? __${ns}entry.frame : '';
              } else if (__${ns}entry) {
                $reasonVar = 'stale_ref';
                $hintVar = 'Element ref detached after DOM re-render. Call snapshot() to refresh refs.';
                // Shadow-DOM-piercing unique (role, name) auto-heal inside the same document.
                try {
                  const __${ns}wantRole = __${ns}entry.role || '';
                  const __${ns}wantName = (__${ns}entry.name || '').trim();
                  const __${ns}wantLower = __${ns}wantName.toLowerCase();
                  const __${ns}doc = __${ns}entry.doc || document;
                  const __${ns}win = __${ns}entry.win || __${ns}doc.defaultView || window;
                  if (__${ns}wantName && __${ns}doc) {
                    const __${ns}exact = [];
                    const __${ns}fuzzy = [];
                    const __${ns}sel = 'a[href],button,input,textarea,select,[role],[tabindex],[contenteditable="true"],[onclick]';
                    const __${ns}scanRoot = (rootNode, depth) => {
                      if (!rootNode || depth > 6 || __${ns}exact.length >= 2) return;
                      const list = rootNode.querySelectorAll ? rootNode.querySelectorAll(__${ns}sel) : [];
                      for (let i = 0; i < list.length && __${ns}exact.length < 2; i++) {
                        const __n = list[i];
                        const __r = __n.getBoundingClientRect();
                        if (!__r || __r.width < 2 || __r.height < 2) continue;
                        const __cs = __${ns}win.getComputedStyle(__n);
                        if (__cs.display === 'none' || __cs.visibility === 'hidden') continue;
                        const __tag = __n.tagName || '';
                        const __nRole = (__n.getAttribute('role') || '').toLowerCase()
                          || (__tag === 'A' ? 'link' : __tag === 'BUTTON' ? 'button' : __tag === 'SELECT' ? 'combobox' : __tag === 'TEXTAREA' ? 'textbox' : __tag === 'INPUT' ? ((__n.type || 'text').toLowerCase()) : '');
                        if (__${ns}wantRole && __nRole && __nRole !== __${ns}wantRole) continue;
                        const __nName = (
                          __n.getAttribute('aria-label') ||
                          __n.getAttribute('placeholder') ||
                          __n.getAttribute('title') ||
                          __n.innerText ||
                          __n.textContent ||
                          ''
                        ).replace(/\s+/g, ' ').trim();
                        if (__nName === __${ns}wantName) {
                          __${ns}exact.push(__n);
                        } else if (__${ns}wantLower.length >= 3 && __${ns}fuzzy.length < 2 && __nName.toLowerCase().includes(__${ns}wantLower)) {
                          __${ns}fuzzy.push(__n);
                        }
                      }
                      const allEls = rootNode.querySelectorAll ? rootNode.querySelectorAll('*') : [];
                      for (let j = 0; j < allEls.length && __${ns}exact.length < 2; j++) {
                        if (allEls[j].shadowRoot) __${ns}scanRoot(allEls[j].shadowRoot, depth + 1);
                      }
                    };
                    __${ns}scanRoot(__${ns}doc, 0);
                    const __${ns}winner = __${ns}exact.length === 1 ? __${ns}exact[0] : (__${ns}exact.length === 0 && __${ns}fuzzy.length === 1 ? __${ns}fuzzy[0] : null);
                    if (__${ns}winner) {
                      $elVar = __${ns}winner;
                      __${ns}entry.el = $elVar;
                      $oxVar = typeof __${ns}entry.ox === 'number' ? __${ns}entry.ox : 0;
                      $oyVar = typeof __${ns}entry.oy === 'number' ? __${ns}entry.oy : 0;
                      $frameVar = __${ns}entry.frame || '';
                      $reboundVar = true;
                    }
                  }
                } catch (_) {}
              }
            }
        """.trimIndent()
    } else {
        ""
    }
    val selJs = if (selector != null) {
        val qSel = JSONObject.quote(selector)
        """
            if (!$elVar) {
              const __${ns}q = $qSel;
              const __${ns}pierce = (rootDoc, query) => {
                const __parts = query.split('>>>').map(p => p.trim()).filter(Boolean);
                let __cur = rootDoc;
                let __accX = 0;
                let __accY = 0;
                let __frm = '';
                for (let i = 0; i < __parts.length; i++) {
                  const __found = __cur && __cur.querySelector ? __cur.querySelector(__parts[i]) : null;
                  if (!__found) return null;
                  if (i < __parts.length - 1) {
                    if (__found.shadowRoot) {
                      __cur = __found.shadowRoot;
                    } else if (__found.tagName === 'IFRAME' || __found.tagName === 'FRAME') {
                      let cd = null;
                      try { cd = __found.contentDocument; } catch (_) {}
                      if (!cd) return null;
                      const fr = __found.getBoundingClientRect();
                      __accX += fr.left + (__found.clientLeft || 0);
                      __accY += fr.top + (__found.clientTop || 0);
                      __frm = __found.id ? ('#' + __found.id) : (__found.name || 'iframe');
                      __cur = cd;
                    } else {
                      __cur = __found;
                    }
                  } else {
                    return { el: __found, ox: __accX, oy: __accY, frame: __frm };
                  }
                }
                return null;
              };
              const __${ns}findInShadow = (rootNode, query, depth) => {
                if (!rootNode || depth > 5) return null;
                let hit = null;
                try { hit = rootNode.querySelector ? rootNode.querySelector(query) : null; } catch (_) {}
                if (hit) return hit;
                const nodes = rootNode.querySelectorAll ? rootNode.querySelectorAll('*') : [];
                for (let i = 0; i < nodes.length; i++) {
                  if (nodes[i].shadowRoot) {
                    const sub = __${ns}findInShadow(nodes[i].shadowRoot, query, depth + 1);
                    if (sub) return sub;
                  }
                }
                return null;
              };
              const __${ns}findInFrames = (doc, query, ox, oy, depth) => {
                if (!doc || depth > 3) return null;
                const hit = __${ns}findInShadow(doc, query, 0);
                if (hit) return { el: hit, ox, oy, frame: depth > 0 ? (doc.defaultView?.frameElement?.id ? ('#' + doc.defaultView.frameElement.id) : 'iframe') : '' };
                const iframes = doc.querySelectorAll ? doc.querySelectorAll('iframe, frame') : [];
                for (let i = 0; i < iframes.length; i++) {
                  const f = iframes[i];
                  let cd = null;
                  try { cd = f.contentDocument; } catch (_) {}
                  if (!cd) continue;
                  const fr = f.getBoundingClientRect();
                  const res = __${ns}findInFrames(cd, query, ox + fr.left + (f.clientLeft || 0), oy + fr.top + (f.clientTop || 0), depth + 1);
                  if (res) return res;
                }
                return null;
              };
              const __${ns}hit = __${ns}q.includes('>>>') ? __${ns}pierce(document, __${ns}q) : __${ns}findInFrames(document, __${ns}q, 0, 0, 0);
              if (__${ns}hit && __${ns}hit.el) {
                $elVar = __${ns}hit.el;
                $oxVar = __${ns}hit.ox || 0;
                $oyVar = __${ns}hit.oy || 0;
                $frameVar = __${ns}hit.frame || '';
              }
            }
        """.trimIndent()
    } else {
        ""
    }
    return "let $elVar = null; let $oxVar = 0; let $oyVar = 0; let $frameVar = ''; let $reboundVar = false; let $reasonVar = $defaultReason; let $hintVar = $defaultHint;\n$refJs\n$selJs"
}

internal fun HeadlessBrowserEngine.runInteractiveSnapshot(
    session: BrowserSession,
    maxElements: Int,
    maxChars: Int,
    scope: String,
    selector: String?,
    query: String?,
    drawSomBadges: Boolean,
    includeElementsJson: Boolean,
    roleFilter: String? = null,
    includeOccluded: Boolean = false,
): JSONObject {
    val qRoot = if (selector != null) JSONObject.quote(selector) else "null"
    val qScope = JSONObject.quote(scope)
    val qQuery = if (query != null) JSONObject.quote(query.lowercase()) else "null"
    val qRole = if (!roleFilter.isNullOrBlank()) JSONObject.quote(roleFilter.trim().lowercase()) else "null"
    val script = """
        (() => {
          const rootSel = $qRoot;
          const scopeMode = $qScope;
          const queryFilter = $qQuery;
          const roleFilter = $qRole;
          const includeOccluded = ${if (includeOccluded) "true" else "false"};
          const vw = window.innerWidth || document.documentElement.clientWidth || 1280;
          const vh = window.innerHeight || document.documentElement.clientHeight || 800;
          const maxEl = $maxElements;
          const maxChars = $maxChars;
          const vpOnly = scopeMode === 'viewport';
          const drawBadges = ${if (drawSomBadges) "true" else "false"};
          const includeElements = ${if (includeElementsJson) "true" else "false"};
          const prevOverlay = document.getElementById('__pi_som_overlay');
          if (prevOverlay) prevOverlay.remove();

          const interactiveRoles = new Set([
            'button','link','textbox','searchbox','checkbox','radio','combobox','listbox',
            'tab','menuitem','menuitemcheckbox','menuitemradio','switch','option','slider',
            'spinbutton','treeitem'
          ]);
          const interactiveTags = new Set(['A','BUTTON','INPUT','TEXTAREA','SELECT','SUMMARY']);
          const nativeControlTags = new Set(['A','BUTTON','INPUT','TEXTAREA','SELECT']);
          const captchaRegex = /(captcha|yidun|dun\.163|necaptcha|tcaptcha|turnstile|recaptcha|hcaptcha|geetest|nc_1_n1z|verifycode)/i;
          const cleanText = (s, lim) => String(s || '').replace(/\s+/g, ' ').trim().slice(0, lim);

          const isVisible = (el, r, cs) => {
            if (!r || r.width < 2 || r.height < 2) return false;
            if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity || '1') <= 0.02) return false;
            if (el.getAttribute('aria-hidden') === 'true') return false;
            return true;
          };

          const labelOf = (el, ownerDoc) => {
            const doc = ownerDoc || document;
            const lb = el.getAttribute('aria-labelledby');
            if (lb) {
              const parts = lb.split(/\s+/).map(id => {
                const refEl = doc.getElementById(id);
                return refEl ? (refEl.innerText || refEl.textContent || '') : '';
              }).join(' ');
              if (parts.trim()) return cleanText(parts, 110);
            }
            const aria = el.getAttribute('aria-label');
            if (aria && aria.trim()) return cleanText(aria, 110);
            if (el.id) {
              try {
                const lbl = doc.querySelector('label[for="' + CSS.escape(el.id) + '"]');
                if (lbl && (lbl.innerText || lbl.textContent)) return cleanText(lbl.innerText || lbl.textContent, 110);
              } catch (_) {}
            }
            const wrapLbl = el.closest && el.closest('label');
            if (wrapLbl && wrapLbl !== el && (wrapLbl.innerText || wrapLbl.textContent)) {
              const lblTxt = cleanText(wrapLbl.innerText || wrapLbl.textContent, 110);
              if (lblTxt) return lblTxt;
            }
            const ph = el.getAttribute('placeholder');
            if (ph && ph.trim()) return cleanText(ph, 110);
            const alt = el.getAttribute('alt') || el.querySelector?.('img[alt]')?.getAttribute('alt');
            if (alt && alt.trim()) return cleanText(alt, 110);
            const svgTitle = el.querySelector?.('svg title')?.textContent;
            if (svgTitle && svgTitle.trim()) return cleanText(svgTitle, 110);
            const title = el.getAttribute('title');
            if (title && title.trim()) return cleanText(title, 110);
            const txt = el.innerText || el.textContent || '';
            if (txt.trim()) return cleanText(txt, 110);
            if (typeof el.value === 'string' && el.value.trim() && (el.type || '').toLowerCase() !== 'password') {
              return cleanText(el.value, 80);
            }
            return '';
          };

          // Shadow-DOM-piercing paint-order hit test (browser-use / Playwright occlusion pattern).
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

          const isOccludedInViewport = (el, doc, rawRect, ox, oy) => {
            try {
              const localW = doc.defaultView ? (doc.defaultView.innerWidth || vw) : vw;
              const localH = doc.defaultView ? (doc.defaultView.innerHeight || vh) : vh;
              const cx = Math.max(1, Math.min(localW - 2, rawRect.left + rawRect.width * 0.5));
              const cy = Math.max(1, Math.min(localH - 2, rawRect.top + rawRect.height * 0.5));
              if (cx < 0 || cy < 0 || cx >= localW || cy >= localH) return false;
              const hit = deepElementFromPoint(doc, cx, cy);
              if (!hit) return false;
              if (hit === el) return false;
              if (el.contains && el.contains(hit)) return false;
              if (hit.contains && hit.contains(el)) return false;
              // Allow <label for="id"> covering a styled hidden/custom checkbox or radio input.
              if (el.id && hit.closest && hit.closest('label[for="' + CSS.escape(el.id) + '"]')) return false;
              // Allow shadow host covering/delegating to its own shadow child or vice-versa.
              const elRoot = el.getRootNode ? el.getRootNode() : null;
              if (elRoot && elRoot.host && (elRoot.host === hit || (hit.contains && hit.contains(elRoot.host)))) return false;
              return true;
            } catch (_) {
              return false;
            }
          };

          // Detect topmost visible modal/dialog (semantic ARIA modals + modern fixed high-z-index cards).
          const findTopModal = (doc, win) => {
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
              const hasCtrl = m.querySelector('a[href],button,input,textarea,select,[role="button"],[role="tab"],[role="menuitem"],[tabindex]');
              if (!hasCtrl) continue;
              const z = parseInt(cs.zIndex, 10);
              const score = Number.isFinite(z) ? z : (1000 + i);
              if (score >= bestZ) {
                bestZ = score;
                best = m;
              }
            }
            if (best) return best;
            // Fallback heuristic: fixed high-z-index centered modal/popup card without ARIA role.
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
                // Ignore sticky top navbars / bottom bars
                if (r.width > dw * 0.85 && r.height < dh * 0.22 && (r.top <= 12 || r.bottom >= dh - 12)) continue;
                // Ignore full-screen invisible wrappers unless they contain a clear centered dialog card
                const isBackdrop = r.width >= dw * 0.92 && r.height >= dh * 0.92;
                const hasCtrl = el.querySelector('a[href],button,input,textarea,select,[role="button"]');
                if (!hasCtrl) continue;
                if (isBackdrop) {
                  const bg = cs.backgroundColor || '';
                  const hasDim = bg.includes('rgba') && !bg.endsWith(', 0)');
                  if (!hasDim) continue;
                }
                if (z >= bestZ) {
                  bestZ = z;
                  best = el;
                }
              }
            } catch (_) {}
            return best;
          };

          // Compute compact semantic group label for hierarchical indentation (Playwright ARIA pattern).
          const getGroupContext = (el, stopAt, ownerDoc) => {
            let p = el.parentElement;
            let hops = 0;
            while (p && p !== stopAt && p !== ownerDoc.body && hops < 8) {
              const pt = p.tagName || '';
              const pr = (p.getAttribute('role') || '').toLowerCase();
              if (pt === 'NAV' || pr === 'navigation') {
                const nm = cleanText(p.getAttribute('aria-label') || '', 32);
                return nm ? ('[nav "' + nm + '"]') : '[nav]';
              }
              if (pt === 'FORM' || pr === 'form') {
                const nm = cleanText(p.getAttribute('aria-label') || p.getAttribute('name') || '', 32);
                return nm ? ('[form "' + nm + '"]') : '[form]';
              }
              if (pr === 'tablist') return '[tablist]';
              if (pr === 'menu' || pr === 'menubar') return '[menu]';
              if (pt === 'HEADER' || pr === 'banner') return '[header]';
              if (pt === 'FOOTER' || pr === 'contentinfo') return '[footer]';
              if (pt === 'TR' || pr === 'row') {
                const firstCell = p.querySelector('th,td,[role="cell"],[role="rowheader"]');
                const cellTxt = cleanText(firstCell ? (firstCell.innerText || firstCell.textContent || '') : '', 28);
                return cellTxt ? ('[row "' + cellTxt + '"]') : '[row]';
              }
              if (pt === 'LI' && p.querySelectorAll && p.querySelectorAll('a[href],button,input,select').length >= 2) {
                const h = p.querySelector('h1,h2,h3,h4,strong,[class*="title"]');
                const hTxt = cleanText(h ? (h.innerText || h.textContent || '') : '', 32);
                if (hTxt) return '[item "' + hTxt + '"]';
              }
              p = p.parentElement;
              hops++;
            }
            return '';
          };

          let activeModal = null;
          let scopedToModal = false;
          let modalLabel = '';
          let root = null;
          if (rootSel) {
            root = document.querySelector(rootSel);
          } else {
            activeModal = findTopModal(document, window);
            if (activeModal) {
              modalLabel = labelOf(activeModal, document)
                || cleanText(activeModal.querySelector('h1,h2,h3,[class*="title"],[class*="header"]')?.innerText || '', 80);
              if (scopeMode === 'auto') {
                root = activeModal;
                scopedToModal = true;
              }
            }
            if (!root) root = document.body || document.documentElement;
          }

          const seen = new Set();
          const interactiveSet = new Set();
          const candidates = [];
          const headings = [];
          const scrollableContainers = [];
          const frameTexts = [];
          const framesSeen = [];
          let hasPasswordField = false;
          let hasCaptcha = false;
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
              if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'NOSCRIPT' || tag === 'TEMPLATE' || tag === 'HEAD' || tag === 'META' || tag === 'LINK' || tag === 'SVG') continue;
              if (el.hidden || el.hasAttribute('inert')) continue;
              const csPre = ownerWin.getComputedStyle(el);
              if (csPre && csPre.display === 'none') continue;

              const idCls = (el.id || '') + ' ' + (typeof el.className === 'string' ? el.className : '');
              if (idCls.length > 2 && captchaRegex.test(idCls)) hasCaptcha = true;

              // Detect inner scrollable containers (tables, sidebars, drawers) so AI knows it can scroll them.
              if (scrollableContainers.length < 6 && el !== ownerDoc.body && el !== ownerDoc.documentElement && csPre) {
                const oyCss = csPre.overflowY || '';
                if ((oyCss === 'auto' || oyCss === 'scroll') && el.clientHeight >= 80 && el.scrollHeight > el.clientHeight + 48) {
                  const scLabel = cleanText(el.getAttribute('aria-label') || el.id || '', 40) || tag.toLowerCase();
                  scrollableContainers.push({
                    label: scLabel,
                    scrollTop: Math.round(el.scrollTop || 0),
                    maxScroll: Math.round(el.scrollHeight - el.clientHeight),
                    height: Math.round(el.clientHeight)
                  });
                }
              }

              if (tag === 'IFRAME' || tag === 'FRAME') {
                const src = el.getAttribute('src') || '';
                if (captchaRegex.test(src)) hasCaptcha = true;
                const fr = el.getBoundingClientRect();
                if (isVisible(el, fr, csPre)) {
                  const fLabel = el.id ? ('#' + el.id) : (el.name ? ('iframe[name="' + el.name + '"]') : ('iframe#' + framesSeen.length));
                  let childDoc = null;
                  let childWin = null;
                  try {
                    childDoc = el.contentDocument;
                    childWin = el.contentWindow;
                  } catch (_) {}
                  if (childDoc && childDoc.body && childWin) {
                    framesSeen.push({ frame: fLabel, sameOrigin: true, url: String(childDoc.location?.href || src).slice(0, 200) });
                    if (maxChars > 0) {
                      const fTxt = (childDoc.body.innerText || '').replace(/\n{3,}/g, '\n\n').trim();
                      if (fTxt.length > 0) frameTexts.push('[' + fLabel + ']\n' + fTxt);
                    }
                    const childModal = scopeMode === 'auto' ? findTopModal(childDoc, childWin) : null;
                    const childRoot = childModal || childDoc.body;
                    if (childModal && !activeModal) {
                      activeModal = childModal;
                      modalLabel = labelOf(childModal, childDoc);
                    }
                    walk(
                      childRoot,
                      0,
                      childDoc,
                      childWin,
                      ox + fr.left + (el.clientLeft || 0),
                      oy + fr.top + (el.clientTop || 0),
                      fLabel,
                      frameDepth + 1,
                      childRoot
                    );
                  } else {
                    framesSeen.push({ frame: fLabel, sameOrigin: false, url: src.slice(0, 200) });
                  }
                }
                continue;
              }

              if (tag === 'INPUT' && (el.type || '').toLowerCase() === 'password') {
                hasPasswordField = true;
              }

              if ((tag === 'H1' || tag === 'H2' || tag === 'H3') && headings.length < 16) {
                const hr = el.getBoundingClientRect();
                if (isVisible(el, hr, csPre)) {
                  const ht = cleanText(el.innerText || el.textContent || '', 90);
                  if (ht) headings.push({ level: tag.toLowerCase(), text: ht, frame: frameLabel });
                }
              }

              const role = (el.getAttribute('role') || '').toLowerCase();
              const isEditable = el.isContentEditable === true && !(el.parentElement && el.parentElement.isContentEditable === true);
              const hasTab = el.hasAttribute('tabindex') && el.getAttribute('tabindex') !== '-1';
              const hasClick = el.hasAttribute('onclick');
              const isNativeInteractive = interactiveTags.has(tag)
                && !(tag === 'A' && !el.hasAttribute('href') && !hasClick && !role)
                && !(tag === 'INPUT' && (el.type || '').toLowerCase() === 'hidden');
              let interactive = isNativeInteractive || interactiveRoles.has(role) || isEditable || hasClick || hasTab;
              let inferredPointer = false;
              if (!interactive && el.childElementCount <= 3 && !hasInteractiveAncestor(el, rootBoundary)) {
                if (csPre && csPre.cursor === 'pointer') {
                  const shortTxt = cleanText(el.innerText || el.getAttribute('aria-label') || el.getAttribute('title') || '', 90);
                  if (shortTxt.length > 0 && shortTxt.length <= 80) {
                    interactive = true;
                    inferredPointer = true;
                  }
                }
              }
              if (interactive) {
                const dupNested = !nativeControlTags.has(tag) && !isEditable && (inferredPointer || hasTab || hasClick) && hasInteractiveAncestor(el, rootBoundary);
                if (!dupNested) {
                  const r = el.getBoundingClientRect();
                  if (isVisible(el, r, csPre)) {
                    const topLeft = ox + r.left;
                    const topTop = oy + r.top;
                    const inVp = (topTop + r.height) > 0 && topTop < vh && (topLeft + r.width) > 0 && topLeft < vw;
                    if (!vpOnly || inVp) {
                      interactiveSet.add(el);
                      candidates.push({
                        el,
                        doc: ownerDoc,
                        win: ownerWin,
                        ox,
                        oy,
                        frame: frameLabel,
                        tag,
                        role,
                        isEditable,
                        rawRect: r,
                        r: { left: topLeft, top: topTop, width: r.width, height: r.height },
                        inVp,
                        rootBoundary
                      });
                    }
                  }
                }
              }
              if (el.shadowRoot) walk(el.shadowRoot, depth + 1, ownerDoc, ownerWin, ox, oy, frameLabel, frameDepth, rootBoundary);
              walk(el, depth + 1, ownerDoc, ownerWin, ox, oy, frameLabel, frameDepth, rootBoundary);
            }
          };

          if (root) walk(root, 0, document, window, 0, 0, '', 0, root);

          // Compute metadata, occlusion filtering, role/query filtering before assigning sequential refs.
          const prepared = [];
          let occludedCount = 0;
          for (let i = 0; i < candidates.length; i++) {
            const c = candidates[i];
            const { el, doc, tag, role, isEditable } = c;
            const normRole = role || (
              isEditable ? 'textbox'
              : tag === 'A' ? 'link'
              : tag === 'BUTTON' ? 'button'
              : tag === 'SELECT' ? 'combobox'
              : tag === 'TEXTAREA' ? 'textbox'
              : tag === 'INPUT' ? (((el.type || 'text').toLowerCase() === 'submit' || (el.type || '').toLowerCase() === 'button') ? 'button' : ((el.type || 'text').toLowerCase() === 'checkbox' ? 'checkbox' : ((el.type || 'text').toLowerCase() === 'radio' ? 'radio' : 'textbox')))
              : tag === 'SUMMARY' ? 'button'
              : 'button'
            );
            if (roleFilter && normRole !== roleFilter) continue;
            const occluded = c.inVp ? isOccludedInViewport(el, doc, c.rawRect, c.ox, c.oy) : false;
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
              val = cleanText(el.innerText || el.textContent || '', 80);
            } else if ((tag === 'INPUT' || tag === 'TEXTAREA') && inputType !== 'password' && inputType !== 'checkbox' && inputType !== 'radio' && inputType !== 'submit' && inputType !== 'button') {
              if (typeof el.value === 'string' && el.value.length > 0) val = cleanText(el.value, 80);
            }
            const placeholder = el.getAttribute('placeholder') ? cleanText(el.getAttribute('placeholder'), 60) : '';
            const href = tag === 'A' && el.href ? String(el.href).slice(0, 180) : '';
            if (queryFilter) {
              const hay = (normRole + ' ' + name + ' ' + val + ' ' + placeholder + ' ' + href + ' ' + c.frame).toLowerCase();
              if (!hay.includes(queryFilter)) continue;
            }
            if (!name && !val && !placeholder && !href && !nativeControlTags.has(tag) && !isEditable) continue;
            const group = getGroupContext(el, c.rootBoundary, doc);
            prepared.push({ ...c, normRole, name, inputType, val, placeholder, href, occluded, group });
          }

          const totalInteractive = prepared.length;
          const inVpList = prepared.filter(p => p.inVp);
          const outVpList = prepared.filter(p => !p.inVp);
          const selected = inVpList.concat(outVpList).slice(0, maxEl);

          const refMap = new Map();
          const elements = includeElements ? [] : null;
          const treeLines = [];
          if (scopedToModal) {
            treeLines.push('[modal]' + (modalLabel ? (' "' + modalLabel + '"') : '') + ' (pass scope="all" for full page)');
          } else if (activeModal) {
            treeLines.push('[modal-open]' + (modalLabel ? (' "' + modalLabel + '"') : ''));
          }
          if (!queryFilter && headings.length > 0) {
            for (let h = 0; h < Math.min(headings.length, 6); h++) {
              treeLines.push('# ' + headings[h].text);
            }
          }
          if (!queryFilter && scrollableContainers.length > 0) {
            const scSummary = scrollableContainers.slice(0, 3).map(s => s.label + '(y:' + s.scrollTop + '/' + s.maxScroll + 'px)').join(', ');
            treeLines.push('[scrollable ' + scSummary + ']');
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
            refMap.set(ref, { el, doc, win, ox, oy, frame, role: normRole, name, tag });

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
              const optPreview = Array.from(el.options).slice(0, 6).map(o => cleanText(o.text || o.value, 24)).join('|');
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
                rect: { x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height) }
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
          window.__piBrowserRefs = refMap;

          const scrollH = Math.max(document.documentElement.scrollHeight || 0, document.body ? document.body.scrollHeight : 0, vh);
          const scrollY = Math.round(window.scrollY || 0);
          const pixelsAbove = Math.max(0, scrollY);
          const pixelsBelow = Math.max(0, scrollH - scrollY - vh);

          const out = {
            url: location.href,
            title: document.title || '',
            viewport: {
              width: vw,
              height: vh,
              scrollX: Math.round(window.scrollX || 0),
              scrollY,
              scrollHeight: scrollH,
              pixelsAbove,
              pixelsBelow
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
              isScrolledToBottom: pixelsBelow <= 24
            }
          };
          if (modalLabel) out.modalLabel = modalLabel;
          if (scrollableContainers.length > 0) out.scrollableContainers = scrollableContainers;
          if (framesSeen.length > 0) out.frames = framesSeen.slice(0, 10);
          if (elements) out.elements = elements;
          if (maxChars > 0) {
            const topText = ((root ? root.innerText : (document.body ? document.body.innerText : '')) || '').replace(/\n{3,}/g, '\n\n').trim();
            const combinedText = frameTexts.length > 0 ? (topText + '\n\n' + frameTexts.join('\n\n')).trim() : topText;
            out.text = combinedText.slice(0, maxChars);
            if (combinedText.length > maxChars) out.textTruncated = true;
          }
          return JSON.stringify(out);
        })()
    """.trimIndent()
    return parseJson(evalJsSync(session, script, 10_000L))
}

internal fun HeadlessBrowserEngine.clearSomBadges(session: BrowserSession) {
    runCatching {
        evalJsSync(session, "document.getElementById('__pi_som_overlay')?.remove(); true", 1_500L)
    }
}

internal fun HeadlessBrowserEngine.recentConsoleIssues(session: BrowserSession): JSONArray = synchronized(session.consoleLog) {
    val issues = session.consoleLog
        .filter {
            val lvl = it.optString("level").lowercase()
            lvl == "error" || lvl == "warning"
        }
        .takeLast(20)
    JSONArray(issues)
}

internal fun HeadlessBrowserEngine.recentDialogs(session: BrowserSession): JSONArray = synchronized(session.dialogLog) {
    JSONArray(session.dialogLog.toList().takeLast(10))
}

internal fun HeadlessBrowserEngine.extractDom(
    session: BrowserSession,
    includeHtml: Boolean,
    maxLinks: Int,
    selector: String? = null,
    deadlineMs: Long? = null,
): JSONObject {
    val resolveBlock = if (selector != null) {
        buildTargetResolveJs(ref = null, selector = selector)
    } else {
        "const el = document.body;"
    }
    val script = """
        (() => {
          $resolveBlock
          const root = el;
          const collectLinks = (node, out, limit) => {
            if (!node || out.length >= limit) return;
            const anchors = node.querySelectorAll ? node.querySelectorAll('a[href]') : [];
            for (let i = 0; i < anchors.length && out.length < limit; i++) {
              const a = anchors[i];
              if (a.href) out.push({ text: (a.innerText || '').trim().slice(0, 160), href: a.href });
            }
          };
          const links = [];
          collectLinks(root || document, links, $maxLinks);
          const frameTexts = [];
          if (${if (selector == null) "true" else "false"}) {
            const iframes = document.querySelectorAll('iframe, frame');
            for (let i = 0; i < iframes.length; i++) {
              let cd = null;
              try { cd = iframes[i].contentDocument; } catch (_) {}
              if (!cd || !cd.body) continue;
              const t = (cd.body.innerText || '').trim();
              if (t) frameTexts.push(t);
              collectLinks(cd.body, links, $maxLinks);
            }
          }
          const baseText = (root ? root.innerText : '') || '';
          const fullText = frameTexts.length > 0 ? (baseText + '\n\n' + frameTexts.join('\n\n')).trim() : baseText;
          return JSON.stringify({
            title: document.title || '',
            url: location.href,
            text: fullText,
            links: links,
            html: ${if (includeHtml) "(root ? root.outerHTML : document.documentElement.outerHTML)" else "null"}
          });
        })()
    """.trimIndent()
    val timeoutMs = remainingBudgetMs(deadlineMs, 10_000L).coerceAtLeast(if (deadlineMs == null) 10_000L else 0L)
    if (timeoutMs <= 0L) return JSONObject()
    val raw = evalJsSync(session, script, timeoutMs)
    return parseJson(raw)
}


/**
 * Temporarily routes a headed floating [BrowserSession] into its full-size GPU [VirtualDisplay]
 * (`session.width × session.height`, e.g. `1280×800`) while holding a frozen [PixelCopy] frame
 * in the on-screen floating host so the user sees zero flicker and AI screenshots always match
 * the true configured viewport instead of whatever small rectangle the floating window was
 * dragged to. Never triggers during `userTakeover` or `request_user` so IME & focus stay intact.
 */
internal fun <T> HeadlessBrowserEngine.withFullViewportCaptureScope(
    session: BrowserSession,
    block: (useOffscreenCapture: Boolean) -> T,
): T {
    if (isMainThread() || session.destroyed || session.renderProcessGone) {
        return block(false)
    }
    val sizeRef = AtomicReference(0 to 0)
    val probeLatch = CountDownLatch(1)
    mainHandler.post {
        try {
            if (!session.destroyed && !session.renderProcessGone) {
                sizeRef.set(session.webView.width to session.webView.height)
            }
        } finally {
            probeLatch.countDown()
        }
    }
    probeLatch.await(1_000L, TimeUnit.MILLISECONDS)
    val (wvW, wvH) = sizeRef.get()
    val hasVd = session.hardware &&
        session.virtualDisplay != null &&
        session.headlessContainer != null &&
        session.presentation != null &&
        session.imageReader != null
    val useOffscreen = shouldUseOffscreenFullViewportCapture(
        isHeaded = session.isHeaded,
        hasVirtualDisplay = hasVd,
        userTakeover = userTakeover,
        hasPendingUserRequest = pendingUserRequestHolder != null,
        overlayMode = overlayMode,
        currentViewWidth = wvW,
        currentViewHeight = wvH,
        targetWidth = session.width,
        targetHeight = session.height,
    )
    if (!useOffscreen) return block(false)

    val freezeBmp = captureHeadedPixelCopy(session)
    val savedHostRef = AtomicReference<FrameLayout?>(null)
    val placeholderRef = AtomicReference<ImageView?>(null)
    val movedToOffscreen = AtomicBoolean(false)
    val moveLatch = CountDownLatch(1)
    mainHandler.post {
        try {
            val headlessBox = session.headlessContainer
            val presentation = session.presentation
            if (!session.destroyed && !session.renderProcessGone && session.isHeaded && headlessBox != null && presentation != null) {
                val wv = session.webView
                val host = session.attachedHostContainer?.get()
                savedHostRef.set(host)
                (wv.parent as? ViewGroup)?.removeView(wv)
                if (host != null && freezeBmp != null && !freezeBmp.isRecycled) {
                    val iv = ImageView(host.context).apply {
                        setImageBitmap(freezeBmp)
                        scaleType = ImageView.ScaleType.FIT_XY
                    }
                    host.removeAllViews()
                    host.addView(
                        iv,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    placeholderRef.set(iv)
                }
                synchronized(session.readerLock) {
                    session.lastHardwareFrame.getAndSet(null)?.let { old ->
                        runCatching { if (!old.isRecycled) old.recycle() }
                    }
                }
                session.contextWrapper.baseContext = session.headlessContext
                wv.settings.apply {
                    useWideViewPort = false
                    loadWithOverviewMode = false
                }
                wv.setInitialScale(0)
                headlessBox.removeAllViews()
                headlessBox.addView(wv, FrameLayout.LayoutParams(session.width, session.height))
                runCatching { presentation.show() }
                runCatching {
                    wv.onResume()
                    wv.resumeTimers()
                    wv.invalidate()
                }
                movedToOffscreen.set(true)
            }
        } finally {
            moveLatch.countDown()
        }
    }
    moveLatch.await(2_000L, TimeUnit.MILLISECONDS)
    if (!movedToOffscreen.get()) {
        freezeBmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
        return block(false)
    }

    return try {
        waitRafSettle(session)
        awaitVisualStateCommit(session, 900L)
        block(true)
    } finally {
        val restoreLatch = CountDownLatch(1)
        mainHandler.post {
            try {
                runCatching { session.presentation?.hide() }
                val wv = session.webView
                val placeholder = placeholderRef.get()
                if (!session.destroyed && !session.renderProcessGone && session.isHeaded) {
                    val restoreHost = session.attachedHostContainer?.get() ?: savedHostRef.get()
                    if (restoreHost != null && restoreHost.isAttachedToWindow) {
                        (wv.parent as? ViewGroup)?.removeView(wv)
                        val activity = PiActivityTracker.currentActivity()
                        if (activity != null) {
                            session.contextWrapper.baseContext = activity
                        }
                        wv.settings.apply {
                            useWideViewPort = true
                            loadWithOverviewMode = true
                        }
                        wv.setInitialScale(0)
                        restoreHost.removeAllViews()
                        restoreHost.addView(
                            wv,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                        runCatching {
                            wv.onResume()
                            wv.resumeTimers()
                            wv.invalidate()
                        }
                        if (session.desktopMode) {
                            applyHeadedViewportOverrideOnMain(session)
                        }
                    } else if (placeholder != null) {
                        (placeholder.parent as? ViewGroup)?.removeView(placeholder)
                    }
                } else if (placeholder != null) {
                    (placeholder.parent as? ViewGroup)?.removeView(placeholder)
                }
            } finally {
                freezeBmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
                restoreLatch.countDown()
            }
        }
        restoreLatch.await(2_000L, TimeUnit.MILLISECONDS)
    }
}

internal fun HeadlessBrowserEngine.captureFullPageBitmap(
    session: BrowserSession,
    maxHeightPx: Int,
    forceOffscreen: Boolean = false,
): FullPageCapture {
    requireBackgroundThread("captureFullPageBitmap")
    val metricsScript = """
        (() => {
          const de = document.documentElement;
          const b = document.body;
          const scrollH = Math.max(
            de ? de.scrollHeight : 0,
            b ? b.scrollHeight : 0,
            window.innerHeight || 0
          );
          return JSON.stringify({
            scrollH: scrollH,
            viewH: window.innerHeight || 1,
            scrollY: window.scrollY || 0
          });
        })()
    """.trimIndent()
    val metrics = parseJson(evalJsSync(session, metricsScript, 3_000L))
    val scrollH = metrics.optDouble("scrollH", 0.0)
    val viewH = metrics.optDouble("viewH", 0.0).coerceAtLeast(1.0)
    val origScrollY = metrics.optInt("scrollY", 0)
    val useHeadedDims = session.isHeaded && !forceOffscreen
    val tileW = if (useHeadedDims) session.webView.width.takeIf { it > 0 } ?: session.width else session.width
    val tileH = if (useHeadedDims) session.webView.height.takeIf { it > 0 } ?: session.height else session.height
    val scale = tileH.toDouble() / viewH
    val fullScrollHeightPx = Math.round(scrollH * scale).toInt().coerceAtLeast(tileH)
    val targetHeightPx = fullScrollHeightPx.coerceIn(tileH, maxHeightPx.coerceAtLeast(tileH))
    val truncated = fullScrollHeightPx > targetHeightPx
    if (targetHeightPx <= tileH) {
        val single = captureSessionBitmap(session, forceOffscreen = forceOffscreen)
        return FullPageCapture(single.bitmap, truncated = false, scrollHeightPx = fullScrollHeightPx, captureMethod = single.method)
    }

    val fullBmp = Bitmap.createBitmap(tileW, targetHeightPx, Bitmap.Config.ARGB_8888)
    val fullCanvas = Canvas(fullBmp)
    fullBmp.eraseColor(if (session.darkMode) Color.BLACK else Color.WHITE)
    var succeeded = false
    var lastMethod = "software_canvas"
    try {
        var yPx = 0
        var tiles = 0
        val maxTiles = (targetHeightPx / tileH.coerceAtLeast(1)) + 3
        while (yPx < targetHeightPx && tiles < maxTiles && !session.destroyed && !session.renderProcessGone) {
            val targetCssY = Math.round(yPx / scale).toInt()
            val actualRaw = evalJsSync(session, "window.scrollTo({left:0,top:$targetCssY,behavior:'instant'}); window.scrollY", 3_000L)
            val actualCssY = (decodeJsValue(actualRaw) as? Number)?.toDouble() ?: targetCssY.toDouble()
            val actualYPx = Math.round(actualCssY * scale).toInt().coerceIn(0, (targetHeightPx - 1).coerceAtLeast(0))
            waitRafSettle(session)
            val tileRes = captureSessionBitmap(session, softwareScrollOffsetY = actualYPx, forceOffscreen = forceOffscreen)
            lastMethod = tileRes.method
            val tile = tileRes.bitmap
            try {
                val remainingPx = targetHeightPx - yPx
                val drawW = minOf(tile.width, tileW)
                // If browser clamped scrollY near bottom, slice only the uncaptured lower strip of the tile.
                val srcTop = (yPx - actualYPx).coerceIn(0, tile.height)
                val drawH = minOf(remainingPx, tile.height - srcTop).coerceAtLeast(0)
                if (drawW > 0 && drawH > 0) {
                    fullCanvas.drawBitmap(tile, Rect(0, srcTop, drawW, srcTop + drawH), Rect(0, yPx, drawW, yPx + drawH), null)
                }
            } finally {
                tile.recycle()
            }
            yPx += tileH
            tiles++
        }
        succeeded = true
        return FullPageCapture(fullBmp, truncated = truncated, scrollHeightPx = fullScrollHeightPx, captureMethod = lastMethod)
    } finally {
        runCatching { evalJsSync(session, "window.scrollTo({left:0,top:$origScrollY,behavior:'instant'})", 2_000L) }
        if (!succeeded) fullBmp.recycle()
    }
}

internal fun HeadlessBrowserEngine.waitRafSettle(session: BrowserSession) {
    if (session.destroyed || session.renderProcessGone) return
    if (!session.supportsWebMessageListener) {
        awaitSessionPause(session, 50L)
        return
    }
    val (token, latch, _) = session.msgBridge.register()
    val secretQ = JSONObject.quote(session.msgBridge.secret)
    val tokenQ = JSONObject.quote(token)
    val script = """
        (() => {
          const done = () => {
            if (window.$WEB_MSG_BRIDGE_NAME && typeof window.$WEB_MSG_BRIDGE_NAME.postMessage === 'function') {
              window.$WEB_MSG_BRIDGE_NAME.postMessage(JSON.stringify({ secret: $secretQ, token: $tokenQ, payload: 'ok' }));
            }
          };
          if (typeof requestAnimationFrame === 'function') requestAnimationFrame(() => requestAnimationFrame(done));
          else setTimeout(done, 16);
        })();
    """.trimIndent()
    try {
        mainHandler.post {
            if (!session.destroyed && !session.renderProcessGone) {
                runCatching { session.webView.evaluateJavascript(script, null) }.onFailure { latch.countDown() }
            } else {
                latch.countDown()
            }
        }
        latch.await(500L, TimeUnit.MILLISECONDS)
    } finally {
        session.msgBridge.remove(token)
    }
}

/**
 * Synchronize with Chromium's compositor via official Android API 23+
 * [WebView.postVisualStateCallback] so pending image uploads, DOM paints, and scroll tiles
 * have actually been committed for draw before we capture the surface.
 */
internal fun HeadlessBrowserEngine.awaitVisualStateCommit(session: BrowserSession, timeoutMs: Long = 1_500L) {
    if (session.destroyed || session.renderProcessGone || isMainThread()) return
    val latch = CountDownLatch(1)
    val reqId = visualStateSeq.getAndIncrement()
    mainHandler.post {
        if (session.destroyed || session.renderProcessGone || !session.webView.isAttachedToWindow) {
            latch.countDown()
            return@post
        }
        runCatching {
            session.webView.postVisualStateCallback(
                reqId,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (requestId == reqId) latch.countDown()
                    }
                },
            )
        }.onFailure {
            latch.countDown()
        }
    }
    latch.await(timeoutMs, TimeUnit.MILLISECONDS)
}

/**
 * Captures a headed (on-screen Floating or FullScreen) [WebView] directly from SurfaceFlinger
 * via Android API 26+ [PixelCopy] so GPU-composited WebGL, `<video>`, and CSS 3D layers are
 * captured accurately instead of turning black as happens with software `View.draw(Canvas)`.
 */
internal fun HeadlessBrowserEngine.captureHeadedPixelCopy(session: BrowserSession): Bitmap? {
    if (isMainThread() || session.destroyed || session.renderProcessGone) return null
    val rectRef = AtomicReference<Rect?>(null)
    val windowRef = AtomicReference<android.view.Window?>(null)
    val prepLatch = CountDownLatch(1)
    mainHandler.post {
        try {
            if (session.isHeaded && !session.destroyed && !session.renderProcessGone) {
                val wv = session.webView
                val activity = (session.contextWrapper.baseContext as? Activity)
                    ?: PiActivityTracker.currentActivity()
                val win = activity?.window
                if (win != null && wv.isAttachedToWindow && wv.visibility == View.VISIBLE && wv.width > 0 && wv.height > 0) {
                    val loc = IntArray(2)
                    wv.getLocationInWindow(loc)
                    val decor = win.decorView
                    val decorW = decor.width
                    val decorH = decor.height
                    val left = loc[0].coerceIn(0, decorW)
                    val top = loc[1].coerceIn(0, decorH)
                    val right = (loc[0] + wv.width).coerceIn(left, decorW)
                    val bottom = (loc[1] + wv.height).coerceIn(top, decorH)
                    if (right - left > 4 && bottom - top > 4) {
                        rectRef.set(Rect(left, top, right, bottom))
                        windowRef.set(win)
                    }
                }
            }
        } finally {
            prepLatch.countDown()
        }
    }
    if (!prepLatch.await(1_500L, TimeUnit.MILLISECONDS)) return null
    val rect = rectRef.get() ?: return null
    val win = windowRef.get() ?: return null

    val bmp = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
    val copyLatch = CountDownLatch(1)
    val copySuccess = AtomicBoolean(false)
    try {
        PixelCopy.request(
            win,
            rect,
            bmp,
            { result ->
                copySuccess.set(result == PixelCopy.SUCCESS)
                copyLatch.countDown()
            },
            mainHandler,
        )
    } catch (_: Throwable) {
        bmp.recycle()
        return null
    }
    val completed = copyLatch.await(2_000L, TimeUnit.MILLISECONDS)
    if (completed && copySuccess.get()) {
        return bmp
    }
    runCatching { bmp.recycle() }
    return null
}

internal fun HeadlessBrowserEngine.captureSessionBitmap(
    session: BrowserSession,
    softwareScrollOffsetY: Int? = null,
    forceOffscreen: Boolean = false,
): CaptureBitmapResult {
    // Path 1: Headed (Floating during user interaction or FullScreen) -> GPU PixelCopy captures WebGL & video layers accurately.
    if (session.isHeaded && !forceOffscreen && !isMainThread()) {
        waitRafSettle(session)
        awaitVisualStateCommit(session, 1_000L)
        captureHeadedPixelCopy(session)?.let { gpuBmp ->
            return CaptureBitmapResult(gpuBmp, "pixel_copy")
        }
    }

    // Path 2: Headless / normalized-viewport GPU VirtualDisplay + ImageReader.
    // Arm captureRequested & frameWaitLatch *before* committing rAF + visualState so the
    // resulting GPU-composited WebGL frame is never dropped by OnImageAvailableListener.
    if ((!session.isHeaded || forceOffscreen) && session.hardware && session.virtualDisplay != null && session.imageReader != null) {
        requireBackgroundThread("captureSessionBitmap")
        val frameLatch = CountDownLatch(1)
        session.captureRequested.set(true)
        session.frameWaitLatch.set(frameLatch)
        try {
            val prepLatch = CountDownLatch(1)
            mainHandler.post {
                try {
                    if (!session.destroyed && !session.renderProcessGone) {
                        resumeSessionOnMain(session)
                        runCatching {
                            if (session.presentation?.isShowing == false) {
                                session.presentation.show()
                            }
                        }
                        session.webView.invalidate()
                    }
                } finally {
                    prepLatch.countDown()
                }
            }
            prepLatch.await(2, TimeUnit.SECONDS)
            waitRafSettle(session)
            awaitVisualStateCommit(session, 1_000L)
            mainHandler.post {
                if (!session.destroyed && !session.renderProcessGone) {
                    session.webView.invalidate()
                }
            }
            val hasCachedFrame = synchronized(session.readerLock) {
                val c = session.lastHardwareFrame.get()
                c != null && !c.isRecycled
            }
            frameLatch.await(if (hasCachedFrame) 220L else 700L, TimeUnit.MILLISECONDS)
        } finally {
            session.frameWaitLatch.set(null)
            session.captureRequested.set(false)
        }
        synchronized(session.readerLock) {
            val cached = session.lastHardwareFrame.get()
            if (cached != null && !cached.isRecycled && !session.destroyed && !session.renderProcessGone) {
                val copy = Bitmap.createBitmap(session.width, session.height, Bitmap.Config.ARGB_8888)
                val c = Canvas(copy)
                c.drawBitmap(cached, Rect(0, 0, cached.width, cached.height), Rect(0, 0, session.width, session.height), null)
                return CaptureBitmapResult(copy, "virtual_display")
            }
        }
    }

    // Path 3: Software Canvas fallback (used only when hardware VirtualDisplay & PixelCopy are unavailable).
    awaitVisualStateCommit(session)
    val useHeadedDims = session.isHeaded && !forceOffscreen
    val targetW = if (useHeadedDims) session.webView.width.takeIf { it > 0 } ?: session.width else session.width
    val targetH = if (useHeadedDims) session.webView.height.takeIf { it > 0 } ?: session.height else session.height
    val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val drawOnMain: () -> Unit = {
        bmp.eraseColor(if (session.darkMode) Color.BLACK else Color.WHITE)
        if (!session.destroyed && !session.renderProcessGone) {
            canvas.save()
            val offsetX = session.webView.scrollX
            val offsetY = session.webView.scrollY.takeIf { it > 0 } ?: (softwareScrollOffsetY ?: 0)
            if (offsetX != 0 || offsetY != 0) {
                canvas.translate(-offsetX.toFloat(), -offsetY.toFloat())
            }
            session.webView.draw(canvas)
            canvas.restore()
        }
    }
    if (isMainThread()) {
        drawOnMain()
        return CaptureBitmapResult(bmp, "software_canvas")
    }
    val latch = CountDownLatch(1)
    val drawLock = Any()
    val timedOut = AtomicBoolean(false)
    mainHandler.post {
        try {
            synchronized(drawLock) {
                if (!timedOut.get() && !bmp.isRecycled) {
                    drawOnMain()
                }
            }
        } finally {
            latch.countDown()
        }
    }
    val completed = latch.await(3, TimeUnit.SECONDS)
    if (!completed) {
        synchronized(drawLock) {
            timedOut.set(true)
        }
    }
    return CaptureBitmapResult(bmp, "software_canvas")
}

internal fun HeadlessBrowserEngine.imageToBitmap(img: Image): Bitmap {
    val imgWidth = img.width
    val imgHeight = img.height
    val plane = img.planes[0]
    val buf = plane.buffer
    buf.rewind()
    val pixelStride = plane.pixelStride
    val rowStride = plane.rowStride
    val tightRowBytes = imgWidth * 4
    if (pixelStride == 4 && rowStride == tightRowBytes) {
        val bmp = Bitmap.createBitmap(imgWidth, imgHeight, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf)
        return bmp
    }
    val compact = ByteArray(tightRowBytes * imgHeight)
    val rowBuf = ByteArray(rowStride.coerceAtLeast(tightRowBytes))
    for (y in 0 until imgHeight) {
        val rowStart = y * rowStride
        val avail = (buf.limit() - rowStart).coerceAtLeast(0)
        if (avail <= 0) break
        buf.position(rowStart)
        val toRead = minOf(rowStride, avail)
        buf.get(rowBuf, 0, toRead)
        val dstRow = y * tightRowBytes
        if (pixelStride == 4) {
            System.arraycopy(rowBuf, 0, compact, dstRow, minOf(tightRowBytes, toRead))
        } else {
            for (x in 0 until imgWidth) {
                val srcOff = x * pixelStride
                if (srcOff + 3 >= toRead) break
                val dstOff = dstRow + x * 4
                compact[dstOff] = rowBuf[srcOff]
                compact[dstOff + 1] = rowBuf[srcOff + 1]
                compact[dstOff + 2] = rowBuf[srcOff + 2]
                compact[dstOff + 3] = rowBuf[srcOff + 3]
            }
        }
    }
    val bmp = Bitmap.createBitmap(imgWidth, imgHeight, Bitmap.Config.ARGB_8888)
    bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(compact))
    return bmp
}

internal fun HeadlessBrowserEngine.mergeCookieSpec(spec: JSONObject): JSONObject? {
    val nested = spec.optJSONObject("cookies")
    val hasTopClear = spec.has("clear")
    val hasTopSet = spec.has("set")
    if (nested == null && !hasTopClear && !hasTopSet) return null
    val clear = (nested?.optBoolean("clear", false) == true) || spec.optBoolean("clear", false)
    val mergedSet = JSONArray()
    nested?.optJSONArray("set")?.let { arr ->
        for (i in 0 until arr.length()) mergedSet.put(arr.get(i))
    }
    spec.optJSONArray("set")?.let { arr ->
        for (i in 0 until arr.length()) mergedSet.put(arr.get(i))
    }
    return JSONObject().apply {
        put("clear", clear)
        if (mergedSet.length() > 0) put("set", mergedSet)
    }
}

internal fun HeadlessBrowserEngine.applyCookies(cm: CookieManager, spec: JSONObject?, defaultUrl: String, deadlineMs: Long?) {
    if (spec == null) return
    requireBackgroundThread("applyCookies")

    val shouldClear = spec.optBoolean("clear", false)
    val setList = spec.optJSONArray("set")
    if (!shouldClear && (setList == null || setList.length() == 0)) return

    if (shouldClear) {
        val clearTimeoutMs = remainingBudgetMs(deadlineMs, 3_000L)
        if (clearTimeoutMs > 0L) {
            val clearLatch = CountDownLatch(1)
            mainHandler.post {
                runCatching {
                    cm.setAcceptCookie(true)
                    cm.removeAllCookies { clearLatch.countDown() }
                }.onFailure { clearLatch.countDown() }
            }
            clearLatch.await(clearTimeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    val setTimeoutMs = remainingBudgetMs(deadlineMs, 3_000L)
    if (setTimeoutMs <= 0L) return

    val setLatch = CountDownLatch(1)
    mainHandler.post {
        try {
            cm.setAcceptCookie(true)
            if (setList != null) {
                for (i in 0 until setList.length()) {
                    val item = setList.optJSONObject(i) ?: continue
                    val cUrl = item.optString("url").trim().ifEmpty { defaultUrl }
                    val cVal = item.optString("cookie").trim()
                    if (cUrl.isNotEmpty() && cVal.isNotEmpty()) {
                        cm.setCookie(cUrl, cVal)
                    }
                }
            }
            cm.flush()
        } finally {
            setLatch.countDown()
        }
    }
    setLatch.await(setTimeoutMs, TimeUnit.MILLISECONDS)
}

internal fun HeadlessBrowserEngine.evalJsSync(session: BrowserSession, script: String, timeoutMs: Long): String {
    requireBackgroundThread("evalJsSync")
    if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return "null"
    val latch = CountDownLatch(1)
    val out = AtomicReference("null")
    mainHandler.post {
        if (session.destroyed || session.renderProcessGone) {
            latch.countDown()
            return@post
        }
        runCatching {
            session.webView.evaluateJavascript(script) { value ->
                out.set(value ?: "null")
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
    }
    latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    return out.get()
}

/**
 * Evaluates JS expressions or statements AND awaits returned Promises via WebMessageListener
 * directly through `WebView.evaluateJavascript` without `new Function` / `eval`, so strict
 * Content-Security-Policy (`script-src` without `'unsafe-eval'`) pages work cleanly.
 */
internal fun HeadlessBrowserEngine.evalJsAsyncAware(session: BrowserSession, script: String, timeoutMs: Long): String {
    requireBackgroundThread("evalJsAsyncAware")
    if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return "null"
    if (!session.supportsWebMessageListener) {
        return evalJsSync(session, script, timeoutMs)
    }
    val (token, latch, valueRef) = session.msgBridge.register()
    val trimmedExpr = script.trimEnd().removeSuffix(";").trimEnd()
    val exprWrapper = buildCspSafeAsyncEvalWrapper(
        bridgeName = WEB_MSG_BRIDGE_NAME,
        secret = session.msgBridge.secret,
        token = token,
        bodyJs = "return (\n$trimmedExpr\n);",
    )
    val hasReturnOrAwait = Regex("""\b(return|await)\b""").containsMatchIn(script)
    val stmtWrapper = buildCspSafeAsyncEvalWrapper(
        bridgeName = WEB_MSG_BRIDGE_NAME,
        secret = session.msgBridge.secret,
        token = token,
        bodyJs = script,
    )
    return try {
        mainHandler.post {
            if (session.destroyed || session.renderProcessGone) {
                latch.countDown()
                return@post
            }
            val started = runCatching {
                session.webView.evaluateJavascript(exprWrapper) { rv ->
                    if (rv == "\"__pi_async_pending__\"") return@evaluateJavascript
                    // Expression wrapper had a syntax error; try statement-block form (still zero eval/Function).
                    if (!hasReturnOrAwait) {
                        val blockScript = "try {\n$script\n} catch (__e) { ({ error: String(__e && __e.message ? __e.message : __e) }) }"
                        runCatching {
                            session.webView.evaluateJavascript(blockScript) { blockRv ->
                                valueRef.set(blockRv ?: "null")
                                latch.countDown()
                            }
                        }.onFailure { latch.countDown() }
                    } else {
                        runCatching {
                            session.webView.evaluateJavascript(stmtWrapper) { rv2 ->
                                if (rv2 != "\"__pi_async_pending__\"") {
                                    valueRef.set(JSONObject().put("error", "SyntaxError: 无法解析传入的 JavaScript 脚本。").toString())
                                    latch.countDown()
                                }
                            }
                        }.onFailure { latch.countDown() }
                    }
                }
            }
            if (started.isFailure) latch.countDown()
        }
        val done = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!done) {
            JSONObject().put("error", "JavaScript 执行超时（${timeoutMs}ms）。").toString()
        } else {
            valueRef.get()
        }
    } finally {
        session.msgBridge.remove(token)
    }
}

internal fun HeadlessBrowserEngine.decodeJsValue(raw: String): Any {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return JSONObject.NULL
    return runCatching {
        JSONTokener(trimmed).nextValue() ?: JSONObject.NULL
    }.getOrElse { trimmed }
}

internal fun HeadlessBrowserEngine.parseJson(raw: String): JSONObject {
    val decoded = decodeJsValue(raw)
    return when (decoded) {
        is JSONObject -> decoded
        is String -> runCatching { JSONObject(decoded) }.getOrDefault(JSONObject())
        else -> JSONObject()
    }
}

internal fun HeadlessBrowserEngine.parseHeaders(obj: JSONObject?): Map<String, String> {
    if (obj == null) return emptyMap()
    val out = LinkedHashMap<String, String>()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        val v = obj.optString(k)
        if (v.isNotEmpty()) out[k] = v
    }
    return out
}

internal fun HeadlessBrowserEngine.parseStringList(arr: JSONArray?): List<String> {
    if (arr == null || arr.length() == 0) return emptyList()
    val out = ArrayList<String>(arr.length())
    for (i in 0 until arr.length()) {
        val s = arr.optString(i).trim().lowercase()
        if (s.isNotEmpty()) out.add(s)
    }
    return out
}


internal fun HeadlessBrowserEngine.buildCspSafeAsyncEvalWrapper(
    bridgeName: String,
    secret: String,
    token: String,
    bodyJs: String,
): String {
    val secretJson = JSONObject.quote(secret)
    val tokenJson = JSONObject.quote(token)
    return """
        (() => {
          const __send = (payload) => {
            if (window.$bridgeName && typeof window.$bridgeName.postMessage === 'function') {
              window.$bridgeName.postMessage(JSON.stringify({ secret: $secretJson, token: $tokenJson, payload }));
            }
          };
          const __serialize = (v) => {
            if (v === undefined) return 'null';
            try {
              const s = JSON.stringify(v);
              return s === undefined ? 'null' : s;
            } catch (_) {
              return JSON.stringify(String(v));
            }
          };
          (async () => {
            try {
              const __v = await (async () => {
                $bodyJs
              })();
              __send(__serialize(__v));
            } catch (__runErr) {
              __send(JSON.stringify({ error: String(__runErr && __runErr.message ? __runErr.message : __runErr) }));
            }
          })();
          return '__pi_async_pending__';
        })();
    """.trimIndent()
}
