#!/usr/bin/env node
// `miu-bridge`: the command an agent runs from its shell to operate the owner's Android phone.
//
//   miu-bridge skill                       the guide for agents
//   miu-bridge nodejs [file] [-e code]     run a script; it sees `phone` (the SDK's Phone), help(), sleep()
//   miu-bridge status | apps [word]
//
// It is the SDK (miu-bridge.mjs, next to this file) with an entrance: the same Phone, the same
// methods, nothing renamed. A host that keeps the phone's token to itself embeds it with
// main(argv, { transport }) and carries the calls its own way (see Phone's `transport`).
import fs from "node:fs";
import { fileURLToPath } from "node:url";
import { Phone, PhoneError, Recording, Screen } from "./miu-bridge.mjs";

const HELP = {
  "phone.status": "await phone.status() -> the phone's state without touching it: locked, ready, display, main_display (display 0 + foreground app), package, restarted, version.",
  "phone.apps": "await phone.apps(word?) -> [{ label, package, blocked? }]: launchable apps, all or those matching a word.",
  "phone.launch": "await phone.launch(package, { screenshot?, display? }) -> Screen. Opens the app on the background display (or foreground screen with display: \"main\"); returns once its first screen is there.",
  "phone.openUrl": "await phone.openUrl(url, { screenshot?, display? }) -> Screen. Opens a link with the app that handles it.",
  "phone.snapshot": "await phone.snapshot({ screenshot?, display? }) -> Screen: the current screen as text, and its picture in the same call when asked. Pass display: \"main\" for the foreground screen (display 0).",
  "phone.screenshot": "await phone.screenshot({ display? }) -> Screenshot { width, height, scale, save(path), at(x, y) }.",
  "phone.tap": 'await phone.tap(target, { screenshot?, display? }) -> Screen. target: a ref ("e12"), a selector, or a point { x, y } in the phone\'s pixels (the @x,y of an element line; from a picture, shot.at(x, y)).',
  "phone.longPress": "await phone.longPress(target, { screenshot?, display? }) -> Screen",
  "phone.swipe": 'await phone.swipe("up" | "down" | "left" | "right", { screenshot?, display? }) -> Screen: "up" shows what is further down. Or { x1, y1, x2, y2, duration_ms? } in the phone\'s pixels.',
  "phone.type": "await phone.type(text, target?, { screenshot?, display? }) -> Screen. Replaces the text of the input (the focused one, or target).",
  "phone.key": 'await phone.key("back" | "enter" | "home", { screenshot?, display? }) -> Screen',
  "phone.wait": 'await phone.wait(target, { state?: "visible" | "gone", timeoutMs?: 5000, screenshot?, display? }) -> Screen',
  "phone.record": "await phone.record(seconds) -> Recording { mime, seconds, sound, save(path) }: an .mp4 of the background display with its apps' sound, 1–60 s. Apps there never sound on the phone itself; this is how you hear them.",
  "phone.listen": "await phone.listen(seconds) -> Recording: only the apps' sound, as an .m4a, 1–120 s. save(\"/absolute/path.m4a\").",
  "phone.handoff": "await phone.handoff(): the app in front moves to the phone's own screen, for the owner to do a step (a login, a payment, a verification).",
  "phone.takeback": "await phone.takeback() -> Screen: the app comes back as the owner left it.",
  "phone.script": "await phone.script(js) -> its output. Runs steps on the phone itself in one request; inside it: call(name, args), print(x), sleep(ms).",
  "phone.notes": "await phone.notes() -> what agents have noted about apps on this phone; readNotes(name), learn(name, fact, { description?, replaces? }), forget(name, fact).",
  "phone.call": "await phone.call(tool, args) -> { data, images, media }: any tool by its name.",
  "Screen": 'What every action returns. .text: one line per element, `[e5] button "Send" @540,1620 #send_btn`; .lines; .texts(); .find(regex) -> a ref; .package; .done; .changed (true/false/null); .verified (true/false/null on type); .black; .warning; .notice; .loading; .restarted; .protected; .screenshot (when asked for, and unasked when the app exposes no elements).',
  "Screenshot": "{ width, height, scale, black, notice }; await shot.save(\"/absolute/path.jpg\"); shot.at(x, y) -> { x, y }: a point of the picture as the phone's own point, for tap, longPress and swipe.",
  "selectors": 'A ref from the latest screen: "e12" (it keeps working while the element is there). text=Send (contains), text="Send" (exact), id=send_btn, role=button[name="Send"], each optionally followed by " >> nth=N". A selector needs no screen read, must match one element (the error lists several), and is waited for up to 3 seconds.',
  "errors": "PhoneError { message, code }. Codes: owner_busy (the owner is operating the display through a hand-off link: read, and act again once they have left it 20 s), phone_locked, display_not_ready, helper_failed, reader_unavailable, not_found, ambiguous, not_actionable, wait_timeout, timeout, relay_timeout, paced, quota_exceeded, blocked_app, not_installed, on_main_display, phone_offline, unreachable, unauthorized, not_connected, bad_request, unknown_tool, script_error, failed.",
};

const show = (v) => (typeof v === "string" ? v : v instanceof Screen ? [v.done && `done: ${typeof v.done === "string" ? v.done : JSON.stringify(v.done)}${v.changed === false ? " (no change)" : ""}${v.verified === false ? " (unverified)" : ""}`, v.warning && `WARNING: ${v.warning}`, v.notice && `notice: ${v.notice}`, v.loading && "still loading", v.text || "[this app exposes no elements: go by .screenshot]", v.screenshot && `[screenshot: ${v.screenshot.width}×${v.screenshot.height}, scale=${v.screenshot.scale.toFixed(3)}${v.screenshot.black ? ", BLACK FRAME" : ""}; save with .screenshot.save(path); image (x,y) -> phone {x: Math.round(x*scale), y: Math.round(y*scale)} or shot.at(x, y)]`].filter(Boolean).join("\n")  : v instanceof Recording ? `[recording: ${v.mime}, ${v.seconds} s, ${v.bytes?.length ?? 0} bytes${v.sound ? ", with sound" : ", no sound"}; save it with .save("/absolute/path")]${v.notice ? `\nnotice: ${v.notice}` : ""}` : JSON.stringify(v, null, 2));

/** Runs the command line. `transport` and `name` are for a host that embeds this (see the top of the file). */
export async function main(argv, { transport, name = "miu-bridge" } = {}) {
  const args = [...argv];
  const flag = (...names) => { for (const n of names) { const i = args.indexOf(n); if (i >= 0) { const v = args[i + 1]; args.splice(i, 2); return v; } } return undefined; };
  const timeout = Number(flag("--timeout")) || 300;
  const inline = flag("-e", "--eval");
  const [cmd, ...rest] = args;
  const out = (text) => process.stdout.write(String(text) + "\n");
  process.stdout.on("error", () => {});   // `… | head` closes the pipe early; the script still runs to its end
  const fail = (e) => { out(e instanceof PhoneError ? `${e.code}: ${e.message}` : `error: ${e?.stack || e}`); return 1; };
  let made = null;
  const phone = () => (made ??= new Phone(transport ? { transport } : {}));

  if (cmd === "skill") { out(fs.readFileSync(new URL("./skill.md", import.meta.url), "utf8").replaceAll("miu-bridge nodejs", `${name} nodejs`)); return 0; }
  if (cmd === "status") { try { out(show(await phone().status())); return 0; } catch (e) { return fail(e); } }
  if (cmd === "apps") { try { out((await phone().apps(rest[0])).map((a) => `${a.package}  ${a.label}${a.blocked ? "  (blocked by the owner)" : ""}`).join("\n")); return 0; } catch (e) { return fail(e); } }
  if (cmd === "nodejs") {
    const code = inline ?? (rest[0] ? fs.readFileSync(rest[0], "utf8") : process.stdin.isTTY ? "" : fs.readFileSync(0, "utf8"));
    if (!code.trim()) { process.stderr.write(`${name} nodejs: give a script on stdin, as a file, or with -e\n`); return 2; }
    const log = (...a) => out(a.map(show).join(" "));
    const help = (topic) => { const keys = topic && HELP[topic] ? [topic] : Object.keys(HELP).filter((k) => !topic || k.toLowerCase().includes(String(topic).toLowerCase())); out((keys.length ? keys : Object.keys(HELP)).map((k) => `${k}\n  ${HELP[k]}`).join("\n")); };
    const AsyncFunction = (async () => {}).constructor;
    let timer;
    try {
      let p;
      try { p = phone(); } catch (e) { return fail(e); }
      await Promise.race([
        new AsyncFunction("phone", "help", "sleep", "PhoneError", "console", code)(p, help, (ms) => new Promise((r) => setTimeout(r, ms)), PhoneError, { log, error: log, warn: log, info: log }),
        new Promise((_, reject) => { timer = setTimeout(() => reject(new PhoneError(`the script ran longer than ${timeout} s and was stopped; what it had done stays done. Split it into shorter scripts, or pass --timeout.`, "timeout")), timeout * 1000); }),
      ]);
      return 0;
    } catch (e) { return fail(e); } finally { clearTimeout(timer); }
  }
  out(`${name} <command>

  skill                    the guide for agents: read it once before the first script
  nodejs [file] [-e code] [--timeout s]
                           run a script (a file, -e, or stdin) against \`phone\`:
                             ${name} nodejs <<'EOF'
                             const screen = await phone.launch("com.android.settings");
                             console.log(screen);
                             EOF
  status                   the phone's state, without touching it
  apps [word]              launchable apps and their package names`);
  return cmd && cmd !== "help" && cmd !== "--help" ? 2 : 0;
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) process.exit(await main(process.argv.slice(2)));
