# WM

Android-приложение «одна кнопка» для Cloudflare WARP по протоколу MASQUE: открыли, нажали, подключились. Аккаунт, адрес, порт и имя сайта WM подбирает сам, а «Подключено» показывает только после настоящего запроса через туннель.

Это неофициальное приложение. Оно не связано с Cloudflare; WARP – товарный знак Cloudflare. Пользуясь им, вы принимаете [условия Cloudflare WARP](https://www.cloudflare.com/application/terms/).

Состояние: третий этап, тестовые сборки. Они лежат в [Releases](https://github.com/the-martin-sash/WM-android/releases). Нужен Android 7 или новее.

## Что уже работает

- **Регистрация.** Бесплатный аккаунт WARP создаётся на телефоне: через `api.devices.cloudflare.com` по известным адресам, через `api.cloudflareclient.com`, с разрезанным первым пакетом, через Opera Proxy. Ещё аккаунт можно загрузить из файла usque или Trames.
- **Первое сканирование.** 4 адреса × порты 443 и 8443 × `ozon.ru` и `wb.ru`, каждая проверка – настоящий туннель. Если HTTP/3 не проходит, пробует HTTP/2, потом имя Cloudflare. Из трёх самых быстрых выбирает лучший по скорости.
- **Подключение.** Для каждой сети (Wi-Fi или мобильный оператор) помнит, что сработало. VPN включается только после проверки туннеля.
- **Запасной аккаунт.** Создаётся через туннель после первого подключения. WM переходит на него, если основной перестал работать.
- **Приложения.** Все через туннель, все кроме выбранных или только выбранные. Смена не рвёт туннель.
- **Плитка и уведомление.** Включить и выключить WM можно из быстрых настроек.
- **Обрыв.** Пока туннель восстанавливается, приложения ждут, и мимо него ничего не уходит. Переключателем на главном экране это можно отключить: тогда через 10 секунд интернет пойдёт напрямую. Чтобы защита действовала и тогда, когда WM остановлен, включите «Постоянную VPN» в настройках Android.
- **AmneziaWG.** Последний путь, если MASQUE заблокирован: отдельный аккаунт WARP и настоящий пакет QUIC перед рукопожатием. Раз в 15 минут WM смотрит, не открылся ли MASQUE, и возвращается на него.
- **Ручной выбор.** Протокол, адрес и порт, сканер с выбором портов.
- **Настройки.** SNI, обмен ключами (P-256 или X25519MLKEM768), повторное сканирование, журнал.

Дальше: автозапуск, ключ WARP+, проверка обновлений.

## Как устроено

- `engine` – весь подбор пути, регистрация и сканер, чистый Kotlin без Android. `./gradlew :engine:test`, а `./gradlew :engine:live` проверяет его на настоящем WARP.
- `app` – экраны и служба VPN. Трафик приложений идёт через [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) в локальный SOCKS5 программы [usque](https://github.com/Diniboy1123/usque), которая держит MASQUE.
- `awg-helper` – AmneziaWG с SOCKS5 на основе amneziawg-go.
- `tools/usque`, `tools/opera`, `tools/awg` – сборка этих программ скриптами `build-core.sh`, потом `./gradlew :app:assembleRelease`.
- `tools/emulator-test.sh` – проверка готового APK на эмуляторе.

## In English

WM is an unofficial one-button Android client for Cloudflare WARP over MASQUE. It registers a free account, finds a working address, port and SNI with real tunnels, and says "Connected" only after a real request went through. Early test builds are in Releases.

## Лицензия

[AGPL-3.0](LICENSE). WM – новое приложение, часть его кода взята из [Trames](https://github.com/the-martin-sash/Trames), форка [SlipNet](https://github.com/anonvector/SlipNet), и изменена; подробности в [NOTICE](NOTICE). Тексты лицензий остальных частей – в [licenses](licenses).
