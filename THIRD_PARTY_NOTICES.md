# Third-party notices

BunkerPing использует следующие открытые компоненты:

- **wgtunnel/core** (`com.wgtunnel:backend`, `backend-android-jni`, `parser`, `hevtunnel`) 1.17.2 — https://github.com/wgtunnel/core
  - Лицензия: MIT (также распространяется BSD-3-Clause для отдельных частей).
  - Copyright © wgtunnel/core contributors.
  - Включает нативные реализации AmneziaWG и hev-socks5-tunnel; условия лицензий применяются к соответствующим библиотекам.
- **usque** — https://github.com/Diniboy1123/usque
  - Лицензия: MIT.
  - Из него (с Android-интеграцией из ByeByeRKN, MIT) собран `libmasque.so` для MASQUE (Connect-IP поверх HTTP/2 и HTTP/3); исходники ядра изменены для работы с BunkerPing.
- **Kotlin** и **kotlinx.coroutines** — Apache License 2.0.
- **AndroidX** компоненты, подключаемые транзитивно — Apache License 2.0.
- **libsu** (`com.github.topjohnwu.libsu:core`) — Apache License 2.0.

Исходный код BunkerPing распространяется по лицензии MIT (см. `LICENSE`).
