#!/system/bin/sh
# Starts the voiceBot bridge (python3 in the Debian arm64 chroot) on 127.0.0.1:8787, low priority.
pkill -f '/opt/voicebot/bridge.py' 2>/dev/null
sleep 1
nohup nice -n 10 /data/local/debian64-enter.sh python3 /opt/voicebot/bridge.py > /data/local/voicebot/bridge.out 2>&1 &
