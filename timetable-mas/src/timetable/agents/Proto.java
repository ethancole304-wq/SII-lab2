package timetable.agents;

import java.util.*;

/**
 * Протокол общения агентов. Содержимое сообщений — строка вида «КОМАНДА;ключ=значение;ключ=значение».
 *
 * Группа-организатор → преподаватель/другие группы потока:
 *   QUERY_REF  FREE;disc=...                      → INFORM  слот:стоимость,слот:стоимость,...
 *   REQUEST    BOOK;slot=..;task=..;disc=..;desc=.. → INFORM OK | FAILURE BUSY
 *   REQUEST    RELEASE;slot=..;task=..            → INFORM OK
 * Группа-организатор → аудитории (Contract Net):
 *   CFP        NEED;size=..;type=..;slots=1,2,3    → PROPOSE слот:стоимость,... | REFUSE причина
 *   ACCEPT_PROPOSAL BOOK;slot=..;...               → INFORM OK | FAILURE BUSY
 *   REJECT_PROPOSAL                                (без ответа)
 * Общий старт: диспетчер → все группы одним сообщением на каждом шаге, ответы в произвольном порядке:
 *   INFORM     PREPARE                            → INFORM READY
 *   INFORM     START;round=..;phase=place|improve|optimize
 *      → INFORM REPORT;placed=..;tasks=..;clock=..;thread=..;start=..;end=..;clashes=..;msgs=..
 * После получения всех REPORT диспетчер собирает итоговые мини-расписания:
 *   QUERY_REF  PLAN                               → INFORM PLAN;msgs=..;plan=...
 * Сбой: диспетчер → ресурс, ресурс → группа-организатор, группа → диспетчер:
 *   REQUEST    BLOCK;slots=1,2,3;inc=..           → INFORM AFFECTED;tasks=задача@слот|...
 *   INFORM     CANCEL;task=..;slot=..;by=..;kind=room|teacher|group;inc=..;disp=..
 *   INFORM     REPAIR;inc=..;task=..;msgs=..;log=..;plan=запись
 */
public final class Proto {

    public static final String ONTOLOGY = "timetable";
    public static final String LANGUAGE = "kv";
    public static final String SVC_ROOM = "timetable-room";
    public static final String SVC_TEACHER = "timetable-teacher";
    public static final String SVC_GROUP = "timetable-group";

    private Proto() {}

    public static String msg(String cmd, String... kv) {
        StringBuilder sb = new StringBuilder(cmd);
        for (int i = 0; i + 1 < kv.length; i += 2) sb.append(';').append(kv[i]).append('=').append(clean(kv[i + 1]));
        return sb.toString();
    }

    public static Map<String, String> parse(String content) {
        Map<String, String> m = new HashMap<String, String>();
        if (content == null) return m;
        String[] parts = content.split(";");
        m.put("cmd", parts[0].trim());
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq > 0) m.put(parts[i].substring(0, eq).trim(), parts[i].substring(eq + 1).trim());
        }
        return m;
    }

    public static String clean(String s) {
        return s == null ? "" : s.replace(';', ',').replace('=', '-').replace('|', '/');
    }

    /** Запись мини-расписания: занятие@слот@аудитория@преподаватель@причина; слот −1 — занятие не поставлено. */
    public static String entry(String task, int slot, String room, String teacher, String reason) {
        return task + '@' + slot + '@' + room + '@' + teacher + '@' + clean(reason).replace('@', ' ');
    }

    public static List<String[]> parsePlan(String s) {
        List<String[]> res = new ArrayList<String[]>();
        if (s == null || s.trim().isEmpty()) return res;
        for (String e : s.split("[|]")) res.add(e.split("@", -1));
        return res;
    }

    public static String costs(Map<Integer, Double> costs) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, Double> e : costs.entrySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }

    public static Map<Integer, Double> parseCosts(String s) {
        Map<Integer, Double> m = new TreeMap<Integer, Double>();
        if (s == null || s.trim().isEmpty()) return m;
        for (String p : s.split(",")) {
            int c = p.indexOf(':');
            m.put(Integer.parseInt(p.substring(0, c).trim()), Double.parseDouble(p.substring(c + 1).trim()));
        }
        return m;
    }

    public static String slots(Collection<Integer> slots) {
        StringBuilder sb = new StringBuilder();
        for (Integer s : slots) { if (sb.length() > 0) sb.append(','); sb.append(s); }
        return sb.toString();
    }

    public static Set<Integer> parseSlots(String s) {
        Set<Integer> r = new TreeSet<Integer>();
        if (s == null || s.trim().isEmpty()) return r;
        for (String p : s.split(",")) r.add(Integer.parseInt(p.trim()));
        return r;
    }
}
