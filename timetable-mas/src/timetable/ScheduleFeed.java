package timetable;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import timetable.agents.Proto;
import timetable.model.DataSet;
import timetable.model.Entities.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * HTTP-сервер МАС расписания. Обмен с МАС деканата: GET /availability отдаёт снимок занятости (потоки HTTP видят
 * только целиком опубликованную версию), POST /consultations принимает назначенные консультации.
 * Сайт: GET / отдаёт текущую страницу расписания с формой незапланированных ситуаций, POST /incident передаёт
 * введённый сбой диспетчеру, POST /deanery запускает пересчёт консультаций.
 */
public final class ScheduleFeed {
    /** Сколько секунд деканат ждёт, пока диспетчер примет консультации и перезапишет страницу. */
    private static final int ACCEPT_TIMEOUT_S = 30;
    /** Сколько секунд сайт ждёт, пока агенты обработают сбой. */
    private static final int COMMAND_TIMEOUT_S = 180;
    private static final Set<String> SITE_COMMANDS = new HashSet<>(Arrays.asList("room-off", "teacher-sick", "group-off", "optimize"));

    private final HttpServer server;
    private volatile byte[] snapshot;
    private volatile int revision;
    private volatile Consumer<Consultations> receiver;
    private volatile Consumer<Command> commands;
    private volatile File site;
    private volatile Supplier<DeaneryLauncher.Result> deanery;

    /** Сбой, введённый на сайте. Диспетчер отвечает текстом журнала или исключением с причиной ошибки. */
    public static final class Command {
        public final String line;
        public final CompletableFuture<String> reply = new CompletableFuture<String>();

        Command(String line) { this.line = line; }
    }

    /** Консультации деканата, рассчитанные по версии расписания revision. Диспетчер отвечает через reply. */
    public static final class Consultations {
        public final int revision;
        public final String room;
        public final List<Consultation> items;
        /** null — консультации приняты, иначе причина отказа. */
        public final CompletableFuture<String> reply = new CompletableFuture<String>();

        Consultations(int revision, String room, List<Consultation> items) {
            this.revision = revision;
            this.room = room;
            this.items = Collections.unmodifiableList(items);
        }

        public int assigned() {
            int n = 0;
            for (Consultation c : items) if (c.slot >= 0) n++;
            return n;
        }

        public Consultation get(String id) {
            for (Consultation c : items) if (c.id.equals(id)) return c;
            return null;
        }
    }

    public ScheduleFeed(String host, int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(host, port), 0);
        server.createContext("/availability", this::serve);
        server.createContext("/consultations", this::receive);
        server.createContext("/incident", this::incident);
        server.createContext("/deanery", this::deanery);
        server.createContext("/", this::page);
        // запросы деканата приходят, пока сайт ждёт его завершения, поэтому нужен не один поток
        server.setExecutor(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "schedule-http");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
    }

    /** Кому передавать консультации деканата. Вызывается из потока HTTP. */
    public void receiveConsultations(Consumer<Consultations> receiver) { this.receiver = receiver; }

    /** Кому передавать сбои, введённые на сайте. */
    public void receiveCommands(Consumer<Command> commands) { this.commands = commands; }

    /** Папка с файлами результата для страниц сайта и запуск деканата по кнопке. */
    void site(File directory, Supplier<DeaneryLauncher.Result> deanery) {
        this.site = directory;
        this.deanery = deanery;
    }

    /** Номер последней версии расписания. Меняется при каждой публикации. */
    public int revision() { return revision; }

    public void publish(DataSet ds, Map<String, Placement> placements, Map<String, Set<Integer>> blocks,
                        boolean valid) throws IOException {
        revision++;
        if (!valid) { snapshot = null; return; }
        Map<String, Set<Integer>> busy = new TreeMap<>();
        for (Teacher t : ds.teachers.values()) busy.put("teacher_" + t.id, new TreeSet<>(t.unavailable));
        for (String g : ds.groups.keySet()) busy.put("group_" + g, new TreeSet<>());
        for (Map.Entry<String, Set<Integer>> e : blocks.entrySet())
            if (busy.containsKey(e.getKey())) busy.get(e.getKey()).addAll(e.getValue());
        for (Task task : ds.tasks) {
            Placement p = placements.get(task.id);
            if (p == null) continue;
            busy.get("teacher_" + p.teacherId).add(p.slot);
            for (String g : task.groupIds) busy.get("group_" + g).add(p.slot);
        }
        Properties data = new Properties();
        data.setProperty("revision", Integer.toString(revision));
        data.setProperty("days", Integer.toString(ds.grid.days()));
        data.setProperty("pairs", Integer.toString(ds.grid.pairs()));
        for (Map.Entry<String, Set<Integer>> e : busy.entrySet()) data.setProperty(e.getKey(), Proto.slots(e.getValue()));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        data.storeToXML(bytes, "Занятые и закрытые слоты групп и преподавателей", "UTF-8");
        snapshot = bytes.toByteArray();
    }

    public void close() { server.stop(0); }

    private void receive(HttpExchange exchange) throws IOException {
        try {
            if (!exchange.getRequestURI().getPath().equals("/consultations")) { exchange.sendResponseHeaders(404, -1); return; }
            if (!exchange.getRequestMethod().equals("POST")) { exchange.sendResponseHeaders(405, -1); return; }
            Consultations received;
            try {
                Properties data = new Properties();
                data.loadFromXML(exchange.getRequestBody());
                received = parse(data);
            } catch (Exception e) {
                answer(exchange, 400, "Некорректные данные консультаций: " + e.getMessage());
                return;
            }
            Consumer<Consultations> target = receiver;
            if (target == null) { answer(exchange, 503, "Расписание не принимает консультации"); return; }
            target.accept(received);
            String error;
            try {
                error = received.reply.get(ACCEPT_TIMEOUT_S, TimeUnit.SECONDS);
            } catch (Exception e) {
                error = "диспетчер расписания не ответил за " + ACCEPT_TIMEOUT_S + " с";
                received.reply.complete(error);
            }
            answer(exchange, error == null ? 200 : 409, error == null ? "OK" : error);
        } finally { exchange.close(); }
    }

    /** Страницы сайта: текущее расписание, исходное расписание и файлы результата из папки -out. */
    private void page(HttpExchange exchange) throws IOException {
        try {
            if (!exchange.getRequestMethod().equals("GET")) { exchange.sendResponseHeaders(405, -1); return; }
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/")) path = "/schedule.html";
            if (path.equals("/baseline/")) path = "/baseline/schedule.html";
            boolean known = path.matches("/(baseline/)?(schedule\\.html|schedule\\.txt|assignments\\.csv|parallelism\\.csv|consultations\\.txt)");
            File directory = site;
            if (!known || directory == null) { answer(exchange, 404, "Нет такой страницы"); return; }
            File file = new File(directory, path.substring(1));
            if (!file.isFile()) { answer(exchange, 503, "Расписание ещё строится, обновите страницу через несколько секунд"); return; }
            byte[] data = read(file);
            String type = path.endsWith(".html") ? "text/html" : path.endsWith(".csv") ? "text/csv" : "text/plain";
            if (path.equals("/schedule.html")) {
                // живая страница: сценарий показывает форму незапланированных ситуаций
                data = new String(data, StandardCharsets.UTF_8).replaceFirst("<body>", "<body data-live>").getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().set("Content-Type", type + "; charset=UTF-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
        } finally { exchange.close(); }
    }

    /** Сбой с сайта: та же команда, что и в консоли сервера. Ответ приходит после обработки агентами. */
    private void incident(HttpExchange exchange) throws IOException {
        try {
            if (!exchange.getRequestMethod().equals("POST")) { exchange.sendResponseHeaders(405, -1); return; }
            String line = new String(readAll(exchange.getRequestBody()), StandardCharsets.UTF_8).trim();
            String name = line.split("\\s+")[0].toLowerCase(Locale.ROOT);
            Consumer<Command> target = commands;
            if (!SITE_COMMANDS.contains(name)) { answer(exchange, 400, "Неизвестная команда: " + line); return; }
            if (target == null) { answer(exchange, 503, "Расписание не принимает команды"); return; }
            Command command = new Command(line);
            target.accept(command);
            try {
                answer(exchange, 200, command.reply.get(COMMAND_TIMEOUT_S, TimeUnit.SECONDS));
            } catch (ExecutionException e) {
                answer(exchange, 409, e.getCause().getMessage());
            } catch (Exception e) {
                answer(exchange, 504, "Агенты не закончили обработку за " + COMMAND_TIMEOUT_S + " с, обновите страницу позже");
            }
        } finally { exchange.close(); }
    }

    /** Кнопка «Пересчитать консультации»: запустить МАС деканата и дождаться её ответа. */
    private void deanery(HttpExchange exchange) throws IOException {
        try {
            if (!exchange.getRequestMethod().equals("POST")) { exchange.sendResponseHeaders(405, -1); return; }
            Supplier<DeaneryLauncher.Result> launcher = deanery;
            if (launcher == null) { answer(exchange, 503, "Деканат недоступен"); return; }
            DeaneryLauncher.Result result = launcher.get();
            answer(exchange, result.ok ? 200 : 409, result.text);
        } finally { exchange.close(); }
    }

    private static byte[] read(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) { return readAll(in); }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) != -1;) bytes.write(buffer, 0, n);
        return bytes.toByteArray();
    }

    private static Consultations parse(Properties data) {
        List<Consultation> items = new ArrayList<Consultation>();
        String room = data.getProperty("room", "");
        for (String id : data.getProperty("ids", "").split(",")) {
            if (id.trim().isEmpty()) continue;
            String title = data.getProperty(id + ".title"), group = data.getProperty(id + ".group");
            String teacher = data.getProperty(id + ".teacher"), slot = data.getProperty(id + ".slot");
            if (title == null || group == null || teacher == null || slot == null)
                throw new IllegalArgumentException("неполная запись " + id);
            items.add(new Consultation(id, title, group, teacher, room, Integer.parseInt(slot), data.getProperty(id + ".reason", "")));
        }
        return new Consultations(Integer.parseInt(data.getProperty("revision")), room, items);
    }

    private static void answer(HttpExchange exchange, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private void serve(HttpExchange exchange) throws IOException {
        try {
            if (!exchange.getRequestURI().getPath().equals("/availability")) { exchange.sendResponseHeaders(404, -1); return; }
            if (!exchange.getRequestMethod().equals("GET")) { exchange.sendResponseHeaders(405, -1); return; }
            byte[] data = snapshot;
            if (data == null) { exchange.sendResponseHeaders(503, -1); return; }
            exchange.getResponseHeaders().set("Content-Type", "application/xml; charset=UTF-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
        } finally { exchange.close(); }
    }
}
