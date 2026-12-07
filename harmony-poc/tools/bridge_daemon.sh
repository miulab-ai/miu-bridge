#!/bin/sh
# Phone-side agent daemon. Runs as uid=2000(shell) after being detached with setsid.
#
#   bridge_daemon.sh <relay-host> <relay-port> <token> [workdir]
#
# It keeps ONE long-lived, full-duplex TLS connection to the relay.  HarmonyOS
# /bin/sh is mksh, which has coprocesses, so s_client is started with `|&`:
# `read -p` reads commands from it and `print -p` writes results back.  That
# avoids both a fifo (SELinux denies opening one under /data/local/tmp) and a
# `tail -F` feeder (1 s polling, ~1 s extra per command).
#
# Do NOT use `read -t` here: in mksh a timeout closes the coprocess, after which
# `print -p` silently does nothing.  Liveness is driven by the relay, which
# sends PING every 5 s; the phone answers ALIVE.  That also keeps the Railway
# TCP proxy from dropping an idle-in-one-direction connection (~15 s).
#
# Wire format (one line per message, \n terminated):
#   BIDI <token>            first line, identifies this connection
#   CMD <id> <base64-cmd>   relay -> phone
#   PING                    relay -> phone keepalive
#   OUT <id> <base64-out>   phone -> relay
#   ALIVE <epoch>           phone -> relay heartbeat
#
# Only tools that ship with HarmonyOS are used: sh (mksh), openssl, base64,
# timeout, printf, date.
set -u

HOST="${1:?host}"
PORT="${2:?port}"
TOKEN="${3:?token}"
WD="${4:-/data/local/tmp/miu-bridge}"

mkdir -p "$WD" 2>/dev/null || exit 1
cd "$WD" || exit 1

LOG="$WD/daemon.log"
PIDFILE="$WD/daemon.pid"

# The app may call the bootstrap on every foreground; starting twice would race
# for the same relay slot, so a live pidfile wins.
if [ -f "$PIDFILE" ]; then
  OLD="$(cat "$PIDFILE" 2>/dev/null)"
  if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then
    log "already running pid=$OLD"
    exit 0
  fi
fi
echo $$ > "$PIDFILE"

log() { printf '%s %s\n' "$(date '+%m-%d %H:%M:%S')" "$*" >> "$LOG"; }
log "daemon start pid=$$ host=$HOST port=$PORT"

# Send one line to the relay.  Returns non-zero when the coprocess is gone.
send() { print -p "$1" || return 1; }

while :; do
  log "bidi connecting"
  # -quiet does NOT imply -ign_eof in this OpenSSL build; without the explicit
  # flag s_client exits as soon as its stdin closes (~1 s).  No `timeout`
  # wrapper: killing it can orphan the openssl child, which then keeps a dead
  # relay connection open and competes with the next daemon.
  openssl s_client -quiet -ign_eof -connect "$HOST:$PORT" -servername "$HOST" 2>>"$LOG" |&
  CPID=$!

  # The relay normally answers BIDI with OK at once, but a Railway TCP proxy
  # reconnect can leave the TCP socket ESTABLISHED while the backend never
  # forwards anything.  A watchdog kills such a stuck s_client after 45 s; the
  # stamp file keeps a late sleep from killing a later, healthy connection.
  STAMP="$$-$(date +%s)"
  printf '%s\n' "$STAMP" > "$WD/connect.stamp"
  ( sleep 45; [ "$(cat "$WD/connect.stamp" 2>/dev/null)" = "$STAMP" ] && kill "$CPID" 2>/dev/null ) &
  WPID=$!

  send "BIDI $TOKEN" || { kill "$CPID" 2>/dev/null; kill "$WPID" 2>/dev/null; sleep 2; continue; }
  IFS= read -r -p line
  rc=$?
  printf 'connected-%s\n' "$STAMP" > "$WD/connect.stamp"
  kill "$WPID" 2>/dev/null
  if [ "$rc" -ne 0 ] || [ "$line" != "OK" ]; then
    log "no OK (rc=$rc line=$line), retry"
    kill "$CPID" 2>/dev/null
    wait "$CPID" 2>/dev/null
    sleep 2
    continue
  fi

  send "ALIVE $(date +%s)" || { kill "$CPID" 2>/dev/null; sleep 2; continue; }

  while :; do
    IFS= read -r -p line
    rc=$?
    [ "$rc" -ne 0 ] && break
    case "$line" in
      PING*)
        send "ALIVE $(date +%s)" || break
        ;;
      CMD\ *)
        rest="${line#CMD }"
        id="${rest%% *}"
        b64="${rest#* }"
        cmd="$(printf '%s' "$b64" | base64 -d 2>/dev/null)"
        [ -z "$cmd" ] && cmd=':'
        # Stream the output through base64 straight into the coprocess.  Keeping
        # it in a shell variable truncates at ~128 KB in mksh, which silently
        # lost larger results (e.g. a screenshot's base64).
        {
          timeout 60 sh -c "$cmd" 2>&1 | base64 -w 30000 | while IFS= read -r chunk; do
            printf 'CHUNK %s %s\n' "$id" "$chunk"
          done
          printf 'END %s\n' "$id"
        } >&p || break
        ;;
      *) : ;;
    esac
  done

  log "bidi disconnected, retry"
  kill "$CPID" 2>/dev/null
  wait "$CPID" 2>/dev/null
  sleep 2
done
