# miu-bridge

Operate the apps on the owner's Android phone from a script. The apps run on a background display
the owner does not see, with the accounts the owner is logged in to. Call `help()` or
`help("phone.tap")` in a script to print signatures and options of what is named below; it prints
by itself.

## Run scripts

```bash
miu-bridge nodejs <<'EOF'
const screen = await phone.launch("com.android.settings");
console.log(screen);
await phone.tap("text=Network");
console.log(await phone.wait("text=Wi-Fi"));
EOF
```

`miu-bridge nodejs -e '<code>'` and `miu-bridge nodejs file.mjs` also work; `--timeout 600` raises
the 300-second limit of one script.

The script runs in Node.js (ESM) on this machine, not on the phone: `await import("node:fs/promises")`
and the like work. Every invocation is a new process and a separate tool call: the phone stays as it
is, JavaScript variables do not. Nothing is printed unless the script prints it, and every
`console.log(screen)` prints the full element tree into output. A multi-step flow (wait, loop
`swipe("up")` until a target line appears, filter `screen.lines` before printing, `key("back")`) can
run in one script:

```bash
miu-bridge nodejs <<'EOF'
await phone.openUrl("...");
await new Promise((r) => setTimeout(r, 2500));
let s = await phone.snapshot();
const body = s.texts().find((t) => t.length > 80);
for (let i = 0; i < 4 && !/Published|编辑于|天前/.test(s.text); i++) {
  s = await phone.swipe("up");
}
console.log(body, "\n---", s.lines.filter((l) => /Published|编辑于|天前|评论/.test(l)).join("\n"));
EOF
```

`phone` is the only entrance to the phone; only what is listed here exists.

## The phone

- Looking: `status()`, `apps(word?)`, `snapshot()`, `screenshot()`
- Getting somewhere: `launch(package)`, `openUrl(url)`, `key("back" | "enter" | "home")`
- Acting: `tap(target)`, `longPress(target)`, `type(text, target?)`, `swipe(direction)`
- Waiting: `wait(target, { state?: "visible" | "gone", timeoutMs? })`
- The owner: `handoff()`, `takeback()`
- Notes about apps on this phone: `notes()`, `readNotes(name)`, `learn(name, fact)`, `forget(name, fact)`
- Many steps in one request, run on the phone: `script(js)`

Every action returns a `Screen`, the screen after it. `console.log(screen)` prints it:

```
com.android.settings
[e5] button "Network & internet" @540,620 #network
[e6] text "Wi-Fi, mobile, hotspot" @540,680
```

The first line is the app in front; then one line per element: ref, role, `"label"`, `@x,y` (its
centre, in the phone's pixels), `#id`. A `Screen` also has `.text`, `.lines`, `.texts()`,
`.find(regex)` (a ref), `.package`, `.done`, `.warning`, `.notice`, `.loading`, `.restarted`, `.protected`,
`.screenshot`.

`type(text, target?)` replaces the text of an input. `swipe("up")` shows what is further down.
`launch()` returns once the app's first screen is there; an action waits out a loading indicator
it started (about 6 s at most), and `.loading` says the screen was still loading after that.

## Two ways to work on a screen

### By elements: refs and selectors

- A ref from the latest screen: `"e12"`. It keeps working after the screen changes as long as
  the element is there.
- A selector, which needs no screen read: `text=Send` (contains), `text="Send"` (exact),
  `id=send_btn`, `role=button[name="Send"]`, optionally followed by ` >> nth=N`. It must match
  exactly one element; when several match, the error lists them. It is waited for up to 3 seconds.

### By sight: screenshot and points

Some apps expose few or no elements (chat apps, mini programs, maps, games). A `Screen` of such
an app comes with its picture without being asked; any action takes `{ screenshot: true }` to get
the picture of the new screen in the same call.

```js
const screen = await phone.snapshot({ screenshot: true });
const shot = screen.screenshot;                    // { width, height, scale }
await shot.save("/absolute/path/screen.jpg");      // look at it with an image-viewing tool
await phone.tap(shot.at(420, 260));                // a point of the picture
```

`shot.at(x, y)` turns a point of the picture into the phone's own point, which is what `tap`,
`longPress` and `swipe({ x1, y1, x2, y2 })` take. The `@x,y` in an element line is already the
phone's own point.

### By ear: record and listen

Apps on the background display never sound on the phone's speaker (their sound is taken off it).
To hear what a video or a voice message says, record it:

```js
const clip = await phone.record(15);               // .mp4: the picture with the apps' sound, 1–60 s
await clip.save("/absolute/path/clip.mp4");
const sound = await phone.listen(30);              // .m4a: only the sound, 1–120 s
await sound.save("/absolute/path/sound.m4a");
```

`clip.sound` is false when no app there could be heard. Other phone calls wait while it records.

## Handing an app to the owner

`await phone.handoff()` moves the app in front to the phone's own screen, for a step that is the
owner's (a login, a payment, a verification). The phone is in the owner's hand, so nothing else is
needed to reach them. `await phone.takeback()` brings the app back as they left it and returns its
screen.

## What the phone refuses or slows

- Apps the owner has blocked (`blocked_app`); `apps()` marks them.
- A locked phone, on Android 12 and earlier (`phone_locked`).
- In apps with an account behind them, actions are held to a human tempo, and after many screens
  in a row the phone refuses to go further in that app for a while (`paced`).
- A `Screen` with `.warning` set shows a rate-limit or verification screen of the app.
- A `Screen` with `.restarted` set means the background display was restarted and the apps on it
  were closed.
- A `Screen` with `.protected` set (and a `.notice` saying so) has a window in front that the app
  protects from capture, as many sign-in and payment pages do. On the background display it is
  black in screenshots and in a hand-off link's video, and taps and keys do not reach it; its
  elements still read. Only the phone's own screen shows and operates it (`phone.handoff()`).

- `owner_busy`: the owner is operating the background display through a hand-off link. Reading it
  works; taps, typing and launching are refused until they have left it alone for 20 seconds.

## Errors

A failed call throws a `PhoneError`; an uncaught one ends the script and prints `code: message`.
The message says what the situation is and what can be done; `help("errors")` lists the codes.
A call that got no answer is sent again by the SDK with the same request id, and the phone answers
a repeat with its first result, so a retried tap is not a second tap.
