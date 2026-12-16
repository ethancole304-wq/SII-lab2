package timetable.agents;

import timetable.model.Entities.Teacher;

import java.util.Map;
import java.util.SortedSet;
import timetable.model.TimeGrid;
import java.util.Set;
import java.util.TreeSet;

/**
 * Агент преподавателя. Знает, когда преподаватель не может работать (жёстко) и когда не хочет (мягко),
 * и оценивает слоты: нежелательное время, новые «форточки», перегруз дня.
 */
public class TeacherAgent extends ResourceAgent {

    private final Set<Integer> unwanted = new TreeSet<Integer>();

    @Override
    protected void init(Object entity) {
        Teacher t = (Teacher) entity;
        resId = t.id;
        title = t.name;
        unavailable.addAll(t.unavailable);
        unwanted.addAll(t.unwanted);
    }

    @Override
    protected String serviceType() { return Proto.SVC_TEACHER; }

    @Override
    protected String kind() { return "teacher"; }

    @Override
    protected double penalty(Map<Integer, Booking> plan) {
        double cost = 0;
        for (SortedSet<Integer> pairs : pairsByDay(plan).values())
            cost += cfg.wTeacherGap * TimeGrid.gaps(pairs) + cfg.wOverload * Math.max(0, pairs.size() - cfg.maxPairsPerDay);
        for (int s : plan.keySet()) if (unwanted.contains(s)) cost += cfg.wUnwanted;
        return cost;
    }

    @Override
    protected double slotCost(int slot, Map<String, String> req) {
        int cost = 0;
        if (unwanted.contains(slot)) cost += cfg.wUnwanted;
        cost += cfg.wTeacherGap * gapDelta(slot);
        if (dayLoad(slot) >= cfg.maxPairsPerDay) cost += cfg.wOverload;
        return cost;
    }
}
