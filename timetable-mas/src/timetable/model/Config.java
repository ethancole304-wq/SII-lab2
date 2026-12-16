package timetable.model;

import java.io.Serializable;
import java.util.Properties;

/** Настройки из data/config.properties: сетка, веса целевой функции, таймауты. */
public final class Config implements Serializable {

    public final int maxPairsPerDay, latePairFrom, improvePasses;
    public final long replyTimeoutMs;
    public final int wUnplaced, wTeacherGap, wUnwanted, wOverload, wSameDay, wRoomWaste, wRoomType;
    public final double wStudentGap, wStudentLate;

    public Config(Properties p) {
        maxPairsPerDay = i(p, "maxPairsPerDay", 4);
        latePairFrom = i(p, "latePairFrom", 5);
        improvePasses = i(p, "improvePasses", 2);
        replyTimeoutMs = i(p, "replyTimeoutMs", 5000);
        wUnplaced = i(p, "w.unplaced", 1000);
        wStudentGap = weight(p, "w.studentGap", i(p, "w.groupGap", 10) / 25.0);
        wTeacherGap = i(p, "w.teacherGap", 6);
        wUnwanted = i(p, "w.unwanted", 8);
        wStudentLate = weight(p, "w.studentLate", i(p, "w.late", 3) / 25.0);
        wOverload = i(p, "w.overload", 5);
        wSameDay = i(p, "w.sameDay", 4);
        wRoomWaste = i(p, "w.roomWaste", 4);
        wRoomType = i(p, "w.roomType", 6);
    }

    public int lateness(int pair) {
        return Math.max(0, pair - latePairFrom + 1);
    }

    private static double weight(Properties p, String key, double def) {
        double value = Double.parseDouble(p.getProperty(key, Double.toString(def)).trim());
        if (!Double.isFinite(value) || value < 0) throw new IllegalArgumentException("Некорректный вес " + key);
        return value;
    }

    private static int i(Properties p, String key, int def) {
        String v = p.getProperty(key);
        if (v == null || v.trim().isEmpty()) return def;
        int value = Integer.parseInt(v.trim());
        if (value < 0 || (value == 0 && (key.equals("replyTimeoutMs") || key.equals("latePairFrom"))))
            throw new IllegalArgumentException("Недопустимое значение " + key + ": " + value);
        return value;
    }
}
