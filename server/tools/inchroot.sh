#!/bin/sh
# usage: inchroot.sh <local script> : push script and run it as root inside the Debian chroot
A="adb -s 192.168.1.202:5555"
$A push "$1" /data/local/tmp/vb_run.sh >/dev/null
$A shell "su -c 'cp /data/local/tmp/vb_run.sh /data/local/debian64/tmp/vb_run.sh; rm /data/local/tmp/vb_run.sh; cd /; nice -n 10 /data/local/debian64-enter.sh bash /tmp/vb_run.sh'"
