/**
 * The phone tools for a HarmonyOS phone, with the same names, arguments and results as the Android
 * app's (app/src/main/java/dev/miubridge/phone/PhoneSpecs.kt), carried out as shell commands over the
 * phone's daemon link: uitest reads the screen and injects input, aa starts apps, bm lists them.
 *
 * Two things differ from Android and shape this file:
 * - There is no background display. The agent works on the owner's own screen, which has to be on and
 *   unlocked; every action checks that first and refuses on a lock screen rather than tapping it.
 * - uitest reports success for input that did not land (on a lock screen, say), so an action is judged
 *   by comparing the screen before and after it, and a screenshot is only taken while the screen is on
 *   (with it off, the display returns its last frame).
 */
import zlib from "node:zlib";
import { parseLayout, formatLayout, RefBook, parseSelector, refKey, SelectorError } from "./layout.mjs";

export const WD = "/data/local/tmp/miu-bridge";
const q = (s) => "'" + String(s).replace(/'/g, `'\\''`) + "'";

export class ToolError extends Error {
  constructor(message, code = "failed") { super(message); this.code = code; }
}

const P = (type, description) => ({ type, description });
const RETURNS = "Returns the snapshot of the screen once it has settled.";
const ref = P("string", "The element: a ref from the latest snapshot (e12), or a selector that needs no snapshot: " +
  "text=Send (contains), text=\"Send\" (exact), id=send_btn (the #id in snapshots), role=button[name=\"Send\"], " +
  "each optionally followed by \" >> nth=N\". A selector must match exactly one element and is waited for up to 3 s.");
const shot = P("boolean", "true to also get a JPEG of the screen in the same result (image pixels × `scale` = display pixels).");
const X = P("integer", "X in display pixels, as in a snapshot's @x,y.");
const Y = P("integer", "Y in display pixels, as in a snapshot's @x,y.");

export const SPECS = {
  phone_apps: {
    description: "List the apps on the phone (label, package). `blocked` marks the ones the owner has closed to agents.",
    optional: { query: P("string", "Only apps whose label or package contains this, e.g. \"mail\". Leave out for all of them.") },
  },
  phone_status: {
    description: "The phone's state: `screen` (on or off), `locked`, `ready` (on and unlocked, so actions can run), " +
      "`display` (width, height), `package` (the app in front), `handed_off` (the app the owner holds after phone_handoff, " +
      "or null), `platform` and the bridge `version`.",
  },
  phone_launch: {
    description: "Open an app, or bring it to the front. An app the owner has closed to agents is refused (`blocked_app`). " +
      "Returns the snapshot once the app's first screen is there.",
    required: { package: P("string", "Bundle name from phone_apps, e.g. com.huawei.hmos.settings.") },
    optional: { screenshot: shot },
    timeoutMs: 30_000,
  },
  phone_snapshot: {
    description: "The screen as text: its size and the app in front, then one line per element, `[ref] role \"text\" @x,y #id (flags)`. " +
      "Every action returns one, so call this only to look without acting. A ref keeps working while its element is on screen.",
    optional: { screenshot: shot },
  },
  phone_screenshot: { description: "A JPEG of the screen, about 720 px wide. Image pixels × `scale` = display pixels." },
  phone_tap: {
    description: `Tap an element (\`ref\`) or a point (\`x\`, \`y\`). ${RETURNS}`,
    optional: { ref, x: X, y: Y, screenshot: shot },
  },
  phone_long_press: {
    description: `Long-press an element (\`ref\`) or a point (\`x\`, \`y\`). ${RETURNS}`,
    optional: { ref, x: X, y: Y, screenshot: shot },
  },
  phone_swipe: {
    description: "Swipe by `direction`, or between two points. The direction is the finger's: \"up\" moves the finger up, which " +
      `shows what is further down. ${RETURNS}`,
    optional: {
      direction: P("string", "up | down | left | right, across the middle of the screen."),
      x1: P("integer", "Start X."), y1: P("integer", "Start Y."), x2: P("integer", "End X."), y2: P("integer", "End Y."),
      duration_ms: P("integer", "Swipe duration, default 300."),
      screenshot: shot,
    },
  },
  phone_type: {
    description: "Replace the text of an input field, in any language. Without `ref` it uses the field that has focus. " +
      `It does not submit: use phone_key enter or the app's button. ${RETURNS}`,
    required: { text: P("string", "The full new text of the field.") },
    optional: { ref: P("string", "The input, as a ref or a selector (e.g. role=input, id=search_box)."), screenshot: shot },
  },
  phone_key: {
    description: `Press back, enter or home. ${RETURNS}`,
    required: { key: P("string", "back | enter | home") },
    optional: { screenshot: shot },
  },
  phone_open_url: {
    description: `Open a URL or deep link with the app that handles it. ${RETURNS}`,
    required: { url: P("string", "Absolute URL, e.g. https://example.com or an app deep link.") },
    optional: { screenshot: shot },
    timeoutMs: 30_000,
  },
  phone_wait: {
    description: "Wait until an element is on the screen, or until it is gone (a spinner, a dialog), and return the snapshot at that " +
      "moment. Fails with `wait_timeout`. Use it instead of guessing how long a page takes to load.",
    required: { target: P("string", "A selector: text=…, id=…, role=…[name=…].") },
    optional: {
      state: P("string", "visible (default) or gone."),
      timeout_ms: P("integer", "How long to wait, default 5000, at most 20000."),
      screenshot: shot,
    },
    timeoutMs: 40_000,
  },
  phone_handoff: {
    description: "Give the screen to the owner so they can take over: payment, sign-in, face or SMS verification, anything " +
      "irreversible. Until phone_takeback every other action is refused (`handed_off`), and nothing on the screen is read.",
  },
  phone_takeback: {
    description: "Carry on after phone_handoff, once the owner says they are done, and return the snapshot of the screen as they left it.",
  },
};

export const GUIDE = `# Miu Bridge (HarmonyOS)

You operate apps on a HarmonyOS phone through its owner's own screen. There is no background display on this
phone: what you do shows on the screen they hold, and they can see and stop it. It works only while the screen is
on and unlocked; when it is not, actions fail with \`locked\` or \`screen_off\`. Ask the owner to unlock it, do not
try to unlock it yourself.

## How to work

1. Find the app with \`phone_apps\` and open it with \`phone_launch\`, or open a link with \`phone_open_url\`.
2. Every action returns the screen as a snapshot, one line per element: \`[e5] button "Send" @540,1620 #send_btn\`.
   Act on elements, not on guessed coordinates.
3. Name an element by its ref (\`e5\`), or by a selector when you already know what you want, which saves a read:
   \`text=Send\`, \`text="Send"\` (exact), \`id=send_btn\`, \`role=button[name="Send"]\`. If several match you get the
   list; add \` >> nth=N\`.
4. \`phone_type\` replaces a field's text. Submit with \`phone_key enter\` or the app's own button.
5. \`phone_swipe {direction: "up"}\` shows what is further down.
6. A result with \`loading: true\` is a page still loading: \`phone_wait\` for what you expect. \`changed: false\`
   means the screen looked the same after the action: it may not have landed, so look before repeating it.
7. When the element tree is not enough (games, maps, web content), pass \`screenshot: true\` and work from the
   picture, tapping by x,y (image pixels × \`scale\`).

## What is not yours to do

- No paying, placing orders, transferring money, deleting data or changing security settings.
- Payment, sign-in, face or SMS verification, or anything else that needs the owner: \`phone_handoff\`, tell them
  what is waiting, and \`phone_takeback\` when they say they are done.
- \`blocked_app\`: the owner has closed that app to agents (\`phone_apps\` marks it). Ask them.
`;

/** Bundles that are system UI, not apps the owner opened. */
const SYSTEM_UI = new Set(["com.ohos.sceneboard", "com.ohos.systemui", "com.huawei.hmos.inputmethod"]);
const SYSTEM_IME = "com.huawei.hmos.inputmethod";
const KEYS = { back: "Back", home: "Home", enter: "2054" };
const SETTLE_FIRST_MS = 400;
const UNCHANGED_WAIT_MS = 1500;
const LOADING_WAIT_MS = 3000;
const KEEP_AWAKE_MS = 10 * 60_000;
const RECENT_MS = 4000;

/**
 * One phone's tools, over its link. [store] persists per-phone choices ({blocked: string[]}).
 */
export class PhoneTools {
  constructor({ getLink, version, blocked = () => [] }) {
    this.getLink = getLink;
    this.version = version;
    this.blocked = blocked;
    this.book = new RefBook();
    this.last = null; // the latest formatted snapshot
    this.lastAt = 0;
    this.handedOff = null;
    this.mainAbility = new Map();
    this.apps = null; // {at, list}
    this.awakeUntil = 0;
    this.restoreTimer = null;
  }

  specs() { return SPECS; }
  guide() { return GUIDE; }

  link() {
    const l = this.getLink();
    if (!l || l.closed) throw new ToolError("the phone is not connected: open Miu Bridge on the phone", "phone_offline");
    return l;
  }

  async sh(cmd, timeoutS = 20) {
    const { out, rc } = await this.link().exec(cmd, { timeoutS });
    return { out, rc, text: out.toString("utf8") };
  }

  // ---- reading the screen ----

  /** Power state and a layout dump in one round trip: {screen: "on"|"off", snap}. */
  async read(extraBefore = "") {
    const cmd = `${extraBefore}` +
      `S=$(hidumper -s 3301 -a -a 2>/dev/null | grep -m1 'Current State' | sed 's/.*Current State: *\\([A-Z_]*\\).*/\\1/'); ` +
      `uitest dumpLayout -p ${WD}/l.json >/dev/null 2>&1; echo "STATE $S"; gzip -c ${WD}/l.json; rm -f ${WD}/l.json`;
    const { out } = await this.sh(cmd, 25);
    return this.parseRead(out);
  }

  parseRead(out) {
    const nl = out.indexOf(0x0a, out.indexOf("STATE "));
    const head = out.subarray(0, nl).toString("utf8");
    const state = /STATE (\w*)/.exec(head)?.[1] ?? "";
    const gz = out.subarray(nl + 1);
    const screen = state === "AWAKE" || state === "" ? "on" : "off";
    let snap = null;
    if (gz.length > 10) {
      try { snap = formatLayout(parseLayout(zlib.gunzipSync(gz).toString("utf8")), this.book); } catch { snap = null; }
    }
    if (snap) { this.last = snap; this.lastAt = Date.now(); }
    return { screen, power: state, snap, skipped: /SKIPPED/.test(head) };
  }

  /**
   * The screen, refusing a lock screen or a screen that is off. With [recent], a snapshot read in the
   * last few seconds stands in for a new read (one read takes over a second on this phone); the action
   * that follows checks that the screen is still on in the same command.
   */
  async readyScreen({ recent = false } = {}) {
    if (recent && this.last && !this.last.locked && Date.now() - this.lastAt < RECENT_MS) {
      await this.keepAwake();
      return this.last;
    }
    const r = await this.read();
    if (r.screen === "off") throw new ToolError("the phone's screen is off. Ask the owner to turn it on and unlock it; this phone only works while they can see it", "screen_off");
    if (!r.snap) throw new ToolError("the screen could not be read; try again in a moment", "unreadable");
    if (r.snap.locked) throw new ToolError("the phone is locked. Ask the owner to unlock it; do not try to unlock it yourself", "locked");
    await this.keepAwake();
    return r.snap;
  }

  /** Keeps the screen from timing out while an agent works, and restores the owner's setting after. */
  async keepAwake() {
    const now = Date.now();
    clearTimeout(this.restoreTimer);
    this.restoreTimer = setTimeout(() => this.restoreAwake().catch(() => {}), KEEP_AWAKE_MS);
    this.restoreTimer.unref?.();
    if (now < this.awakeUntil - 60_000) return;
    this.awakeUntil = now + KEEP_AWAKE_MS;
    await this.sh(`power-shell timeout -o ${KEEP_AWAKE_MS + 60_000} >/dev/null 2>&1`, 10).catch(() => {});
  }

  async restoreAwake() {
    this.awakeUntil = 0;
    await this.sh("power-shell timeout -r >/dev/null 2>&1", 10);
  }

  checkHandoff() {
    if (this.handedOff) throw new ToolError(`the owner has the screen (phone_handoff, ${this.handedOff.package ?? "no app"}). Wait until they say they are done, then phone_takeback`, "handed_off");
  }

  checkBlocked(pkg) {
    if (pkg && this.blocked().includes(pkg)) throw new ToolError(`the owner has closed ${pkg} to agents. Ask them`, "blocked_app");
  }

  /** Finds the element [target] names on [snap]: {x, y, info}. */
  resolve(snap, target) {
    const key = refKey(target);
    if (key) {
      const info = snap.refs.get(key);
      if (info) return { x: info.x, y: info.y, info, ref: key };
      throw new ToolError(`${key} is not on the screen any more; take a phone_snapshot and use a current ref, or a selector`, "stale_ref");
    }
    let matches;
    try { matches = parseSelector(target)(snap.refs); } catch (e) { throw new ToolError(e.message, e instanceof SelectorError ? "bad_selector" : "bad_request"); }
    if (matches.length === 1) { const [r, info] = matches[0]; return { x: info.x, y: info.y, info, ref: r }; }
    if (!matches.length) return null;
    const list = matches.slice(0, 10).map(([r, i]) => `[${r}] ${i.role}${i.name ? ` "${i.name}"` : ""} @${i.x},${i.y}`).join("\n");
    throw new ToolError(`"${target}" matches ${matches.length} elements; add >> nth=N or use a ref:\n${list}`, "ambiguous");
  }

  /** Resolves a target, waiting up to 3 s for a selector to appear. Returns {x, y, info, snap}. */
  async locate(snap, target) {
    const deadline = Date.now() + 3000;
    for (;;) {
      const hit = this.resolve(snap, target);
      if (hit) return { ...hit, snap };
      if (Date.now() > deadline) throw new ToolError(`nothing on the screen matches "${target}"`, "not_found");
      await sleep(300);
      snap = await this.readyScreen();
    }
  }

  // ---- acting ----

  /**
   * Runs [input] (a shell command), then reads the screen until it settles: it changed and no new
   * progress indicator shows, or the waits run out. Returns the result payload.
   */
  async act(done, before, input, { expectChange = true } = {}) {
    // The input runs only if the screen is still on: input on a dark screen lands on the lock screen.
    const guarded = `P=$(hidumper -s 3301 -a -a 2>/dev/null | grep -m1 'Current State'); ` +
      `case "$P" in *AWAKE*|"") { ${input} ; } >/dev/null 2>&1; sleep ${SETTLE_FIRST_MS / 1000} ;; *) echo SKIPPED ;; esac; `;
    let r = await this.read(guarded);
    if (r.skipped) throw new ToolError("the phone's screen turned off; nothing was done. Ask the owner to turn it on and unlock it", "screen_off");
    const start = Date.now();
    for (;;) {
      if (!r.snap) break;
      const waited = Date.now() - start;
      const unchanged = expectChange && r.snap.signature === before.signature && waited < UNCHANGED_WAIT_MS;
      const loading = r.snap.busy && !before.busy && waited < LOADING_WAIT_MS;
      if (!unchanged && !loading) break;
      await sleep(300);
      r = await this.read();
    }
    return this.payload(r, done, before);
  }

  payload(r, done, before) {
    const p = {};
    if (done) p.done = done;
    if (!r.snap) {
      p.snapshot = "(the screen could not be read after the action; take a phone_snapshot)";
      return p;
    }
    p.package = r.snap.app;
    p.snapshot = r.snap.text;
    if (r.snap.busy && !(before?.busy)) p.loading = true;
    if (before) p.changed = r.snap.signature !== before.signature;
    if (r.snap.locked || r.screen === "off") p.warning = "the screen locked or turned off during the action; ask the owner to unlock it";
    else if (r.snap.app) {
      try { this.checkBlocked(r.snap.app); } catch { p.warning = `${r.snap.app} is closed to agents; leave it (phone_key back or home)`; }
    }
    return p;
  }

  async screenshot() {
    const snap = this.last;
    const w = snap?.width || 0;
    const h = snap?.height || 0;
    const iw = w ? Math.min(720, w) : 720;
    const ih = w ? Math.round((h * iw) / w) : 0;
    const size = ih ? `-w ${iw} -h ${ih}` : "";
    const { out } = await this.sh(`snapshot_display -f ${WD}/s.jpeg ${size} -t jpeg >/dev/null 2>&1; cat ${WD}/s.jpeg; rm -f ${WD}/s.jpeg`, 20);
    if (out.length < 100 || out[0] !== 0xff || out[1] !== 0xd8) throw new ToolError("the screenshot failed; try again", "screenshot_failed");
    const dims = jpegSize(out) ?? { width: iw, height: ih };
    return {
      payload: { width: w || dims.width, height: h || dims.height, image_width: dims.width, image_height: dims.height,
        scale: w ? Number((w / dims.width).toFixed(4)) : 1 },
      image: out,
    };
  }

  async withPicture(result, want) {
    if (!want) return result;
    try {
      const s = await this.screenshot();
      result.payload.scale = s.payload.scale;
      result.images = [...(result.images ?? []), s.image];
    } catch (e) { result.payload.screenshot_error = e.message; }
    return result;
  }

  // ---- the tools ----

  async invoke(name, args) {
    const spec = SPECS[name];
    if (!spec) throw new ToolError(`unknown tool: ${name}`, "unknown_tool");
    if (!["phone_status", "phone_apps", "phone_takeback", "phone_handoff"].includes(name)) this.checkHandoff();
    const fn = this[`t_${name.slice(6)}`];
    let result = await fn.call(this, args);
    if (!result.payload) result = { payload: result };
    const unreadable = result.payload.snapshot && this.last && this.last.elements === 0 && !this.last.locked;
    return this.withPicture(result, args.screenshot === true || (unreadable && name !== "phone_screenshot"));
  }

  async t_status() {
    const r = await this.read();
    return {
      platform: "harmonyos",
      version: this.version,
      screen: r.screen,
      locked: Boolean(r.snap?.locked),
      ready: r.screen === "on" && Boolean(r.snap) && !r.snap.locked,
      display: r.snap ? { id: 0, width: r.snap.width, height: r.snap.height } : null,
      package: r.snap?.app ?? null,
      handed_off: this.handedOff?.package ?? null,
      daemon: this.getLink()?.version ?? null,
    };
  }

  async t_apps(args) {
    if (!this.apps || Date.now() - this.apps.at > 10 * 60_000) {
      const { text } = await this.sh("bm dump -a -l 2>/dev/null | cat", 30);
      const start = text.indexOf("[");
      let list;
      try { list = JSON.parse(text.slice(start)); } catch { throw new ToolError("the app list could not be read; try again", "failed"); }
      this.apps = { at: Date.now(), list: list.filter((a) => a.bundleName && a.label && !SYSTEM_UI.has(a.bundleName)) };
    }
    const query = String(args.query ?? "").toLowerCase();
    const blocked = this.blocked();
    const apps = this.apps.list
      .filter((a) => !query || a.label.toLowerCase().includes(query) || a.bundleName.toLowerCase().includes(query))
      .map((a) => ({ label: a.label, package: a.bundleName, ...(blocked.includes(a.bundleName) ? { blocked: true } : {}) }))
      .sort((a, b) => a.label.localeCompare(b.label));
    return { apps };
  }

  async t_snapshot() {
    const snap = await this.readyScreen();
    return { package: snap.app, snapshot: snap.text, ...(snap.busy ? { loading: true } : {}) };
  }

  async t_screenshot() {
    await this.readyScreen();
    const s = await this.screenshot();
    return { payload: s.payload, images: [s.image] };
  }

  async t_tap(args) { return this.pointAction(args, "click", "tapped"); }
  async t_long_press(args) { return this.pointAction(args, "longClick", "long-pressed"); }

  async pointAction(args, verb, word) {
    const before = await this.readyScreen({ recent: true });
    let x, y, what;
    if (args.ref !== undefined && args.ref !== null && args.ref !== "") {
      const hit = await this.locate(before, String(args.ref));
      if (!hit.info.enabled) throw new ToolError(`[${hit.ref}] is disabled`, "disabled");
      ({ x, y } = hit);
      what = `[${hit.ref}]${hit.info.name ? ` "${hit.info.name}"` : ""}`;
    } else if (Number.isFinite(args.x) && Number.isFinite(args.y)) {
      x = Math.round(args.x); y = Math.round(args.y);
      what = `${x},${y}`;
    } else {
      throw new ToolError("give ref, or x and y", "bad_request");
    }
    if (x < 0 || y < 0 || x >= before.width || y >= before.height) throw new ToolError(`${x},${y} is off the screen (${before.width}x${before.height})`, "bad_request");
    return this.act(`${word} ${what}`, this.last ?? before, `uitest uiInput ${verb} ${x} ${y}`);
  }

  async t_swipe(args) {
    const before = await this.readyScreen({ recent: true });
    const { width: w, height: h } = before;
    let x1, y1, x2, y2;
    const dir = String(args.direction ?? "").toLowerCase();
    if (dir) {
      // Across the middle of the largest list on screen (a two-pane layout has none in the screen's middle),
      // else across the middle of the screen.
      let box = [0, 0, w, h];
      let area = 0;
      for (const i of before.refs.values()) {
        if (i.role !== "list" || !i.bounds) continue;
        const [l, t, r, b] = [Math.max(i.bounds[0], 0), Math.max(i.bounds[1], 0), Math.min(i.bounds[2], w), Math.min(i.bounds[3], h)];
        const a = (r - l) * (b - t);
        if (a > area && r - l > w * 0.2 && b - t > h * 0.2) { area = a; box = [l, t, r, b]; }
      }
      const cx = Math.round((box[0] + box[2]) / 2), cy = Math.round((box[1] + box[3]) / 2);
      const dy = Math.round((box[3] - box[1]) * 0.3), dx = Math.round((box[2] - box[0]) * 0.3);
      const map = { up: [cx, cy + dy, cx, cy - dy], down: [cx, cy - dy, cx, cy + dy], left: [cx + dx, cy, cx - dx, cy], right: [cx - dx, cy, cx + dx, cy] };
      if (!map[dir]) throw new ToolError("direction is up, down, left or right", "bad_request");
      [x1, y1, x2, y2] = map[dir];
    } else if ([args.x1, args.y1, args.x2, args.y2].every(Number.isFinite)) {
      [x1, y1, x2, y2] = [args.x1, args.y1, args.x2, args.y2].map(Math.round);
    } else {
      throw new ToolError("give direction, or x1, y1, x2 and y2", "bad_request");
    }
    const ms = Math.min(Math.max(Number(args.duration_ms) || 300, 50), 5000);
    const dist = Math.hypot(x2 - x1, y2 - y1);
    const velocity = Math.min(Math.max(Math.round((dist / ms) * 1000), 200), 40000);
    return this.act(`swiped ${dir || `${x1},${y1} → ${x2},${y2}`}`, before, `uitest uiInput swipe ${x1} ${y1} ${x2} ${y2} ${velocity}`);
  }

  async t_type(args) {
    const text = String(args.text ?? "");
    let before = await this.readyScreen({ recent: true });
    let target = null;
    if (args.ref) {
      const hit = await this.locate(before, String(args.ref));
      target = hit;
      before = hit.snap;
    } else {
      const focused = [...before.refs.entries()].find(([, i]) => i.editable && /\(.*focused/.test(lineOf(before, i)));
      if (focused) target = { x: focused[1].x, y: focused[1].y, info: focused[1], ref: focused[0] };
    }
    // Select what is there and delete it, then type: inputText appends to what the field holds.
    const clear = "uitest uiInput keyEvent 2072 2017 >/dev/null 2>&1; uitest uiInput keyEvent 2055 >/dev/null 2>&1";
    const focus = target ? `uitest uiInput click ${target.x} ${target.y} >/dev/null 2>&1; sleep 0.3; ` : "";
    const type = text ? `; uitest uiInput text ${q(text)}` : "";
    const where = target ? `[${target.ref}]` : "the focused field";
    // Third-party keyboards (WeType, say) take injected Latin keys as pinyin and leave them in their candidate
    // bar. The system keyboard writes them as they are, so it stands in while typing and the owner's comes back.
    const ime = `O=$(ime -g 2>/dev/null | sed -n 's/.*is: \\([^,]*\\),.*/\\1/p'); ` +
      `if [ -n "$O" ] && [ "$O" != ${SYSTEM_IME} ]; then ime -s ${SYSTEM_IME} >/dev/null 2>&1 && sleep 0.5; fi; `;
    const restore = `; if [ -n "$O" ] && [ "$O" != ${SYSTEM_IME} ]; then sleep 0.2; ime -s "$O" >/dev/null 2>&1; fi`;
    return this.act(`typed into ${where}`, before, `${ime}${focus}${clear}${type}${restore}`, { expectChange: text.length > 0 });
  }

  async t_key(args) {
    const key = String(args.key ?? "").toLowerCase();
    const code = KEYS[key];
    if (!code) throw new ToolError("key is back, enter or home", "bad_request");
    const before = await this.readyScreen({ recent: true });
    return this.act(`pressed ${key}`, before, `uitest uiInput keyEvent ${code}`);
  }

  async t_launch(args) {
    const pkg = String(args.package ?? "").trim();
    if (!/^[A-Za-z0-9_.]+$/.test(pkg)) throw new ToolError("package is a bundle name, e.g. com.huawei.hmos.settings", "bad_request");
    this.checkBlocked(pkg);
    const before = await this.readyScreen({ recent: true });
    let ability = this.mainAbility.get(pkg);
    if (!ability) {
      const { text } = await this.sh(`bm dump -n ${q(pkg)} 2>/dev/null | grep -m1 -E '"mainAbility"|"mainElementName"'`, 15);
      ability = /:\s*"([^"]+)"/.exec(text)?.[1];
      if (!ability) throw new ToolError(`${pkg} is not installed, or has nothing to open; see phone_apps`, "not_found");
      this.mainAbility.set(pkg, ability);
    }
    // aa prints nothing and exits 0 without a terminal, whether or not the app started: the screen says.
    await this.sh(`aa start -b ${q(pkg)} -a ${q(ability)} >/dev/null 2>&1`, 15);
    const result = await this.waitForApp(pkg, before, `launched ${pkg}`);
    if (result.package !== pkg) throw new ToolError(`${pkg} did not come to the front; ${result.package ?? "nothing"} is there. Take a phone_snapshot`, "launch_failed");
    return result;
  }

  /** Reads until [pkg] is in front and its first screen has something on it, up to 8 s. */
  async waitForApp(pkg, before, done) {
    const deadline = Date.now() + 8000;
    let r = await this.read("sleep 0.5; ");
    while (Date.now() < deadline && r.snap && (r.snap.app !== pkg || r.snap.elements < 2 || r.snap.busy)) {
      await sleep(400);
      r = await this.read();
    }
    return this.payload(r, done, before);
  }

  async t_open_url(args) {
    const url = String(args.url ?? "").trim();
    if (!/^[a-z][a-z0-9+.-]*:/i.test(url)) throw new ToolError("url must be absolute, e.g. https://example.com", "bad_request");
    const before = await this.readyScreen();
    await this.sh(`aa start -A ohos.want.action.viewData -U ${q(url)} >/dev/null 2>&1`, 15);
    let r = await this.read("sleep 1; ");
    const deadline = Date.now() + 6000;
    while (Date.now() < deadline && r.snap && (r.snap.signature === before.signature || r.snap.busy)) {
      await sleep(400);
      r = await this.read();
    }
    return this.payload(r, `opened ${url}`, before);
  }

  async t_wait(args) {
    const target = String(args.target ?? "");
    const want = String(args.state ?? "visible").toLowerCase();
    if (want !== "visible" && want !== "gone") throw new ToolError("state is visible or gone", "bad_request");
    let match;
    try { match = parseSelector(target); } catch (e) { throw new ToolError(e.message, "bad_selector"); }
    const timeout = Math.min(Math.max(Number(args.timeout_ms) || 5000, 0), 20000);
    const deadline = Date.now() + timeout;
    for (;;) {
      const snap = await this.readyScreen();
      const found = match(snap.refs).length > 0;
      if (found === (want === "visible")) return { done: `${target} is ${want}`, package: snap.app, snapshot: snap.text };
      if (Date.now() >= deadline) {
        const e = new ToolError(`${target} was ${want === "visible" ? "not there" : "still there"} after ${timeout} ms`, "wait_timeout");
        throw e;
      }
      await sleep(300);
    }
  }

  async t_handoff() {
    if (this.handedOff) return { handed_off: this.handedOff.package, note: "already with the owner" };
    const r = await this.read();
    this.handedOff = { package: r.snap?.app ?? null, at: Date.now() };
    return {
      handed_off: this.handedOff.package,
      note: "The screen is the owner's now; nothing more is read or done on it. Tell them what is waiting for them, " +
        "and call phone_takeback once they say they are done.",
    };
  }

  async t_takeback() {
    const had = this.handedOff;
    this.handedOff = null;
    const snap = await this.readyScreen();
    return { done: had ? "took the screen back" : "nothing was handed off", package: snap.app, snapshot: snap.text };
  }
}

function lineOf(snap, info) {
  const at = `@${info.x},${info.y}`;
  return snap.text.split("\n").find((l) => l.includes(at)) ?? "";
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** Width and height from a JPEG's SOF marker. */
function jpegSize(buf) {
  let i = 2;
  while (i + 9 < buf.length) {
    if (buf[i] !== 0xff) return null;
    const marker = buf[i + 1];
    const len = buf.readUInt16BE(i + 2);
    if (marker >= 0xc0 && marker <= 0xcf && ![0xc4, 0xc8, 0xcc].includes(marker)) {
      return { height: buf.readUInt16BE(i + 5), width: buf.readUInt16BE(i + 7) };
    }
    i += 2 + len;
  }
  return null;
}
