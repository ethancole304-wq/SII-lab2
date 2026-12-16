package timetable;

import jade.core.AID;
import jade.core.Agent;
import jade.core.Profile;
import jade.core.ProfileImpl;
import jade.core.Runtime;
import jade.core.behaviours.OneShotBehaviour;
import jade.lang.acl.ACLMessage;
import jade.lang.acl.MessageTemplate;
import jade.wrapper.ContainerController;
import timetable.agents.Proto;
import timetable.model.DataSet;
import timetable.model.TimeGrid;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Самостоятельная платформа JADE деканата. Планирует консультации в одном собственном кабинете. Занятость берёт
 * у МАС расписания (GET /availability), а назначенные консультации отправляет ей обратно (POST /consultations),
 * чтобы они появились на странице расписания.
 */
public final class Deanery {
    private static final String ROOM = "Д-12";

    public static void main(String[] args) throws Exception {
        Client.utf8Console();
        Map<String, String> options = Server.args(args);
        List<String[]> jobs = DataSet.csv(new File(Server.opt(options, "requests", "data/consultations.csv")), 5);
        Set<String> ids = new HashSet<>();
        for (String[] job : jobs)
            if (!job[0].matches("[\\p{L}\\p{N}_-]+") || !ids.add(job[0]))
                throw new IOException("Некорректный или повторный код заявки: " + job[0]);
        Profile profile = new ProfileImpl();
        profile.setParameter(Profile.PLATFORM_ID, "deanery");
        profile.setParameter(Profile.MAIN_HOST, "127.0.0.1");
        profile.setParameter(Profile.LOCAL_HOST, "127.0.0.1");
        profile.setParameter(Profile.MAIN_PORT, Server.opt(options, "port", "1201"));
        profile.setParameter(Profile.NO_MTP, "true");
        ContainerController platform = Runtime.instance().createMainContainer(profile);
        if (platform == null) throw new IOException("Не удалось создать платформу деканата");
        boolean success = false;
        try {
            CompletableFuture<Boolean> done = new CompletableFuture<>();
            for (String[] job : jobs)
                platform.createNewAgent("request_" + job[0], RequestAgent.class.getName(), new Object[]{job}).start();
            platform.createNewAgent("coordinator", Coordinator.class.getName(), new Object[]{jobs,
                    Server.opt(options, "source", "http://127.0.0.1:8088/availability"),
                    Server.opt(options, "out", "results/consultations.txt"), done}).start();
            success = done.get();
        } catch (Exception e) {
            System.err.println("[deanery] " + e.getMessage());
        } finally {
            platform.getPlatformController().kill();
        }
        System.exit(success ? 0 : 1);
    }

    public static final class RequestAgent extends Agent {
        protected void setup() {
            final String[] job = (String[]) getArguments()[0];
            addBehaviour(new OneShotBehaviour() {
                public void action() {
                    ACLMessage request = blockingReceive(MessageTemplate.MatchPerformative(ACLMessage.CFP));
                    ACLMessage reply = request.createReply();
                    try {
                        Properties snapshot = (Properties) request.getContentObject();
                        TimeGrid grid = grid(snapshot);
                        Set<Integer> possible = grid.parse(job[4]);
                        for (String key : Arrays.asList("group_" + job[2], "teacher_" + job[3])) {
                            String busy = snapshot.getProperty(key);
                            if (busy == null) throw new IllegalArgumentException("Нет ресурса " + key);
                            possible.removeAll(Proto.parseSlots(busy));
                        }
                        reply.setPerformative(ACLMessage.PROPOSE);
                        reply.setContent(Proto.slots(possible));
                    } catch (Exception e) {
                        reply.setPerformative(ACLMessage.FAILURE);
                        reply.setContent(e.getMessage());
                    }
                    send(reply);
                }
            });
        }
    }

    public static final class Coordinator extends Agent {
        @SuppressWarnings("unchecked")
        protected void setup() {
            Object[] args = getArguments();
            List<String[]> jobs = (List<String[]>) args[0];
            CompletableFuture<Boolean> done = (CompletableFuture<Boolean>) args[3];
            addBehaviour(new OneShotBehaviour() {
                public void action() {
                    try {
                        Properties snapshot = fetch((String) args[1]);
                        Map<String, Set<Integer>> offers = new HashMap<>();
                        Map<AID, String> pending = new LinkedHashMap<>();
                        ACLMessage query = new ACLMessage(ACLMessage.CFP);
                        query.setReplyWith(UUID.randomUUID().toString());
                        query.setContentObject(snapshot);
                        for (String[] job : jobs) {
                            AID who = new AID("request_" + job[0], AID.ISLOCALNAME);
                            query.addReceiver(who);
                            pending.put(who, job[0]);
                        }
                        if (!pending.isEmpty()) send(query);
                        System.out.println("[deanery] CFP направлен агентам заявок " + pending.values()
                                + ", версия " + snapshot.getProperty("revision"));
                        MessageTemplate replies = MessageTemplate.MatchInReplyTo(query.getReplyWith());
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        while (!pending.isEmpty()) {
                            long left = deadline - System.nanoTime();
                            ACLMessage reply = left <= 0 ? null
                                    : blockingReceive(replies, Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
                            if (reply == null) throw new IOException("Нет ответов по заявкам " + pending.values());
                            String id = pending.remove(reply.getSender());
                            if (id == null) continue;
                            if (reply.getPerformative() != ACLMessage.PROPOSE)
                                throw new IOException("Заявка " + id + ": " + reply.getContent());
                            offers.put(id, Proto.parseSlots(reply.getContent()));
                        }
                        Map<Integer, String> assigned = new TreeMap<>();
                        // Увеличивающие пути дают максимум заявок при одном кабинете и одной паре на заявку.
                        for (String[] job : jobs) assign(job[0], offers, assigned, new HashSet<>());
                        Path output = Paths.get((String) args[2]).toAbsolutePath();
                        Files.createDirectories(output.getParent());
                        List<String> lines = new ArrayList<>();
                        lines.add("КОНСУЛЬТАЦИИ ДЕКАНАТА · КАБИНЕТ " + ROOM);
                        lines.add("Версия расписания " + snapshot.getProperty("revision") + ". Назначено "
                                + assigned.size() + " из " + jobs.size() + " консультаций.");
                        Properties result = new Properties();
                        result.setProperty("revision", snapshot.getProperty("revision"));
                        result.setProperty("room", ROOM);
                        List<String> ids = new ArrayList<>();
                        for (String[] job : jobs) {
                            String slot = offers.get(job[0]).isEmpty() ? "Нет общего доступного времени" : "Нет свободного места в кабинете";
                            int at = -1;
                            for (Map.Entry<Integer, String> e : assigned.entrySet())
                                if (e.getValue().equals(job[0])) at = e.getKey();
                            if (at >= 0) slot = grid(snapshot).label(at);
                            else result.setProperty(job[0] + ".reason", slot);
                            lines.add(job[0] + " | " + slot + " | " + job[1] + " | " + job[2] + " | " + job[3]);
                            ids.add(job[0]);
                            result.setProperty(job[0] + ".title", job[1]);
                            result.setProperty(job[0] + ".group", job[2]);
                            result.setProperty(job[0] + ".teacher", job[3]);
                            result.setProperty(job[0] + ".slot", Integer.toString(at));
                        }
                        result.setProperty("ids", String.join(",", ids));
                        post(URI.create((String) args[1]).resolve("consultations").toString(), result);
                        Files.write(output, lines, StandardCharsets.UTF_8);
                        System.out.println("[deanery] " + lines.get(1) + " " + output);
                        System.out.println("[deanery] консультации отправлены в МАС расписания и показаны в schedule.html");
                        done.complete(true);
                    } catch (Exception e) {
                        System.err.println("[deanery] " + e.getMessage());
                        done.complete(false);
                    }
                }
            });
        }
    }

    private static Properties fetch(String address) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(address).toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("Сервер расписания вернул HTTP " + status + ". Дождитесь построения расписания.");
            Properties result = new Properties();
            try (InputStream in = connection.getInputStream()) { result.loadFromXML(in); }
            return result;
        } finally { connection.disconnect(); }
    }

    /** Отправить назначенные консультации серверу расписания. Сервер отвечает после записи schedule.html. */
    private static void post(String address, Properties result) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(address).toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(35000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/xml; charset=UTF-8");
        try {
            try (OutputStream out = connection.getOutputStream()) {
                result.storeToXML(out, "Консультации деканата", "UTF-8");
            }
            int status = connection.getResponseCode();
            if (status == 200) return;
            String text = "";
            InputStream error = connection.getErrorStream();
            if (error != null) {
                try (InputStream in = error) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[4096];
                    for (int read; (read = in.read(buffer)) != -1;) bytes.write(buffer, 0, read);
                    text = new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim();
                }
            }
            throw new IOException("сервер расписания ответил HTTP " + status + (text.isEmpty() ? "" : ". " + text));
        } finally { connection.disconnect(); }
    }

    private static TimeGrid grid(Properties snapshot) {
        return new TimeGrid(Integer.parseInt(snapshot.getProperty("days")), Integer.parseInt(snapshot.getProperty("pairs")), null);
    }

    private static boolean assign(String id, Map<String, Set<Integer>> offers, Map<Integer, String> assigned, Set<Integer> seen) {
        for (int slot : offers.get(id)) {
            if (!seen.add(slot)) continue;
            String previous = assigned.get(slot);
            if (previous == null || assign(previous, offers, assigned, seen)) {
                assigned.put(slot, id);
                return true;
            }
        }
        return false;
    }
}
