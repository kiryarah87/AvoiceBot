#!/system/bin/sh
# Manual restart: adb shell "su -c 'sh /data/local/voicebot/restart.sh'"
sh /data/local/voicebot/vbsearch-start.sh
sh /data/local/voicebot/bridge-start.sh
sleep 3
/data/local/tmp/busybox64 wget -qO- http://127.0.0.1:8788/health; echo
/data/local/tmp/busybox64 wget -qO- http://127.0.0.1:8787/health; echo
