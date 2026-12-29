// Run on demand in the same isolated world as PageScripts.WATCH. Do not expose a
// script evaluator or return markup, URLs, field values or the text of editors.
(() => {
  const width = window.innerWidth, height = window.innerHeight;
  if (!document.body || !width || !height) return '{"status":"loading"}';
  const state = globalThis[Symbol.for('apksim.inspection')] ??= {ids: new WeakMap(), next: 0};
  const id = node => {
    if (!state.ids.has(node)) state.ids.set(node, ++state.next);
    return state.ids.get(node);
  };
  const items = [], painted = [], range = document.createRange();
  const roleNames = new Map(Object.entries({
    button: 'Button', link: 'Link', checkbox: 'CheckBox', radio: 'RadioButton', tab: 'Tab',
    switch: 'Switch', option: 'Option', menuitem: 'MenuItem', combobox: 'ComboBox',
    textbox: 'TextField', searchbox: 'SearchField'
  }));
  const inputs = new Map(Object.entries({
    button: 'Button', submit: 'Button', reset: 'Button', image: 'Button',
    checkbox: 'CheckBox', radio: 'RadioButton', search: 'SearchField'
  }));
  const bool = x => x === 'true' ? true : x === 'false' ? false : undefined;
  function action(e) {
    if (e.matches('input')) return inputs.get(e.type) || 'TextField';
    if (e.matches('textarea') || e.isContentEditable) return 'TextField';
    if (e.matches('select')) return 'ComboBox';
    const role = roleNames.get(e.getAttribute('role'));
    if (role) return role;
    if (e.matches('a[href]')) return 'Link';
    if (e.matches('button,summary,[onclick],[tabindex="0"]')) return 'Button';
  }

  // WebKit lays out nodes under fixed footers, inactive tabs and sheet backdrops.
  // Return only points where a tap really lands in this subtree, never a layer below it.
  const viewport = [0, 0, width, height];
  function childClip(e, style, r, clip) {
    const x = style.overflowX !== 'visible', y = style.overflowY !== 'visible';
    if ((!x && !y) || style.display === 'contents' || style.display === 'inline') return clip;
    // Range rects include characters outside the scrollport. Use the padding
    // box in viewport coordinates, including any scale on its ancestors.
    const sx = e.offsetWidth ? r.width / e.offsetWidth : 1;
    const sy = e.offsetHeight ? r.height / e.offsetHeight : 1;
    const left = r.left + e.clientLeft * sx, top = r.top + e.clientTop * sy;
    return [x ? Math.max(clip[0], left) : clip[0], y ? Math.max(clip[1], top) : clip[1],
      x ? Math.min(clip[2], left + e.clientWidth * sx) : clip[2],
      y ? Math.min(clip[3], top + e.clientHeight * sy) : clip[3]];
  }
  function clipped(r, clip) {
    const x1 = Math.max(clip[0], r.left), y1 = Math.max(clip[1], r.top);
    const x2 = Math.min(clip[2], r.right), y2 = Math.min(clip[3], r.bottom);
    if (x2 - x1 < 1 || y2 - y1 < 1) return;
    return [x1, y1, x2, y2];
  }
  function hit(e, r, clip, text, scroll = false) {
    const box = clipped(r, clip);
    if (!box) return;
    const [x1, y1, x2, y2] = box;
    const x = (x1+x2)/2, y = (y1+y2)/2;
    const top = document.elementFromPoint(x, y);
    if (!top || (text ? top !== e && !top.contains(e) : !e.contains(top))) return;
    if (!text && !scroll) {
      for (let p = top; p !== e; p = p.parentElement) if (action(p)) return;
    }
    return box;
  }
  function visibleText(node, e, clip) {
    if (!node.data.trim()) return;
    range.selectNodeContents(node);
    const rects = range.getClientRects();
    if (!rects.length) return;
    // A hit near a line's centre cannot establish that its prefix and suffix
    // are both drawn. Omit ambiguous lines instead of reporting hidden text.
    function line(r) {
      if (r.left < clip[0] - .5 || r.right > clip[2] + .5) return;
      if ((r.top + r.bottom) / 2 < clip[1] || (r.top + r.bottom) / 2 >= clip[3]) return;
      return hit(e, r, clip, true);
    }
    const box = line(rects[0]);
    if (rects.length === 1) return box && {text: node.data.trim(), box};
    // Long paragraphs can extend far below the viewport. Bound the amount of
    // work and keep only the part of the text whose lines are in view.
    let first, last, left = width, right = 0;
    for (const r of rects) {
      const visible = line(r);
      if (!visible) {
        if (first) break;  // never include intervening text under a floating control
        continue;
      }
      if (!first) first = visible;
      last = visible;
      left = Math.min(left, visible[0]);
      right = Math.max(right, visible[2]);
    }
    if (!first) return;
    let start = 0, end = node.length;
    function boundary(y) {
      let lo = 0, hi = node.length;
      while (lo < hi) {
        const m = (lo + hi) >> 1;
        range.setStart(node, m);
        range.setEnd(node, m+1);
        if (range.getBoundingClientRect().bottom <= y) lo = m + 1;
        else hi = m;
      }
      return lo;
    }
    if (!box) start = boundary(first[1]);
    if (rects[rects.length-1].top >= last[3]) end = boundary(last[3]);
    return {text: node.data.slice(start, end).trim(), box: [left, first[1], right, last[3]]};
  }
  let budget = 12000, truncated = false;
  function walk(e, owner, parent, depth, clip) {
    if (truncated) return;
    if (--budget < 0 || items.length + painted.length >= 400 || depth > 80) {
      truncated = true;
      return;
    }
    if (e.matches('script,style,template,noscript,input[type=password i],input[type=hidden i],input[type=file i],option')) return;
    const style = getComputedStyle(e);
    if (style.display === 'none' || style.opacity === '0' || style.contentVisibility === 'hidden') return;
    if (style.position === 'fixed') clip = viewport;
    const rect = e.getBoundingClientRect();
    if (rect.bottom <= 0 || rect.top >= height || rect.right <= 0 || rect.left >= width) {
      if (style.overflow !== 'visible' && style.display !== 'contents') return;
    }
    // A control may cover the centre while the rest of a canvas is still
    // readable. Supply only its clipped area for the final Android picture.
    // Never descend into a subframe or expose fallback text as rendered text.
    const pixels = e.matches('canvas,video,iframe,frame');
    if (pixels) {
      const box = clipped(rect, clip);
      if (box && style.visibility === 'visible') painted.push({type: e.localName, box});
      if (e.matches('iframe,frame')) return;
    }
    const role = action(e);
    const field = role === 'TextField' || role === 'SearchField';
    const atomic = field || e.matches('input,textarea,select') || e.isContentEditable;
    const image = e.matches('img,[role=img]');
    const scrollable = !pixels && e.scrollHeight > e.clientHeight + 1 && /^(auto|scroll)$/.test(style.overflowY);
    const visible = style.visibility === 'visible';
    const box = visible && (role || image || scrollable) && hit(e, rect, clip, false, scrollable && !role);
    const name = (field && e.getAttribute('placeholder')) || e.getAttribute('aria-label') ||
        (image && e.getAttribute('alt')) || e.getAttribute('title') || '';
    if (box && (role || (image && !owner) || scrollable)) {
      if (items.length + painted.length >= 400) { truncated = true; return; }
      const item = {id: id(e), parent, role: role || (image ? 'Image' : 'ScrollArea'), box, text: name.trim(),
                    clickable: !!role, field, scrollable,
                    enabled: !e.matches(':disabled,[readonly]') && !e.closest('[inert],[aria-disabled=true]'),
                    focused: document.activeElement === e, selected: bool(e.getAttribute('aria-selected')),
                    checked: e.matches('input[type=radio],input[type=checkbox]') ? e.checked :
                        bool(e.getAttribute('aria-checked') ?? e.getAttribute('aria-pressed'))};
      items.push(item);
      parent = item.id;
      if (role) owner = item;
    }
    if (atomic || pixels) return;
    clip = childClip(e, style, rect, clip);
    for (const child of e.childNodes) {
      if (truncated || items.length + painted.length >= 400) {
        truncated = true;
        return;
      }
      if (child.nodeType === 1) {
        walk(child, owner, parent, depth + 1, clip);
      } else if (visible && child.nodeType === 3) {
        const t = visibleText(child, e, clip);
        if (!t || !t.text) continue;
        if (owner) (owner.parts ??= []).push(t.text);
        else items.push({id: id(child), parent, role: 'StaticText', ...t});
      }
    }
  }
  walk(document.body, null, undefined, 0, viewport);
  for (const item of items) {
    if (item.parts) {
      const caption = item.parts.join(' ').slice(0, 1024);
      if (!item.text) item.text = caption;
      else if (caption.replace(/\s/g, '') !== item.text.replace(/\s/g, '')) item.caption = caption;
      delete item.parts;
    }
    item.text = item.text.slice(0, 1024);
  }
  // A committed, empty body and a page rendered by a canvas can both yield no text.
  // Report structure only, in the same world and document as the sampled items.
  let structure;
  if (!items.length && !truncated) {
    const body = document.body, css = getComputedStyle(body);
    const navigation = performance.getEntriesByType('navigation')[0];
    structure = {
      state: document.readyState, children: body.childElementCount, bodyHeight: body.offsetHeight,
      display: css.display, visibility: css.visibility, opacity: css.opacity,
      scripts: document.scripts.length, styles: document.styleSheets.length, images: document.images.length,
      frames: window.length, canvases: document.getElementsByTagName('canvas').length,
      decodedBytes: navigation?.decodedBodySize, responseStatus: navigation?.responseStatus,
      errors: globalThis[Symbol.for('apksim.loadErrors')]
    };
  }
  return JSON.stringify({
    status: truncated ? 'partial' : document.readyState === 'loading' ? 'loading' : 'ready',
    width, height, scrollable: document.scrollingElement?.scrollHeight > height + 1, items, painted, structure
  });
})()
