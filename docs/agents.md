# Игровые агенты

В P0.3.1 реализованы синхронное решение и реестр из [§8.1 и §8.3 ТЗ](PokerBaby_P0.md#81-публичный-контракт).
Модуль `poker-engine-agents` экспортирует типы ядра через Gradle-зависимость `api`.
Для работы достаточно Java 21 и `poker-engine-core`.

## Пять встроенных стратегий P0.3.2

`AgentRegistry.standard()` создаёт реестр с пятью фабриками. До вызова `freeze()`
можно добавить свои стратегии. Конструктор `new AgentRegistry()` по-прежнему создаёт
пустой реестр.

| Идентификатор | Выбор хода по [§9 ТЗ](PokerBaby_P0.md#9-p03-пять-базовых-стратегий) |
| --- | --- |
| `calling-v1` | Делает CHECK, иначе CALL, включая доплату всем стеком. |
| `random-v1` | Выбирает один из допустимых типов в порядке FOLD, CHECK, CALL, BET, RAISE. Для BET и RAISE выбирает итоговый вклад на улице от `minTo` до `maxTo` включительно. |
| `tight-v1` | Бесплатно делает CHECK. На префлопе уравнивает с парой или двумя картами от десятки, на постфлопе с парой или более сильной комбинацией. Учитывает пару на доске. В остальных платных позициях сдаётся. |
| `aggressive-v1` | Если можно поставить или повысить, при результате `nextInt(100)` от 0 до 69 выбирает минимальную сумму. В остальных случаях делает CHECK или CALL. |
| `heuristic-v1` | По одному `nextDouble()` проверяет по порядку фолд при доплате свыше трёх BB и значении ниже 0,18, минимальное повышение выше 0,88 и ставку в половину банка выше 0,58. Сумму округляет вниз и ограничивает разрешённым диапазоном. Иначе делает CHECK или CALL. |

`calling-v1` и `tight-v1` не используют генератор. `random-v1` вызывает `nextInt(n)`
для выбора типа. Только при выборе ставки с разными границами он дополнительно
вызывает `nextLong(minTo, maxTo + 1)`. У `aggressive-v1` без возможности ставки
или повышения обращений к генератору нет.

Пример одной раздачи с A на месте 0 и B на месте 1. Начальные значения генераторов
заданы для примера.

```java
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.AgentTurn;
import io.pokerbaby.engine.*;
import java.util.List;
import java.util.Random;

final class ExampleHand {
    static HandState play() {
        var registry = AgentRegistry.standard();
        registry.freeze();
        var players = registry.createPlayers("aggressive-v1", "tight-v1");
        var randomA = new Random(7);
        var randomB = new Random(11);
        var state = HandEngine.start(GameConfig.DEFAULT, new HandMeta("hand", List.of("A", "B")),
                SeatChips.of(10_000, 10_000), 0, Deck.shuffled(42));
        while (!state.isComplete()) {
            int seat = state.actingSeat().orElseThrow();
            state = seat == 0 ? AgentTurn.play(state, 0, players.a(), randomA)
                    : AgentTurn.play(state, 1, players.b(), randomB);
        }
        return state;
    }
}
```

`AgentTurn.play` выполняет один ход. При завершённой раздаче возвращает исходное
состояние без вызова агента. При несовпадении места отклоняет вызов до решения.
Агент получает только свой `PlayerView` и генератор. Ядро проверяет и применяет
ход. Ошибки агента и ядра передаются вызывающему коду.

## Пример пользовательской стратегии

```java
import io.pokerbaby.agents.*;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.PlayerView;

import java.util.random.RandomGenerator;

final class SampleAgent implements PokerAgent {
    @Override
    public Action decide(PlayerView observation, RandomGenerator random) {
        return observation.legalActions().canCheck() ? Action.check() : Action.call();
    }

    static AgentRegistry.Players newPlayers() {
        var registry = new AgentRegistry();
        var descriptor = AgentDescriptor.standard("sample-v1");
        registry.register(new AgentFactory.Direct(descriptor, SampleAgent::new));
        registry.freeze();
        return registry.createPlayers("sample-v1", "sample-v1");
    }
}
```

Можно передать конструктор в `AgentFactory.Direct` или
реализовать `AgentFactory` с методами `descriptor()` и `create()`.
Фабрика должна создавать новый объект при каждом вызове. Ссылка на конструктор
подходит и для стратегии без состояния. JVM может повторно использовать объект
лямбды без захваченных переменных.

## Жизненный цикл

1. Зарегистрируйте фабрики до запуска. Реестр сохраняет неизменяемое описание
   каждой стратегии. Повторный идентификатор вызывает `IllegalArgumentException`.
2. Вызовите `freeze()`. После этого состав реестра зафиксирован. Попытка регистрации
   после фиксации или выбора до неё вызывает `IllegalStateException`.
3. Получите фабрику через `require(id)` или создайте двух игроков через
   `createPlayers(idA, idB)`. Поиск точный, с учётом регистра и версии.
   Неизвестный идентификатор вызывает `IllegalArgumentException` до создания игроков.
   Для A и B разрешена одна фабрика. Реестр отклоняет `null` и общий экземпляр.
4. Создавайте игроков заново перед каждой независимой раздачей и каждой стороной
   пары. В матче сохраните экземпляры до конца матча. Методы `a()` и `b()`
   соответствуют логическим участникам независимо от их мест.
5. Исполнитель передаёт в `decide` только `state.viewFor(actor)` и генератор
   действующего участника. Полученный ход применяет `HandEngine.apply`.
   В завершённой раздаче вызовов нет. При ошибке агента подстановка другого хода запрещена.

Фабрика отвечает за неизменность настроек, безопасность одновременных вызовов
и отсутствие общего состояния участников. Реестр не хранит предыдущие экземпляры
и не контролирует содержимое пользовательского кода.

## Версии

`AgentDescriptor.standard(id)` задаёт `player-view-v1` и `core-action-v1`.
Меняйте `agentId` при изменении правил стратегии или порядка случайных выборов.
Схемы входа и действий имеют отдельные версии.

Для весов задавайте вместе `modelVersion` и `modelSha256`. Для дополнительных
параметров передавайте в `parametersSha256` контрольную сумму их канонического
представления. Хеши содержат по 64 шестнадцатеричные цифры и сохраняются
в нижнем регистре. Отсутствующие значения задаются через `Optional.empty()`.

## P0.3.4. Адаптер модели

По [§8.4 ТЗ](PokerBaby_P0.md#84-данные-и-выбор-действия) один адаптер отвечает
за подготовку позиции и перевод ответа в ход. Для проверки на Java доступен
`SinglePositionEvaluator.uniform`. Он возвращает одинаковые веса для всех
разрешённых действий и нули для остальных. Файлы модели ему не нужны.

### Регистрация и одиночный ход

```java
import io.pokerbaby.agents.*;
import io.pokerbaby.engine.*;
import java.util.List;
import java.util.Optional;
import java.util.Random;

public final class ModelExample {
    public static void main(String[] args) {
        var descriptor = new AgentDescriptor("uniform-v1",
                ModelAdapter.OBSERVATION_VERSION, ModelAdapter.ACTION_VERSION,
                Optional.empty(), Optional.empty(), Optional.empty());
        var registry = AgentRegistry.standard();
        registry.register(new AgentFactory.Model(descriptor,
                () -> SinglePositionEvaluator.uniform(descriptor)));
        registry.freeze();

        var start = HandEngine.start(GameConfig.DEFAULT, new HandMeta("hand", List.of("A", "B")),
                SeatChips.of(10_000, 10_000), 0, Deck.shuffled(42));
        var factory = registry.require("uniform-v1");
        var next = AgentTurn.play(start, 0, factory.create(), new Random(7));

        // Повтор той же позиции с отложенным ответом.
        if (factory instanceof AgentFactory.Model model) {
            var adapter = model.createAdapter();
            var input = adapter.prepare(start.viewFor(0));
            var output = SinglePositionEvaluator.uniform(descriptor).evaluate(input);
            var decision = adapter.resolve(input, output, new Random(7));
            if (!next.equals(HandEngine.apply(start, 0, decision.action()))) {
                throw new AssertionError("Ходы различаются");
            }
            System.out.println(decision.action());
        }
    }
}
```

`AgentFactory.Model.create()` создаёт отдельного игрока и вызывает поставщика
локального оценщика. При каждом ходе обёртка выполняет `prepare`, затем
`evaluate` и `resolve`. Вариант `createAdapter()` даёт доступ к этим же операциям
подготовки и выбора без создания локального оценщика. Планирование пакетов и
маршрутизация ответов по `requestId` относятся к P0.4.

### Вход и маска действий

`prepare` принимает `PlayerView` действующего игрока до хода. Схема
`visible-position-v1` включает место, баттон, блайнды, стартовые и текущие стеки,
улицу, свои карты, открытую доску, банк, вклады, размер последнего полного
повышения, видимые события и допустимые действия. В `input.features()` нет
заголовка истории, имён игроков, номера раздачи, времени, результата, колоды
и генератора. Описание версий доступно отдельно через `input.descriptor()`.

Порядок индексов закреплён в тестовой схеме `min-max-v1`. Методы
`input.mask()` и `input.actions()` возвращают неизменяемые списки.

| Индекс | Действие | На префлопе при стеках 10 000 и блайндах 50/100 | При стеке баттона 150 |
| --- | --- | --- | --- |
| 0 | FOLD | FOLD | FOLD |
| 1 | CHECK | Закрыт | Закрыт |
| 2 | CALL | CALL | CALL |
| 3 | Минимальный BET или RAISE | RAISE до 200 | RAISE до 150 |
| 4 | Максимальный BET или RAISE | RAISE до 10 000 | Закрыт как повтор индекса 3 |

Сумма ставки означает общий вклад на улице. Для недоступного индекса маска
содержит `false`, а соответствующая ячейка списка действий — `Optional.empty()`.
При пустой маске подготовка завершается ошибкой.

### Признаки и действия P1

Для [P1.2 и P1.3](p1.md) передайте в `AgentDescriptor` пару
`ModelAdapter.HU_FEATURES_VERSION` и `ModelAdapter.POT_GRID_VERSION`.
`ModelAdapter` и `AgentFactory.Model` проверяют совместимость схем до игры.
Смешивать схемы P0 и P1 нельзя.

В схеме `hu-features-v1` метод `prepare` один раз вычисляет вектор
из `input.features()`. Метод `input.x()` возвращает копию массива `float[128]`.
Для P0 вызов `x()` приводит к `IllegalStateException`.
В [таблице признаков](PokerBaby_P1.md#p12-признаки-позиции) парные поля
начинаются с действующего игрока. Суммы в позициях 110–122 делятся на сумму
фишек и большого блайнда с округлением в `float` только после деления.
Последние три счётчика учитывают ходы соперника с начала текущей улицы.

В `pot-grid-v1` индексы 0–3 совпадают с P0. Для 4, 5 и 6 берётся треть,
половина и весь банк после уравнивания. К текущей ставке игрока прибавляются
доплата и округлённая доля банка. Результат ограничивается диапазоном ядра.
Индекс 7 соответствует максимуму. У повторяющейся суммы доступен только первый
индекс. Например, на первом ходу со стеками 10 000 и блайндами 50/100 маска
`10110011` разрешает FOLD, CALL и RAISE до 200, 300 или 10 000.

### Ответ модели и воспроизводимость

Ответ содержит ссылку на исходный `ModelInput` и фактическое описание оценщика.
Для локальной привязки `resolve` проверяет идентичность объекта запроса.
Даже для одинаковых карт нельзя передать ответ от другой подготовки.
Версии стратегии, признаков, действий, весов и контрольные суммы должны совпадать.

- `ModelOutput.Selected` задаёт один разрешённый индекс и необязательные
  `logProb` и `value`. Случайные числа не расходуются.
- `ModelOutput.Policy` задаёт по одному неотрицательному конечному весу на индекс
  и необязательное `value`. У запрещённых индексов вес равен нулю.
  Сумма весов должна быть положительной и конечной. Адаптер делает один вызов
  `nextDouble()` и сохраняет натуральный логарифм вероятности выбранного варианта.

Несовместимые ответы отклоняются до случайного выбора. Все оценки должны быть
конечными, `logProb` не может быть положительным. `ModelAdapter.Decision`
сохраняет вход, индекс и доступные оценки. Вызов `action()` возвращает ход для
`HandEngine.apply`. Запись опыта после применения хода входит в P0.4.

## Проверки Аг-01–Аг-08 и Аг-10–Аг-13

В Windows выполните `.\gradlew.bat :poker-engine-agents:check`, в Linux и macOS
выполните `./gradlew :poker-engine-agents:check`. Для полной быстрой сборки замените
имя задачи на `build`.

[StandardAgentTest](../poker-engine-agents/src/test/java/io/pokerbaby/agents/StandardAgentTest.java)
проверяет решения Аг-01–Аг-06 на позициях ядра. Управляемый генератор проверяет
методы, границы, порядок и число обращений.
[AgentTurnTest](../poker-engine-agents/src/test/java/io/pokerbaby/agents/AgentTurnTest.java)
проверяет вызов агента и обработку ошибок, а также сверяет все ходы и итоги
16 раздач `random-v1` против `calling-v1` с [pairs.csv](../examples/p0/expected/pairs.csv).
Тест берёт готовые начальные значения из таблицы. Генерация этих значений по PB1
и проверка файлов симулятора входят в P0.4.

[AgentRegistryTest](../poker-engine-agents/src/test/java/io/pokerbaby/agents/client/AgentRegistryTest.java)
проверяет [Аг-10](PokerBaby_P0.md#103-приёмка-расширяемого-интерфейса) через публичный API
и применяет решения двух участников в ядре.
[AgentDescriptorTest](../poker-engine-agents/src/test/java/io/pokerbaby/agents/AgentDescriptorTest.java)
проверяет версии, наличие весов и формат контрольных сумм.

### P0.3.3. Автоматическое завершение и изоляция данных

**Аг-07.** В `AgentTurnTest` использован порядок карт из
[`automatic.json`](../examples/p0/valid/automatic.json). При стеках 50 и 100
оба игрока выставляют весь стек блайндами. Движок возвращает 50 фишек месту 1,
открывает доску и выплачивает этому же месту банк 100. Итоговые стеки равны
`[0, 150]`. Тест меняет игроков местами при тех же стеках и баттоне 0.
Для обеих рассадок вызов `AgentTurn.play` после расчёта сохраняет исходное
состояние. Любое обращение к агенту или его генератору приводит к ошибке теста.

**Аг-08.** [AgentIsolationTest](../poker-engine-agents/src/test/java/io/pokerbaby/agents/AgentIsolationTest.java)
проверяет пять стратегий на обоих местах на префлопе, флопе, тёрне и ривере.
При одинаковых идентификаторах, собственных картах, открытой доске и предыдущих
ходах тест меняет руку соперника, будущие карты или оба набора сразу. На ривере
меняется только рука соперника. Для трёх начальных значений генератора сравниваются
`PlayerView`, полученный агентом до хода, действие в истории ядра и следующее
значение генератора. После хода доска и результат могут различаться.

Для отдельного запуска Аг-07 и Аг-08 в PowerShell используйте команду

```powershell
.\gradlew.bat :poker-engine-agents:test --tests '*AgentIsolationTest' --tests '*AgentTurnTest.blindsSettleOnceWithoutAnyAgentDecision'
```

### Проверки адаптера

- **Аг-11.** `AgentIsolationTest` повторяет смену скрытых карт для входа модели
  и отдельно меняет идентификаторы раздачи, игроков и время старта.
- **Аг-12.** [ModelAdapterTest](../poker-engine-agents/src/test/java/io/pokerbaby/agents/ModelAdapterTest.java)
  сверяет маски и суммы, короткий олл-ин, отсутствие хода и ошибки выбора.
- **Аг-13.** Тот же тест сравнивает немедленное и отложенное решения, следующее
  значение генератора и обработку несовместимых ответов.
  [ModelFactoryTest](../poker-engine-agents/src/test/java/io/pokerbaby/agents/client/ModelFactoryTest.java)
  подключает тестовую модель через публичный API из другого пакета.

### Веб-стол и приёмка

[Пример запуска стола с моделью](web-api.md#выбор-соперника) использует тот же
реестр и одиночную оценку. [WebOpponentTest](../poker-engine-web/src/test/java/io/pokerbaby/web/WebOpponentTest.java)
сверяет представления игроков и независимость генераторов двух сессий.
[PokerBabyWebTest](../poker-engine-web/src/test/java/io/pokerbaby/web/PokerBabyWebTest.java)
проверяет выбор соперника по сессии и сохранение стола при ошибке модели.
[Отчёт P0.3.6](p0-3.md) содержит результаты Аг-01–Аг-14 и команды для повторения С-08.
