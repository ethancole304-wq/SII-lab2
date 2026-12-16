"""Проверка расписания и перекрытия переговоров групп в комплектном примере (Python 3.8+)."""
import argparse
import csv
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

PROJECT = Path(__file__).resolve().parent
DAYS = ("ПН", "ВТ", "СР", "ЧТ", "ПТ")
PAIRS = range(1, 7)


def require(ok, message):
    if not ok:
        raise ValueError(message)


def rows(name):
    with (PROJECT / "data" / name).open(encoding="utf-8-sig") as source:
        return list(csv.reader((line for line in source if line.strip() and not line.startswith("#")), delimiter=";"))


def slots(spec):
    result = set()
    for item in filter(None, spec.split(",")):
        days = DAYS if item == "*" else [item[:2]]
        limits = item[2:].split("-")
        pairs = range(int(limits[0]), int(limits[-1]) + 1) if limits[0] else PAIRS
        result.update((day, pair) for day in days for pair in pairs)
    return result


def check(directory, final, scripted):
    sizes = Counter(group for _, group in rows("students.csv"))
    rooms = {rid: (int(size), kind) for rid, _, size, kind in rows("rooms.csv")}
    teachers = {tid: (slots(blocked), slots(unwanted)) for tid, _, blocked, unwanted in rows("teachers.csv")}
    expected = {}
    qualified = defaultdict(set)
    for code, discipline, kind, teacher, gids, mode, count in rows("lessons.csv"):
        qualified[discipline].add(teacher)
        groups = gids.split(",")
        for batch in ([groups] if mode == "STREAM" else [[g] for g in groups]):
            for n in range(1, int(count) + 1):
                key = code + "-" + ("stream" if len(batch) > 1 else batch[0])
                if int(count) > 1:
                    key += "-" + str(n)
                expected[key] = discipline, kind, batch

    with (directory / "assignments.csv").open(encoding="utf-8-sig") as f:
        assignments = list(csv.DictReader(f, delimiter=";"))
    require(Counter(row["task"] for row in assignments) == Counter(expected.keys()), "Состав занятий отличается от плана")
    busy = defaultdict(set)
    days_used = defaultdict(list)
    disciplines = Counter()
    penalty = 0.0
    incident_blocks = defaultdict(set)
    # сбои, которые сервер применил в этом запуске; у старых запусков файла нет, тогда берётся сценарий
    applied = directory / "incidents-applied.txt"
    if scripted and final:
        def commands(path):
            entries = []
            for line in path.read_text(encoding="utf-8-sig").splitlines():
                if line.strip() and not line.startswith("#") and line.strip() != "optimize":
                    command, resource, window = line.split()
                    entries.append((command, resource, slots(window)))
            return entries
        require(commands(applied) == commands(PROJECT / "data/incidents.txt"), "Применены не все сбои сценария в заданном порядке")
    source = applied if applied.is_file() else PROJECT / "data/incidents.txt" if final else None
    if source:
        for line in source.read_text(encoding="utf-8-sig").splitlines():
            if line.startswith(("room-off ", "teacher-sick ", "group-off ")):
                command, resource, time = line.split()
                role = {"room-off": "room", "teacher-sick": "teacher", "group-off": "group"}[command]
                incident_blocks[role, resource].update(slots(time))

    for row in assignments:
        task = row["task"]
        discipline, kind, groups = expected[task]
        require((row["discipline"], row["type"], row["groups"]) == (discipline, kind, ",".join(groups)), task)
        size = sum(sizes[g] for g in groups)
        require(size == int(row["students"]) and not row["reason"], task + " — численность или пропуск")
        room, teacher = row["room"], row["teacher"]
        day, pair = row["day"], int(row["pair"])
        slot = day, pair
        require(day in DAYS and pair in PAIRS, task + " — время вне сетки")
        cap, room_type = rooms[room]
        allowed = {"LECTURE": ["LECTURE"], "PRACTICE": ["PRACTICE", "LECTURE"], "LAB": ["COMPUTER"]}
        require(size <= cap and room_type in allowed[kind], task + " — неподходящая аудитория")
        require(teacher in qualified[discipline] and slot not in teachers[teacher][0], task + " — преподаватель")
        owners = [("room", room), ("teacher", teacher)] + [("group", g) for g in groups]
        for owner in owners:
            require(slot not in busy[owner] | incident_blocks[owner], task + " — конфликт " + str(owner))
            busy[owner].add(slot)
            if owner[0] != "room":
                days_used[owner, day].append(pair)
        for group in groups:
            disciplines[group, day, discipline] += 1
        penalty += 4 * (cap - size) / cap + 6 * (kind == "PRACTICE" and room_type == "LECTURE")
        penalty += 8 * (slot in teachers[teacher][1]) + 0.12 * size * max(0, pair - 4)

    for ((role, resource), day), pairs in days_used.items():
        gaps = max(pairs) - min(pairs) + 1 - len(pairs)
        penalty += gaps * (0.4 * sizes[resource] if role == "group" else 6)
        penalty += 5 * max(0, len(pairs) - 4)
    penalty += 4 * sum(n - 1 for n in disciplines.values())
    report = (directory / "schedule.txt").read_text(encoding="utf-8")
    shown = re.search(r"^F = ([0-9.]+)$", report, re.M)
    require(shown and abs(float(shown[1]) - penalty) < 0.00501, "Расхождение в вычислении F")

    consultations = directory / "consultations.txt"
    require(not scripted or consultations.is_file(), "Нет результата деканата в " + str(directory))
    if consultations.is_file():
        requests = {rid: (group, teacher, slots(window)) for rid, _, group, teacher, window in rows("consultations.csv")}
        page = (directory / "schedule.html").read_text(encoding="utf-8")
        require('id="consultations"' in page, "Консультации не показаны в schedule.html")
        used, completed, skipped = {}, set(), []
        lines = consultations.read_text(encoding="utf-8").splitlines()
        for line in lines[2:]:
            rid, time, title, group, teacher = line.split(" | ")
            require(title in page, rid + " — нет на странице schedule.html")
            g, t, window = requests[rid]
            require((g, t) == (group, teacher) and rid not in completed, rid)
            completed.add(rid)
            if not (time[:2] in DAYS and time[2:].isdigit()):
                # деканат не назначил консультацию и указал причину: проверяется ниже, что свободной пары действительно нет
                require(bool(time.strip()), rid + " — нет ни пары, ни причины")
                skipped.append(rid)
                continue
            slot = time[:2], int(time[2:])
            require(slot in window and slot not in used, rid + " — кабинет или окно")
            for owner in [("group", group), ("teacher", teacher)]:
                require(slot not in busy[owner] | incident_blocks[owner], rid + " — конфликт с расписанием")
            require(slot not in teachers[teacher][0], rid + " — преподаватель недоступен")
            used[slot] = rid
        require(completed == set(requests), "Обработаны не все заявки на консультации")
        require(len(lines) >= 2 and f"Назначено {len(used)} из {len(requests)} консультаций." in lines[1],
                "Число консультаций в заголовке не совпадает с назначениями")
        # От пропущенной заявки ищем путь до свободного кабинета, включая перенос других консультаций.
        queue, seen = list(skipped), set(skipped)
        while queue:
            rid = queue.pop()
            group, teacher, window = requests[rid]
            free = window - teachers[teacher][0] - busy["group", group] - incident_blocks["group", group]
            free -= busy["teacher", teacher] | incident_blocks["teacher", teacher]
            for slot in free:
                require(slot in used, "Можно назначить ещё одну консультацию через " + rid)
                occupant = used[slot]
                if occupant not in seen:
                    seen.add(occupant)
                    queue.append(occupant)
    print(f"{directory.name}: {len(assignments)} занятий, F = {penalty:.2f}, проверка пройдена")
    return Counter(groups[0] for _, _, groups in expected.values()), penalty


def verify_parallelism(directory, tasks_by_group, expected_penalty, baseline):
    with (directory / "parallelism.csv").open(encoding="utf-8-sig") as source:
        trace = list(csv.DictReader(source, delimiter=";"))
    rounds = defaultdict(list)
    for row in trace:
        rounds[int(row["round"])].append(row)
    require(len(rounds) >= 2 and sorted(rounds) == list(range(1, len(rounds) + 1)), "Пропущены проходы")

    last_phase, last_penalty = None, None
    expected_groups = {code for code, _ in rows("groups.csv")}
    previous_end = {}
    for number, agents in sorted(rounds.items()):
        group_set = {agent["group"] for agent in agents}
        require(group_set == expected_groups and len(agents) == len(expected_groups), f"Проход {number}: нужны все группы")
        summaries = {(a["phase"], a["assigned"], a["changed"], a["penalty"]) for a in agents}
        require(len(summaries) == 1, f"Проход {number}: несовпадающий итог")
        phase, assigned, changed, last_penalty = summaries.pop()
        if number == 1:
            require(phase == "place", "Первый проход должен выполнить первичную расстановку")
        elif number == 2 or baseline:
            require(phase == "improve", f"Проход {number}: ожидалось улучшение")
        else:
            require(phase in ("improve", "optimize") and (last_phase != "optimize" or phase == "optimize"),
                    f"Проход {number}: неверная последовательность")
        last_phase = phase
        require(0 <= int(changed) <= sum(tasks_by_group.values()) and 0 <= int(assigned) <= sum(tasks_by_group.values()),
                f"Проход {number}: неверное число назначений")

        events = defaultdict(Counter)
        threads = set()
        for a in agents:
            key = a["jvm"], int(a["thread"])
            start, end = int(a["start_ns"]), int(a["end_ns"])
            tasks = tasks_by_group[a["group"]]
            require(key[0] and key[1] > 0 and key not in threads, f"Проход {number}: группа без отдельного потока JADE")
            threads.add(key)
            require(0 <= previous_end.get(a["group"], 0) <= start <= end and int(a["tasks"]) == tasks,
                    f"Проход {number}: некорректный интервал или состав задач {a['group']}")
            require(int(a["booking_failures"]) >= 0, f"Проход {number}: неверное число отказов")
            previous_end[a["group"]] = end
            if tasks and end > start:
                events[a["jvm"]][start] += 1
                events[a["jvm"]][end] -= 1
        peak = 0
        for clock in events.values():
            active = 0
            for time in sorted(clock):
                active += clock[time]
                peak = max(peak, active)
        require(peak >= 2, f"Проход {number}: интервалы переговоров разных групп не перекрываются")
        print(f"  {number} ({phase}): одновременно {peak}/{len(agents)} в одной JVM, F = {last_penalty}")

    report = (directory / "schedule.txt").read_text(encoding="utf-8")
    if "Общая оптимизация расписания" in report:
        require(last_phase == "optimize", "В журнале нет параллельной оптимизации после сбоев")
    if baseline or report.rstrip().splitlines()[-1].startswith("Общая оптимизация расписания"):
        require(abs(float(last_penalty) - expected_penalty) < 0.00501, "F последнего прохода расходится с расписанием")
    return trace


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", nargs="?", type=Path)
    parser.add_argument("--script", action="store_true", help="потребовать все сбои, оптимизацию и оба расчёта деканата")
    args = parser.parse_args()
    results = args.directory or PROJECT / "results"
    scripted = args.script or args.directory is None
    try:
        baseline = results / "baseline"
        tasks, baseline_penalty = check(baseline, False, scripted)
        baseline_trace = verify_parallelism(baseline, tasks, baseline_penalty, True)
        _, final_penalty = check(results, True, scripted)
        final_trace = verify_parallelism(results, tasks, final_penalty, False)
        require(final_trace[:len(baseline_trace)] == baseline_trace, "Исходные проходы в двух версиях различаются")
        if scripted:
            require(final_trace[-1]["phase"] == "optimize" and abs(float(final_trace[-1]["penalty"]) - final_penalty) < 0.00501,
                    "Нет завершающей оптимизации с итоговым значением F")
    except (ValueError, OSError, KeyError) as error:
        sys.exit("Ошибка проверки: " + str(error))
