/**
 * Reads `uitest dumpLayout` JSON and renders it the way the Android app renders its accessibility
 * tree, one line per meaningful element: `[e3] button "OK" @540,1620 #ok_btn (disabled)`, so agents
 * and scripts written for one platform read the other.
 *
 * The dump is a tree of {attributes, children}. The root's children are windows (WindowScene and
 * app windows), each with bundleName; every node has bounds "[l,t][r,b]" and string flags.
 */

const MAX_LABEL = 80;
const MAX_LINES = 300;
const SCENEBOARD = "com.ohos.sceneboard";
/** Element ids that only the lock screen shows. */
const LOCK_IDS = new Set(["ScreenLockRootComponent", "MainPageView_Screen_Lock_Home"]);
const INPUT_TYPES = new Set(["TextInput", "TextArea", "Search", "RichEditor", "SearchField"]);
const BUSY_TYPES = new Set(["LoadingProgress", "Progress"]);

const BOUNDS = /^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$/;

function toNode(raw) {
  const a = raw?.attributes ?? {};
  const m = BOUNDS.exec(a.bounds ?? "");
  const [left, top, right, bottom] = m ? m.slice(1).map(Number) : [0, 0, 0, 0];
  const flag = (k) => a[k] === "true";
  return {
    type: a.type ?? "",
    text: a.text || a.originalText || "",
    desc: (a.description ?? "").trim(),
    hint: a.hint ?? "",
    id: a.id || a.key || "",
    key: a.hashcode || a.accessibilityId || a.hierarchy || "",
    bundle: a.bundleName ?? "",
    page: a.pagePath ?? "",
    left, top, right, bottom,
    clickable: flag("clickable"),
    longClickable: flag("longClickable"),
    scrollable: flag("scrollable"),
    checkable: flag("checkable"),
    checked: flag("checked"),
    selected: flag("selected"),
    focused: flag("focused"),
    enabled: a.enabled !== "false",
    visible: a.visible !== "false" && a.opacity !== "0.000000",
    children: (raw?.children ?? []).map(toNode),
  };
}

const editable = (n) => INPUT_TYPES.has(n.type);

function role(n) {
  const t = n.type;
  if (editable(n)) return "input";
  if (t === "Checkbox" || t === "CheckboxGroup") return "checkbox";
  if (t === "Toggle" || t === "Switch") return "switch";
  if (t === "Radio") return "radio";
  if (t === "Button") return "button";
  if (t === "Web") return "web";
  if (n.scrollable) return "list";
  if (n.clickable || n.longClickable) return "button";
  if (t === "Image" || t === "SymbolGlyph" || t === "ImageSpan") return "image";
  if (t === "Text" || t === "Span") return "text";
  return "view";
}

const truncate = (s) => (s.length > MAX_LABEL ? s.slice(0, MAX_LABEL - 1) + "…" : s);
const clean = (s) => truncate(String(s).replace(/\s+/g, " ").replace(/"/g, "'").trim());

function label(n) {
  const t = clean(n.text);
  if (t && t !== clean(n.hint)) return t;
  const d = clean(n.desc);
  return d || null;
}

/** Texts of plain visible descendants, to name a clickable container that has none of its own. */
function gatherText(children) {
  const parts = [];
  const walk = (n) => {
    if (!n.visible || n.clickable || n.longClickable || n.checkable || editable(n)) return;
    const l = label(n);
    if (l && !parts.includes(l)) parts.push(l);
    n.children.forEach(walk);
  };
  children.forEach(walk);
  return parts.length ? truncate(parts.join(" · ")) : null;
}

/**
 * Parses a dump. Returns {width, height, windows: [{bundle, root}], app, locked}. `app` is the
 * bundle of the topmost app window that is not system UI; `locked` is true when the lock screen
 * is what shows.
 */
export function parseLayout(json) {
  const root = toNode(typeof json === "string" ? JSON.parse(json) : json);
  const width = root.right - root.left;
  const height = root.bottom - root.top;
  const windows = root.children.map((w) => ({ bundle: w.bundle, root: w }));
  let locked = false;
  const findLock = (n) => {
    if (locked || !n.visible) return;
    if (LOCK_IDS.has(n.id)) { locked = true; return; }
    n.children.forEach(findLock);
  };
  for (const w of windows) if (w.bundle === SCENEBOARD) findLock(w.root);
  const app = windows.find((w) => w.bundle && w.bundle !== SCENEBOARD)?.bundle ?? null;
  return { width, height, windows, app, locked };
}

/**
 * Keeps refs stable across snapshots: the same element (by its node key) keeps its ref while it is
 * on screen, the way an Android ref follows its node.
 */
export class RefBook {
  constructor() { this.byKey = new Map(); this.next = 1; }
  refFor(key) {
    if (!key) return `e${this.next++}`;
    let r = this.byKey.get(key);
    if (!r) {
      r = `e${this.next++}`;
      this.byKey.set(key, r);
      if (this.byKey.size > 5000) this.byKey.delete(this.byKey.keys().next().value);
    }
    return r;
  }
  reset() { this.byKey.clear(); this.next = 1; }
}

/**
 * The snapshot text and its refs: {text, refs: Map<ref, {x, y, role, name, id, key, enabled, editable}>,
 * busy, app, locked, signature}. `signature` ignores refs, to tell whether the screen changed.
 */
export function formatLayout(parsed, book, { maxLines = MAX_LINES } = {}) {
  const { width, height } = parsed;
  const header = `screen ${width}x${height}` + (parsed.app ? ` · app ${parsed.app}` : "") + (parsed.locked ? " · LOCKED" : "");
  const lines = [header];
  const plain = [];
  const refs = new Map();
  let omitted = 0;
  let busy = false;

  const visit = (n, depth, covered) => {
    if (!n.visible) return;
    const hasArea = n.right > n.left && n.bottom > n.top && n.right > 0 && n.bottom > 0 && n.left < width && n.top < height;
    if (hasArea && BUSY_TYPES.has(n.type)) busy = true;
    const own = label(n);
    const actionable = n.clickable || n.longClickable || n.checkable;
    const interactive = actionable || editable(n) || n.scrollable;
    // A wrapper with nothing of its own around one actionable child is the same target: show the child only.
    const wrapper = actionable && own === null && !editable(n) && !n.scrollable && n.children.length === 1 &&
      (n.children[0].clickable || n.children[0].longClickable || n.children[0].checkable) && n.children[0].visible;
    const show = hasArea && !wrapper && (interactive || (own !== null && !covered));
    let childDepth = depth;
    let childCovered = covered;
    if (show) {
      if (lines.length - 1 >= maxLines) {
        omitted++;
      } else {
        const borrowed = own === null && actionable ? gatherText(n.children) : null;
        const ref = book.refFor(n.key);
        const x = Math.round((Math.max(n.left, 0) + Math.min(n.right, width)) / 2);
        const y = Math.round((Math.max(n.top, 0) + Math.min(n.bottom, height)) / 2);
        const name = own ?? borrowed;
        const r = role(n);
        refs.set(ref, { x, y, role: r, name, id: n.id || null, key: n.key, enabled: n.enabled, editable: editable(n),
          bounds: [n.left, n.top, n.right, n.bottom] });
        const body = line(n, r, name, x, y);
        lines.push("  ".repeat(depth) + `[${ref}] ` + body);
        plain.push(body);
        childCovered = covered || borrowed !== null;
      }
      childDepth = depth + 1;
    }
    for (const c of n.children) visit(c, childDepth, childCovered);
  };

  // With an app in front, the status and navigation bars (thin system windows) are left out.
  const thin = (w) => w.bundle === SCENEBOARD && (w.root.bottom - w.root.top) < height * 0.15;
  const shown = parsed.windows.filter((w) => w.root.visible && !(parsed.app && thin(w)));
  shown.forEach((w, i) => {
    if (shown.length > 1) lines.push(`-- window ${i + 1}` + (w.bundle ? ` "${w.bundle}"` : ""));
    visit(w.root, 0, false);
  });
  if (!shown.length) lines.push("(no window on screen)");
  if (omitted > 0) lines.push(`… ${omitted} more elements omitted; scroll, or use phone_screenshot`);
  return { text: lines.join("\n"), refs, busy, app: parsed.app, locked: parsed.locked, signature: plain.join("\n"),
    width, height, elements: refs.size };
}

function line(n, r, name, x, y) {
  let s = r;
  if (name !== null) s += ` "${name}"`;
  if (editable(n) && !n.text && n.hint) s += ` hint="${clean(n.hint)}"`;
  s += ` @${x},${y}`;
  if (n.id) s += ` #${n.id}`;
  const flags = [];
  if (n.checkable) flags.push(n.checked ? "checked" : "unchecked");
  if (n.selected) flags.push("selected");
  if (editable(n) && n.focused) flags.push("focused");
  if (n.scrollable) flags.push("scrollable");
  if (n.longClickable && !n.clickable) flags.push("long-press");
  if (!n.enabled) flags.push("disabled");
  if (flags.length) s += ` (${flags.join(", ")})`;
  return s;
}

// ---- selectors: the same forms as the Android app ----

const REF = /^\[?e?(\d+)\]?$/;
const NTH = /\s*>>\s*nth=(-?\d+)\s*$/;
const ROLE = /^role=([a-z]+)(?:\[name(\*?)=(.*)\])?$/;

export const refKey = (target) => {
  const m = REF.exec(String(target).trim());
  return m ? `e${m[1]}` : null;
};

const quoted = (v) => { const t = v.trim(); return t.length >= 2 && t[0] === t[t.length - 1] && `"'`.includes(t[0]); };
const unquote = (v) => (quoted(v) ? v.trim().slice(1, -1) : v.trim());

export class SelectorError extends Error { constructor(m) { super(m); this.code = "bad_selector"; } }

/** A function from a snapshot's refs to the matching [ref, info] pairs, in screen order. */
export function parseSelector(target) {
  let body = String(target).trim();
  let nth = null;
  const m = NTH.exec(body);
  if (m) { nth = Number(m[1]); body = body.slice(0, m.index).trim(); }
  let test;
  if (body.startsWith("text=")) {
    const v = body.slice(5);
    const want = unquote(v);
    if (!want) throw new SelectorError("text= needs some text");
    const exact = quoted(v);
    test = (r) => (exact ? r.name === want : (r.name ?? "").toLowerCase().includes(want.toLowerCase()));
  } else if (body.startsWith("id=")) {
    const want = unquote(body.slice(3)).replace(/^#/, "");
    if (!want) throw new SelectorError("id= needs an id");
    test = (r) => r.id === want;
  } else {
    const rm = ROLE.exec(body);
    if (!rm) {
      throw new SelectorError(`not a ref or a selector: "${target}". Use a ref from the latest snapshot (e5), text=…, ` +
        `text="exact", id=…, or role=button[name="…"], optionally followed by >> nth=N`);
    }
    const [, want, partial, rawName] = rm;
    const name = rawName ? unquote(rawName) : null;
    test = (r) => r.role === want && (name === null || (partial ? (r.name ?? "").toLowerCase().includes(name.toLowerCase()) : r.name === name));
  }
  return (refs) => {
    const all = [...refs.entries()].filter(([, r]) => test(r));
    if (nth === null) return all;
    const pick = all[nth < 0 ? all.length + nth : nth];
    return pick ? [pick] : [];
  };
}
