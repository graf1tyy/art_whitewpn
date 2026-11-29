<div align="center">

<img src="https://raw.githubusercontent.com/graf1tyy/art_whitewpn/main/assets/art-vpn-banner.svg" alt="ART VPN" width="100%">

# ART VPN

**Android VPN-клиент с автоматическим подбором доступного VLESS-сервера.**

Подключение · проверка реального HTTPS · автоматическое переключение узлов

[Скачать ART VPN 237](https://github.com/graf1tyy/art_whitewpn/releases/download/v1.0.4-build.237/ART-VPN-arm64.apk) · [Все релизы](https://github.com/graf1tyy/art_whitewpn/releases) · [Исходный код](https://github.com/graf1tyy/art_whitewpn) · [Сообщить о проблеме](https://github.com/graf1tyy/art_whitewpn/issues)

![Android](https://img.shields.io/badge/Android-ARM64-3DDC84?logo=android&logoColor=white)
![Engine](https://img.shields.io/badge/Engine-sing--box-4776E6)
![License](https://img.shields.io/badge/License-GPL--3.0--or--later-blue)
![Build](https://img.shields.io/github/actions/workflow/status/graf1tyy/art_whitewpn/android.yml?branch=main&label=verified%20build&logo=githubactions)
![Latest release](https://img.shields.io/github/v/release/graf1tyy/art_whitewpn?label=latest%20stable&color=success)

</div>

---

## Что такое ART VPN

ART VPN — Android-приложение на базе официального клиента **sing-box**. Вместо ручного выбора конфигурации приложение собирает пул публичных VLESS-узлов, проверяет их доступность и передаёт выбор встроенному механизму sing-box `urltest`.

Цель проекта — сделать подключение простым: открыть приложение, нажать одну кнопку и получить рабочий туннель. Приложение также показывает выбранный сервер после подключения.

## Возможности

| Возможность | Как работает |
|---|---|
| **ART Auto** | Автоматически собирает и обновляет пул доступных конфигураций |
| **Проверка узлов** | Предварительная проверка TCP и последующий тест через sing-box |
| **Проверка интернета** | HTTPS-проверка до подтверждения успешного подключения |
| **Автовыбор сервера** | Группа sing-box `urltest` выбирает доступный узел |
| **Информация о сервере** | Отображает фактически выбранный узел |
| **Автообновление приложения** | Проверяет GitHub Releases, уведомляет о новой версии и проверяет APK перед установкой |
| **Android VPN** | Использует системный VPNService и TUN-интерфейс |
| **Смена сети** | Повторно проверяет доступность при изменении сети |

## Как устроено подключение

```mermaid
flowchart TD
    A[Запуск ART VPN] --> B[Обновление пула VLESS]
    B --> C[Предварительная TCP-проверка]
    C --> D[sing-box urltest]
    D --> E[Выбор доступного сервера]
    E --> F[Android VPNService / TUN]
    F --> G[HTTPS-проверка]
    G --> H[Подключено]
    H --> I[Мониторинг и смена узла]
    I --> D
```

## Скачать

Последний стабильный релиз — **ART VPN 1.0.4, Build 237**. Это актуальная ARM64-сборка с автоматической проверкой обновлений.

- **[Build 237 — последний стабильный релиз](https://github.com/graf1tyy/art_whitewpn/releases/tag/v1.0.4-build.237)**
- **[Скачать ART-VPN-arm64.apk](https://github.com/graf1tyy/art_whitewpn/releases/download/v1.0.4-build.237/ART-VPN-arm64.apk)**
- SHA-256: `cfa6af1b46cdae274138372431475bf14395a00261f98abf9439cb9d5af21cf1`

Build 237 прошла CI-проверки ядра VLESS/TLS/Reality и реального HTTPS, а также Android API 35 end-to-end проверку: приложение запускается, Android VPNService поднимает интерфейс TUN, а проверочный HTTPS-запрос получает HTTP 204 через туннель.

> APK предназначен для Android ARM64. Устанавливайте приложение только из релизов этого репозитория. При обновлении поверх предыдущей версии данные сохраняются, если подпись совпадает.

## Автообновление приложения

ART VPN автоматически проверяет GitHub Releases: при открытом приложении — примерно раз в 30 минут, в фоне — примерно раз в час через Android WorkManager. Android может переносить фоновые проверки из-за режима энергосбережения или ограничений сети.

Когда появляется новая сборка, приложение показывает окно обновления; фоновая проверка дополнительно присылает уведомление, если уведомления разрешены. По нажатию ART VPN скачивает APK из этого репозитория и проверяет SHA-256, идентификатор пакета, номер версии и сертификат подписи относительно установленного приложения.

Установка завершается через системный установщик Android. При первом обновлении Android может попросить разрешить установку неизвестных приложений для ART VPN. **Полностью тихая установка без подтверждения пользователя не поддерживается Android для обычного приложения.** Существующее приложение и его настройки сохраняются при корректном обновлении с той же подписью.

## Ограничения и честные предупреждения

- Публичные VLESS-серверы принадлежат третьим лицам. Они могут отключаться, менять адреса, перегружаться или переставать работать.
- Наличие узла в списке не означает, что он доступен именно у вашего оператора.
- Поддержка сценариев с ограниченными списками разрешённых адресов зависит от того, пропускает ли сеть соединение до конкретного VPN-сервера. **Обход любых белых списков не гарантируется.**
- Скорость зависит от выбранного узла, нагрузки, маршрута и качества сети.
- ART VPN не владеет инфраструктурой публичных серверов и не гарантирует их постоянную доступность.

## Технологии

- [SagerNet / sing-box for Android](https://github.com/SagerNet/sing-box-for-android) — Android-приложение, VPNService, TUN и жизненный цикл ядра.
- [sing-box](https://github.com/SagerNet/sing-box) — сетевое ядро и механизм выбора узла.
- [libbox Android](https://github.com/singbox-android/libbox) — Android-библиотека ядра.
- Kotlin, Gradle, Go и GitHub Actions.

Основа upstream зафиксирована на коммите `f87c2ebdb7e34754be751bb5e58926db2fed8f8c`, соответствующем sing-box/libbox 1.14.4.

## Сборка из исходников

Локальная сборка ART overlay:

```bash
bash scripts/build-official-art.sh ./upstream
```

Для сборки нужны JDK 21, Android SDK 37, NDK 28.0.13004108 и доступ к GitHub Releases. Основной CI-процесс находится в [android.yml](.github/workflows/android.yml).

## Лицензия и уведомления

Производная сборка распространяется по **GPL-3.0-or-later**. Сохраняются лицензии и уведомления upstream-проектов. ART VPN — независимый проект и не является официальным приложением SagerNet.

Подробности: [LICENSE](LICENSE) · [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

---

<div align="center">
  <sub>ART VPN · независимый Android-проект</sub>
</div>
