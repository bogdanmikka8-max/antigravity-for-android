# Antigravity for Android

Полноценный **Google Antigravity** в одном Android APK — без ПК, без Termux и без root.

[![Build](../../actions/workflows/build.yml/badge.svg)](../../actions)
[![Release](https://img.shields.io/github/v/release/bogdanmikka8-max/antigravity-for-android?label=Release&color=3fb950)](../../releases/latest)
[![Telegram](https://img.shields.io/badge/Telegram-@agdroid-26A5E4?logo=telegram&logoColor=white)](https://t.me/agdroid)

**Официальный Telegram-канал:** [t.me/agdroid](https://t.me/agdroid) — свежие APK, новости и обсуждение обновлений.

---

## Быстрый старт

1. Скачайте `Antigravity.apk` из [Releases](../../releases/latest) или в канале [t.me/agdroid](https://t.me/agdroid).
2. Установите APK на телефон (разрешите установку из неизвестных источников).
3. Запустите приложение — при первом старте движок распакуется за 1–2 минуты.
4. Войдите в Google-аккаунт — **работает из коробки без системного VPN**.

**Требования:** Android 7.0+ (проверено на Android 16), ARM64, ~600 МБ свободного места.

---

## Возможности (v2.5)

- **Настройки 2.0:** компактная шапка-дашборд и аккуратные сворачиваемые разделы — всё важное сразу под рукой, технические параметры не загромождают экран.
- **Встроенный VPN 5.0 (`ag-autotunnel` — оптимизация под слабый Wi-Fi):**
  - **Двойной горячий канал (Dual-Active Hot-Standby) + Hedged Dial:** держит в памяти 2 живых туннеля одновременно (основной + резервный на другом сервере/стране). При потере пакетов или задержке > 2.2 с на слабом Wi-Fi запрос автоматически гонится параллельно через резерв без ошибок `502`, а при сбое основного переключение происходит за `0 мс`.
  - **Ускоритель DNS для слабого Wi-Fi:** кэш IPv4 (TTL 5 мин + stale-while-revalidate 30 мин), параллельная гонка по двум UDP DNS и резервный DoH (Cloudflare + Google) — никаких многосекундных зависаний DNS при потере пакетов.
  - **Xray Mux + TCP KeepAlive + Anti-DPI TLS-фрагментация:** мультиплексирование соединений (`mux`) на WS/Trojan/VMess поверх одного прогретого TLS-канала, `TCP KeepAlive` + `TCP_NODELAY` на всех транспортах и `fragment: tlshello` для обхода SNI-DPI.
  - **Параллельные проверки и защита от флаппинга:** параллельный опрос Gemini + Cloud Code + Trace (в 2–3 раза быстрее на слабом сигнале), лёгкий keepalive-watchdog, сглаживание пинга (EMA) и защита от шторма переподключений при скачках Wi-Fi.
  - **30 источников серверов, личные ключи и `/diag`:** приоритет VLESS+Reality (XTLS Vision), XHTTP, gRPC и быстрых EU-узлов (`🇪🇺`), поддержка своих ключей `vless://`/`trojan://`/`ss://`/`vmess://` и подписок `https://`, Smart Speed Upgrade и расширенный «Тест Google» (IP/страна, Google AI + Cloud Code, GitHub).
- **Ускоренный стриминг и авто-контроль диска:** низколатентный SSE-буфер (4 КБ + `TCP_NODELAY`), быстрый реконнект релея, авто-ротация логов (`<= 1 МБ`) и очистка устаревших кэшированных APK.
  - **Параллельный старт из кэша (Happy Eyeballs):** топ-3 сохранённых сервера проверяются одновременно, а выбранный вручную сервер закрепляется первым.
  - **Быстрая смена сервера из шторки уведомлений** + анти-дребезг (2 проверки), автоочистка мёртвых узлов (3 сбоя), счётчик переключений и раздельный тест пинга Gemini API / Cloud Code.
- **Актуальный движок `2.43.1` + самодиагностика рантайма:** официальный `language_server` (`arm64`), 7/7 гейтов `RegionPatch`, Android `userns`-патч, `GODEBUG=netdns=cgo` для стабильного `gh` и автоматическая проверка целостности бинарников при старте без потери чатов.
- **Переносимость чатов (`ChatPersistence 3.0`):** автосохранение в `Download/Antigravity/chats_backup`, плюс экспорт и импорт всей истории одним `.zip`-архивом с проверкой целостности SQLite и защитой от Zip-Slip.
- **Авто-восстановление WebView:** мягкий авто-реконнект при обрыве локального соединения после сна или смены Wi-Fi ↔ 4G.
- **Энергоэффективность:** нативный Canvas-сплэш (`SplashOrbitView`), фоновый режим `Host Mode` (выгрузка WebView), экономия ОЗУ при сворачивании, умный `WakeLock`, адаптивный watchdog (60 с / 3 мин) и редкий опрос в фоне.
- **Умные уведомления:** статус работы агента и сети прямо в шторке + пуш-уведомление о готовности ответа.
- **Встроенный Linux-набор:** `bash`, `rg`, `jq` (с `.[]`, `|`, `length`, `keys`), `curl`, `awk`, `zip`, `tree`, пакетный менеджер `pkg`, автоустановка `git-glibc`/`python-glibc` и веб-терминал `webdesk` + SSH/SFTP.

История всех версий — в [CHANGELOG.md](CHANGELOG.md).

---

## Структура проекта

```text
app/src/main/java/com/antigravity/client/
├── MainActivity.java       # WebView, нативный сплэш, Host Mode, OAuth deep-link
├── SettingsActivity.java   # Настройки 2.0 (дашборд, аккордеон, выбор сервера, обновления)
├── CoreService.java        # распаковка, запуск движка 2.43.1, autotunnel, уведомления, webdesk
├── AutoTunnelClient.java   # клиент локального авто-обхода (Direct-First split-routing)
├── SplashOrbitView.java    # нативная Canvas-анимация загрузки
├── UiPrefs.java            # настройки UI, Host Mode и умного WakeLock
├── ChatPersistence.java    # атомарное автосохранение и восстановление чатов
├── OpenUrlWatcher.java     # перехват OAuth-ссылок из движка и xdg-open
├── oauth/OAuthManager.java # браузерная авторизация и возврат в приложение
├── net/DnsCollector.java   # системный DNS + NetworkMonitor
├── Supervisor.java         # журнал событий и политика перезапусков
├── ConnectRelay.java       # локальный сетевой релей
├── UnlockProxy.java        # локальный обработчик loadCodeAssist
├── RegionPatch.java        # локальный патч проверок региона (7/7 гейтов 2.43.1)
└── FileBridge.java         # экспорт файлов в Загрузки

tools/                      # статические Go-утилиты (linux/arm64, CGO_ENABLED=0)
├── autotunnel/             # встроенный демон авто-обхода Google AI (Happy Eyeballs + пул)
├── webdesk/                # веб-терминал + SSH-2/SFTP
├── pkg/                    # пакетный менеджер (чистый Go XZ)
├── agutil/                 # zip, tree, rg, jq
├── curl/ awk/              # базовые CLI-утилиты
└── dev/ exeinfo/ fetchpack/
```

---

## Сборка и тесты

```bash
scripts/fetch_core.sh
scripts/build_tools.sh
python3 scripts/patch_glibc_paths.py
./gradlew testDebugUnitTest assembleRelease
```

Подробности — в [CONTRIBUTING.md](CONTRIBUTING.md).

## Лицензия

Код проекта распространяется по лицензии MIT — см. [LICENSE](LICENSE).
