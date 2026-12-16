package timetable;

import jade.core.Profile;
import jade.core.ProfileImpl;
import jade.core.Runtime;
import jade.wrapper.AgentController;
import jade.wrapper.ContainerController;
import jade.wrapper.StaleProxyException;
import timetable.agents.GroupAgent;
import timetable.agents.RoomAgent;
import timetable.agents.TeacherAgent;
import timetable.model.DataSet;
import timetable.model.Entities.*;

import java.io.File;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.util.*;

/**
 * Клиент: подключается к серверу (главному контейнеру JADE) и создаёт в своём контейнере агентов
 * аудиторий, преподавателей и/или групп по данным из файлов.
 *
 *   java -cp "bin;lib/jade.jar" timetable.Client -host 192.168.1.10 -agents rooms
 *   java -cp "bin;lib/jade.jar" timetable.Client -host 192.168.1.10 -agents teachers,groups
 *
 * Ключи: -host адрес сервера (localhost), -port порт (1099), -local свой IP, видимый серверу,
 *        -local-port порт этого клиента (1100), -data папка с данными (data),
 *        -agents rooms,teachers,groups (все), -name имя контейнера.
 */
public final class Client {

    public static void main(String[] args) throws Exception {
        utf8Console();
        Map<String, String> a = Server.args(args);
        String host = Server.opt(a, "host", "localhost");
        String port = Server.opt(a, "port", "1099");
        DataSet ds = DataSet.load(new File(Server.opt(a, "data", "data")));
        Set<String> kinds = new LinkedHashSet<String>(Arrays.asList(Server.opt(a, "agents", "rooms,teachers,groups").split(",")));

        for (String kind : kinds)
            if (!Arrays.asList("rooms", "teachers", "groups").contains(kind))
                throw new IllegalArgumentException("Неизвестный тип агентов: " + kind);
        Profile p = new ProfileImpl();
        p.setParameter(Profile.MAIN_HOST, host);
        p.setParameter(Profile.MAIN_PORT, port);
        p.setParameter(Profile.LOCAL_PORT, Server.opt(a, "local-port", "1100"));
        if (a.containsKey("local")) p.setParameter(Profile.LOCAL_HOST, a.get("local"));
        if (a.containsKey("name")) p.setParameter(Profile.CONTAINER_NAME, a.get("name"));
        System.out.println("[client] подключаюсь к серверу " + host + ":" + port + " ...");
        Runtime runtime = Runtime.instance();
        runtime.setCloseVM(true);
        ContainerController cc = runtime.createAgentContainer(p);
        if (cc == null) {
            System.out.println("[client] не удалось подключиться. Проверьте, что сервер запущен, адрес верный,"
                    + " порты сервера и клиента свободны и доступны по сети. Укажите -local <свой IP>.");
            System.exit(1);
        }
        int n = startAgents(cc, ds, kinds);
        System.out.println("[client] контейнер " + cc.getContainerName() + ": запущено агентов — " + n);
    }

    /** Создать агентов указанных видов в контейнере. Возвращает число созданных агентов. */
    static int startAgents(ContainerController cc, DataSet ds, Set<String> kinds) {
        int n = 0;
        if (kinds.contains("rooms"))
            for (Room r : ds.rooms.values()) n += start(cc, "room_" + r.id, RoomAgent.class, r, ds);
        if (kinds.contains("teachers"))
            for (Teacher t : ds.teachers.values()) n += start(cc, "teacher_" + t.id, TeacherAgent.class, t, ds);
        if (kinds.contains("groups"))
            for (Group g : ds.groups.values()) n += start(cc, "group_" + g.id, GroupAgent.class, g, ds);
        return n;
    }

    private static int start(ContainerController cc, String name, Class<?> cls, Object entity, DataSet ds) {
        try {
            AgentController ac = cc.createNewAgent(name, cls.getName(), new Object[]{entity, ds.grid, ds.config, ds});
            ac.start();
            return 1;
        } catch (StaleProxyException e) {
            System.out.println("[client] не удалось создать агента " + name + " (возможно, он уже запущен другим клиентом): " + e.getMessage());
            return 0;
        }
    }

    static void utf8Console() {
        try {
            System.setOut(new PrintStream(System.out, true, "UTF-8"));
            System.setErr(new PrintStream(System.err, true, "UTF-8"));
        } catch (UnsupportedEncodingException ignored) { }
    }
}
