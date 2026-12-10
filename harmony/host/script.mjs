/**
 * phone_script: runs an agent's JavaScript that calls the phone tools, so many steps take one round
 * trip. On Android the script runs in a WebView on the phone; here the tools run on this server, so the
 * script does too, in QuickJS compiled to WebAssembly: no Node APIs, no network, no files, a memory
 * limit and a deadline. Its only way out is call(), which goes through the same tool handler as a
 * single tool call. The prelude matches the Android app's (core/ScriptRunner.kt).
 */
import { newAsyncContext, shouldInterruptAfterDeadline } from "quickjs-emscripten";

export const TOOL = "phone_script";
const MAX_OUTPUT = 20_000;
const MAX_IMAGES = 4;
const TIMEOUT_MS = 120_000;

export const SPEC = {
  description: "Run JavaScript that calls the other phone tools, so many steps take one round trip. In the script: " +
    "call(name, args) runs a tool and returns its result object, and throws if the tool fails; findRef(snapshot, /pattern/) " +
    "returns the ref of the first matching snapshot line; print(value) adds a line to the output; sleep(ms) waits. " +
    "Only what you print, and the script's return value, comes back. " +
    "Example: call('phone_launch',{package:'com.huawei.hmos.settings'}); const r = call('phone_tap',{ref:'text=WLAN'}); print(r.snapshot). " +
    "call('phone_screenshot',{}) adds a picture to the result (at most 4). Tool calls are real and are not undone if the " +
    "script fails. Limit 120 seconds.",
  required: { code: { type: "string", description: "The JavaScript to run. Plain statements; `return x` ends the script with a value." } },
  timeoutMs: 130_000,
};

export const GUIDE = `
## Many steps in one call

Prefer \`phone_script\` over calling individual tools one turn at a time. \`phone_script\` runs JavaScript that calls
the other tools: one script does every step you can already plan and returns only what it prints, which is much
faster and keeps long snapshots out of your context.

- Put in as many steps as you can plan now: one action on an unfamiliar screen, the whole flow on a known one.
  Stop to look only when what you see would change what you do next.
- \`call(name, args)\` runs a tool and returns its result; it throws if the tool fails. The JavaScript SDK's
  \`phone\` object works too, without \`await\`: \`phone.tap('text=Send')\`, \`phone.type('hello', 'role=input')\`.
- Name elements with selectors, which need no snapshot. Every action returns a \`snapshot\` string;
  \`findRef(snapshot, /pattern/)\` gives the ref of its first matching line, or null.
- \`phone_launch\` returns when the app's first screen is there. Content that loads later needs
  \`call('phone_wait', {target: ...})\` before you read or tap it.
- \`print(value)\` adds to the output, \`sleep(ms)\` waits, \`return value\` ends the script. End by printing what
  you need next: the facts you were after, or the lines you will act on.
- Steps already done are not undone when a script fails; the error says how many succeeded and carries what
  was printed, so print progress as you go.
`;

const PRELUDE = `
function findRef(snapshot, pattern) {
  var lines = String(snapshot || '').split('\\n');
  for (var i = 0; i < lines.length; i++) {
    if (pattern.test ? pattern.test(lines[i]) : lines[i].indexOf(pattern) >= 0) {
      var m = lines[i].match(/\\[(e\\d+)\\]/);
      if (m) return m[1];
    }
  }
  return null;
}
function call(name, args) {
  var r = JSON.parse(__call(String(name), JSON.stringify(args || {})));
  if (!r.ok) { var e = new Error(name + ': ' + r.error); e.code = r.code; throw e; }
  return r.result;
}
function __screen(r) {
  if (r && typeof r.snapshot === 'string') {
    r.text = r.snapshot;
    r.lines = r.snapshot.split('\\n').slice(1);
    r.find = function (pattern) { return findRef(r.lines.join('\\n'), pattern instanceof RegExp ? pattern : new RegExp(pattern)); };
    r.texts = function () { return r.lines.map(function (l) { var m = l.match(/"([^"]*)"/); return m ? m[1] : undefined; }).filter(function (t) { return t !== undefined; }); };
  }
  return r;
}
function __target(t) { return typeof t === 'string' ? {ref: t} : (t || {}); }
function __opts(args, opts) { if (opts && opts.screenshot) args.screenshot = true; return args; }
var phone = {
  call: function (name, args) { return call(name, args); },
  apps: function (query) { return call('phone_apps', {query: query}).apps || []; },
  status: function () { return call('phone_status', {}); },
  snapshot: function (opts) { return __screen(call('phone_snapshot', __opts({}, opts))); },
  screenshot: function () { return call('phone_screenshot', {}); },
  wait: function (target, o) {
    o = o || {};
    return __screen(call('phone_wait', __opts({target: target, state: o.state || 'visible', timeout_ms: o.timeoutMs || 5000}, o)));
  },
  launch: function (pkg, opts) { return __screen(call('phone_launch', __opts({package: pkg}, opts))); },
  openUrl: function (url, opts) { return __screen(call('phone_open_url', __opts({url: url}, opts))); },
  tap: function (target, opts) { return __screen(call('phone_tap', __opts(__target(target), opts))); },
  longPress: function (target, opts) { return __screen(call('phone_long_press', __opts(__target(target), opts))); },
  swipe: function (how, opts) { return __screen(call('phone_swipe', __opts(typeof how === 'string' ? {direction: how} : (how || {}), opts))); },
  type: function (text, target, opts) { return __screen(call('phone_type', __opts(target ? {text: text, ref: target} : {text: text}, opts))); },
  key: function (key, opts) { return __screen(call('phone_key', __opts({key: key}, opts))); },
  handoff: function () { return call('phone_handoff', {}); },
  takeback: function () { return __screen(call('phone_takeback', {})); },
  script: function () { throw new Error('a script cannot start another script'); },
};
function print() {
  __print(Array.prototype.map.call(arguments, function (v) { return typeof v === 'string' ? v : JSON.stringify(v); }).join(' '));
}
function sleep(ms) { __sleep(ms | 0); }
`;

/**
 * Runs [code]. [invoke](name, args) runs one tool and resolves {payload, images} or throws {message, code}.
 * Resolves {output, error, code, images, calls}.
 */
export async function runScript(code, invoke, { timeoutMs = TIMEOUT_MS } = {}) {
  const vm = await newAsyncContext();
  const deadline = Date.now() + timeoutMs;
  vm.runtime.setMemoryLimit(64 * 1024 * 1024);
  vm.runtime.setMaxStackSize(1024 * 1024);
  vm.runtime.setInterruptHandler(shouldInterruptAfterDeadline(deadline));
  let output = "";
  const images = [];
  let calls = 0;
  let stopped = false;
  const print = (s) => { if (output.length < MAX_OUTPUT) output += s + "\n"; };

  const callFn = vm.newAsyncifiedFunction("__call", async (nameH, argsH) => {
    const name = vm.getString(nameH);
    const fail = (error, code = "failed") => vm.newString(JSON.stringify({ ok: false, error, code }));
    if (stopped || Date.now() > deadline) return fail("the script ran out of time", "timeout");
    if (name === TOOL) return fail(`${name} cannot be called from a script`);
    let args;
    try { args = JSON.parse(vm.getString(argsH)); } catch { return fail("arguments must be an object"); }
    if (!args || typeof args !== "object" || Array.isArray(args)) return fail("arguments must be an object");
    try {
      const r = await invoke(name, args);
      calls++;
      if (r.images?.length) {
        if (images.length < MAX_IMAGES) { images.push(r.images[0]); r.payload.image = images.length; }
        else if (name === "phone_screenshot") return fail(`a script can return at most ${MAX_IMAGES} screenshots`, "too_many_screenshots");
      }
      return vm.newString(JSON.stringify({ ok: true, result: r.payload }));
    } catch (e) {
      return fail(e.message ?? String(e), e.code ?? "failed");
    }
  });
  callFn.consume((f) => vm.setProp(vm.global, "__call", f));
  const printFn = vm.newFunction("__print", (h) => { print(vm.getString(h)); });
  printFn.consume((f) => vm.setProp(vm.global, "__print", f));
  const sleepFn = vm.newAsyncifiedFunction("__sleep", async (h) => {
    const ms = Math.min(Math.max(vm.getNumber(h), 0), 10_000, Math.max(0, deadline - Date.now()));
    await new Promise((r) => setTimeout(r, ms));
  });
  sleepFn.consume((f) => vm.setProp(vm.global, "__sleep", f));

  let error = null;
  let errorCode = null;
  try {
    vm.unwrapResult(await vm.evalCodeAsync(PRELUDE, "prelude.js")).dispose();
    // Wrapped in a function so `return x` ends the script; JSON.stringify keeps the source from breaking out.
    const wrapped = `(function(){ var __f = new Function(${JSON.stringify(code)}); var __v = __f(); if (__v !== undefined) print(__v); })()`;
    const result = await vm.evalCodeAsync(wrapped, "script.js");
    if (result.error) {
      const e = vm.dump(result.error);
      result.error.dispose();
      error = typeof e === "object" && e ? String(e.message ?? e.name ?? JSON.stringify(e)) : String(e);
      errorCode = typeof e === "object" && e?.code ? String(e.code) : null;
      if (Date.now() > deadline) { error = `timed out after ${timeoutMs / 1000} s; tool calls already made are not undone`; errorCode = "timeout"; }
    } else {
      result.value.dispose();
    }
  } catch (e) {
    error = e.message ?? String(e);
  } finally {
    stopped = true;
    try { vm.dispose(); } catch { /* an interrupted asyncified call can leave handles; the VM goes either way */ }
  }
  return { output: output.slice(0, MAX_OUTPUT), error, code: errorCode, images, calls };
}
