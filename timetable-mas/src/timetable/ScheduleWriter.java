package timetable;

import timetable.model.DataSet;
import timetable.model.Entities.*;
import timetable.model.Objective;
import timetable.model.TimeGrid;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;

/** Запись результата: schedule.txt (для печати и чтения) и schedule.html (сетки по дням и парам). */
public final class ScheduleWriter {

    private ScheduleWriter() {}

    /**
     * consultations — консультации деканата для этой версии расписания или null, before — консультации исходной
     * версии для сравнения на итоговой странице или null.
     */
    public static void write(DataSet ds, Map<String, Placement> placements, Map<String, String> unplaced,
                             Objective o, List<String> problems, List<String> incidents,
                             ScheduleFeed.Consultations consultations, ScheduleFeed.Consultations before, long messages,
                             List<ParallelRound> rounds,
                             File outDir, boolean baseline) throws IOException {
        if (!outDir.exists() && !outDir.mkdirs()) throw new IOException("не могу создать " + outDir);
        writeText(ds, placements, unplaced, o, problems, incidents, messages, rounds, new File(outDir, "schedule.txt"));
        writeAssignments(ds, placements, unplaced, new File(outDir, "assignments.csv"));
        writeParallelism(rounds, new File(outDir, "parallelism.csv"));
        HtmlScheduleWriter.write(ds, placements, unplaced, o, problems, incidents, consultations, before, rounds,
                new File(outDir, "schedule.html"), baseline);
    }

    private static void writeAssignments(DataSet ds, Map<String, Placement> placements, Map<String, String> unplaced,
                                         File file) throws IOException {
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8))) {
            writer.write('\uFEFF');
            csvRow(writer, "task", "discipline", "type", "groups", "students", "teacher", "day", "pair", "room", "reason");
            for (Task task : ds.tasks) {
                Placement p = placements.get(task.id);
                csvRow(writer, task.id, task.discipline, task.type.name(), String.join(",", task.groupIds),
                        String.valueOf(task.size), p == null ? "" : p.teacherId,
                        p == null ? "" : TimeGrid.DAY_CODES[ds.grid.dayOf(p.slot)],
                        p == null ? "" : String.valueOf(ds.grid.pairOf(p.slot)), p == null ? "" : p.roomId,
                        p == null ? unplaced.getOrDefault(task.id, "Назначение отсутствует") : "");
            }
        }
    }

    private static void csvRow(Writer writer, String... fields) throws IOException {
        StringJoiner row = new StringJoiner(";");
        for (String field : fields) row.add("\"" + field.replace("\"", "\"\"") + "\"");
        writer.write(row.toString());
        writer.write(System.lineSeparator());
    }

    private static void writeParallelism(List<ParallelRound> rounds, File file) throws IOException {
        try (Writer writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8))) {
            csvRow(writer, "round", "phase", "group", "jvm", "thread", "start_ns", "end_ns", "tasks",
                    "booking_failures", "assigned", "changed", "penalty");
            for (ParallelRound round : rounds) {
                for (ParallelRound.Activity a : round.activities) {
                    csvRow(writer, String.valueOf(round.number), round.phase, a.group, a.clock, String.valueOf(a.thread),
                            String.valueOf(a.start), String.valueOf(a.end), String.valueOf(a.tasks),
                            String.valueOf(a.bookingFailures), String.valueOf(round.assigned), String.valueOf(round.changed),
                            String.format(Locale.ROOT, "%.2f", round.penalty));
                }
            }
        }
    }

    // ---------------------------------------------------------------- общая подготовка

    /** владелец (группа/преподаватель/аудитория) → слот → занятие */
    static Map<String, Map<Integer, Task>> byOwner(DataSet ds, Map<String, Placement> pl, char kind) {
        Map<String, Map<Integer, Task>> res = new LinkedHashMap<String, Map<Integer, Task>>();
        Collection<String> owners = kind == 'g' ? ds.groups.keySet() : kind == 't' ? ds.teachers.keySet() : ds.rooms.keySet();
        for (String id : owners) res.put(id, new TreeMap<Integer, Task>());
        for (Task t : ds.tasks) {
            Placement p = pl.get(t.id);
            if (p == null) continue;
            if (kind == 'g') for (String g : t.groupIds) res.get(g).put(p.slot, t);
            else if (kind == 't') res.get(p.teacherId).put(p.slot, t);
            else res.get(p.roomId).put(p.slot, t);
        }
        return res;
    }

    static String groupsOf(DataSet ds, Task t) {
        StringBuilder sb = new StringBuilder();
        for (String g : t.groupIds) { if (sb.length() > 0) sb.append(", "); sb.append(ds.groupName(g)); }
        return sb.toString();
    }

    static String now() { return new SimpleDateFormat("dd.MM.yyyy HH:mm:ss").format(new Date()); }

    // ---------------------------------------------------------------- текст

    private static void writeText(DataSet ds, Map<String, Placement> pl, Map<String, String> unplaced, Objective o,
                                  List<String> problems, List<String> incidents, long messages, List<ParallelRound> rounds,
                                  File f) throws IOException {
        TimeGrid g = ds.grid;
        PrintWriter w = new PrintWriter(new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8));
        try {
            String line = repeat('=', 78);
            w.println(line);
            w.println("УЧЕБНОЕ РАСПИСАНИЕ (мультиагентная система на JADE)");
            w.println("Сформировано: " + now());
            w.println("Занятий в плане: " + ds.tasks.size() + ", поставлено: " + pl.size() + ", сообщений между агентами: " + messages);
            if (!ds.students.isEmpty()) w.println("В списке студентов: " + ds.students.size() + " чел.");
            w.println(line);
            w.println("Целевая функция (меньше — лучше):");
            w.print(o.describe(ds.config));
            w.println(o.qualityBound(ds));
            w.println("Проверка жёстких ограничений: " + (problems.isEmpty() ? "нарушений нет" : problems.size() + " нарушений"));
            for (String p : problems) w.println("  ! " + p);
            w.println();
            w.println("Параллельная работа групп (интервалы и потоки JADE — в parallelism.csv)");
            for (ParallelRound r : rounds) {
                w.printf(Locale.ROOT, "  Проход %d. %s — одновременно %d из %d в одной JVM, назначено %d, F = %.2f%n",
                        r.number, r.label(), r.peak(), r.activities.size(), r.assigned, r.penalty);
            }

            w.println();
            w.println(line);
            w.println("РАСПИСАНИЕ ГРУПП");
            w.println(line);
            for (Map.Entry<String, Map<Integer, Task>> e : byOwner(ds, pl, 'g').entrySet()) {
                w.println();
                w.println("Группа " + ds.groupName(e.getKey()) + " (" + ds.groups.get(e.getKey()).size + " чел.)");
                printWeek(w, ds, pl, e.getValue(), 'g');
            }

            w.println();
            w.println(line);
            w.println("РАСПИСАНИЕ ПРЕПОДАВАТЕЛЕЙ");
            w.println(line);
            for (Map.Entry<String, Map<Integer, Task>> e : byOwner(ds, pl, 't').entrySet()) {
                w.println();
                w.println(ds.teacherName(e.getKey()) + " — " + e.getValue().size() + " пар в неделю");
                printWeek(w, ds, pl, e.getValue(), 't');
            }

            w.println();
            w.println(line);
            w.println("ЗАГРУЗКА АУДИТОРИЙ");
            w.println(line);
            for (Map.Entry<String, Map<Integer, Task>> e : byOwner(ds, pl, 'r').entrySet()) {
                Room r = ds.rooms.get(e.getKey());
                w.println();
                w.println(r.name + ", " + r.capacity + " мест, " + r.type.title + " — занята " + e.getValue().size()
                        + " из " + g.size() + " пар");
                printWeek(w, ds, pl, e.getValue(), 'r');
            }

            if (!unplaced.isEmpty()) {
                w.println();
                w.println(line);
                w.println("НЕ ПОСТАВЛЕНЫ");
                w.println(line);
                for (Map.Entry<String, String> e : unplaced.entrySet()) w.println("  " + ds.describe(e.getKey()) + ": " + e.getValue());
            }
            if (!incidents.isEmpty()) {
                w.println();
                w.println(line);
                w.println("НЕЗАПЛАНИРОВАННЫЕ СИТУАЦИИ И ПЕРЕПЛАНИРОВАНИЕ");
                w.println(line);
                for (String s : incidents) w.println(s);
            }
        } finally {
            w.close();
        }
    }

    private static void printWeek(PrintWriter w, DataSet ds, Map<String, Placement> pl, Map<Integer, Task> week, char kind) {
        TimeGrid g = ds.grid;
        for (int d = 0; d < g.days(); d++) {
            boolean header = false;
            for (int p = 1; p <= g.pairs(); p++) {
                Task t = week.get(g.slot(d, p));
                if (t == null) continue;
                if (!header) { w.println("  " + TimeGrid.DAY_NAMES[d]); header = true; }
                Placement pc = pl.get(t.id);
                StringBuilder sb = new StringBuilder();
                sb.append(String.format("    %d  %-11s  %s (%s)", p, g.pairTime(p), t.discipline, t.type.title));
                if (kind != 't') sb.append(" — ").append(ds.teacherName(pc.teacherId));
                if (kind != 'r') sb.append(", ауд. ").append(ds.roomName(pc.roomId));
                if (kind != 'g' || t.isStream()) sb.append(kind == 'g' ? " [поток: " : ", ").append(groupsOf(ds, t)).append(kind == 'g' ? "]" : "");
                if (!pc.teacherId.equals(t.teacherId) && kind != 't') sb.append(" (замена)");
                w.println(sb);
            }
        }
        if (week.isEmpty()) w.println("  занятий нет");
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }
}
