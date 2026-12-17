#!/bin/sh
# deploy from laptop: ./tools/deploy.sh (run in ~/ugoos_ro/voicebot/bridge)
set -e
A="adb -s 192.168.1.202:5555"
$A shell "mkdir -p /data/local/tmp/vbdeploy"
$A push search/vbsearch.dex android/vbsearch-start.sh android/bridge-start.sh android/restart.sh android/voicebot-bridge.sh chroot/bridge.py /data/local/tmp/vbdeploy/ >/dev/null
$A shell "su -c 'D=/data/local/tmp/vbdeploy; mkdir -p /data/local/voicebot /data/local/debian64/opt/voicebot; cp \$D/vbsearch.dex \$D/vbsearch-start.sh \$D/bridge-start.sh \$D/restart.sh /data/local/voicebot/; cp \$D/bridge.py /data/local/debian64/opt/voicebot/bridge.py; cp \$D/voicebot-bridge.sh /data/adb/service.d/voicebot-bridge.sh; chmod 755 /data/local/voicebot/*.sh /data/adb/service.d/voicebot-bridge.sh; chmod 644 /data/local/voicebot/vbsearch.dex; chmod 700 /data/local/debian64/opt/voicebot; rm -rf \$D; ls -la /data/local/voicebot /data/adb/service.d'"
