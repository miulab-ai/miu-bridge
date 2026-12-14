# miu-bridge

Operate the apps on the owner's Android phone from a Node.js async script. Apps run on a background
display the owner does not see, with their logged-in accounts. Call `help()` or `help("phone.tap")`
inside a script for full signatures and error codes.

## Run scripts

```bash
miu-bridge nodejs <<'EOF'
let s = await phone.openUrl("...");
const body = s.texts().find((t) => t.length > 80);
for (let i = 0; i < 4 && !/Published|编辑于|天前/.test(s.text); i++) {
  s = await phone.swipe("up");
}
console.log(body, "\n---", s.lines.filter((l) => /Published|编辑于|天前|评论/.test(l)).join("\n"));
EOF
```

`-e '<code>'`, `file.mjs`, and `--timeout 600` (default 300 s) also work. Scripts run inside an
async function body on this machine (top-level `await` works; load Node modules with
`const fs = await import("node:fs/promises")`, not static `import ... from ...`). Each invocation
is a fresh Node process (the phone stays as it is; JS variables do not) and costs one full turn, so
chain a multi-step flow (open, wait, swipe loop, filter `s.lines`, `key("back")`) in one script.
Nothing is printed unless logged; every `console.log(screen)` dumps the full tree. `phone` is the
only entrance.

## The phone

- Looking: `status()`, `apps(word?)`, `snapshot(opts?)`, `screenshot()`
- Navigating: `launch(package, opts?)`, `openUrl(url, opts?)`, `key("back" | "enter" | "home", opts?)`
- Acting: `tap(target, opts?)`, `longPress(target, opts?)`, `type(text, target?, opts?)`, `swipe(dir | coords, opts?)`
- Waiting: `wait(target, { state?: "visible" | "gone", timeoutMs?, screenshot? })`
- Audio/video: `record(seconds)` (1–60 s `.mp4` with app sound), `listen(seconds)` (1–120 s `.m4a`)
- Owner hand-off: `handoff()`, `takeback()`
- App notes on phone: `notes()`, `readNotes(name)`, `learn(name, fact, opts?)`, `forget(name, fact)`
- On-phone batch: `script(js)`

Every action waits for the screen to settle (up to ~4.5 s if a spinner appears) and **returns the new
`Screen`** directly — do not follow an action with a fixed `sleep()` or a redundant `snapshot()`.
`Screen` fields: `.text`, `.lines`, `.texts()`, `.find(regex)` (ref), `.package`, `.done`, `.changed`
(`false` when neither tree nor screenshot changed), `.verified` (`type()` read-back), `.black` (all-black
screenshot), `.warning`, `.notice`, `.loading`, `.restarted`, `.protected`, `.screenshot`. Each line has
`[e5] role "label" @x,y #id` where `@x,y` is already in phone pixels. `type(text, target?)` replaces the
input's text; `swipe("up")` scrolls down.

## Elements, screenshots, and sound

- **Refs & selectors**: A ref (`"e12"`) refreshes its live node directly (~2 ms) as long as it stays on
  screen. A selector needs no prior snapshot (`text=Send`, `text="Send"`, `id=send_btn`,
  `role=button[name="Send"]`, optional ` >> nth=N`), waits up to 3 s, and must match one element.
- **Screenshots (`{ screenshot: true }`)**: Apps with no element tree return `.screenshot` automatically;
  any action (`launch`, `tap`, `swipe`, `snapshot`) accepts `{ screenshot: true }` in the same call.
  `shot` has `{ width, height, scale }`, `await shot.save("/abs/path.jpg")`, and `shot.at(x, y)`.
  Because `scale` is fixed for the display, later turns can tap image pixels `(px, py)` directly via
  `phone.tap({ x: Math.round(px * scale), y: Math.round(py * scale) }, { screenshot: true })` without
  calling `snapshot({ screenshot: true })` first just to get `shot.at()`.
- **Sound**: Background-display apps never play on the phone speaker. Use `record(s)` / `listen(s)` and
  `await clip.save("/abs/path.mp4")`; `clip.sound` is false if silent. Other phone calls wait while recording.

## Handing an app to the owner

`await phone.handoff()` moves the app in front to the phone's own screen, for a step that is the
owner's (a login, a payment, a verification). The phone is in the owner's hand, so nothing else is
needed to reach them. `await phone.takeback()` brings the app back as they left it and returns its
screen.

## Limits, refusals, and errors

- `blocked_app`: blocked by the owner (`apps()` marks it). `phone_locked`: locked on Android ≤12.
  On Android 13+, regular apps still run when `status().locked` is true, but OS permission/security
  dialogs (e.g. MIUI "unlock to grant") require the phone's main screen to be unlocked first.
- `paced`: account apps are held to a human tempo and capped per streak of new screens.
- `.warning`: rate-limit or verification screen detected — stop acting and hand off.
- `.restarted`: background display restarted after idle; apps were closed, launch again.
- `.protected`: front window has `FLAG_SECURE` — black in screenshots/hand-off video and refuses
  injected taps/keys (elements still read); only `phone.handoff()` on the phone's own screen works.
- `owner_busy`: the owner is operating the display through a hand-off link; reading works, input is
  refused until 20 s after their last touch.
- Failed calls throw `PhoneError` (`code: message`); `help("errors")` lists all codes. Calls carry a
  `request_id`, so SDK retries on timeout never double-tap.
