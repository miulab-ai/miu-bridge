#!/bin/sh
# HarmonyOS 熄屏 / 锁屏 uitest 探针（只读为主，不注入密码、不点 PIN 键盘）。
#
# 用法：
#   HDC_TARGET=192.168.71.26:33795 ./lock_screen_probe.sh capture <label>
#   HDC_TARGET=192.168.71.26:33795 ./lock_screen_probe.sh off
#   HDC_TARGET=192.168.71.26:33795 ./lock_screen_probe.sh pin
#   HDC_TARGET=192.168.71.26:33795 ./lock_screen_probe.sh virtual
#
# 说明：
# - capture 只抓 dumpLayout / screenCap / snapshot_display，不改手机状态。
# - off 会 power-shell suspend，抓一帧，然后 wakeup 再抓一帧；结束会 timeout -r。
#   如果手机设了 PIN，wakeup 后停在 PIN 界面是正常现象，请人工解锁。
# - pin 只提示你先把手机停在 PIN 界面，然后做同样的只读抓取；不输入任何按键。
# - virtual 只做只读探测（display 0/1、权限 token、aa 选项），不会创建屏幕。
# - 临时文件固定放 /data/local/tmp/mb2/（不使用其他会话的 l.json / s.jpeg）。
set -eu

HDC="${HDC:-$HOME/.local/bin/hdc}"
TARGET="${HDC_TARGET:-}"
D=/data/local/tmp/mb2
OUT="${OUT:-./lock-probe-$(date +%Y%m%d-%H%M%S)}"

if [ -z "$TARGET" ]; then
  echo "缺少 HDC_TARGET，例如：HDC_TARGET=192.168.71.26:33795 $0 capture on" >&2
  exit 2
fi
if [ ! -x "$HDC" ]; then
  echo "找不到 hdc：$HDC（用 HDC=/path/to/hdc 指定）" >&2
  exit 2
fi

h() { "$HDC" -t "$TARGET" shell "$1"; }

capture() {
  label="$1"
  echo "== capture: $label =="
  h "mkdir -p $D; date; cd $D; \
     uitest dumpLayout -p ${label}_layout.json; echo dump_rc=\$?; \
     uitest screenCap -p ${label}_screen.png; echo cap_rc=\$?; \
     snapshot_display -i 0 -f $D/${label}_snapshot.jpeg; echo snap_rc=\$?; \
     md5sum ${label}_layout.json ${label}_screen.png ${label}_snapshot.jpeg 2>/dev/null; \
     ls -l ${label}_layout.json ${label}_screen.png ${label}_snapshot.jpeg 2>/dev/null"
  mkdir -p "$OUT"
  for f in "${label}_layout.json" "${label}_screen.png" "${label}_snapshot.jpeg"; do
    "$HDC" -t "$TARGET" file recv "$D/$f" "$OUT/$f" >/dev/null 2>&1 \
      || echo "  (拉取失败，可能文件不存在: $f)"
  done
  echo "  已拉到 $OUT/"
}

cmd_capture() {
  [ $# -ge 1 ] || { echo "用法: $0 capture <label>" >&2; exit 2; }
  capture "$1"
}

cmd_off() {
  echo "== 熄屏 =="
  h "power-shell suspend; echo suspend_rc=\$?; sleep 2"
  capture off
  echo "== 唤醒（有 PIN 时会停在 PIN 界面）=="
  h "power-shell wakeup; echo wake_rc=\$?; sleep 2"
  capture wake
  h "power-shell timeout -r; echo timeout_restore_rc=\$?" >/dev/null
  echo "已执行 power-shell timeout -r"
}

cmd_pin() {
  printf '请先把手机锁屏并停在 PIN/密码输入界面，然后回车继续...'
  read -r _
  capture pin
}

cmd_virtual() {
  h "mkdir -p $D"
  echo "== uitest 版本 =="
  h "uitest --version"
  echo "== 当前支持的 displayId =="
  h "snapshot_display -i 0 -f $D/vd0.jpeg; echo d0_rc=\$?; \
     snapshot_display -i 1 -f $D/vd1.jpeg; echo d1_rc=\$?"
  echo "== uitest 对 display 0 / 1 =="
  h "uitest dumpLayout -d 0 -p $D/vd_d0.json; echo dump_d0_rc=\$?; \
     uitest dumpLayout -d 1 -p $D/vd_d1.json; echo dump_d1_rc=\$?; \
     uitest screenCap -d 1 -p $D/vd_cap1.png; echo cap_d1_rc=\$?; \
     uitest uiInput click 100 100 1; echo click_d1_rc=\$?"
  echo "== 虚拟屏权限持有者 =="
  h "echo ACCESS_VIRTUAL_SCREEN:; atm dump -t -p ohos.permission.ACCESS_VIRTUAL_SCREEN; \
     echo; echo CAPTURE_SCREEN:; atm dump -t -p ohos.permission.CAPTURE_SCREEN; echo"
  echo "== aa start 是否有 display 参数 =="
  h "strings /system/bin/aa 2>/dev/null | grep -E 'usage: aa start|device-id|--wl|--wt|--wh|--ww' | head -6"
  echo "== 显示管理服务 dump（shell 多半拿不到内容）=="
  h "hidumper -s 4607 -a '-a' 2>&1 | head -20"
}

case "${1:-}" in
  capture) shift; cmd_capture "$@" ;;
  off)     cmd_off ;;
  pin)     cmd_pin ;;
  virtual) cmd_virtual ;;
  *)
    echo "用法: HDC_TARGET=ip:port $0 <capture LABEL|off|pin|virtual>" >&2
    exit 2
    ;;
esac
