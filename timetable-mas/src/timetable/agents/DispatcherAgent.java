package timetable.agents;

import jade.core.AID;
import jade.core.Agent;
import jade.core.behaviours.CyclicBehaviour;
import jade.core.behaviours.OneShotBehaviour;
import jade.core.behaviours.TickerBehaviour;
import jade.domain.DFService;
import jade.domain.FIPAAgentManagement.DFAgentDescription;
import jade.domain.FIPAAgentManagement.SearchConstraints;
import jade.domain.FIPAAgentManagement.ServiceDescription;
import jade.domain.FIPAException;
import jade.lang.acl.ACLMessage;
import jade.lang.acl.MessageTemplate;
import timetable.ParallelRound;
import timetable.ScheduleFeed;
import timetable.ScheduleWriter;
import timetable.model.DataSet;
import timetable.model.Entities.*;
import timetable.model.Objective;
import timetable.model.Validator;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Агент-диспетчер работает на сервере. Он не согласует занятия и не выбирает время или аудиторию:
 * это делают сами группы, договариваясь напрямую с преподавателями, аудиториями и друг с другом.
 * Диспетчер — регулировщик и сборщик данных:
 *  1) находит агентов в DF и одним сообщением даёт общий старт: все группы согласуют свои занятия одновременно;
 *  2) собирает мини-расписания групп в общее расписание, проверяет его, считает F и записывает файлы;
 *  3) передаёт команду сбоя агенту ресурса; дальше ресурс и группы-организаторы справляются сами.
 */
public class DispatcherAgent extends Agent {

    private static final long ROUND_TIMEOUT_MS = 180000;

    private DataSet ds;
    private File outDir;
    private File incidentsFile;
    private ScheduleFeed feed;

    private final Map<String, AID> rooms = new TreeMap<String, AID>();
    private final Map<String, AID> teachers = new TreeMap<String, AID>();
    private final Map<String, AID> groups = new TreeMap<String, AID>();

    private final Map<String, Placement> placements = new LinkedHashMap<String, Placement>();
    private final Map<String, String> unplaced = new LinkedHashMap<String, String>();
    private final Map<String, Set<Integer>> blockedSlots = new HashMap<String, Set<Integer>>();
    private final List<String> incidentLog = new ArrayList<String>();
    /** Применённые сбои в формате команд: их проверяет verify_demo.py. */
    private final List<String> applied = new ArrayList<String>();
    private final List<ParallelRound> rounds = new ArrayList<>();
    private int baselineRounds;
    private long baselineMessages;

    private int round;
    private int incidentNo;
    private int conv;
    private long messages;
    private boolean ready;
    private String lastDiscovery = "";
    /** Консультации деканата для текущей версии расписания и для исходной версии (до сбоев). */
    private ScheduleFeed.Consultations consultations;
    private ScheduleFeed.Consultations baselineConsultations;
    private int baselineRevision = -1;

    @Override
    protected void setup() {
        Object[] a = getArguments();
        ds = (DataSet) a[0];
        outDir = new File((String) a[1]);
        incidentsFile = a.length > 2 && a[2] != null ? new File((String) a[2]) : null;
        feed = (ScheduleFeed) a[3];
        setEnabledO2ACommunication(true, 0);
        // консультации от МАС деканата приходят в поток HTTP и передаются агенту через канал O2A
        if (feed != null) feed.receiveConsultations(c -> {
            try { putO2AObject(c, false); }
            catch (InterruptedException e) { c.reply.complete("сервер расписания завершает работу"); }
        });
        // незапланированные ситуации, введённые на сайте, приходят тем же путём, что и команды консоли
        if (feed != null) feed.receiveCommands(c -> {
            try { putO2AObject(c, false); }
            catch (InterruptedException e) { c.reply.completeExceptionally(new IllegalStateException("сервер расписания завершает работу")); }
        });

        log("загружен учебный план для проверки: " + ds.tasks.size() + " занятий в неделю");
        log("жду агентов: аудиторий " + ds.rooms.size() + ", преподавателей " + ds.teachers.size()
                + ", групп " + ds.groups.size() + " (запустите клиентов)");

        addBehaviour(new TickerBehaviour(this, 2000) {
            @Override
            protected void onTick() {
                if (discover()) {
                    stop();
                    myAgent.addBehaviour(new OneShotBehaviour() {
                        @Override
                        public void action() {
                            try {
                                buildSchedule();
                            } catch (IllegalStateException e) {
                                log("ошибка расчёта: " + e.getMessage());
                                return;
                            }
                            ready = true;
                            if (incidentsFile != null) runIncidentFile();
                            log("готово. Команды: room-off, teacher-sick, group-off, optimize, деканат, show, save, help, exit");
                        }
                    });
                }
            }
        });

        // команды, введённые в консоли сервера, приходят через канал O2A
        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                Object o = myAgent.getO2AObject();
                if (o == null) { block(300); return; }
                if (o instanceof ScheduleFeed.Consultations) { acceptConsultations((ScheduleFeed.Consultations) o); return; }
                if (o instanceof ScheduleFeed.Command) { siteCommand((ScheduleFeed.Command) o); return; }
                if (!ready) { log("расписание ещё строится, команда пропущена: " + o); return; }
                command(String.valueOf(o));
            }
        });
    }

    // ------------------------------------------------------------------ поиск агентов

    private boolean discover() {
        find(Proto.SVC_ROOM, rooms);
        find(Proto.SVC_TEACHER, teachers);
        find(Proto.SVC_GROUP, groups);
        String state = "подключились: аудиторий " + rooms.size() + "/" + ds.rooms.size()
                + ", преподавателей " + teachers.size() + "/" + ds.teachers.size()
                + ", групп " + groups.size() + "/" + ds.groups.size();
        if (!state.equals(lastDiscovery)) { log(state); lastDiscovery = state; }
        return rooms.keySet().containsAll(ds.rooms.keySet())
                && teachers.keySet().containsAll(ds.teachers.keySet())
                && groups.keySet().containsAll(ds.groups.keySet());
    }

    private void find(String type, Map<String, AID> into) {
        DFAgentDescription tmpl = new DFAgentDescription();
        ServiceDescription sd = new ServiceDescription();
        sd.setType(type);
        tmpl.addServices(sd);
        SearchConstraints sc = new SearchConstraints();
        sc.setMaxResults(-1L);
        try {
            DFAgentDescription[] agents = DFService.search(this, tmpl, sc);
            into.clear();
            for (DFAgentDescription d : agents) {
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

    // ------------------------------------------------------------------ построение расписания

    private void buildSchedule() {
        long t0 = System.currentTimeMillis();
        collectGroupReplies(ACLMessage.INFORM, "PREPARE", "READY", ROUND_TIMEOUT_MS);
        log("все группы подтвердили готовность: " + ds.groups.size());
        log("=== этап 1: общий старт — все группы одновременно согласуют свои занятия (" + ds.tasks.size() + " занятий) ===");
        runRound("place");
        Objective o = Objective.evaluate(ds, placements);
        log(String.format(Locale.ROOT, "после первичной расстановки: занятий %d/%d, F = %.2f",
                placements.size(), ds.tasks.size(), o.total));

        improve("этап 2", "improve");
        o = Objective.evaluate(ds, placements);

        long ms = System.currentTimeMillis() - t0;
        log(String.format(Locale.ROOT, "расписание построено за %.1f с, сообщений между агентами: %d", ms / 1000.0, messages));
        System.out.print(o.describe(ds.config));
        baselineRounds = rounds.size();
        baselineMessages = messages;
        save(new File(outDir, "baseline"), false);
        save(outDir, true);
        if (feed != null) baselineRevision = feed.revision();
    }

    /**
     * Проходы улучшения: все группы одновременно пересогласуют свои занятия. Проходы прекращаются, когда группы
     * ничего не переносят или штраф перестаёт уменьшаться.
     */
    private void improve(String label, String phase) {
        double before = Objective.evaluate(ds, placements).total;
        for (int pass = 1; pass <= ds.config.improvePasses; pass++) {
            log("=== " + label + ": проход улучшения " + pass + " — все группы одновременно пересогласуют свои занятия ===");
            int moved = runRound(phase);
            double after = Objective.evaluate(ds, placements).total;
            log(String.format(Locale.ROOT, "проход %d: группы перенесли %d занятий, F = %.2f", pass, moved, after));
            if (moved == 0 || after > before - 1e-9) break;
            before = after;
        }
    }

    /** Общий START открывает переговоры. Диспетчер собирает планы после завершения прохода у всех групп. */
    private int runRound(String phase) {
        round++;
        Map<AID, Map<String, String>> reports = collectGroupReplies(ACLMessage.INFORM,
                Proto.msg("START", "round", String.valueOf(round), "phase", phase), "REPORT", ROUND_TIMEOUT_MS);
        List<ParallelRound.Activity> activities = new ArrayList<>();
        for (String id : ds.groups.keySet()) {
            Map<String, String> r = reports.get(groups.get(id));
            ParallelRound.Activity activity = new ParallelRound.Activity(id, r.get("clock"), Long.parseLong(r.get("thread")),
                    Long.parseLong(r.get("start")), Long.parseLong(r.get("end")), Integer.parseInt(r.get("tasks")),
                    Integer.parseInt(r.get("clashes")));
            activities.add(activity);
            log(String.format(Locale.ROOT, "проход %d, %s: поток %d, %.1f мс, согласовано %s из %d, отказов брони %d",
                    round, ds.groupName(id), activity.thread, (activity.end - activity.start) / 1e6,
                    r.get("placed"), activity.tasks, activity.bookingFailures));
        }
        Map<String, Placement> previous = new HashMap<>(placements);
        Map<AID, Map<String, String>> plans = collectGroupReplies(ACLMessage.QUERY_REF, "PLAN", "PLAN", ds.config.replyTimeoutMs);
        for (Map<String, String> p : plans.values()) apply(p.get("plan"));
        int moved = changedSince(previous);
        ParallelRound result = new ParallelRound(round, phase, placements.size(), moved, Objective.evaluate(ds, placements).total,
                activities);
        rounds.add(result);
        log("проход " + round + ": максимум групп с перекрывающимися интервалами в одной JVM — "
                + result.peak() + " из " + activities.size());
        return moved;
    }

    private int changedSince(Map<String, Placement> previous) {
        int changed = 0;
        for (Task task : ds.tasks) {
            Placement old = previous.get(task.id), now = placements.get(task.id);
            if (old == null && now == null) continue;
            if (old == null || now == null || old.slot != now.slot || !old.roomId.equals(now.roomId)
                    || !old.teacherId.equals(now.teacherId)) changed++;
        }
        return changed;
    }

    /** Одна рассылка, один подтверждённый ответ от каждого адресата. Порядок прихода произвольный. */
    private Map<AID, Map<String, String>> collectGroupReplies(int performative, String request, String reply, long timeout) {
        Set<AID> pending = new HashSet<>();
        for (String id : ds.groups.keySet()) pending.add(groups.get(id));
        ACLMessage q = newMsg(performative, request, pending.toArray(new AID[0]));
        q.setReplyWith("dp" + (++conv));
        MessageTemplate template = MessageTemplate.and(MessageTemplate.MatchOntology(Proto.ONTOLOGY),
                MessageTemplate.MatchInReplyTo(q.getReplyWith()));
        send(q);
        messages += pending.size();
        if (request.startsWith("START;")) log("общий START для прохода " + round + ": " + pending.size() + " групп");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        Map<AID, Map<String, String>> answers = new HashMap<>();
        while (!pending.isEmpty()) {
            long left = deadline - System.nanoTime();
            ACLMessage r = left <= 0 ? null : blockingReceive(template, Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
            if (r == null) throw new IllegalStateException("не получен " + reply + " от " + pending);
            if (!pending.remove(r.getSender())) continue;
            Map<String, String> content = Proto.parse(r.getContent());
            if (r.getPerformative() != ACLMessage.INFORM || !reply.equals(content.get("cmd")))
                throw new IllegalStateException(r.getSender().getLocalName() + ": " + r.getContent());
            messages += 1 + Long.parseLong(content.getOrDefault("msgs", "0"));
            answers.put(r.getSender(), content);
        }
        return answers;
    }

    /** Внести записи мини-расписания в общее расписание. */
    private void apply(String plan) {
        for (String[] e : Proto.parsePlan(plan)) {
            int slot = Integer.parseInt(e[1]);
            if (slot >= 0) {
                placements.put(e[0], new Placement(slot, e[2], e[3]));
                unplaced.remove(e[0]);
            } else {
                placements.remove(e[0]);
                unplaced.put(e[0], e[4]);
            }
        }
    }

    /** Дождаться сообщения INFORM с командой cmd и значением key=value. Остальные сообщения пропускаются. */
    private Map<String, String> receiveCommand(String cmd, String key, String value, long deadline) {
        MessageTemplate mt = MessageTemplate.and(MessageTemplate.MatchOntology(Proto.ONTOLOGY),
                MessageTemplate.MatchPerformative(ACLMessage.INFORM));
        while (true) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) return null;
            ACLMessage m = blockingReceive(mt, left);
            if (m == null) return null;
            Map<String, String> r = Proto.parse(m.getContent());
            if (!cmd.equals(r.get("cmd")) || !value.equals(r.get(key))) continue;
            messages += 1 + Long.parseLong(r.getOrDefault("msgs", "0"));
            return r;
        }
    }

    // ------------------------------------------------------------------ незапланированные ситуации

    private void runIncidentFile() {
        log("=== сценарий незапланированных ситуаций: " + incidentsFile + " ===");
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(incidentsFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.replace("\uFEFF", "").trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (command(line) != null) break;
            }
        } catch (IOException e) {
            log("не могу прочитать " + incidentsFile + ": " + e.getMessage());
        }
    }

    /** Сбой с сайта: выполнить как команду консоли и вернуть сайту новые записи журнала. */
    private void siteCommand(ScheduleFeed.Command c) {
        if (!ready) { c.reply.completeExceptionally(new IllegalStateException("расписание ещё строится")); return; }
        log("с сайта: " + c.line);
        int before = incidentLog.size();
        String error = command(c.line);
        if (error != null) { c.reply.completeExceptionally(new IllegalArgumentException(error)); return; }
        StringBuilder text = new StringBuilder();
        for (String entry : incidentLog.subList(before, incidentLog.size())) text.append(entry.trim()).append('\n');
        c.reply.complete(text.toString().trim());
    }

    /** Выполнить команду. Возвращает null или причину ошибки. */
    private String command(String line) {
        String[] tok = line.trim().split("\\s+");
        if (tok.length == 0 || tok[0].isEmpty()) return null;
        String cmd = tok[0].toLowerCase(Locale.ROOT);
        String spec = tok.length > 2 ? join(tok, 2) : "*";
        try {
            if (cmd.equals("room-off") && tok.length > 1)
                block(cmd, rooms, tok[1], spec, "Аудитория " + ds.roomName(tok[1]) + " недоступна: ", "аудитории");
            else if (cmd.equals("teacher-sick") && tok.length > 1)
                block(cmd, teachers, tok[1], spec, "Преподаватель " + ds.teacherName(tok[1]) + " не может провести занятия: ", "преподавателя");
            else if (cmd.equals("group-off") && tok.length > 1)
                block(cmd, groups, tok[1], spec, "Группа " + ds.groupName(tok[1]) + " занята: ", "группы");
            else if (cmd.equals("optimize") && tok.length == 1) {
                Map<String, Placement> before = new LinkedHashMap<String, Placement>(placements);
                Objective initial = Objective.evaluate(ds, before);
                improve("optimize", "optimize");
                int changed = changedSince(before);
                incident("Общая оптимизация расписания: штраф F " + number(initial.total) + " → "
                        + number(Objective.evaluate(ds, placements).total) + ", изменено назначений: " + changed);
                save(outDir, true);
                return null;
            } else if (cmd.equals("show")) {
                System.out.print(Objective.evaluate(ds, placements).describe(ds.config));
                return null;
            } else if (cmd.equals("save")) { save(outDir, false); return null; }
            else { help(); return "неизвестная команда «" + line + "»"; }
            Objective o = Objective.evaluate(ds, placements);
            incident("  Итог: штраф F = " + number(o.total) + ", назначено " + placements.size() + " из " + ds.tasks.size() + " занятий");
            save(outDir, true);
            return null;
        } catch (IllegalArgumentException e) {
            log("ошибка в команде «" + line + "»: " + e.getMessage());
            return e.getMessage();
        } catch (IllegalStateException e) {
            ready = false;
            log("ошибка расчёта: " + e.getMessage());
            return e.getMessage();
        }
    }

    private void help() {
        log("команды:\n"
                + "  room-off <аудитория> [время]      — аудитория недоступна, например: room-off A101 ВТ  или  room-off B201 ПН1-3\n"
                + "  teacher-sick <преподаватель> [время] — болезнь: ищется замена, иначе перенос. Пример: teacher-sick sokolov ПН\n"
                + "  group-off <группа> [время]        — группа занята. Пример: group-off PRO303 ЧТ3-4\n"
                + "  optimize — группы пересогласуют свои занятия с учётом действующих ограничений\n"
                + "  деканат (или deanery) — пересчитать консультации; те же действия есть на сайте расписания\n"
                + "  show — значение целевой функции,  save — записать файлы,  exit — выход");
    }

    /**
     * Передать сбой агенту ресурса. Агент сам снимает свои занятия и сообщает о них группам-организаторам,
     * а те ищут замену или новое время и присылают диспетчеру исправленные записи мини-расписания.
     */
    private void block(String cmd, Map<String, AID> agents, String id, String spec, String title, String whose) {
        AID a = agents.get(id);
        if (a == null) throw new IllegalArgumentException("нет " + whose + " " + id);
        Set<Integer> slots = ds.grid.parse(spec);
        incident(title + ds.grid.describe(slots));
        incidentNo++;
        ACLMessage r = ask(a, ACLMessage.REQUEST, Proto.msg("BLOCK", "slots", Proto.slots(slots), "inc", String.valueOf(incidentNo)));
        if (r == null || r.getPerformative() != ACLMessage.INFORM) {
            throw new IllegalStateException("агент ресурса не подтвердил закрытие: " + id);
        }
        blockedSlots.computeIfAbsent(a.getLocalName(), k -> new TreeSet<Integer>()).addAll(slots);
        applied.add(cmd + " " + id + " " + ds.grid.spec(slots));
        String list = Proto.parse(r.getContent()).get("tasks");
        if (list == null || list.isEmpty()) {
            incident("  затронутых занятий нет");
            return;
        }
        Set<String> pending = new LinkedHashSet<>();
        for (String item : list.split("[|]")) pending.add(item.substring(0, item.lastIndexOf('@')));
        log("агент " + a.getLocalName() + " сам снял занятий: " + pending.size() + " и уведомил группы-организаторы");
        long deadline = System.currentTimeMillis() + ROUND_TIMEOUT_MS;
        while (!pending.isEmpty()) {
            Map<String, String> repair = receiveCommand("REPAIR", "inc", String.valueOf(incidentNo), deadline);
            if (repair == null) throw new IllegalStateException("нет подтверждения переноса занятий: " + pending);
            if (!pending.remove(repair.get("task"))) continue;
            apply(repair.get("plan"));
            incident("  " + repair.get("log"));
        }
    }

    private void incident(String text) {
        incidentLog.add(text);
        log(text);
    }

    // ------------------------------------------------------------------ сообщения

    private ACLMessage newMsg(int perf, String content, AID... to) {
        ACLMessage m = new ACLMessage(perf);
        for (AID a : to) m.addReceiver(a);
        m.setOntology(Proto.ONTOLOGY);
        m.setLanguage(Proto.LANGUAGE);
        m.setContent(content);
        m.setConversationId("d" + (++conv));
        return m;
    }

    /** Отправить одному агенту и дождаться ответа. */
    private ACLMessage ask(AID to, int perf, String content) {
        ACLMessage m = newMsg(perf, content, to);
        m.setReplyWith("dr" + (++conv));
        send(m);
        messages++;
        ACLMessage r = blockingReceive(MessageTemplate.MatchInReplyTo(m.getReplyWith()), ds.config.replyTimeoutMs);
        if (r != null) messages++;
        return r;
    }

    /**
     * Принять консультации от МАС деканата и показать их на странице расписания. Консультации принимаются, только
     * если рассчитаны по текущей версии: иначе они могут пересекаться с перенесёнными занятиями.
     */
    private void acceptConsultations(ScheduleFeed.Consultations c) {
        String error = null;
        if (!ready || feed == null) error = "расписание ещё строится";
        else if (c.revision != feed.revision())
            error = "консультации рассчитаны по версии расписания " + c.revision + ", а текущая версия " + feed.revision()
                    + ". Запустите деканат ещё раз";
        else for (Consultation k : c.items) {
            if (!ds.groups.containsKey(k.groupId)) error = "нет группы " + k.groupId;
            else if (!ds.teachers.containsKey(k.teacherId)) error = "нет преподавателя " + k.teacherId;
            else if (k.slot >= ds.grid.size()) error = "консультация " + k.id + " вне учебной сетки";
            if (error != null) break;
        }
        if (error == null && !c.reply.isDone()) {
            consultations = c;
            if (c.revision == baselineRevision) baselineConsultations = c;
            boolean written = (c != baselineConsultations || write(new File(outDir, "baseline"), false) != null)
                    && write(outDir, false) != null;
            if (written)
                log("деканат прислал консультации по версии расписания " + c.revision + ": назначено " + c.assigned()
                        + " из " + c.items.size() + ", они добавлены в schedule.html");
            else error = "не удалось записать schedule.html";
        }
        if (error != null) {
            log("консультации деканата не приняты: " + error);
        }
        c.reply.complete(error);
    }

    /** Записать файлы расписания. publish — опубликовать новую версию для деканата (после изменения расписания). */
    private void save(File directory, boolean publish) {
        List<String> problems = write(directory, publish);
        if (problems != null)
            log("результат записан в " + new File(directory, "schedule.txt").getPath() + " и schedule.html"
                    + (problems.isEmpty() ? " (проверка: нарушений нет)" : " — НАРУШЕНИЯ: " + problems.size()));
    }

    /** Записать файлы и вернуть нарушения жёстких ограничений; null — файлы записать не удалось. */
    private List<String> write(File directory, boolean publish) {
        try {
            Objective o = Objective.evaluate(ds, placements);
            List<String> problems = Validator.check(ds, placements, blockedSlots);
            if (feed != null && publish) feed.publish(ds, placements, blockedSlots, problems.isEmpty());
            boolean baseline = !directory.equals(outDir);
            ScheduleFeed.Consultations shown = baseline ? baselineConsultations
                    : consultations != null && feed != null && consultations.revision == feed.revision() ? consultations : null;
            ScheduleFeed.Consultations before = baseline || shown == baselineConsultations ? null : baselineConsultations;
            ScheduleWriter.write(ds, placements, unplaced, o, problems, incidentLog, shown, before,
                    baseline ? baselineMessages : messages, baseline ? rounds.subList(0, baselineRounds) : rounds,
                    directory, baseline);
            if (!baseline)
                Files.write(new File(directory, "incidents-applied.txt").toPath(), applied, StandardCharsets.UTF_8);
            return problems;
        } catch (IOException e) {
            log("ошибка записи результата: " + e.getMessage());
            return null;
        }
    }

    private static String number(double value) {
        return String.format(Locale.ROOT, "%.2f", value).replace('.', ',');
    }

    private static String join(String[] tok, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < tok.length; i++) { if (sb.length() > 0) sb.append(','); sb.append(tok[i]); }
        return sb.toString();
    }

    private void log(String text) {
        System.out.println("[dispatcher] " + text);
    }
}
