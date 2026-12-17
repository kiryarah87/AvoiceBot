#!/bin/sh
# Print user messages captured by a debuggable voiceBot build.
set -eu
adb shell run-as dev.voicebot.tv cat files/voicebot/outbox.jsonl
