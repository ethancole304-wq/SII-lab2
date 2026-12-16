package timetable.model;

import timetable.model.Entities.*;

import java.util.*;

/** Независимая проверка жёстких ограничений готового расписания. Пустой список — нарушений нет. */
public final class Validator {

    private Validator() {}

    public static List<String> check(DataSet ds, Map<String, Placement> placements,
                                     Map<String, Set<Integer>> blockedSlots) {
        List<String> problems = new ArrayList<String>();
        Map<String, String> used = new HashMap<String, String>();  // "кто@слот" -> задача
        for (Task t : ds.tasks) {
            Placement p = placements.get(t.id);
            if (p == null) continue;
            if (p.slot < 0 || p.slot >= ds.grid.size()) {
                problems.add(t.id + ": слот вне учебной сетки");
                continue;
            }
            String at = "@" + p.slot;
            List<String> keys = new ArrayList<String>();
            keys.add("ауд. " + p.roomId + at);
            keys.add("преп. " + p.teacherId + at);
            for (String g : t.groupIds) keys.add("гр. " + g + at);
            for (String k : keys) {
                String other = used.put(k, t.id);
                if (other != null) problems.add("пересечение " + k + ": " + other + " и " + t.id);
            }
            checkBlocked(ds, blockedSlots, "room_" + p.roomId, t, p, problems);
            checkBlocked(ds, blockedSlots, "teacher_" + p.teacherId, t, p, problems);
            for (String groupId : t.groupIds) {
                checkBlocked(ds, blockedSlots, "group_" + groupId, t, p, problems);
            }
            Room r = ds.rooms.get(p.roomId);
            if (r == null) { problems.add(t.id + ": нет аудитории " + p.roomId); continue; }
            if (r.capacity < t.size) problems.add(t.id + ": " + t.size + " чел. в аудитории на " + r.capacity);
            boolean typeOk = (t.type == LessonType.LECTURE && r.type == RoomType.LECTURE)
                    || (t.type == LessonType.PRACTICE && r.type != RoomType.COMPUTER)
                    || (t.type == LessonType.LAB && r.type == RoomType.COMPUTER);
            if (!typeOk) problems.add(t.id + ": неподходящий тип аудитории " + r.id);
            Teacher teacher = ds.teachers.get(p.teacherId);
            if (teacher == null) problems.add(t.id + ": нет преподавателя " + p.teacherId);
            else if (teacher.unavailable.contains(p.slot))
                problems.add(t.id + ": преподаватель " + p.teacherId + " недоступен в " + ds.grid.label(p.slot));
            if (!p.teacherId.equals(t.teacherId)) {
                Set<String> can = ds.teachersByDiscipline.get(t.discipline);
                if (can == null || !can.contains(p.teacherId))
                    problems.add(t.id + ": " + p.teacherId + " не ведёт дисциплину " + t.discipline);
            }
        }
        return problems;
    }

    private static void checkBlocked(DataSet ds, Map<String, Set<Integer>> blockedSlots, String agent,
                                     Task task, Placement placement, List<String> problems) {
        Set<Integer> slots = blockedSlots.get(agent);
        if (slots != null && slots.contains(placement.slot))
            problems.add(task.id + ": ресурс " + agent + " закрыт в " + ds.grid.label(placement.slot));
    }
}
