---
name: shiftalarm-phone
description: Подключение к телефону владельца по adb для проекта ShiftAlarm — проверка устройства, сборка/установка debug APK, чтение UI-иерархии, тапы/свайпы/скриншоты, просмотр SharedPreferences (CE/DE) и logcat. Использовать при любой проверке ShiftAlarm на устройстве (ручные сценарии, Direct Boot, проверка звонка, дым-тесты UI).
---

# ShiftAlarm: проверка на телефоне (adb)

Всё машинно-специфичное собрано здесь, чтобы не искать adb и не тыкаться в порты.

## Окружение (Windows, Git Bash)

- **Расположение:** `<repo>/.pi/skills/shiftalarm-phone/`. Скилл проектный: подключается только
  при работе в репозитории ShiftAlarm. Пути `scripts/...` ниже — от папки скилла, `.agent/...` —
  от корня репозитория.
- **adb:** `C:/Android/Sdk/platform-tools/adb.exe` (полный путь; в PATH его нет).
- **Обязательно** в Git Bash: `export MSYS_NO_PATHCONV=1` — иначе пути вида `/sdcard/...`
  калечатся в `C:/Program Files/Git/sdcard/...`.
- Готовый враппер (сам ставит и путь, и переменную): `bash scripts/phone.sh <команда>` рядом с этим
  файлом. Запускать именно через `bash`: бит исполнения Git на Windows не хранит (`core.filemode=false`),
  после клонирования файл может быть без `+x`. Пакет и путь к APK переопределяются переменными
  `PKG` и `APK_DEFAULT`; команда `start` сама спрашивает launcher-activity у системы.
  Команды: `devices | install [apk] | start | stop | dump [file] | shot <file> |
  prefs [de|ce] | logcat | fatal | logcat-pkg | back | tap X Y | swipe X1 Y1 X2 Y2 [ms] |
  shell '<cmd>'.
- Телефон владельца: серийник `316c01b4`, Xiaomi M2101K6G (`sweet`), Android 13.
- Пакет: `ru.titeha.shiftalarm` (debuggable → `run-as` работает).

## Порядок действий

1. `phone.sh devices` — если список пуст, **остановиться и сообщить** («телефон отключён»);
   не ждать, не поллить, не перебирать порты.
2. APK: собрать `.agent/tasks/env/gradle-check.sh assembleDebug` (или гейт
   `.agent/tasks/acceptance/gate.sh`). Путь: `app/build/outputs/apk/debug/app-debug.apk`.
   Gradle может отдать `UP-TO-DATE` по **хешам входов** — если содержимое совпало с прежней
   сборкой (например, экспериментом пре-валидации), APK уже актуален, это нормально.
   Свежесть проверять по содержимому, а не по времени:
   `python -c "import zipfile;z=zipfile.ZipFile('...apk');b=b''.join(z.read(n) for n in z.namelist() if n.endswith('.dex'));print('НУЖНАЯ_СТРОКА'.encode() in b)"`.
3. `phone.sh install` (`adb install -r -t app-debug.apk`) — `-r` сохраняет данные.
4. `phone.sh start` (`am force-stop` + `am start -n ru.titeha.shiftalarm/.MainActivity`), затем
   пауза 6–10 с. Альтернатива запуска: `monkey -p ru.titeha.shiftalarm -c android.intent.category.LAUNCHER 1`.
5. Действия и наблюдение: `dump`, `shot`, `tap`, `swipe`, `back` (см. ниже).

## Чтение UI и управление

- Дамп иерархии: `phone.sh dump .agent/ui.xml` — внутри `uiautomator dump /sdcard/u.xml` +
  `adb exec-out cat`. MIUI печатает в stderr безобидные ошибки `theme_config` — игнорировать.
  Разбор — `python -c` + `xml.etree.ElementTree`, искать `node` по `text`/`content-desc`.
- Координаты: центр `bounds="[x1,y1][x2,y2]"`. Compose-узлы часто `clickable=false`, но тап по
  координатам срабатывает. Тап: `phone.sh tap 970 203`, свайп: `phone.sh swipe 540 1700 540 700 400`.
- Скриншоты: `phone.sh shot .agent/ui-1.png` → смотреть инструментом `read` (PNG читается).
- Полезные ориентиры на экране списка: «Настройки» ≈ (970, 203), «Добавить будильник» ≈ (948, 2223);
  в редакторе «Отмена» ≈ (283, 2237), «Сохранить» ≈ (795, 2237).

## Состояние приложения на диске

- CE-хранилище (после разблокировки): `phone.sh prefs ce` →
  `run-as ru.titeha.shiftalarm cat /data/data/ru.titeha.shiftalarm/shared_prefs/<файл>.xml`.
  Файлы: `holiday_calendar_cache.xml`, `alarm_event_log.xml`, `app_settings.xml`.
- DE-хранилище (нужно до разблокировки, Direct Boot): `phone.sh prefs de` →
  `/data/user_de/0/ru.titeha.shiftalarm/shared_prefs/alarm_settings_de.xml`
  (там `work_week_preset`, `work_week_custom_mask`, `week_start` и пр.).
- Журнал событий: `alarm_event_log.xml` (или экран «Диагностика»), календарь — `holiday_calendar_cache.xml`.

## Логи

- `adb logcat -c` перед запуском, затем `phone.sh logcat` / `phone.sh fatal`.
- **Ловушка:** grep по `FATAL|AndroidRuntime` ловит служебные строки `monkey`/`uiautomator`
  (uid 2000) — это не падения. Падение искать по пакету: `... | grep -i shiftalarm`
  или `grep -A3 "FATAL EXCEPTION"`.

## Безопасность (телефон владельца)

- Не удалять данные, не чистить журнал («Очистить» в «Диагностике» — не нажимать), не менять
  настройки без задачи. Настройки/будильники владельца — неприкосновенны.
- Редактор: открывать черновики можно, но закрывать **без сохранения** (`Back` → «Не сохранять»).
  Если при закрытии появился диалог «Не сохранять изменения?» — выбрать «Не сохранять».
- После проверки оставлять экран на списке будильников, состояние — как было (например,
  `work_week_preset=FIVE_DAY_MON_FRI`).
- Установка debug-сборки поверх прежней (`install -r`) допустима в рамках задачи; удаление
  приложения (`uninstall`) — нет (снесёт данные).

## Текущие договорённости по проекту

- Сборка/тесты — только через `.agent/tasks/env/gradle-check.sh` (ставит `JAVA_HOME`,
  `ANDROID_HOME`, `GRADLE_USER_HOME=C:\tools\gradle`; кириллица в домашнем пути ломает форк тестов).
- В отчётах задач фиксировать, кто проверял: агент через adb или владелец; если владелец —
  отдельно отметить.
- Инструментальные тесты: `:app:connectedDebugAndroidTest` (нужен подключённый телефон);
  конкретный класс — `-Pandroid.testInstrumentationRunnerArguments.class=...`.
