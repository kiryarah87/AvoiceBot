#!/bin/sh
# Send a reply JSON file to a running voiceBot debug build.
# Usage: tools/inject-reply.sh [path/to/reply.json]
set -eu
ROOT=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
FILE=${1:-$ROOT/app/src/main/assets/sample-reply.json}
B64=$(base64 -w0 "$FILE")
adb shell am broadcast \
  -n dev.voicebot.tv/.debug.DebugBridgeReceiver \
  -a dev.voicebot.tv.action.INJECT_REPLY \
  --es reply_b64 "$B64"
