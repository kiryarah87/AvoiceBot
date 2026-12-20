#!/system/bin/sh
# Magisk service.d: start voiceBot search service + bridge + projector wake watcher after boot (127.0.0.1 only)
(
  until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 5; done
  sleep 30
  sh /data/local/voicebot/vbsearch-start.sh
  sh /data/local/voicebot/bridge-start.sh
  sh /data/local/voicebot/projector-wake-start.sh
) &
