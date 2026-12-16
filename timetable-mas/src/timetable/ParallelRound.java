package timetable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Измеренные интервалы переговоров по одному общему START. */
public final class ParallelRound {
    public static final class Activity {
        public final String group, clock;
        public final long thread, start, end;
        public final int tasks, bookingFailures;

        public Activity(String group, String clock, long thread, long start, long end, int tasks, int bookingFailures) {
            this.group = group;
            this.clock = clock;
            this.thread = thread;
            this.start = start;
            this.end = end;
            this.tasks = tasks;
            this.bookingFailures = bookingFailures;
        }
    }

    public final int number, assigned, changed;
    public final String phase;
    public final double penalty;
    public final List<Activity> activities;

    public ParallelRound(int number, String phase, int assigned, int changed, double penalty, List<Activity> activities) {
        this.number = number;
        this.phase = phase;
        this.assigned = assigned;
        this.changed = changed;
        this.penalty = penalty;
        this.activities = Collections.unmodifiableList(new ArrayList<>(activities));
    }

    /** Максимум групп на разных потоках одной JVM; пик может измениться только на старте очередной группы. */
    public int peak() {
        int peak = 0;
        for (Activity current : activities) {
            Set<Long> threads = new HashSet<>();
            for (Activity a : activities) {
                if (a.tasks > 0 && a.clock.equals(current.clock) && a.start <= current.start && current.start < a.end)
                    threads.add(a.thread);
            }
            peak = Math.max(peak, threads.size());
        }
        return peak;
    }

    public String label() {
        if ("place".equals(phase)) return "Первичная расстановка";
        if ("optimize".equals(phase)) return "Оптимизация после изменений";
        return "Улучшение исходного расписания";
    }
}
