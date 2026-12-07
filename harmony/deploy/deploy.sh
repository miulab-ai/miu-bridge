#!/bin/sh
# Copies the host to the relay's server and restarts it. First time: creates the user, data dir and unit.
# Caddy is not touched; add Caddyfile.snippet's /hm/* route by hand once.
#   ./deploy.sh ubuntu@<server>
set -eu
SERVER="${1:?usage: deploy.sh user@server}"
cd "$(dirname "$0")/.."
(cd host && npm ci --omit=dev --no-audit --no-fund >/dev/null)
# The server has node but no npm; the dependencies are plain JavaScript and WebAssembly, so they travel as they are.
COPYFILE_DISABLE=1 tar czf - --no-xattrs --exclude '*.db*' --exclude test host | ssh "$SERVER" 'rm -rf /tmp/miu-harmony-host && mkdir -p /tmp/miu-harmony-host && tar xzf - -C /tmp/miu-harmony-host'
scp -q deploy/miu-harmony.service "$SERVER":/tmp/miu-harmony.service
ssh "$SERVER" 'set -e
  id miu-harmony >/dev/null 2>&1 || sudo useradd --system --no-create-home --shell /usr/sbin/nologin miu-harmony
  sudo install -d -o miu-harmony -g miu-harmony -m 700 /var/lib/miu-harmony
  sudo mkdir -p /opt/miu-harmony
  sudo rm -rf /opt/miu-harmony/host.new && sudo mv /tmp/miu-harmony-host/host /opt/miu-harmony/host.new
  sudo chown -R root:root /opt/miu-harmony/host.new
  sudo rm -rf /opt/miu-harmony/host.old && { [ -d /opt/miu-harmony/host ] && sudo mv /opt/miu-harmony/host /opt/miu-harmony/host.old || true; }
  sudo mv /opt/miu-harmony/host.new /opt/miu-harmony/host
  sudo install -m 644 /tmp/miu-harmony.service /etc/systemd/system/miu-harmony.service
  sudo systemctl daemon-reload
  sudo systemctl enable --now miu-harmony >/dev/null 2>&1
  sudo systemctl restart miu-harmony
  sleep 2
  systemctl is-active miu-harmony
  curl -s http://127.0.0.1:8789/hm/'
