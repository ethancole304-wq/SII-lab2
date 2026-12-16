# ЛР2 СИИ — МАС «Учебное расписание» (JADE), параллельная версия

- Сборка: `timetable-mas/build.bat` (JDK — `timetable-mas/runtime`, задать `JAVA_HOME` на него).
- Полный прогон без браузера: `powershell -NoProfile -ExecutionPolicy Bypass -File timetable-mas/launch.ps1 -Mode Demo -Scenario Script -NoBrowser` → `timetable-mas/demo/<время>/`.
- Проверка: `python timetable-mas/verify_demo.py --script <каталог-прогона>` (без аргументов проверяет готовый сценарий в `results/`).
- Проверка подтверждает расстановку 57/57 без нарушений и перекрытие переговоров групп в каждом проходе по `parallelism.csv`. Значение F зависит от порядка броней.
- Отчёт: `report-src/build_report.py template.docx <out.docx>` (нужен python-docx); две схемы (этап 1 и этап 2) — `report-src/gen_diagrams.py`,
  экспорт PNG — `python report-src/gen_diagrams.py --png` (Pillow) или `DRAWIO=".../draw.io.exe" sh report-src/export_diagrams.sh`; скриншоты — `node report-src/shot.js report-src/shots.json` (путь к Chromium при необходимости задаётся через `CHROME`).
- PDF делается из docx через Word (ExportAsFixedFormat).
- Цифры и примеры в отчёте взяты из контрольного прогона `report-src/run` (= `timetable-mas/results`); при новом прогоне текст отчёта нужно сверить.
