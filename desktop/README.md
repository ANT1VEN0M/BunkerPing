# BunkerPing Desktop

ПК-версия BunkerPing: локальный веб-интерфейс и один исполняемый файл без внешних зависимостей (Go 1.22, только стандартная библиотека). Чёрно-красный минималистичный интерфейс открывается в браузере на `127.0.0.1`; все данные хранятся только на компьютере.

## Возможности

- **Бесплатный WARP**: регистрация через Cloudflare WARP API (`api.devices.cloudflare.com`, запасной `api.cloudflareclient.com`), генерация AmneziaWG-конфига с QUIC-маской `I1` и junk-пакетами. Приватный ключ создаётся локально и не покидает компьютер.
- **Импорт и экспорт `.conf`**: вставка текста или выбор файла, выбор активного конфига, удаление, экспорт исходного `.conf` и экспорт конфига без AmneziaWG-полей (`Экспорт WG`) для стандартного WireGuard.
- **Шифрованное хранилище**: конфиги и профили игр хранятся в `store.enc` (AES-256-GCM), ключ — в `store.key` с правами `0600`. API не возвращает содержимое конфигов в списке/состоянии.
- **Автоподбор маршрута**: настоящий WireGuard handshake (Noise_IKpsk2) и AmneziaWG handshake по 192 адресам/портам WARP, выбор лучшего эндпоинта, `PersistentKeepalive = 10` и сохранение оптимизированного конфига.
- **Пинг и игровые профили**: TCP/ICMP-замер RTT, джиттера и потерь; 16 встроенных игровых профилей, создание/редактирование/удаление пользовательских профилей.
- **Мониторинг сервисов**: Telegram, Instagram, YouTube, Gemini.
- **Диагностика**: DNS, HTTPS API WARP, TCP/TLS MASQUE (443), фактический регион/узел выхода Cloudflare (с предупреждением для Supercell при RU/BY или российском узле), UDP-рукопожатие WG/AmneziaWG по приоритетным и случайным адресам.
- **Подключение**: системный `wg-quick` / `awg-quick` на Linux/macOS или `wireguard.exe` для Windows. Если WireGuard не установлен или нет прав root, доступен экспорт `.conf` для ручного импорта.

## Запуск

Готовые сборки приложены к релизу GitHub (`BunkerPing-0.5.2-*.exe` / `BunkerPing-0.5.2-*`).

- **Windows**: запустите `BunkerPing-0.5.2-windows-amd64.exe`. Откроется браузер с интерфейсом. Для встроенного подключения установите [WireGuard для Windows](https://www.wireguard.com/install/); без него можно экспортировать `.conf` и импортировать в WireGuard вручную.
- **Linux**: `chmod +x BunkerPing-0.5.2-linux-amd64` и запустите. Для подключения нужны `wireguard-tools` (`wg-quick`) или `amneziawg-tools` (`awg-quick`) и права root (`sudo`). Без них доступен экспорт `.conf`.

Флаги:

```
-addr string         локальный адрес (по умолчанию 127.0.0.1:47821; только loopback)
-no-browser          не открывать браузер автоматически
-data string         папка данных (по умолчанию профиль пользователя/BunkerPing)
-version             показать версию
```

Если порт `47821` занят, выбирается случайный свободный loopback-порт.

## Сборка

Требуется Go 1.22+.

```bash
cd desktop
go test ./...
go build -trimpath -ldflags "-s -w" -o BunkerPing-0.5.2 .
```

Кросс-компиляция:

```bash
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o BunkerPing-0.5.2-windows-amd64.exe .
GOOS=linux   GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o BunkerPing-0.5.2-linux-amd64 .
GOOS=linux   GOARCH=arm64 go build -trimpath -ldflags "-s -w" -o BunkerPing-0.5.2-linux-arm64 .
```

## Безопасность и ограничения

- Веб-сервер слушает только loopback, проверяет `Host` и `Origin`, отдаёт CSP и `Cache-Control: no-store` для API.
- Нет телеметрии, рекламы и сторонних библиотек; сетевые запросы — только WARP API, выбранный VPN-сервер и замеры до целей.
- Встроенный userspace-WireGuard/MASQUE в ПК-версию не входит: туннель поднимается системными средствами WireGuard, а MASQUE-подключение пока недоступно (только диагностика MASQUE). При блокировке UDP используйте экспорт `.conf` и системный AmneziaWG/WireGuard.
- Регистрация WARP использует неофициальный публичный API Cloudflare и может измениться.

## Лицензия

MIT, см. [../LICENSE](../LICENSE).
