#!/bin/sh
# Emulator helper: ui.sh tap "Text" | shot name | list
S="adb -s ${SERIAL:-emulator-5580}"
dump() { $S exec-out uiautomator dump /dev/tty 2>/dev/null | tr '>' '\n'; }
case $1 in
  tap) xy=$(dump | grep -F "text=\"$2" | awk -v e="text=\"$2\"" 'index($0,e){print;x=1;exit} {l=l?l:$0} END{if(!x)print l}' | sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
       [ -n "$xy" ] && $S shell input tap $xy || { echo "no: $2"; exit 1; } ;;
  shot) $S exec-out screencap -p > ".hqc/out/$2.png" ;;
  list) dump | grep -oE ' text="[^"]+"' ;;
esac
