# Miu Bridge for HarmonyOS

Lets an AI agent use the apps on a HarmonyOS phone, with the same tools, MCP address format and SDKs as the
Android app. Verified on a HUAWEI Pura X Max (HarmonyOS 7.0.0.111).

It is a **screen-on companion**, not a background robot: there is no background display, so the agent works on
the owner's own screen, which has to be on and unlocked. Actions refuse a lock screen or a dark screen
(`locked`, `screen_off`).

## How it fits together

```
agent ──MCP──▶ relay (hk.jinshang.ai, relay/selfhost) ──WebSocket──▶ harmony/host ──TLS line link──▶ shell daemon on the phone
                                                                      (tools run here)                (uitest, aa, bm as uid 2000)
```

- **app** (`app/`, ArkTS): connects to the phone's own hdcd over loopback (wireless debugging), gets a shell,
  pairs with the server, and starts the daemon. Needed again only after a reboot; opening it is idempotent.
  Includes an optional background watchdog toggle using a HarmonyOS `LOCATION` continuous task to check and
  restart the daemon every 45 s if it ever drops.
- **daemon** (`daemon/miu_daemon.sh`): an mksh coprocess around `openssl s_client`. One outbound TLS connection
  to port 443, upgraded from HTTP so it passes the reverse proxy; the server certificate is checked against
  the bundled ISRG roots. Runs commands one at a time.
- **host** (`host/`, Node): registers each phone with the relay as an ordinary phone and answers its MCP
  requests by running shell commands over the daemon's link. `phone_script` runs in QuickJS (WebAssembly).
  Because the tools run here, this server holds the agents' token: sealed (`e1.`) requests hide traffic from
  the relay process, not from this host.

## Differences from Android

| | |
| --- | --- |
| Screen | The owner's own; must be on and unlocked. The screen timeout is extended while an agent works and restored 10 min after its last call. |
| Reading | `uitest dumpLayout`, about 1.3 s on the unfolded screen; an action reuses a snapshot from the last 4 s and then takes one round trip (about 2.3 s at the server). |
| Success | uitest reports success for input that did not land, so results carry `changed` (screen before vs after). |
| Typing | Third-party keyboards take injected Latin keys as pinyin; the system keyboard stands in while typing and the owner's comes back. |
| `aa start` | Prints nothing and exits 0 without a terminal; launches are judged by the app in front. |
| Handoff | The owner already has the screen: `phone_handoff` stops all reading and acting until `phone_takeback`. |
| Skills, feedback, pacing | Not in this version. |

## Build and run

```sh
cd app && HDC_TARGET=<ip:port> ./build.sh install     # signing from DevEco Studio's .sign/ (not in git)
cd host && npm test
deploy/deploy.sh ubuntu@<server>                      # Caddy: add deploy/Caddyfile.snippet's /hm/* route once
```

Development without the server: run `relay/selfhost` and `host` locally (`DEV_TLS_PORT` for a self-signed
link port), `hdc rport tcp:9443 tcp:9443`, and start the app with
`aa start -b dev.miubridge.hdcpoc -a EntryAbility --ps server http://127.0.0.1:8789 --ps link 127.0.0.1:9443:none`
(after `hdc rport tcp:8789 tcp:8789`).

## Known limits

- Reboot ends the daemon; the owner opens the app once.
- The bundle name is still the proof of concept's (`dev.miubridge.hdcpoc`): the debug signing profile is bound to
  it and expires 2026-12-21. Release signing needs a new bundle name and profile.
- Whether a running daemon survives turning developer mode off is untested.
