package timetable.agents;

import jade.core.AID;
import jade.core.Agent;
import jade.core.behaviours.CyclicBehaviour;
import jade.domain.DFService;
import jade.domain.FIPAAgentManagement.DFAgentDescription;
import jade.domain.FIPAAgentManagement.ServiceDescription;
import jade.domain.FIPAException;
import jade.lang.acl.ACLMessage;
import jade.lang.acl.MessageTemplate;
import jade.proto.AchieveREInitiator;
import timetable.model.Config;
import timetable.model.TimeGrid;

import java.util.*;

/**
 * Общая часть агентов-ресурсов (преподаватель, группа, аудитория).
 * Каждый такой агент сам хранит своё расписание (какие слоты заняты и чем), сам знает свои ограничения
 * и сам оценивает стоимость свободных слотов. Свободное время у него запрашивает группа-организатор занятия.
 * При закрытии слотов агент сам снимает свои занятия и сообщает об этом группам-организаторам.
 */
public abstract class ResourceAgent extends Agent {

    protected TimeGrid grid;
    protected Config cfg;
    protected String resId;
    protected String title;
    /** Слоты, когда ресурс недоступен по исходным данным. */
    protected final Set<Integer> unavailable = new TreeSet<Integer>();
    /** Слоты, закрытые инцидентом (ремонт, болезнь и т.п.). */
    protected final Set<Integer> blocked = new TreeSet<Integer>();
    /** Собственное расписание агента: слот → занятие. */
    protected final TreeMap<Integer, Booking> busy = new TreeMap<Integer, Booking>();

    protected static final class Booking {
        final String task, disc, desc;
        /** Группа-организатор, которая забронировала занятие и отвечает за его перенос. */
        final AID lead;
        Booking(String task, String disc, String desc, AID lead) {
            this.task = task; this.disc = disc; this.desc = desc; this.lead = lead;
        }
    }

    /** Разобрать свою сущность из аргументов (Room, Group или Teacher). */
    protected abstract void init(Object entity);

    protected abstract String serviceType();

    /** Вид ресурса для уведомлений: room, teacher или group. */
    protected abstract String kind();

    /** Дополнительная подготовка по аргументам агента. */
    protected void prepare(Object[] args) { }

    /** Стоимость (неудобство) свободного слота для этого агента. */
    protected double slotCost(int slot, Map<String, String> req) { return 0; }

    @Override
    protected void setup() {
        Object[] a = getArguments();
        init(a[0]);
        grid = (TimeGrid) a[1];
        cfg = (Config) a[2];
        prepare(a);
        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = nextMessage();
                if (m == null) { block(); return; }
                try {
                    onMessage(m);
                } catch (Exception e) {
                    log("ошибка обработки сообщения: " + e);
                    ACLMessage r = m.createReply();
                    r.setPerformative(ACLMessage.FAILURE);
                    r.setContent("ERROR " + Proto.clean(String.valueOf(e.getMessage())));
                    send(r);
                }
            }
        });
        register();
    }

    /** Следующее сообщение для обработки; группа сначала берёт отложенные. */
    protected ACLMessage nextMessage() {
        return receive(MessageTemplate.MatchOntology(Proto.ONTOLOGY));
    }

    @Override
    protected void takeDown() {
        try { DFService.deregister(this); } catch (FIPAException ignored) { }
    }

    private void register() {
        DFAgentDescription dfd = new DFAgentDescription();
        dfd.setName(getAID());
        ServiceDescription sd = new ServiceDescription();
        sd.setType(serviceType());
        sd.setName(resId);
        sd.setOwnership(title);
        dfd.addServices(sd);
        ACLMessage request = DFService.createRequestMessage(this, getDefaultDF(), "register", dfd, null);
        addBehaviour(new AchieveREInitiator(this, request) {
            @Override
            protected void handleInform(ACLMessage reply) {
                log("готов к работе");
            }

            @Override
            protected void handleFailure(ACLMessage reply) {
                log("ошибка регистрации в DF: " + reply.getContent());
            }

            @Override
            protected void handleRefuse(ACLMessage reply) {
                handleFailure(reply);
            }
        });
    }

    /** Ответить на запрос к ресурсу. Ответы и уведомления, адресованные не ресурсу, игнорируются. */
    protected void onMessage(ACLMessage m) {
        Map<String, String> req = Proto.parse(m.getContent());
        String cmd = req.get("cmd");
        ACLMessage reply = m.createReply();
        switch (m.getPerformative()) {
            case ACLMessage.QUERY_REF:
                if ("FREE".equals(cmd)) {
                    reply.setPerformative(ACLMessage.INFORM);
                    reply.setContent(Proto.costs(freeCosts(req)));
                } else if ("WHO".equals(cmd)) {
                    reply.setPerformative(ACLMessage.INFORM);
                    reply.setContent(occupancy());
                } else if ("EVAL".equals(cmd)) {
                    reply.setPerformative(ACLMessage.INFORM);
                    reply.setContent(String.valueOf(evalMoves(req.get("moves"))));
                } else {
                    reply.setPerformative(ACLMessage.NOT_UNDERSTOOD);
                }
                break;
            case ACLMessage.CFP:
                onCfp(req, reply);
                break;
            case ACLMessage.ACCEPT_PROPOSAL:
                book(m, req, reply);
                break;
            case ACLMessage.REQUEST:
                if ("BOOK".equals(cmd)) book(m, req, reply);
                else if ("RELEASE".equals(cmd)) release(req, reply);
                else if ("BLOCK".equals(cmd)) block(m, req, reply);
                else reply.setPerformative(ACLMessage.NOT_UNDERSTOOD);
                break;
            default:
                return;
        }
        send(reply);
    }

    /** Запрос к ресурсу, на который нужно ответить сразу, даже во время собственных переговоров. */
    protected static boolean isResourceRequest(ACLMessage m) {
        int p = m.getPerformative();
        return p == ACLMessage.QUERY_REF || p == ACLMessage.CFP || p == ACLMessage.ACCEPT_PROPOSAL
                || p == ACLMessage.REJECT_PROPOSAL || p == ACLMessage.REQUEST;
    }

    /** По умолчанию на CFP отвечаем отказом — переопределяет агент аудитории. */
    protected void onCfp(Map<String, String> req, ACLMessage reply) {
        reply.setPerformative(ACLMessage.REFUSE);
        reply.setContent("not a room");
    }

    protected boolean available(int slot) {
        return !busy.containsKey(slot) && !blocked.contains(slot) && !unavailable.contains(slot);
    }

    /**
     * Свободные слоты с ценой. Параметр without — коды занятий через запятую, которые на время оценки считаются
     * снятыми: так группа узнаёт, сколько будет стоить слот, если другое занятие уступит его.
     */
    protected Map<Integer, Double> freeCosts(Map<String, String> req) {
        Map<Integer, Double> res = new TreeMap<Integer, Double>();
        List<Map.Entry<Integer, Booking>> hidden = hide(req.get("without"));
        try {
            for (int s = 0; s < grid.size(); s++) if (available(s)) res.put(s, slotCost(s, req));
        } finally {
            restore(hidden);
        }
        return res;
    }

    /** Временно убрать из расписания перечисленные занятия. */
    protected List<Map.Entry<Integer, Booking>> hide(String tasks) {
        List<Map.Entry<Integer, Booking>> hidden = new ArrayList<Map.Entry<Integer, Booking>>();
        if (tasks == null || tasks.isEmpty()) return hidden;
        Set<String> ids = new HashSet<String>(Arrays.asList(tasks.split(",")));
        for (Iterator<Map.Entry<Integer, Booking>> it = busy.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, Booking> e = it.next();
            if (ids.contains(e.getValue().task)) {
                hidden.add(new AbstractMap.SimpleEntry<Integer, Booking>(e.getKey(), e.getValue()));
                it.remove();
            }
        }
        return hidden;
    }

    protected void restore(List<Map.Entry<Integer, Booking>> hidden) {
        for (Map.Entry<Integer, Booking> e : hidden) busy.put(e.getKey(), e.getValue());
    }

    /** Собственный штраф агента при данном расписании; у аудитории он не зависит от расписания. */
    protected double penalty(Map<Integer, Booking> plan) { return 0; }

    /**
     * На сколько изменится собственный штраф, если занятия перенести: moves = занятие@слот|занятие@слот.
     * Занятия, которых нет в расписании агента, не учитываются.
     */
    protected double evalMoves(String moves) {
        TreeMap<Integer, Booking> after = new TreeMap<Integer, Booking>(busy);
        Map<Booking, Integer> target = new LinkedHashMap<Booking, Integer>();
        for (String[] m : Proto.parsePlan(moves)) {
            for (Iterator<Map.Entry<Integer, Booking>> it = after.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Integer, Booking> e = it.next();
                if (e.getValue().task.equals(m[0])) {
                    target.put(e.getValue(), Integer.parseInt(m[1]));
                    it.remove();
                    break;
                }
            }
        }
        for (Map.Entry<Booking, Integer> e : target.entrySet()) {
            if (e.getValue() < 0) continue;
            if (after.containsKey(e.getValue()) || !available(e.getValue()) && !busy.containsKey(e.getValue()))
                return Double.POSITIVE_INFINITY;
            after.put(e.getValue(), e.getKey());
        }
        return penalty(after) - penalty(busy);
    }

    /** Номера занятых пар по дням для расписания plan. */
    protected Map<Integer, SortedSet<Integer>> pairsByDay(Map<Integer, Booking> plan) {
        Map<Integer, SortedSet<Integer>> days = new TreeMap<Integer, SortedSet<Integer>>();
        for (int s : plan.keySet()) days.computeIfAbsent(grid.dayOf(s), d -> new TreeSet<Integer>()).add(grid.pairOf(s));
        return days;
    }

    /** Кто занимает слоты: слот@занятие@организатор, закрытые и недоступные слоты — слот@#@. */
    protected String occupancy() {
        StringBuilder sb = new StringBuilder();
        for (int s = 0; s < grid.size(); s++) {
            Booking b = busy.get(s);
            String who = blocked.contains(s) || unavailable.contains(s) ? "#@" : b == null ? null : b.task + "@" + b.lead.getLocalName();
            if (who == null) continue;
            if (sb.length() > 0) sb.append('|');
            sb.append(s).append('@').append(who);
        }
        return sb.toString();
    }

    private void book(ACLMessage m, Map<String, String> req, ACLMessage reply) {
        boolean ok = bookSlot(Integer.parseInt(req.get("slot")), req.get("task"), req.get("disc"), req.get("desc"), m.getSender());
        reply.setPerformative(ok ? ACLMessage.INFORM : ACLMessage.FAILURE);
        reply.setContent(ok ? "OK" : "BUSY");
    }

    /** Записать занятие в своё расписание. Повторная запись того же занятия считается успешной. */
    protected boolean bookSlot(int slot, String task, String disc, String desc, AID lead) {
        Booking existing = busy.get(slot);
        if (existing != null && existing.task.equals(task)) return true;
        if (slot < 0 || slot >= grid.size() || !available(slot)) return false;
        busy.put(slot, new Booking(task, disc, desc, lead));
        log("записал " + grid.label(slot) + ": " + desc);
        return true;
    }

    private void release(Map<String, String> req, ACLMessage reply) {
        releaseSlot(Integer.parseInt(req.get("slot")), req.get("task"));
        reply.setPerformative(ACLMessage.INFORM);
        reply.setContent("OK");
    }

    protected void releaseSlot(int slot, String task) {
        Booking b = busy.get(slot);
        if (b != null && b.task.equals(task)) {
            busy.remove(slot);
            log("освободил " + grid.label(slot) + " (" + b.desc + ")");
        }
    }

    /** Закрыть слоты: снять свои занятия и самому уведомить их организаторов. */
    private void block(ACLMessage m, Map<String, String> req, ACLMessage reply) {
        Set<Integer> slots = Proto.parseSlots(req.get("slots"));
        StringBuilder affected = new StringBuilder();
        for (int s : slots) {
            blocked.add(s);
            Booking b = busy.remove(s);
            if (b == null) continue;
            if (affected.length() > 0) affected.append('|');
            affected.append(b.task).append('@').append(s);
            ACLMessage note = new ACLMessage(ACLMessage.INFORM);
            note.addReceiver(b.lead);
            note.setOntology(Proto.ONTOLOGY);
            note.setLanguage(Proto.LANGUAGE);
            note.setContent(Proto.msg("CANCEL", "task", b.task, "slot", String.valueOf(s), "by", getLocalName(),
                    "kind", kind(), "inc", req.get("inc"), "disp", m.getSender().getLocalName()));
            send(note);
            log("снял " + grid.label(s) + " (" + b.desc + ") и сообщил организатору " + b.lead.getLocalName());
        }
        log("закрыты слоты " + labels(slots));
        reply.setPerformative(ACLMessage.INFORM);
        reply.setContent("AFFECTED;tasks=" + affected);
    }

    // ---- вспомогательные оценки для своего расписания ----

    /** Номера занятых пар в день. */
    protected SortedSet<Integer> dayPairs(int day) {
        SortedSet<Integer> r = new TreeSet<Integer>();
        for (int s : busy.keySet()) if (grid.dayOf(s) == day) r.add(grid.pairOf(s));
        return r;
    }

    /** На сколько изменится число «форточек», если занять слот (может быть отрицательным). */
    protected int gapDelta(int slot) {
        SortedSet<Integer> now = dayPairs(grid.dayOf(slot));
        SortedSet<Integer> with = new TreeSet<Integer>(now);
        with.add(grid.pairOf(slot));
        return TimeGrid.gaps(with) - TimeGrid.gaps(now);
    }

    protected int dayLoad(int slot) { return dayPairs(grid.dayOf(slot)).size(); }

    protected boolean sameDisciplineThatDay(int slot, String disc) {
        if (disc == null) return false;
        for (Map.Entry<Integer, Booking> e : busy.entrySet())
            if (grid.dayOf(e.getKey()) == grid.dayOf(slot) && disc.equals(e.getValue().disc)) return true;
        return false;
    }

    protected String labels(Collection<Integer> slots) {
        StringBuilder sb = new StringBuilder();
        for (int s : slots) { if (sb.length() > 0) sb.append(' '); sb.append(grid.label(s)); }
        return sb.toString();
    }

    protected void log(String text) {
        System.out.println("[" + getLocalName() + "] " + text);
    }
}
