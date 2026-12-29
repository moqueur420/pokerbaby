"""Local P1.7.1 reports. Only aggregate counts and synthetic hand classes leave the reader."""

import json
from pathlib import Path

from . import plan
from .checkpoints import atomic_file
from .plan import read_json


def _percent(fraction):
    return "—" if fraction is None else f"{100 * fraction:.2f} %"


def _matrix(root, diagnostics, leaderboard):
    """Embed a compact subset of each checked chart for direct viewing offline."""
    charts = []
    for row, score in zip(diagnostics, leaderboard["scores"], strict=True):
        spots = []
        for spot in row["scenarios"].values():
            classes = [{"name": c["hand"], "n": c["combinations"],
                        "p": [round(v, 9) for v in c["mean"]], "observed": c["observed"]["counts"]}
                       for c in spot["classes"]]
            spots.append({"actions": spot["actions"], "classes": classes,
                          "p": spot["mean"], "observed": spot["observed"]["counts"]})
        charts.append({"generation": row["generation"], "score": score["bbPer100"],
                       "sha": row["modelSha256"], "spots": spots})
    data = {"leader": leaderboard["candidate"]["generation"], "charts": charts}
    payload = json.dumps(data, ensure_ascii=True, separators=(",", ":"), allow_nan=False)
    template = Path(__file__).with_name("ranges.html").read_text(encoding="utf-8")
    with atomic_file(root / "ranges.html") as output:
        output.write(template.replace("<!--DATA-->", payload.replace("<", r"\u003c")))


def _position(rows, data):
    k = data["generation"]
    for role, stats in data["positions"].items():
        n = stats["preflopHands"]
        vpip = f"{stats['vpipHands']}/{n} · {_percent(stats['vpip'])}"
        pfr = f"{stats['pfrHands']}/{n} · {_percent(stats['pfr'])}"
        rows.append(f"| G{k} | {role} | {stats['hands']} | {stats['bbPer100']:+.4f} | {vpip} | {pfr} |")


def write(root, run, leaderboard, metrics, diagnostics, checks):
    _matrix(root, diagnostics, leaderboard)
    scores, winner = leaderboard["scores"], leaderboard["candidate"]
    first, last = scores[0], scores[-1]
    peak = winner["bbPer100"]
    training = checks["training"]
    reference = run["reference"]["identity"]
    total_bytes = sum(file.stat().st_size for file in root.rglob("*") if file.is_file()
                      and file.name not in ("training-report.md", "candidate.json"))
    rows = [
        "# PokerBaby · P1.7.1 · Отбор с учётом стартовых рук",
        "",
        f"**Кандидат G{winner['generation']} · {peak:+.4f} BB/100. Ожидает проверки P1.8.**",
        "",
        f"Эксперимент `{run['experimentId']}` · профиль `{run['plan']['policyProfile']}`  ",
        f"SHA-256 ONNX кандидата `{winner['modelSha256']}`  ",
        f"Исходный ориентир — G{reference['generation']} из эксперимента `{reference['experimentId']}`.",
        "",
        f"На отборе G0 получила {first['bbPer100']:+.4f} BB/100, "
        f"G{last['generation']} получила {last['bbPer100']:+.4f} BB/100. "
        f"Разница между кандидатом и собственной G0 составила {peak - first['bbPer100']:+.4f} BB/100. "
        f"Разница между максимумом и G{last['generation']} составила {peak - last['bbPer100']:.4f} BB/100. "
        "Сравнение с прежней моделью на независимых колодах ещё предстоит провести.",
        "",
        "[Матрицы решений по всем классам](ranges.html) · [Проверки](diagnostics/checks.json) · "
        "[Отбор](selection.json) · [План](run.json) · [Журнал](metrics.ndjson)",
        "",
        "## Отбор против пяти соперников",
        "",
        f"Сыграно {training['hands']} учебных и {checks['selection']['hands']} отборочных рук. "
        f"В каждой точке {first['hands']} отборочных рук. Числа в таблице выражены в BB/100. "
        "У всех ботов одинаковый вес. G0 исключена из конкурса.",
        "",
        "| Версия | Среднее | " + " | ".join(plan.BOTS) + " |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    bb = run["plan"]["table"]["bigBlind"]
    for score in scores:
        k = score["generation"]
        report = read_json(root / "selection" / f"G{k}" / "report.json")
        by_bot = {s["opponentId"]: 100 * s["netA"] / (bb * s["hands"]) for s in report["series"].values()}
        values = " | ".join(f"{by_bot[bot]:+.4f}" for bot in plan.BOTS)
        rows.append(f"| [G{k}](diagnostics/G{k}/ranges.json) | {score['bbPer100']:+.4f} | {values} |")

    rows.extend(["", "## Игра по позиции", "",
                 "VPIP — руки с добровольным коллом или повышением до флопа. PFR — руки с повышением. "
                 "В знаменатель входят только руки, где модель принимала решение до флопа. "
                 "BB/100 включает все руки в позиции.", "",
                 "| Версия | Место | Рук | BB/100 | VPIP | PFR |", "| --- | --- | ---: | ---: | ---: | ---: |"])
    for data in diagnostics:
        _position(rows, data)

    rows.extend(["", "### BB/100 против каждого соперника по позиции", "",
                 "| Версия | Место | " + " | ".join(plan.BOTS) + " |",
                 "| --- | --- | ---: | ---: | ---: | ---: | ---: |"])
    for data in diagnostics:
        for role, stats in data["positions"].items():
            values = " | ".join(f"{stats['bbPer100ByBot'][bot]:+.4f}" for bot in plan.BOTS)
            rows.append(f"| G{data['generation']} | {role} | {values} |")

    rows.extend(["", "## Открытие с баттона", "",
                 "Вероятности сети рассчитаны с одинаковым весом каждого из 1 326 сочетаний. "
                 "Фактические доли рассчитаны по отбору. В колонке повышения собраны все размеры.", "",
                 "| Версия | Фолд сети | Фолд в игре | Лимп сети | Лимп в игре | Рейз сети | Рейз в игре |",
                 "| --- | ---: | ---: | ---: | ---: | ---: | ---: |"])
    for data in diagnostics:
        spot = data["scenarios"]["BTN_FIRST"]
        p, actual = spot["mean"], spot["observed"]
        n = actual["decisions"]
        values = []
        for indices in ((0,), (2,), range(3, 8)):
            count = sum(actual["counts"][i] for i in indices)
            values.extend([_percent(sum(p[i] for i in indices)), f"{count}/{n} · {_percent(count / n if n else None)}"])
        rows.append(f"| G{data['generation']} | " + " | ".join(values) + " |")

    rows.extend(["", "## Симметрия мастей и вклад класса", "",
                 "На копии модели канал 169 классов обнулён. В таблице приведены среднее и максимальное "
                 "изменения распределения действий по всем сочетаниям для каждого сценария "
                 "(половина суммы абсолютных разностей). Этот тест показывает чувствительность к входу. "
                 "Вывод о выигрыше в BB/100 требует независимой игры.", "",
                 "| Версия | Сценарий | Среднее | Максимум | Разброс мастей, п. п. | Ошибка Java и PyTorch |",
                 "| --- | --- | ---: | ---: | ---: | ---: |"])
    for data in diagnostics:
        for name, values in data["scenarios"].items():
            sensitivity = values["classSensitivity"]
            rows.append(f"| G{data['generation']} | {name} | {sensitivity['mean']:.8f} | {sensitivity['max']:.8f} | "
                        f"{values['maxSpreadPP']:.8g} | {values['maxParityError']:.3g} |")
    for result in checks["generations"]:
        if not result["classSignalDetected"]:
            rows.extend(["", f"**G{result['generation']}** — вклад канала класса не обнаружен при пороге 1e−6. "
                         "Проверить подключение признаков."])

    rows.extend(["", "## Обучение и ресурсы", "",
                 f"Всего {training['decisions']} решений и {training['adamSteps']} шагов Adam. "
                 f"Файлы запуска до публикации отчёта занимают {total_bytes:,} байт.".replace(",", " "),
                 "Время приведено в секундах, скорость в руках за секунду, память в МиБ. "
                 "Норма градиента измерена до ограничения. Каждая строка описывает переход к указанному поколению.", "",
                 "| Версия | Рук | Решений | Adam | Энтропия | Доля ограничения | Потеря политики | Потеря value | "
                 "Норма | Сбор | PPO | Экспорт | Рук/с | Пик Python | Пик JVM |",
                 "| --- |" + " ---: |" * 14])
    for m in metrics:
        p = m["performance"]
        rows.append(f"| G{m['iteration'] + 1} | {m['hands']} | {m['decisions']} | {m['adamSteps']} | "
                    f"{m['entropy']:.5f} | {m['clipFraction']:.5f} | {m['policyLoss']:.5f} | "
                    f"{m['valueLoss']:.4f} | {m['gradNorm']:.4f} | {p['collectionSeconds']:.2f} | "
                    f"{p['trainingSeconds']:.2f} | {p['exportSeconds']:.2f} | {p['handsPerSecond']:.1f} | "
                    f"{p['peakMemoryBytes'] / 2**20:.1f} | {p['javaHeapPoolPeakBytes'] / 2**20:.1f} |")
    with atomic_file(root / "training-report.md") as output:
        output.write("\n".join(rows) + "\n")
