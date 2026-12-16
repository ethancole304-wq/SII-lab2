package timetable.model;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Сущности предметной области. Собраны в один файл, чтобы их было удобно читать. */
public final class Entities {

    private Entities() {}

    /** Тип аудитории. */
    public enum RoomType {
        LECTURE("поточная"), PRACTICE("обычная"), COMPUTER("компьютерный класс");
        public final String title;
        RoomType(String title) { this.title = title; }
    }

    /** Вид занятия. */
    public enum LessonType {
        LECTURE("лекция"), PRACTICE("практика"), LAB("лаб.");
        public final String title;
        LessonType(String title) { this.title = title; }
    }

    public static final class Room implements Serializable {
        public final String id, name;
        public final int capacity;
        public final RoomType type;
        public Room(String id, String name, int capacity, RoomType type) {
            this.id = id; this.name = name; this.capacity = capacity; this.type = type;
        }

        public boolean accepts(LessonType lesson, int size) {
            if (size > capacity) return false;
            switch (lesson) {
                case LECTURE: return type == RoomType.LECTURE;
                case LAB: return type == RoomType.COMPUTER;
                case PRACTICE: return type == RoomType.PRACTICE || type == RoomType.LECTURE;
                default: return false;
            }
        }

        public double assignmentCost(LessonType lesson, int size, Config cfg) {
            double waste = (double) cfg.wRoomWaste * (capacity - size) / capacity;
            return waste + (lesson == LessonType.PRACTICE && type == RoomType.LECTURE ? cfg.wRoomType : 0);
        }
    }

    public static final class Group implements Serializable {
        public final String id, name;
        public final int size;
        public Group(String id, String name, int size) { this.id = id; this.name = name; this.size = size; }
    }

    public static final class Student {
        public final String id, groupId;

        public Student(String id, String groupId) {
            this.id = id;
            this.groupId = groupId;
        }
    }

    public static final class Teacher implements Serializable {
        public final String id, name;
        /** Слоты, когда преподаватель не может вести занятия (жёсткое ограничение). */
        public final Set<Integer> unavailable;
        /** Слоты, когда преподаватель предпочёл бы не работать (мягкое ограничение). */
        public final Set<Integer> unwanted;
        public Teacher(String id, String name, Set<Integer> unavailable, Set<Integer> unwanted) {
            this.id = id; this.name = name;
            this.unavailable = new TreeSet<Integer>(unavailable);
            this.unwanted = new TreeSet<Integer>(unwanted);
        }
    }

    /**
     * Одно занятие, которое нужно поставить в расписание (одна пара в неделю).
     * Строка учебного плана «2 пары в неделю для каждой группы» превращается в несколько Task.
     */
    public static final class Task implements Serializable {
        public final String id;          // уникальный код, например L02-PRO301-2
        public final String planId;      // код строки учебного плана, например L02
        public final String discipline;
        public final LessonType type;
        public final String teacherId;
        public final List<String> groupIds;
        public final int size;           // сколько студентов придёт

        public Task(String id, String planId, String discipline, LessonType type, String teacherId,
                    List<String> groupIds, int size) {
            this.id = id; this.planId = planId; this.discipline = discipline; this.type = type;
            this.teacherId = teacherId;
            this.groupIds = Collections.unmodifiableList(new ArrayList<String>(groupIds));
            this.size = size;
        }

        public boolean isStream() { return groupIds.size() > 1; }
    }

    /** Консультация, которую назначила МАС деканата. Слот −1 — консультация не назначена, причина в reason. */
    public static final class Consultation {
        public final String id, title, groupId, teacherId, room, reason;
        public final int slot;
        public Consultation(String id, String title, String groupId, String teacherId, String room, int slot, String reason) {
            this.id = id; this.title = title; this.groupId = groupId; this.teacherId = teacherId; this.room = room;
            this.slot = slot; this.reason = reason;
        }
    }

    /** Где и когда стоит занятие. */
    public static final class Placement implements Serializable {
        public final int slot;
        public final String roomId;
        public final String teacherId;   // может отличаться от планового при замене преподавателя
        public Placement(int slot, String roomId, String teacherId) {
            this.slot = slot; this.roomId = roomId; this.teacherId = teacherId;
        }
    }
}
