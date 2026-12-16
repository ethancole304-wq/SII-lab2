package timetable.model;

import timetable.model.Entities.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Исходные данные, загруженные из папки data: аудитории, группы, преподаватели, учебный план и настройки.
 * Этот класс читают и сервер (диспетчеру нужен учебный план), и клиенты (им нужны данные своих агентов).
 */
public final class DataSet {

    public final TimeGrid grid;
    public final Config config;
    public final Map<String, Room> rooms = new LinkedHashMap<String, Room>();
    public final Map<String, Group> groups = new LinkedHashMap<String, Group>();
    public final Map<String, Student> students = new LinkedHashMap<String, Student>();
    public final Map<String, Teacher> teachers = new LinkedHashMap<String, Teacher>();
    public final List<Task> tasks = new ArrayList<Task>();
    /** Какие преподаватели ведут дисциплину (для поиска замены при болезни). */
    public final Map<String, Set<String>> teachersByDiscipline = new LinkedHashMap<String, Set<String>>();

    private DataSet(TimeGrid grid, Config config) { this.grid = grid; this.config = config; }

    public static DataSet load(File dir) throws IOException {
        Properties p = new Properties();
        Reader r = new InputStreamReader(new FileInputStream(new File(dir, "config.properties")), StandardCharsets.UTF_8);
        try { p.load(r); } finally { r.close(); }
        String[] times = p.getProperty("pairTimes", "").split(",");
        TimeGrid grid = new TimeGrid(Integer.parseInt(p.getProperty("days", "5").trim()),
                Integer.parseInt(p.getProperty("pairs", "6").trim()), times);
        DataSet ds = new DataSet(grid, new Config(p));

        for (String[] f : csv(new File(dir, "rooms.csv"), 4)) {
            int capacity = Integer.parseInt(f[2]);
            if (capacity <= 0) throw new IOException("rooms.csv, " + f[0] + ": вместимость должна быть положительной");
            if (f[0].isEmpty() || ds.rooms.containsKey(f[0])) throw new IOException("rooms.csv: пустой или повторный код " + f[0]);
            ds.rooms.put(f[0], new Room(f[0], f[1], capacity, RoomType.valueOf(f[3].toUpperCase(Locale.ROOT))));
        }
        ds.loadGroups(dir);
        for (String[] f : csv(new File(dir, "teachers.csv"), 2)) {
            if (f[0].isEmpty() || ds.teachers.containsKey(f[0])) throw new IOException("teachers.csv: пустой или повторный код " + f[0]);
            ds.teachers.put(f[0], new Teacher(f[0], f[1], grid.parse(get(f, 2)), grid.parse(get(f, 3))));
        }
        Set<String> planIds = new HashSet<String>();
        for (String[] f : csv(new File(dir, "lessons.csv"), 7)) {
            String planId = f[0], disc = f[1];
            if (planId.isEmpty() || !planIds.add(planId)) throw new IOException("lessons.csv: пустой или повторный код " + planId);
            LessonType type = LessonType.valueOf(f[2].toUpperCase(Locale.ROOT));
            String teacher = f[3];
            if (!ds.teachers.containsKey(teacher)) throw new IOException("lessons.csv, " + planId + ": нет преподавателя " + teacher);
            List<String> gl = new ArrayList<String>();
            for (String g : f[4].split(",", -1)) {
                g = g.trim();
                if (!ds.groups.containsKey(g)) throw new IOException("lessons.csv, " + planId + ": нет группы " + g);
                if (gl.contains(g)) throw new IOException("lessons.csv, " + planId + ": повтор группы " + g);
                gl.add(g);
            }
            String mode = f[5].toUpperCase(Locale.ROOT);
            boolean stream = mode.equals("STREAM") || mode.equals("ПОТОК");
            if (!stream && !(mode.equals("EACH") || mode.equals("КАЖДОЙ"))) throw new IOException("lessons.csv, " + planId + ": режим должен быть STREAM или EACH");
            if (stream && gl.size() > 1 && type != LessonType.LECTURE)
                throw new IOException("lessons.csv, " + planId + ": поток из нескольких групп возможен для лекции");
            int perWeek = Integer.parseInt(f[6]);
            if (perWeek <= 0) throw new IOException("lessons.csv, " + planId + ": число пар должно быть положительным");
            for (int k = 1; k <= perWeek; k++) {
                if (stream) {
                    int size = 0;
                    for (String g : gl) size += ds.groups.get(g).size;
                    String id = planId + (gl.size() > 1 ? "-stream" : "-" + gl.get(0)) + (perWeek > 1 ? "-" + k : "");
                    ds.tasks.add(new Task(id, planId, disc, type, teacher, gl, size));
                } else {
                    for (String g : gl) {
                        String id = planId + "-" + g + (perWeek > 1 ? "-" + k : "");
                        ds.tasks.add(new Task(id, planId, disc, type, teacher, Collections.singletonList(g), ds.groups.get(g).size));
                    }
                }
            }
            Set<String> ts = ds.teachersByDiscipline.get(disc);
            if (ts == null) { ts = new LinkedHashSet<String>(); ds.teachersByDiscipline.put(disc, ts); }
            ts.add(teacher);
        }
        Set<String> taskIds = new HashSet<>();
        for (Task task : ds.tasks)
            if (!taskIds.add(task.id)) throw new IOException("lessons.csv: повторный код занятия " + task.id);
        return ds;
    }

    private void loadGroups(File dir) throws IOException {
        File roster = new File(dir, "students.csv");
        boolean hasRoster = roster.exists();
        List<String[]> groupRows = csv(new File(dir, "groups.csv"), hasRoster ? 2 : 3);
        Map<String, Integer> sizes = new HashMap<String, Integer>();
        for (String[] row : groupRows) {
            if (row[0].isEmpty() || sizes.put(row[0], 0) != null)
                throw new IOException("groups.csv: пустой или повторный код группы " + row[0]);
        }
        if (hasRoster) {
            for (String[] row : csv(roster, 2)) {
                String id = row[0], groupId = row[1];
                if (!sizes.containsKey(groupId)) throw new IOException("students.csv, " + id + ": нет группы " + groupId);
                if (id.isEmpty() || students.putIfAbsent(id, new Student(id, groupId)) != null)
                    throw new IOException("students.csv: пустой или повторный код студента " + id);
                sizes.merge(groupId, 1, Integer::sum);
            }
        }
        for (String[] row : groupRows) {
            int size = hasRoster ? sizes.get(row[0]) : Integer.parseInt(row[2]);
            if (size <= 0) throw new IOException("В группе " + row[0] + " должна быть положительная численность");
            groups.put(row[0], new Group(row[0], row[1], size));
        }
    }

    private static String get(String[] f, int i) { return i < f.length ? f[i] : ""; }

    /** Простое чтение CSV с разделителем «;», UTF-8, строки с # пропускаются. */
    public static List<String[]> csv(File file, int minFields) throws IOException {
        List<String[]> rows = new ArrayList<String[]>();
        BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
        try {
            String line;
            int n = 0;
            while ((line = br.readLine()) != null) {
                n++;
                if (n == 1 && line.startsWith("﻿")) line = line.substring(1);
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                String[] f = t.split(";", -1);
                for (int i = 0; i < f.length; i++) f[i] = f[i].trim();
                if (f.length < minFields) throw new IOException(file.getName() + ", строка " + n + ": мало полей");
                rows.add(f);
            }
        } finally {
            br.close();
        }
        return rows;
    }

    public String teacherName(String id) { Teacher t = teachers.get(id); return t == null ? id : t.name; }
    public String groupName(String id) { Group g = groups.get(id); return g == null ? id : g.name; }
    public String roomName(String id) { Room r = rooms.get(id); return r == null ? id : r.name; }

    /** Описание занятия для людей: «Философия (лекция, поток из 6 групп)», «Базы данных (лабораторная, ПРО-303Б)». */
    public String describe(Task t) {
        int n = t.groupIds.size();
        String who = t.isStream() ? "поток из " + n + (n % 10 == 1 && n % 100 != 11 ? " группы" : " групп") : groupName(t.groupIds.get(0));
        return t.discipline + " (" + (t.type == LessonType.LAB ? "лабораторная" : t.type.title) + ", " + who + ")";
    }

    /** Описание занятия по коду; для неизвестного кода возвращается сам код. */
    public String describe(String taskId) {
        Task t = task(taskId);
        return t == null ? taskId : describe(t);
    }

    public Task task(String id) {
        for (Task t : tasks) if (t.id.equals(id)) return t;
        return null;
    }
}
