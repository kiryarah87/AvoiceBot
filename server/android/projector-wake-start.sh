#!/system/bin/sh
# Starts the Epson projector auto-wake watcher & FIFO command daemon (root, Android side).
PIDFILE="/data/local/tmp/projector-wake-watcher.pid"
if [ -f "$PIDFILE" ]; then
  oldpid="$(cat "$PIDFILE" 2>/dev/null)"
  [ -n "$oldpid" ] && kill "$oldpid" 2>/dev/null
fi
pkill -f '/data/local/voicebot/projector-wake-watcher.sh' 2>/dev/null
sleep 1
nohup nice -n 10 sh /data/local/voicebot/projector-wake-watcher.sh >/dev/null 2>&1 &
