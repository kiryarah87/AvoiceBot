#!/system/bin/sh
# Root daemon on Ugoos X5M Pro:
# 1) Watches for Android Asleep/Dozing -> Awake transitions and wakes Epson EH-TW740 via projector-power.sh on
# 2) Listens on /data/local/debian64/tmp/projector.fifo for voice commands from bridge.py (on / on_force / off)

POWER_SH="/data/local/voicebot/projector-power.sh"
LOG="/data/local/voicebot/projector-wake.log"
LOG_MAX_BYTES=131072
FIFO="/data/local/debian64/tmp/projector.fifo"
HPD_PATH="/sys/class/amhdmitx/amhdmitx0/hpd_state"
PIDFILE="/data/local/tmp/projector-wake-watcher.pid"

log_msg() {
  ts="$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo 0)"
  echo "$ts [wake-watcher] $*" >> "$LOG" 2>/dev/null || true
  if [ -f "$LOG" ]; then
    sz="$(stat -c %s "$LOG" 2>/dev/null || echo 0)"
    if [ "$sz" -gt "$LOG_MAX_BYTES" ]; then
      tail -n 200 "$LOG" > "$LOG.tmp" 2>/dev/null && mv -f "$LOG.tmp" "$LOG" 2>/dev/null || true
    fi
  fi
}

read_hpd() {
  tr -d ' 
' < "$HPD_PATH" 2>/dev/null || echo "unknown"
}

read_wakefulness() {
  dumpsys power 2>/dev/null | grep -m1 'mWakefulness=' | sed 's/.*mWakefulness=//' | tr -d ' 
'
}

trigger_wake_if_needed() {
  src="$1"
  sleep 1
  hpd="$(read_hpd)"
  if [ "$hpd" = "0" ]; then
    log_msg "wake detected ($src), hpd_state=0 -> running projector-power.sh on"
    sh "$POWER_SH" on >/dev/null 2>&1
  else
    log_msg "wake detected ($src), hpd_state=$hpd -> skip pulse"
  fi
}

if [ -f "$PIDFILE" ]; then
  oldpid="$(cat "$PIDFILE" 2>/dev/null)"
  if [ -n "$oldpid" ] && [ "$oldpid" != "$$" ] && kill -0 "$oldpid" 2>/dev/null; then
    log_msg "already running (pid=$oldpid), exiting"
    exit 0
  fi
fi
echo "$$" > "$PIDFILE"

mkdir -p /data/local/debian64/tmp 2>/dev/null || true
rm -f "$FIFO" 2>/dev/null || true
mkfifo "$FIFO" 2>/dev/null || /data/local/tmp/busybox64 mkfifo "$FIFO"
chmod 666 "$FIFO" 2>/dev/null || true

CHILD_PIDS=""
cleanup() {
  for p in $CHILD_PIDS; do
    kill "$p" 2>/dev/null || true
  done
  rm -f "$PIDFILE" 2>/dev/null || true
  log_msg "stopped (pid=$$)"
  exit 0
}
trap cleanup INT TERM HUP EXIT

log_msg "started (pid=$$, wakefulness=$(read_wakefulness), hpd_state=$(read_hpd))"

# Loop A: FIFO command listener for bridge.py (0% CPU while blocked on read)
(
  while true; do
    if [ ! -p "$FIFO" ]; then
      rm -f "$FIFO" 2>/dev/null || true
      mkfifo "$FIFO" 2>/dev/null || /data/local/tmp/busybox64 mkfifo "$FIFO"
      chmod 666 "$FIFO" 2>/dev/null || true
    fi
    while IFS= read -r cmd; do
      case "$cmd" in
        on)
          log_msg "fifo cmd: on"
          sh "$POWER_SH" on >/dev/null 2>&1 &
          ;;
        on_force)
          log_msg "fifo cmd: on --force"
          sh "$POWER_SH" on --force >/dev/null 2>&1 &
          ;;
        off)
          log_msg "fifo cmd: off (delay 1.5s)"
          ( sleep 1.5; sh "$POWER_SH" off >/dev/null 2>&1 ) &
          ;;
        *)
          [ -n "$cmd" ] && log_msg "fifo unknown cmd: $cmd"
          ;;
      esac
    done < "$FIFO"
    sleep 0.2
  done
) &
CHILD_PIDS="$CHILD_PIDS $!"

# Loop B: event-driven logcat watcher on screen_toggled (0% CPU while idle)
(
  last_screen=""
  while true; do
    logcat -b events -T 1 -v raw -s screen_toggled 2>/dev/null | while IFS= read -r val; do
      val="$(echo "$val" | tr -d ' 
')"
      case "$val" in
        0)
          last_screen="0"
          log_msg "event: screen_toggled=0"
          ;;
        1)
          if [ "$last_screen" = "0" ]; then
            last_screen="1"
            trigger_wake_if_needed "screen_toggled" &
          else
            last_screen="1"
          fi
          ;;
      esac
    done
    sleep 3
  done
) &
CHILD_PIDS="$CHILD_PIDS $!"

# Loop C: lightweight safety-net poll of mWakefulness (catches deep sleep resume if logcat drops)
prev_wake="$(read_wakefulness)"
while true; do
  sleep 4
  cur_wake="$(read_wakefulness)"
  if [ -n "$cur_wake" ] && [ "$cur_wake" != "$prev_wake" ]; then
    log_msg "wakefulness transition: $prev_wake -> $cur_wake"
    if [ "$cur_wake" = "Awake" ] && { [ "$prev_wake" = "Asleep" ] || [ "$prev_wake" = "Dozing" ]; }; then
      trigger_wake_if_needed "dumpsys_power" &
    fi
    prev_wake="$cur_wake"
  fi
done
