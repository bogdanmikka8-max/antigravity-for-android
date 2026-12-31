# Личный релей для Antigravity (v41, необязательно)

По умолчанию **android-v41** работает полностью автономно из коробки (`ag-autotunnel` сам находит и проверяет быстрые зарубежные узлы).

Если вы хотите **мгновенную 100%-ю стабильность** через собственный бесплатный канал, вы можете за 3 минуты развернуть `worker.js` на Cloudflare Workers:

```bash
cd relay
npx wrangler init --from-dash   # или создайте wrangler.toml с name = "ag-relay", main = "worker.js"
npx wrangler secret put RELAY_TOKEN
npx wrangler deploy
```

После деплоя у вас появится адрес вида `wss://<ваш-воркер>.workers.dev/tunnel?token=<ваш-токен>`.
- Весь трафик до Google (`*.googleapis.com`) остаётся под сквозным шифрованием **TLS 1.3** — сам релей не видит ни токенов, ни кода, ни переписки.
- Адрес можно передать в `ag-autotunnel -relay ...` или сохранить через `AutoTunnelSettings`.
