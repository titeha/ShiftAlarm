#!/usr/bin/env bash
# Враппер adb для проекта ShiftAlarm (см. SKILL.md рядом).
# Сам ставит полный путь к adb и MSYS_NO_PATHCONV=1 — в Git Bash иначе ломаются пути /sdcard/...
#
# Использование:
#   bash scripts/phone.sh devices
#   bash scripts/phone.sh install [путь-к-apk]     # по умолчанию app/build/outputs/apk/debug/app-debug.apk
#   bash scripts/phone.sh start | stop | back
#   bash scripts/phone.sh dump [файл]              # по умолчанию .agent/ui.xml
#   bash scripts/phone.sh shot .agent/ui.png
#   bash scripts/phone.sh prefs de|ce [файл]
#   bash scripts/phone.sh logcat | fatal
#   bash scripts/phone.sh logcat-pkg                   # только строки с нашим пакетом
#   bash scripts/phone.sh tap X Y | swipe X1 Y1 X2 Y2 [мс]
#   bash scripts/phone.sh shell 'произвольная команда adb shell …'
set -euo pipefail

ADB="${ADB:-C:/Android/Sdk/platform-tools/adb.exe}"
PKG="${PKG:-ru.titeha.shiftalarm}"
APK_DEFAULT="${APK_DEFAULT:-app/build/outputs/apk/debug/app-debug.apk}"
export MSYS_NO_PATHCONV=1

if [ ! -x "$ADB" ]; then
  echo "ОШИБКА: adb не найден: $ADB" >&2
  echo "Ожидается C:/Android/Sdk/platform-tools/adb.exe; переопределить: ADB=/путь/adb.exe" >&2
  exit 2
fi

need_device() {
  local out
  out="$("$ADB" devices | sed '1d' | grep -E 'device$' || true)"
  if [ -z "$out" ]; then
    echo "ОШИБКА: телефон не подключён (adb devices пуст)." >&2
    echo "Подключить USB, разблокировать экран и повторить. Не ждать и не поллить." >&2
    "$ADB" devices -l >&2 || true
    exit 3
  fi
}

cmd="${1:-help}"
[ $# -gt 0 ] && shift || true

case "$cmd" in
  devices) "$ADB" devices -l ;;
  install)
    apk="${1:-$APK_DEFAULT}"
    [ -f "$apk" ] || { echo "ОШИБКА: нет APK: $apk (собрать: .agent/tasks/env/gradle-check.sh assembleDebug)" >&2; exit 4; }
    need_device
    "$ADB" install -r -t "$apk" ;;
  start)
    need_device
    "$ADB" shell am force-stop "$PKG"
    sleep 1
    act="$("$ADB" shell cmd package resolve-activity --brief "$PKG" 2>/dev/null | tr -d '\r' | tail -1 || true)"
    case "$act" in
      ""|*"No activity"*) act="$PKG/.MainActivity" ;;
    esac
    "$ADB" shell am start -n "$act" >/dev/null
    echo "Запущено: $act. Пауза 6-10 с перед дампом." ;;
  stop) need_device; "$ADB" shell am force-stop "$PKG"; echo "Остановлено." ;;
  back) need_device; "$ADB" shell input keyevent KEYCODE_BACK ;;
  tap)
    [ $# -eq 2 ] || { echo "Использование: tap X Y" >&2; exit 2; }
    need_device; "$ADB" shell input tap "$1" "$2" ;;
  swipe)
    [ $# -ge 4 ] || { echo "Использование: swipe X1 Y1 X2 Y2 [мс]" >&2; exit 2; }
    need_device; "$ADB" shell input swipe "$1" "$2" "$3" "$4" "${5:-400}" ;;
  dump)
    out="${1:-.agent/ui.xml}"
    need_device
    "$ADB" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    "$ADB" exec-out cat /sdcard/ui.xml > "$out"
    echo "UI-дамп: $out ($(wc -c < "$out") байт)" ;;
  shot)
    out="${1:-.agent/ui.png}"
    need_device
    "$ADB" exec-out screencap -p > "$out"
    echo "Скриншот: $out ($(wc -c < "$out") байт)" ;;
  prefs)
    where="${1:-de}"; file="${2:-}"
    need_device
    if [ "$where" = "de" ]; then
      base="/data/user_de/0/$PKG/shared_prefs"
    else
      base="/data/data/$PKG/shared_prefs"
    fi
    if [ -z "$file" ]; then
      "$ADB" shell "run-as $PKG ls -la $base"
    else
      "$ADB" shell "run-as $PKG cat $base/$file"
    fi ;;
  fatal)
    need_device
    echo "--- FATAL EXCEPTION (включая контекст) ---"
    "$ADB" logcat -d | grep -A3 -iE 'FATAL EXCEPTION' || echo "(FATAL EXCEPTION нет)"
    echo "--- строки по пакету $PKG с fatal/exception/crash ---"
    "$ADB" logcat -d | grep -i "$PKG" | grep -iE 'fatal|exception|crash' || echo "(нет)" ;;
  logcat-pkg)
    need_device; "$ADB" logcat -d | grep -i "$PKG" | tail -40 ;;
  logcat) need_device; "$ADB" logcat -d ;;
  shell)
    [ $# -ge 1 ] || { echo "Использование: shell 'adb shell …'" >&2; exit 2; }
    need_device; "$ADB" shell "$@" ;;
  help|*)
    sed -n '2,15p' "$0" ;;
esac
