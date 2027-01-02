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

## Возможности (v2.0)

- **Настройки 2.0:** компактная шапка-дашборд (статус ядра + статус сети) и аккуратные сворачиваемые разделы — всё важное сразу под рукой, технические параметры не загромождают экран.
- **Встроенный VPN 2.0 (`ag-autotunnel`):**
  - Режим **Direct-First** — при открытом доступе или включённом VPN трафик идёт напрямую без прокси.
  - **Параллельный старт из кэша (Happy Eyeballs):** при запуске проверяются сразу топ-3 сохранённых сервера и мгновенно выбирается самый быстрый.
  - **Закрепление сервера и ручной выбор:** выбранный из списка сервер закрепляется первым в пуле; 18 источников (`vless`, `trojan`, `vmess`, `shadowsocks`), до 15 узлов в кэше.
  - **Стабильность:** анти-дребезг (2 проверки перед сбросом), автоочистка мёртвых узлов после 3 сбоев подряд, фоновое дозаполнение пула и раздельный тест пинга Gemini API / Cloud Code.
- **Актуальный движок `2.43.1`:** официальный `language_server` (`arm64`), 7/7 гейтов `RegionPatch`, Android `userns`-патч и резолвер `GODEBUG=netdns=cgo` (стабильная работа плагинов и `gh` из любой директории).
- **Сохранение чатов (`ChatPersistence`):** атомарное резервное копирование диалогов и артефактов в `Download/Antigravity/chats_backup` — чаты сохраняются даже при удалении или переустановке APK.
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
