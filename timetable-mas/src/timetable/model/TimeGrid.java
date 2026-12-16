package timetable.model;

import java.io.Serializable;
import java.util.Locale;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Учебная сетка недели. Каждый момент времени кодируется одним числом — номером слота:
 * slot = день * парВДень + (пара - 1). Например, при 6 парах в день ВТ3 = 1*6 + 2 = 8.
 */
public final class TimeGrid implements Serializable {

    public static final String[] DAY_CODES = {"ПН", "ВТ", "СР", "ЧТ", "ПТ", "СБ"};
    public static final String[] DAY_NAMES = {"Понедельник", "Вторник", "Среда", "Четверг", "Пятница", "Суббота"};

    private final int days;
    private final int pairs;
    private final String[] pairTimes;

    public TimeGrid(int days, int pairs, String[] pairTimes) {
        if (days < 1 || days > DAY_CODES.length) throw new IllegalArgumentException("days должно быть от 1 до 6");
        if (pairs < 1 || pairs > 9) throw new IllegalArgumentException("pairs должно быть от 1 до 9");
        this.days = days;
        this.pairs = pairs;
        this.pairTimes = pairTimes;
    }

    public int days() { return days; }
    public int pairs() { return pairs; }
    public int size() { return days * pairs; }

    public int slot(int day, int pair) { return day * pairs + (pair - 1); }
    public int dayOf(int slot) { return slot / pairs; }
    public int pairOf(int slot) { return slot % pairs + 1; }

    /** Число пустых пар между первой и последней занятой парой дня. */
    public static int gaps(SortedSet<Integer> pairs) {
        return pairs.isEmpty() ? 0 : pairs.last() - pairs.first() + 1 - pairs.size();
    }

    public String label(int slot) { return DAY_CODES[dayOf(slot)] + pairOf(slot); }

    /** Подпись слота для людей: «понедельник, 1 пара». */
    public String longLabel(int slot) { return dayName(dayOf(slot)) + ", " + pairOf(slot) + " пара"; }

    /** Подпись набора слотов: «понедельник, весь день», «среда, пары 1–2», «вся неделя». */
    public String describe(Set<Integer> slots) {
        if (slots.isEmpty()) return "время не указано";
        if (slots.containsAll(all())) return "вся неделя";
        StringBuilder sb = new StringBuilder();
        for (int d = 0; d < days; d++) {
            StringBuilder ranges = new StringBuilder();
            int count = 0;
            for (int p = 1; p <= pairs; p++) {
                if (!slots.contains(slot(d, p))) continue;
                int to = p;
                while (to < pairs && slots.contains(slot(d, to + 1))) to++;
                if (ranges.length() > 0) ranges.append(", ");
                ranges.append(p == to ? String.valueOf(p) : p + "–" + to);
                count += to - p + 1;
                p = to;
            }
            if (count == 0) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(dayName(d)).append(", ");
            if (count == pairs) sb.append("весь день");
            else if (count == 1) sb.append(ranges).append(" пара");
            else sb.append("пары ").append(ranges);
        }
        return sb.toString();
    }

    /** Запись набора слотов в формате команд: «ПН1-6,ВТ2». */
    public String spec(Set<Integer> slots) {
        StringBuilder sb = new StringBuilder();
        for (int d = 0; d < days; d++) {
            for (int p = 1; p <= pairs; p++) {
                if (!slots.contains(slot(d, p))) continue;
                int to = p;
                while (to < pairs && slots.contains(slot(d, to + 1))) to++;
                if (sb.length() > 0) sb.append(',');
                sb.append(DAY_CODES[d]).append(p).append(p == to ? "" : "-" + to);
                p = to;
            }
        }
        return sb.toString();
    }

    private static String dayName(int day) { return DAY_NAMES[day].toLowerCase(Locale.forLanguageTag("ru")); }

    public String pairTime(int pair) {
        if (pairTimes != null && pair - 1 < pairTimes.length) return pairTimes[pair - 1].trim();
        return "";
    }

    /** Все слоты недели. */
    public Set<Integer> all() {
        Set<Integer> s = new TreeSet<Integer>();
        for (int i = 0; i < size(); i++) s.add(i);
        return s;
    }

    /**
     * Разбор записи времени: «ПН1», «ПН1-3», «ПН» или «ПН*» (весь день), «*» (вся неделя);
     * несколько значений — через запятую. Пустая строка — пустое множество.
     */
    public Set<Integer> parse(String spec) {
        Set<Integer> res = new TreeSet<Integer>();
        if (spec == null) return res;
        for (String raw : spec.split(",")) {
            String t = raw.trim().toUpperCase();
            if (t.isEmpty()) continue;
            if (t.equals("*") || t.equals("ВСЕ") || t.equals("ALL")) { res.addAll(all()); continue; }
            if (t.length() < 2) throw new IllegalArgumentException("Не понимаю время: " + raw);
            int day = dayIndex(t.substring(0, 2));
            String rest = t.substring(2).trim();
            int from = 1, to = pairs;
            if (!(rest.isEmpty() || rest.equals("*"))) {
                int dash = rest.indexOf('-');
                if (dash >= 0) {
                    from = Integer.parseInt(rest.substring(0, dash).trim());
                    to = Integer.parseInt(rest.substring(dash + 1).trim());
                } else {
                    from = to = Integer.parseInt(rest);
                }
            }
            if (from < 1 || to > pairs || from > to) throw new IllegalArgumentException("Нет такой пары: " + raw);
            for (int p = from; p <= to; p++) res.add(slot(day, p));
        }
        return res;
    }

    /** Латинские коды дней — на случай, если консоль не дружит с кириллицей. */
    public static final String[] DAY_CODES_LAT = {"MO", "TU", "WE", "TH", "FR", "SA"};

    public int dayIndex(String code) {
        for (int d = 0; d < days; d++) if (DAY_CODES[d].equals(code) || DAY_CODES_LAT[d].equals(code)) return d;
        throw new IllegalArgumentException("Нет такого учебного дня: " + code);
    }
}
