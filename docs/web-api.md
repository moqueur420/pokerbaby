# Локальный стол PokerBaby

## Запуск и срок жизни

`./gradlew :poker-engine-web:run` открывает HTTP-сервер на 127.0.0.1.
Допустимы localhost и 127.0.0.1 с фактическим портом. Для порта 80
номер можно опустить. Порт 0 назначает ОС. У всех POST проверяется источник.
Приложение само проверяет единственный Host до маршрутизации. Для получения
единого JSON при дублировании Host Gradle передаёт только приложению и его тестам
параметр JDK `-Dsun.net.httpserver.disableHostValidation=true`. При прямом
запуске java без этого параметра некоторые сборки JDK отклоняют такие запросы
раньше обработчика и возвращают HTTP 400.

| Свойство JVM сервера | Значение по умолчанию |
| --- | --- |
| `pokerbaby.maxSessions` | 100 |
| `pokerbaby.idleTimeout` | PT30M |
| `pokerbaby.cleanupInterval` | PT1M |

Интервалы задаются в формате ISO 8601. Параметры должны быть положительными.
Для запуска с другими значениями можно задать переменную среды
`JAVA_TOOL_OPTIONS` для процесса запуска или передать свойства JVM дистрибутива.
Архив содержит до 20 раздач. Срок отсчитывается от завершения успешного запроса
к столу. Статические файлы и ошибки не продлевают его. Активные запросы
защищают свою сессию от очистки. Вся информация исчезает при перезапуске.
Сервер использует разные экземпляры SecureRandom для колоды и бота.

## Выбор соперника

При обычном запуске за второе место играет `heuristic-v1`. При запуске из Java
сервер получает поставщика фабрик. Например, этот стол использует тестовую
модель с равномерным выбором среди допустимых действий.

```java
import io.pokerbaby.agents.*;
import io.pokerbaby.web.PokerBabyWeb;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;

public final class ModelTable {
    public static void main(String[] args) throws Exception {
        var descriptor = new AgentDescriptor("uniform-v1",
                ModelAdapter.OBSERVATION_VERSION, ModelAdapter.ACTION_VERSION,
                Optional.empty(), Optional.empty(), Optional.empty());
        var registry = AgentRegistry.standard();
        registry.register(new AgentFactory.Model(descriptor,
                () -> SinglePositionEvaluator.uniform(descriptor)));
        registry.freeze();
        var opponent = registry.require("uniform-v1");
        try (var table = new PokerBabyWeb(0, () -> opponent)) {
            System.out.println("http://127.0.0.1:" + table.port());
            new CountDownLatch(1).await();
        }
    }
}
```

Для встроенной стратегии достаточно выбрать, например, `registry.require("tight-v1")`.
Соперника назначает сервер при открытии сессии. Вкладки с общей cookie видят
один стол. Каждый новый матч получает отдельного игрока от выбранной фабрики.
Переход между раздачами и возврат к решению сохраняют этого игрока. При возврате
восстанавливается порядок карт, но генератор решений и внутреннее состояние
пользовательской стратегии не перематываются.

Бот получает свой `PlayerView` через `AgentTurn`. Если модель вернула запрещённый
ход или выбросила исключение, сервер отвечает `500 INTERNAL_ERROR`. Клиент может
перечитать последнюю подтверждённую позицию через `GET /api/state`. Версия стола
остаётся прежней, сервер не подставляет другой ход.

## Команды

Только GET /api/state открывает сессию и выдаёт cookie. Поля matchId и handId
представляют собой непрозрачные строки. Клиент возвращает их без преобразований.
Версия начинается с нуля и увеличивается один раз за успешную команду вместе с
ходами бота. Новый матч меняет matchId и сохраняет непрерывную нумерацию версий.

| Адрес | Вход |
| --- | --- |
| GET /api/state | Без полей. Ответ включает history и список раздач |
| GET /api/replay | matchId и hand в строке запроса |
| POST /api/action | matchId, handId, version, type. Для BET и RAISE добавить to, итоговый вклад за улицу |
| POST /api/next, POST /api/new | matchId, handId, version активного стола |
| POST /api/resume | matchId, handId и version открытого повтора, hand из handNumber и номер step |

Для POST применяется форма application/x-www-form-urlencoded в UTF-8 размером
до 4 096 байт. При тайм-ауте нужно прочитать стол, не повторяя команду.

В повторе N событий хранятся в events. Шаги от 0 до N содержат number,
prefixEnd, state и canResume. Журнал шага i берёт первые i событий и
пропускает deal_hidden. Подпись шага использует исходное событие i − 1.
В нулевом шаге событий нет. Карты бота открываются только при его вскрытии.
Сервер хранит последний повтор и проверяет выбранное решение по собственному
снимку. При успешном возврате исходная колода сверяется с известными картами,
после чего отбрасываются продолжение и более поздние раздачи.

## Отказы

Поле code предназначено для программы, error содержит сообщение на русском.

| HTTP | code | Действие |
| --- | --- | --- |
| 400 | INVALID_REQUEST, INVALID_ACTION | Проверить поля и допустимость хода |
| 403 | INVALID_HOST, INVALID_ORIGIN | Перейти на локальный адрес |
| 404, 405 | NOT_FOUND, METHOD_NOT_ALLOWED | Проверить путь и метод. Для 405 доступен Allow |
| 409 | SESSION_LOST, MATCH_CHANGED, HAND_CHANGED, STALE_VERSION | Закрыть повтор, перечитать стол и выбрать действие заново |
| 409 | HAND_UNAVAILABLE, RESUME_UNAVAILABLE, STATE_CONFLICT | Перечитать состояние и список раздач |
| 413, 415 | BODY_TOO_LARGE, UNSUPPORTED_MEDIA | Проверить размер формы и тип содержимого |
| 500, 503 | INTERNAL_ERROR, SESSION_LIMIT | Повторить чтение позже |
