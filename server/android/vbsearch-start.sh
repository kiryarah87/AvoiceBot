#!/system/bin/sh
# Starts the voiceBot app-search service (root, Android side) on 127.0.0.1:8788
DEX=/data/local/voicebot/vbsearch.dex
LOG=/data/local/voicebot/vbsearch.log
pkill -f 'VbSearch 8788' 2>/dev/null
CLASSPATH=$DEX nohup nice -n 10 app_process /system/bin VbSearch 8788 >> $LOG 2>&1 &
