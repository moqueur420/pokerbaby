# Регистрация игровых агентов

В P0.3.1 реализованы синхронное решение и реестр из [§8.1 и §8.3 ТЗ](PokerBaby_P0.md#81-публичный-контракт).
Модуль `poker-engine-agents` экспортирует типы ядра через Gradle-зависимость `api`.
Для работы достаточно Java 21 и `poker-engine-core`.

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

Начальный реестр пуст. Можно передать конструктор в `AgentFactory.Direct` или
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

## Проверка Аг-10

В Windows выполните `.\gradlew.bat :poker-engine-agents:check`, в Linux и macOS
выполните `./gradlew :poker-engine-agents:check`. Для полной быстрой сборки замените
имя задачи на `build`.

[AgentRegistryTest](../poker-engine-agents/src/test/java/io/pokerbaby/agents/client/AgentRegistryTest.java)
проверяет [Аг-10](PokerBaby_P0.md#103-приёмка-расширяемого-интерфейса) через публичный API
и применяет решения двух участников в ядре.
[AgentDescriptorTest](../poker-engine-agents/src/test/java/io/pokerbaby/agents/AgentDescriptorTest.java)
проверяет версии, наличие весов и формат контрольных сумм.

Пять встроенных стратегий, адаптер модели и подключение к игре относятся к следующим
этапам P0.3.
