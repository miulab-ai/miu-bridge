#!/bin/sh
# Builds the signed HAP. Signing material stays out of git: DevEco Studio writes it to .sign/sign-config.json5
# (and ~/.ohos/config); this merges it into build-profile.json5 for the build only.
#
#   ./build.sh            build entry-default-signed.hap
#   ./build.sh install    build, then install on the phone (HDC_TARGET=ip:port)
set -eu
cd "$(dirname "$0")"
C=/Applications/DevEco-Studio.app/Contents
RAW=entry/src/main/resources/rawfile
cp ../daemon/miu_daemon.sh "$RAW/miu_daemon.sh"
cp ../daemon/ca.pem "$RAW/ca.pem"

cp build-profile.json5 .build-profile.orig
trap 'mv .build-profile.orig build-profile.json5' EXIT
node -e '
const fs = require("fs");
const parse = (s) => Function("return (" + s + ")")();
const profile = parse(fs.readFileSync("build-profile.json5", "utf8"));
const sign = parse(fs.readFileSync(".sign/sign-config.json5", "utf8"));
profile.app.signingConfigs = sign.signingConfigs;
fs.writeFileSync("build-profile.json5", JSON.stringify(profile, null, 2));
'
DEVECO_SDK_HOME=$C/sdk PATH=$C/tools/node/bin:$C/tools/hvigor/bin:$PATH \
  hvigorw assembleHap --mode module -p product=default -p buildMode=debug --no-daemon
HAP=entry/build/default/outputs/default/entry-default-signed.hap
ls -l "$HAP"
if [ "${1:-}" = install ]; then
  "${HDC:-$HOME/.local/bin/hdc}" ${HDC_TARGET:+-t "$HDC_TARGET"} install -r "$HAP"
fi
