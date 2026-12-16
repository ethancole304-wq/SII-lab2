package timetable.agents;

import jade.core.AID;
import jade.domain.DFService;
import jade.domain.FIPAAgentManagement.DFAgentDescription;
import jade.domain.FIPAAgentManagement.SearchConstraints;
import jade.domain.FIPAAgentManagement.ServiceDescription;
import jade.domain.FIPAException;
import jade.lang.acl.ACLMessage;
import jade.lang.acl.MessageTemplate;
import timetable.model.DataSet;
import timetable.model.Entities.*;
import timetable.model.TimeGrid;

import java.util.*;

/**
 * Агент учебной группы. Как ресурс он отстаивает интересы студентов: без «форточек», без поздних пар,
 * без перегруженных дней и без одной дисциплины дважды за день.
 * Как организатор он сам согласует свои занятия: спрашивает свободное время у преподавателя и других групп
 * потока, объявляет конкурс среди аудиторий и бронирует выбранный вариант у всех участников. Потоковую лекцию
 * согласует первая группа потока. Все группы работают одновременно, очереди нет: если две группы в одно время
 * бронируют одну пару, ресурс подтверждает бронь той, чей запрос пришёл первым. Вторая получает отказ, снимает
 * свои брони, выжидает случайную паузу и договаривается заново по свежим ценам. Готовое мини-расписание группа
 * отправляет диспетчеру.
 */
public class GroupAgent extends ResourceAgent {

    private static final double SCORE_TOLERANCE = 1e-9;
    private static final String BUSY = "BUSY:";
    // У всех групп в одной JVM общая шкала времени. Между JVM значения не сравниваются.
    private static final String CLOCK_ID = UUID.randomUUID().toString();
    private static final long CLOCK_ORIGIN = System.nanoTime();
    /** Сколько раз группа договаривается заново, если бронь перехватила другая группа. */
    private static final int MAX_ATTEMPTS = 10;
    /** Сколько чужих занятий может одновременно уступить слот. */
    private static final int MAX_DISPLACED = 4;

    private int size;
    private DataSet ds;
    /** Занятия, которые группа согласует сама, в порядке трудности. */
    private final List<Task> lead = new ArrayList<Task>();
    /** Мини-расписание группы: занятие → назначение. */
    private final Map<String, Placement> plan = new LinkedHashMap<String, Placement>();
    private final Map<String, String> reasons = new LinkedHashMap<String, String>();
    private final Map<String, AID> rooms = new TreeMap<String, AID>();
    private final Map<String, AID> teachers = new TreeMap<String, AID>();
    private final Map<String, AID> groups = new TreeMap<String, AID>();
    /** Старт и уведомления, пришедшие во время переговоров. */
    private final Deque<ACLMessage> deferred = new ArrayDeque<ACLMessage>();
    /**
     * Ответы, пришедшие, пока группа вела вложенные переговоры (отвечала на уступку и сама ждала ответов):
     * их забирает тот обмен сообщениями, которому они адресованы.
     */
    private final List<ACLMessage> stray = new ArrayList<ACLMessage>();
    /** Свои занятия, о которых группа сейчас договаривается: уступать или переносить их по чужой просьбе нельзя. */
    private final Set<String> working = new HashSet<String>();
    /** Случайная пауза перед повторными переговорами, чтобы группы не столкнулись снова. */
    private final Random random = new Random();
    private AID dispatcher;
    private int lastRound;
    private int conv;
    private long messages;
    /** Сколько броней за этот проход не получили подтверждения. */
    private int clashes;

    @Override
    protected void init(Object entity) {
        Group g = (Group) entity;
        resId = g.id;
        title = g.name;
        size = g.size;
    }

    @Override
    protected void prepare(Object[] args) {
        ds = (DataSet) args[3];
        for (Task t : ds.tasks) if (t.groupIds.get(0).equals(resId)) lead.add(t);
        // сначала самые «трудные»: большие потоки, лабораторные (мало комп. классов), занятые преподаватели
        Collections.sort(lead, new Comparator<Task>() {
            @Override
            public int compare(Task a, Task b) {
                if (a.groupIds.size() != b.groupIds.size()) return b.groupIds.size() - a.groupIds.size();
                if ((a.type == LessonType.LAB) != (b.type == LessonType.LAB)) return a.type == LessonType.LAB ? -1 : 1;
                int fa = ds.grid.size() - ds.teachers.get(a.teacherId).unavailable.size();
                int fb = ds.grid.size() - ds.teachers.get(b.teacherId).unavailable.size();
                if (fa != fb) return fa - fb;
                if (a.size != b.size) return b.size - a.size;
                return a.id.compareTo(b.id);
            }
        });
    }

    @Override
    protected String serviceType() { return Proto.SVC_GROUP; }

    @Override
    protected String kind() { return "group"; }

    @Override
    protected double slotCost(int slot, Map<String, String> req) {
        double cost = cfg.wStudentGap * size * gapDelta(slot)
                + cfg.wStudentLate * size * cfg.lateness(grid.pairOf(slot));
        if (dayLoad(slot) >= cfg.maxPairsPerDay) cost += cfg.wOverload;
        if (sameDisciplineThatDay(slot, req.get("disc"))) cost += cfg.wSameDay;
        return cost;
    }

    @Override
    protected double penalty(Map<Integer, Booking> plan) {
        double cost = 0;
        Map<Integer, List<String>> disciplines = new TreeMap<Integer, List<String>>();
        for (Map.Entry<Integer, Booking> e : plan.entrySet()) {
            cost += cfg.wStudentLate * size * cfg.lateness(grid.pairOf(e.getKey()));
            disciplines.computeIfAbsent(grid.dayOf(e.getKey()), d -> new ArrayList<String>()).add(e.getValue().disc);
        }
        for (SortedSet<Integer> pairs : pairsByDay(plan).values())
            cost += cfg.wStudentGap * size * TimeGrid.gaps(pairs) + cfg.wOverload * Math.max(0, pairs.size() - cfg.maxPairsPerDay);
        for (List<String> day : disciplines.values()) cost += cfg.wSameDay * (day.size() - new HashSet<String>(day).size());
        return cost;
    }

    @Override
    protected ACLMessage nextMessage() {
        return deferred.isEmpty() ? super.nextMessage() : deferred.poll();
    }

    @Override
    protected void onMessage(ACLMessage m) {
        Map<String, String> req = Proto.parse(m.getContent());
        String cmd = req.get("cmd");
        if (m.getPerformative() == ACLMessage.INFORM) {
            if ("PREPARE".equals(cmd)) { onPrepare(m); return; }
            if ("START".equals(cmd)) { onStart(m, req); return; }
            if ("CANCEL".equals(cmd)) { onCancel(req); return; }
        }
        if (m.getPerformative() == ACLMessage.QUERY_REF && "PLAN".equals(cmd)) {
            ACLMessage reply = m.createReply();
            reply.setPerformative(ACLMessage.INFORM);
            reply.setContent(Proto.msg("PLAN", "msgs", String.valueOf(takeMessages())) + ";plan=" + leadPlan());
            send(reply);
            return;
        }
        if (m.getPerformative() == ACLMessage.REQUEST && ("YIELD".equals(cmd) || "MOVE".equals(cmd))) {
            boolean yield = "YIELD".equals(cmd);
            String answer = yield ? offerYield(req) : move(req);
            ACLMessage reply = m.createReply();
            reply.setPerformative(answer == null ? ACLMessage.REFUSE : yield ? ACLMessage.PROPOSE : ACLMessage.INFORM);
            reply.setContent(answer == null ? "нет" : answer);
            send(reply);
            return;
        }
        super.onMessage(m);
    }

    // ------------------------------------------------------------------ общий старт

    private void onPrepare(ACLMessage request) {
        findAgents();
        if (!rooms.keySet().containsAll(ds.rooms.keySet()) || !teachers.keySet().containsAll(ds.teachers.keySet())
                || !groups.keySet().containsAll(ds.groups.keySet()))
            throw new IllegalStateException("найдены не все участники переговоров");
        dispatcher = request.getSender();
        ACLMessage reply = request.createReply();
        reply.setPerformative(ACLMessage.INFORM);
        reply.setContent("READY");
        send(reply);
    }

    /** Выполнить свой проход в потоке агента JADE, отвечая на запросы соседей во время ожидания. */
    private void onStart(ACLMessage request, Map<String, String> req) {
        if (!request.getSender().equals(dispatcher)) return;
        int round = Integer.parseInt(req.get("round"));
        if (round <= lastRound) return;
        lastRound = round;
        long start = System.nanoTime() - CLOCK_ORIGIN;
        clashes = 0;
        if (!"place".equals(req.get("phase"))) {
            improveAll();
        } else {
            plan.clear();
            reasons.clear();
            for (Task t : lead) {
                working.add(t.id);
                try {
                    if (place(t, -1, t.teacherId)) {
                        Placement p = plan.get(t.id);
                        log(String.format("согласовал %-22s → %-4s %s", t.id, grid.label(p.slot), ds.roomName(p.roomId)));
                    } else {
                        log(String.format("не смог поставить %s: %s", t.id, reasons.get(t.id)));
                    }
                } finally {
                    working.remove(t.id);
                }
            }
        }
        long end = System.nanoTime() - CLOCK_ORIGIN;
        report(request, start, end);
    }

    /** Пересогласовать каждое своё занятие; при равной цене занятие остаётся на прежнем месте. */
    private void improveAll() {
        for (Task t : lead) {
            working.add(t.id);
            try {
                Placement old = plan.get(t.id);
                if (old == null) {
                    place(t, -1, t.teacherId);
                } else if (!relocate(t, old)) {
                    askToYield(t, old);
                }
            } finally {
                working.remove(t.id);
            }
        }
    }

    /**
     * Перенести занятие в более дешёвое свободное место. Пока соседние группы работают одновременно, старое место
     * не снимается, пока новое не забронировано у всех участников, поэтому занятие ни на миг не остаётся без места.
     */
    private boolean relocate(Task t, Placement old) {
        for (int attempt = 0; attempt < 3; attempt++) {
            Placement better = cheaperPlace(t, old);
            if (better == null) return false;
            if (moveTo(t, old, better)) {
                log(String.format("перенёс %s: %s %s → %s %s", t.id, grid.label(old.slot), ds.roomName(old.roomId),
                        grid.label(better.slot), ds.roomName(better.roomId)));
                return true;
            }
            log("новая бронь для " + t.id + " в " + grid.label(better.slot) + " не подтверждена");
        }
        return false;
    }

    /** Самое дешёвое место, которое строго дешевле нынешнего. Участники называют цены так, как будто занятие снято. */
    private Placement cheaperPlace(Task t, Placement old) {
        Map<Integer, Double> total = quoteAll(t, old.teacherId, t.id);
        if (total == null || !total.containsKey(old.slot)) return null;
        Map<Integer, Object[]> roomsAt = bestRooms(t, total.keySet(), t.id);
        double bestCost = total.get(old.slot) + roomCost(t, old.roomId) - SCORE_TOLERANCE;
        Placement best = null;
        for (Map.Entry<Integer, Object[]> e : roomsAt.entrySet()) {
            double cost = total.get(e.getKey()) + (Double) e.getValue()[1];
            if (cost < bestCost && (best == null || cost < bestCost - SCORE_TOLERANCE)) {
                bestCost = cost;
                best = new Placement(e.getKey(), (String) e.getValue()[0], old.teacherId);
            }
        }
        return best;
    }

    /** Забронировать новое место у всех участников и только затем освободить старое. */
    private boolean moveTo(Task t, Placement old, Placement p) {
        if (p.slot == old.slot) {
            if (p.roomId.equals(old.roomId)) return false;
            AID room = rooms.get(p.roomId);
            if (room == null) return false;
            if (!confirmed(newMsg(ACLMessage.REQUEST, booking(t, p), room))) {
                clashes++;
                release(room, t, p.slot);
                return false;
            }
            release(rooms.get(old.roomId), t, old.slot);
        } else {
            if (reserve(t, p, null) != null) return false;
            for (AID a : participants(t, old)) release(a, t, old.slot);
        }
        plan.put(t.id, p);
        return true;
    }

    // ------------------------------------------------------------------ уступка слота

    /**
     * Занятие не нашло более дешёвого свободного слота. Группа ищет слот, который у преподавателя или групп занят
     * не более чем MAX_DISPLACED чужими занятиями, и просит организаторов этих занятий уступить слот. Каждый
     * организатор сам выбирает, куда перенести своё занятие. Уступка принимается, только если участники всех
     * затронутых занятий подтверждают, что суммарный штраф уменьшится.
     */
    private void askToYield(Task t, Placement cur) {
        Map<Integer, Double> base = quoteAll(t, cur.teacherId, t.id);
        if (base == null || !base.containsKey(cur.slot) || base.get(cur.slot) <= SCORE_TOLERANCE) return;
        Map<Integer, Set<String>> holders = new TreeMap<Integer, Set<String>>();
        Map<String, String> leads = new HashMap<String, String>();
        Set<Integer> closed = new HashSet<Integer>();
        List<AID> people = new ArrayList<AID>();
        people.add(teachers.get(cur.teacherId));
        for (String gid : t.groupIds) people.add(groups.get(gid));
        for (AID who : people) {
            String occ;
            if (isMe(who)) {
                occ = occupancy();
            } else {
                List<ACLMessage> r = exchange(newMsg(ACLMessage.QUERY_REF, "WHO", who), 1);
                if (r.isEmpty() || r.get(0).getPerformative() != ACLMessage.INFORM) return;
                occ = r.get(0).getContent();
            }
            for (String[] e : Proto.parsePlan(occ)) {
                int slot = Integer.parseInt(e[0]);
                if ("#".equals(e[1])) {
                    closed.add(slot);
                } else if (!e[1].equals(t.id)) {
                    holders.computeIfAbsent(slot, k -> new TreeSet<String>()).add(e[1]);
                    leads.put(e[1], e[2]);
                }
            }
        }
        for (Map.Entry<Integer, Set<String>> c : holders.entrySet()) {
            int slot = c.getKey();
            List<String> others = new ArrayList<String>(c.getValue());
            if (slot == cur.slot || closed.contains(slot) || others.size() > MAX_DISPLACED) continue;
            String without = t.id + "," + String.join(",", others);
            Map<Integer, Double> total = quoteAll(t, cur.teacherId, without);
            if (total == null || !total.containsKey(slot) || !total.containsKey(cur.slot)) continue;
            Map<Integer, Object[]> roomsAt = bestRooms(t, new TreeSet<Integer>(Arrays.asList(slot, cur.slot)), without);
            Object[] stay = roomsAt.get(cur.slot), room = roomsAt.get(slot);
            if (stay == null || room == null) continue;
            double gain = total.get(cur.slot) + (Double) stay[1] - total.get(slot) - (Double) room[1];
            if (gain <= SCORE_TOLERANCE) continue;
            // организаторы чужих занятий сами решают, куда уйти и во что это обойдётся
            List<Map<String, String>> offers = new ArrayList<Map<String, String>>();
            Set<String> usedRooms = new HashSet<String>();
            usedRooms.add(slot + "@" + room[0]);
            double delta = 0;
            for (String other : others) {
                List<String> also = new ArrayList<String>(others);
                also.remove(other);
                also.add(t.id);
                String offer = yieldOffer(leads.get(other), other, slot, cur.slot, String.join(",", also));
                if (offer == null) break;
                Map<String, String> o = Proto.parse("X;" + offer);
                if (!usedRooms.add(o.get("to") + "@" + o.get("room"))) break;
                o.put("task", other);
                o.put("lead", leads.get(other));
                offers.add(o);
                delta += Double.parseDouble(o.get("delta"));
            }
            if (offers.size() < others.size() || delta - gain >= -SCORE_TOLERANCE) continue;
            // точная проверка: участники всех затронутых занятий сами считают изменение своего штрафа
            double change = exactChange(t, cur, slot, (String) room[0], offers);
            if (change >= -SCORE_TOLERANCE) continue;
            commitYield(t, cur, slot, (String) room[0], offers, -change);
            return;
        }
    }

    /** Изменение F при уступке: преподаватели и группы считают свой штраф сами, цена аудитории не зависит от расписания. */
    private double exactChange(Task t, Placement cur, int slot, String room, List<Map<String, String>> offers) {
        StringBuilder moves = new StringBuilder(Proto.entry(t.id, slot, "", "", ""));
        Set<String> asked = new LinkedHashSet<String>();
        List<AID> people = new ArrayList<AID>();
        double change = roomCost(t, room) - roomCost(t, cur.roomId);
        asked.add("t" + cur.teacherId);
        people.add(teachers.get(cur.teacherId));
        for (String gid : t.groupIds) if (asked.add("g" + gid)) people.add(groups.get(gid));
        for (Map<String, String> o : offers) {
            Task other = ds.task(o.get("task"));
            moves.append('|').append(Proto.entry(other.id, Integer.parseInt(o.get("to")), "", "", ""));
            change += roomCost(other, o.get("room")) - roomCost(other, o.get("from"));
            if (asked.add("t" + o.get("teacher"))) people.add(teachers.get(o.get("teacher")));
            for (String gid : other.groupIds) if (asked.add("g" + gid)) people.add(groups.get(gid));
        }
        for (AID who : people) {
            if (who == null) return Double.POSITIVE_INFINITY;
            if (isMe(who)) {
                change += evalMoves(moves.toString());
                continue;
            }
            List<ACLMessage> r = exchange(newMsg(ACLMessage.QUERY_REF, Proto.msg("EVAL") + ";moves=" + moves, who), 1);
            if (r.isEmpty() || r.get(0).getPerformative() != ACLMessage.INFORM) return Double.POSITIVE_INFINITY;
            change += Double.parseDouble(r.get(0).getContent());
        }
        return change;
    }

    private double roomCost(Task t, String roomId) {
        Room r = ds.rooms.get(roomId);
        return r == null ? Double.POSITIVE_INFINITY : r.assignmentCost(t.type, t.size, cfg);
    }

    /** Цены слотов у преподавателя и всех групп занятия; занятия из without считаются снятыми. */
    private Map<Integer, Double> quoteAll(Task t, String teacherId, String without) {
        Set<AID> people = new LinkedHashSet<AID>();
        people.add(teachers.get(teacherId));
        for (String gid : t.groupIds) people.add(groups.get(gid));
        if (people.contains(null)) return null;
        String content = Proto.msg("FREE", "disc", t.discipline, "without", without);
        Map<Integer, Double> total = people.remove(getAID()) ? freeCosts(Proto.parse(content)) : null;
        List<ACLMessage> replies = exchange(newMsg(ACLMessage.QUERY_REF, content, people.toArray(new AID[0])), people.size());
        for (ACLMessage reply : replies) {
            if (!people.remove(reply.getSender()) || reply.getPerformative() != ACLMessage.INFORM) return null;
            Map<Integer, Double> costs = Proto.parseCosts(reply.getContent());
            if (total == null) {
                total = costs;
            } else {
                total.keySet().retainAll(costs.keySet());
                for (Map.Entry<Integer, Double> e : total.entrySet()) e.setValue(e.getValue() + costs.get(e.getKey()));
            }
        }
        return people.isEmpty() ? total : null;
    }

    /** Лучшая аудитория для каждого слота: слот → {код аудитории, цена}. Предложения сразу отклоняются. */
    private Map<Integer, Object[]> bestRooms(Task t, Set<Integer> slots, String without) {
        List<ACLMessage> replies = exchange(newMsg(ACLMessage.CFP, Proto.msg("NEED", "size", String.valueOf(t.size),
                "type", t.type.name(), "slots", Proto.slots(slots), "without", without),
                rooms.values().toArray(new AID[0])), rooms.size());
        Map<Integer, Object[]> best = new TreeMap<Integer, Object[]>();
        for (ACLMessage p : replies) {
            if (p.getPerformative() != ACLMessage.PROPOSE) continue;
            String roomId = roomIdOf(p.getSender());
            for (Map.Entry<Integer, Double> e : Proto.parseCosts(p.getContent()).entrySet()) {
                Object[] b = best.get(e.getKey());
                if (b == null || e.getValue() < (Double) b[1] - SCORE_TOLERANCE
                        || (Math.abs(e.getValue() - (Double) b[1]) <= SCORE_TOLERANCE && roomId.compareTo((String) b[0]) < 0))
                    best.put(e.getKey(), new Object[]{roomId, e.getValue()});
            }
            ACLMessage rej = p.createReply();
            rej.setPerformative(ACLMessage.REJECT_PROPOSAL);
            send(rej);
            messages++;
        }
        return best;
    }

    private String yieldOffer(String leadName, String task, int slot, int held, String also) {
        String content = Proto.msg("YIELD", "task", task, "slot", String.valueOf(slot),
                "held", String.valueOf(held), "also", also);
        if (leadName.equals(getLocalName())) return offerYield(Proto.parse(content));
        List<ACLMessage> r = exchange(newMsg(ACLMessage.REQUEST, content, new AID(leadName, AID.ISLOCALNAME)), 1);
        return r.isEmpty() || r.get(0).getPerformative() != ACLMessage.PROPOSE ? null : r.get(0).getContent();
    }

    /**
     * Организатор оценивает уступку: куда перенести своё занятие, если слот нужно освободить, а занятие also
     * уйдёт со своего места. Ничего не бронирует, отвечает приростом своего штрафа.
     */
    private String offerYield(Map<String, String> req) {
        Task t = ds.task(req.get("task"));
        Placement cur = t == null ? null : plan.get(t.id);
        int give = Integer.parseInt(req.get("slot"));
        int held = Integer.parseInt(req.get("held"));
        if (cur == null || cur.slot != give || working.contains(t.id)) return null;
        String without = t.id + "," + req.get("also");
        Map<Integer, Double> total = quoteAll(t, cur.teacherId, without);
        if (total == null || !total.containsKey(give)) return null;
        Map<Integer, Object[]> roomsAt = bestRooms(t, total.keySet(), without);
        Object[] stayRoom = roomsAt.get(give);
        if (stayRoom == null) return null;
        double now = total.get(give) + (Double) stayRoom[1];
        int bestSlot = -1;
        double bestCost = Double.POSITIVE_INFINITY;
        String bestRoom = null;
        for (Map.Entry<Integer, Object[]> e : roomsAt.entrySet()) {
            if (e.getKey() == give || e.getKey() == held) continue;
            double cost = total.get(e.getKey()) + (Double) e.getValue()[1];
            if (cost < bestCost - SCORE_TOLERANCE) {
                bestCost = cost;
                bestSlot = e.getKey();
                bestRoom = (String) e.getValue()[0];
            }
        }
        if (bestSlot < 0) return null;
        return "delta=" + (bestCost - now) + ";to=" + bestSlot + ";room=" + bestRoom
                + ";from=" + cur.roomId + ";teacher=" + cur.teacherId;
    }

    private void commitYield(Task t, Placement cur, int slot, String room, List<Map<String, String>> offers, double gain) {
        List<String> names = new ArrayList<String>();
        for (Map<String, String> o : offers) {
            String content = Proto.msg("MOVE", "task", o.get("task"), "slot", String.valueOf(slot),
                    "to", o.get("to"), "room", o.get("room"), "from", o.get("from"), "teacher", o.get("teacher"));
            String moved;
            if (o.get("lead").equals(getLocalName())) {
                moved = move(Proto.parse(content));
            } else {
                List<ACLMessage> r = exchange(newMsg(ACLMessage.REQUEST, content, new AID(o.get("lead"), AID.ISLOCALNAME)), 1);
                moved = r.isEmpty() || r.get(0).getPerformative() != ACLMessage.INFORM ? null : r.get(0).getContent();
            }
            if (moved == null) {
                if (!names.isEmpty()) log("уступка выполнена частично: " + String.join(", ", names));
                return;
            }
            names.add(o.get("task"));
        }
        Placement target = new Placement(slot, room, cur.teacherId);
        if (!moveTo(t, cur, target)) {
            log("уступка выполнена частично: новая бронь для " + t.id + " не подтверждена");
            return;
        }
        log(String.format(Locale.ROOT, "уступка: %s освободили %s, %s перенесено %s → %s, ожидаемый выигрыш %.2f",
                String.join(", ", names), grid.label(slot), t.id, grid.label(cur.slot), grid.label(slot), gain));
    }

    /** Перенести своё занятие по договорённости об уступке. Если новое место уже занято, занятие остаётся. */
    private String move(Map<String, String> req) {
        Task t = ds.task(req.get("task"));
        Placement cur = t == null ? null : plan.get(t.id);
        if (cur == null || cur.slot != Integer.parseInt(req.get("slot")) || !cur.roomId.equals(req.get("from"))
                || !cur.teacherId.equals(req.get("teacher")) || !working.add(t.id)) return null;
        try {
            if (!moveTo(t, cur, new Placement(Integer.parseInt(req.get("to")), req.get("room"), cur.teacherId))) return null;
        } finally {
            working.remove(t.id);
        }
        Placement now = plan.get(t.id);
        log(String.format("уступил %s: %s → %s %s", t.id, grid.label(cur.slot), grid.label(now.slot), ds.roomName(now.roomId)));
        return "plan=" + entry(t);
    }

    private void report(ACLMessage request, long start, long end) {
        ACLMessage reply = request.createReply();
        reply.setPerformative(ACLMessage.INFORM);
        reply.setContent(Proto.msg("REPORT", "placed", String.valueOf(plan.size()), "tasks", String.valueOf(lead.size()),
                "clashes", String.valueOf(clashes), "msgs", String.valueOf(takeMessages()),
                "clock", CLOCK_ID, "thread", String.valueOf(Thread.currentThread().getId()),
                "start", String.valueOf(start), "end", String.valueOf(end)));
        send(reply);
    }

    /** Текущее мини-расписание: записи всех занятий, которые организует группа. */
    private String leadPlan() {
        StringBuilder entries = new StringBuilder();
        for (Task t : lead) {
            if (entries.length() > 0) entries.append('|');
            entries.append(entry(t));
        }
        return entries.toString();
    }

    private String entry(Task t) {
        Placement p = plan.get(t.id);
        return p == null ? Proto.entry(t.id, -1, "", "", reasons.getOrDefault(t.id, "нет назначения"))
                : Proto.entry(t.id, p.slot, p.roomId, p.teacherId, "");
    }

    private long takeMessages() {
        long n = messages;
        messages = 0;
        return n;
    }

    // ------------------------------------------------------------------ незапланированные ситуации

    /** Ресурс закрыл слот и снял занятие: найти замену преподавателя или перенести занятие. */
    private void onCancel(Map<String, String> req) {
        dispatcher = new AID(req.get("disp"), AID.ISLOCALNAME);
        if (rooms.isEmpty()) findAgents();
        Task t = ds.task(req.get("task"));
        working.add(t.id);
        try {
            repair(t, req);
        } finally {
            working.remove(t.id);
        }
    }

    private void repair(Task t, Map<String, String> req) {
        Placement p = plan.get(t.id);
        int slot = Integer.parseInt(req.get("slot"));
        String text = ds.describe(t) + ": ";
        if (p == null || p.slot != slot) {
            text += "занятие уже перенесено";
        } else if ("teacher".equals(req.get("kind")) && substitute(t, p)) {
            text += grid.longLabel(p.slot) + " — замена преподавателя: " + ds.teacherName(p.teacherId) + " → "
                    + ds.teacherName(plan.get(t.id).teacherId) + ", время и аудитория прежние";
        } else {
            releaseAll(t, p);
            boolean ok = place(t, "room".equals(req.get("kind")) ? p.slot : -1, p.teacherId);
            Placement now = plan.get(t.id);
            if (!ok) text += where(p) + " — не удалось перенести: " + reasons.get(t.id);
            else if (now.slot == p.slot) text += grid.longLabel(p.slot) + " — другая аудитория: " + ds.roomName(p.roomId)
                    + " → " + ds.roomName(now.roomId) + ", время прежнее";
            else text += where(p) + " → " + where(now);
        }
        log("после сбоя: " + text);
        ACLMessage m = newMsg(ACLMessage.INFORM, Proto.msg("REPAIR", "inc", req.get("inc"), "task", t.id,
                "msgs", String.valueOf(takeMessages()), "log", text) + ";plan=" + entry(t), dispatcher);
        send(m);
    }

    private String where(Placement p) {
        return grid.longLabel(p.slot) + ", " + ds.roomName(p.roomId);
    }

    /** Найти другого преподавателя той же дисциплины, свободного в то же время. */
    private boolean substitute(Task t, Placement p) {
        Set<String> candidates = ds.teachersByDiscipline.get(t.discipline);
        if (candidates == null) return false;
        for (String c : candidates) {
            AID who = teachers.get(c);
            if (c.equals(p.teacherId) || who == null) continue;
            Map<Integer, Double> free = quote(who, t);
            if (free == null || !free.containsKey(p.slot)) continue;
            Placement replacement = new Placement(p.slot, p.roomId, c);
            if (confirmed(newMsg(ACLMessage.REQUEST, booking(t, replacement), who))) {
                plan.put(t.id, replacement);
                return true;
            }
            release(who, t, p.slot);
        }
        return false;
    }

    // ------------------------------------------------------------------ переговоры

    private boolean place(Task t, int preferredSlot, String teacherId) {
        String reason = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            reason = negotiate(t, preferredSlot, teacherId);
            if (reason == null) {
                reasons.remove(t.id);
                return true;
            }
            if (!reason.startsWith(BUSY) || attempt == MAX_ATTEMPTS) break;
            log("повтор переговоров по " + t.id + ": " + reason.substring(BUSY.length()) + ", попытка " + (attempt + 1));
            pause(20 + random.nextInt(60 * attempt));
        }
        plan.remove(t.id);
        reasons.put(t.id, reason.startsWith(BUSY) ? reason.substring(BUSY.length()) : reason);
        return false;
    }

    /** Один раунд переговоров по занятию. Возвращает null при успехе или причину отказа. */
    private String negotiate(Task t, int preferredSlot, String teacherId) {
        // 1. свободное время преподавателя и групп вместе с их «ценой»
        Map<Integer, Double> total = quoteAll(t, teacherId, "");
        if (total == null) return BUSY + "не все участники прислали свободные слоты";
        if (total.isEmpty()) return "нет общего свободного времени у преподавателя и групп";

        // 2. конкурс среди аудиторий (Contract Net)
        List<ACLMessage> replies = exchange(newMsg(ACLMessage.CFP, Proto.msg("NEED", "size", String.valueOf(t.size),
                "type", t.type.name(), "slots", Proto.slots(total.keySet())), rooms.values().toArray(new AID[0])), rooms.size());
        ACLMessage best = null;
        int bestSlot = -1;
        double bestCost = Double.POSITIVE_INFINITY;
        String bestRoom = null;
        for (ACLMessage p : replies) {
            if (p.getPerformative() != ACLMessage.PROPOSE) continue;
            String roomId = roomIdOf(p.getSender());
            for (Map.Entry<Integer, Double> e : Proto.parseCosts(p.getContent()).entrySet()) {
                int slot = e.getKey();
                Double base = total.get(slot);
                if (base == null) continue;
                double cost = base + e.getValue();
                boolean sameTime = slot == preferredSlot, bestSameTime = bestSlot == preferredSlot;
                boolean cheaper = cost < bestCost - SCORE_TOLERANCE;
                boolean earlier = slot < bestSlot || (slot == bestSlot && bestRoom != null && roomId.compareTo(bestRoom) < 0);
                boolean tie = Math.abs(cost - bestCost) <= SCORE_TOLERANCE && earlier;
                boolean better = best == null || (sameTime != bestSameTime ? sameTime : cheaper || tie);
                if (better) { best = p; bestSlot = slot; bestCost = cost; bestRoom = roomId; }
            }
        }
        for (ACLMessage p : replies) {
            if (p != best && p.getPerformative() == ACLMessage.PROPOSE) {
                ACLMessage rej = p.createReply();
                rej.setPerformative(ACLMessage.REJECT_PROPOSAL);
                send(rej);
                messages++;
            }
        }
        if (best == null) return "нет свободной подходящей аудитории";

        // 3. бронирование у аудитории, преподавателя и всех групп
        return reserve(t, new Placement(bestSlot, bestRoom, teacherId), best);
    }

    private String reserve(Task t, Placement p, ACLMessage offer) {
        String book = booking(t, p);
        List<AID> attempted = new ArrayList<AID>();
        for (AID who : participants(t, p)) {
            boolean ok;
            if (isMe(who)) {
                ok = bookSlot(p.slot, t.id, t.discipline, describe(t, p), getAID());
            } else {
                ACLMessage request;
                if (offer != null && who.equals(offer.getSender())) {
                    request = offer.createReply();
                    request.setPerformative(ACLMessage.ACCEPT_PROPOSAL);
                    request.setContent(book);
                } else {
                    request = newMsg(ACLMessage.REQUEST, book, who);
                }
                ok = confirmed(request);
            }
            attempted.add(who);
            if (!ok) {
                clashes++;
                for (AID a : attempted) release(a, t, p.slot);
                return BUSY + who.getLocalName() + " не подтвердил бронь";
            }
        }
        plan.put(t.id, p);
        return null;
    }

    private Map<Integer, Double> quote(AID who, Task t) {
        List<ACLMessage> r = exchange(newMsg(ACLMessage.QUERY_REF, Proto.msg("FREE", "disc", t.discipline), who), 1);
        if (r.isEmpty() || r.get(0).getPerformative() != ACLMessage.INFORM) return null;
        return Proto.parseCosts(r.get(0).getContent());
    }

    private void releaseAll(Task t, Placement p) {
        for (AID a : participants(t, p)) release(a, t, p.slot);
        plan.remove(t.id);
    }

    private void release(AID who, Task t, int slot) {
        if (who == null) return;
        if (isMe(who)) { releaseSlot(slot, t.id); return; }
        String content = Proto.msg("RELEASE", "slot", String.valueOf(slot), "task", t.id);
        if (!confirmed(newMsg(ACLMessage.REQUEST, content, who)) && !confirmed(newMsg(ACLMessage.REQUEST, content, who)))
            log("агент " + who.getLocalName() + " не подтвердил снятие " + t.id);
    }

    private List<AID> participants(Task t, Placement p) {
        List<AID> all = new ArrayList<AID>();
        all.add(rooms.get(p.roomId));
        all.add(teachers.get(p.teacherId));
        for (String gid : t.groupIds) all.add(groups.get(gid));
        return all;
    }

    private String booking(Task t, Placement p) {
        return Proto.msg("BOOK", "slot", String.valueOf(p.slot), "task", t.id, "disc", t.discipline, "desc", describe(t, p));
    }

    private String describe(Task t, Placement p) {
        StringBuilder g = new StringBuilder();
        for (String gid : t.groupIds) { if (g.length() > 0) g.append(", "); g.append(ds.groupName(gid)); }
        return t.discipline + " (" + t.type.title + "), " + ds.teacherName(p.teacherId) + ", " + g + ", ауд. " + ds.roomName(p.roomId);
    }

    private boolean isMe(AID who) {
        return who.getLocalName().equals(getLocalName());
    }

    private String roomIdOf(AID aid) {
        for (Map.Entry<String, AID> e : rooms.entrySet()) if (e.getValue().equals(aid)) return e.getKey();
        return aid.getLocalName();
    }

    // ------------------------------------------------------------------ сообщения

    private ACLMessage newMsg(int perf, String content, AID... to) {
        ACLMessage m = new ACLMessage(perf);
        for (AID a : to) m.addReceiver(a);
        m.setOntology(Proto.ONTOLOGY);
        m.setLanguage(Proto.LANGUAGE);
        m.setContent(content);
        m.setConversationId(getLocalName() + "-c" + (++conv));
        return m;
    }

    private boolean confirmed(ACLMessage m) {
        List<ACLMessage> r = exchange(m, 1);
        return !r.isEmpty() && r.get(0).getPerformative() == ACLMessage.INFORM && "OK".equals(r.get(0).getContent());
    }

    /**
     * Отправить сообщение и собрать ответы. Пока группа ждёт, она продолжает отвечать на запросы к себе как
     * к ресурсу, иначе две группы, ждущие друг друга, остановились бы. Старт и уведомления откладываются.
     */
    private List<ACLMessage> exchange(ACLMessage m, int expected) {
        String key = getLocalName() + "-r" + (++conv);
        m.setReplyWith(key);
        send(m);
        Iterator<?> it = m.getAllReceiver();
        while (it.hasNext()) { it.next(); messages++; }
        List<ACLMessage> res = new ArrayList<ACLMessage>();
        long deadline = System.currentTimeMillis() + cfg.replyTimeoutMs;
        MessageTemplate mt = MessageTemplate.MatchOntology(Proto.ONTOLOGY);
        while (res.size() < expected) {
            ACLMessage r = takeStray(key);
            if (r == null) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                r = blockingReceive(mt, left);
                if (r == null) break;
            }
            if (key.equals(r.getInReplyTo())) {
                res.add(r);
                messages++;
            } else {
                whileBusy(r);
            }
        }
        return res;
    }

    /** Выждать паузу, продолжая отвечать на запросы других групп. */
    private void pause(long ms) {
        long deadline = System.currentTimeMillis() + ms;
        MessageTemplate mt = MessageTemplate.MatchOntology(Proto.ONTOLOGY);
        for (long left = ms; left > 0; left = deadline - System.currentTimeMillis()) {
            ACLMessage r = blockingReceive(mt, left);
            if (r == null) return;
            whileBusy(r);
        }
    }

    /** Сообщение во время собственных переговоров: запросы обработать сразу, уведомления отложить, чужие ответы сохранить. */
    private void whileBusy(ACLMessage r) {
        if (r.getPerformative() == ACLMessage.QUERY_REF && "PLAN".equals(r.getContent())) {
            deferred.add(r);
        } else if (isResourceRequest(r)) {
            try {
                onMessage(r);
            } catch (Exception e) {
                log("ошибка обработки запроса: " + e);
            }
        } else if (r.getPerformative() == ACLMessage.INFORM && r.getInReplyTo() == null) {
            deferred.add(r);
        } else if (r.getInReplyTo() != null) {
            stray.add(r);
            if (stray.size() > 500) stray.remove(0);
        }
    }

    private ACLMessage takeStray(String key) {
        for (Iterator<ACLMessage> it = stray.iterator(); it.hasNext(); ) {
            ACLMessage r = it.next();
            if (key.equals(r.getInReplyTo())) {
                it.remove();
                return r;
            }
        }
        return null;
    }

    private void findAgents() {
        find(Proto.SVC_ROOM, rooms);
        find(Proto.SVC_TEACHER, teachers);
        find(Proto.SVC_GROUP, groups);
    }

    private void find(String type, Map<String, AID> into) {
        DFAgentDescription tmpl = new DFAgentDescription();
        ServiceDescription sd = new ServiceDescription();
        sd.setType(type);
        tmpl.addServices(sd);
        SearchConstraints sc = new SearchConstraints();
        sc.setMaxResults(-1L);
        try {
            into.clear();
            for (DFAgentDescription d : DFService.search(this, tmpl, sc)) {
                Iterator<?> it = d.getAllServices();
                while (it.hasNext()) {
                    ServiceDescription service = (ServiceDescription) it.next();
                    if (type.equals(service.getType())) into.put(service.getName(), d.getName());
                }
            }
        } catch (FIPAException e) {
            log("ошибка поиска в DF: " + e.getMessage());
        }
    }
}
