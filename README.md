# Antigravity for Android

Google Antigravity в одном APK — без ПК, без Termux и без root.

[![Build](../../actions/workflows/build.yml/badge.svg)](../../actions)
[![Telegram](https://img.shields.io/badge/Telegram-@agdroid-26A5E4?logo=telegram&logoColor=white)](https://t.me/agdroid)

**Официальный Telegram-канал:** [t.me/agdroid](https://t.me/agdroid) — свежие APK, анонсы и новости проекта.

## Установка

1. Скачайте `Antigravity.apk` из [Releases](../../releases) или в канале [t.me/agdroid](https://t.me/agdroid)
2. Откройте APK на телефоне и разрешите установку из неизвестных источников
3. Запустите приложение — первый старт распакует движок (~1–2 минуты), после чего откроется Antigravity
4. Войдите в Google-аккаунт (работает сразу из коробки, даже без системного VPN)

Требования: Android 7.0+ (проверено на Android 16), ARM64, ~600 МБ свободного места.

## Возможности (v1.8)

- **Новый движок `2.43.1`:** актуальный `language_server` (`RegionPatch` 7/7, Android `userns`-патч и резолвер `cgo` для стабильной работы плагинов `gh` из любой директории), glibc-окружение, `bash`, `rg`, `jq`, `curl`, `awk`, `zip`, `tree`, пакетный менеджер `pkg`, авто-установка `git-glibc`/`python-glibc` и веб-терминал `webdesk` + SSH/SFTP.
- **Вход и работа без VPN (`ag-autotunnel`):** режим Direct-First — при открытом доступе или VPN трафик идёт напрямую; при блокировке автоматически подключается зарубежный канал с анти-дребезгом (2 проверки перед сбросом), фоновым дозаполнением пула (14 источников, до 12 узлов) и ручным выбором сервера из списка.
- **Сохранение чатов при удалении (`ChatPersistence`):** история диалогов и артефактов автоматически сохраняется в `Download/Antigravity/chats_backup` и восстанавливается после переустановки.
- **Оптимизация памяти и батареи:** нативный Canvas-сплэш (`SplashOrbitView`), фоновый режим `Host Mode` (полная выгрузка WebView), экономия ОЗУ при сворачивании и умный `WakeLock`.
- **Умные уведомления:** статус ответа агента в реальном времени и уведомление при завершении ответа в фоне (отключается в настройках).
- **Понятные настройки и обновления:** блок «Доступ без VPN» со сменой сервера и проверкой связи с Google, статус CLI, очистка кэша и проверка обновлений в GitHub Releases.

История изменений — в [CHANGELOG.md](CHANGELOG.md).

## Структура проекта

```text
app/src/main/java/com/antigravity/client/
├── MainActivity.java       # WebView, нативный сплэш, Host Mode, OAuth deep-link
├── SettingsActivity.java   # Настройки, доступ без VPN, память, бэкап чатов, обновления
├── CoreService.java        # распаковка, запуск движка 2.43.1, autotunnel, webdesk
├── AutoTunnelClient.java   # клиент локального авто-обхода (Direct-First split-routing)
├── SplashOrbitView.java    # нативная Canvas-анимация загрузки
├── UiPrefs.java            # настройки UI, Host Mode и умного WakeLock
├── ChatPersistence.java    # автосохранение и восстановление чатов в Download/Antigravity/chats_backup
├── OpenUrlWatcher.java     # перехват OAuth-ссылок из движка и xdg-open
├── oauth/OAuthManager.java # браузерная авторизация и возврат в приложение
├── net/DnsCollector.java   # системный DNS + NetworkMonitor
├── Supervisor.java         # журнал событий и политика перезапусков
├── ConnectRelay.java       # локальный сетевой релей
├── UnlockProxy.java        # локальный обработчик loadCodeAssist
├── RegionPatch.java        # локальный патч проверок региона (7/7 гейтов 2.43.1)
└── FileBridge.java         # экспорт файлов в Загрузки

tools/                      # статические Go-утилиты (linux/arm64, CGO_ENABLED=0)
├── autotunnel/             # встроенный демон авто-обхода блокировок Google AI
├── webdesk/                # веб-терминал + SSH-2/SFTP
├── pkg/                    # пакетный менеджер (чистый Go XZ)
├── agutil/                 # zip, tree, rg, jq (с поддержкой .[] и |)
├── curl/ awk/              # базовые CLI-утилиты
└── dev/ exeinfo/ fetchpack/
```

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
