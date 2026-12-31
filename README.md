# Antigravity for Android

Google Antigravity в одном APK — без ПК, без Termux и без root.

[![Build](../../actions/workflows/build.yml/badge.svg)](../../actions)
[![Telegram](https://img.shields.io/badge/Telegram-@agdroid-26A5E4?logo=telegram&logoColor=white)](https://t.me/agdroid)

**Официальный Telegram-канал:** [t.me/agdroid](https://t.me/agdroid) — свежие APK, анонсы и новости проекта.

## Установка

1. Скачайте `Antigravity.apk` из [Releases](../../releases) или в канале [t.me/agdroid](https://t.me/agdroid)
2. Откройте APK на телефоне и разрешите установку из неизвестных источников
3. Запустите приложение — первый старт распакует движок (~1–2 минуты), после чего откроется Antigravity
4. Войдите в Google-аккаунт (авторизация откроется во внешнем браузере)

Требования: Android 7.0+ (проверено на Android 16), ARM64, ~600 МБ свободного места.

## Возможности (v1.1)

- **Автономный движок `2.41.1`:** стабильный `language_server` (`RegionPatch` 7/7 + рабочий `gh`), glibc-окружение, `bash`, `rg`, `jq`, `curl`, `awk`, `zip`, `tree`, пакетный менеджер `pkg`, авто-установка `git`/`python` и веб-терминал `webdesk` + SSH/SFTP.
- **Сохранение чатов при удалении (`ChatPersistence`):** история диалогов и артефактов автоматически сохраняется в `Download/Antigravity/chats_backup` и восстанавливается после переустановки.
- **Оптимизация памяти и батареи:** нативный Canvas-сплэш (`SplashOrbitView`), фоновый режим `Host Mode` (полная выгрузка WebView), экономия ОЗУ при сворачивании и умный `WakeLock`.
- **Умные уведомления:** статус ответа агента в реальном времени и уведомление при завершении ответа в фоне (отключается в настройках).
- **Автоматический вход Google OAuth:** открытие системного браузера по умолчанию с возвратом по deep-link `antigravity://auth-success`.
- **Понятные настройки и обновления:** структурированные разделы с пояснениями, статус CLI, очистка кэша и проверка обновлений в GitHub Releases.

История изменений — в [CHANGELOG.md](CHANGELOG.md).

## Структура проекта

```text
app/src/main/java/com/antigravity/client/
├── MainActivity.java       # WebView, нативный сплэш, Host Mode, OAuth deep-link
├── SettingsActivity.java   # Настройки, диагностика, память, бэкап чатов, обновления
├── CoreService.java        # распаковка, запуск движка, уведомления, webdesk
├── SplashOrbitView.java    # нативная Canvas-анимация загрузки
├── UiPrefs.java            # настройки UI, Host Mode и умного WakeLock
├── ChatPersistence.java    # автосохранение и восстановление чатов в Download/Antigravity/chats_backup
├── OpenUrlWatcher.java     # перехват OAuth-ссылок из движка и xdg-open
├── oauth/OAuthManager.java # браузерная авторизация и возврат в приложение
├── net/DnsCollector.java   # системный DNS + NetworkMonitor
├── Supervisor.java         # журнал событий и политика перезапусков
├── ConnectRelay.java       # локальный сетевой релей
├── UnlockProxy.java        # локальный обработчик loadCodeAssist
├── RegionPatch.java        # локальный патч проверок региона
└── FileBridge.java         # экспорт файлов в Загрузки

tools/                      # статические Go-утилиты (linux/arm64, CGO_ENABLED=0)
├── webdesk/                # веб-терминал + SSH-2/SFTP
├── pkg/                    # пакетный менеджер (чистый Go XZ)
├── agutil/                 # zip, tree, rg, jq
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
