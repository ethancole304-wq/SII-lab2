package timetable.agents;

import jade.lang.acl.ACLMessage;
import timetable.model.Entities.LessonType;
import timetable.model.Entities.Room;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Агент аудитории. Участвует в протоколе Contract Net: на запрос диспетчера (CFP) сам решает,
 * подходит ли он для занятия (тип и вместимость), и предлагает свои свободные слоты с ценой —
 * чем больше пустых мест или хуже тип, тем дороже.
 */
public class RoomAgent extends ResourceAgent {

    private Room room;

    @Override
    protected void init(Object entity) {
        Room r = (Room) entity;
        resId = r.id;
        title = r.name;
        room = r;
    }

    @Override
    protected String serviceType() { return Proto.SVC_ROOM; }

    @Override
    protected String kind() { return "room"; }

    @Override
    protected void onCfp(Map<String, String> req, ACLMessage reply) {
        int size = Integer.parseInt(req.get("size"));
        LessonType lt = LessonType.valueOf(req.get("type"));
        if (!room.accepts(lt, size)) {
            reply.setPerformative(ACLMessage.REFUSE);
            reply.setContent("не подходит тип или вместимость аудитории");
            return;
        }
        double cost = room.assignmentCost(lt, size, cfg);
        Map<Integer, Double> offer = new TreeMap<Integer, Double>();
        List<Map.Entry<Integer, Booking>> hidden = hide(req.get("without"));
        try {
            for (int s : Proto.parseSlots(req.get("slots"))) if (available(s)) offer.put(s, cost);
        } finally {
            restore(hidden);
        }
        if (offer.isEmpty()) {
            reply.setPerformative(ACLMessage.REFUSE);
            reply.setContent("в эти слоты занята");
            return;
        }
        reply.setPerformative(ACLMessage.PROPOSE);
        reply.setContent(Proto.costs(offer));
    }
}
