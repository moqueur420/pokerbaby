# P0.2. История раздачи в JSON версии 1

Один документ хранит одну раздачу. Для импорта достаточно Java 21,
`poker-engine-json` и его зависимостей. Ядро проверяет ставки и выплаты
через [HandReplayer](replay.md). Jackson Core используется внутри JSON-модуля.

## Импорт и экспорт

Пример запускается из корня проекта с модулем `poker-engine-json` в classpath.
Он читает [фолд](../examples/p0/valid/fold.json), экспортирует обе версии
истории и показывает итоговые стеки.

```java
import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.json.HandHistoryJson;
import io.pokerbaby.engine.json.HistoryFormatException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

class ImportHand {
    public static void main(String[] args) throws IOException {
        var source = Path.of("examples/p0/valid/fold.json");
        try {
            var history = HandHistoryJson.readCompleted(Files.readAllBytes(source));
            var replay = HandReplayer.replay(history);
            System.out.println(replay.lastSnapshot().stacks()); // [9950, 10050]
            var dir = Files.createTempDirectory("pokerbaby-");
            Files.write(dir.resolve("full.json"), HandHistoryJson.write(history));
            Files.write(dir.resolve("player0.json"), HandHistoryJson.writeForPlayer(history, 0));
            System.out.println(dir);
        } catch (HistoryFormatException error) {
            System.err.println(error.getMessage());
            throw error;
        }
    }
}
```

Для [остановки в точке решения](../examples/p0/valid/decision.json) или пустого
массива событий используйте `read(bytes)`. Метод `readCompleted(bytes)`
дополнительно требует завершения всех выплат. Обрыв обязательной цепочки
событий оба метода отклоняют. У [завершённой раздачи с неполным вскрытием](../examples/p0/valid/unknown.json)
суммы проверены, но `replay.outcomeVerified()` равен `false`.

`write(history)` сохраняет все переданные карты. Перед показом игроку вызывайте
`writeForPlayer(history, seat)` для места 0 или 1. Метод проверяет исходную
историю, удаляет приватную сдачу сопернику через `forPlayer` и проверяет результат.
Публичные вскрытия остаются. Для просмотра раннего шага берите
`step.snapshot().forPlayer(seat)`, чтобы не показать будущую руку.

## Схема и каноническая запись

См. [пример из §6.3](../examples/p0/valid/spec.json). Кодировка UTF-8, без BOM,
отступов и перевода строки в конце. Кириллица сохраняется. Ключи объектов
при чтении могут идти в любом порядке. Порядок массивов сохраняется.
Все поля обязательны, кроме явно оговорённых. Повторы и лишние ключи запрещены.

| Поле в порядке записи | Значение |
|---|---|
| `schemaVersion` | Целое 1 |
| `handId` | Непустая строка с хотя бы одним непробельным символом, пробелы по краям сохраняются |
| `startedAt` | Необязательное время по `Instant.parse`, запись по `Instant.toString` в UTC |
| `smallBlind`, `bigBlind` | 1 ≤ малый ≤ большой ≤ 10¹² |
| `buttonSeat` | 0 или 1 |
| `players` | Два объекта в порядке мест 0, 1. В каждом `seat`, `id`, `stack`. Идентификаторы различны и подчиняются правилам `handId`. Стеки положительны, сумма ≤ 2 × 10¹² |
| `events` | События в хронологическом порядке |

Все числа целые. Дроби, экспоненты, строки с числами и `null` запрещены.
Внутри матча отдельный стек может превышать 10¹². Карта состоит из ранга
`23456789TJQKA` и масти `cdhs`. Например, `As` обозначает туза пик.

Первый ключ события — `type`. Далее поля записываются в порядке из таблицы.

| Значение `type` | Поля | Смысл |
|---|---|---|
| `post_blind` | `seat, amount` | Малый, затем большой блайнд |
| `deal_hole` | `seat, cards` | Две приватные карты. Событие можно опустить для любого места |
| `action` | `seat, action, to` | Для FOLD, CHECK и CALL поле `to` запрещено. Для BET и RAISE это обязательный положительный итоговый вклад на улице |
| `deal_board` | `street, cards` | FLOP содержит три карты, TURN и RIVER по одной |
| `return_uncalled` | `seat, amount` | Возврат непокрытой части ставки |
| `showdown` | `seat, cards, category` | Две карты в порядке руки и имя из `HandCategory` |
| `payout` | `seat, amount` | Выплата из банка. При ничьей нужны две выплаты |

В документ не входят seed, несданные карты, состояние сессии, стратегия и
признак проверки исхода. При записи в NDJSON разделитель LF добавляет вызывающий код.

## Диагностика

`HistoryFormatException` предоставляет `code()`, `path()`, `eventNumber()`,
`byteOffset()` и исходную причину через `getCause()`, если она есть.
Индексы в пути и смещения байтов начинаются с нуля, номера событий — с единицы.
При отсутствии обязательного события после N записей номер равен N + 1.
Например, [ошибочный возврат](../examples/p0/invalid/refund.json)
даёт `INVALID_HISTORY`, путь `$.events[5]` и номер 6.

| Этап проверки | Коды |
|---|---|
| UTF-8, синтаксис, единственность документа и ключей | `INVALID_JSON`, `DUPLICATE_FIELD` |
| Версия и структура | `UNSUPPORTED_VERSION`, `MISSING_FIELD`, `UNKNOWN_FIELD`, `UNKNOWN_EVENT`, `INVALID_VALUE` |
| Правила игры | `INVALID_HISTORY` с причиной `ReplayException` |
| Завершённость при `readCompleted` | `INCOMPLETE_HAND` |

Аргумент Java `null` приводит к `NullPointerException`. Неверный номер
места в `writeForPlayer` приводит к `IllegalArgumentException`.

## Проверки J-01–J-09

В Windows запустите из корня проекта следующие команды.

```powershell
.\gradlew.bat :poker-engine-json:build
python examples/p0/check.py examples/p0/expected
.\gradlew.bat build slowTest :poker-engine-core:optimizationCoverage --no-build-cache --rerun-tasks
```

В Linux используйте `./gradlew` и `python3`. Задача `build` включает Javadoc,
JUnit и `verifyJsonDependencies`. Скрипт Python отдельно проверяет целостность
контрольной серии. В [комплекте P0](../examples/p0/README.md) также есть
конфигурации и команды будущего симулятора P0.4.

Тесты [HandHistoryJsonTest](../poker-engine-json/src/test/java/io/pokerbaby/engine/json/HandHistoryJsonTest.java)
проверяют побайтное совпадение семи примеров и 16 историй серии, все строки
[errors.csv](../examples/p0/expected/errors.csv), девять вариантов видимости
рук и 256 раздач движка. [HistoryValidationTest](../poker-engine-json/src/test/java/io/pokerbaby/engine/json/HistoryValidationTest.java)
проверяет аргументы API, ограничения формата, порядок диагностики и позиции ошибок.
