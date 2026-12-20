#!/system/bin/sh
# Epson EH-TW740 power control via Ugoos X5M Pro HDMI +5V regulator (gpio-455) and Android KEYCODE_SLEEP.
# Usage: projector-power.sh [on [--force] | off | status]

LOCK_DIR="/data/local/tmp/projector-power.lock"
LOCK_TS="$LOCK_DIR/ts"
LOCK_STALE_SEC=30
LOG="/data/local/voicebot/projector-wake.log"
LOG_MAX_BYTES=131072
HPD_PATH="/sys/class/amhdmitx/amhdmitx0/hpd_state"
REG_DRV="/sys/bus/platform/drivers/reg-fixed-voltage"
REG_DEV="fixed@hdmi5v_reg"
GPIO_NUM="455"
GPIO_DIR="/sys/class/gpio/gpio455"

log_msg() {
  ts="$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo 0)"
  line="$ts [projector-power] $*"
  echo "$line" >> "$LOG" 2>/dev/null || true
  if [ -f "$LOG" ]; then
    sz="$(stat -c %s "$LOG" 2>/dev/null || echo 0)"
    if [ "$sz" -gt "$LOG_MAX_BYTES" ]; then
      tail -n 200 "$LOG" > "$LOG.tmp" 2>/dev/null && mv -f "$LOG.tmp" "$LOG" 2>/dev/null || true
    fi
  fi
}

read_hpd() {
  if [ -r "$HPD_PATH" ]; then
    tr -d ' 
' < "$HPD_PATH" 2>/dev/null || echo "unknown"
  else
    echo "unknown"
  fi
}

read_wakefulness() {
  dumpsys power 2>/dev/null | grep -m1 'mWakefulness=' | sed 's/.*mWakefulness=//' | tr -d ' 
'
}

read_gpio455() {
  line="$(grep -E "gpio-${GPIO_NUM} " /sys/kernel/debug/gpio 2>/dev/null | head -n 1)"
  if [ -n "$line" ]; then
    echo "$line"
  elif [ -e "$REG_DRV/$REG_DEV" ]; then
    echo "regulator_bound ($REG_DEV)"
  else
    echo "regulator_unbound"
  fi
}

acquire_lock() {
  now="$(date +%s 2>/dev/null || echo 0)"
  if mkdir "$LOCK_DIR" 2>/dev/null; then
    echo "$now $$" > "$LOCK_TS" 2>/dev/null || true
    return 0
  fi
  if [ -f "$LOCK_TS" ]; then
    lts="$(awk '{print $1}' "$LOCK_TS" 2>/dev/null || echo 0)"
    age=$((now - lts))
    if [ "$age" -gt "$LOCK_STALE_SEC" ] || [ "$age" -lt 0 ]; then
      log_msg "removing stale lock (age=${age}s)"
      rm -rf "$LOCK_DIR" 2>/dev/null || true
      if mkdir "$LOCK_DIR" 2>/dev/null; then
        echo "$now $$" > "$LOCK_TS" 2>/dev/null || true
        return 0
      fi
    fi
  else
    sleep 1
    if [ -d "$LOCK_DIR" ] && [ ! -f "$LOCK_TS" ]; then
      rm -rf "$LOCK_DIR" 2>/dev/null || true
      if mkdir "$LOCK_DIR" 2>/dev/null; then
        echo "$now $$" > "$LOCK_TS" 2>/dev/null || true
        return 0
      fi
    fi
  fi
  return 1
}

release_lock() {
  rm -rf "$LOCK_DIR" 2>/dev/null || true
}

restore_hdmi5v() {
  if [ -d "$GPIO_DIR" ]; then
    echo high > "$GPIO_DIR/direction" 2>/dev/null || true
    echo "$GPIO_NUM" > /sys/class/gpio/unexport 2>/dev/null || true
  fi
  if [ ! -e "$REG_DRV/$REG_DEV" ]; then
    echo "$REG_DEV" > "$REG_DRV/bind" 2>/dev/null || true
  fi
}

CMD="${1:-status}"
FORCE=0
for arg in "$@"; do
  if [ "$arg" = "--force" ] || [ "$arg" = "-f" ]; then
    FORCE=1
  fi
done

case "$CMD" in
  status)
    echo "hpd_state=$(read_hpd)"
    echo "gpio455=$(read_gpio455)"
    echo "wakefulness=$(read_wakefulness)"
    exit 0
    ;;
  on)
    if ! acquire_lock; then
      log_msg "on skipped: lock busy"
      echo "busy"
      exit 0
    fi
    trap 'restore_hdmi5v; release_lock' EXIT INT TERM HUP
    hpd="$(read_hpd)"
    if [ "$hpd" = "1" ] && [ "$FORCE" -eq 0 ]; then
      log_msg "on skipped: hpd_state=1 (already on)"
      echo "already_on"
      exit 0
    fi
    log_msg "pulsing HDMI +5V (hpd_state=$hpd force=$FORCE)"
    if [ -e "$REG_DRV/$REG_DEV" ]; then
      echo "$REG_DEV" > "$REG_DRV/unbind"
    fi
    if [ ! -d "$GPIO_DIR" ]; then
      echo "$GPIO_NUM" > /sys/class/gpio/export
    fi
    echo low > "$GPIO_DIR/direction"
    sleep 3.5
    restore_hdmi5v
    log_msg "HDMI +5V pulse done (hpd_state=$(read_hpd))"
    echo "pulsed"
    exit 0
    ;;
  off)
    if ! acquire_lock; then
      log_msg "off skipped: lock busy"
      echo "busy"
      exit 0
    fi
    trap 'release_lock' EXIT INT TERM HUP
    log_msg "sending KEYCODE_SLEEP (223)"
    input keyevent 223
    echo "sleeping"
    exit 0
    ;;
  *)
    echo "Usage: $0 {on [--force]|off|status}" >&2
    exit 2
    ;;
esac
