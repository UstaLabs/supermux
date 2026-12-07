/*
 * #191: the script a session's browser commands run in a page. It is installed in an ISOLATED script world where the
 * engine has one (WKContentWorld, a CDP isolated world, a WPE script world, androidx JavaScriptExecutionWorld), so the
 * page can't see it, call it or fake its refs. Refs live in this world's own Map, never as DOM attributes.
 *
 *   __smAgent.read({scope, text, limit})      → {doc, url, title, text, count}
 *   __smAgent.target(doc, ref)                → {ok, fx, fy, fw, fh, el} (scrolled into view, uncovered) | {error, code}
 *   __smAgent.act(doc, ref, action, args)     → {ok, summary} | {error, code}   (synthetic input and the in-page parts)
 *   __smAgent.check({text, gone, url})        → true when it holds
 *   __smAgent.stage(i, base64, reset)         an upload's file i, a chunk at a time (act 'upload' then uses them)
 *   __smAgent.info()                          → {doc, url, title, ready}
 *   __smAgent.expect(ms) · __smAgent.touched() the person's own input: real (trusted) pointer, key or wheel events
 *                                             outside the windows the host announced for its own; touched() resets
 *
 * The outline (like Playwright's ARIA snapshot and Chrome's accessibility tree, made compact):
 *   - one line per thing a session can use or read: ARIA roles (explicit, else the element's own), named as the
 *     accessibility tree names them; landmarks, lists, groups and tables as indentation;
 *   - every control has a ref; links show href= (the path on this site, the origin+path elsewhere, a short query
 *     only, ≤ 80 characters), once for a run of links to one address;
 *   - a box made clickable without a role (cursor:pointer, onclick, tabindex) is `generic "its words"` only when it
 *     holds no control of its own; one that holds links or buttons (a product card) is read into, and one with no
 *     words is left out; a click on such a box goes to its link;
 *   - a heading holding a link is read into (the link carries the title); text in a run of inline elements is one
 *     line; pictures, hidden and aria-hidden content are left out; secrets read as ••••.
 *
 * fx/fy/fw/fh are fractions of the top viewport, so the host maps them onto its view whatever the zoom or density.
 * Every answer is plain JSON. Nothing here waits: the host polls and times out.
 */
(function (NAME) {
  'use strict';
  if (window[NAME] && window[NAME].v === 1) return;
  var doc = Math.random().toString(36).slice(2, 10);
  var refs = new Map();      // "e12" → WeakRef(element)
  var refOf = new WeakMap(); // element → "e12"
  var next = 1;
  var WR = typeof WeakRef === 'function' ? WeakRef : function (o) { this.deref = function () { return o; }; };

  var INTERACTIVE = { link: 1, button: 1, textbox: 1, searchbox: 1, checkbox: 1, radio: 1, combobox: 1, listbox: 1, option: 1,
    menuitem: 1, menuitemcheckbox: 1, menuitemradio: 1, tab: 1, 'switch': 1, slider: 1, spinbutton: 1, treeitem: 1 };
  var FROM_CONTENT = { link: 1, button: 1, heading: 1, option: 1, cell: 1, columnheader: 1, rowheader: 1, tab: 1, menuitem: 1,
    menuitemcheckbox: 1, menuitemradio: 1, treeitem: 1, listitem: 0, generic: 1, tooltip: 1, 'switch': 1, checkbox: 1, radio: 1 };
  var LANDMARK = { banner: 1, navigation: 1, main: 1, contentinfo: 1, complementary: 1, search: 1, form: 1, region: 1, dialog: 1, alertdialog: 1 };

  function refFor(el) {
    var r = refOf.get(el);
    if (r && refs.has(r)) return r;
    r = 'e' + (next++);
    refOf.set(el, r);
    refs.set(r, new WR(el));
    return r;
  }
  function elOf(ref) {
    var w = refs.get(ref);
    var el = w && w.deref();
    return el && el.isConnected ? el : null;
  }
  function squash(s, n) { s = String(s || '').replace(/\s+/g, ' ').trim(); return n && s.length > n ? s.slice(0, n - 1) + '…' : s; }
  function q(s) { return '"' + String(s).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"'; }

  function hidden(el) {
    if (el.hidden || el.getAttribute('aria-hidden') === 'true' || el.inert) return true;
    var cs = el.ownerDocument.defaultView.getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse') return true;
    if (cs.opacity === '0' && !isFocusable(el)) return true;
    return false;
  }
  function isFocusable(el) {
    if (el.disabled) return false;
    var t = el.tagName;
    if (t === 'A' && el.hasAttribute('href')) return true;
    if (t === 'BUTTON' || t === 'SELECT' || t === 'TEXTAREA' || t === 'SUMMARY') return true;
    if (t === 'INPUT' && el.type !== 'hidden') return true;
    if (el.isContentEditable) return true;
    var ti = el.getAttribute('tabindex');
    return ti !== null && +ti >= 0;
  }

  function inputRole(el) {
    var t = (el.getAttribute('type') || 'text').toLowerCase();
    if (t === 'checkbox') return 'checkbox';
    if (t === 'radio') return 'radio';
    if (t === 'range') return 'slider';
    if (t === 'number') return 'spinbutton';
    if (t === 'search') return 'searchbox';
    if (t === 'button' || t === 'submit' || t === 'reset' || t === 'image') return 'button';
    if (t === 'hidden') return null;
    if (t === 'file') return 'button';
    if (el.hasAttribute('list')) return 'combobox';
    return 'textbox';
  }
  function role(el) {
    var r = el.getAttribute('role');
    if (r) { r = r.split(/\s+/)[0]; if (r === 'presentation' || r === 'none') return null; return r; }
    var t = el.tagName;
    switch (t) {
      case 'A': return el.hasAttribute('href') ? 'link' : null;
      case 'BUTTON': case 'SUMMARY': return 'button';
      case 'INPUT': return inputRole(el);
      case 'TEXTAREA': return 'textbox';
      case 'SELECT': return el.multiple || el.size > 1 ? 'listbox' : 'combobox';
      case 'OPTION': return 'option';
      case 'IMG': return el.getAttribute('alt') === '' ? null : 'img';
      case 'H1': case 'H2': case 'H3': case 'H4': case 'H5': case 'H6': return 'heading';
      case 'NAV': return 'navigation';
      case 'MAIN': return 'main';
      case 'ASIDE': return 'complementary';
      case 'HEADER': return el.closest('article,aside,main,nav,section') ? null : 'banner';
      case 'FOOTER': return el.closest('article,aside,main,nav,section') ? null : 'contentinfo';
      case 'FORM': return name(el, 'form') ? 'form' : null;
      case 'SECTION': return name(el, 'region') ? 'region' : null;
      case 'DIALOG': return 'dialog';
      case 'UL': case 'OL': return 'list';
      case 'LI': return 'listitem';
      case 'TABLE': return 'table';
      case 'TR': return 'row';
      case 'TD': return 'cell';
      case 'TH': return 'columnheader';
      case 'PROGRESS': return 'progressbar';
      case 'FIELDSET': return 'group';
      case 'IFRAME': return 'iframe';
    }
    if (el.isContentEditable && (!el.parentElement || !el.parentElement.isContentEditable)) return 'textbox';
    return null;
  }
  function byIds(el, ids) {
    var d = el.getRootNode && el.getRootNode() || el.ownerDocument;
    return ids.split(/\s+/).map(function (id) { var n = d.getElementById ? d.getElementById(id) : el.ownerDocument.getElementById(id); return n ? n.textContent : ''; }).join(' ');
  }
  function name(el, r) {
    var v = el.getAttribute('aria-labelledby');
    if (v) { var s = squash(byIds(el, v)); if (s) return s; }
    v = el.getAttribute('aria-label');
    if (v && v.trim()) return squash(v);
    var t = el.tagName;
    if (t === 'INPUT' || t === 'TEXTAREA' || t === 'SELECT') {
      if (el.id) { var l = el.ownerDocument.querySelector('label[for="' + (window.CSS && CSS.escape ? CSS.escape(el.id) : el.id) + '"]'); if (l) return squash(l.textContent); }
      var wrap = el.closest('label'); if (wrap) { var c = squash(wrap.textContent); if (c) return c; }
      if (t === 'INPUT' && /^(button|submit|reset)$/i.test(el.type)) return squash(el.value || el.type);
      if (t === 'INPUT' && el.type === 'image') return squash(el.alt || 'Submit');
      v = el.getAttribute('placeholder') || el.getAttribute('title');
      return v ? squash(v) : '';
    }
    if (t === 'IMG') return squash(el.getAttribute('alt') || el.getAttribute('title'));
    if (t === 'IFRAME') return squash(el.getAttribute('title') || el.getAttribute('name'));
    if (t === 'FIELDSET') { var lg = el.querySelector('legend'); if (lg) return squash(lg.textContent); }
    if (t === 'TABLE') { var cap = el.querySelector('caption'); if (cap) return squash(cap.textContent); }
    var tt = squash(el.getAttribute('title'));
    if (r && FROM_CONTENT[r]) {
      var tx = squash(textOf(el), 100);
      // A link whose own words are a stray badge ("4") but whose title names it: the title.
      if (tx && (tx.length >= 3 || !tt)) return tx;
    }
    if (tt) return tt;
    // An empty link laid over a card (a product grid's): the card's words name it.
    if (r === 'link') {
      for (var up = el.parentElement, n = 0; up && n < 3; up = up.parentElement, n++) { var ct = squash(textOf(up), 100); if (ct) return ct; }
    }
    return '';
  }
  /** Visible text under an element, images as their alt, never script/style. */
  function textOf(el) {
    var out = [];
    (function walk(n) {
      if (n.nodeType === 3) { out.push(n.nodeValue); return; }
      if (n.nodeType !== 1) return;
      if (/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE)$/.test(n.tagName)) return;
      if (n !== el && hidden(n)) return;
      if (n.tagName === 'IMG') { out.push(n.getAttribute('alt') || ''); return; }
      if (n.tagName === 'svg' || n.tagName === 'SVG') { var st = n.querySelector('title'); out.push(n.getAttribute('aria-label') || (st && st.textContent) || ''); return; }
      var kids = n.shadowRoot ? n.shadowRoot.childNodes : n.childNodes;
      for (var i = 0; i < kids.length; i++) walk(kids[i]);
    })(el);
    return out.join(' ');
  }
  function clickable(el) {
    if (el.hasAttribute('onclick') || el.hasAttribute('tabindex')) return true;
    var v = el.ownerDocument.defaultView, cs = v.getComputedStyle(el);
    if (cs.cursor !== 'pointer') return false;
    var p = el.parentElement;
    return !p || v.getComputedStyle(p).cursor !== 'pointer';
  }
  function isSecret(el) { return el.tagName === 'INPUT' && (el.type === 'password' || /current-password|new-password|one-time-code|cc-number|cc-csc/.test(el.autocomplete || '')); }
  function states(el, r) {
    var s = [];
    if (r === 'heading') s.push('level=' + (+el.tagName.slice(1) || +el.getAttribute('aria-level') || 2));
    if (r === 'textbox' || r === 'searchbox' || r === 'combobox' || r === 'spinbutton' || r === 'slider') {
      var val = el.tagName === 'SELECT' ? (el.selectedOptions[0] ? el.selectedOptions[0].textContent : '') : el.isContentEditable ? el.textContent : el.value;
      if (val) s.push('value=' + q(isSecret(el) ? '••••' : squash(val, 80)));
    }
    if (el.type === 'checkbox' || el.type === 'radio' || el.hasAttribute('aria-checked')) s.push((el.checked || el.getAttribute('aria-checked') === 'true') ? 'checked' : 'unchecked');
    if (el.disabled || el.getAttribute('aria-disabled') === 'true') s.push('disabled');
    var ex = el.getAttribute('aria-expanded'); if (ex) s.push(ex === 'true' ? 'expanded' : 'collapsed');
    if (el.selected || el.getAttribute('aria-selected') === 'true') s.push('selected');
    if (el.required) s.push('required');
    return s;
  }
  function offscreen(el) {
    var b = el.getBoundingClientRect(), v = el.ownerDocument.defaultView;
    return b.bottom < 0 || b.top > v.innerHeight || b.right < 0 || b.left > v.innerWidth;
  }

  /** The outline: one line per node worth naming, indented under its landmarks and containers. */
  function read(opts) {
    opts = opts || {};
    var limit = opts.limit > 0 ? opts.limit : 400;
    var root = opts.scope ? elOf(opts.scope) : document.body;
    if (opts.scope && !root) return { error: 'no element ' + opts.scope + ' on this page (read again)', code: 'stale_ref' };
    if (!root) return { doc: doc, url: location.href, title: document.title, text: '', count: 0 };
    if (opts.text) {
      var t = squash(textOf(root).replace(/\s*\n\s*/g, '\n'));
      return { doc: doc, url: location.href, title: document.title, text: (root.innerText || t).replace(/\n{3,}/g, '\n\n').trim(), count: 0 };
    }
    var lines = [], more = 0, count = 0, prevHref = null;
    function line(depth, s) { if (lines.length < limit) lines.push(new Array(depth + 1).join('  ') + '- ' + s); else more++; }
    function walk(n, depth) {
      if (n.nodeType === 3) {
        var tx = squash(n.nodeValue, 120);
        if (tx.length > 1) line(depth, 'text: ' + q(tx));
        return;
      }
      if (n.nodeType !== 1) return;
      var el = n;
      if (/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|HEAD|META|LINK)$/.test(el.tagName)) return;
      if (hidden(el)) return;
      var r = role(el);
      // A clickable box (a product card) whose own links or buttons are inside: those are what a session uses, so
      // the box is no element of its own and its contents are read. Only a box with nothing to use inside is one.
      if (!r && (clickable(el) || isFocusable(el)) && !el.querySelector(CONTROLS)) r = 'generic';
      if (r === 'iframe') {
        var fd = null; try { fd = el.contentDocument; } catch (e) { fd = null; }
        line(depth, 'iframe' + (name(el) ? ' ' + q(name(el)) : '') + (fd ? '' : ' (another site: not read)'));
        if (fd && fd.body) walk(fd.body, depth + 1);
        return;
      }
      // A label or a legend already names its control or group: its words aren't said twice.
      if (el.tagName === 'LEGEND') return;
      if (el.tagName === 'LABEL' && (el.htmlFor || el.querySelector('input,select,textarea'))) {
        var inner = el.querySelectorAll('input,select,textarea,button,a[href]');
        for (var li = 0; li < inner.length; li++) walk(inner[li], depth);
        return;
      }
      if (!r && el.firstChild && inlineOnly(el)) {
        var bt = squash(textOf(el), 160);
        if (bt.length > 1) line(depth, 'text: ' + q(bt));
        return;
      }
      var into = depth;
      if (r) {
        var nm = name(el, r), act = INTERACTIVE[r] || r === 'generic';
        // A heading holding a link (a news front page's titles) is read into, so the link has its ref.
        var leaf = act || (r === 'heading' && !el.querySelector(CONTROLS)) || r === 'img' || r === 'option';
        if (r === 'generic' && !nm) nm = squash(textOf(el), 100);
        // A clickable box with no words tells a session nothing: its contents (if any) are read instead.
        if (r === 'generic' && !nm) r = null;
        // Pictures are nothing a session acts on (a linked picture names its link): not in the outline.
        if (r === 'img') { /* left out */ }
        else if (r === 'listitem' || r === 'list' || r === 'row' || r === 'group' || LANDMARK[r] || r === 'table' || r === 'cell' || r === 'columnheader' || r === 'progressbar' || leaf) {
          var bits = [r];
          if (nm) bits.push(q(nm));
          if (r === 'link' && el.getAttribute('href')) {
            // Several links to one address in a row (a product's title, picture, ratings): the address once.
            var hr = shortHref(el);
            if (hr !== prevHref) bits.push('href=' + q(hr));
            prevHref = hr;
          }
          bits = bits.concat(states(el, r));
          if (act || r === 'heading' || r === 'cell') { bits.push('[' + refFor(el) + ']'); count++; }
          var show = !(r === 'listitem' || r === 'row' || r === 'cell') || nm;
          if (show) { line(depth, bits.join(' ')); into = depth + 1; }
          if (leaf) {
            if (el.tagName === 'SELECT') for (var i = 0; i < el.options.length && i < 30; i++) line(into, 'option ' + q(squash(el.options[i].textContent, 60)) + (el.options[i].selected ? ' selected' : ''));
            return;
          }
        }
      }
      if (el.shadowRoot) { var sk = el.shadowRoot.childNodes; for (var j = 0; j < sk.length; j++) walk(sk[j], into); }
      var kids = el.childNodes;
      for (var k = 0; k < kids.length; k++) walk(kids[k], into);
    }
    walk(root, 0);
    if (more) lines.push('… ' + more + ' more lines: read --scope REF for a part');
    return { doc: doc, url: location.href, title: document.title, text: lines.join('\n'), count: count };
  }

 var CONTROLS = 'a[href],button,input:not([type=hidden]),select,textarea,summary,[role=link],[role=button],[role=checkbox],[role=radio],[role=tab],[role=menuitem],[role=option],[contenteditable]';
  var NAMED = 'a[href],button,input,select,textarea,summary,[role],[tabindex],[contenteditable],[onclick],h1,h2,h3,h4,h5,h6,img[alt]:not([alt=""]),iframe,video,audio';
  /** A block whose content is all inline and holds nothing worth its own line: one text line, not one per <b>. */
  function inlineOnly(el) {
    if (el.shadowRoot || el.querySelector(NAMED)) return false;
    var v = el.ownerDocument.defaultView;
    for (var c = el.firstElementChild; c; c = c.nextElementSibling) {
      var d = v.getComputedStyle(c).display;
      if (d.indexOf('inline') !== 0 && d !== 'contents' && d !== 'none') return false;
      if (v.getComputedStyle(c).cursor === 'pointer') return false;
    }
    return true;
  }
  /** A link's address as a session can use it: the path on this site, the whole URL elsewhere; at most 120 characters. */
  function shortHref(el) {
    var h = el.href || el.getAttribute('href') || '';
    try {
      var u = new URL(h, location.href);
      // The path on this site, the origin and path elsewhere; a query only when short (long ones are tracking).
      var path = (u.origin === location.origin ? '' : u.origin) + u.pathname;
      var qs = u.search.length && u.search.length <= 40 ? u.search : u.search ? '?…' : '';
      h = path + qs + (u.hash && u.hash.length <= 30 ? u.hash : '');
    } catch (e) { /* as written */ }
    return h.length > 80 ? h.slice(0, 79) + '…' : h;
  }
  function describe(el) {
    var r = role(el) || 'generic', n = name(el, r);
    if (!n && r === 'generic') n = squash(textOf(el), 60);
    return r + (n ? ' ' + q(squash(n, 60)) : '');
  }
  function find(d, ref) {
    if (d !== doc) return { error: 'the page changed since you read it (read again)', code: 'stale_ref', hint: 'now at ' + location.href };
    var el = elOf(ref);
    if (!el) return { error: 'no element ' + ref + ' on this page (read again)', code: 'stale_ref' };
    return { el: el };
  }
  /** The element's box in the TOP viewport (adding the frames it sits in). */
  function topBox(el) {
    var b = el.getBoundingClientRect(), x = b.left, y = b.top, w = el.ownerDocument.defaultView;
    while (w && w !== window.top && w.frameElement) { var fb = w.frameElement.getBoundingClientRect(); x += fb.left; y += fb.top; w = w.parent; }
    return { x: x, y: y, w: b.width, h: b.height };
  }

  /** Scroll it into view, check it can take input there, and say where it is. */
  function target(d, ref) {
    var f = find(d, ref); if (!f.el) return f;
    var el = f.el;
    if (hidden(el)) return { error: describe(el) + ' (' + ref + ') is hidden', code: 'failed' };
    el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
    var b = el.getBoundingClientRect();
    if (b.width < 1 || b.height < 1) return { error: describe(el) + ' (' + ref + ') has no size on screen', code: 'failed' };
    var cx = b.left + Math.min(b.width / 2, b.width - 2), cy = b.top + b.height / 2;
    var hit = el.ownerDocument.elementFromPoint(cx, cy);
    var over = hit;
    while (over && over !== el && !el.contains(over)) { var h = over.getRootNode && over.getRootNode().host; if (h === el || (h && el.contains(h))) { over = el; break; } over = null; }
    if (hit && !over) return { error: describe(el) + ' (' + ref + ') is covered by ' + describe(hit), code: 'failed', hint: 'close it first (it may be a cookie banner or a dialog)' };
    var t = topBox(el), vw = window.top.innerWidth || innerWidth, vh = window.top.innerHeight || innerHeight;
    var lk = el.tagName === 'A' ? el : role(el) ? null : el.querySelector('a[href]');
    var blank = !!(lk && /^_blank$/i.test(lk.getAttribute('target') || '') && /^https?:/.test(lk.href));
    return { ok: true, blank: blank, el: describe(el), fx: (t.x + Math.min(t.w / 2, t.w - 2)) / vw, fy: (t.y + t.h / 2) / vh, bx: t.x / vw, by: t.y / vh, bw: t.w / vw, bh: t.h / vh, disabled: !!el.disabled, editable: isEditable(el) };
  }
  function isEditable(el) { return el.isContentEditable || el.tagName === 'TEXTAREA' || (el.tagName === 'INPUT' && !/^(checkbox|radio|button|submit|reset|image|file|range|color)$/i.test(el.type)); }

  function fire(el, type, x, y, extra) {
    var o = { bubbles: true, cancelable: true, composed: true, view: el.ownerDocument.defaultView, clientX: x, clientY: y, button: (extra && extra.button) || 0, detail: (extra && extra.detail) || 1 };
    var C = /^pointer/.test(type) && typeof PointerEvent === 'function' ? PointerEvent : MouseEvent;
    if (C === PointerEvent) { o.pointerId = 1; o.pointerType = 'mouse'; o.isPrimary = true; }
    return el.dispatchEvent(new C(type, o));
  }
  function synthClick(el, args) {
    var b = el.getBoundingClientRect(), x = b.left + b.width / 2, y = b.top + b.height / 2;
    var btn = args && args.right ? 2 : 0;
    fire(el, 'pointerover', x, y); fire(el, 'mouseover', x, y);
    fire(el, 'pointerdown', x, y, { button: btn }); fire(el, 'mousedown', x, y, { button: btn });
    if (isFocusable(el) && el.focus) el.focus();
    fire(el, 'pointerup', x, y, { button: btn }); fire(el, 'mouseup', x, y, { button: btn });
    if (btn === 2) { fire(el, 'contextmenu', x, y, { button: 2 }); return; }
    el.click();
    if (args && args.double) { el.click(); fire(el, 'dblclick', x, y, { detail: 2 }); }
  }
  function setValue(el, v) {
    var proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
    var d = Object.getOwnPropertyDescriptor(proto, 'value');
    if (d && d.set) d.set.call(el, v); else el.value = v;
  }
  /** Typing: the editing command first (the browser fires its own trusted input events), the value setter if refused. */
  function typeInto(el, text, clear) {
    if (el.focus) el.focus();
    var d = el.ownerDocument;
    if (clear) {
      if (el.select) el.select(); else { var r = d.createRange(); r.selectNodeContents(el); var s = d.getSelection(); s.removeAllRanges(); s.addRange(r); }
      if (!d.execCommand('delete')) { if (el.isContentEditable) el.textContent = ''; else setValue(el, ''); el.dispatchEvent(new Event('input', { bubbles: true })); }
    } else if (el.setSelectionRange && typeof el.value === 'string') { try { el.setSelectionRange(el.value.length, el.value.length); } catch (e) { /* type=email etc. */ } }
    if (d.execCommand('insertText', false, text)) return;
    if (el.isContentEditable) el.textContent += text;
    else setValue(el, (clear ? '' : el.value) + text);
    el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
  }
  var KEYS = { Enter: 13, Escape: 27, Tab: 9, Backspace: 8, Delete: 46, ArrowDown: 40, ArrowUp: 38, ArrowLeft: 37, ArrowRight: 39, Home: 36, End: 35, PageDown: 34, PageUp: 33, ' ': 32, Space: 32 };
  function synthPress(key) {
    var parts = key.split('+'), k = parts.pop(), mods = parts.map(function (m) { return m.toLowerCase(); });
    if (k === 'Space') k = ' ';
    var el = document.activeElement || document.body;
    var mac = /Mac|iPhone|iPad/.test(navigator.platform);
    var o = { key: k, code: k.length === 1 ? 'Key' + k.toUpperCase() : k, keyCode: KEYS[k] || (k.length === 1 ? k.toUpperCase().charCodeAt(0) : 0), bubbles: true, cancelable: true, composed: true,
      shiftKey: mods.indexOf('shift') >= 0, altKey: mods.indexOf('alt') >= 0, ctrlKey: mods.indexOf('ctrl') >= 0 || (mods.indexOf('mod') >= 0 && !mac), metaKey: mods.indexOf('meta') >= 0 || (mods.indexOf('mod') >= 0 && mac) };
    var go = el.dispatchEvent(new KeyboardEvent('keydown', o));
    if (go && k.length === 1 && !o.ctrlKey && !o.metaKey) { el.dispatchEvent(new KeyboardEvent('keypress', o)); if (isEditable(el)) typeInto(el, k, false); }
    if (go && k === 'Enter' && el.form && el.tagName === 'INPUT') { if (el.form.requestSubmit) el.form.requestSubmit(); else el.form.submit(); }
    if (go && k === 'Enter' && el.tagName !== 'INPUT' && el.tagName !== 'TEXTAREA' && el.click && (el.tagName === 'A' || el.tagName === 'BUTTON')) el.click();
    if (go && k === 'Tab') moveFocus(el, o.shiftKey ? -1 : 1);
    if (go && (k === 'a' || k === 'A') && (o.ctrlKey || o.metaKey)) { if (el.select) el.select(); else document.execCommand('selectAll'); }
    el.dispatchEvent(new KeyboardEvent('keyup', o));
  }
  function moveFocus(from, dir) {
    var all = Array.prototype.filter.call(document.querySelectorAll('a[href],button,input,select,textarea,[tabindex],[contenteditable]'), function (e) { return isFocusable(e) && !hidden(e) && (e.getAttribute('tabindex') || '0') !== '-1'; });
    var i = all.indexOf(from), n = all[(i + dir + all.length) % all.length];
    if (n) n.focus();
  }
  function choose(el, values) {
    var picked = [];
    if (el.tagName === 'SELECT') {
      var want = values.map(function (v) { return String(v).trim().toLowerCase(); });
      for (var i = 0; i < el.options.length; i++) {
        var o = el.options[i], hit = want.indexOf(squash(o.textContent).toLowerCase()) >= 0 || want.indexOf(String(o.value).toLowerCase()) >= 0;
        if (hit) picked.push(squash(o.textContent));
        if (el.multiple) o.selected = hit; else if (hit && !picked[1]) el.selectedIndex = i;
      }
      if (!picked.length) return { error: 'no option ' + values.map(q).join(', ') + ' in ' + describe(el), code: 'failed', hint: 'options: ' + Array.prototype.map.call(el.options, function (o) { return q(squash(o.textContent, 40)); }).slice(0, 20).join(', ') };
      el.dispatchEvent(new Event('input', { bubbles: true })); el.dispatchEvent(new Event('change', { bubbles: true }));
      return { ok: true, summary: 'selected ' + picked.map(q).join(', ') + ' in ' + describe(el) };
    }
    // an ARIA listbox: click the matching options
    var opts = el.querySelectorAll('[role=option]');
    for (var j = 0; j < opts.length; j++) {
      var nm = name(opts[j], 'option').toLowerCase();
      if (values.some(function (v) { return String(v).trim().toLowerCase() === nm; })) { synthClick(opts[j]); picked.push(name(opts[j], 'option')); }
    }
    return picked.length ? { ok: true, summary: 'selected ' + picked.map(q).join(', ') + ' in ' + describe(el) } : { error: 'no option ' + values.map(q).join(', ') + ' in ' + describe(el), code: 'failed' };
  }

  /** The in-page halves of each action, and the synthetic input where the engine has no trusted one. */
  function act(d, ref, action, args) {
    args = args || {};
    if (action === 'press') { synthPress(String(args.key || '')); return { ok: true, summary: 'pressed ' + args.key }; }
    // Typing into what has focus now: a page that swapped its document when the field took focus keeps the field.
    if (action === 'typeActive') {
      var ae = document.activeElement;
      if (!ae || ae === document.body || !isEditable(ae)) return { error: 'nothing that takes text has focus', code: 'stale_ref', hint: 'read the page again' };
      typeInto(ae, String(args.text || ''), !!args.clear);
      return { ok: true, summary: 'typed ' + q(isSecret(ae) ? '••••' : squash(args.text, 60)) + ' into ' + describe(ae) };
    }
    if (action === 'scroll' && !ref) {
      if (args.to === 'top') window.scrollTo(0, 0); else if (args.to === 'bottom') window.scrollTo(0, document.documentElement.scrollHeight);
      else window.scrollBy(0, +args.by || innerHeight * 0.8);
      return { ok: true, summary: 'scrolled the page to ' + Math.round(scrollY) + ' px of ' + document.documentElement.scrollHeight };
    }
    var f = find(d, ref); if (!f.el) return f;
    var el = f.el, what = describe(el) + ' (' + ref + ')';
    switch (action) {
      case 'click': {
        // A clickable box whose page only navigates from the link inside it: the link takes the click.
        var link = role(el) ? null : el.querySelector('a[href]');
        var on = link && !hidden(link) ? link : el;
        // A link that opens a new window (a product grid's): the session's tab follows it instead, so it stays the
        // session's (a new window would be a popup the app blocks).
        if (on.tagName === 'A' && /^_blank$/i.test(on.getAttribute('target') || '') && /^https?:/.test(on.href) && !args.right) {
          location.assign(on.href);
          return { ok: true, summary: 'opened ' + what + ' here (its link opens a new window): ' + shortHref(on) };
        }
        synthClick(on, args);
        return { ok: true, summary: (args.double ? 'double-clicked ' : args.right ? 'right-clicked ' : 'clicked ') + what + (on !== el ? ' (its link ' + q(shortHref(on)) + ')' : '') };
      }
      case 'hover': { var b = el.getBoundingClientRect(); fire(el, 'pointerover', b.left + 2, b.top + 2); fire(el, 'mouseover', b.left + 2, b.top + 2); fire(el, 'pointermove', b.left + 3, b.top + 3); fire(el, 'mousemove', b.left + 3, b.top + 3); return { ok: true, summary: 'hovered ' + what }; }
      case 'focus': if (el.focus) el.focus(); if (args.clear) typeInto(el, '', true); return { ok: true, focused: el.ownerDocument.activeElement === el || el.contains(el.ownerDocument.activeElement) };
      case 'type':
        if (!isEditable(el)) return { error: what + " can't take text", code: 'failed' };
        typeInto(el, String(args.text || ''), !!args.clear);
        return { ok: true, summary: 'typed ' + q(isSecret(el) ? '••••' : squash(args.text, 60)) + ' into ' + what };
      case 'select': return choose(el, args.values || []);
      case 'scroll':
        if (args.to === 'top') el.scrollTop = 0; else if (args.to === 'bottom') el.scrollTop = el.scrollHeight;
        else if (args.by) el.scrollBy(0, +args.by); else el.scrollIntoView({ block: 'center', behavior: 'instant' });
        return { ok: true, summary: 'scrolled ' + what };
      case 'upload': return upload(el, what, args.files || []);
    }
    return { error: 'unknown action ' + action, code: 'usage' };
  }

  // ---- upload: the files come in chunks, then go into the page's file input as the person's picks would ----
  var staged = {};
  function stage(i, chunk, reset) { if (reset) staged = {}; if (i >= 0) (staged[i] = staged[i] || []).push(chunk); return true; }

  /** The file input that goes with [el]: itself, its label's control, one inside it, or the one its container holds. */
  function fileInputFor(el) {
    if (el.tagName === 'INPUT' && el.type === 'file') return el;
    if (el.tagName === 'LABEL' && el.control && el.control.type === 'file') return el.control;
    var inside = el.querySelector && el.querySelector('input[type=file]');
    if (inside) return inside;
    // Up from it: the first container holding file inputs; of several, the one nearest it in the page's order.
    for (var up = el.parentElement; up; up = up.parentElement) {
      var all = up.querySelectorAll('input[type=file]');
      if (all.length === 1) return all[0];
      if (all.length > 1) {
        var walker = Array.prototype.slice.call(up.querySelectorAll('*')), at = walker.indexOf(el), best = null, dist = Infinity;
        for (var k = 0; k < all.length; k++) { var d = Math.abs(walker.indexOf(all[k]) - at); if (d < dist) { dist = d; best = all[k]; } }
        return best;
      }
      // Never past a form, a dialog or a landmark: a file input there belongs to something else.
      if (up.matches('form,dialog,[role=dialog],[role=alertdialog],main,article,aside,nav,header,footer,section,body')) break;
    }
    return null;
  }
  function bytesOf(b64) { var bin = atob(b64), out = new Uint8Array(bin.length); for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i); return out; }

  function upload(el, what, files) {
    var input = fileInputFor(el);
    if (!input) return { error: 'no file input goes with ' + what, code: 'failed', hint: 'read the page again: the upload control may be another ref, or a dialog may need opening first' };
    if (input.disabled) return { error: 'the file input for ' + what + ' is disabled', code: 'failed' };
    if (files.length > 1 && !input.multiple) return { error: what + ' takes one file, not ' + files.length, code: 'usage' };
    var dt = new DataTransfer();
    for (var i = 0; i < files.length; i++) {
      var parts = staged[i];
      if (!parts) return { error: 'file ' + (i + 1) + ' never arrived', code: 'failed' };
      dt.items.add(new File([bytesOf(parts.join(''))], files[i].name, { type: files[i].mime || '' }));
    }
    input.files = dt.files;
    staged = {};
    input.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
    input.dispatchEvent(new Event('change', { bubbles: true, composed: true }));
    var names = files.map(function (f) { return q(f.name); }).join(', ');
    return { ok: true, summary: 'put ' + names + ' into ' + describe(input) + (input !== el ? ' (for ' + what + ')' : ''), count: input.files.length };
  }

  function check(c) {
    c = c || {};
    if (c.url) {
      var re = new RegExp('^' + String(c.url).replace(/[.+^${}()|[\]\\]/g, '\\$&').replace(/\*\*/g, '\u0000').replace(/\*/g, '[^/]*').replace(/\u0000/g, '.*').replace(/\?/g, '.') + '$');
      return re.test(location.href) || re.test(location.href.replace(/^https?:\/\//, ''));
    }
    var body = document.body ? document.body.innerText || '' : '';
    if (c.text) return body.indexOf(c.text) >= 0;
    if (c.gone) return body.indexOf(c.gone) < 0;
    if (c.idle) return document.readyState === 'complete';
    return false;
  }
  function info() { return { doc: doc, url: location.href, title: document.title, ready: document.readyState }; }

  // The person touching the page while a session acts pauses it. The host's own real input is announced first.
  var expectUntil = 0, touchedFlag = false;
  ['pointerdown', 'keydown', 'wheel', 'touchstart'].forEach(function (t) {
    window.addEventListener(t, function (e) { if (e.isTrusted && Date.now() > expectUntil) touchedFlag = true; }, { capture: true, passive: true });
  });
  function expect(ms) { expectUntil = Date.now() + (+ms || 0); return true; }
  function touched() { var t = touchedFlag; touchedFlag = false; return t; }

  var api = { v: 1, read: read, target: target, act: act, check: check, info: info, expect: expect, touched: touched, stage: stage };
  try { Object.defineProperty(window, NAME, { value: Object.freeze(api), configurable: false, enumerable: false, writable: false }); }
  catch (e) { window[NAME] = api; }
})('__smAgent');
