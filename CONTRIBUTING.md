# Участие в разработке

Основная ветка — `master`. Для крупной правки сначала опишите желаемое поведение в issue; небольшие исправления присылайте отдельными pull request.

Для сборки нужны JDK 17, Android SDK 36 и `ANDROID_HOME` либо `sdk.dir` в `local.properties`.

## Быстрые проверки Android

Для работы с библиотекой и навигацией используйте droidsim из [Android CLI](https://developer.android.com/cli). На Linux x86_64 и macOS arm64 добавьте в `PATH` команды `android` и `adb` из SDK Platform Tools. Скрипт собирает оба debug APK, выбирает свободный локальный порт, проверяет `ro.droidsim` и запускает тесты в отдельном экземпляре. Подключённые телефоны и другие эмуляторы он не использует. При первом запуске Android CLI загружает пакет apksim.

```sh
python3 scripts/droidsim.py
python3 scripts/droidsim.py --no-build --class 'ui.LibraryScreenTest#breadcrumbsShowOnlyRealAncestors'
```

Команда без параметров выполняет `LibraryScreenTest` и `NoteRowTest`. Список классов расширяйте только после прогона на droidsim. В CI закреплена сборка Android CLI 1.1.17205650. Для Android 17 нужен Espresso с поддержкой системного InputManager.

## Полная проверка

```sh
./gradlew -PdemoBuild=true :app:testDebugUnitTest :app:lintRelease :app:assembleDebug
./gradlew -PdemoBuild=true :app:connectedDebugAndroidTest
```

Вторую команду выполняйте на отдельном эмуляторе или тестовом устройстве с вымышленными данными. Для WebView, системной клавиатуры, смены ориентации, фоновой работы, отключения сети и межприложенческих переходов нужен полноценный Android. При изменениях редактора проверяйте быстрый ввод с немедленным выходом, сохранение копии при конфликте, исходный режим и повторное открытие.

Для интеграционного теста `Trilium107LiveCompatibilityTest` задайте `TRILIUM108_TEST_CONFIG=/tmp/ваш-стенд/fixture.json`. Для совместимости поддерживается и `TRILIUM107_TEST_CONFIG`. В файле укажите `synthetic: true`, точную `version` одноразового сервера 0.107.x или 0.108.x, `baseUrl` на IPv4 loopback, соседний каталог `dataDir`, `password`, `token` и массив неиспользованных `recoveryCodes`. Тест проверит каталог базы, использует один резервный код и удалит созданные заметки. Без файла тест пропускается. Не добавляйте его в Git.

В pull request укажите результат для пользователя и выполненные проверки. Изменения сохранения, синхронизации и удаления проверяйте поведением, а не только скриншотами.

Не публикуйте токены, личные адреса серверов, заметки, ключи подписи и приватные тестовые данные. Сервер и вход настраиваются в приложении; флаг `demoBuild` лишь отключает локальные параметры подписи.

Вклад принимается на условиях [GPL-3.0-or-later](LICENSE). Сохраняйте лицензионные уведомления зависимостей. [Руководство](docs/guide.md) · [Проверки](docs/acceptance.md) · [Релизы](ci/README.md).
