package timetable;

import jade.core.Profile;
import jade.core.ProfileImpl;
import jade.core.Runtime;
import jade.wrapper.AgentController;
import jade.wrapper.ContainerController;
import timetable.agents.DispatcherAgent;
import timetable.model.DataSet;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.*;

/**
 * Сервер: главный контейнер платформы JADE и агент-диспетчер. Ждёт, пока клиенты (на этой или других
 * машинах) запустят всех агентов аудиторий, преподавателей и групп, затем строит расписание.
 * После этого в консоли можно вводить незапланированные ситуации (help — список команд).
 *
 *   java -cp "bin;lib/jade.jar" timetable.Server
 *
 * Ключи: -port порт (1099), -local свой IP для сети, -data папка данных (data), -out папка результата (results),
 *        -incidents файл со сценарием ситуаций, -gui показать JADE RMA, -with-client запустить всех агентов
 *        прямо здесь (демо на одном компьютере одной командой).
 */
public final class Server {

    public static void main(String[] args) throws Exception {
        Client.utf8Console();
        Map<String, String> a = args(args);
        String port = opt(a, "port", "1099");
        String local = opt(a, "local", "127.0.0.1");
        String data = opt(a, "data", "data");
        String out = opt(a, "out", "results");

        DataSet dataSet = DataSet.load(new File(data));
        Profile p = new ProfileImpl();
        p.setParameter(Profile.MAIN_PORT, port);
        p.setParameter(Profile.NO_MTP, "true");
        p.setParameter(Profile.PLATFORM_ID, "timetable");
        p.setParameter(Profile.MAIN_HOST, local);
        p.setParameter(Profile.LOCAL_HOST, local);
        p.setParameter(Profile.GUI, a.containsKey("gui") ? "true" : "false");
        Runtime rt = Runtime.instance();
        rt.setCloseVM(true);
        ContainerController main = rt.createMainContainer(p);
        if (main == null) {
            System.out.println("[server] не удалось запустить платформу JADE (порт " + port + " занят?)");
            System.exit(1);
        }
        System.out.println("[server] платформа JADE запущена, порт " + port
                + ". Клиенты подключаются так: Client -host <IP этого компьютера> -port " + port);

        ScheduleFeed feed = null;
        if (a.containsKey("exchange-port")) {
            try {
                feed = new ScheduleFeed(local, Integer.parseInt(a.get("exchange-port")));
            } catch (Exception e) {
                System.err.println("[server] не удалось открыть порт обмена: " + e.getMessage());
                main.kill();
                System.exit(1);
            }
        }
        AgentController dispatcher = main.createNewAgent("dispatcher", DispatcherAgent.class.getName(),
                new Object[]{dataSet, out, a.get("incidents"), feed});
        dispatcher.start();
        DeaneryLauncher deanery = null;
        if (feed != null) {
            String site = "http://" + local + ":" + a.get("exchange-port") + "/";
            deanery = new DeaneryLauncher(site + "availability", new File(out, "consultations.txt"));
            feed.site(new File(out), deanery::run);
            System.out.println("[server] сайт расписания: " + site + " — там же форма незапланированных ситуаций");
        }

        if (a.containsKey("with-client")) {
            Profile cp = new ProfileImpl();
            cp.setParameter(Profile.MAIN_HOST, local);
            cp.setParameter(Profile.LOCAL_HOST, local);
            cp.setParameter(Profile.MAIN_PORT, port);
            cp.setParameter(Profile.CONTAINER_NAME, "local-client");
            ContainerController cc = rt.createAgentContainer(cp);
            Client.startAgents(cc, dataSet,
                    new LinkedHashSet<String>(Arrays.asList("rooms", "teachers", "groups")));
        }

        // консоль: команды уходят диспетчеру через канал O2A
        String enc = System.getProperty("stdin.encoding", "UTF-8");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in,
                Charset.isSupported(enc) ? Charset.forName(enc) : Charset.forName("UTF-8")));
        String line;
        while ((line = in.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.equalsIgnoreCase("деканат") || line.equalsIgnoreCase("deanery")) {
                final DeaneryLauncher launcher = deanery;
                if (launcher == null) System.out.println("[server] деканат доступен, только если сервер запущен с ключом -exchange-port");
                else new Thread(() -> System.out.println("[server] деканат: " + launcher.run().text.replace("\n", "; "))).start();
                continue;
            }
            if (line.equalsIgnoreCase("exit") || line.equalsIgnoreCase("quit")) {
                System.out.println("[server] завершение работы");
                if (feed != null) feed.close();
                main.getPlatformController().kill();
                return;
            }
            dispatcher.putO2AObject(line, AgentController.ASYNC);
        }
    }

    /** Разбор ключей вида -key value и флагов -flag. */
    static Map<String, String> args(String[] args) {
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("-")) continue;
            String k = args[i].substring(1);
            if (i + 1 < args.length && !args[i + 1].startsWith("-")) m.put(k, args[++i]);
            else m.put(k, "true");
        }
        return m;
    }

    static String opt(Map<String, String> m, String k, String def) {
        String v = m.get(k);
        return v == null ? def : v;
    }
}
