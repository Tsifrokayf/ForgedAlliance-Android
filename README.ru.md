<p align="center">
  <img src="docs/assets/hero-banner-ru.jpg" alt="Forged Alliance ARM64 Vulkan Порт" width="100%" />
</p>

<p align="center">
  <a href="README.md">English</a> ·
  <b>Русский</b> ·
  <a href="https://tsifrokayf.github.io/ForgedAlliance-Android/">Сайт проекта</a> ·
  <a href="https://github.com/Tsifrokayf/ForgedAlliance-Android/releases/latest">Скачать ForgedAlliance-arm64.apk</a> ·
  <a href="https://pay.cloudtips.ru/p/d783fec6">Поддержать порт</a>
</p>

<p align="center">
  <a href="https://github.com/Tsifrokayf/ForgedAlliance-Android/releases/latest"><img src="https://img.shields.io/github/v/release/Tsifrokayf/ForgedAlliance-Android?style=flat-square&color=38bdf8&label=Релиз" alt="Последний релиз" /></a>
  <a href="https://github.com/Tsifrokayf/ForgedAlliance-Android/releases"><img src="https://img.shields.io/github/downloads/Tsifrokayf/ForgedAlliance-Android/total?style=flat-square&color=22c55e&label=Загрузки" alt="Загрузки" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/Лицензия-AGPL--3.0-f59e0b?style=flat-square" alt="AGPL-3.0" /></a>
  <img src="https://img.shields.io/badge/Архитектура-ARM64%20Vulkan-0ea5e9?style=flat-square" alt="ARM64 Vulkan" />
  <img src="https://img.shields.io/badge/Языки-RU%20%2F%20EN-64748b?style=flat-square" alt="RU / EN" />
</p>

# ForgedAlliance-Android (Неофициальная модифицированная сборка)

> **Уведомление AGPL-3.0 / LEGAL.md:** Это **неофициальная модифицированная сборка** для Android (`ForgedAlliance-Android`, изменена на базе [Draiget/scfa-re](https://github.com/Draiget/scfa-re) 28–29.12.2026 автором Tsifrokayf). Она **не является** официальным релизом `scfa-re` — официальные релизы публикуются в [Draiget/scfa-re/releases](https://github.com/Draiget/scfa-re/releases). APK содержит **только открытый движок** (~93 МБ) без вшитых файлов Forged Alliance и FAF.

Нативная C++23 ARM64 Vulkan-сборка для **Supreme Commander: Forged Alliance**, основанная на открытом воссозданном движке [Draiget/scfa-re](https://github.com/Draiget/scfa-re) с автоматической загрузкой данных [Forged Alliance Forever (FAF)](https://www.faforever.com/).

Эта сборка включает прямую загрузку купленной игры из Steam без ПК, встроенную загрузку и обновление файлов FAF напрямую с серверов FAF, реальный 2-сценовый ИИ-бенчмарк с динамическим режимом «Авто 60 FPS», счётчик FPS и температуры внутри сенсорного меню Griff, полную русскую и английскую локализацию и обновление APK прямо из приложения через GitHub.

---

## Скриншоты

<p align="center">
  <img src="docs/assets/showcase-gameplay-ru.jpg" alt="Скриншоты на Xiaomi Pad 5: Лаунчер Glass, матч 60 FPS, меню Griff и мастер установки" width="100%" />
</p>

---

## Ключевые особенности и улучшения порта

- **Нативный ARM64 Vulkan-движок (без Wine, Box64 и эмуляции):** Воссозданный C++20 движок работает напрямую на мобильных GPU (Adreno, Mali, Xclipse) с исправлениями рендера под Adreno и оптимизацией памяти.
- **Прямая загрузка из Steam (SteamPipe):** Вход по QR-коду или логину/паролю (с поддержкой Steam Guard / 2FA) прямо в приложении. Многопоточная загрузка купленной копии Forged Alliance (`AppID 9420`) с паузой, докачкой, уведомлением в шторке и SHA-1 проверкой каждого чанка.
- **4 способа установки игровых файлов:**
  1. **Скачать через Steam** прямо на устройстве (ПК не нужен).
  2. **Перенос с ПК по Wi-Fi** через QR-код или PIN (также переносит карты и UI-моды).
  3. **Импорт с устройства:** выбор папки с игрой или архива `ZIP`, `7Z`, `RAR`.
  4. **Автозагрузка файлов FAF:** скачивает официальные архивы патчей FAF напрямую с серверов FAF прямо в приложении и обновляет их одной кнопкой (игровые файлы не вшиваются в APK).
- **Реальный 2-сценовый ИИ-бенчмарк и «Авто 60 FPS»:** Запускает два реальных боя ботов на Seton's Clutch (~92 юнита T1/T2, затем ~230 юнитов T3, флот и 4 Экспериментальных), измеряет средний FPS и 1% Low и автоматически настраивает профиль графики, масштаб рендера и динамическое удержание 60 FPS.
- **Сенсорный HUD Griff и телеметрия:** Удобная панель команд для сенсорного экрана, быстрое меню действий и переключатели **FPS и темп.** (`FPS`, время кадра в мс, °C, заряд %) и **Авто 60 FPS** прямо в `Кнопки -> Камера и игра`.
- **Полная локализация RU / EN:** Все экраны (мастер установки, загрузчик Steam, фоновые уведомления, система обновлений, лаунчер Glass и интерфейс игры) переведены на русский и английский. Переключение `RU / EN` на стартовом экране автоматически синхронизирует язык и в самой игре.
- **Встроенные обновления с GitHub:** И колокольчик в лаунчере, и кнопка «Обновления» на стартовом экране проверяют релизы `Tsifrokayf/ForgedAlliance-Android`, скачивают `ForgedAlliance-arm64.apk` прямо внутри приложения с полосой прогресса и запускают установщик.

---

## ИИ-бенчмарк и калибровка Авто 60 FPS

<p align="center">
  <img src="docs/assets/showcase-benchmark-ru.jpg" alt="2-сценовый ИИ-бенчмарк и результаты Авто-60 FPS на Xiaomi Pad 5" width="100%" />
</p>

Реальные замеры на **Xiaomi Pad 5 (`nabu`, Snapdragon 860 / Adreno 640, 2560x1600)**:

| Сценарий бенчмарка | Стандарт (Средние) | После Авто-60 FPS | Прирост |
| --- | ---: | ---: | ---: |
| **Сцена 1: Обычный бой** (~92 юнита T1/T2: танки, щиты, авиация) | 28.9 FPS | **39.7 FPS** | **+37%** |
| **Сцена 1: 1% Low** | 14.3 FPS | **24.4 FPS** | **+71%** |
| **Сцена 2: Тяжёлый бой** (~230 юнитов T3, флот и 4 Эксперимент.) | 22.5 FPS | **32.4 FPS** | **+44%** |
| **Сцена 2: 1% Low** | 9.6 FPS | **13.8 FPS** | **+44%** |
| **Старт схватки (геймплей)** | 48.0 FPS | **60.0 FPS** (16.7 мс) | **Стабильные 60** |

Запустить бенчмарк можно иконкой графика в верхней панели лаунчера, а включать и отключать **Авто 60 FPS** и **FPS и темп.** можно прямо во время матча через меню Griff `Кнопки -> Камера и игра`.

---

## Установка

1. Скачайте **`ForgedAlliance-arm64.apk`** со страницы [последнего релиза](https://github.com/Tsifrokayf/ForgedAlliance-Android/releases/latest) или с [сайта проекта](https://tsifrokayf.github.io/ForgedAlliance-Android/).
2. Установите APK на любое устройство **ARM64** с поддержкой **Vulkan 1.1+** и минимум **4 ГБ** свободной памяти.
3. Откройте **Forged Alliance**. В правом верхнем углу при желании можно переключить язык (`RU` / `EN`).
4. Добавьте файлы вашей лицензионной копии **Supreme Commander: Forged Alliance** любым удобным способом:
   - **Скачать через Steam:** войдите по QR-коду или паролю, приложение само скачает и проверит базовые файлы игры.
   - **Обновить с ПК (Wi-Fi):** перенесите файлы, карты и моды с десктопной версии `scfa-re` по QR-коду или PIN.
   - **Импорт с устройства:** укажите папку с установленной игрой или архив `.zip` / `.7z` / `.rar`.
5. Нажмите **Скачать / Обновить файлы FAF**, чтобы загрузить официальные данные FAF с серверов FAF, затем нажмите **ИГРАТЬ**.

> **Важно:** Оригинальные защищённые авторским правом файлы Forged Alliance и архивы FAF не вшиты в APK и не распространяются в этом репозитории. APK содержит только код движка (~93 МБ); для запуска требуется лицензионная копия *Supreme Commander: Forged Alliance*.

---

## Обновления

- **Обновление APK внутри приложения:** при выходе новой версии в этом репозитории и лаунчер, и стартовый экран предложат скачать `ForgedAlliance-arm64.apk` прямо в приложении и сразу открыть установку.
- **Обновление базы FAF:** кнопка **Обновить файлы FAF** на стартовом экране загружает свежие релизы из `FAForever/fa`.
- **Обновление базы движка:** изменения из оригинального [Draiget/scfa-re](https://github.com/Draiget/scfa-re) подтягиваются через [`sync_upstream.sh`](sync_upstream.sh) и GitHub Actions.

---

## Сборка из исходников

Потребуются CMake, Ninja, Android NDK (r27+), Android SDK (API 35) и JDK 17+:

```bash
git clone https://github.com/Tsifrokayf/ForgedAlliance-Android.git
cd ForgedAlliance-Android

# Сборка нативных ARM64 библиотек
cmake --preset release-android-arm64
cmake --build build/release-android-arm64 --target scfa_client scfa_import -j$(nproc)
cp -R data/scfa/* build/release-android-arm64/scfa/

# Сборка релизного APK
cd android
./gradlew assembleRelease -PscfaBuildDir=build/release-android-arm64 -PscfaVersion=2026.12.100
```

---

## Авторы и лицензия

- **Воссозданный движок:** [Draiget/scfa-re](https://github.com/Draiget/scfa-re) и контрибьюторы
- **Сообщество и игровая логика FAF:** [Forged Alliance Forever (FAForever/fa)](https://github.com/FAForever/fa)
- **ARM64 порт, загрузчик SteamPipe, бенчмарк и улучшения интерфейса:** [Tsifrokayf](https://github.com/Tsifrokayf)
- **Поддержать проект:** [Донат через CloudTips](https://pay.cloudtips.ru/p/d783fec6)

Проект распространяется под лицензией **GNU Affero General Public License v3.0 (AGPL-3.0)**, как и базовый `scfa-re`. Подробности в файле [LICENSE](LICENSE). *Supreme Commander: Forged Alliance* является торговой маркой соответствующих правообладателей; данный порт является независимым проектом с открытым исходным кодом.
