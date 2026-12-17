#!/bin/bash
# usage: phrase.sh "<фраза>" <shotname> [wait_s]
A="adb -s 192.168.1.202:5555"
OUT=~/ugoos_ro/voicebot/bridge_shots; mkdir -p $OUT
P=$($A shell "dumpsys media_session | grep -c 'state=PLAYING'" | tr -d '\r')
if [ "$P" != "0" ]; then echo "PLAYING - abort"; exit 3; fi
$A shell "dumpsys activity activities | grep -i topResumed"
$A shell "am start-foreground-service -n dev.voicebot.tv/.overlay.ChatOverlayService -a dev.voicebot.tv.action.SHOW" >/dev/null
sleep 2
$A shell "am broadcast -n dev.voicebot.tv/.debug.DebugBridgeReceiver -a dev.voicebot.tv.action.INJECT_USER --es text '$1'" >/dev/null
sleep ${3:-6}
$A shell "screencap -p /sdcard/vb_shot.png" && $A pull /sdcard/vb_shot.png $OUT/$2.png >/dev/null && $A shell "rm /sdcard/vb_shot.png"
$A shell "su -c 'tail -2 /data/local/debian64/var/log/voicebot-bridge.log'"
echo "shot $OUT/$2.png"
