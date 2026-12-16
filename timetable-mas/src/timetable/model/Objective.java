package timetable.model;

import timetable.model.Entities.*;

import java.util.*;

/**
 * Целевая функция качества расписания (чем меньше, тем лучше):
 *
 * F = w.unplaced·Н + w.studentGap·Ос + w.teacherGap·Оп + w.unwanted·Нж + w.studentLate·Пз
 *     + w.overload·Пг + w.sameDay·Пд + w.roomWaste·Σ(пустые места / вместимость) + w.roomType·Нт
 *
 * Н — непоставленные занятия, Ос/Оп — окна студентов и преподавателей, Нж — пары в нежелательное
 * время, Пз — поздние пары студентов, Пг — пары сверх нормы в день, Пд — повтор
 * дисциплины за день у группы, Нт — практика в поточной аудитории.
 * Жёсткие ограничения (нет пересечений, вместимость, тип аудитории, недоступность) соблюдаются агентами
 * и в F не входят — расписание с их нарушением просто не строится.
 */
public final class Objective {

    public int unplaced, teacherGaps, unwanted, overload, sameDay, roomType;
    public long studentGaps, studentLate;
    public double roomWaste;
    public double total;

    /** Ослабляем задачу: каждому занятию разрешаем выбирать аудиторию независимо от остальных. */
    public static double lowerBound(DataSet ds) {
        double bound = 0;
        for (Task task : ds.tasks) {
            double minimum = ds.config.wUnplaced;
            for (Room room : ds.rooms.values())
                if (room.accepts(task.type, task.size))
                    minimum = Math.min(minimum, room.assignmentCost(task.type, task.size, ds.config));
            bound += minimum;
        }
        return bound;
    }

    public String qualityBound(DataSet ds) {
        double bound = lowerBound(ds);
        return String.format(Locale.ROOT, "Нижняя граница F: %.2f. Разность F и границы: %.2f.", bound, Math.max(0, total - bound));
    }

    public static Objective evaluate(DataSet ds, Map<String, Placement> placements) {
        Config c = ds.config;
        TimeGrid g = ds.grid;
        Objective o = new Objective();

        // Занятость: участник → день → номера занятых пар.
        Map<String, Map<Integer, SortedSet<Integer>>> groupDays = new HashMap<>();
        Map<String, Map<Integer, SortedSet<Integer>>> teacherDays = new HashMap<>();
        Map<String, Map<Integer, List<String>>> groupDisc = new HashMap<String, Map<Integer, List<String>>>();

        for (Task t : ds.tasks) {
            Placement p = placements.get(t.id);
            if (p == null) { o.unplaced++; continue; }
            int day = g.dayOf(p.slot), pair = g.pairOf(p.slot);
            for (String gid : t.groupIds) {
                add(groupDays, gid, day, pair);
                Map<Integer, List<String>> m = groupDisc.get(gid);
                if (m == null) { m = new HashMap<Integer, List<String>>(); groupDisc.put(gid, m); }
                List<String> l = m.get(day);
                if (l == null) { l = new ArrayList<String>(); m.put(day, l); }
                l.add(t.discipline);
                o.studentLate += (long) ds.groups.get(gid).size * c.lateness(pair);
            }
            add(teacherDays, p.teacherId, day, pair);
            Teacher teacher = ds.teachers.get(p.teacherId);
            if (teacher != null && teacher.unwanted.contains(p.slot)) o.unwanted++;
            Room room = ds.rooms.get(p.roomId);
            if (room != null) {
                o.roomWaste += (room.capacity - t.size) / (double) room.capacity;
                if (t.type == LessonType.PRACTICE && room.type == RoomType.LECTURE) o.roomType++;
            }
        }
        for (Map.Entry<String, Map<Integer, SortedSet<Integer>>> group : groupDays.entrySet()) {
            for (SortedSet<Integer> pairs : group.getValue().values()) {
                o.studentGaps += (long) ds.groups.get(group.getKey()).size * TimeGrid.gaps(pairs);
                o.overload += Math.max(0, pairs.size() - c.maxPairsPerDay);
            }
        }
        for (Map<Integer, SortedSet<Integer>> days : teacherDays.values()) {
            for (SortedSet<Integer> pairs : days.values()) {
                o.teacherGaps += TimeGrid.gaps(pairs);
                o.overload += Math.max(0, pairs.size() - c.maxPairsPerDay);
            }
        }
        for (Map<Integer, List<String>> days : groupDisc.values())
            for (List<String> l : days.values()) o.sameDay += l.size() - new HashSet<String>(l).size();

        o.total = (double) c.wUnplaced * o.unplaced + c.wStudentGap * o.studentGaps + c.wTeacherGap * o.teacherGaps
                + c.wUnwanted * o.unwanted + c.wStudentLate * o.studentLate + c.wOverload * o.overload + c.wSameDay * o.sameDay
                + c.wRoomWaste * o.roomWaste + c.wRoomType * o.roomType;
        return o;
    }

    private static void add(Map<String, Map<Integer, SortedSet<Integer>>> days, String who, int day, int pair) {
        days.computeIfAbsent(who, id -> new HashMap<>())
                .computeIfAbsent(day, d -> new TreeSet<Integer>()).add(pair);
    }

    public static final class Penalty {
        public final String name;
        public final double amount, weight;

        private Penalty(String name, double amount, double weight) {
            this.name = name;
            this.amount = amount;
            this.weight = weight;
        }
    }

    public List<Penalty> penalties(Config c) {
        return Arrays.asList(
                new Penalty("Непоставленные занятия", unplaced, c.wUnplaced),
                new Penalty("Окна студентов (чел. × пар)", studentGaps, c.wStudentGap),
                new Penalty("Окна преподавателей", teacherGaps, c.wTeacherGap),
                new Penalty("Пары в нежелательное время", unwanted, c.wUnwanted),
                new Penalty("Поздние пары студентов (чел. × пар)", studentLate, c.wStudentLate),
                new Penalty("Пары сверх нормы в день", overload, c.wOverload),
                new Penalty("Повтор дисциплины за день", sameDay, c.wSameDay),
                new Penalty("Сумма долей свободных мест", roomWaste, c.wRoomWaste),
                new Penalty("Практика в поточной аудитории", roomType, c.wRoomType));
    }

    public String describe(Config c) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "F = %.2f%n", total));
        for (Penalty p : penalties(c))
            sb.append(String.format(Locale.ROOT, "  %-35s %8.2f × %7.2f = %8.2f%n", p.name, p.amount, p.weight, p.amount * p.weight));
        return sb.toString();
    }
}
