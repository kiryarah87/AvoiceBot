#!/bin/bash
# control_test.sh - check the VbSearch /control endpoints on the Ugoos box (run on the Omarchy laptop).
#
#   ./control_test.sh                 safe: /health, /apps, search "Матрица", /control?action=status, bad-argument checks.
#                                     Sends NO keys and does not touch playback.
#   ./control_test.sh full            also exercises playback/volume/seek. Refuses if something is already PLAYING
#                                     (someone is watching) unless FORCE=1. Starts nothing itself: run it while a
#                                     test video is paused/playing in the player you want to check.
#   ./control_test.sh call 'action=media&cmd=pause'   one raw /control call (URL-encoded query), prints JSON + time.
#
# /control calls change what is on screen only in "full" mode or with explicit "call".
A="adb -s ${DEV:-192.168.1.202:5555}"
BB=/data/local/tmp/busybox64     # busybox wget is what restart.sh uses to hit 8788/8787
BASE=http://127.0.0.1:8788

get() { # get <path?query>
  local t0 t1 out
  t0=$(date +%s%3N)
  out=$($A shell "$BB wget -q -T 8 -O- '$BASE$1'" | tr -d '\r')
  t1=$(date +%s%3N)
  printf '%-58s %5s ms  %s\n' "$1" "$((t1 - t0))" "$out"
}

$A get-state >/dev/null 2>&1 || { echo "device not reachable via adb"; exit 2; }

case "${1:-safe}" in
  call)
    [ -n "$2" ] || { echo "usage: $0 call 'action=...'"; exit 1; }
    get "/control?$2" ;;
  safe)
    get /health
    get /apps | cut -c1-200
    get "/search?q=%D0%9C%D0%B0%D1%82%D1%80%D0%B8%D1%86%D0%B0&limit=3" | cut -c1-300
    echo "--- status (x3, timing)"
    get "/control?action=status"; get "/control?action=status"; get "/control?action=status"
    echo "--- argument checks (no side effects)"
    get "/control?action=bogus"
    get "/control?action=media&cmd=bogus"
    get "/control?action=seek"
    get "/control?action=seek&delta_ms=abc"
    get "/control?action=volume&dir=sideways"
    get "/control?action=key&code=abc"
    get "/control?action=subtitles&on=1"
    echo "--- dumpsys media_session (for comparison)"
    $A shell "dumpsys media_session | grep -E 'Media button session is|package=|state=PlaybackState|metadata:'" | tr -d '\r' ;;
  full)
    P=$($A shell "dumpsys media_session | grep -c 'state=PlaybackState {state=PLAYING'" | tr -d '\r')
    if [ "$P" != "0" ] && [ "${FORCE:-0}" != "1" ]; then echo "PLAYING - abort (set FORCE=1 to override)"; exit 3; fi
    get "/control?action=status"
    for c in pause play play-pause play; do get "/control?action=media&cmd=$c"; sleep 1; get "/control?action=status"; done
    get "/control?action=seek&delta_ms=30000"; sleep 1; get "/control?action=status"
    get "/control?action=seek&delta_ms=-10000"; sleep 1; get "/control?action=status"
    get "/control?action=seek&to_ms=60000"; sleep 1; get "/control?action=status"
    get "/control?action=media&cmd=next"; sleep 2; get "/control?action=status"
    get "/control?action=media&cmd=previous"; sleep 2; get "/control?action=status"
    get "/control?action=volume&dir=up&steps=1"; get "/control?action=volume&dir=down&steps=1"
    get "/control?action=volume&dir=mute"; get "/control?action=volume&dir=unmute"
    get "/control?action=media&cmd=pause"
    get "/control?action=status" ;;
  *) echo "usage: $0 [safe|full|call '<query>']"; exit 1 ;;
esac
