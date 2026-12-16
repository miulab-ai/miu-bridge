# miu-bridge

Drive the owner's logged-in Android apps from Node.js async scripts on a background display the
owner does not see. Call `help()` or `help("phone.tap")` inside a script for full signatures and
error codes.

## Core contract & run

```bash
miu-bridge nodejs <<'EOF'
let s = await phone.openUrl("...");
for (let i = 0; i < 4 && !/编辑于|天前/.test(s.text); i++) s = await phone.swipe("up");
console.log(s.lines.filter((l) => /编辑于|天前|评论/.test(l)).join("\n"));
EOF
```

- Runs inside an async body on this host (`-e '<code>'`, `file.mjs`, `--timeout 600` default 300 s;
  dynamic `await import("node:fs/promises")`, not static `import`). Fresh process per run (phone
  state persists, JS variables do not) — chain multi-step flows in one script; log only what you need.
- **Every action waits to settle (up to ~4.5 s) and returns the new `Screen`** — no post-action
  `sleep()` or redundant `snapshot()`.

## API & `Screen`

- Look: `status()`, `apps(word?)`, `snapshot(opts?)`, `screenshot(opts?)`
- Act: `launch(pkg, opts?)`, `openUrl(url, opts?)`, `tap(target, opts?)`, `longPress(target, opts?)`,
  `type(text, target?, opts?)` (replaces input; `{ insert: true }` inserts at cursor without clearing),
  `swipe(dir | coords, opts?)` (`"up"` scrolls down), `key("back"|"enter"|"home", opts?)`,
  `wait(target, { state?: "visible"|"gone", timeoutMs?, screenshot? })`
- Media / handoff / device: `record(s)` (1–60 s `.mp4` w/ app audio), `listen(s)` (1–120 s `.m4a`),
  `handoff()`, `takeback()`, `script(js)`, `notes()` / `readNotes` / `learn` / `forget`,
  `shell(cmd, { timeoutS? })` -> `{ exit_code, output, truncated? }` (opt-in `sh -c` as uid 2000;
  off by default — check `status().shell`, throws `shell_disabled` when off)
- `Screen`: `.text`, `.lines` (`[e5] role "label" @x,y #id` in phone px), `.texts()`, `.find(regex)`,
  `.package`, `.done`, `.changed`, `.verified`, `.black`, `.warning`, `.notice`, `.loading`,
  `.restarted`, `.protected`, `.screenshot`.
- **Targets**: ref `"e12"` (~2 ms live refresh while on screen), selector (`text=X`, `text="X"`,
  `id=X`, `role=button[name="X"]`, optional ` >> nth=N`; auto-waits 3 s, must match 1), or `{ x, y }`.
- **Screenshots**: pass `{ screenshot: true }` on any action (auto-returned when no element tree).
  `shot` has `{ width, height, scale }`, `await shot.save("/abs/path.jpg")`, `shot.at(px, py)`; across
  turns, tap image pixels directly via `{ x: Math.round(px * scale), y: Math.round(py * scale) }`.

## Limits & errors (`PhoneError { code, message }`)

- `.warning`: rate-limit / verification detected — stop acting and hand off.
- `.protected`: `FLAG_SECURE` window — black screenshot/video, input refused (elements still read);
  only `phone.handoff()` on the phone's own screen works.
- `owner_busy`: owner operating hand-off link; reads work, input refused until 20 s idle.
- `phone_locked`: locked on Android ≤12. On Android 13+, regular apps still run while locked, but OS
  permission/security dialogs need the main screen unlocked.
- `.restarted`: background display restarted after idle — launch app again.
- `blocked_app` / `paced` / `shell_disabled`: owner-blocked app / human-tempo cap / Shell access off
  in Miu Bridge settings menu (ask the owner to enable if needed).
- Calls carry a `request_id`, so SDK retries never double-tap. `help("errors")` lists all codes.

## Audio & hand-off

- **Audio**: background apps never sound on the phone speaker; use `record(s)` / `listen(s)` and
  `await clip.save("/abs/path")`. `clip.sound` is false if silent; other phone calls wait while recording.
- **Physical hand-off**: `handoff()` moves the front app to the phone's own screen for owner steps
  (login/payment/verification); `takeback()` brings it back and returns its screen.
