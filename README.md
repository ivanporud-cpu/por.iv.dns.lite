# ByeDPI TV Lite (Яндекс ТВ / YaOS / Android TV)

Облегчённая DPI-версия для телевизоров с малым объёмом ОЗУ:
- Только ByeDPI (без SmartDNS, DoH-каталогов, Telegram-релея, OkHttp, AppCompat и Material).
- 7 обходных режимов подключения (от VPN MTU 1500/8500/1280, IPv6 blackhole `::/0` и Split-Tunnel YouTube до чистого SOCKS5 `127.0.0.1:1080` без системного VPN).
- Реальная проверка загрузки 256 КБ видеопотока YouTube (`googlevideo.com`) и сквозная нумерация отсортированных стратегий (`1.`, `2.`, `3.`…).
- Защита от выгрузки из памяти: `ForegroundService`, `WakeLock`, `WifiLock`, 5-секундный watchdog процесса `:native`, `AlarmManager` + `JobScheduler` и автостарт при включении ТВ.

## Сборка через GitHub Actions
1. Создайте новый репозиторий на GitHub и распакуйте архив в корень.
2. Выполните `git push` в ветку `main` — workflow `.github/workflows/build-tv-lite.yml` сам скачает `byedpi` и `hev-socks5-tunnel`, соберёт подписанный APK под все 4 архитектуры и опубликует релиз с автоподнятием версии.
