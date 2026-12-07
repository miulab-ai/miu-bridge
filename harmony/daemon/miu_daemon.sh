#!/bin/sh
# Miu Bridge daemon for HarmonyOS. Runs as the shell user (uid 2000), started by the app through the
# phone's own hdcd and detached with setsid, so it outlives the app being frozen or closed.
#
#   miu_daemon.sh ensure   start it with $WD/config.new, unless the same version and config already run
#   miu_daemon.sh run      the daemon itself (what ensure starts)
#   miu_daemon.sh stop     stop a running daemon
#
# config: one line, "<host> <port> <phone-id> <link-key> <verify>", verify = ca (check the server's
# certificate against $WD/ca.pem) or none (development against a self-signed server). It is read from
# a file so the link key never shows in ps.
#
# The link: one TLS connection made by openssl s_client, run as an mksh coprocess (|&): `read -p`
# reads from the server, `>&p` writes to it. No fifo (SELinux denies opening one in /data/local/tmp),
# no `read -t` (a timeout closes the coprocess). It starts as an HTTP request upgraded to a plain line
# protocol, so it passes through the server's HTTPS port and reverse proxy:
#
#   phone -> host   HELLO <version> <pid>
#   host  -> phone  CMD <id> <timeout-s> <base64-cmd>   phone runs it with sh -c, one at a time
#   phone -> host   CHUNK <id> <base64>  ...  END <id> <exit-code>
#   host  -> phone  PING                                phone answers ALIVE <epoch>
#
# Only tools that ship with HarmonyOS: sh (mksh), openssl, base64, timeout, setsid, sed, date, kill.
VERSION=2
WD="${MIU_WD:-/data/local/tmp/miu-bridge}"
LOG="$WD/daemon.log"
PIDFILE="$WD/daemon.pid"

log() { printf '%s %s\n' "$(date '+%m-%d %H:%M:%S')" "$*" >> "$LOG"; }

running() {
  OLD="$(cat "$PIDFILE" 2>/dev/null)"
  [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null
}

stop_old() {
  if running; then
    # setsid made it a group leader: the group takes its s_client and watchdog along.
    kill -TERM -- "-$OLD" 2>/dev/null || kill "$OLD" 2>/dev/null
    sleep 1
    kill -KILL -- "-$OLD" 2>/dev/null
  fi
  rm -f "$PIDFILE"
}

case "${1:-}" in
  stop)
    stop_old
    echo STOPPED
    exit 0
    ;;
  ensure)
    mkdir -p "$WD" || exit 1
    [ -f "$WD/config.new" ] || { echo "NO-CONFIG"; exit 1; }
    if running && [ "$(cat "$WD/daemon.version" 2>/dev/null)" = "$VERSION" ] && cmp -s "$WD/config.new" "$WD/config"; then
      rm -f "$WD/config.new"
      echo "RUNNING $OLD"
      exit 0
    fi
    stop_old
    mv "$WD/config.new" "$WD/config"
    chmod 600 "$WD/config"
    echo "$VERSION" > "$WD/daemon.version"
    # Trim the log now and then; nothing else rotates it.
    [ -f "$LOG" ] && [ "$(wc -c < "$LOG")" -gt 200000 ] && mv "$LOG" "$LOG.1"
    setsid sh "$WD/miu_daemon.sh" run </dev/null >/dev/null 2>&1 &
    sleep 1
    if running; then echo "STARTED $OLD"; else echo "FAILED"; tail -5 "$LOG" 2>/dev/null; exit 1; fi
    exit 0
    ;;
  run) ;;
  *) echo "usage: miu_daemon.sh ensure|run|stop"; exit 2 ;;
esac

cd "$WD" || exit 1
if running && [ "$OLD" != "$$" ]; then log "already running pid=$OLD"; exit 0; fi
echo $$ > "$PIDFILE"
read -r HOST PORT PHONE KEY VERIFY < "$WD/config" || { log "no config"; exit 1; }
log "daemon v$VERSION start pid=$$ host=$HOST:$PORT verify=$VERIFY"

TLSOPTS=""
if [ "$VERIFY" = "ca" ]; then TLSOPTS="-CAfile $WD/ca.pem -verify_return_error -verify_hostname $HOST"; fi

send() { print -p -r -- "$1" || return 1; }

BACKOFF=2
while :; do
  # Stop when another daemon took over (a newer version, or a new pairing).
  [ "$(cat "$PIDFILE" 2>/dev/null)" = "$$" ] || { log "replaced; exiting"; exit 0; }
  log "connecting"
  # -ign_eof: without it this openssl build exits about a second after its stdin closes.
  openssl s_client -quiet -ign_eof $TLSOPTS -connect "$HOST:$PORT" -servername "$HOST" 2>>"$LOG" |&
  CPID=$!

  # A connection can hang half-open (TCP up, nothing comes back). The watchdog kills s_client if the
  # upgrade has not been answered in 45 s; the stamp keeps a late watchdog off a later connection.
  STAMP="$$-$(date +%s)"
  echo "$STAMP" > "$WD/connect.stamp"
  ( sleep 45; [ "$(cat "$WD/connect.stamp" 2>/dev/null)" = "$STAMP" ] && kill "$CPID" 2>/dev/null ) &
  WPID=$!

  ok=0
  if send "GET /hm/link HTTP/1.1"$'\r' && send "Host: $HOST"$'\r' && send "Connection: Upgrade"$'\r' &&
     send "Upgrade: miu-line"$'\r' && send "X-Phone-Id: $PHONE"$'\r' && send "X-Link-Key: $KEY"$'\r' && send $'\r'; then
    IFS= read -r -p status
    case "$status" in
      "HTTP/1.1 101"*) ok=1 ;;
    esac
    # The rest of the response head, up to its empty line.
    while [ "$ok" = 1 ] && IFS= read -r -p h; do
      h="${h%$'\r'}"
      [ -z "$h" ] && break
    done
  fi
  echo "done-$STAMP" > "$WD/connect.stamp"
  kill "$WPID" 2>/dev/null

  if [ "$ok" != 1 ]; then
    log "upgrade refused: ${status:-no answer}"
    kill "$CPID" 2>/dev/null; wait "$CPID" 2>/dev/null
    # A refused key will not start working by itself; slow down until the app pairs again.
    case "$status" in *" 403"*|*" 404"*) BACKOFF=60 ;; esac
    sleep "$BACKOFF"
    [ "$BACKOFF" -lt 60 ] && BACKOFF=$((BACKOFF * 2))
    continue
  fi
  BACKOFF=2
  log "linked"
  send "HELLO $VERSION $$" || { kill "$CPID" 2>/dev/null; sleep 2; continue; }

  while IFS= read -r -p line; do
    case "$line" in
      PING*)
        send "ALIVE $(date +%s)" || break
        ;;
      CMD\ *)
        set -- $line
        id="$2"; secs="$3"; b64="$4"
        cmd="$(printf '%s' "$b64" | base64 -d 2>/dev/null)"
        [ -z "$cmd" ] && cmd=':'
        # Streamed through base64 straight into the coprocess: a shell variable truncates near 128 KB.
        {
          { timeout "$secs" sh -c "$cmd" </dev/null 2>&1; echo $? > "$WD/rc"; } | base64 -w 30000 | while IFS= read -r chunk; do
            printf 'CHUNK %s %s\n' "$id" "$chunk"
          done
          printf 'END %s %s\n' "$id" "$(cat "$WD/rc" 2>/dev/null)"
        } >&p || break
        ;;
      *) : ;;
    esac
  done

  log "link closed"
  kill "$CPID" 2>/dev/null
  wait "$CPID" 2>/dev/null
  sleep 2
done
