# PokerBaby

Детерминированный движок хедз-ап безлимитного техасского холдема на Java 21.

Движок проводит торговлю, обрабатывает олл-ины, фолды, вскрытие и выплаты. Матч переносит стеки, меняет баттон, нумерует раздачи и завершается при нулевом стеке. `HandReplayer` проверяет историю и строит снимки, `HandEngine.resume` продолжает игру из точки решения.

Модуль `poker-engine-json` читает и записывает [истории раздач в JSON версии 1](docs/history-json.md).
Для сохранения всей истории используйте `HandHistoryJson.write(history)`, для передачи игроку — `HandHistoryJson.writeForPlayer(history, seat)`.

Модуль `poker-engine-agents` содержит [пять встроенных стратегий](docs/agents.md) и позволяет регистрировать собственных агентов. Для игры двух ботов через Java API доступны `AgentRegistry.standard()` и `AgentTurn.play`. [Адаптер модели](docs/agents.md#p034-адаптер-модели) поддерживает одиночную и отложенную оценку позиции. В комплекте есть тестовый оценщик на Java без файлов весов.

Модуль `poker-engine-web` позволяет играть против `heuristic-v1`, просматривать прошлые раздачи и продолжать игру с выбранного решения. На сервере можно [подключить своего соперника](docs/web-api.md#выбор-соперника) через фабрику.

## Оптимизация движка

Подготовительный этап нового ТЗ выполнен: зафиксированы 10 000 эталонных раздач,
добавлены стресс-тесты на 1 000 и 50 000 раздач с продолжением из каждой точки
решения, расширены бенчмарки. Колода использует общий набор карт и маску
остатка. Игра и повтор используют общие расчёты и неизменяемые блоки событий.
Выбор лучших пяти карт и проверка маски доступны через `HandEvaluator.evaluate`
и `HandEvaluator.strength`. Изменение типа `HandRank` описано в [CHANGELOG](CHANGELOG.md).
Golden-файл сохраняется неизменным на весь цикл оптимизации.

[Порядок задач и проверки](docs/optimization-plan.md),
[исходные замеры](docs/performance.md) и [результаты задач 01–11](docs/acceptance.md).
`build` запускает быстрые тесты, `slowTest` — тяжёлые. Для коммита `80856a0`
прошли быстрые проверки на Windows и Ubuntu, два локальных прогона тяжёлых
тестов, принудительный запуск на Ubuntu и проверка порога покрытия ядра 98 %.
[Журнал P0.1](docs/p0-1.md) содержит результаты, команды и ссылки на отчёты CI.

## Следующие этапы

[ТЗ, редакция 1.2](docs/PokerBaby_P0.md) описывает будущие модули.
[Приёмка P0.3](docs/p0-3.md) охватывает стратегии, адаптер модели, веб-стол и совместимость старого демо. Следующий шаг — последовательная симуляция P0.4 и режим `agents` для завершения Аг-09.
В [P0.4](docs/PokerBaby_P0.md#143-ожидание-решения) симулятор сможет запрашивать решения сразу для нескольких столов и [собирать опыт](docs/PokerBaby_P0.md#153-сбор-опыта) для последующего обучения.
В [P1.9 и P1.10](docs/PokerBaby_P0.md#21-игра-человека-против-обученной-модели) можно будет выбрать поколение обученного бота, сыграть против него в браузере и сравнить свои результаты против разных версий.

## Игра в браузере

```powershell
.\gradlew.bat :poker-engine-web:run
```

Откройте [http://localhost:8080](http://localhost:8080). В Linux / macOS используйте `./gradlew :poker-engine-web:run`. Другой порт можно передать через `--args=8081`.

За столом доступны карты, банк, стеки, история текущей раздачи, фолд, чек, колл, бет и рейз. Размер ставки «до» включает уже поставленные на текущей улице фишки; границы присылает движок. Есть ползунок, быстрые размеры ставок, следующая раздача, новый матч и краткие правила. Интерфейс адаптирован для телефона.

При возможности сделать третью ставку на улице кнопка повышения называется «3-бет». На префлопе это повторное повышение после первого рейза (большой блайнд считается первой ставкой); на постфлопе — повышение рейза на бет. Сделанный 3-бет отмечается в истории и в пошаговом просмотре раздачи. Его размер выбирается в обычном поле ставки или ползунком.

В блоке «За столом» выберите одну из последних 20 раздач и нажмите «Смотреть». Стрелки и ползунок показывают состояние после каждого события, начиная с момента до блайндов. Карты соперника раскрываются только на шаге его вскрытия. «Вернуться к игре» закрывает просмотр без изменения матча. В точке вашего решения доступна кнопка «Продолжить отсюда»: после подтверждения события после этого момента и более поздние раздачи заменяются новым продолжением. Остаток колоды хранится на сервере, порядок карт сохраняется.

Начальные стеки — по 10 000, блайнды — 50/100. Бот использует простую стратегию и получает только свой `PlayerView`. Браузер получает карты соперника только при вскрытии, включая историю событий. Раздачи переносят стеки и меняют баттон; при нулевом стеке матч завершается.

Сервер слушает только локальный адрес `127.0.0.1`. Сессии разделены по cookie: обновление страницы сохраняет матч, перезапуск сервера сбрасывает его. Это локальное демо без аккаунтов и базы данных. HTML/CSS/JavaScript и HTTP-сервер JDK не требуют Node.js, npm или внешних зависимостей времени выполнения.

Сервер хранит до 100 сессий. Через 30 минут простоя сессия истекает. [Контракт API, настройки и правила восстановления](docs/web-api.md).

Проверка веб-модуля выполняется командой `.\gradlew.bat :poker-engine-web:check`.

## Требования

Для запуска Gradle нужен JDK 17 или новее. Gradle 9.9.1 закреплён в Wrapper, глобальная установка Gradle не требуется. Для компиляции, тестов и запуска приложения используется JDK 21 любого поставщика: Gradle использует обнаруженную установленную версию 21. При её отсутствии Gradle автоматически загрузит JDK через [Foojay Toolchains Resolver](https://docs.gradle.org/current/userguide/toolchains.html#sub:download_repositories). Установленный JDK 25 также подходит для запуска Wrapper по [матрице совместимости Gradle](https://docs.gradle.org/current/userguide/compatibility.html).

Первый запуск требует доступа в интернет для загрузки Gradle, JDK и зависимостей.

## Сборка и проверка

Windows PowerShell:

```powershell
.\gradlew.bat build
```

Linux / macOS:

```sh
./gradlew build
```

`build` собирает все модули, запускает быстрые тесты, генерирует Javadoc и отчёты JaCoCo, проверяет покрытие ядра. `check` выполняет те же быстрые проверки без сборки дистрибутивов.

В быстром наборе 489 тестов, из них 265 в ядре, 50 в модуле JSON, 136 в модуле агентов и 38 в веб-модуле. Он включает все сценарии Т-1—Т-15, 10 000 эталонных раздач, стресс-тест на 1 000 раздач, уменьшенные независимые проверки оценщика, тасовки, симуляций и матчей. Быстрые тесты покрывают 1 111 из 1 113 строк ядра (99,82 %). Сборочный порог составляет 90 %.

Отдельный `slowTest` запускает семь тестов с `@Tag("slow")`: полный перебор 2 598 960 пятёрок, 60 000 рук из 6–7 карт, 2,4 млн тасовок, 20 000 раздач, 100 воспроизводимых матчей и стресс-тест на 50 000 раздач. Для полной проверки:

```powershell
.\gradlew.bat build slowTest
```

На push и PR CI запускает быстрый `build` на Ubuntu и Windows. Тяжёлый job запускается на Ubuntu после push в `main`, ежедневно в 06:17 по Москве и вручную через `workflow_dispatch`. [Состав наборов, отчёты и проверка CI](docs/ci.md).

## Полезные команды

Команды ниже приведены для Windows; в Linux / macOS замените `.\gradlew.bat` на `./gradlew`.

```powershell
# Только тесты ядра
.\gradlew.bat :poker-engine-core:test

# Стратегии, изоляция данных, фабрики и адаптер модели (Аг-01–Аг-08, Аг-10–Аг-13)
.\gradlew.bat :poker-engine-agents:check

# Тяжёлые проверки всех модулей
.\gradlew.bat slowTest

# Проверка покрытия ядра для оптимизаций
.\gradlew.bat :poker-engine-core:optimizationCoverage

# Повтор планового режима в PowerShell
New-Item -ItemType Directory -Force build | Out-Null
.\gradlew.bat slowTest --no-build-cache --rerun-tasks --no-daemon --stacktrace | Out-File -Encoding utf8 build/slow.log
python ci/verify_slow.py --forced --log build/slow.log

# Проверка доступных Java toolchains
.\gradlew.bat -q javaToolchains

# Запуск демонстрационной точки входа
.\gradlew.bat :poker-engine-demo:run

# Проверка отсутствия внешних зависимостей времени выполнения в ядре
.\gradlew.bat :poker-engine-core:dependencies --configuration runtimeClasspath

# Замеры публичного оценщика, mask+score и score(mask) после прогрева JVM
.\gradlew.bat :poker-engine-core:benchmarkEvaluator

# Замеры фиксированных и случайных раздач, SeatChips.with и тасовки
.\gradlew.bat :poker-engine-core:benchmarkHands
```

Демонстрационная программа по умолчанию показывает две раздачи одного матча с seed 42, блайндами 50/100 и начальными стеками по 10 000. Фиксированная учебная последовательность: рейз до 250 и колл на префлопе, бет 300 и колл на флопе, два чека на тёрне, бет 500 и колл на ривере. Размеры ограничиваются допустимыми ставками, а при олл-ине борд досдаётся автоматически. Функция выбора действия получает только `PlayerView`; карты показываются при вскрытии.

Первая раздача при seed 42:

```text
Вскрытие human: [2s, Jh]
Вскрытие bot: [4d, Th]
Общие карты: [8h, 3c, Td, 6c, Ts]
Комбинация human: Пара — [Td, Ts, Jh, 8h, 6c]
Комбинация bot: Тройка — [Td, Th, Ts, 8h, 6c]
Победитель: bot.
Сыгранный банк: 2100
Выплаты: [0, 2100]
Итоговые стеки: [8950, 11050]
Банк после выплаты: 0
```

Во второй раздаче баттон переходит к `bot`, стартовые стеки — `[8950, 11050]`. Её выигрывает `human`, и стеки становятся `[10000, 10000]`. Демо сообщает о достижении лимита показа; сам матч ещё продолжается. При нулевом стеке матч заканчивается сразу, независимо от лимита. Случайная политика выбора действий будет добавлена на этапе 7.

Другой seed можно передать аргументом:

```powershell
.\gradlew.bat :poker-engine-demo:run --args=43

# Seed 42, до 10 раздач одного матча
.\gradlew.bat :poker-engine-demo:run --args="42 10"

# Seed 42, до 1000 раздач; текущая политика завершает этот матч за 77 раздач
.\gradlew.bat :poker-engine-demo:run --args="42 1000"
```

Формат аргументов — `[seed] [maxHands]`, по умолчанию `42 2`; лимит должен быть положительным целым числом. Один `Random(seed)` используется на весь матч: каждая новая раздача получает следующую перетасованную колоду из этой последовательности. Первая колода совпадает с `Deck.shuffled(seed)`.

## Базовый API

Все публичные типы ядра находятся в `io.pokerbaby.engine`:

```java
Card ace = Card.parse("As");
Deck original = Deck.shuffled(42);
Deck.Draw draw = original.draw();
Card dealt = draw.card();
Deck advanced = draw.deck();
// original.remaining() == 52; advanced.remaining() == 51

SeatChips stacks = SeatChips.of(10_000, 10_000);
stacks.validateMatchStart();
GameConfig config = GameConfig.DEFAULT; // 50/100
HandMeta meta = new HandMeta("m1-h1", List.of("human", "bot"));
Action raise = Action.raiseTo(250); // полная сумма на улице после повышения
HandHistory history = HandHistory.empty(config, meta, stacks, 0)
        .append(new HandEvent.PostBlind(0, 50));
```

`Deck.ordered(List<Card>)` создаёт полную или частичную колоду для тестов. `Deck.shuffled(RandomGenerator)` принимает внешний источник случайности, включая `SecureRandom`. Объекты и возвращаемые списки неизменяемы. Тип `Action` проверяет структуру команды; допустимость действия в конкретной раздаче проверяет `HandEngine.apply`.

`Deck.shuffled(List<Card>, seed)` и перегрузка с `RandomGenerator` перемешивают заданный набор карт. Тасовка выполняется обратным алгоритмом Фишера — Йетса; выбор индекса использует явную отбраковку для исключения смещения. В `slowTest` входит проверка 2,4 млн тасовок четырёх карт: каждая из 24 перестановок должна встретиться 99 000—101 000 раз. Быстрый набор проверяет все 24 пути выбора индексов и 24 000 тасовок. Старый порядок полной колоды для seed 42 сохранён.

Подробности воспроизводимости, ограничений и порядка событий описаны в [контрактах базовых типов](docs/domain-model.md).

## Розыгрыш раздачи

```java
HandState state = HandEngine.start(GameConfig.DEFAULT,
        new HandMeta("m1-h1", List.of("human", "bot")),
        SeatChips.of(10_000, 10_000), 0, Deck.shuffled(42));

state = HandEngine.apply(state, 0, Action.raiseTo(250));
// Новый state: ход большого блайнда. Прежний объект остаётся действительным.
while (!state.isComplete()) {
    PlayerView view = state.viewFor(state.actingSeat().orElseThrow());
    Action action = view.legalActions().canCheck() ? Action.check() : Action.call();
    state = HandEngine.apply(state, view.seat(), action);
}
HandResult result = state.result().orElseThrow();
// result.pot() == 500; result.finalStacks() == [9750, 10250] по значению
// state.pot() == 0; вклады и ставки очищены после выплаты
HandHistory fullHistory = state.history();
HandHistory playerHistory = state.viewFor(0).history();
```

`LegalActions` содержит доступность фолда и чека, стоимость колла, `Optional<BetRange>` для бета и рейза с включительными `minTo`/`maxTo`. Размер «до» включает уже поставленные фишки. Если игрок в олл-ине, сопернику остаются фолд и колл; когда доплачивать нечего, досдача и выплата происходят автоматически.

`PlayerView` скрывает колоду и приватное событие сдачи сопернику. Карты соперника доступны только после `showdown`. Полное состояние и полная история предназначены для кода, управляющего раздачей. [Контракты движка, сценарии и предварительный замер](docs/hand-engine.md).

## Матч

```java
MatchState match = MatchState.start("m1", List.of("human", "bot"),
        GameConfig.DEFAULT, SeatChips.of(10_000, 10_000), 0);
HandState first = match.nextHand(Deck.shuffled(42));
HandResult firstResult = HandEngine.apply(first, 0, Action.fold()).result().orElseThrow();
MatchState afterFirst = match.afterHand(firstResult);
// afterFirst.stacks() == [9950, 10050] по значению
// afterFirst.buttonSeat() == 1; afterFirst.handNumber() == 2
// afterFirst.nextHandMeta().handId().equals("m1-h2")

HandState second = afterFirst.nextHand(Deck.shuffled(43));
HandResult secondResult = HandEngine.apply(second, 1, Action.fold()).result().orElseThrow();
MatchState afterSecond = afterFirst.afterHand(secondResult);
// afterSecond.stacks() == [10000, 10000] по значению
// afterSecond.buttonSeat() == 0; afterSecond.completedHands() == 2
```

`handNumber()` — номер следующей раздачи, `completedHands()` — число уже применённых результатов. `nextHandMeta()` и `nextHand(deck)` оставляют матч неизменным; переход выполняет `afterHand(result)`. Он сверяет идентификатор раздачи, игроков, блайнды, баттон и начальные стеки. После завершения `isOver()` возвращает `true`, `winnerSeat()` содержит победителя, запуск следующей раздачи запрещён. [Контракты матча и проверки](docs/match.md).

## Оценка и сравнение комбинаций

```java
HandRank result = HandEvaluator.evaluate(List.of(
        Card.parse("As"), Card.parse("Ks"), Card.parse("Qs"),
        Card.parse("Js"), Card.parse("Ts"), Card.parse("2c"), Card.parse("3d")));
// result.category() == HandCategory.STRAIGHT_FLUSH
// result.cards() == [As, Ks, Qs, Js, Ts] по значению
```

Оценщик принимает 5–7 различных карт. Поддерживаются девять категорий, кикеры и младший стрит A-2-3-4-5. `first.compareTo(second)` возвращает положительное число, если первая рука сильнее, и ноль при ничьей. Масти силу комбинации не меняют; при выборе равнозначных физических карт используется стабильный порядок мастей.

Первый локальный замер полного API: около **2,86 млн семикарточных оценок/с** на одном рабочем потоке. Методика, оборудование и границы этого предварительного результата описаны в [документации оценщика](docs/hand-evaluator.md). Замер запускается отдельно от тестов и JaCoCo.

## Воспроизведение и возобновление

```java
HandState first = HandEngine.start(GameConfig.DEFAULT,
        new HandMeta("replay-example", List.of("human", "bot")),
        SeatChips.of(10_000, 10_000), 0, Deck.shuffled(42));
HandState folded = HandEngine.apply(first, 0, Action.fold());
ReplayResult replay = HandReplayer.replay(folded.history());
// replay.steps(): начальный снимок + снимок после каждого события
// replay.outcomeVerified() == true
HandSnapshot beforeAction = replay.decisions().getFirst().snapshot();
HandState resumed = HandEngine.resume(beforeAction, first.deck());
// При наличии исходной колоды используйте HandEngine.resumeFromDeck(beforeAction, originalDeck).
// resumed.equals(first); можно применить другое действие
```

Воспроизведение не требует колоды и допускает неизвестные закрытые карты. Возобновление требует обе известные руки и явно переданный остаток колоды. Подробности, нумерация ошибок, частичные истории и проверки описаны в [контрактах воспроизведения](docs/replay.md).

## Кириллица в терминале Windows

Исходники и вывод Java/Gradle используют UTF-8. Если вместо русских букв видны символы рамок или искажённый текст, настройте ту же кодировку в терминале. В текущем терминале PowerShell выполните:

```powershell
[Console]::InputEncoding = [System.Text.UTF8Encoding]::new($false)
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$OutputEncoding = [Console]::OutputEncoding
.\gradlew.bat :poker-engine-demo:run
```

В VS Code можно сохранить эти команды инициализации в пользовательском профиле PowerShell через `terminal.integrated.profiles.windows`. После изменения профиля закройте старый терминал и создайте новый. Настройки `.vscode` локальные и не входят в Git.

## Структура проекта

| Модуль | Назначение |
| --- | --- |
| `poker-engine-core` | Карты, оценщик, правила, состояние, матч, история и воспроизведение; без внешних зависимостей времени выполнения |
| `poker-engine-json` | Импорт, проверка и экспорт истории раздачи через Jackson Core |
| `poker-engine-agents` | Пять стратегий, синхронный ход, описание версий, фабрики, реестр и адаптер модели |
| `poker-engine-demo` | Консольный пример использования библиотеки |
| `poker-engine-web` | Локальный HTTP-сервер и браузерный стол для игры против бота |

Публичный API ядра размещается в пакете `io.pokerbaby.engine`.

## Отчёты и CI

- Быстрые и тяжёлые тесты — `<модуль>/build/reports/tests/{test,slowTest}/index.html` и XML в `<модуль>/build/test-results/{test,slowTest}/`.
- Покрытие: `<модуль>/build/reports/jacoco/test/html/index.html` и XML рядом с каталогом `html`.
- Javadoc: `<модуль>/build/docs/javadoc/index.html`.
- Конфигурация GitHub Actions выполняет сборку на Windows и Linux с Java 21 при push, pull request и ручном запуске. Отчёты сохраняются как артефакты; результаты доступны во вкладке Actions репозитория.

Отчёты появляются для задач, у которых есть соответствующие исходники и данные выполнения. Задачи `benchmarkEvaluator` и `benchmarkHands` запускаются вручную и не входят в обязательные проверки каждого коммита. Плановый CI проверяет корректность. Для сравнения времени сборки предусмотрен ручной workflow `Paired build measurements`.

## Документы

- [Актуальное техническое задание](docs/specification.md).
- [План реализации](docs/implementation-plan.md).
- [Контракты базовых типов и колоды](docs/domain-model.md).
- [Оценка комбинаций, проверки и предварительный замер](docs/hand-evaluator.md).
- [Полная раздача: API, торговля, выплаты и проверки](docs/hand-engine.md).
- [Матч: перенос стеков, смена баттона и завершение](docs/match.md).
- [Воспроизведение: снимки, точки решений и возобновление](docs/replay.md).
- [JSON версии 1, примеры и коды ошибок](docs/history-json.md).

Тесты связываем с идентификаторами требований ТЗ. Основные решения: неизменяемые состояния, целочисленные фишки `long`, внешние метаданные и случайность, отдельные типы игрового состояния и снимка воспроизведения.
